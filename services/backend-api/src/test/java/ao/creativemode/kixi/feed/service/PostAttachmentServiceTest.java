package ao.creativemode.kixi.feed.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.model.Post;
import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.feed.repository.PostAttachmentRepository;
import ao.creativemode.kixi.feed.repository.PostRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.BlockedAccountReader;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer;
import ao.creativemode.kixi.shared.service.FeedScopeAuthorizer.FeedScope;
import ao.creativemode.kixi.shared.storage.ImageStorage;
import ao.creativemode.kixi.shared.storage.StoredObject;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

/** Upload, delivery authorization, privacy and publishing of post attachments (kixi#678). */
@ExtendWith(MockitoExtension.class)
class PostAttachmentServiceTest {

    private static final Long ME = 1L;
    private static final Long OTHER = 2L;
    private static final Long POST_ID = 500L;

    @Mock private PostAttachmentRepository repository;
    @Mock private PostRepository postRepository;
    @Mock private FeedScopeAuthorizer scopeAuthorizer;
    @Mock private BlockedAccountReader blocked;
    @Mock private ImageStorage storage;

    private PostAttachmentService service;
    private final Clock clock = Clock.fixed(LocalDateTime.of(2026, 10, 11, 12, 0).toInstant(ZoneOffset.UTC), ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        service = new PostAttachmentService(repository, postRepository, scopeAuthorizer, blocked, storage, clock);
        lenient().when(blocked.blockedBetween(anyLong(), anyLong())).thenReturn(Mono.just(false));
    }

    private static FeedScope myScope() {
        return new FeedScope(Set.of(1L), Set.of(10L), Set.of(100L), Set.of(2026L));
    }

    private static Post post(Long institution, boolean shared) {
        Post post = new Post();
        post.setId(POST_ID);
        post.setAuthorAccountId(OTHER);
        post.setInstitutionId(institution);
        post.setClassId(institution == 1L ? 10L : 99L);
        post.setCourseId(institution == 1L ? 100L : 999L);
        post.setSchoolYearId(institution == 1L ? 2026L : 3000L);
        post.setSharedPublicly(shared);
        return post;
    }

    private static PostAttachment stored(Long id, Long postId, Long uploader) {
        return PostAttachment.builder().id(id).postId(postId).uploaderAccountId(uploader).kind(PostAttachment.FILE)
                .storageKey("feed-attachments/k" + id + ".pdf").fileName("a.pdf").mimeType("application/pdf").sizeBytes(10L).build();
    }

