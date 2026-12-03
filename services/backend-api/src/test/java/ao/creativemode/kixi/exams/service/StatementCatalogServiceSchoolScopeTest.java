package ao.creativemode.kixi.exams.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ao.creativemode.kixi.exams.dto.statement.StatementCatalogFilter;
import ao.creativemode.kixi.exams.repository.StatementCatalogRepository;
import ao.creativemode.kixi.exams.repository.StatementCatalogRepository.Criteria;
import ao.creativemode.kixi.institutions.repository.EnrollmentCatalogQuery.CatalogAffiliation;
import ao.creativemode.kixi.institutions.service.MeService;
import ao.creativemode.kixi.shared.exception.ApiException;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** kixi#674: {@code scope=school} is the strict scope behind the student's "Provas" tab. */
class StatementCatalogServiceSchoolScopeTest {

    private final StatementCatalogRepository repository = mock(StatementCatalogRepository.class);
    private final MeService meService = mock(MeService.class);
    private final StatementCatalogService service = new StatementCatalogService(repository, meService);

    private static StatementCatalogFilter filter(Long institutionId, String scope) {
        return new StatementCatalogFilter(institutionId, null, null, null, null, null, null, null, null, scope, "recent", 0, 10);
    }

    @Test
    void aStudentWithASchoolIsKeptInsideItEvenWhenTheyNameAnotherOne() {
        when(meService.getCatalogAffiliation(5L)).thenReturn(Mono.just(new CatalogAffiliation(11L, 3L, 4L)));
        when(repository.findPageWithTotal(any())).thenReturn(Flux.empty());
        when(repository.count(any())).thenReturn(Mono.just(0L));
        when(repository.countQuestions(any())).thenReturn(Mono.just(java.util.Map.of()));

        StepVerifier.create(service.catalog(filter(99L, "school"), 5L)).expectNextCount(1).verifyComplete();

        ArgumentCaptor<Criteria> captor = ArgumentCaptor.forClass(Criteria.class);
        verify(repository).findPageWithTotal(captor.capture());
        assertThat(captor.getValue().institutionId()).isEqualTo(11L);
    }

    @Test
    void withoutASchoolTheStrictScopeIsEmptyNotEverySchool() {
        when(meService.getCatalogAffiliation(5L)).thenReturn(Mono.just(CatalogAffiliation.NONE));

        StepVerifier.create(service.catalog(filter(null, "school"), 5L))
                .assertNext(page -> {
                    assertThat(page.content()).isEmpty();
                    assertThat(page.totalElements()).isZero();
                })
                .verifyComplete();
        verify(repository, never()).findPageWithTotal(any());
    }

    @Test
    void theGeneralListStillCoversEverySchool() {
        when(meService.getCatalogAffiliation(5L)).thenReturn(Mono.just(new CatalogAffiliation(11L, 3L, 4L)));
        when(repository.findPageWithTotal(any())).thenReturn(Flux.empty());
        when(repository.count(any())).thenReturn(Mono.just(0L));
        when(repository.countQuestions(any())).thenReturn(Mono.just(java.util.Map.of()));

        StepVerifier.create(service.catalog(filter(null, "all"), 5L)).expectNextCount(1).verifyComplete();

        ArgumentCaptor<Criteria> captor = ArgumentCaptor.forClass(Criteria.class);
        verify(repository).findPageWithTotal(captor.capture());
        assertThat(captor.getValue().institutionId()).isNull();
    }

    @Test
    void anUnknownScopeIsRefused() {
        StepVerifier.create(service.catalog(filter(null, "world"), 5L)).expectError(ApiException.class).verify();
    }
}
