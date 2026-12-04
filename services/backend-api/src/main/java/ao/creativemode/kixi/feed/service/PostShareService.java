package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.dto.share.ReceivedShare;
import ao.creativemode.kixi.feed.dto.share.ShareRequest;
import ao.creativemode.kixi.feed.dto.share.SharedPostView;
import ao.creativemode.kixi.feed.enums.PostType;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.repository.PostFeedRepository;
import ao.creativemode.kixi.feed.repository.PostRepository;
import ao.creativemode.kixi.feed.repository.PostShareRepository;
import ao.creativemode.kixi.feed.repository.PostShareRepository.Counts;
import ao.creativemode.kixi.feed.repository.PostShareRepository.Original;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.BlockedAccountReader;
import ao.creativemode.kixi.shared.service.DisplayNameReader;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.ClassScope;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Sharing a post with or without a comment (kixi#700), the way a repost and a quote work elsewhere.
 *
 * <p>The rules, decided here and in the feed queries rather than by the client:</p>
 * <ul>
 *   <li>Only what the caller may already see can be shared: a post of their school scope or one its author opened to
 *       all of Kixi ({@code shared_publicly}); never the caller's own post, an automatic one, a hidden, deleted or
 *       reported one, or one by someone in a block with the caller. Every refusal is the same 404 as a post that is
 *       not there.</li>
 *   <li>No chains: sharing a share (or a quote) shares the original it carries.</li>
 *   <li>The share sits in one of the sharer's classes, so it never leaves the school of the sharer, and the feed shows
 *       it only to whoever could also see the original: the narrower of the two scopes wins. It is never public.</li>
 *   <li>One simple share per person and post (repeating it changes nothing); quotes may be several.</li>
 *   <li>Deleting or hiding the original takes the simple shares out of the feed and leaves a quote with an
 *       «unavailable» card instead of the original.</li>
 * </ul>
 */
@Service
public class PostShareService {

    static final int MAX_COMMENT = 2000;
    static final int EXCERPT = 280;

    private final PostRepository postRepository;
    private final PostShareRepository shareRepository;
    private final FeedScopeAuthorizer scopeAuthorizer;
    private final FeedRateLimiter rateLimiter;
    private final BlockedAccountReader blockedAccounts;
    private final DisplayNameReader displayNames;
    private final Clock clock;
    /** Files on the originals (kixi#678), for the thumbnail; absent in tests that build the service by hand. */
    private PostAttachmentService attachments;

    public PostShareService(PostRepository postRepository, PostShareRepository shareRepository,
                            FeedScopeAuthorizer scopeAuthorizer, FeedRateLimiter rateLimiter,
                            BlockedAccountReader blockedAccounts, DisplayNameReader displayNames, Clock clock) {
        this.postRepository = postRepository;
        this.shareRepository = shareRepository;
        this.scopeAuthorizer = scopeAuthorizer;
        this.rateLimiter = rateLimiter;
        this.blockedAccounts = blockedAccounts;
        this.displayNames = displayNames;
        this.clock = clock;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostAttachmentService(PostAttachmentService attachments) {
        this.attachments = attachments;
    }

    /** The share that now exists and whether this call made it (false: the simple share was already there). */
    public record Result(Post share, boolean created) { }

    @Transactional
    public Mono<Result> share(Long postId, Long accountId, ShareRequest request) {
        String comment = request == null ? null : request.trimmedComment();
        if (comment != null && comment.length() > MAX_COMMENT) {
            return Mono.error(ApiException.badRequest("O comentário tem no máximo 2000 caracteres"));
        }
        Long requestedClass = request == null ? null : request.classId();
        return rateLimiter.check(accountId)
                .then(scopeAuthorizer.scopeOf(accountId).defaultIfEmpty(FeedScope.NONE))
                .flatMap(scope -> resolveOriginal(postId)
                        .flatMap(original -> requireShareable(original, scope, accountId))
                        .flatMap(original -> sharerClass(scope, original, accountId, requestedClass)
                                .flatMap(classScope -> comment == null
                                        ? plainShare(original, classScope, accountId)
                                        : quote(original, classScope, accountId, comment))));
    }

    /** Removes the caller's simple share of the post. Nothing to remove is not an error: undoing twice is the same as once. */
    @Transactional
    public Mono<Void> unshare(Long postId, Long accountId) {
        return rateLimiter.check(accountId)
                .then(postRepository.findByIdAndDeletedAtIsNull(postId))
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .map(post -> post.getSharedPostId() != null ? post.getSharedPostId() : post.getId())
                .flatMap(rootId -> postRepository.findFirstByAuthorAccountIdAndSharedPostIdAndTypeAndDeletedAtIsNull(
                        accountId, rootId, PostType.SHARE.getValue()))
                .flatMap(existing -> {
                    existing.markAsDeleted();
                    return postRepository.save(existing);
                })
                .then();
    }

    /** The original a share of {@code postId} carries: the post itself, or the one a share or quote points to. */
    private Mono<Post> resolveOriginal(Long postId) {
        return postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> post.getSharedPostId() == null
                        ? Mono.just(post)
                        : postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(post.getSharedPostId())
                                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found"))));
    }

    private Mono<Post> requireShareable(Post original, FeedScope scope, Long accountId) {
        boolean reachable = Boolean.TRUE.equals(original.getSharedPublicly()) || scope.covers(
                original.getInstitutionId(), original.getClassId(), original.getCourseId(), original.getSchoolYearId());
        if (!reachable) {
            return Mono.error(ApiException.notFound("Post not found"));
        }
        if (original.getAuthorAccountId().equals(accountId)) {
            return Mono.error(ApiException.badRequest("Não podes partilhar as tuas próprias publicações"));
        }
        if (Boolean.TRUE.equals(original.getIsAutoGenerated())) {
            return Mono.error(ApiException.badRequest("Esta publicação não se pode partilhar"));
        }
        return blockedAccounts.blockedBetween(accountId, original.getAuthorAccountId())
                .flatMap(blocked -> blocked
                        ? Mono.<Post>error(ApiException.notFound("Post not found"))
                        : shareRepository.reportCount(original.getId()).flatMap(reports ->
                                reports >= PostFeedRepository.SHARE_REPORT_LIMIT
                                        ? Mono.<Post>error(ApiException.notFound("Post not found"))
                                        : Mono.just(original)));
    }

    /**
     * The class the share sits in: the one the caller asked for if it is theirs, else the original's own class when
     * they hold it, else a class of the original's school, else any of theirs. Without any class there is nowhere to
     * put the share, and that is a 403 with a message the client can show.
     */
    private Mono<ClassScope> sharerClass(FeedScope scope, Post original, Long accountId, Long requestedClass) {
        if (scope.classIds().isEmpty()) {
            return Mono.error(ApiException.forbidden("Precisas de estar numa turma para partilhar"));
        }
        if (requestedClass != null) {
            return scopeAuthorizer.classScope(accountId, requestedClass)
                    .switchIfEmpty(Mono.error(ApiException.notFound("Class not found, or you do not belong to it")));
        }
        if (scope.classIds().contains(original.getClassId())) {
            return scopeAuthorizer.classScope(accountId, original.getClassId());
        }
        return Flux.fromIterable(scope.classIds().stream().sorted().toList())
                .concatMap(classId -> scopeAuthorizer.classScope(accountId, classId))
                .collectList()
                .flatMap(all -> all.stream()
                        .filter(c -> c.institutionId().equals(original.getInstitutionId())).findFirst()
                        .or(() -> all.stream().findFirst())
                        .map(Mono::just)
                        .orElseGet(() -> Mono.error(ApiException.forbidden("Precisas de estar numa turma para partilhar"))));
    }

    private Mono<Result> plainShare(Post original, ClassScope classScope, Long accountId) {
        return existingPlainShare(accountId, original.getId())
                .map(existing -> new Result(existing, false))
                .switchIfEmpty(Mono.defer(() -> postRepository.save(build(PostType.SHARE, original, classScope, accountId, ""))
                        .map(saved -> new Result(saved, true))
                        // A second tap racing the first: the unique index lets one through, the other reads it back.
                        .onErrorResume(DataIntegrityViolationException.class, e ->
                                existingPlainShare(accountId, original.getId()).map(existing -> new Result(existing, false)))));
    }

    private Mono<Post> existingPlainShare(Long accountId, Long originalId) {
        return postRepository.findFirstByAuthorAccountIdAndSharedPostIdAndTypeAndDeletedAtIsNull(
                accountId, originalId, PostType.SHARE.getValue());
    }

    private Mono<Result> quote(Post original, ClassScope classScope, Long accountId, String comment) {
        return postRepository.save(build(PostType.QUOTE, original, classScope, accountId, comment))
                .map(saved -> new Result(saved, true));
    }

    private Post build(PostType type, Post original, ClassScope classScope, Long accountId, String content) {
        LocalDateTime now = LocalDateTime.now(clock);
        Post post = new Post();
        post.setAuthorAccountId(accountId);
        post.setInstitutionId(classScope.institutionId());
        post.setSchoolYearId(classScope.schoolYearId());
        post.setCourseId(classScope.courseId());
        post.setClassId(classScope.classId());
        post.setType(type.getValue());
        post.setContent(content);
        post.setSharedPostId(original.getId());
        post.setIsAutoGenerated(false);
        post.setShowScore(Boolean.TRUE);
        post.setIsHidden(false);
        post.setSharedPublicly(Boolean.FALSE);
        post.setCreatedAt(now);
        post.setUpdatedAt(now);
        return post;
    }

    // ---- reading ---------------------------------------------------------------------------------

    /**
     * A share read by its id is only for whoever could also see the original, with the same rule the listings apply in
     * SQL: the original is out of reach or blocked with the reader (404), and a simple share of an original that is gone is
     * 404 as well. A quote of a gone original is still readable, with the placeholder.
     */
    public Mono<Post> requireShareVisible(Post share, FeedScope scope, Long viewerAccountId) {
        if (share.getSharedPostId() == null) {
            return Mono.just(share);
        }
        return postRepository.findById(share.getSharedPostId())
                .filter(original -> Boolean.TRUE.equals(original.getSharedPublicly()) || scope.covers(
                        original.getInstitutionId(), original.getClassId(), original.getCourseId(), original.getSchoolYearId()))
                .flatMap(original -> blockedAccounts.blockedBetween(viewerAccountId, original.getAuthorAccountId())
                        .flatMap(blocked -> {
                            if (blocked) {
                                return Mono.<Post>empty();
                            }
                            if (PostType.QUOTE.getValue().equals(share.getType())) {
                                return Mono.just(share);
                            }
                            return shareRepository.reportCount(original.getId()).flatMap(reports ->
                                    original.isDeleted() || Boolean.TRUE.equals(original.getIsHidden())
                                            || reports >= PostFeedRepository.SHARE_REPORT_LIMIT
                                            ? Mono.<Post>empty() : Mono.just(share));
                        }))
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .thenReturn(share);
    }

    /** What a post adds to its response: the counter, the viewer's own share and the embedded original. */
    public record Info(long shareCount, boolean sharedByMe, SharedPostView sharedPost) {
        public static final Info NONE = new Info(0, false, null);
    }

    /**
     * The share data of many posts in a fixed handful of queries. A share or quote carries the numbers of its
     * original (sharing it means sharing the original), plus the original as a compact card.
     */
    public Mono<Map<Long, Info>> infoFor(Collection<Post> posts, Long viewerAccountId) {
        if (posts.isEmpty()) {
            return Mono.just(Map.of());
        }
        Set<Long> roots = new HashSet<>();
        Set<Long> originals = new HashSet<>();
        for (Post post : posts) {
            roots.add(post.getSharedPostId() != null ? post.getSharedPostId() : post.getId());
            if (post.getSharedPostId() != null) {
                originals.add(post.getSharedPostId());
            }
        }
        Mono<Map<Long, Counts>> counts = shareRepository.counts(roots, viewerAccountId)
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
        Mono<Map<Long, SharedPostView>> cards = originals.isEmpty()
                ? Mono.just(Map.of())
                : cardsOf(originals, viewerAccountId);
        return Mono.zip(counts, cards).map(tuple -> {
            Map<Long, Info> out = new HashMap<>();
            for (Post post : posts) {
                Long root = post.getSharedPostId() != null ? post.getSharedPostId() : post.getId();
                Counts c = tuple.getT1().get(root);
                out.put(post.getId(), new Info(
                        c == null ? 0 : c.total(), c != null && c.byMe(),
                        post.getSharedPostId() == null ? null
                                : tuple.getT2().getOrDefault(post.getSharedPostId(), SharedPostView.unavailable(post.getSharedPostId()))));
            }
            return out;
        });
    }

    private Mono<Map<Long, SharedPostView>> cardsOf(Set<Long> ids, Long viewer) {
        return shareRepository.originals(ids, viewer).collectList().flatMap(rows -> {
            List<Original> shown = rows.stream().filter(PostShareService::showable).toList();
            List<Long> authorIds = shown.stream().map(Original::authorAccountId).distinct().toList();
            Mono<Map<Long, DisplayNameReader.Brief>> names = displayNames.briefsOf(authorIds).defaultIfEmpty(Map.of());
            Mono<Map<Long, List<AttachmentView>>> files = attachments == null || shown.isEmpty()
                    ? Mono.just(Map.of())
                    : attachments.attachmentsOf(shown.stream().map(Original::id).toList());
            return Mono.zip(names, files).map(tuple -> {
                Map<Long, SharedPostView> byId = new HashMap<>();
                for (Original row : rows) {
                    if (!showable(row)) {
                        byId.put(row.id(), SharedPostView.unavailable(row.id()));
                        continue;
                    }
                    DisplayNameReader.Brief brief = tuple.getT1().get(row.authorAccountId());
                    AttachmentView thumbnail = tuple.getT2().getOrDefault(row.id(), List.of()).stream()
                            .filter(a -> "IMAGE".equals(a.kind())).findFirst().orElse(null);
                    byId.put(row.id(), new SharedPostView(
                            row.id(), true, row.authorAccountId(),
                            brief == null ? null : brief.maskedName(), brief == null ? null : brief.photo(),
                            row.type(), cardTitle(row), excerpt(row.content()), thumbnail, row.createdAt()));
                }
                return byId;
            });
        });
    }

    /** Deleted, hidden, reported or blocked: the card is the placeholder and nothing of the original leaves the server. */
    static boolean showable(Original row) {
        return !row.deleted() && !row.hidden() && !row.blocked()
                && row.reports() < PostFeedRepository.SHARE_REPORT_LIMIT;
    }

    private static String cardTitle(Original row) {
        String title = row.title() != null && !row.title().isBlank() ? row.title().trim() : row.statementTitle();
        return title == null || title.isBlank() ? null : title.trim();
    }

    static String excerpt(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String flat = content.trim().replaceAll("\\s+", " ");
        return flat.length() <= EXCERPT ? flat : flat.substring(0, EXCERPT - 1).stripTrailing() + "…";
    }

    /** The notification list for the author: one entry per post that was shared lately, never one per share. */
    public Flux<ReceivedShare> received(Long accountId) {
        return shareRepository.received(accountId).collectList().flatMapMany(rows -> {
            List<Long> sharers = new ArrayList<>(rows.stream().map(PostShareRepository.Received::lastSharer).distinct().toList());
            return displayNames.briefsOf(sharers).defaultIfEmpty(Map.of()).flatMapMany(names -> Flux.fromIterable(rows)
                    .map(row -> {
                        DisplayNameReader.Brief brief = names.get(row.lastSharer());
                        String title = row.title() != null && !row.title().isBlank() ? row.title().trim() : row.statementTitle();
                        return new ReceivedShare(row.postId(), title, excerpt(row.content()), row.total(),
                                brief == null ? null : brief.maskedName(), row.lastAt());
                    }));
        });
    }
}