    private static byte[] pdf() {
        return "%PDF-1.4\n1 0 obj << /Type /Page >> endobj\n%%EOF".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    // ---- upload ---------------------------------------------------------------------------------

    @Test
    void anUploadIsStoredUnderAKeyThatDoesNotUseTheClientNameAndAnswersWithoutIt() {
        when(repository.countByUploaderAccountIdAndPostIdIsNull(ME)).thenReturn(Mono.just(0L));
        when(storage.put(anyString(), any(MediaType.class), any(byte[].class)))
                .thenAnswer(call -> Mono.just(new StoredObject(call.getArgument(0), "x")));
        when(repository.save(any(PostAttachment.class))).thenAnswer(call -> {
            PostAttachment a = call.getArgument(0);
            a.setId(7L);
            return Mono.just(a);
        });

        StepVerifier.create(service.upload(ME, "../../Relatório 1.pdf.exe", pdf()))
                .assertNext(view -> {
                    assertThat(view.id()).isEqualTo(7L);
                    assertThat(view.kind()).isEqualTo("FILE");
                    assertThat(view.mimeType()).isEqualTo("application/pdf");
                    assertThat(view.name()).isEqualTo("Relatório 1.pdf");
                })
                .verifyComplete();

        ArgumentCaptor<String> key = ArgumentCaptor.forClass(String.class);
        verify(storage).put(key.capture(), eq(MediaType.APPLICATION_PDF), any(byte[].class));
        assertThat(key.getValue()).startsWith("feed-attachments/").endsWith(".pdf").doesNotContain("exe").doesNotContain("..");
    }

    @Test
    void anUnsupportedFileIsRefusedBeforeAnythingIsStored() {
        StepVerifier.create(service.upload(ME, "run.exe", "MZ\u0090\u0000\u0003\u0000\u0000\u0000\u0004\u0000\u0000\u0000".getBytes(java.nio.charset.StandardCharsets.ISO_8859_1)))
                .expectErrorSatisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.UNSUPPORTED_MEDIA_TYPE))
                .verify();
        verify(storage, never()).put(anyString(), any(MediaType.class), any(byte[].class));
        verify(repository, never()).save(any());
    }

    @Test
    void anImageOverTheImageLimitIsTooLarge() {
        byte[] big = new byte[(int) AttachmentRules.MAX_IMAGE_BYTES + 1];
        byte[] png = AttachmentSnifferTest.png();
        System.arraycopy(png, 0, big, 0, png.length);
        StepVerifier.create(service.upload(ME, "big.png", big))
                .expectErrorSatisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE))
                .verify();
        verify(storage, never()).put(anyString(), any(MediaType.class), any(byte[].class));
    }

    @Test
    void tooManyUnpublishedUploadsAreRefused() {
        when(repository.countByUploaderAccountIdAndPostIdIsNull(ME)).thenReturn(Mono.just((long) AttachmentRules.MAX_PENDING_PER_ACCOUNT));
        StepVerifier.create(service.upload(ME, "a.pdf", pdf()))
                .expectErrorSatisfies(e -> assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS))
                .verify();
        verify(storage, never()).put(anyString(), any(MediaType.class), any(byte[].class));
    }

    @Test
    void theBytesAreRemovedWhenTheRowCannotBeSaved() {
        when(repository.countByUploaderAccountIdAndPostIdIsNull(ME)).thenReturn(Mono.just(0L));
        when(storage.put(anyString(), any(MediaType.class), any(byte[].class)))
                .thenAnswer(call -> Mono.just(new StoredObject(call.getArgument(0), "x")));
        when(repository.save(any(PostAttachment.class))).thenReturn(Mono.error(new IllegalStateException("db down")));
        when(storage.delete(anyString())).thenReturn(Mono.empty());

        StepVerifier.create(service.upload(ME, "a.pdf", pdf())).expectError(IllegalStateException.class).verify();
        verify(storage).delete(startsWithFeedAttachments());
    }

    private static String startsWithFeedAttachments() {
        return org.mockito.ArgumentMatchers.argThat(k -> k != null && k.startsWith("feed-attachments/"));
    }

    // ---- delivery -------------------------------------------------------------------------------

    @Test
    void anUnpublishedUploadIsReadOnlyByItsUploader() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, null, ME)));
        when(storage.get(anyString())).thenReturn(Mono.just(pdf()));

        StepVerifier.create(service.open(ME, 5L)).assertNext(d -> assertThat(d.bytes()).isEqualTo(pdf())).verifyComplete();
        StepVerifier.create(service.open(OTHER, 5L)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND)).verify();
    }

    @Test
    void aFileOfAPostInTheReadersSchoolIsDelivered() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, POST_ID, OTHER)));
        when(postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(POST_ID)).thenReturn(Mono.just(post(1L, false)));
        when(scopeAuthorizer.scopeOf(ME)).thenReturn(Mono.just(myScope()));
        when(storage.get(anyString())).thenReturn(Mono.just(pdf()));

        StepVerifier.create(service.open(ME, 5L)).expectNextCount(1).verifyComplete();
    }

    @Test
    void aFileOfAnotherSchoolIsNotFoundEvenWithItsId() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, POST_ID, OTHER)));
        when(postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(POST_ID)).thenReturn(Mono.just(post(2L, false)));
        when(scopeAuthorizer.scopeOf(ME)).thenReturn(Mono.just(myScope()));

        StepVerifier.create(service.open(ME, 5L)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND)).verify();
        verify(storage, never()).get(anyString());
    }

    @Test
    void aFileOfAPostSharedWithAllOfKixiIsDeliveredOutsideTheSchool() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, POST_ID, OTHER)));
        when(postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(POST_ID)).thenReturn(Mono.just(post(2L, true)));
        when(storage.get(anyString())).thenReturn(Mono.just(pdf()));

        StepVerifier.create(service.open(ME, 5L)).expectNextCount(1).verifyComplete();
    }

    @Test
    void aHiddenOrDeletedPostGivesNoFile() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, POST_ID, OTHER)));
        when(postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(POST_ID)).thenReturn(Mono.empty());

        StepVerifier.create(service.open(ME, 5L)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND)).verify();
        verify(storage, never()).get(anyString());
    }

    @Test
    void aBlockBetweenReaderAndAuthorHidesTheFile() {
        when(repository.findById(5L)).thenReturn(Mono.just(stored(5L, POST_ID, OTHER)));
        when(postRepository.findByIdAndIsHiddenFalseAndDeletedAtIsNull(POST_ID)).thenReturn(Mono.just(post(1L, false)));
        when(scopeAuthorizer.scopeOf(ME)).thenReturn(Mono.just(myScope()));
        when(blocked.blockedBetween(ME, OTHER)).thenReturn(Mono.just(true));

        StepVerifier.create(service.open(ME, 5L)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND)).verify();
        verify(storage, never()).get(anyString());
    }

    @Test
    void aLinkHasNoFileAndAnUnknownIdIsNotFound() {
        PostAttachment link = PostAttachment.builder().id(6L).postId(POST_ID).uploaderAccountId(OTHER)
                .kind(PostAttachment.LINK).linkUrl("https://a.com").linkDomain("a.com").build();
        when(repository.findById(6L)).thenReturn(Mono.just(link));
        when(repository.findById(404L)).thenReturn(Mono.empty());

        StepVerifier.create(service.open(ME, 6L)).expectError(ApiException.class).verify();
        StepVerifier.create(service.open(ME, 404L)).expectError(ApiException.class).verify();
    }

    // ---- discard --------------------------------------------------------------------------------

    @Test
    void onlyTheUploaderDiscardsAndOnlyBeforeItIsPublished() {
        PostAttachment pending = stored(5L, null, ME);
        when(repository.findById(5L)).thenReturn(Mono.just(pending));
        when(repository.delete(pending)).thenReturn(Mono.empty());
        when(storage.delete(anyString())).thenReturn(Mono.empty());

        StepVerifier.create(service.discard(OTHER, 5L)).expectError(ApiException.class).verify();
        verify(repository, never()).delete(any());
        StepVerifier.create(service.discard(ME, 5L)).verifyComplete();
        verify(storage).delete("feed-attachments/k5.pdf");

        when(repository.findById(8L)).thenReturn(Mono.just(stored(8L, POST_ID, ME)));
        StepVerifier.create(service.discard(ME, 8L)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT)).verify();
    }

    // ---- publishing -----------------------------------------------------------------------------

    @Test
    void aPostCannotTakeAnotherAccountsUploadOrOneAlreadyUsed() {
        when(repository.findAllById(List.of(5L))).thenReturn(Flux.just(stored(5L, null, OTHER)));
        StepVerifier.create(service.prepare(ME, List.of(5L), null)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.NOT_FOUND)).verify();

        when(repository.findAllById(List.of(6L))).thenReturn(Flux.just(stored(6L, POST_ID, ME)));
        StepVerifier.create(service.prepare(ME, List.of(6L), null)).expectError(ApiException.class).verify();

        when(repository.findAllById(List.of(7L))).thenReturn(Flux.empty());
        StepVerifier.create(service.prepare(ME, List.of(7L), null)).expectError(ApiException.class).verify();
    }

    @Test
    void prepareKeepsTheOrderAndNormalisesLinks() {
        when(repository.findAllById(List.of(9L, 5L))).thenReturn(Flux.just(stored(5L, null, ME), stored(9L, null, ME)));
        StepVerifier.create(service.prepare(ME, List.of(9L, 5L, 9L), List.of("https://www.khanacademy.org/math", "https://www.khanacademy.org/math")))
                .assertNext(prepared -> {
                    assertThat(prepared.files()).extracting(PostAttachment::getId).containsExactly(9L, 5L);
                    assertThat(prepared.links()).hasSize(1);
                    assertThat(prepared.links().get(0).domain()).isEqualTo("khanacademy.org");
                })
                .verifyComplete();
    }

    @Test
    void prepareRefusesBadLinksAndTooManyAttachments() {
        StepVerifier.create(service.prepare(ME, null, List.of("javascript:alert(1)"))).expectError(ApiException.class).verify();
        StepVerifier.create(service.prepare(ME, null, List.of("a", "b", "c", "d", "e", "f"))).expectError(ApiException.class).verify();
        StepVerifier.create(service.prepare(ME, List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L), List.of("https://a.com")))
                .expectError(ApiException.class).verify();
    }

    @Test
    void attachClaimsEachFileOnceAndAFailedClaimFailsThePublish() {
        PostAttachment a = stored(5L, null, ME);
        PostAttachment b = stored(9L, null, ME);
        when(repository.claim(eq(5L), eq(ME), eq(POST_ID), anyInt())).thenReturn(Mono.just(1));
        when(repository.claim(eq(9L), eq(ME), eq(POST_ID), anyInt())).thenReturn(Mono.just(0));
        var prepared = new PostAttachmentService.Prepared(List.of(a, b), List.of());

        StepVerifier.create(service.attach(ME, POST_ID, prepared)).expectErrorSatisfies(e ->
                assertThat(((ApiException) e).getStatus()).isEqualTo(HttpStatus.CONFLICT)).verify();
    }

    @Test
    void attachStoresLinksAfterTheFiles() {
        PostAttachment a = stored(5L, null, ME);
        when(repository.claim(eq(5L), eq(ME), eq(POST_ID), eq(0))).thenReturn(Mono.just(1));
        when(repository.save(any(PostAttachment.class))).thenAnswer(call -> {
            PostAttachment l = call.getArgument(0);
            l.setId(77L);
            return Mono.just(l);
        });
        var prepared = new PostAttachmentService.Prepared(List.of(a), List.of(AttachmentRules.link("https://www.wikipedia.org")));

        StepVerifier.create(service.attach(ME, POST_ID, prepared))
                .assertNext(list -> {
                    assertThat(list).extracting(AttachmentView::kind).containsExactly("FILE", "LINK");
                    assertThat(list.get(1).domain()).isEqualTo("wikipedia.org");
                    assertThat(list.get(1).linkUrl()).isEqualTo("https://www.wikipedia.org");
                })
                .verifyComplete();
    }

    @Test
    void cleanupDeletesAbandonedUploadsWithTheirBytes() {
        PostAttachment old = stored(5L, null, ME);
        when(repository.findAbandoned(any(LocalDateTime.class), anyInt())).thenReturn(Flux.just(old));
        when(storage.delete("feed-attachments/k5.pdf")).thenReturn(Mono.empty());
        when(repository.delete(old)).thenReturn(Mono.empty());

        StepVerifier.create(service.cleanupAbandoned()).expectNext(1L).verifyComplete();
        verify(storage).delete("feed-attachments/k5.pdf");
    }
}
