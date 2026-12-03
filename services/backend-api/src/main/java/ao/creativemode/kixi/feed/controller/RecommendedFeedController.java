package ao.creativemode.kixi.feed.controller;

import ao.creativemode.kixi.feed.dto.recommended.RecommendedFeedResponse;
import ao.creativemode.kixi.feed.service.RecommendedFeedService;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * The "Para ti" feed (kixi#674). Open to any signed-in account by the {@code /api/v1/feed/**} rule,
 * with or without a school: what it may show is decided by {@link RecommendedFeedService}.
 */
@RestController
@RequestMapping("/api/v1/feed/recommended")
public class RecommendedFeedController {

    private final RecommendedFeedService service;
    private final CurrentAccountService current;

    public RecommendedFeedController(RecommendedFeedService service, CurrentAccountService current) {
        this.service = service;
        this.current = current;
    }

    /** A page of recommended items, 1-based like the school feed. */
    @GetMapping
    public Mono<RecommendedFeedResponse> recommended(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int size
    ) {
        return current.requiredAccountId()
                .flatMap(accountId -> service.recommended(accountId, page, size));
    }
}
