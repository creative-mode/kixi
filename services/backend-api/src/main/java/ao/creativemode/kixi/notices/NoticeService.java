package ao.creativemode.kixi.notices;

import ao.creativemode.kixi.notices.NoticeDtos.ClassOption;
import ao.creativemode.kixi.notices.NoticeDtos.CourseOption;
import ao.creativemode.kixi.notices.NoticeDtos.InstitutionRef;
import ao.creativemode.kixi.notices.NoticeDtos.ManagedNotice;
import ao.creativemode.kixi.notices.NoticeDtos.MyNotice;
import ao.creativemode.kixi.notices.NoticeDtos.MyNotices;
import ao.creativemode.kixi.notices.NoticeDtos.NoticeRequest;
import ao.creativemode.kixi.notices.NoticeDtos.Options;
import ao.creativemode.kixi.notices.NoticeDtos.Target;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.ApiAbuseRateLimiter;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Mono;

/**
 * Avisos da escola para professores e/ou alunos. Emite quem coordena a instituição (ou o ADMIN), validado aqui no
 * servidor pela tabela {@code institution_coordinators}; quem recebe é decidido por {@link NoticeSql}.
 *
 * <p>Quem não gere a instituição recebe sempre 404, igual a «não existe»: um coordenador não consegue saber que
 * há avisos (ou escolas) que não são seus.
 */
@Service
public class NoticeService {

    static final int MAX_TARGETS = 20;
    static final int MY_LIMIT = 50;
    static final int MANAGE_LIMIT = 100;
    private static final Set<String> AUDIENCES = Set.of("TEACHERS", "STUDENTS", "BOTH");
    private static final Set<String> PRIORITIES = Set.of("NORMAL", "IMPORTANT");
    private static final Set<String> KINDS = Set.of("CLASS", "COURSE", "GRADE");

    private final DatabaseClient db;
    private final ApiAbuseRateLimiter rateLimiter;

    public NoticeService(DatabaseClient db, ApiAbuseRateLimiter rateLimiter) {
        this.db = db;
        this.rateLimiter = rateLimiter;
    }

    // ── Quem gere ────────────────────────────────────────────────────────────────────────────────────────────

