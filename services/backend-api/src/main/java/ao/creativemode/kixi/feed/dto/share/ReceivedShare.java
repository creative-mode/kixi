package ao.creativemode.kixi.feed.dto.share;

import java.time.LocalDateTime;

/**
 * One notification for the author of a post that others shared (kixi#700): all the recent shares of one post
 * collapse into a single entry, so a popular post never floods the bell.
 */
public record ReceivedShare(
        Long postId,
        String postTitle,
        String postExcerpt,
        long shareCount,
        String lastSharerName,
        LocalDateTime lastSharedAt
) { }
