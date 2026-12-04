package ao.creativemode.kixi.feed.service;

import ao.creativemode.kixi.feed.dto.post.PostRequest;
import ao.creativemode.kixi.feed.dto.post.PostResponse;
import ao.creativemode.kixi.feed.dto.post.PostEditRequest;
import ao.creativemode.kixi.feed.dto.postComment.PostCommentRequest;
import ao.creativemode.kixi.feed.dto.postComment.PostCommentResponse;
import ao.creativemode.kixi.feed.dto.postModeration.ReportedPostResponse;
import ao.creativemode.kixi.feed.dto.postReaction.PostReactionRequest;
import ao.creativemode.kixi.feed.dto.postReaction.PostReactionSetRequest;
import ao.creativemode.kixi.feed.dto.postReaction.PostReactionToggleResponse;
import ao.creativemode.kixi.feed.dto.postReport.PostReportRequest;
import ao.creativemode.kixi.feed.dto.postReport.PostReportResponse;
import ao.creativemode.kixi.feed.enums.PostType;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.model.PostComment;
import ao.creativemode.kixi.feed.model.PostReport;
import ao.creativemode.kixi.feed.repository.PostCommentRepository;
import ao.creativemode.kixi.feed.repository.PostFeedRepository;
import ao.creativemode.kixi.feed.repository.PostReactionRepository;
import ao.creativemode.kixi.feed.repository.PostReportRepository;
import ao.creativemode.kixi.feed.repository.PostRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.DisplayNameReader;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.ClassScope;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;
import ao.creativemode.kixi.shared.service.InstitutionNameReader;
import ao.creativemode.kixi.shared.service.SimulationShowcaseReader;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The social feed of issue #120: students and teachers raise doubts and
 * topics inside their own school, and react to and comment on each other's.
 *
 * <p>Isolation is the point of this class, not an afterthought: every read
 * and every write is scoped through {@link FeedScopeAuthorizer}, which is the
 * server's own view of which classes, courses, school years and - above all -
 * which institution an account actually belongs to. Nothing here trusts a
 * scope id the client supplies; a client-supplied class/course/year is, at
 * most, a narrowing of what the server already allowed.</p>
 */
@Service
public class PostService {

    private static final int AUTO_HIDE_REPORT_THRESHOLD = 5;
    /** posts.title is VARCHAR(150): a longer title is a 400, never a database error. */
    static final int MAX_TITLE = 150;
    static final String TITLE_TOO_LONG = "Título até 150 caracteres";
    private static final int MIN_LIMIT = 1;
    private static final int MAX_LIMIT = 50;

    private final PostRepository postRepository;
    private final PostFeedRepository feedRepository;
    private final PostReactionRepository reactionRepository;
    private final PostCommentRepository commentRepository;
    /** Optional door to gamification (kixi#729); absent in tests that build the service by hand. */
    private ao.creativemode.kixi.shared.service.AnswerAcceptedListener answerAccepted;
    private final DisplayNameReader displayNames;
    private final PostReportRepository reportRepository;
    private final FeedScopeAuthorizer scopeAuthorizer;
    private final FeedRateLimiter rateLimiter;
    private final SimulationShowcaseReader showcaseReader;
    private final InstitutionNameReader institutionNames;
    private final ao.creativemode.kixi.shared.service.BlockedAccountReader blockedAccounts;
    private final Clock clock;
    /** Files and links on a post (kixi#678); absent in tests that build the service by hand, which then see none. */
    private PostAttachmentService attachments;
    /** Shares of a post (kixi#700); absent in tests that build the service by hand, which then see none. */
    private PostShareService shares;

    public PostService(PostRepository postRepository,
                       PostFeedRepository feedRepository,
                       PostReactionRepository reactionRepository,
                       PostCommentRepository commentRepository,
                       DisplayNameReader displayNames,
                       PostReportRepository reportRepository,
                       FeedScopeAuthorizer scopeAuthorizer,
                       FeedRateLimiter rateLimiter,
                       SimulationShowcaseReader showcaseReader,
                       InstitutionNameReader institutionNames,
                       ao.creativemode.kixi.shared.service.BlockedAccountReader blockedAccounts,
                       Clock clock) {
        this.postRepository = postRepository;
        this.feedRepository = feedRepository;
        this.reactionRepository = reactionRepository;
        this.commentRepository = commentRepository;
        this.displayNames = displayNames;
        this.reportRepository = reportRepository;
        this.scopeAuthorizer = scopeAuthorizer;
        this.rateLimiter = rateLimiter;
        this.showcaseReader = showcaseReader;
        this.institutionNames = institutionNames;
        this.blockedAccounts = blockedAccounts;
        this.clock = clock;
    }

    /**
     * The feed, restricted on the server to the caller's own school. An id the
     * caller passes to narrow it (one class, one course, one school year) is
     * accepted only when it is already inside their scope - a forged one is
     * refused, not silently ignored.
     */
    public Flux<PostResponse> getFeed(
            Long accountId, Long schoolYearId, Long courseId, Long classId, int page, int limit) {
        return Flux.defer(() -> {
            validatePagination(page, limit);
            return scopeAuthorizer.scopeOf(accountId)
                    .flatMapMany(scope -> {
                        requireWithinScope(scope, schoolYearId, courseId, classId);
                        long offset = (long) (page - 1) * limit;
                        return feedRepository.findFeed(scope, accountId, schoolYearId, courseId, classId, limit, offset)
                                .flatMapSequential(post -> mapToResponse(post, accountId));
                    });
        });
    }

    /**
     * One post by its id, for a link that opens it (kixi#700). The same reach as a reaction or a report: a post of the
     * caller's school or one its author opened to all of Kixi; never a hidden or deleted one nor one by a blocked
     * account, and a share only for whoever could also see its original. Anything else is the 404 of a post that is not there.
     */
    public Mono<PostResponse> getPost(Long postId, Long accountId) {
        return scopeAuthorizer.scopeOf(accountId).defaultIfEmpty(FeedScope.NONE)
                .flatMap(scope -> requireReactable(postId, scope)
                        .flatMap(post -> requireNotBlocked(post, accountId))
                        .flatMap(post -> shares == null ? Mono.just(post) : shares.requireShareVisible(post, scope, accountId)))
                .flatMap(post -> mapToResponse(post, accountId));
    }

