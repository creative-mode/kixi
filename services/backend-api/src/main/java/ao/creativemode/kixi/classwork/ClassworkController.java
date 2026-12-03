package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkDtos.AssessmentRequest;
import ao.creativemode.kixi.classwork.ClassworkDtos.AssessmentView;
import ao.creativemode.kixi.classwork.ClassworkDtos.AssignmentView;
import ao.creativemode.kixi.classwork.ClassworkDtos.FileView;
import ao.creativemode.kixi.classwork.ClassworkDtos.MaterialRequest;
import ao.creativemode.kixi.classwork.ClassworkDtos.MaterialView;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentView;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.multipart.FilePart;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Materiais e notas de turma, do lado de quem ensina (kixi#classwork). A rota deixa entrar ADMIN, TEACHER e COORDINATOR
 * (o coordenador só lê); quem pode mexer em quê decide-se por atribuição em {@link ClassworkAccess}.
 */
@RestController
@RequestMapping("/api/v1/classwork")
public class ClassworkController {

    private final ClassworkAccess access;
    private final MaterialService materials;
    private final AssessmentService assessments;
    private final MaterialFileService files;

    public ClassworkController(ClassworkAccess access, MaterialService materials, AssessmentService assessments, MaterialFileService files) {
        this.access = access;
        this.materials = materials;
        this.assessments = assessments;
        this.files = files;
    }

    @GetMapping("/assignments")
    public Flux<AssignmentView> assignments() {
        return access.actor().flatMapMany(access::assignments);
    }

    @GetMapping("/assignments/{id}/students")
    public Flux<StudentView> students(@PathVariable Long id) {
        return access.actor().flatMap(actor -> access.scope(actor, id, false)).flatMapMany(access::students);
    }

    // ---- materiais ----

    @GetMapping("/materials")
    public Flux<MaterialView> materials(@RequestParam Long assignmentId) {
        return access.actor().flatMapMany(actor -> materials.list(actor, assignmentId));
    }

    @GetMapping("/materials/{id}")
    public Mono<MaterialView> material(@PathVariable Long id) {
        return access.actor().flatMap(actor -> materials.get(actor, id));
    }

    @PostMapping("/materials")
    public Mono<ResponseEntity<MaterialView>> createMaterial(@RequestBody MaterialRequest body) {
        return access.actor().flatMap(actor -> materials.create(actor, body)).map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    @PutMapping("/materials/{id}")
    public Mono<MaterialView> updateMaterial(@PathVariable Long id, @RequestBody MaterialRequest body) {
        return access.actor().flatMap(actor -> materials.update(actor, id, body));
    }

    @DeleteMapping("/materials/{id}")
    public Mono<ResponseEntity<Void>> deleteMaterial(@PathVariable Long id) {
        return access.actor().flatMap(actor -> materials.delete(actor, id)).thenReturn(ResponseEntity.<Void>noContent().build());
    }

    // ---- ficheiros ----

    @PostMapping(value = "/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public Mono<ResponseEntity<FileView>> upload(@RequestPart("file") FilePart file) {
        return access.actor().flatMap(actor -> readBytes(file).flatMap(bytes -> files.upload(actor, file.filename(), bytes)))
                .map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    @GetMapping("/files/{id}")
    public Mono<ResponseEntity<byte[]>> download(@PathVariable Long id) {
        return access.actor().flatMap(actor -> files.forStaff(actor, id)).map(ClassworkController::fileResponse);
    }

    // ---- avaliações ----

    @GetMapping("/assessments")
    public Flux<AssessmentView> assessments(@RequestParam Long assignmentId) {
        return access.actor().flatMapMany(actor -> assessments.list(actor, assignmentId));
    }

    @GetMapping("/assessments/{id}")
    public Mono<AssessmentView> assessment(@PathVariable Long id) {
        return access.actor().flatMap(actor -> assessments.get(actor, id));
    }

    @PostMapping("/assessments")
    public Mono<ResponseEntity<AssessmentView>> createAssessment(@RequestBody AssessmentRequest body) {
        return access.actor().flatMap(actor -> assessments.create(actor, body)).map(view -> ResponseEntity.status(HttpStatus.CREATED).body(view));
    }

    @PutMapping("/assessments/{id}")
    public Mono<AssessmentView> updateAssessment(@PathVariable Long id, @RequestBody AssessmentRequest body) {
        return access.actor().flatMap(actor -> assessments.update(actor, id, body));
    }

    @DeleteMapping("/assessments/{id}")
    public Mono<ResponseEntity<Void>> deleteAssessment(@PathVariable Long id) {
        return access.actor().flatMap(actor -> assessments.delete(actor, id)).thenReturn(ResponseEntity.<Void>noContent().build());
    }

    // ---- partilhado com a rota do aluno ----

    static Mono<byte[]> readBytes(FilePart file) {
        return DataBufferUtils.join(file.content(), (int) ClassworkFileSniffer.MAX_BYTES).map(buffer -> {
            try {
                byte[] bytes = new byte[buffer.readableByteCount()];
                buffer.read(bytes);
                return bytes;
            } finally {
                DataBufferUtils.release((DataBuffer) buffer);
            }
        }).onErrorMap(DataBufferLimitException.class, e -> ApiException.badRequest("A file can be at most 15 MB"))
                .switchIfEmpty(Mono.error(ApiException.badRequest("The file is empty")));
    }

    /** Sempre como anexo e sem sniffing: o navegador guarda o ficheiro, não o executa na origem da aplicação. */
    static ResponseEntity<byte[]> fileResponse(MaterialFileService.Download download) {
        String encoded = java.net.URLEncoder.encode(download.name(), StandardCharsets.UTF_8).replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(download.mimeType()))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename*=UTF-8''" + encoded)
                .header("X-Content-Type-Options", "nosniff")
                .header("Content-Security-Policy", "sandbox; default-src 'none'")
                .header(HttpHeaders.CACHE_CONTROL, "private, no-store")
                .body(download.content());
    }
}
