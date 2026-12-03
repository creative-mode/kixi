package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkAccess.Actor;
import ao.creativemode.kixi.classwork.ClassworkAccess.Scope;
import ao.creativemode.kixi.classwork.ClassworkDtos.FileView;
import ao.creativemode.kixi.classwork.ClassworkDtos.LinkItem;
import ao.creativemode.kixi.classwork.ClassworkDtos.MaterialRequest;
import ao.creativemode.kixi.classwork.ClassworkDtos.MaterialView;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentMaterial;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentView;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.storage.ImageStorage;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URISyntaxException;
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
 * Materiais de turma: ficheiros, ligações e uma nota curta, para a turma inteira ({@code CLASS}) ou para alunos
 * escolhidos ({@code STUDENTS}). O professor só mexe nos das suas atribuições; o aluno só lê o que lhe cabe.
 */
@Service
public class MaterialService {

    static final int MAX_FILES = 5;
    static final int MAX_LINKS = 5;
    static final int MAX_RECIPIENTS = 300;
    private static final TypeReference<List<LinkItem>> LINKS = new TypeReference<>() {
    };

    private final DatabaseClient db;
    private final ClassworkAccess access;
    private final ObjectMapper mapper;
    private final ImageStorage storage;

    public MaterialService(DatabaseClient db, ClassworkAccess access, ObjectMapper mapper, ImageStorage storage) {
        this.db = db;
        this.access = access;
        this.mapper = mapper;
        this.storage = storage;
    }

    // ---- professor ----

    public Flux<MaterialView> list(Actor actor, Long assignmentId) {
        return access.scope(actor, assignmentId, false).flatMapMany(scope -> teacherViews(
                "m.assignment_id = :a AND m.deleted_at IS NULL", Map.of("a", scope.assignmentId())));
    }

