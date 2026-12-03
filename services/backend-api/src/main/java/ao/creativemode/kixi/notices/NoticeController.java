package ao.creativemode.kixi.notices;

import ao.creativemode.kixi.notices.NoticeDtos.InstitutionRef;
import ao.creativemode.kixi.notices.NoticeDtos.ManagedNotice;
import ao.creativemode.kixi.notices.NoticeDtos.MyNotices;
import ao.creativemode.kixi.notices.NoticeDtos.NoticeRequest;
import ao.creativemode.kixi.notices.NoticeDtos.Options;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Avisos da escola. {@code /api/v1/notices} é de quem gere (COORDINATOR da escola ou ADMIN; a regra de segurança só
 * deixa entrar estes papéis e o serviço confirma a escola); {@code /api/v1/me/notices} é de quem recebe.
 */
@RestController
public class NoticeController {

    private final NoticeService service;
    private final CurrentAccountService currentAccount;

    public NoticeController(NoticeService service, CurrentAccountService currentAccount) {
        this.service = service;
        this.currentAccount = currentAccount;
    }

    @GetMapping("/api/v1/notices/institutions")
    public Mono<List<InstitutionRef>> institutions() {
        return who().flatMap(w -> service.managedInstitutions(w.accountId(), w.admin()));
    }

    @GetMapping("/api/v1/notices/options")
    public Mono<Options> options(@RequestParam Long institutionId) {
        return who().flatMap(w -> service.options(w.accountId(), w.admin(), institutionId));
    }

    @GetMapping("/api/v1/notices")
    public Mono<List<ManagedNotice>> list(@RequestParam Long institutionId) {
        return who().flatMap(w -> service.listManaged(w.accountId(), w.admin(), institutionId));
    }

    @PostMapping("/api/v1/notices")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<ManagedNotice> create(@RequestBody NoticeRequest request) {
        return who().flatMap(w -> service.create(w.accountId(), w.admin(), request));
    }

    @PutMapping("/api/v1/notices/{id}")
    public Mono<ManagedNotice> update(@PathVariable Long id, @RequestBody NoticeRequest request) {
        return who().flatMap(w -> service.update(w.accountId(), w.admin(), id, request));
    }

    @DeleteMapping("/api/v1/notices/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> withdraw(@PathVariable Long id) {
        return who().flatMap(w -> service.withdraw(w.accountId(), w.admin(), id));
    }

    @GetMapping("/api/v1/me/notices")
    public Mono<MyNotices> mine() {
        return currentAccount.requiredAccountId().flatMap(service::mine);
    }

    @PostMapping("/api/v1/me/notices/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> readAll() {
        return currentAccount.requiredAccountId().flatMap(service::markAllRead);
    }

    @PostMapping("/api/v1/me/notices/{id}/read")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public Mono<Void> read(@PathVariable Long id) {
        return currentAccount.requiredAccountId().flatMap(account -> service.markRead(account, id));
    }

    private record Who(Long accountId, boolean admin) {
    }

    private Mono<Who> who() {
        return Mono.zip(currentAccount.requiredAccountId(), currentAccount.hasAnyRole("ADMIN"))
                .map(t -> new Who(t.getT1(), t.getT2()));
    }
}
