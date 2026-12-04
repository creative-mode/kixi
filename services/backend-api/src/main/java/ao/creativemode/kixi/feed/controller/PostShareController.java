package ao.creativemode.kixi.feed.controller;

import ao.creativemode.kixi.feed.dto.share.ReceivedShare;
import ao.creativemode.kixi.feed.service.PostShareService;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

/** The side of sharing that is not a post route (kixi#700). */
@RestController
@RequestMapping("/api/v1/feed/shares")
public class PostShareController {

    private final PostShareService shareService;
    private final CurrentAccountService current;

    public PostShareController(PostShareService shareService, CurrentAccountService current) {
        this.shareService = shareService;
        this.current = current;
    }

    /**
     * Who shared the caller's posts lately, one entry per post (the last 30 days, at most 10 posts), for the
     * notifications: a post shared fifty times is one line, not fifty.
     */
    @GetMapping("/received")
    public Flux<ReceivedShare> received() {
        return current.requiredAccountId().flatMapMany(shareService::received);
    }
}
