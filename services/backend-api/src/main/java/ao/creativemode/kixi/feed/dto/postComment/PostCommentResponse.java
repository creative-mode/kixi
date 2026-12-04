package ao.creativemode.kixi.feed.dto.postComment;

import java.time.LocalDateTime;
import java.util.List;

/**
 * One comment on a post.
 *
 * @param displayName the author's name, masked as first name plus the initial of the
 *                    last — the same shape the leaderboard uses. Null when the account
 *                    has no profile, which is not a person and does not get a label.
 * @param authorPhoto the author's stored photo address (a {@code /uploads/...} path), null when there is none;
 *                    it comes with the comment so the client does not read one profile per commenter
 * @param isAccepted true when the post's author accepted this comment as the answer
 * @param mine        true when the caller wrote it, so the client can mark its own rows
 *                    without comparing account ids itself
 * @param parentCommentId the root comment of the thread when this is a reply, null for a top-level comment
 * @param replyToAccountId author of the comment this reply was addressed to (null on top-level comments)
 * @param replyCount  visible replies under a top-level comment (hidden, deleted and blocked authors excluded); 0 on replies
 * @param replies     the first replies of a top-level comment in the listing (at most {@code PostService.PREVIEW_REPLIES});
 *                    empty everywhere else
 * @param deleted     true for a deleted top-level comment kept only as a placeholder because it still has visible replies;
 *                    its content, author and photo are blanked
 */
public record PostCommentResponse(
        Long id,
        Long postId,
        Long authorAccountId,
        String content,
        Boolean isHidden,
        Boolean isAccepted,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        Boolean mine,
        String displayName,
        String authorPhoto,
        /** True when the comment was edited after its first creation (kixi#593). */
        Boolean edited,
        Long parentCommentId,
        Long replyToAccountId,
        Long replyCount,
        List<PostCommentResponse> replies,
        Boolean deleted
) {}
