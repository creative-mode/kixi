package ao.creativemode.kixi.feed.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.dto.post.PostRequest;
import ao.creativemode.kixi.feed.enums.PostType;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.repository.PostCommentRepository;
import ao.creativemode.kixi.feed.repository.PostFeedRepository;
import ao.creativemode.kixi.feed.repository.PostReactionRepository;
import ao.creativemode.kixi.feed.repository.PostReportRepository;
import ao.creativemode.kixi.feed.repository.PostRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.BlockedAccountReader;
import ao.creativemode.kixi.shared.service.DisplayNameReader;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.ClassScope;
import ao.creativemode.kixi.shared.service.InstitutionNameReader;
import ao.creativemode.kixi.shared.service.SimulationShowcaseReader;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Creating a post with attachments goes through {@link PostAttachmentService} (kixi#678). */
class PostServiceAttachmentsTest {

    private static final Long ME = 1L;
    private static final Long CLASS_ID = 10L;

    private final PostRepository postRepository = mock(PostRepository.class);
    private final PostReactionRepository reactions = mock(PostReactionRepository.class);
    private final PostCommentRepository comments = mock(PostCommentRepository.class);
    private final FeedScopeAuthorizer scopes = mock(FeedScopeAuthorizer.class);
    private final FeedRateLimiter rateLimiter = mock(FeedRateLimiter.class);
    private final PostAttachmentService attachments = mock(PostAttachmentService.class);
    private PostService service;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        service = new PostService(postRepository, mock(PostFeedRepository.class), reactions, comments,
                mock(DisplayNameReader.class), mock(PostReportRepository.class), scopes, rateLimiter,
                mock(SimulationShowcaseReader.class), mock(InstitutionNameReader.class), mock(BlockedAccountReader.class), clock);
        service.setPostAttachmentService(attachments);
        when(rateLimiter.check(anyLong())).thenReturn(Mono.empty());
        when(scopes.classScope(ME, CLASS_ID)).thenReturn(Mono.just(new ClassScope(CLASS_ID, 1L, 100L, 2026L)));
        when(postRepository.save(any(Post.class))).thenAnswer(call -> {
            Post p = call.getArgument(0);
            p.setId(500L);
            return Mono.just(p);
        });
        when(comments.countByPostIdAndIsHiddenFalseAndDeletedAtIsNull(any())).thenReturn(Mono.just(0L));
        when(reactions.existsByPostIdAndAccountId(any(), eq(ME))).thenReturn(Mono.just(false));
    }

    private PostRequest request(PostType type, List<Long> ids, List<String> links) {
        return new PostRequest(type, CLASS_ID, null, "Um texto qualquer", null, null, null, false, ids, links);
    }

    @Test
    void theAttachmentsAreClaimedByTheNewPostAndComeBackInItsResponse() {
        var prepared = new PostAttachmentService.Prepared(List.of(), List.of());
        var view = new AttachmentView(5L, "FILE", "a.pdf", "application/pdf", 10L, null, null);
        when(attachments.prepare(ME, List.of(5L), List.of("https://a.com"))).thenReturn(Mono.just(
                new PostAttachmentService.Prepared(List.of(ao.creativemode.kixi.feed.model.PostAttachment.builder().id(5L).build()), List.of())));
        when(attachments.attach(eq(ME), eq(500L), any())).thenReturn(Mono.just(List.of(view)));
        when(attachments.attachmentsOf(List.of(500L))).thenReturn(Mono.just(Map.of(500L, List.of(view))));

        StepVerifier.create(service.createPost(ME, request(PostType.DOUBT, List.of(5L), List.of("https://a.com"))))
                .assertNext(response -> assertThat(response.attachments()).containsExactly(view))
                .verifyComplete();
        verify(attachments).attach(eq(ME), eq(500L), any());
        assertThat(prepared.isEmpty()).isTrue();
    }

    @Test
    void anInvalidAttachmentStopsThePostBeforeItIsSaved() {
        when(attachments.prepare(any(), any(), any())).thenReturn(Mono.error(ApiException.notFound("An attachment was not found.")));

        StepVerifier.create(service.createPost(ME, request(PostType.DOUBT, List.of(5L), null))).expectError(ApiException.class).verify();
        verify(postRepository, never()).save(any());
    }

    @Test
    void aPostWithoutAttachmentsNeverAsksTheAttachmentService() {
        when(attachments.attachmentsOf(any())).thenReturn(Mono.just(Map.of()));
        StepVerifier.create(service.createPost(ME, request(PostType.DOUBT, null, null)))
                .assertNext(response -> assertThat(response.attachments()).isEmpty())
                .verifyComplete();
        verify(attachments, never()).prepare(any(), any(), any());
        verify(attachments, never()).attach(any(), any(), any());
    }

    @Test
    void aSimulationCardCarriesNoAttachments() {
        StepVerifier.create(service.createPost(ME, new PostRequest(PostType.SIMULATION, CLASS_ID, null, null, 9L, null, null, false, List.of(5L), null)))
                .expectErrorSatisfies(e -> assertThat(e).isInstanceOf(ApiException.class)).verify();
        verify(postRepository, never()).save(any());
    }
}
