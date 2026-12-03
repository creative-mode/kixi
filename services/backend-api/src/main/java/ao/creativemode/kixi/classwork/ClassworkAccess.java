package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkDtos.AssignmentView;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentView;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import java.util.List;
import java.util.Set;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Quem pode trabalhar o quê. A fonte de verdade é a atribuição ({@code teaching_assignments}): o professor escreve
 * só nas suas, o administrador em todas, o coordenador lê as da sua instituição e não escreve. O cliente manda o
 * {@code assignmentId}; a turma, a disciplina e o ano saem sempre da base, nunca do pedido.
 */
@Service
public class ClassworkAccess {

    /** Uma atribuição já autorizada para o autor do pedido. */
    public record Scope(Long assignmentId, Long classId, Long subjectId, Long schoolYearId, boolean canWrite) {
    }

    public record Actor(Long accountId, boolean admin, boolean teacher, Set<Long> coordinatedInstitutions) {
    }

    private final DatabaseClient db;
    private final CurrentAccountService current;

    public ClassworkAccess(DatabaseClient db, CurrentAccountService current) {
        this.db = db;
        this.current = current;
    }

    public Mono<Actor> actor() {
        return current.requiredAccountId().flatMap(account -> Mono.zip(current.hasAnyRole("ADMIN"), current.hasAnyRole("TEACHER"),
                        db.sql("SELECT institution_id FROM institution_coordinators WHERE account_id = :a").bind("a", account)
                                .map((row, meta) -> row.get(0, Long.class)).all().collect(java.util.stream.Collectors.toSet()))
                .map(t -> new Actor(account, t.getT1(), t.getT2(), t.getT3())));
    }

    /** A atribuição, se o autor do pedido a pode ler (ou escrever, com {@code write}). 404 se não existe, 403 se não é dele. */
    public Mono<Scope> scope(Actor actor, Long assignmentId, boolean write) {
        if (assignmentId == null) {
            return Mono.error(ApiException.badRequest("assignmentId is required"));
        }
        return db.sql("""
                SELECT ta.class_id, ta.subject_id, ta.school_year_id, t.account_id AS teacher_account, c.institution_id
                FROM teaching_assignments ta
                JOIN teachers t ON t.id = ta.teacher_id AND t.deleted_at IS NULL
                JOIN classes c ON c.id = ta.class_id AND c.deleted_at IS NULL
                WHERE ta.id = :id AND ta.deleted_at IS NULL
                """).bind("id", assignmentId)
                .map((row, meta) -> new Object[] {row.get("class_id", Long.class), row.get("subject_id", Long.class),
                        row.get("school_year_id", Long.class), row.get("teacher_account", Long.class), row.get("institution_id", Long.class)})
                .one()
                .switchIfEmpty(Mono.error(ApiException.notFound("Teaching assignment not found")))
                .flatMap(r -> {
                    boolean owner = actor.teacher() && actor.accountId().equals(r[3]);
                    boolean writes = actor.admin() || owner;
                    boolean reads = writes || actor.coordinatedInstitutions().contains((Long) r[4]);
                    if (write ? !writes : !reads) {
                        return Mono.error(ApiException.forbidden("This assignment is not yours"));
                    }
                    return Mono.just(new Scope(assignmentId, (Long) r[0], (Long) r[1], (Long) r[2], writes));
                });
    }

    /** As atribuições que o autor do pedido vê: as suas (professor), todas (administrador) ou as da instituição (coordenador). */
    public Flux<AssignmentView> assignments(Actor actor) {
        String filter;
        if (actor.admin()) {
            filter = "";
        } else if (actor.teacher() && !actor.coordinatedInstitutions().isEmpty()) {
            filter = " AND (t.account_id = :acc OR c.institution_id IN (:inst))";
        } else if (actor.teacher()) {
            filter = " AND t.account_id = :acc";
        } else if (!actor.coordinatedInstitutions().isEmpty()) {
            filter = " AND c.institution_id IN (:inst)";
        } else {
            return Flux.empty();
        }
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                SELECT ta.id, ta.class_id, c.grade, c.code, co.name AS course_name, ta.subject_id, s.name AS subject_name,
                       ta.school_year_id, t.account_id AS teacher_account,
                       (SELECT COUNT(*) FROM enrollments e WHERE e.class_id = ta.class_id AND e.school_year_id = ta.school_year_id
                          AND e.status = 'ACTIVE' AND e.deleted_at IS NULL) AS students
                FROM teaching_assignments ta
                JOIN teachers t ON t.id = ta.teacher_id AND t.deleted_at IS NULL
                JOIN classes c ON c.id = ta.class_id AND c.deleted_at IS NULL
                JOIN courses co ON co.id = c.course_id
                JOIN subjects s ON s.id = ta.subject_id
                WHERE ta.deleted_at IS NULL""" + filter + " ORDER BY c.grade, c.code, s.name");
        if (filter.contains(":acc")) {
            spec = spec.bind("acc", actor.accountId());
        }
        if (filter.contains(":inst")) {
            spec = spec.bind("inst", List.copyOf(actor.coordinatedInstitutions()));
        }
        return spec.map((row, meta) -> {
            boolean writes = actor.admin() || actor.accountId().equals(row.get("teacher_account", Long.class));
            return new AssignmentView(row.get("id", Long.class), row.get("class_id", Long.class),
                    className(row.get("grade", Integer.class), row.get("code", String.class)), row.get("course_name", String.class),
                    row.get("subject_id", Long.class), row.get("subject_name", String.class), row.get("school_year_id", Long.class),
                    row.get("students", Long.class), writes);
        }).all();
    }

    /** Os alunos com matrícula ativa na turma, no ano da atribuição. */
    public Flux<StudentView> students(Scope scope) {
        return db.sql("""
                SELECT e.account_id, u.first_name, u.last_name FROM enrollments e
                JOIN users u ON u.account_id = e.account_id AND u.deleted_at IS NULL
                WHERE e.class_id = :c AND e.school_year_id = :y AND e.status = 'ACTIVE' AND e.deleted_at IS NULL
                ORDER BY u.first_name, u.last_name, e.account_id
                """).bind("c", scope.classId()).bind("y", scope.schoolYearId())
                .map((row, meta) -> new StudentView(row.get("account_id", Long.class),
                        row.get("first_name", String.class) + " " + row.get("last_name", String.class)))
                .all();
    }

    /** Todos os ids têm de ser de alunos com matrícula ativa na turma da atribuição; senão 400. */
    public Mono<Void> requireEnrolled(Scope scope, Set<Long> accountIds) {
        if (accountIds.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("""
                SELECT COUNT(DISTINCT account_id) FROM enrollments WHERE class_id = :c AND school_year_id = :y
                AND status = 'ACTIVE' AND deleted_at IS NULL AND account_id IN (:ids)
                """).bind("c", scope.classId()).bind("y", scope.schoolYearId()).bind("ids", List.copyOf(accountIds))
                .map((row, meta) -> row.get(0, Long.class)).one()
                .flatMap(count -> count == accountIds.size() ? Mono.<Void>empty()
                        : Mono.error(ApiException.badRequest("Some students do not belong to this class")));
    }

    static String className(Integer grade, String code) {
        String c = code == null ? "" : code.trim();
        return grade == null || c.startsWith(String.valueOf(grade)) ? c : grade + "ª " + c;
    }
}
