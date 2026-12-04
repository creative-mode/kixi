package ao.creativemode.kixi.feed.dto.share;

import jakarta.validation.constraints.Size;

/**
 * Body of {@code POST /feed/posts/{id}/shares} (kixi#700). Absent or blank {@code comment}: a simple share
 * (repost). With a comment: a quote, limited like a normal post. {@code classId} is optional and only picks which of
 * the sharer's own classes the share sits in; it can never widen who sees the original.
 */
public record ShareRequest(
        @Size(max = 2000, message = "O comentário tem no máximo 2000 caracteres")
        String comment,
        Long classId
) {
    public ShareRequest() {
        this(null, null);
    }

    public String trimmedComment() {
        return comment == null || comment.isBlank() ? null : comment.trim();
    }
}