    /** Total count of posts for the given scope, with the same server-side isolation as {@link #getFeed}. */
    public Mono<Long> getFeedTotalCount(Long accountId, Long schoolYearId, Long courseId, Long classId) {
        return scopeAuthorizer.scopeOf(accountId)
                .flatMap(scope -> {
                    requireWithinScope(scope, schoolYearId, courseId, classId);
                    return feedRepository.countFeed(scope, accountId, schoolYearId, courseId, classId);
                });
    }

    /**
     * A new manual post. The scope is derived entirely from {@code request.classId()}:
     * the server looks up whether the caller actually belongs to that class and, if so,
     * fills in the course, school year and institution from the class itself. There is
     * no "global" post any more - every post sits inside exactly one school.
     */
    @Transactional
    public Mono<PostResponse> createPost(Long accountId, PostRequest request) {
        if (!request.type().isManual()) {
            return Mono.error(ApiException.badRequest(
                    "Only DOUBT, TOPIC, SIMULATION, STUDY_CARD, SOLUTION or CHALLENGE posts can be created manually"));
        }
        boolean simulation = request.type() == PostType.SIMULATION;
        if (request.title() != null && request.title().trim().length() > MAX_TITLE) {
            return Mono.error(ApiException.badRequest(TITLE_TOO_LONG));
        }
        final java.util.List<ao.creativemode.kixi.feed.dto.post.PostBlock> blocks;
        try {
            blocks = PostBlocks.validate(request.blocks());
        } catch (ApiException invalid) {
            return Mono.error(invalid);
        }
        if (simulation && !blocks.isEmpty()) {
            return Mono.error(ApiException.badRequest("A SIMULATION post has no blocks"));
        }
        if (request.type().usesBlocks() && blocks.isEmpty()) {
            return Mono.error(ApiException.badRequest("A " + request.type().name() + " post needs blocks"));
        }
        if (request.type() == PostType.CHALLENGE && blocks.stream().noneMatch(b -> b.type().equals("choice"))) {
            return Mono.error(ApiException.badRequest("A CHALLENGE post needs a choice block"));
        }
        String content = blocks.isEmpty()
                ? (request.content() == null ? "" : request.content().trim())
                : PostBlocks.summary(blocks);
        if (simulation ? request.simulationId() == null : content.length() < 5) {
            return Mono.error(ApiException.badRequest(simulation
                    ? "simulationId is required for a SIMULATION post"
                    : "Content must have at least 5 characters"));
        }
        if (!simulation && request.simulationId() != null) {
            return Mono.error(ApiException.badRequest("simulationId only applies to a SIMULATION post"));
        }
        boolean wantsAttachments = (request.attachmentIds() != null && !request.attachmentIds().isEmpty())
                || (request.links() != null && !request.links().isEmpty());
        if (wantsAttachments && simulation) {
            return Mono.error(ApiException.badRequest("A SIMULATION post has no attachments"));
        }
        if (wantsAttachments && attachments == null) {
            return Mono.error(ApiException.serviceUnavailable("Attachments are not available"));
        }
        return rateLimiter.check(accountId)
                .then(Mono.defer(() -> wantsAttachments
                        ? attachments.prepare(accountId, request.attachmentIds(), request.links())
                        : Mono.just(PostAttachmentService.Prepared.NONE)))
                .flatMap(prepared -> requireClassScope(accountId, request.classId())
                        .flatMap(classScope -> createWithScope(accountId, request, simulation, content, blocks, classScope, prepared)))
                .onErrorMap(DataIntegrityViolationException.class, e -> simulation
                        ? ApiException.conflict("This simulation was already published")
                        : ApiException.badRequest("Invalid post request payload"));
    }

    private Mono<PostResponse> createWithScope(Long accountId, PostRequest request, boolean simulation, String content,
                                               List<ao.creativemode.kixi.feed.dto.post.PostBlock> blocks,
                                               ClassScope scope, PostAttachmentService.Prepared prepared) {
        return Mono.just(scope)
                .flatMap(classScope -> simulation
                        ? attachShowcase(accountId, request, classScope)
                        : Mono.just(new Post()).map(post -> new Staged(classScope, post)))
                .flatMap(staged -> {
                    ClassScope classScope = staged.classScope();
                    Post post = staged.post();
                    post.setAuthorAccountId(accountId);
                    post.setInstitutionId(classScope.institutionId());
                    post.setSchoolYearId(classScope.schoolYearId());
                    post.setCourseId(classScope.courseId());
                    post.setClassId(classScope.classId());
                    post.setType(request.type().getValue());
                    post.setTitle(request.title() != null ? request.title().trim() : null);
                    post.setContent(content);
                    post.setBlocks(PostBlocks.toJson(blocks));
                    post.setIsAutoGenerated(false);
                    post.setShowScore(!simulation || request.showScore() == null ? Boolean.TRUE : request.showScore());
                    post.setIsHidden(false);
                    post.setSharedPublicly(Boolean.TRUE.equals(request.sharePublicly()));
                    LocalDateTime now = LocalDateTime.now(clock);
                    post.setCreatedAt(now);
                    post.setUpdatedAt(now);
                    return postRepository.save(post);
                })
                .flatMap(saved -> (prepared.isEmpty() ? Mono.<Void>empty() : attachments.attach(accountId, saved.getId(), prepared).then())
                        .then(Mono.defer(() -> mapToResponse(saved, accountId))));
    }

    private record Staged(ClassScope classScope, Post post) { }

