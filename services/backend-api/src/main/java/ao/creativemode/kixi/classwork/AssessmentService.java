package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkAccess.Actor;
import ao.creativemode.kixi.classwork.ClassworkAccess.Scope;
import ao.creativemode.kixi.classwork.ClassworkDtos.AssessmentRequest;
import ao.creativemode.kixi.classwork.ClassworkDtos.AssessmentView;
import ao.creativemode.kixi.classwork.ClassworkDtos.GradeEntry;
import ao.creativemode.kixi.classwork.ClassworkDtos.GradeView;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentGrade;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentView;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Avaliações de turma: um título, um tipo, uma cotação máxima, um peso opcional e uma nota por aluno. Lançam-se à
 * turma inteira de uma vez (a mesma nota para todos, com exceções) ou a alunos escolhidos. Cada nota guarda quem a
 * lançou e quem a alterou por último. O aluno só lê as suas.
 */
@Service
public class AssessmentService {

    static final Set<String> KINDS = Set.of("TESTE", "TRABALHO", "PARTICIPACAO", "OUTRO");

    private final DatabaseClient db;
    private final ClassworkAccess access;

    public AssessmentService(DatabaseClient db, ClassworkAccess access) {
        this.db = db;
        this.access = access;
    }

    // ---- professor ----

    public Flux<AssessmentView> list(Actor actor, Long assignmentId) {
        return access.scope(actor, assignmentId, false).flatMapMany(scope -> views("a.assignment_id = :as AND a.deleted_at IS NULL",
                Map.of("as", scope.assignmentId()), false));
    }

