package ao.creativemode.kixi.feed.repository;

import ao.creativemode.kixi.feed.model.PostComment;
import org.springframework.data.domain.Pageable;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Repository
public interface PostCommentRepository extends ReactiveCrudRepository<PostComment, Long> {

    Mono<PostComment> findByIdAndIsHiddenFalseAndDeletedAtIsNull(Long id);

    /**
     * The moderation target (issue #313): a comment of this post, hidden or not.
     *
     * <p>{@code isHidden} is deliberately absent from the filter, because
     * unhiding is the one operation that can only find a hidden row, and hiding
     * has to be idempotent on an already-hidden one. Filtering on it here would
     * make {@code unhide} a 404 the second time a moderator runs it.</p>
     *
     * <p>{@code postId} is in the predicate, not only in the caller's head: a
     * comment id is guessable, and pairing it with the post the moderator was
     * allowed to act on is what stops an id from another school's thread from
     * being taken through the wrong post.</p>
     */
    Mono<PostComment> findByIdAndPostIdAndDeletedAtIsNull(Long id, Long postId);

    /** How many of the author's answers were accepted (the «Mentor da turma» count). */
    @Query(
        "SELECT COUNT(*) FROM post_comments WHERE author_account_id = :accountId AND is_accepted = TRUE AND deleted_at IS NULL")
    Mono<Long> countAcceptedBy(Long accountId);

    /** Every live comment of the post, hidden or not (the accepted-answer switch looks at all of them). */
    Flux<PostComment> findByPostIdAndDeletedAtIsNull(Long postId);

    Flux<PostComment> findByPostIdAndIsHiddenFalseAndDeletedAtIsNullOrderByCreatedAtAsc(Long postId);

    /**
     * The same conversation, one page of it.
     *
     * <p>Chronological and paged rather than paged-then-reversed: a page of the newest
     * comments would show the end of a conversation without the beginning, and the issue
     * is that a student cannot read what came before what they are about to answer.</p>
     */
    Flux<PostComment> findByPostIdAndIsHiddenFalseAndDeletedAtIsNullOrderByCreatedAtAsc(
            Long postId, Pageable pageable);

    /**
     * What the post's counter shows: every comment a reader can see, replies included. A reply under a hidden
     * (moderated) root is not visible and does not count; a reply under a deleted root still does.
     */
    @Query("""
            SELECT COUNT(*) FROM post_comments c
            LEFT JOIN post_comments p ON p.id = c.parent_comment_id
            WHERE c.post_id = :postId AND c.is_hidden = FALSE AND c.deleted_at IS NULL
              AND (c.parent_comment_id IS NULL OR p.is_hidden = FALSE)
            """)
    Mono<Long> countVisibleByPostId(Long postId);

    /**
     * One page of the top-level comments, oldest first, as {@code viewer} may read them: not hidden, authored by
     * nobody the viewer has a block with, and a deleted one only when it still carries visible replies (it is then
     * served as a placeholder by the service).
     */
    @Query("""
            SELECT c.* FROM post_comments c
            WHERE c.post_id = :postId AND c.parent_comment_id IS NULL AND c.is_hidden = FALSE
              AND ((c.deleted_at IS NULL AND NOT EXISTS (
                        SELECT 1 FROM moderation_blocks b
                        WHERE b.account_low = LEAST(c.author_account_id, :viewer) AND b.account_high = GREATEST(c.author_account_id, :viewer)))
                   OR (c.deleted_at IS NOT NULL AND EXISTS (
                        SELECT 1 FROM post_comments r
                        WHERE r.parent_comment_id = c.id AND r.is_hidden = FALSE AND r.deleted_at IS NULL
                          AND NOT EXISTS (SELECT 1 FROM moderation_blocks b
                                WHERE b.account_low = LEAST(r.author_account_id, :viewer) AND b.account_high = GREATEST(r.author_account_id, :viewer)))))
            ORDER BY c.created_at ASC, c.id ASC
            LIMIT :limit OFFSET :offset
            """)
    Flux<PostComment> findTopLevelFor(Long postId, Long viewer, int limit, long offset);

    /** One page of the visible replies of a top-level comment, oldest first, with the viewer's blocks respected. */
    @Query("""
            SELECT r.* FROM post_comments r
            WHERE r.post_id = :postId AND r.parent_comment_id = :parentId AND r.is_hidden = FALSE AND r.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM moderation_blocks b
                    WHERE b.account_low = LEAST(r.author_account_id, :viewer) AND b.account_high = GREATEST(r.author_account_id, :viewer))
            ORDER BY r.created_at ASC, r.id ASC
            LIMIT :limit OFFSET :offset
            """)
    Flux<PostComment> findRepliesFor(Long postId, Long parentId, Long viewer, int limit, long offset);

    /** The first {@code perParent} visible replies of each given comment, in one read. */
    @Query("""
            SELECT t.id, t.post_id, t.author_account_id, t.content, t.is_hidden, t.is_accepted, t.created_at, t.updated_at,
                   t.edited_at, t.parent_comment_id, t.reply_to_account_id, t.deleted_at
            FROM (SELECT r.*, ROW_NUMBER() OVER (PARTITION BY r.parent_comment_id ORDER BY r.created_at ASC, r.id ASC) AS rn
                  FROM post_comments r
                  WHERE r.parent_comment_id IN (:parentIds) AND r.is_hidden = FALSE AND r.deleted_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM moderation_blocks b
                          WHERE b.account_low = LEAST(r.author_account_id, :viewer) AND b.account_high = GREATEST(r.author_account_id, :viewer))) t
            WHERE t.rn <= :perParent
            ORDER BY t.created_at ASC, t.id ASC
            """)
    Flux<PostComment> findFirstRepliesFor(java.util.Collection<Long> parentIds, Long viewer, int perParent);

    /** How many visible replies each given comment has. */
    @Query("""
            SELECT r.parent_comment_id AS parent_id, COUNT(*) AS total FROM post_comments r
            WHERE r.parent_comment_id IN (:parentIds) AND r.is_hidden = FALSE AND r.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM moderation_blocks b
                    WHERE b.account_low = LEAST(r.author_account_id, :viewer) AND b.account_high = GREATEST(r.author_account_id, :viewer))
            GROUP BY r.parent_comment_id
            """)
    Flux<ReplyCount> countRepliesFor(java.util.Collection<Long> parentIds, Long viewer);

    record ReplyCount(Long parentId, Long total) {}
}