    /** The figures and the school's name are read here, never from the request. */
    private Mono<Staged> attachShowcase(Long accountId, PostRequest request, ClassScope classScope) {
        return showcaseReader.showcaseOf(request.simulationId(), accountId).flatMap(showcase ->
                institutionNames.nameOf(classScope.institutionId()).defaultIfEmpty("").map(schoolName -> {
                    Post post = new Post();
                    post.setSimulationId(showcase.simulationId());
                    post.setStatementTitle(showcase.statementTitle());
                    post.setSchoolName(schoolName.isBlank() ? null : schoolName);
                    post.setFinalScore(showcase.finalScore());
                    post.setMaxScore(showcase.maxScore());
                    post.setCorrectAnswers(showcase.correctAnswers());
                    post.setTotalQuestions(showcase.totalQuestions());
                    post.setTimeSpentSeconds(showcase.timeSpentSeconds());
                    post.setPendingReviewCount(showcase.pendingReviewCount());
                    post.setPaperKind(showcase.paperKind());
                    post.setGrade(showcase.grade());
                    post.setSubject(showcase.subject());
                    post.setDurationMinutes(showcase.durationMinutes());
                    post.setSchoolYear(showcase.schoolYear());
                    post.setVariant(showcase.variant());
                    return new Staged(classScope, post);
                }));
    }

    /**
     * Adds or removes the caller's reaction. {@code deleteReaction} answers the
     * number of rows it actually removed, so "there was one and it is gone" and
     * "there wasn't one" are never confused the way an empty {@code Mono<Void>}
     * confused them before, and {@code insertReaction}'s {@code ON CONFLICT DO
     * NOTHING} keeps a second, concurrent tap from ever hitting the unique
     * constraint as a 500.
     */
    @Transactional
    public Mono<PostReactionToggleResponse> toggleReaction(Long postId, Long accountId, PostReactionRequest request) {
        String type = request.reaction().getValue();
        return rateLimiter.check(accountId)
                .then(scopeAuthorizer.scopeOf(accountId))
                .flatMap(scope -> requireReactable(postId, scope))
                .flatMap(post -> requireNotBlocked(post, accountId))
                .flatMap(post -> reactionRepository.deleteReaction(postId, accountId, type)
                        .flatMap(deleted -> deleted > 0
                                ? Mono.just(new PostReactionToggleResponse(false))
                                : reactionRepository.insertReaction(postId, accountId, type)
                                        .map(inserted -> new PostReactionToggleResponse(inserted > 0))));
    }

    /** Explicit desired state makes network retries idempotent, unlike the legacy toggle endpoint. */
    @Transactional
    public Mono<PostReactionToggleResponse> setReaction(Long postId, Long accountId, PostReactionSetRequest request) {
        String type = request.reaction().getValue();
        return rateLimiter.check(accountId)
                .then(scopeAuthorizer.scopeOf(accountId))
                .flatMap(scope -> requireReactable(postId, scope))
                .flatMap(post -> requireNotBlocked(post, accountId))
                .flatMap(post -> request.reacted()
                        ? reactionRepository.insertReaction(postId, accountId, type)
                                .thenReturn(new PostReactionToggleResponse(true))
                        : reactionRepository.deleteReaction(postId, accountId, type)
                                .thenReturn(new PostReactionToggleResponse(false)));
    }

    /** How many replies come embedded in each top-level comment of the listing; the rest is read with {@link #listReplies}. */
    public static final int PREVIEW_REPLIES = 2;

    /** Where a new comment hangs: nowhere (top level) or under a root comment, answering {@code replyToAccountId}. */
    private record Parent(Long rootId, Long replyToAccountId) {
        static final Parent NONE = new Parent(null, null);
    }

    /**
     * Writes a comment, or a reply when {@code parentCommentId} is given.
     *
     * <p>Threads are two levels deep (comment, reply): answering a reply attaches the new one to the reply's root and
     * remembers who was answered in {@code reply_to_account_id}, so «Fulano respondeu ao teu comentário» still
     * reaches the right person. The comment answered must belong to this post and be visible to the writer: a hidden,
     * deleted, foreign or blocked-author one is the same 404 as a comment that does not exist. The rate limiter,
     * length validation and trimming are those of a plain comment.</p>
     */
    @Transactional
    public Mono<PostCommentResponse> addComment(Long postId, Long accountId, PostCommentRequest request) {
        return rateLimiter.check(accountId)
                .then(scopeAuthorizer.scopeOf(accountId))
                .flatMap(scope -> requireVisible(postId, scope))
                .flatMap(post -> requireNotBlocked(post, accountId))
                .flatMap(post -> resolveParent(postId, accountId, request.parentCommentId()))
                .flatMap(parent -> {
                    PostComment comment = new PostComment();
                    comment.setPostId(postId);
                    comment.setAuthorAccountId(accountId);
                    comment.setContent(request.content().trim());
                    comment.setIsHidden(false);
                    comment.setParentCommentId(parent.rootId());
                    comment.setReplyToAccountId(parent.replyToAccountId());
                    LocalDateTime now = LocalDateTime.now(clock);
                    comment.setCreatedAt(now);
                    comment.setUpdatedAt(now);
                    return commentRepository.save(comment);
                })
                .flatMap(saved -> toCommentResponse(saved, accountId));
    }

