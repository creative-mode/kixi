package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.dto.post.PostResponse;
import ao.creativemode.kixi.feed.dto.recommended.RecommendedFeedResponse;
import ao.creativemode.kixi.feed.dto.recommended.RecommendedItem;
import ao.creativemode.kixi.feed.enums.PostType;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.repository.RecommendedFeedRepository;
import ao.creativemode.kixi.feed.repository.RecommendedFeedRepository.AttemptRow;
import ao.creativemode.kixi.feed.repository.RecommendedFeedRepository.PostRow;
import ao.creativemode.kixi.feed.repository.RecommendedFeedRepository.StatementRow;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.PostCandidate;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.Ranked;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.StatementCandidate;
import ao.creativemode.kixi.feed.service.FeedRecommendationScorer.ViewerProfile;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;

import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The "Para ti" feed (kixi#674): posts of other students and statements worth practising, ranked
 * for the signed-in account. It works with and without a school.
 *
 * <p>What may be recommended is decided here and in the candidate SQL, not by the client:
 * posts shared publicly by their author (opt-in) and, for an account with a seat, the posts of its own
 * classes; never the viewer's own posts, hidden or deleted ones, blocked accounts, or posts with
 * {@value RecommendedFeedRepository#REPORT_LIMIT} reports. Statements are the ones the public catalog
 * already lists. Comments stay inside the school: a post from another school is reactable and
 * reportable, and {@code canComment} says so.</p>
 *
 * <p>The ranking is recomputed per request from a bounded candidate set and sliced into pages. Its
 * only random component is seeded by account and day, so consecutive pages come from the same order
 * unless the data moved in between; the client drops repeats.</p>
 */
@Service
public class RecommendedFeedService {

    /** The feed is a taste of the platform, not an archive: it ends after this many entries. */
    static final int MAX_ITEMS = 60;
    static final int MAX_SIZE = 20;

    private final RecommendedFeedRepository repository;
    private final FeedScopeAuthorizer scopeAuthorizer;
    private final Clock clock;
    /** Files and links on the posts shown (kixi#678); absent in tests that build the service by hand. */
    private PostAttachmentService attachments;
    /** Shares of the posts shown (kixi#700); absent in tests that build the service by hand. */
    private PostShareService shares;

    public RecommendedFeedService(
            RecommendedFeedRepository repository, FeedScopeAuthorizer scopeAuthorizer, Clock clock) {
        this.repository = repository;
        this.scopeAuthorizer = scopeAuthorizer;
        this.clock = clock;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostAttachmentService(PostAttachmentService attachments) {
        this.attachments = attachments;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostShareService(PostShareService shares) {
        this.shares = shares;
    }

    public Mono<RecommendedFeedResponse> recommended(Long accountId, int page, int size) {
        return Mono.defer(() -> {
            if (page < 1) {
                return Mono.error(ApiException.badRequest("page must be at least 1"));
            }
            if (size < 1 || size > MAX_SIZE) {
                return Mono.error(ApiException.badRequest("size must be between 1 and " + MAX_SIZE));
            }
            return scopeAuthorizer.scopeOf(accountId)
                    .defaultIfEmpty(FeedScope.NONE)
                    .flatMap(scope -> Mono.zip(
                                    repository.interactionsOf(accountId).collectList(),
                                    repository.attemptsOf(accountId).collectList(),
                                    repository.friendsOf(accountId).collect(Collectors.toSet()))
                            .flatMap(signals -> {
                                List<AttemptRow> attempts = signals.getT2();
                                Set<Long> subjectIds = attempts.stream()
                                        .map(AttemptRow::subjectId)
                                        .filter(java.util.Objects::nonNull)
                                        .collect(Collectors.toSet());
                                ViewerProfile viewer = new ViewerProfile(
                                        accountId, signals.getT3(), scope.classIds(), scope.institutionIds(),
                                        signals.getT1(),
                                        attempts.stream().map(AttemptRow::attempt).toList());
                                return Mono.zip(
                                                repository.postCandidates(accountId, scope.classIds()).collectList(),
                                                repository.statementCandidates(accountId, subjectIds).collectList())
                                        .flatMap(candidates -> Mono.just(assemble(
                                                        viewer, scope, candidates.getT1(), candidates.getT2(), page, size))
                                                .flatMap(this::withAttachments)
                                                .flatMap(page1 -> withShares(page1, accountId, candidates.getT1())));
                            }));
        });
    }

    /** One read for the attachments of every post on the page, not one per card. */
    private Mono<RecommendedFeedResponse> withAttachments(RecommendedFeedResponse page) {
        List<Long> ids = page.items().stream()
                .filter(item -> item.post() != null).map(item -> item.post().id()).toList();
        if (attachments == null || ids.isEmpty()) {
            return Mono.just(page);
        }
        return attachments.attachmentsOf(ids).map(byPost -> new RecommendedFeedResponse(
                page.items().stream().map(item -> item.post() == null ? item : new RecommendedItem(
                        item.kind(), item.reason(), item.canComment(),
                        item.post().withAttachments(byPost.getOrDefault(item.post().id(), List.of())),
                        item.statement())).toList(),
                page.page(), page.size(), page.hasMore()));
    }

    RecommendedFeedResponse assemble(
            ViewerProfile viewer, FeedScope scope, List<PostRow> posts, List<StatementRow> statements,
            int page, int size) {
        Instant now = clock.instant();
        ZoneId zone = clock.getZone();
        Map<Long, PostRow> postById = posts.stream().collect(Collectors.toMap(
                row -> row.post().getId(), Function.identity(), (a, b) -> a));
        Map<Long, StatementRow> statementById = statements.stream().collect(Collectors.toMap(
                StatementRow::id, Function.identity(), (a, b) -> a));

        List<PostCandidate> postCandidates = postById.values().stream()
                .map(row -> new PostCandidate(
                        row.post().getId(), row.post().getAuthorAccountId(), row.post().getInstitutionId(),
                        row.post().getClassId(), row.post().getType(), row.subject(), row.statementId(),
                        row.post().getCreatedAt() == null ? null : row.post().getCreatedAt().atZone(zone).toInstant(),
                        row.reactions(), row.comments(), row.acceptedAnswer()))
                .toList();
        List<StatementCandidate> statementCandidates = statementById.values().stream()
                .map(row -> new StatementCandidate(
                        row.id(), row.title(), row.subject(), row.institutionId(), row.createdAt(),
                        row.recentAttempts(), row.myStatus()))
                .toList();

        List<Ranked> ranked = withoutRepeatedOriginals(
                FeedRecommendationScorer.rank(viewer, postCandidates, statementCandidates, now, MAX_ITEMS), postById);

        long from = (long) (page - 1) * size;
        if (from >= ranked.size()) {
            return new RecommendedFeedResponse(List.of(), page, size, false);
        }
        int start = (int) from;
        int end = Math.min(ranked.size(), start + size);
        List<RecommendedItem> items = ranked.subList(start, end).stream()
                .map(entry -> toItem(entry, postById, statementById, scope, viewer.accountId()))
                .toList();
        return new RecommendedFeedResponse(items, page, size, end < ranked.size());
    }

    /**
     * An original and the shares that carry it (or two shares of the same post) are one story, so only the best
     * ranked of them stays and the feed never shows the same content twice, side by side or apart (kixi#700).
     */
    static List<Ranked> withoutRepeatedOriginals(List<Ranked> ranked, Map<Long, PostRow> postById) {
        Set<Long> seen = new java.util.HashSet<>();
        List<Ranked> kept = new java.util.ArrayList<>(ranked.size());
        for (Ranked entry : ranked) {
            if (RecommendedItem.KIND_POST.equals(entry.kind())) {
                Post post = postById.get(entry.post().postId()).post();
                Long story = post.getSharedPostId() != null ? post.getSharedPostId() : post.getId();
                if (!seen.add(story)) {
                    continue;
                }
            }
            kept.add(entry);
        }
        return kept;
    }

    /** One read for the share counters and embedded originals of every post on the page. */
    private Mono<RecommendedFeedResponse> withShares(RecommendedFeedResponse page, Long viewer, List<PostRow> candidates) {
        if (shares == null) {
            return Mono.just(page);
        }
        Set<Long> ids = page.items().stream().filter(item -> item.post() != null)
                .map(item -> item.post().id()).collect(Collectors.toSet());
        List<Post> posts = candidates.stream().map(PostRow::post).filter(p -> ids.contains(p.getId())).toList();
        if (posts.isEmpty()) {
            return Mono.just(page);
        }
        return shares.infoFor(posts, viewer).map(info -> new RecommendedFeedResponse(
                page.items().stream().map(item -> {
                    if (item.post() == null) {
                        return item;
                    }
                    PostShareService.Info found = info.getOrDefault(item.post().id(), PostShareService.Info.NONE);
                    return new RecommendedItem(item.kind(), item.reason(), item.canComment(),
                            item.post().withShares(found.shareCount(), found.sharedByMe(), found.sharedPost()),
                            item.statement());
                }).toList(),
                page.page(), page.size(), page.hasMore()));
    }

    private static RecommendedItem toItem(
            Ranked entry, Map<Long, PostRow> postById, Map<Long, StatementRow> statementById,
            FeedScope scope, Long viewerAccountId) {
        if (RecommendedItem.KIND_POST.equals(entry.kind())) {
            PostRow row = postById.get(entry.post().postId());
            Post post = row.post();
            boolean inScope = scope.covers(
                    post.getInstitutionId(), post.getClassId(), post.getCourseId(), post.getSchoolYearId());
            return new RecommendedItem(
                    RecommendedItem.KIND_POST, entry.reason(), inScope, toResponse(row, viewerAccountId), null);
        }
        StatementRow row = statementById.get(entry.statement().statementId());
        return new RecommendedItem(
                RecommendedItem.KIND_STATEMENT, entry.reason(), false, null,
                new RecommendedItem.StatementSuggestion(
                        row.id(), row.title(), row.examType(), row.subject(), row.schoolName(),
                        row.myStatus(), row.recentAttempts()));
    }

    /** The same shape {@code PostService} answers with, built from the counts the query already carried. */
    private static PostResponse toResponse(PostRow row, Long viewerAccountId) {
        Post post = row.post();
        boolean scoreHidden = PostType.SIMULATION.getValue().equals(post.getType())
                && !Boolean.TRUE.equals(post.getShowScore())
                && !post.getAuthorAccountId().equals(viewerAccountId);
        return new PostResponse(
                post.getId(),
                post.getAuthorAccountId(),
                post.getInstitutionId(),
                post.getSchoolYearId(),
                post.getCourseId(),
                post.getClassId(),
                post.getType(),
                post.getTitle(),
                post.getContent(),
                post.getIsAutoGenerated(),
                row.comments(),
                row.hasReacted(),
                post.getCreatedAt(),
                post.getUpdatedAt(),
                post.getSimulationId() == null ? null : new PostResponse.SimulationCard(
                        post.getSimulationId(), post.getStatementTitle(), post.getSchoolName(),
                        scoreHidden ? null : post.getFinalScore(), scoreHidden ? null : post.getMaxScore(),
                        scoreHidden ? null : post.getCorrectAnswers(), scoreHidden ? null : post.getTotalQuestions(),
                        post.getTimeSpentSeconds(), scoreHidden ? null : post.getPendingReviewCount(),
                        post.getPaperKind(), post.getGrade(), post.getSubject(), post.getDurationMinutes(),
                        post.getSchoolYear(), post.getVariant()),
                PostBlocks.fromJson(post.getBlocks()),
                post.getEditedAt() != null);
    }
}