    public Mono<AssessmentView> get(Actor actor, Long id) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, false))
                .flatMap(scope -> views("a.id = :id AND a.deleted_at IS NULL", Map.of("id", id), true).next());
    }

    @Transactional
    public Mono<AssessmentView> create(Actor actor, AssessmentRequest request) {
        return access.scope(actor, request.assignmentId(), true).flatMap(scope -> {
            Header header = Header.of(request);
            return grades(actor, scope, header, request, true).flatMap(entries -> bindHeader(db.sql("""
                    INSERT INTO class_assessments (assignment_id, class_id, subject_id, school_year_id, audience, title, kind, max_score, weight,
                                                   comment, created_by) VALUES (:as, :c, :s, :y, :aud, :t, :k, :m, :w, :cm, :by) RETURNING id
                    """).bind("as", scope.assignmentId()).bind("c", scope.classId()).bind("s", scope.subjectId()).bind("y", scope.schoolYearId())
                    .bind("aud", header.audience()).bind("by", actor.accountId()), header)
                    .map((row, meta) -> row.get("id", Long.class)).one()
                    .flatMap(id -> upsertGrades(id, actor.accountId(), entries).thenReturn(id)));
        }).flatMap(id -> views("a.id = :id", Map.of("id", id), true).next());
    }

    @Transactional
    public Mono<AssessmentView> update(Actor actor, Long id, AssessmentRequest request) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, true)).flatMap(scope -> {
            Header header = Header.of(request);
            return grades(actor, scope, header, request, false).flatMap(entries -> requireWithinMax(id, header.maxScore(), entries)
                    .then(bindHeader(db.sql("""
                            UPDATE class_assessments SET title = :t, kind = :k, max_score = :m, weight = :w, comment = :cm,
                                   updated_by = :by, updated_at = CURRENT_TIMESTAMP WHERE id = :id AND deleted_at IS NULL
                            """).bind("by", actor.accountId()).bind("id", id), header).fetch().rowsUpdated())
                    .then(removeGrades(id, request.removeAccountIds()))
                    .then(upsertGrades(id, actor.accountId(), entries)));
        }).then(Mono.defer(() -> views("a.id = :id", Map.of("id", id), true).next()));
    }

    private static DatabaseClient.GenericExecuteSpec bindHeader(DatabaseClient.GenericExecuteSpec spec, Header header) {
        spec = spec.bind("t", header.title()).bind("k", header.kind()).bind("m", header.maxScore());
        spec = bindOpt(spec, "w", header.weight(), BigDecimal.class);
        return bindOpt(spec, "cm", header.comment(), String.class);
    }

    @Transactional
    public Mono<Void> delete(Actor actor, Long id) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, true))
                .then(db.sql("UPDATE class_assessments SET deleted_at = CURRENT_TIMESTAMP, updated_by = :by WHERE id = :id AND deleted_at IS NULL")
                        .bind("by", actor.accountId()).bind("id", id).fetch().rowsUpdated()).then();
    }

    static <T> DatabaseClient.GenericExecuteSpec bindOpt(DatabaseClient.GenericExecuteSpec spec, String name, T value, Class<T> type) {
        return value == null ? spec.bindNull(name, type) : spec.bind(name, value);
    }

    private Mono<Long> owningAssignment(Long id) {
        return db.sql("SELECT assignment_id FROM class_assessments WHERE id = :id AND deleted_at IS NULL").bind("id", id)
                .map((row, meta) -> row.get(0, Long.class)).one()
                .switchIfEmpty(Mono.error(ApiException.notFound("Assessment not found")));
    }

    /** As notas já validadas: matrícula ativa na turma, 0 ≤ nota ≤ cotação. Na criação coletiva, {@code sameScore} cobre os restantes. */
    private Mono<List<GradeEntry>> grades(Actor actor, Scope scope, Header header, AssessmentRequest request, boolean creating) {
        Map<Long, GradeEntry> byAccount = new LinkedHashMap<>();
        for (GradeEntry entry : request.grades() == null ? List.<GradeEntry>of() : request.grades()) {
            if (entry == null || entry.accountId() == null) {
                throw ApiException.badRequest("Every grade needs a student");
            }
            String comment = clean(entry.comment(), 500, "The grade comment");
            byAccount.put(entry.accountId(), new GradeEntry(entry.accountId(), requireScore(entry.score(), header.maxScore()), comment));
        }
        BigDecimal same = request.sameScore() == null ? null : requireScore(request.sameScore(), header.maxScore());
        if (same != null && !header.audience().equals("CLASS")) {
            throw ApiException.badRequest("sameScore only applies to a whole class");
        }
        Mono<Void> enrolled = access.requireEnrolled(scope, byAccount.keySet());
        if (same == null) {
            if (creating && byAccount.isEmpty()) {
                return Mono.error(ApiException.badRequest("Grade at least one student"));
            }
            return enrolled.thenReturn(List.copyOf(byAccount.values()));
        }
        return enrolled.then(access.students(scope).collectList()).map(students -> {
            List<GradeEntry> all = new ArrayList<>(byAccount.values());
            for (StudentView student : students) {
                if (!byAccount.containsKey(student.accountId())) {
                    all.add(new GradeEntry(student.accountId(), same, null));
                }
            }
            if (all.isEmpty()) {
                throw ApiException.badRequest("This class has no enrolled students");
            }
            return all;
        });
    }

    private Mono<Void> upsertGrades(Long assessmentId, Long by, List<GradeEntry> entries) {
        return Flux.fromIterable(entries).concatMap(entry -> {
            DatabaseClient.GenericExecuteSpec spec = db.sql("""
                    INSERT INTO class_assessment_grades (assessment_id, account_id, score, comment, graded_by, updated_by)
                    VALUES (:as, :a, :s, :c, :by, :by)
                    ON CONFLICT (assessment_id, account_id) DO UPDATE SET score = EXCLUDED.score, comment = EXCLUDED.comment,
                        updated_by = EXCLUDED.updated_by, updated_at = CURRENT_TIMESTAMP
                    """).bind("as", assessmentId).bind("a", entry.accountId()).bind("s", entry.score()).bind("by", by);
            spec = entry.comment() == null ? spec.bindNull("c", String.class) : spec.bind("c", entry.comment());
            return spec.fetch().rowsUpdated();
        }).then();
    }

    private Mono<Void> removeGrades(Long assessmentId, List<Long> accounts) {
        if (accounts == null || accounts.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("DELETE FROM class_assessment_grades WHERE assessment_id = :as AND account_id IN (:ids)").bind("as", assessmentId)
                .bind("ids", accounts.stream().filter(java.util.Objects::nonNull).toList()).fetch().rowsUpdated().then();
    }

    /** Baixar a cotação não pode deixar uma nota guardada acima dela. */
    private Mono<Void> requireWithinMax(Long id, BigDecimal max, List<GradeEntry> incoming) {
        Set<Long> replaced = new LinkedHashSet<>();
        incoming.forEach(entry -> replaced.add(entry.accountId()));
        return db.sql("SELECT account_id FROM class_assessment_grades WHERE assessment_id = :id AND score > :m").bind("id", id).bind("m", max)
                .map((row, meta) -> row.get(0, Long.class)).all().filter(account -> !replaced.contains(account)).hasElements()
                .flatMap(over -> over ? Mono.<Void>error(ApiException.badRequest("Some saved grades are above the new maximum score")) : Mono.<Void>empty());
    }

    // ---- aluno ----

    /** As notas do próprio aluno, mais recentes primeiro. Nunca lê notas de outra conta: o filtro é a conta autenticada. */
    public Flux<StudentGrade> forStudent(Long accountId) {
        return db.sql("""
                SELECT a.id, a.subject_id, s.name AS subject_name, a.title, a.kind, a.max_score, a.weight, a.comment AS assessment_comment,
                       g.score, g.comment AS grade_comment, g.updated_at, COALESCE(u.first_name || ' ' || u.last_name, 'Professor') AS teacher
                FROM class_assessment_grades g
                JOIN class_assessments a ON a.id = g.assessment_id AND a.deleted_at IS NULL
                JOIN subjects s ON s.id = a.subject_id
                LEFT JOIN users u ON u.account_id = a.created_by
                WHERE g.account_id = :acc ORDER BY g.updated_at DESC, a.id DESC
                """).bind("acc", accountId)
                .map((row, meta) -> {
                    BigDecimal score = row.get("score", BigDecimal.class);
                    BigDecimal max = row.get("max_score", BigDecimal.class);
                    return new StudentGrade(row.get("id", Long.class), row.get("subject_id", Long.class), row.get("subject_name", String.class),
                            row.get("title", String.class), row.get("kind", String.class), score, max, row.get("weight", BigDecimal.class),
                            percent(score, max), row.get("grade_comment", String.class), row.get("assessment_comment", String.class),
                            row.get("teacher", String.class), String.valueOf(row.get("updated_at", OffsetDateTime.class)));
                }).all();
    }

    // ---- leitura ----

    private Flux<AssessmentView> views(String where, Map<String, Object> params, boolean withGrades) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                SELECT a.id, a.assignment_id, a.class_id, c.grade, c.code, a.subject_id, s.name AS subject_name, a.audience, a.title, a.kind,
                       a.max_score, a.weight, a.comment, a.created_at, a.updated_at, a.school_year_id,
                       COALESCE(u.first_name || ' ' || u.last_name, 'Professor') AS author,
                       (SELECT COUNT(*) FROM class_assessment_grades g WHERE g.assessment_id = a.id) AS graded,
                       (SELECT AVG(g.score / a.max_score * 100) FROM class_assessment_grades g WHERE g.assessment_id = a.id) AS avg_pct,
                       (SELECT COUNT(*) FROM enrollments e WHERE e.class_id = a.class_id AND e.school_year_id = a.school_year_id
                          AND e.status = 'ACTIVE' AND e.deleted_at IS NULL) AS students
                FROM class_assessments a
                JOIN classes c ON c.id = a.class_id
                JOIN subjects s ON s.id = a.subject_id
                LEFT JOIN users u ON u.account_id = a.created_by
                WHERE""" + " " + where + " ORDER BY a.created_at DESC, a.id DESC");
        for (Map.Entry<String, Object> param : params.entrySet()) {
            spec = spec.bind(param.getKey(), param.getValue());
        }
        return spec.map((row, meta) -> new Object[] {row.get("id", Long.class), row.get("assignment_id", Long.class), row.get("class_id", Long.class),
                        ClassworkAccess.className(row.get("grade", Integer.class), row.get("code", String.class)), row.get("subject_id", Long.class),
                        row.get("subject_name", String.class), row.get("audience", String.class), row.get("title", String.class),
                        row.get("kind", String.class), row.get("max_score", BigDecimal.class), row.get("weight", BigDecimal.class),
                        row.get("comment", String.class), row.get("graded", Long.class), row.get("students", Long.class),
                        row.get("avg_pct", BigDecimal.class), row.get("author", String.class),
                        String.valueOf(row.get("created_at", OffsetDateTime.class)), String.valueOf(row.get("updated_at", OffsetDateTime.class))})
                .all().concatMap(r -> (withGrades ? gradesOf((Long) r[0]) : Mono.just(List.<GradeView>of())).map(grades -> new AssessmentView(
                        (Long) r[0], (Long) r[1], (Long) r[2], (String) r[3], (Long) r[4], (String) r[5], (String) r[6], (String) r[7], (String) r[8],
                        (BigDecimal) r[9], (BigDecimal) r[10], (String) r[11], (Long) r[12], (Long) r[13],
                        r[14] == null ? null : ((BigDecimal) r[14]).setScale(1, RoundingMode.HALF_UP), grades, (String) r[15], (String) r[16],
                        (String) r[17])));
    }

    private Mono<List<GradeView>> gradesOf(Long assessmentId) {
        return db.sql("""
                SELECT g.account_id, u.first_name, u.last_name, g.score, g.comment, g.updated_at,
                       COALESCE(b.first_name || ' ' || b.last_name, 'Professor') AS by_name
                FROM class_assessment_grades g
                JOIN users u ON u.account_id = g.account_id
                LEFT JOIN users b ON b.account_id = g.updated_by
                WHERE g.assessment_id = :id ORDER BY u.first_name, u.last_name
                """).bind("id", assessmentId)
                .map((row, meta) -> new GradeView(row.get("account_id", Long.class), row.get("first_name", String.class) + " " + row.get("last_name", String.class),
                        row.get("score", BigDecimal.class), row.get("comment", String.class), row.get("by_name", String.class),
                        String.valueOf(row.get("updated_at", OffsetDateTime.class))))
                .all().collectList();
    }

    // ---- validação ----

    record Header(String audience, String title, String kind, BigDecimal maxScore, BigDecimal weight, String comment) {

        static Header of(AssessmentRequest request) {
            String title = request.title() == null ? "" : request.title().trim();
            if (title.isEmpty() || title.length() > 160) {
                throw ApiException.badRequest("The title is required and can have at most 160 characters");
            }
            String kind = request.kind() == null ? "" : request.kind().trim().toUpperCase(Locale.ROOT);
            if (!KINDS.contains(kind)) {
                throw ApiException.badRequest("kind must be one of " + KINDS);
            }
            String audience = request.audience() == null ? "" : request.audience().trim().toUpperCase(Locale.ROOT);
            if (!audience.equals("CLASS") && !audience.equals("STUDENTS")) {
                throw ApiException.badRequest("audience must be CLASS or STUDENTS");
            }
            BigDecimal max = request.maxScore();
            if (max == null || max.signum() <= 0 || max.compareTo(new BigDecimal("1000")) > 0 || max.scale() > 2) {
                throw ApiException.badRequest("The maximum score must be between 0.01 and 1000, with at most 2 decimals");
            }
            BigDecimal weight = request.weight();
            if (weight != null && (weight.signum() <= 0 || weight.compareTo(new BigDecimal("100")) > 0 || weight.scale() > 2)) {
                throw ApiException.badRequest("The weight must be a percentage between 0.01 and 100");
            }
            return new Header(audience, title, kind, max, weight, clean(request.comment(), 500, "The comment"));
        }
    }

    static BigDecimal requireScore(BigDecimal score, BigDecimal max) {
        if (score == null || score.signum() < 0 || score.scale() > 2 || score.compareTo(max) > 0) {
            throw ApiException.badRequest("A grade must be between 0 and the maximum score (" + max.stripTrailingZeros().toPlainString() + ") with at most 2 decimals");
        }
        return score;
    }

    static String clean(String value, int max, String what) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > max) {
            throw ApiException.badRequest(what + " can have at most " + max + " characters");
        }
        return trimmed;
    }

    static BigDecimal percent(BigDecimal score, BigDecimal max) {
        return score.multiply(new BigDecimal("100")).divide(max, 1, RoundingMode.HALF_UP);
    }
}