    public Mono<List<InstitutionRef>> managedInstitutions(Long accountId, boolean admin) {
        String sql = admin
                ? "SELECT i.id, i.name FROM institutions i WHERE i.deleted_at IS NULL ORDER BY i.name"
                : "SELECT i.id, i.name FROM institutions i JOIN institution_coordinators c ON c.institution_id = i.id "
                        + "WHERE c.account_id = :a AND i.deleted_at IS NULL ORDER BY i.name";
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql);
        if (!admin) {
            spec = spec.bind("a", accountId);
        }
        return spec.map((row, meta) -> new InstitutionRef(row.get("id", Long.class), row.get("name", String.class)))
                .all().collectList();
    }

    public Mono<Options> options(Long accountId, boolean admin, Long institutionId) {
        return requireManager(accountId, admin, institutionId).then(Mono.defer(() -> db.sql("""
                        SELECT cl.id, cl.code, cl.grade, cl.course_id, co.name AS course_name,
                               sy.start_year, sy.end_year
                        FROM classes cl
                        LEFT JOIN courses co ON co.id = cl.course_id
                        LEFT JOIN school_years sy ON sy.id = cl.school_year_id
                        WHERE cl.institution_id = :i AND cl.deleted_at IS NULL
                        ORDER BY sy.start_year DESC NULLS LAST, cl.grade, cl.code
                        """).bind("i", institutionId)
                .map((row, meta) -> new ClassOption(row.get("id", Long.class), row.get("code", String.class),
                        row.get("grade", Integer.class), row.get("course_id", Long.class), row.get("course_name", String.class),
                        row.get("start_year", Integer.class) == null ? null
                                : row.get("start_year", Integer.class) + "/" + row.get("end_year", Integer.class)))
                .all().collectList()
                .map(classes -> {
                    List<CourseOption> courses = classes.stream().filter(c -> c.courseId() != null)
                            .map(c -> new CourseOption(c.courseId(), c.courseName())).distinct().toList();
                    List<Integer> grades = classes.stream().map(ClassOption::grade).filter(g -> g != null).distinct().sorted().toList();
                    return new Options(classes, courses, grades);
                })));
    }

    @Transactional
    public Mono<ManagedNotice> create(Long accountId, boolean admin, NoticeRequest request) {
        if (request == null || request.institutionId() == null) {
            return Mono.error(ApiException.badRequest("A escola é obrigatória"));
        }
        Long institutionId = request.institutionId();
        return requireManager(accountId, admin, institutionId)
                .then(Mono.defer(() -> rateLimiter.checkNotice(accountId)))
                .then(Mono.defer(() -> {
                    Valid v = validate(request);
                    return checkTargets(institutionId, v.targets()).then(Mono.defer(() -> db.sql("""
                                    INSERT INTO institution_notices (institution_id, title, body, audience, priority, expires_at,
                                        link_url, attachment_url, attachment_name, created_by)
                                    VALUES (:inst, :title, :body, :aud, :prio, :exp, :link, :att, :attName, :by)
                                    RETURNING id
                                    """)
                            .bind("inst", institutionId).bind("title", v.title()).bind("body", v.body())
                            .bind("aud", v.audience()).bind("prio", v.priority())
                            .bind("by", accountId)
                            .bind("exp", opt(v.expiresAt(), OffsetDateTime.class)).bind("link", opt(v.link(), String.class))
                            .bind("att", opt(v.attachment(), String.class)).bind("attName", opt(v.attachmentName(), String.class))
                            .map((row, meta) -> row.get("id", Long.class)).one()
                            .flatMap(id -> saveTargets(id, v.targets()).then(audit(id, accountId, "CREATED")).thenReturn(id))));
                }))
                .flatMap(id -> managed(id));
    }

    @Transactional
    public Mono<ManagedNotice> update(Long accountId, boolean admin, Long noticeId, NoticeRequest request) {
        return loadOwnedInstitution(accountId, admin, noticeId)
                .flatMap(institutionId -> rateLimiter.checkNotice(accountId).thenReturn(institutionId))
                .flatMap(institutionId -> {
                    Valid v = validate(request);
                    return checkTargets(institutionId, v.targets()).then(Mono.defer(() -> db.sql("""
                                    UPDATE institution_notices SET title = :title, body = :body, audience = :aud, priority = :prio,
                                        expires_at = :exp, link_url = :link, attachment_url = :att, attachment_name = :attName,
                                        updated_by = :by, updated_at = CURRENT_TIMESTAMP
                                    WHERE id = :id AND withdrawn_at IS NULL
                                    """)
                            .bind("title", v.title()).bind("body", v.body()).bind("aud", v.audience()).bind("prio", v.priority())
                            .bind("exp", opt(v.expiresAt(), OffsetDateTime.class)).bind("link", opt(v.link(), String.class))
                            .bind("att", opt(v.attachment(), String.class)).bind("attName", opt(v.attachmentName(), String.class))
                            .bind("by", accountId).bind("id", noticeId)
                            .fetch().rowsUpdated()))
                            .then(db.sql("DELETE FROM institution_notice_targets WHERE notice_id = :id").bind("id", noticeId).fetch().rowsUpdated())
                            .then(saveTargets(noticeId, v.targets()))
                            .then(audit(noticeId, accountId, "UPDATED"));
                })
                .then(Mono.defer(() -> managed(noticeId)));
    }

    @Transactional
    public Mono<Void> withdraw(Long accountId, boolean admin, Long noticeId) {
        return loadOwnedInstitution(accountId, admin, noticeId)
                .flatMap(institutionId -> rateLimiter.checkNotice(accountId))
                .then(db.sql("UPDATE institution_notices SET withdrawn_by = :by, withdrawn_at = CURRENT_TIMESTAMP "
                        + "WHERE id = :id AND withdrawn_at IS NULL").bind("by", accountId).bind("id", noticeId).fetch().rowsUpdated())
                .then(audit(noticeId, accountId, "WITHDRAWN"));
    }

    public Mono<List<ManagedNotice>> listManaged(Long accountId, boolean admin, Long institutionId) {
        return requireManager(accountId, admin, institutionId)
                .then(Mono.defer(() -> db.sql(managedSql("n.institution_id = :inst AND n.withdrawn_at IS NULL")
                                + " ORDER BY n.created_at DESC LIMIT " + MANAGE_LIMIT)
                        .bind("inst", institutionId).map((row, meta) -> toManaged(row)).all().collectList()));
    }

    private Mono<ManagedNotice> managed(Long id) {
        return db.sql(managedSql("n.id = :id")).bind("id", id).map((row, meta) -> toManaged(row)).one();
    }

    private static String managedSql(String where) {
        return """
                SELECT n.id, n.institution_id, n.title, n.body, n.audience, n.priority, n.expires_at, n.link_url,
                       n.attachment_url, n.attachment_name, n.created_at, n.updated_at,
                       (n.expires_at IS NOT NULL AND n.expires_at <= CURRENT_TIMESTAMP) AS expired,
                       (SELECT string_agg(t.kind || ':' || t.ref_id, ',' ORDER BY t.kind, t.ref_id)
                          FROM institution_notice_targets t WHERE t.notice_id = n.id) AS targets,
                       (SELECT COUNT(*) FROM (%s) r) AS recipients,
                       (SELECT COUNT(*) FROM (%s) r2 WHERE %s) AS readers
                FROM institution_notices n
                WHERE %s
                """.formatted(NoticeSql.RECIPIENTS, NoticeSql.RECIPIENTS,
                NoticeSql.readBy("r2.id"), where);
    }

    private static ManagedNotice toManaged(io.r2dbc.spi.Readable row) {
        return new ManagedNotice(row.get("id", Long.class), row.get("institution_id", Long.class), row.get("title", String.class),
                row.get("body", String.class), row.get("audience", String.class), row.get("priority", String.class),
                row.get("expires_at", OffsetDateTime.class), row.get("link_url", String.class),
                row.get("attachment_url", String.class), row.get("attachment_name", String.class),
                parseTargets(row.get("targets", String.class)), row.get("created_at", OffsetDateTime.class),
                row.get("updated_at", OffsetDateTime.class), Boolean.TRUE.equals(row.get("expired", Boolean.class)),
                ((Number) row.get("recipients")).longValue(), ((Number) row.get("readers")).longValue());
    }

    static List<Target> parseTargets(String raw) {
        List<Target> targets = new ArrayList<>();
        if (raw != null && !raw.isBlank()) {
            for (String part : raw.split(",")) {
                String[] kv = part.split(":");
                targets.add(new Target(kv[0], Long.valueOf(kv[1])));
            }
        }
        return targets;
    }

    // ── Quem recebe ──────────────────────────────────────────────────────────────────────────────────────────

    public Mono<MyNotices> mine(Long accountId) {
        String sql = """
                SELECT n.id, n.institution_id, i.name AS institution_name, n.title, n.body, n.audience, n.priority,
                       n.expires_at, n.link_url, n.attachment_url, n.attachment_name, n.created_at,
                       %s AS is_read
                FROM institution_notices n JOIN institutions i ON i.id = n.institution_id AND i.deleted_at IS NULL
                WHERE %s
                ORDER BY n.created_at DESC LIMIT %d
                """.formatted(NoticeSql.readBy(":acc"), NoticeSql.visibleTo(":acc"), MY_LIMIT);
        return db.sql(sql).bind("acc", accountId)
                .map((row, meta) -> new MyNotice(row.get("id", Long.class), row.get("institution_id", Long.class),
                        row.get("institution_name", String.class), row.get("title", String.class), row.get("body", String.class),
                        row.get("audience", String.class), row.get("priority", String.class),
                        row.get("expires_at", OffsetDateTime.class), row.get("link_url", String.class),
                        row.get("attachment_url", String.class), row.get("attachment_name", String.class),
                        row.get("created_at", OffsetDateTime.class), Boolean.TRUE.equals(row.get("is_read", Boolean.class))))
                .all().collectList()
                .map(items -> new MyNotices(items, items.stream().filter(n -> !n.read()).count()));
    }

    /** Marca um aviso como lido; 404 se a conta não o vê (outra escola, outro público, retirado) – não se distingue. */
    public Mono<Void> markRead(Long accountId, Long noticeId) {
        return db.sql("""
                        INSERT INTO institution_notice_reads (notice_id, account_id)
                        SELECT n.id, :acc FROM institution_notices n WHERE n.id = :id AND %s
                        ON CONFLICT DO NOTHING
                        """.formatted(NoticeSql.visibleTo(":acc")))
                .bind("acc", accountId).bind("id", noticeId).fetch().rowsUpdated()
                .then(db.sql("SELECT 1 FROM institution_notices n WHERE n.id = :id AND " + NoticeSql.visibleTo(":acc"))
                        .bind("id", noticeId).bind("acc", accountId).fetch().first())
                .switchIfEmpty(Mono.error(ApiException.notFound("Aviso não encontrado")))
                .then();
    }

    public Mono<Void> markAllRead(Long accountId) {
        return db.sql("""
                        INSERT INTO institution_notice_reads (notice_id, account_id)
                        SELECT n.id, :acc FROM institution_notices n WHERE %s
                        ON CONFLICT DO NOTHING
                        """.formatted(NoticeSql.visibleTo(":acc")))
                .bind("acc", accountId).fetch().rowsUpdated().then();
    }

    // ── Regras ───────────────────────────────────────────────────────────────────────────────────────────────

    /** {@code bind} recusa null: o valor ausente vai como parâmetro tipado. */
    private static <T> org.springframework.r2dbc.core.Parameter opt(T value, Class<T> type) {
        return org.springframework.r2dbc.core.Parameter.fromOrEmpty(value, type);
    }

    record Valid(String title, String body, String audience, String priority, OffsetDateTime expiresAt, String link,
                         String attachment, String attachmentName, List<Target> targets) {
    }

    static Valid validate(NoticeRequest r) {
        if (r == null) {
            throw ApiException.badRequest("O aviso é obrigatório");
        }
        String title = NoticeText.plain(r.title(), "Título", NoticeText.TITLE_MAX, true);
        if (title.contains("\n")) {
            throw ApiException.badRequest("O título não pode ter quebras de linha");
        }
        String body = NoticeText.plain(r.body(), "Texto", NoticeText.BODY_MAX, true);
        String audience = r.audience() == null ? "" : r.audience().trim().toUpperCase();
        if (!AUDIENCES.contains(audience)) {
            throw ApiException.badRequest("O público tem de ser TEACHERS, STUDENTS ou BOTH");
        }
        String priority = r.priority() == null || r.priority().isBlank() ? "NORMAL" : r.priority().trim().toUpperCase();
        if (!PRIORITIES.contains(priority)) {
            throw ApiException.badRequest("A prioridade tem de ser NORMAL ou IMPORTANT");
        }
        if (r.expiresAt() != null && !r.expiresAt().isAfter(OffsetDateTime.now())) {
            throw ApiException.badRequest("A validade tem de ser no futuro");
        }
        String attachment = NoticeText.attachment(r.attachmentUrl());
        String attachmentName = attachment == null ? null
                : NoticeText.plain(r.attachmentName(), "Nome do anexo", NoticeText.FILE_NAME_MAX, false);
        Set<Target> targets = new LinkedHashSet<>();
        if (r.targets() != null) {
            for (Target t : r.targets()) {
                String kind = t == null || t.kind() == null ? "" : t.kind().trim().toUpperCase();
                if (!KINDS.contains(kind) || t.refId() == null || t.refId() < 0) {
                    throw ApiException.badRequest("Restrição inválida: use CLASS, COURSE ou GRADE com um número");
                }
                targets.add(new Target(kind, t.refId()));
            }
        }
        if (targets.size() > MAX_TARGETS) {
            throw ApiException.badRequest("No máximo " + MAX_TARGETS + " restrições por aviso");
        }
        return new Valid(title, body, audience, priority, r.expiresAt(), NoticeText.link(r.linkUrl()), attachment, attachmentName,
                new ArrayList<>(targets));
    }

    /** Turmas e cursos têm de ser desta escola; o 422 é o mesmo para «não existe» e «é de outra escola». */
    private Mono<Void> checkTargets(Long institutionId, List<Target> targets) {
        return reactor.core.publisher.Flux.fromIterable(targets).concatMap(t -> {
            String sql = switch (t.kind()) {
                case "CLASS" -> "SELECT 1 FROM classes WHERE id = :ref AND institution_id = :i AND deleted_at IS NULL";
                case "COURSE" -> "SELECT 1 FROM classes WHERE course_id = :ref AND institution_id = :i AND deleted_at IS NULL LIMIT 1";
                default -> "SELECT 1 FROM classes WHERE grade = :ref AND institution_id = :i AND deleted_at IS NULL LIMIT 1";
            };
            return db.sql(sql).bind("ref", t.kind().equals("GRADE") ? (Object) t.refId().intValue() : t.refId()).bind("i", institutionId)
                    .fetch().first()
                    .switchIfEmpty(Mono.error(ApiException.unprocessableEntity("Restrição fora desta escola")));
        }).then();
    }

    private Mono<Void> saveTargets(Long noticeId, List<Target> targets) {
        return reactor.core.publisher.Flux.fromIterable(targets)
                .concatMap(t -> db.sql("INSERT INTO institution_notice_targets (notice_id, kind, ref_id) VALUES (:n, :k, :r)")
                        .bind("n", noticeId).bind("k", t.kind()).bind("r", t.refId()).fetch().rowsUpdated())
                .then();
    }

    private Mono<Void> audit(Long noticeId, Long accountId, String action) {
        return db.sql("INSERT INTO institution_notice_audit (notice_id, account_id, action) VALUES (:n, :a, :act)")
                .bind("n", noticeId).bind("a", accountId).bind("act", action).fetch().rowsUpdated().then();
    }

    /** A escola do aviso, se a conta a gere e o aviso ainda não foi retirado; senão 404. */
    private Mono<Long> loadOwnedInstitution(Long accountId, boolean admin, Long noticeId) {
        return db.sql("SELECT institution_id FROM institution_notices WHERE id = :id AND withdrawn_at IS NULL")
                .bind("id", noticeId).map((row, meta) -> row.get("institution_id", Long.class)).one()
                .flatMap(inst -> requireManager(accountId, admin, inst).thenReturn(inst))
                .switchIfEmpty(Mono.error(ApiException.notFound("Aviso não encontrado")));
    }

    Mono<Void> requireManager(Long accountId, boolean admin, Long institutionId) {
        if (institutionId == null) {
            return Mono.error(ApiException.notFound("Escola não encontrada"));
        }
        String sql = admin
                ? "SELECT 1 FROM institutions WHERE id = :i AND deleted_at IS NULL"
                : "SELECT 1 FROM institution_coordinators c JOIN institutions i ON i.id = c.institution_id AND i.deleted_at IS NULL "
                        + "WHERE c.institution_id = :i AND c.account_id = :a";
        DatabaseClient.GenericExecuteSpec spec = db.sql(sql).bind("i", institutionId);
        if (!admin) {
            spec = spec.bind("a", accountId);
        }
        return spec.fetch().first().switchIfEmpty(Mono.error(ApiException.notFound("Escola não encontrada"))).then();
    }
}
