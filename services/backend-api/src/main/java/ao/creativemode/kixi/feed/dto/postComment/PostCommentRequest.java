package ao.creativemode.kixi.feed.dto.postComment;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * @param parentCommentId the comment being answered, optional. Answering a reply is accepted and lands on the
 *                        reply's root comment (the thread is two levels deep); ignored when editing.
 */
public record PostCommentRequest(
        @NotBlank(message = "Comment content cannot be empty")
        @Size(max = 500, message = "Comment cannot exceed 500 characters")
        String content,
        Long parentCommentId
) {
    public PostCommentRequest(String content) {
        this(content, null);
    }
}