    private Mono<Parent> resolveParent(Long postId, Long accountId, Long parentCommentId) {
        if (parentCommentId == null) {
            return Mono.just(Parent.NONE);
        }
        return commentRepository.findByIdAndPostIdAndDeletedAtIsNull(parentCommentId, postId)
                .filter(target -> !Boolean.TRUE.equals(target.getIsHidden()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found")))
                .flatMap(target -> blockedAccounts.blockedBetween(accountId, target.getAuthorAccountId())
                        .flatMap(blocked -> blocked
                                ? Mono.<PostComment>error(ApiException.notFound("Comment not found"))
                                : Mono.just(target)))
                .flatMap(target -> {
                    if (target.getParentCommentId() == null) {
                        return Mono.just(new Parent(target.getId(), target.getAuthorAccountId()));
                    }
                    // Answering a reply: the thread stays two levels deep, so it hangs from the root, which must still stand
                    // (a deleted root is only a placeholder and keeps its replies; a moderated one takes the thread with it).
                    return commentRepository.findById(target.getParentCommentId())
                            .filter(root -> !Boolean.TRUE.equals(root.getIsHidden()))
                            .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found")))
                            .thenReturn(new Parent(target.getParentCommentId(), target.getAuthorAccountId()));
                });
    }

    /**
     * The conversation on a post: its top-level comments, oldest first, one page at a time.
     *
     * <p>Each comes with {@code replyCount} and its first {@value #PREVIEW_REPLIES} replies; the rest is read with
     * {@link #listReplies}. A deleted comment that still has visible replies is served as a placeholder
     * ({@code deleted = true}, no content, no author) so the thread keeps its place; hidden comments, and anything
     * written by someone the reader has a block with, are filtered in SQL so the pages and counts stay exact.</p>
     *
     * <p>The scope check is the whole point of this method: the id arrives in the URL and
     * a student who guesses one from another school must not read what was written under
     * it. {@link #requireVisible} answers 404 for that, the same way it does for the post
     * itself — not 403, which would confirm that the post exists.</p>
     *
     * <p>No rate limiter here, unlike {@link #addComment}: that one stops a student from
     * writing a hundred comments, and a read writes nothing.</p>
     */
    public Flux<PostCommentResponse> listComments(
            Long postId, Long accountId, int page, int limit) {
        return Flux.defer(() -> {
            validatePagination(page, limit);
            return scopeAuthorizer.scopeOf(accountId)
                    .flatMap(scope -> requireVisible(postId, scope))
                    .flatMap(post -> requireNotBlocked(post, accountId))
                    .flatMapMany(visible -> commentRepository
                            .findTopLevelFor(postId, accountId, limit, (long) (page - 1) * limit)
                            .collectList()
                            .flatMapMany(tops -> {
                                if (tops.isEmpty()) {
                                    return Flux.empty();
                                }
                                List<Long> ids = tops.stream().map(PostComment::getId).toList();
                                return Mono.zip(
                                                commentRepository.findFirstRepliesFor(ids, accountId, PREVIEW_REPLIES).collectList(),
                                                commentRepository.countRepliesFor(ids, accountId)
                                                        .collectMap(PostCommentRepository.ReplyCount::parentId,
                                                                PostCommentRepository.ReplyCount::total))
                                        .flatMapMany(both -> {
                                            List<PostComment> previews = both.getT1();
                                            Map<Long, Long> counts = both.getT2();
                                            List<Long> authors = java.util.stream.Stream.concat(
                                                            tops.stream().filter(c -> c.getDeletedAt() == null),
                                                            previews.stream())
                                                    .map(PostComment::getAuthorAccountId).distinct().toList();
                                            return displayNames.briefsOf(authors)
                                                    .defaultIfEmpty(Map.of())
                                                    .flatMapMany(briefs -> Flux.fromIterable(tops).map(top -> {
                                                        List<PostCommentResponse> replies = previews.stream()
                                                                .filter(r -> top.getId().equals(r.getParentCommentId()))
                                                                .map(r -> toCommentResponse(r, accountId,
                                                                        briefs.get(r.getAuthorAccountId()), 0L, List.of()))
                                                                .toList();
                                                        return toCommentResponse(top, accountId,
                                                                briefs.get(top.getAuthorAccountId()),
                                                                counts.getOrDefault(top.getId(), 0L), replies);
                                                    }));
                                        });
                            }));
        });
    }

    /**
     * One comment as the reader may see it, for deep links ({@code #comentario-ID}): a reply says which thread it
     * hangs from through {@code parentCommentId}. Hidden, deleted, foreign or blocked-author comments (and replies
     * under a hidden root) are the same 404 as one that does not exist.
     */
    public Mono<PostCommentResponse> getComment(Long postId, Long commentId, Long accountId) {
        return scopeAuthorizer.scopeOf(accountId)
                .flatMap(scope -> requireVisible(postId, scope))
                .flatMap(post -> requireNotBlocked(post, accountId))
                .flatMap(post -> commentRepository.findByIdAndPostIdAndDeletedAtIsNull(commentId, postId))
                .filter(comment -> !Boolean.TRUE.equals(comment.getIsHidden()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found")))
                .flatMap(comment -> blockedAccounts.blockedBetween(accountId, comment.getAuthorAccountId())
                        .flatMap(blocked -> blocked
                                ? Mono.<PostComment>error(ApiException.notFound("Comment not found"))
                                : Mono.just(comment)))
                .flatMap(comment -> comment.getParentCommentId() == null
                        ? Mono.just(comment)
                        : commentRepository.findById(comment.getParentCommentId())
                                .filter(root -> !Boolean.TRUE.equals(root.getIsHidden()))
                                .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found")))
                                .thenReturn(comment))
                .flatMap(comment -> toCommentResponse(comment, accountId));
    }

    /**
     * More replies of a top-level comment, oldest first, paginated like {@link #listComments}. The comment is
     * served even when it was deleted (its replies outlive it), but not when a moderator hid it: that takes the
     * whole thread down. Same 404 rules for the post as the listing.
     */
    public Flux<PostCommentResponse> listReplies(Long postId, Long commentId, Long accountId, int page, int limit) {
        return Flux.defer(() -> {
            validatePagination(page, limit);
            return scopeAuthorizer.scopeOf(accountId)
                    .flatMap(scope -> requireVisible(postId, scope))
                    .flatMap(post -> requireNotBlocked(post, accountId))
                    .flatMap(post -> commentRepository.findById(commentId)
                            .filter(root -> postId.equals(root.getPostId()) && root.getParentCommentId() == null
                                    && !Boolean.TRUE.equals(root.getIsHidden()))
                            .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found"))))
                    .flatMapMany(root -> commentRepository
                            .findRepliesFor(postId, root.getId(), accountId, limit, (long) (page - 1) * limit)
                            .collectList()
                            .flatMapMany(replies -> displayNames
                                    .briefsOf(replies.stream().map(PostComment::getAuthorAccountId).distinct().toList())
                                    .defaultIfEmpty(Map.of())
                                    .flatMapMany(briefs -> Flux.fromIterable(replies)
                                            .map(r -> toCommentResponse(r, accountId,
                                                    briefs.get(r.getAuthorAccountId()), 0L, List.of())))));
        });
    }

    /**
     * One comment, with a name the reader can use.
     *
     * <p>The label is masked the way the ranking masks it — first name and the initial of
     * the last — because a class feed shows several people and "um colega da turma" for
     * all of them answers nothing about who is talking. The account id stays on the row
     * for the client to recognise its own comments; it is the same id the ranking already
     * hands out and carries no more.</p>
     *
     * <p>A missing profile gives a null name and <em>still the comment</em>: the door
     * returns an empty Mono when there is no person behind the id, and mapping straight
     * over it would drop the row — a comment is not lost because we cannot name it.</p>
     */
    private PostCommentResponse toCommentResponse(PostComment comment, Long readerAccountId, DisplayNameReader.Brief brief,
                                                  long replyCount, List<PostCommentResponse> replies) {
        if (comment.getDeletedAt() != null) {
            // A deleted comment that survives only as the anchor of its replies: nothing of it is disclosed.
            return new PostCommentResponse(comment.getId(), comment.getPostId(), null, null, false, false,
                    comment.getCreatedAt(), comment.getUpdatedAt(), false, null, null, false,
                    comment.getParentCommentId(), null, replyCount, replies, true);
        }
        return new PostCommentResponse(
                comment.getId(),
                comment.getPostId(),
                comment.getAuthorAccountId(),
                comment.getContent(),
                comment.getIsHidden(),
                Boolean.TRUE.equals(comment.getIsAccepted()),
                comment.getCreatedAt(),
                comment.getUpdatedAt(),
                comment.getAuthorAccountId().equals(readerAccountId),
                brief == null ? null : brief.maskedName(),
                brief == null ? null : brief.photo(),
                comment.getEditedAt() != null,
                comment.getParentCommentId(),
                comment.getReplyToAccountId(),
                replyCount,
                replies,
                false);
    }

    private Mono<PostCommentResponse> toCommentResponse(PostComment comment, Long readerAccountId) {
        Mono<Long> replyCount = comment.getParentCommentId() != null
                ? Mono.just(0L)
                : commentRepository.countRepliesFor(List.of(comment.getId()), readerAccountId)
                        .map(PostCommentRepository.ReplyCount::total).next().defaultIfEmpty(0L);
        return Mono.zip(
                        displayNames.briefsOf(List.of(comment.getAuthorAccountId())).defaultIfEmpty(Map.of()),
                        replyCount)
                .map(both -> toCommentResponse(comment, readerAccountId,
                        both.getT1().get(comment.getAuthorAccountId()), both.getT2(), List.of()));
    }

    /**
     * Reports a post. The duplicate check is the unique constraint itself, not
     * a separate exists-then-insert that a second request could race past: the
     * insert is attempted directly and a constraint violation becomes 409.
     * Reaching the auto-hide threshold is safe under concurrency because
     * hiding is an idempotent update, not a counter of its own.
     */
    @Transactional
    public Mono<PostReportResponse> reportPost(Long postId, Long reporterAccountId, PostReportRequest request) {
        return rateLimiter.check(reporterAccountId)
                .then(scopeAuthorizer.scopeOf(reporterAccountId))
                .flatMap(scope -> requireReactable(postId, scope))
                .flatMap(post -> {
                    PostReport report = new PostReport();
                    report.setPostId(postId);
                    report.setReporterAccountId(reporterAccountId);
                    report.setReason(request.reason().trim());
                    report.setCreatedAt(LocalDateTime.now(clock));
                    return reportRepository.save(report)
                            .onErrorMap(DataIntegrityViolationException.class,
                                    e -> ApiException.conflict("You have already reported this post"));
                })
                .flatMap(savedReport -> reportRepository.countByPostId(postId)
                        .flatMap(count -> {
                            if (count >= AUTO_HIDE_REPORT_THRESHOLD) {
                                return systemHide(postId).thenReturn(savedReport);
                            }
                            return Mono.just(savedReport);
                        }))
                .map(saved -> new PostReportResponse(
                        saved.getId(),
                        saved.getPostId(),
                        saved.getReporterAccountId(),
                        saved.getReason(),
                        saved.getCreatedAt()
                ));
    }

    /**
     * Hides a post. A TEACHER may only hide a post in a class they teach; an
     * ADMIN may hide any. Either way the post still has to exist, and a post
     * outside the caller's reach answers 404, the same as an unknown id -
     * which class exists where is not something to reveal to a caller who
     * cannot act on it.
     */
    @Transactional
    public Mono<Void> hidePost(Long postId, Long moderatorAccountId, boolean admin) {
        return moderatorClassIds(moderatorAccountId, admin)
                .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                .flatMap(post -> {
                    post.hide(moderatorAccountId, LocalDateTime.now(clock));
                    return postRepository.save(post);
                })
                .then();
    }

    /** The counterpart of {@link #hidePost}: a moderator may also show a post again. */
    @Transactional
    public Mono<Void> unhidePost(Long postId, Long moderatorAccountId, boolean admin) {
        return moderatorClassIds(moderatorAccountId, admin)
                .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                .flatMap(post -> {
                    post.unhide();
                    return postRepository.save(post);
                })
                .then();
    }

    /**
     * Hides a comment (issue #313). Moderation of a comment is moderation of the
     * post it hangs from: the same rule decides who may act - a TEACHER only in
     * a class they teach, an ADMIN anywhere - and it is asked the same way, of
     * the post the URL names. A teacher who cannot reach the post therefore
     * cannot reach the comment either, and both answer 404 rather than 403 so
     * that guessing an id never confirms that it exists.
     *
     * <p>Hiding twice is the same as hiding once: the flag is written, not
     * counted, so a second call costs one more update and changes nothing.</p>
     */
    @Transactional
    public Mono<Void> hideComment(Long postId, Long commentId, Long moderatorAccountId, boolean admin) {
        return moderatorClassIds(moderatorAccountId, admin)
                .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                .flatMap(post -> requireCommentTarget(postId, commentId))
                .flatMap(comment -> {
                    comment.hide();
                    return commentRepository.save(comment);
                })
                .then();
    }

    /**
     * The post's author accepts a comment as the answer (kixi#729). Only the author may, only one comment per
     * post is accepted at a time (accepting another takes the previous one back), and accepting the accepted
     * one again clears it. Returns the comment as it is after the change.
     */
    @Transactional
    /** Accepting someone else's answer may earn them the mentor medal; a failure here never undoes the accept. */
    private Mono<Void> rewardMentor(PostComment saved, Long authorAccountId) {
        if (answerAccepted == null || !Boolean.TRUE.equals(saved.getIsAccepted())
                || saved.getAuthorAccountId().equals(authorAccountId)) {
            return Mono.empty();
        }
        return commentRepository.countAcceptedBy(saved.getAuthorAccountId())
                .flatMap(total -> answerAccepted.answerAccepted(saved.getAuthorAccountId(), total))
                .onErrorResume(error -> Mono.empty());
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostAttachmentService(PostAttachmentService attachments) {
        this.attachments = attachments;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostShareService(PostShareService shares) {
        this.shares = shares;
    }

    /** A post as the given reader sees it; used by the share endpoint to answer with the share it just made. */
    public Mono<PostResponse> respond(Post post, Long readerAccountId) {
        return mapToResponse(post, readerAccountId);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setAnswerAcceptedListener(ao.creativemode.kixi.shared.service.AnswerAcceptedListener listener) {
        this.answerAccepted = listener;
    }

    public Mono<PostCommentResponse> acceptComment(Long postId, Long commentId, Long accountId) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> post.getAuthorAccountId().equals(accountId)
                        ? requireCommentTarget(postId, commentId)
                        : Mono.<PostComment>error(ApiException.forbidden("Only the author can accept an answer")))
                .flatMap(target -> target.getParentCommentId() != null
                        ? Mono.<PostComment>error(ApiException.badRequest("Only a top-level comment can be accepted as the answer"))
                        : Mono.just(target))
                .flatMap(target -> {
                    boolean accept = !Boolean.TRUE.equals(target.getIsAccepted());
                    return commentRepository.findByPostIdAndDeletedAtIsNull(postId)
                            .filter(c -> Boolean.TRUE.equals(c.getIsAccepted()) && !c.getId().equals(target.getId()))
                            .flatMap(c -> { c.setIsAccepted(false); return commentRepository.save(c); })
                            .then(Mono.defer(() -> { target.setIsAccepted(accept); return commentRepository.save(target); }))
                            .flatMap(saved -> rewardMentor(saved, accountId).thenReturn(saved));
                })
                .flatMap(saved -> toCommentResponse(saved, accountId));
    }

    /** The counterpart of {@link #hideComment}: a comment taken down can be put back. */
    @Transactional
    public Mono<Void> unhideComment(Long postId, Long commentId, Long moderatorAccountId, boolean admin) {
        return moderatorClassIds(moderatorAccountId, admin)
                .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                .flatMap(post -> requireCommentTarget(postId, commentId))
                .flatMap(comment -> {
                    comment.unhide();
                    return commentRepository.save(comment);
                })
                .then();
    }

    /** The content rule and the validity window, shared with {@link #createPost(Long, PostRequest)} by hand. */
    private static final int MAX_CONTENT = 2000;

    /**
     * The title, text and blocks of a post (kixi#593). Only its author edits, and a SIMULATION card or an
     * auto-generated milestone is never editable: the figures and the school are read on the author's behalf,
     * and rewriting them by hand would falsify the record. The type and the school never change.
     */
    @Transactional
    public Mono<PostResponse> editPost(Long postId, Long accountId, PostEditRequest request) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> {
                    if (request.title() != null && request.title().trim().length() > MAX_TITLE) {
                        return Mono.<Post>error(ApiException.badRequest(TITLE_TOO_LONG));
                    }
                    if (!post.getAuthorAccountId().equals(accountId)) {
                        // 403, not 404: the caller knows the post exists (it is in their feed) and must learn only that they may not edit it.
                        return Mono.<Post>error(ApiException.forbidden("Only the author can edit a post"));
                    }
                    final PostType type;
                    try {
                        type = PostType.fromValue(post.getType());
                    } catch (IllegalArgumentException unknown) {
                        return Mono.<Post>error(ApiException.conflict("This post cannot be edited"));
                    }
                    if (type.isShare()) {
                        return Mono.<Post>error(ApiException.conflict("Uma partilha não se edita: apaga-a e partilha de novo"));
                    }
                    if (type == PostType.SIMULATION || Boolean.TRUE.equals(post.getIsAutoGenerated())) {
                        return Mono.<Post>error(ApiException.conflict("Simulation cards and automatic posts cannot be edited"));
                    }
                    final List<ao.creativemode.kixi.feed.dto.post.PostBlock> blocks;
                    try {
                        blocks = request.blocks() != null
                                ? PostBlocks.validate(request.blocks())
                                : PostBlocks.fromJson(post.getBlocks());
                    } catch (ApiException invalid) {
                        return Mono.<Post>error(invalid);
                    }
                    if (type.usesBlocks() && blocks.isEmpty()) {
                        return Mono.<Post>error(ApiException.badRequest("A " + type.name() + " post needs blocks"));
                    }
                    if (type == PostType.CHALLENGE && blocks.stream().noneMatch(b -> b.type().equals("choice"))) {
                        return Mono.<Post>error(ApiException.badRequest("A CHALLENGE post needs a choice block"));
                    }
                    String content = blocks.isEmpty()
                            ? (request.content() == null ? post.getContent() : request.content().trim())
                            : PostBlocks.summary(blocks);
                    if (content == null || content.trim().length() < 5) {
                        return Mono.<Post>error(ApiException.badRequest("Content must have at least 5 characters"));
                    }
                    if (content.length() > MAX_CONTENT) {
                        return Mono.<Post>error(ApiException.badRequest("Content must have at most 2000 characters"));
                    }
                    if (request.title() != null) {
                        String trimmed = request.title().trim();
                        post.setTitle(trimmed.isEmpty() ? null : trimmed);
                    }
                    post.setContent(content);
                    if (request.blocks() != null) {
                        post.setBlocks(PostBlocks.toJson(blocks));
                    }
                    LocalDateTime now = LocalDateTime.now(clock);
                    post.setUpdatedAt(now);
                    post.setEditedAt(now);
                    return postRepository.save(post);
                })
                .flatMap(saved -> mapToResponse(saved, accountId));
    }

    /**
     * Takes a post down (kixi#593). The author may delete their own; a moderator may too —
     * a TEACHER only in a class they teach, an ADMIN anywhere, the same reach as hide/unhide.
     * Soft-delete: every listing already filters {@code deleted_at IS NULL}, so the row leaves the feed.
     * The comments of a deleted post remain but are unreachable through the post; delete them explicitly to remove a thread.
     */
    @Transactional
    public Mono<Void> deletePost(Long postId, Long accountId, boolean admin) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> {
                    if (post.getAuthorAccountId().equals(accountId)) {
                        post.markAsDeleted();
                        return postRepository.save(post).then();
                    }
                    return moderatorClassIds(accountId, admin)
                            .filter(classIds -> admin || classIds.contains(post.getClassId()))
                            .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                            .then(Mono.defer(() -> {
                                post.markAsDeleted();
                                return postRepository.save(post).then();
                            }));
                });
    }

    /**
     * Rewrites a comment (kixi#593): the author of the comment, or a moderator of the post it sits on.
     * The same rule as {@link #hideComment} minus the content change — moderation may fix a comment,
     * not only hide it. A hidden comment can be edited back into shape.
     */
    @Transactional
    public Mono<PostCommentResponse> editComment(Long postId, Long commentId, Long accountId, boolean admin, PostCommentRequest request) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> requireCommentTarget(postId, commentId)
                        .flatMap(comment -> {
                            if (comment.getAuthorAccountId().equals(accountId)) {
                                return saveCommentEdit(comment, request, accountId);
                            }
                            return moderatorClassIds(accountId, admin)
                                    .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                                    .switchIfEmpty(Mono.error(ApiException.forbidden("Only the author can edit a comment")))
                                    .flatMap(ignored -> saveCommentEdit(comment, request, accountId));
                        }))
                .flatMap(saved -> toCommentResponse(saved, accountId));
    }

