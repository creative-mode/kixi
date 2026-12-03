package ao.creativemode.kixi.classwork;

import ao.creativemode.kixi.classwork.ClassworkDtos.StudentGrade;
import ao.creativemode.kixi.classwork.ClassworkDtos.StudentMaterial;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * O que o aluno recebe do professor: os materiais que lhe cabem e as suas notas. O filtro é sempre a conta do token,
 * nunca um id vindo no pedido, por isso não há caminho para ver o que é de outro aluno.
 */
@RestController
@RequestMapping("/api/v1/me/classwork")
public class MeClassworkController {

    private final CurrentAccountService current;
    private final MaterialService materials;
    private final AssessmentService assessments;
    private final MaterialFileService files;

    public MeClassworkController(CurrentAccountService current, MaterialService materials, AssessmentService assessments, MaterialFileService files) {
        this.current = current;
        this.materials = materials;
        this.assessments = assessments;
        this.files = files;
    }

    @GetMapping("/materials")
    public Flux<StudentMaterial> materials() {
        return current.requiredAccountId().flatMapMany(materials::forStudent);
    }

    @GetMapping("/grades")
    public Flux<StudentGrade> grades() {
        return current.requiredAccountId().flatMapMany(assessments::forStudent);
    }

    @GetMapping("/files/{id}")
    public Mono<ResponseEntity<byte[]>> file(@PathVariable Long id) {
        return current.requiredAccountId().flatMap(account -> files.forStudent(account, id)).map(ClassworkController::fileResponse);
    }
}