    public Mono<MaterialView> get(Actor actor, Long id) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, false))
                .flatMap(scope -> teacherViews("m.id = :id AND m.deleted_at IS NULL", Map.of("id", id)).next());
    }

    @Transactional
    public Mono<MaterialView> create(Actor actor, MaterialRequest request) {
        return access.scope(actor, request.assignmentId(), true).flatMap(scope -> {
            Draft draft = Draft.of(request, mapper);
            return access.requireEnrolled(scope, draft.recipients()).then(db.sql("""
                    INSERT INTO class_materials (assignment_id, class_id, subject_id, school_year_id, audience, title, links, created_by)
                    VALUES (:as, :c, :s, :y, :aud, :t, CAST(:l AS jsonb), :by) RETURNING id
                    """).bind("as", scope.assignmentId()).bind("c", scope.classId()).bind("s", scope.subjectId())
                    .bind("y", scope.schoolYearId()).bind("aud", draft.audience()).bind("t", draft.title())
                    .bind("l", draft.linksJson()).bind("by", actor.accountId())
                    .map((row, meta) -> row.get("id", Long.class)).one())
                    .flatMap(id -> fixNote(id, draft).then(attach(id, actor.accountId(), draft.fileIds()))
                            .then(replaceRecipients(id, draft)).thenReturn(id));
        }).flatMap(id -> teacherViews("m.id = :id", Map.of("id", id)).next());
    }

    @Transactional
    public Mono<MaterialView> update(Actor actor, Long id, MaterialRequest request) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, true)).flatMap(scope -> {
            Draft draft = Draft.of(request, mapper);
            return access.requireEnrolled(scope, draft.recipients())
                    .then(db.sql("""
                            UPDATE class_materials SET audience = :aud, title = :t, links = CAST(:l AS jsonb), updated_by = :by,
                                   updated_at = CURRENT_TIMESTAMP WHERE id = :id AND deleted_at IS NULL
                            """).bind("aud", draft.audience()).bind("t", draft.title()).bind("l", draft.linksJson())
                            .bind("by", actor.accountId()).bind("id", id).fetch().rowsUpdated())
                    .then(fixNote(id, draft))
                    .then(removeFilesNotIn(id, draft.fileIds()))
                    .then(attach(id, actor.accountId(), draft.fileIds()))
                    .then(replaceRecipients(id, draft))
                    .thenReturn(id);
        }).flatMap(done -> teacherViews("m.id = :id", Map.of("id", id)).next());
    }

    /** Retira o material (o aluno deixa de o ver na hora). Os ficheiros saem do armazenamento. */
    @Transactional
    public Mono<Void> delete(Actor actor, Long id) {
        return owningAssignment(id).flatMap(assignment -> access.scope(actor, assignment, true))
                .then(db.sql("UPDATE class_materials SET deleted_at = CURRENT_TIMESTAMP, updated_by = :by WHERE id = :id AND deleted_at IS NULL")
                        .bind("by", actor.accountId()).bind("id", id).fetch().rowsUpdated())
                .then(removeFilesNotIn(id, List.of()));
    }

    private Mono<Long> owningAssignment(Long id) {
        return db.sql("SELECT assignment_id FROM class_materials WHERE id = :id AND deleted_at IS NULL").bind("id", id)
                .map((row, meta) -> row.get(0, Long.class)).one()
                .switchIfEmpty(Mono.error(ApiException.notFound("Material not found")));
    }

    private Mono<Void> fixNote(Long id, Draft draft) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("UPDATE class_materials SET note = :n WHERE id = :id").bind("id", id);
        spec = draft.note() == null ? spec.bindNull("n", String.class) : spec.bind("n", draft.note());
        return spec.fetch().rowsUpdated().then();
    }

    /** Liga os ficheiros enviados pelo próprio autor e ainda soltos; qualquer outro id é recusado. */
    private Mono<Void> attach(Long materialId, Long author, List<Long> fileIds) {
        if (fileIds.isEmpty()) {
            return Mono.empty();
        }
        return db.sql("""
                UPDATE class_material_files SET material_id = :m WHERE id IN (:ids) AND (material_id = :m OR (material_id IS NULL AND uploaded_by = :by))
                """).bind("m", materialId).bind("ids", fileIds).bind("by", author).fetch().rowsUpdated()
                .flatMap(n -> n == fileIds.size() ? Mono.<Void>empty() : Mono.error(ApiException.badRequest("Some files are unknown or not yours")));
    }

    private Mono<Void> removeFilesNotIn(Long materialId, List<Long> keep) {
        String where = "material_id = :m" + (keep.isEmpty() ? "" : " AND id NOT IN (:keep)");
        DatabaseClient.GenericExecuteSpec select = db.sql("SELECT id, storage_key FROM class_material_files WHERE " + where).bind("m", materialId);
        if (!keep.isEmpty()) {
            select = select.bind("keep", keep);
        }
        return select.map((row, meta) -> Map.entry(row.get("id", Long.class), row.get("storage_key", String.class))).all().collectList()
                .flatMap(gone -> gone.isEmpty() ? Mono.<Void>empty()
                        : db.sql("DELETE FROM class_material_files WHERE id IN (:ids)").bind("ids", gone.stream().map(Map.Entry::getKey).toList())
                                .fetch().rowsUpdated()
                                .thenMany(Flux.fromIterable(gone).concatMap(entry -> storage.delete(entry.getValue()).onErrorResume(e -> Mono.empty()))).then());
    }

    private Mono<Void> replaceRecipients(Long id, Draft draft) {
        Mono<Void> clear = db.sql("DELETE FROM class_material_recipients WHERE material_id = :m").bind("m", id).fetch().rowsUpdated().then();
        return clear.thenMany(Flux.fromIterable(draft.recipients()).concatMap(account ->
                db.sql("INSERT INTO class_material_recipients (material_id, account_id) VALUES (:m, :a)").bind("m", id).bind("a", account)
                        .fetch().rowsUpdated())).then();
    }

    // ---- aluno ----

    /** Os materiais que cabem ao aluno: os da sua turma (coletivos) e os que lhe foram dirigidos. Mais recentes primeiro. */
    public Flux<StudentMaterial> forStudent(Long accountId) {
        return rows(visibleToStudent("m.deleted_at IS NULL"), Map.of("acc", accountId), true).map(row -> new StudentMaterial(row.id(),
                row.classId(), row.subjectId(), row.subjectName(), row.title(), row.note(), row.links(), row.files(), row.author(),
                row.createdAt(), row.updatedAt()));
    }

    static String visibleToStudent(String extra) {
        return "(" + extra + ") AND ((m.audience = 'CLASS' AND EXISTS (SELECT 1 FROM enrollments e WHERE e.account_id = :acc AND e.class_id = m.class_id"
                + " AND e.school_year_id = m.school_year_id AND e.status = 'ACTIVE' AND e.deleted_at IS NULL))"
                + " OR (m.audience = 'STUDENTS' AND EXISTS (SELECT 1 FROM class_material_recipients r WHERE r.material_id = m.id AND r.account_id = :acc)))";
    }

    // ---- leitura ----

    private record Row(Long id, Long assignmentId, Long classId, String className, Long subjectId, String subjectName, String audience,
            String title, String note, List<LinkItem> links, List<FileView> files, String author, String createdAt, String updatedAt) {
    }

    private Flux<MaterialView> teacherViews(String where, Map<String, Object> params) {
        return rows(where, params, false).collectList().flatMapMany(list -> {
            if (list.isEmpty()) {
                return Flux.<MaterialView>empty();
            }
            List<Long> ids = list.stream().map(Row::id).toList();
            return db.sql("""
                    SELECT r.material_id, r.account_id, u.first_name, u.last_name FROM class_material_recipients r
                    JOIN users u ON u.account_id = r.account_id WHERE r.material_id IN (:ids) ORDER BY u.first_name, u.last_name
                    """).bind("ids", ids)
                    .map((row, meta) -> Map.entry(row.get("material_id", Long.class),
                            new StudentView(row.get("account_id", Long.class), row.get("first_name", String.class) + " " + row.get("last_name", String.class))))
                    .all().collectList().flatMapMany(recipients -> {
                        Map<Long, List<StudentView>> byMaterial = new LinkedHashMap<>();
                        recipients.forEach(entry -> byMaterial.computeIfAbsent(entry.getKey(), k -> new ArrayList<>()).add(entry.getValue()));
                        return Flux.fromIterable(list).map(row -> new MaterialView(row.id(), row.assignmentId(), row.classId(), row.className(),
                                row.subjectId(), row.subjectName(), row.audience(), row.title(), row.note(), row.links(), row.files(),
                                byMaterial.getOrDefault(row.id(), List.of()), row.author(), row.createdAt(), row.updatedAt()));
                    });
        });
    }

    private Flux<Row> rows(String where, Map<String, Object> params, boolean student) {
        DatabaseClient.GenericExecuteSpec spec = db.sql("""
                SELECT m.id, m.assignment_id, m.class_id, c.grade, c.code, m.subject_id, s.name AS subject_name, m.audience, m.title, m.note,
                       CAST(m.links AS text) AS links, m.created_at, m.updated_at, COALESCE(u.first_name || ' ' || u.last_name, 'Professor') AS author
                FROM class_materials m
                JOIN classes c ON c.id = m.class_id
                JOIN subjects s ON s.id = m.subject_id
                LEFT JOIN users u ON u.account_id = m.created_by
                WHERE""" + " " + where + " ORDER BY m.created_at DESC, m.id DESC");
        for (Map.Entry<String, Object> param : params.entrySet()) {
            spec = spec.bind(param.getKey(), param.getValue());
        }
        return spec.map((row, meta) -> new Object[] {row.get("id", Long.class), row.get("assignment_id", Long.class), row.get("class_id", Long.class),
                        ClassworkAccess.className(row.get("grade", Integer.class), row.get("code", String.class)), row.get("subject_id", Long.class),
                        row.get("subject_name", String.class), row.get("audience", String.class), row.get("title", String.class),
                        row.get("note", String.class), row.get("links", String.class), row.get("created_at", OffsetDateTime.class),
                        row.get("updated_at", OffsetDateTime.class), row.get("author", String.class)})
                .all().collectList().flatMapMany(raw -> {
                    if (raw.isEmpty()) {
                        return Flux.<Row>empty();
                    }
                    return filesOf(raw.stream().map(r -> (Long) r[0]).toList()).flatMapMany(files -> Flux.fromIterable(raw).map(r -> new Row(
                            (Long) r[0], (Long) r[1], (Long) r[2], (String) r[3], (Long) r[4], (String) r[5], (String) r[6], (String) r[7],
                            (String) r[8], parseLinks((String) r[9]), files.getOrDefault((Long) r[0], List.of()), (String) r[12],
                            String.valueOf(r[10]), String.valueOf(r[11]))));
                });
    }

    private Mono<Map<Long, List<FileView>>> filesOf(List<Long> materialIds) {
        return db.sql("SELECT id, material_id, file_name, mime_type, size_bytes FROM class_material_files WHERE material_id IN (:ids) ORDER BY id")
                .bind("ids", materialIds)
                .map((row, meta) -> Map.entry(row.get("material_id", Long.class), new FileView(row.get("id", Long.class),
                        row.get("file_name", String.class), row.get("mime_type", String.class), row.get("size_bytes", Long.class))))
                .all().collectList().map(entries -> {
                    Map<Long, List<FileView>> byMaterial = new LinkedHashMap<>();
                    entries.forEach(entry -> byMaterial.computeIfAbsent(entry.getKey(), k -> new ArrayList<>()).add(entry.getValue()));
                    return byMaterial;
                });
    }

    private List<LinkItem> parseLinks(String json) {
        try {
            return json == null ? List.of() : mapper.readValue(json, LINKS);
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }

    // ---- validação ----

    /** O pedido já validado e normalizado: nada daqui para baixo volta a confiar no que o cliente mandou. */
    record Draft(String audience, String title, String note, List<LinkItem> links, List<Long> fileIds, Set<Long> recipients, String linksJson) {

        static Draft of(MaterialRequest request, ObjectMapper mapper) {
            String title = request.title() == null ? "" : request.title().trim();
            if (title.isEmpty() || title.length() > 160) {
                throw ApiException.badRequest("The title is required and can have at most 160 characters");
            }
            String note = request.note() == null || request.note().isBlank() ? null : request.note().trim();
            if (note != null && note.length() > 1000) {
                throw ApiException.badRequest("The note can have at most 1000 characters");
            }
            String audience = request.audience() == null ? "" : request.audience().trim().toUpperCase(Locale.ROOT);
            if (!audience.equals("CLASS") && !audience.equals("STUDENTS")) {
                throw ApiException.badRequest("audience must be CLASS or STUDENTS");
            }
            Set<Long> recipients = new LinkedHashSet<>(request.studentIds() == null ? List.of() : request.studentIds());
            if (recipients.contains(null)) {
                throw ApiException.badRequest("Invalid student id");
            }
            if (audience.equals("STUDENTS") && (recipients.isEmpty() || recipients.size() > MAX_RECIPIENTS)) {
                throw ApiException.badRequest("Choose between 1 and " + MAX_RECIPIENTS + " students");
            }
            if (audience.equals("CLASS")) {
                recipients = Set.of();
            }
            List<LinkItem> links = new ArrayList<>();
            for (LinkItem link : request.links() == null ? List.<LinkItem>of() : request.links()) {
                links.add(cleanLink(link));
            }
            if (links.size() > MAX_LINKS) {
                throw ApiException.badRequest("At most " + MAX_LINKS + " links");
            }
            List<Long> rawFiles = request.fileIds() == null ? new ArrayList<Long>() : new ArrayList<>(request.fileIds());
            if (rawFiles.contains(null)) {
                throw ApiException.badRequest("Invalid file id");
            }
            List<Long> fileIds = rawFiles.stream().distinct().toList();
            if (fileIds.size() > MAX_FILES) {
                throw ApiException.badRequest("At most " + MAX_FILES + " files");
            }
            if (note == null && links.isEmpty() && fileIds.isEmpty()) {
                throw ApiException.badRequest("Add a file, a link or a note");
            }
            try {
                return new Draft(audience, title, note, links, fileIds, recipients, mapper.writeValueAsString(links));
            } catch (JsonProcessingException ex) {
                throw ApiException.badRequest("Invalid links");
            }
        }

        /** Só {@code http} e {@code https}, com anfitrião, sem credenciais no endereço. */
        static LinkItem cleanLink(LinkItem link) {
            String raw = link == null || link.url() == null ? "" : link.url().trim();
            try {
                URI uri = new URI(raw);
                String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
                if (raw.length() > 500 || !(scheme.equals("http") || scheme.equals("https")) || uri.getHost() == null || uri.getUserInfo() != null) {
                    throw ApiException.badRequest("Links must be http or https addresses");
                }
            } catch (URISyntaxException ex) {
                throw ApiException.badRequest("Links must be http or https addresses");
            }
            String label = link.label() == null || link.label().isBlank() ? null : link.label().trim();
            if (label != null && label.length() > 80) {
                throw ApiException.badRequest("A link label can have at most 80 characters");
            }
            return new LinkItem(raw, label);
        }
    }
}
