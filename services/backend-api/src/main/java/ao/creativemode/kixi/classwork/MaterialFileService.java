package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkAccess.Actor;
import ao.creativemode.kixi.classwork.ClassworkDtos.FileView;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.ApiAbuseRateLimiter;
import ao.creativemode.kixi.shared.storage.ImageStorage;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** Envio e descarga dos ficheiros dos materiais. O armazenamento é o dos uploads existentes; o acesso é sempre por aqui. */
@Service
public class MaterialFileService {

    /** Os bytes de um ficheiro para a resposta. */
    public record Download(byte[] content, String mimeType, String name) {
    }

    private record Meta(Long materialId, Long uploadedBy, String key, String name, String mime) {
    }

    private final DatabaseClient db;
    private final ImageStorage storage;
    private final ClassworkAccess access;
    private final ApiAbuseRateLimiter rateLimiter;

    public MaterialFileService(DatabaseClient db, ImageStorage storage, ClassworkAccess access, ApiAbuseRateLimiter rateLimiter) {
        this.db = db;
        this.storage = storage;
        this.access = access;
        this.rateLimiter = rateLimiter;
    }

    /** Valida o conteúdo real, guarda sob uma chave aleatória (o nome do cliente nunca entra na chave) e devolve o registo solto. */
    public Mono<FileView> upload(Actor actor, String originalName, byte[] bytes) {
        return rateLimiter.checkUpload(actor.accountId()).then(Mono.defer(() -> {
            if (!actor.admin() && !actor.teacher()) {
                return Mono.<FileView>error(ApiException.forbidden("Only teachers can upload class materials"));
            }
            ClassworkFileSniffer.Detected detected = ClassworkFileSniffer.detect(originalName, bytes);
            String key = "materials/" + UUID.randomUUID() + "." + detected.extension();
            String name = ClassworkFileSniffer.safeName(originalName);
            return storage.put(key, MediaType.parseMediaType(detected.mimeType()), bytes)
                    .then(db.sql("""
                            INSERT INTO class_material_files (uploaded_by, storage_key, file_name, mime_type, size_bytes)
                            VALUES (:u, :k, :n, :m, :s) RETURNING id
                            """).bind("u", actor.accountId()).bind("k", key).bind("n", name).bind("m", detected.mimeType())
                            .bind("s", (long) bytes.length).map((row, meta) -> row.get("id", Long.class)).one())
                    .map(id -> new FileView(id, name, detected.mimeType(), bytes.length));
        }));
    }

    /** Descarga para a equipa: quem enviou o ficheiro (solto) ou quem pode ler a atribuição do material. */
    public Mono<Download> forStaff(Actor actor, Long fileId) {
        return meta(fileId).flatMap(meta -> {
            if (meta.materialId() == null) {
                return meta.uploadedBy().equals(actor.accountId()) ? Mono.just(meta) : Mono.<Meta>error(ApiException.notFound("File not found"));
            }
            return db.sql("SELECT assignment_id FROM class_materials WHERE id = :m AND deleted_at IS NULL").bind("m", meta.materialId())
                    .map((row, m) -> row.get(0, Long.class)).one()
                    .switchIfEmpty(Mono.error(ApiException.notFound("File not found")))
                    .flatMap(assignment -> access.scope(actor, assignment, false)).thenReturn(meta);
        }).flatMap(this::read);
    }

    /** Descarga para o aluno: só se o material lhe cabe (a turma dele ou dirigido a ele). Qualquer outro caso é 404. */
    public Mono<Download> forStudent(Long accountId, Long fileId) {
        return db.sql("SELECT f.id FROM class_material_files f JOIN class_materials m ON m.id = f.material_id WHERE f.id = :f AND "
                        + MaterialService.visibleToStudent("m.deleted_at IS NULL"))
                .bind("f", fileId).bind("acc", accountId).map((row, meta) -> row.get(0, Long.class)).one()
                .switchIfEmpty(Mono.error(ApiException.notFound("File not found")))
                .then(meta(fileId)).flatMap(this::read);
    }

    private Mono<Meta> meta(Long fileId) {
        return db.sql("SELECT material_id, uploaded_by, storage_key, file_name, mime_type FROM class_material_files WHERE id = :id").bind("id", fileId)
                .map((row, m) -> new Meta(row.get("material_id", Long.class), row.get("uploaded_by", Long.class), row.get("storage_key", String.class),
                        row.get("file_name", String.class), row.get("mime_type", String.class))).one()
                .switchIfEmpty(Mono.error(ApiException.notFound("File not found")));
    }

    private Mono<Download> read(Meta meta) {
        return storage.get(meta.key()).map(bytes -> new Download(bytes, meta.mime(), meta.name()))
                .onErrorMap(e -> !(e instanceof ApiException), e -> ApiException.notFound("File not found"));
    }

}
