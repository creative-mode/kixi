package ao.creativemode.kixi.feed.dto.recommended;

import java.util.List;

/** A page of the recommended feed. {@code hasMore} replaces a total: the ranking is capped and recomputed per request. */
public record RecommendedFeedResponse(List<RecommendedItem> items, int page, int size, boolean hasMore) { }
