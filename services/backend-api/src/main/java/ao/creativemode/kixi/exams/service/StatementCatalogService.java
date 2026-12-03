package ao.creativemode.kixi.exams.service;

import ao.creativemode.kixi.exams.dto.statement.CatalogStatementSummary;
import ao.creativemode.kixi.exams.dto.statement.StatementCatalogFilter;
import ao.creativemode.kixi.exams.model.Statement;
import ao.creativemode.kixi.exams.repository.StatementCatalogRepository;
import ao.creativemode.kixi.exams.repository.StatementCatalogRepository.Criteria;
import ao.creativemode.kixi.exams.repository.StatementCatalogRepository.Sort;
import ao.creativemode.kixi.institutions.repository.EnrollmentCatalogQuery;
import ao.creativemode.kixi.institutions.service.MeService;
import ao.creativemode.kixi.shared.dto.PageResponse;
import ao.creativemode.kixi.shared.exception.ApiException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/**
 * The catalog of past statements a student browses: only visible ones, filtered and
 * paged, starting from the student's own affiliation.
 *
 * <p>The affiliation (school, course, class) is the one {@link MeService} already
 * resolves for {@code /me}, so the catalog and the profile can never disagree about
 * where the student studies. With no explicit school and the default scope, the listing
 * stays inside the student's school; an explicit {@code institutionId}, or
 * {@code scope=all}, widens it. An account with no affiliation (staff, or a student not
 * enrolled yet) simply sees every school.</p>
 *
 * <p>{@code scope=school} is the strict version the student's "Provas" tab uses: the school
 * always comes from the account, a client-supplied {@code institutionId} is ignored, and an
 * account without a school gets an empty page instead of every school's statements.</p>
 */
@Service
public class StatementCatalogService {

    static final int MAX_QUERY_LENGTH = 200;

    private final StatementCatalogRepository repository;
    private final MeService meService;

    public StatementCatalogService(StatementCatalogRepository repository, MeService meService) {
        this.repository = repository;
        this.meService = meService;
    }

    public Mono<PageResponse<CatalogStatementSummary>> catalog(StatementCatalogFilter filter, Long accountId) {
        return Mono.defer(() -> {
            validatePaging(filter);
            Sort sort = parseSort(filter.sort());
            Scope scope = parseScope(filter.scope());
            boolean mine = scope == Scope.MINE;
            boolean schoolOnly = scope == Scope.SCHOOL;
            String query = trimToNull(filter.query());
            if (query != null && query.length() > MAX_QUERY_LENGTH) {
                return Mono.error(ApiException.badRequest(
                        "Search text cannot exceed " + MAX_QUERY_LENGTH + " characters"));
            }

            boolean defaultsToOwnSchool = mine && filter.institutionId() == null;
            Mono<EnrollmentCatalogQuery.CatalogAffiliation> affiliation = defaultsToOwnSchool || schoolOnly || sort == Sort.RELEVANCE
                    ? affiliationOf(accountId)
                    : Mono.just(EnrollmentCatalogQuery.CatalogAffiliation.NONE);

            return affiliation.flatMap(own -> {
                if (schoolOnly && own.institutionId() == null) {
                    // Strict school scope: no school, no statements. It must never fall back to "every school".
                    return Mono.just(PageResponse.of(List.<CatalogStatementSummary>of(), filter.page(), filter.size(), 0L));
                }
                Criteria criteria = new Criteria(
                        schoolOnly || defaultsToOwnSchool ? own.institutionId() : filter.institutionId(),
                        filter.courseId(),
                        filter.classId(),
                        filter.grade(),
                        filter.subjectId(),
                        filter.schoolYearId(),
                        filter.termId(),
                        trimToNull(filter.examType()),
                        query,
                        own.classId(),
                        own.courseId(),
                        sort,
                        filter.size(),
                        (long) filter.page() * filter.size());

                return repository.findPageWithTotal(criteria).collectList()
                        .flatMap(rows -> {
                            Mono<Long> total = rows.isEmpty()
                                    ? repository.count(criteria)
                                    : Mono.just(rows.get(0).total());
                            return total.flatMap(totalElements -> withQuestionCounts(rows.stream()
                                    .map(StatementCatalogRepository.PageRow::statement)
                                    .toList())
                                    .map(content -> PageResponse.of(
                                            content,
                                            filter.page(),
                                            filter.size(),
                                            totalElements)));
                        });
            });
        });
    }

    /** #178: one grouped count for the page, not one query per statement. */
    private Mono<List<CatalogStatementSummary>> withQuestionCounts(List<Statement> statements) {
        List<Long> ids = statements.stream().map(Statement::getId).toList();
        return repository.countQuestions(ids)
                .defaultIfEmpty(Map.of())
                .map(counts -> statements.stream()
                        .map(statement -> CatalogStatementSummary.from(
                                statement, counts.getOrDefault(statement.getId(), 0L)))
                        .toList());
    }

    private Mono<EnrollmentCatalogQuery.CatalogAffiliation> affiliationOf(Long accountId) {
        return meService.getCatalogAffiliation(accountId);
    }

    private static void validatePaging(StatementCatalogFilter filter) {
        if (filter.page() < 0) {
            throw ApiException.badRequest("Page cannot be negative");
        }
        if (filter.size() < 1 || filter.size() > StatementCatalogFilter.MAX_SIZE) {
            throw ApiException.badRequest(
                    "Size must be between 1 and " + StatementCatalogFilter.MAX_SIZE);
        }
    }

    private static Sort parseSort(String sort) {
        String value = trimToNull(sort);
        if (value == null) {
            return Sort.RELEVANCE;
        }
        try {
            return Sort.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(
                    "Unknown sort '" + value + "'. Use relevance, recent, oldest or title");
        }
    }

    private enum Scope { MINE, SCHOOL, ALL }

    private static Scope parseScope(String scope) {
        String value = trimToNull(scope);
        if (value == null || value.equalsIgnoreCase("mine")) {
            return Scope.MINE;
        }
        if (value.equalsIgnoreCase("school")) {
            return Scope.SCHOOL;
        }
        if (value.equalsIgnoreCase("all")) {
            return Scope.ALL;
        }
        throw ApiException.badRequest("Unknown scope '" + value + "'. Use mine, school or all");
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

}
