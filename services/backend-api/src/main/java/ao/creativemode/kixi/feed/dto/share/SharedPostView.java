package ao.creativemode.kixi.feed.dto.share;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.LocalDateTime;

/**
 * The compact card of the original post embedded in a share (kixi#700). When {@code available} is false (the original
 * was deleted, hidden, reported or its author is blocked) nothing but the id and the flag is filled in, so the
 * placeholder cannot leak the content.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SharedPostView(
        Long id,
        boolean available,
        Long authorAccountId,
        String authorName,
        String authorPhoto,
        String type,
        String title,
        String excerpt,
        /** The first image of the original, to show as a thumbnail. */
        AttachmentView thumbnail,
        LocalDateTime createdAt
) {
    public static SharedPostView unavailable(Long id) {
        return new SharedPostView(id, false, null, null, null, null, null, null, null, null);
    }
}