    private Mono<PostComment> saveCommentEdit(PostComment comment, PostCommentRequest request, Long accountId) {
        String content = request.content().trim();
        comment.setContent(content);
        LocalDateTime now = LocalDateTime.now(clock);
        comment.setUpdatedAt(now);
        comment.setEditedAt(now);
        return commentRepository.save(comment);
    }

    /**
     * Takes a comment down (kixi#593): the author deletes their own; a moderator of the post may too.
     * A comment accepted as the answer stays up while its acceptance stands — revoking the acceptance
     * is one tap away and is deliberately cheaper than guessing which revocation the author meant.
     *
     * <p>The soft-delete is enough for a reply. A deleted top-level comment with visible replies stays in the listing
     * as a «deleted» placeholder so its replies keep their thread; without replies it simply disappears.</p>
     */
    @Transactional
    public Mono<Void> deleteComment(Long postId, Long commentId, Long accountId, boolean admin) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")))
                .flatMap(post -> requireCommentTarget(postId, commentId)
                        .flatMap(comment -> {
                            if (Boolean.TRUE.equals(comment.getIsAccepted())) {
                                return Mono.error(ApiException.conflict(
                                        "This comment was accepted as the answer: unmark the acceptance before deleting it"));
                            }
                            if (comment.getAuthorAccountId().equals(accountId)) {
                                comment.markAsDeleted();
                                return commentRepository.save(comment).then();
                            }
                            return moderatorClassIds(accountId, admin)
                                    .flatMap(classIds -> requireModerationTarget(postId, classIds, admin))
                                    .switchIfEmpty(Mono.error(ApiException.forbidden("Only the author can delete a comment")))
                                    .then(Mono.defer(() -> {
                                        comment.markAsDeleted();
                                        return commentRepository.save(comment).then();
                                    }));
                        }));
    }

    /** The reported-post queue a moderator works from: their own classes for a TEACHER, every school for an ADMIN. */
    public Flux<ReportedPostResponse> listReported(Long moderatorAccountId, boolean admin) {
        Flux<PostFeedRepository.ReportedPost> reported = admin
                ? feedRepository.findAllReported()
                : scopeAuthorizer.taughtClassesOf(moderatorAccountId).flatMapMany(classIds ->
                        classIds.isEmpty() ? Flux.empty() : feedRepository.findReported(classIds));
        return reported.map(row -> new ReportedPostResponse(
                row.postId(), row.authorAccountId(), row.classId(), row.content(),
                row.isHidden(), row.reportCount(), row.createdAt()));
    }

    private Mono<Set<Long>> moderatorClassIds(Long moderatorAccountId, boolean admin) {
        return admin ? Mono.just(Set.of()) : scopeAuthorizer.taughtClassesOf(moderatorAccountId);
    }

    private Mono<Post> requireModerationTarget(Long postId, Set<Long> classIds, boolean admin) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .filter(post -> admin || classIds.contains(post.getClassId()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")));
    }

    /**
     * The comment to act on, once the post it belongs to has already been
     * cleared for this moderator. A comment that does not exist, one that is
     * not this post's, and one that was deleted all answer the same 404 - the
     * three are indistinguishable on purpose.
     */
    private Mono<PostComment> requireCommentTarget(Long postId, Long commentId) {
        return commentRepository.findByIdAndPostIdAndDeletedAtIsNull(commentId, postId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Comment not found")));
    }

    /** Used only by the auto-hide path, which already knows the post is visible and in range. */
    private Mono<Void> systemHide(Long postId) {
        return postRepository.findByIdAndDeletedAtIsNull(postId)
                .flatMap(post -> {
                    post.hide(null, LocalDateTime.now(clock));
                    return postRepository.save(post);
                })
                .then();
    }

    private Mono<Post> requireVisible(Long postId, FeedScope scope) {
        return postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(postId)
                .filter(post -> scope.covers(
                        post.getInstitutionId(), post.getClassId(), post.getCourseId(), post.getSchoolYearId()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")));
    }

    /**
     * Where a reaction or a report may land: a post inside the caller's school, or one its
     * author shared with all of Kixi (kixi#674), which the recommended feed can show to anyone.
     * Comments are deliberately not widened: they stay inside the school ({@link #requireVisible}),
     * because a conversation among classmates is not something its participants agreed to open up.
     */
    private Mono<Post> requireReactable(Long postId, FeedScope scope) {
        return postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(postId)
                .filter(post -> Boolean.TRUE.equals(post.getSharedPublicly()) || scope.covers(
                        post.getInstitutionId(), post.getClassId(), post.getCourseId(), post.getSchoolYearId()))
                .switchIfEmpty(Mono.error(ApiException.notFound("Post not found")));
    }

    /**
     * A block (kixi#S5) is a wall in both directions: whoever is on the other side of it
     * does not read, react to or comment on the author's post. The answer is the same 404
     * as a post that is not there, so the blocked person is not told they are blocked.
     */
    private Mono<Post> requireNotBlocked(Post post, Long viewerAccountId) {
        if (post.getAuthorAccountId() == null || post.getAuthorAccountId().equals(viewerAccountId)) {
            return Mono.just(post);
        }
        return blockedAccounts.blockedBetween(viewerAccountId, post.getAuthorAccountId())
                .flatMap(blocked -> blocked
                        ? Mono.<Post>error(ApiException.notFound("Post not found"))
                        : Mono.just(post));
    }

    private Mono<ClassScope> requireClassScope(Long accountId, Long classId) {
        return scopeAuthorizer.classScope(accountId, classId)
                .switchIfEmpty(Mono.error(ApiException.notFound(
                        "Class not found, or you do not belong to it")));
    }

    /** A requested id that is not already inside the caller's scope is refused, not silently dropped. */
    private void requireWithinScope(FeedScope scope, Long schoolYearId, Long courseId, Long classId) {
        if (classId != null && !scope.classIds().contains(classId)
                || courseId != null && !scope.courseIds().contains(courseId)
                || schoolYearId != null && !scope.schoolYearIds().contains(schoolYearId)) {
            throw ApiException.notFound("Class, course or school year not found, or you do not belong to it");
        }
    }

    private void validatePagination(int page, int limit) {
        if (page < 1) {
            throw ApiException.badRequest("page must be at least 1");
        }
        if (limit < MIN_LIMIT || limit > MAX_LIMIT) {
            throw ApiException.badRequest("limit must be between " + MIN_LIMIT + " and " + MAX_LIMIT);
        }
    }

    /** A nota e os acertos só existem para o autor quando o cartão sai com «mostrar nota» desligado (kixi#612). */
    private static boolean scoreHidden(Post post, Long currentAccountId) {
        return PostType.SIMULATION.getValue().equals(post.getType())
                && !Boolean.TRUE.equals(post.getShowScore())
                && !post.getAuthorAccountId().equals(currentAccountId);
    }

    private Mono<PostResponse> mapToResponse(Post post, Long currentAccountId) {
        boolean hidden = scoreHidden(post, currentAccountId);
        Mono<Long> commentCountMono = commentRepository.countVisibleByPostId(post.getId());
        Mono<Boolean> hasReactedMono = reactionRepository.existsByPostIdAndAccountId(post.getId(), currentAccountId);
        Mono<List<ao.creativemode.kixi.feed.dto.attachment.AttachmentView>> attachmentsMono = attachments == null
                ? Mono.just(List.of())
                : attachments.attachmentsOf(List.of(post.getId())).map(byPost -> byPost.getOrDefault(post.getId(), List.of()));

        Mono<PostShareService.Info> sharesMono = shares == null
                ? Mono.just(PostShareService.Info.NONE)
                : shares.infoFor(List.of(post), currentAccountId).map(byPost -> byPost.getOrDefault(post.getId(), PostShareService.Info.NONE));

        return Mono.zip(commentCountMono, hasReactedMono, attachmentsMono, sharesMono)
                .map(tuple -> new PostResponse(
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
                        tuple.getT1(), // commentCount
                        tuple.getT2(), // hasReacted
                        post.getCreatedAt(),
                        post.getUpdatedAt(),
                        post.getSimulationId() == null ? null : new PostResponse.SimulationCard(
                                post.getSimulationId(), post.getStatementTitle(), post.getSchoolName(),
                                hidden ? null : post.getFinalScore(), hidden ? null : post.getMaxScore(),
                                hidden ? null : post.getCorrectAnswers(), hidden ? null : post.getTotalQuestions(),
                                post.getTimeSpentSeconds(), hidden ? null : post.getPendingReviewCount(),
                                post.getPaperKind(), post.getGrade(), post.getSubject(), post.getDurationMinutes(),
                                post.getSchoolYear(), post.getVariant()),
                        PostBlocks.fromJson(post.getBlocks()),
                        post.getEditedAt() != null,
                        tuple.getT3(),
                        tuple.getT4().shareCount(),
                        tuple.getT4().sharedByMe(),
                        tuple.getT4().sharedPost()
                ));
    }
}
