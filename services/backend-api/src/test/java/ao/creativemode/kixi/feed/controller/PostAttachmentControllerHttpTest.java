package ao.creativemode.kixi.feed.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;

import ao.creativemode.kixi.feed.dto.attachment.AttachmentView;
import ao.creativemode.kixi.feed.model.PostAttachment;
import ao.creativemode.kixi.feed.service.PostAttachmentService;
import ao.creativemode.kixi.identity.config.CorsConfig;
import ao.creativemode.kixi.identity.config.CorsProperties;
import ao.creativemode.kixi.identity.config.SecurityConfig;
import ao.creativemode.kixi.identity.security.JwtAuthenticationFilter;
import ao.creativemode.kixi.identity.service.JwtService;
import ao.creativemode.kixi.shared.exception.ApiAbuseRateLimitException;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.security.RequestIdWebFilter;
import ao.creativemode.kixi.shared.service.ApiAbuseRateLimiter;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClientConfigurer;
import org.springframework.web.reactive.function.BodyInserters;
import reactor.core.publisher.Mono;

@WebFluxTest(controllers = PostAttachmentController.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-only-secret-that-is-at-least-32-characters",
        "app.jwt.expiration-ms=86400000"
})
@Import({SecurityConfig.class, CorsConfig.class, CorsProperties.class,
        CurrentAccountService.class, JwtAuthenticationFilter.class, RequestIdWebFilter.class})
class PostAttachmentControllerHttpTest {

    @Autowired private WebTestClient client;
    @MockBean private JwtService jwtService;
    @MockBean private PostAttachmentService service;
    @MockBean private ApiAbuseRateLimiter abuseRateLimiter;

    private static WebTestClientConfigurer student() {
        return mockAuthentication(new UsernamePasswordAuthenticationToken("42", null,
                List.of(new SimpleGrantedAuthority("ROLE_STUDENT"))));
    }

    private static PostAttachment file(String kind, String mime, String name) {
        return PostAttachment.builder().id(5L).kind(kind).mimeType(mime).fileName(name).sizeBytes(10L).build();
    }

    private static org.springframework.util.MultiValueMap<String, org.springframework.http.HttpEntity<?>> multipart(byte[] body, String name) {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", new ByteArrayResource(body) {
            @Override public String getFilename() { return name; }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        return builder.build();
    }

    @Test
    void everyRouteRequiresAuthentication() {
        client.post().uri("/api/v1/feed/attachments").exchange().expectStatus().isUnauthorized();
        client.get().uri("/api/v1/feed/attachments/1/file").exchange().expectStatus().isUnauthorized();
        client.delete().uri("/api/v1/feed/attachments/1").exchange().expectStatus().isUnauthorized();
        verifyNoInteractions(service);
    }

    @Test
    void anUploadIsRateLimitedAndAnswers201WithTheViewAndNoStorageKey() {
        when(abuseRateLimiter.checkUpload(42L)).thenReturn(Mono.empty());
        when(service.upload(eq(42L), eq("a.pdf"), any(byte[].class)))
                .thenReturn(Mono.just(new AttachmentView(5L, "FILE", "a.pdf", "application/pdf", 10L, null, null)));

        client.mutateWith(student()).post().uri("/api/v1/feed/attachments")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart("%PDF-1.4 hello".getBytes(StandardCharsets.ISO_8859_1), "a.pdf")))
                .exchange()
                .expectStatus().isCreated()
                .expectBody()
                .jsonPath("$.id").isEqualTo(5)
                .jsonPath("$.kind").isEqualTo("FILE")
                .jsonPath("$.name").isEqualTo("a.pdf")
                .jsonPath("$.storageKey").doesNotExist()
                .jsonPath("$.linkUrl").doesNotExist();
        verify(abuseRateLimiter).checkUpload(42L);
    }

    @Test
    void aRateLimitedUploadIs429AndNothingIsStored() {
        when(abuseRateLimiter.checkUpload(anyLong())).thenReturn(Mono.error(new ApiAbuseRateLimitException("upload", 30)));

        client.mutateWith(student()).post().uri("/api/v1/feed/attachments")
                .contentType(MediaType.MULTIPART_FORM_DATA)
                .body(BodyInserters.fromMultipartData(multipart("%PDF-1.4 hello".getBytes(StandardCharsets.ISO_8859_1), "a.pdf")))
                .exchange()
                .expectStatus().isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        verifyNoInteractions(service);
    }

    @Test
    void aFileIsDeliveredAsADownloadWithTheDetectedTypeAndHardeningHeaders() {
        when(service.open(42L, 5L)).thenReturn(Mono.just(new PostAttachmentService.Download(
                file(PostAttachment.FILE, "application/pdf", "Relatório.pdf"), "%PDF-1.4".getBytes(StandardCharsets.ISO_8859_1))));

        client.mutateWith(student()).get().uri("/api/v1/feed/attachments/5/file").exchange()
                .expectStatus().isOk()
                .expectHeader().contentType(MediaType.APPLICATION_PDF)
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("Content-Security-Policy", "default-src 'none'; sandbox")
                .expectHeader().value(HttpHeaders.CONTENT_DISPOSITION, v -> assertThat(v).startsWith("attachment;").contains("Relat"))
                .expectHeader().value(HttpHeaders.CACHE_CONTROL, v -> assertThat(v).contains("private"));
    }

    @Test
    void anImageIsShownInlineAndAVideoSupportsRangeRequests() {
        when(service.open(42L, 6L)).thenReturn(Mono.just(new PostAttachmentService.Download(
                file(PostAttachment.IMAGE, "image/png", "a.png"), new byte[]{1, 2, 3})));
        client.mutateWith(student()).get().uri("/api/v1/feed/attachments/6/file").exchange()
                .expectStatus().isOk()
                .expectHeader().value(HttpHeaders.CONTENT_DISPOSITION, v -> assertThat(v).startsWith("inline;"));

        byte[] video = new byte[1000];
        when(service.open(42L, 7L)).thenReturn(Mono.just(new PostAttachmentService.Download(
                file(PostAttachment.VIDEO, "video/mp4", "a.mp4"), video)));
        client.mutateWith(student()).get().uri("/api/v1/feed/attachments/7/file")
                .header(HttpHeaders.RANGE, "bytes=0-99").exchange()
                .expectStatus().isEqualTo(HttpStatus.PARTIAL_CONTENT)
                .expectHeader().valueEquals(HttpHeaders.CONTENT_RANGE, "bytes 0-99/1000")
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff");
    }

    @Test
    void aFileTheCallerMayNotSeeIs404() {
        when(service.open(42L, 9L)).thenReturn(Mono.error(ApiException.notFound("Attachment not found")));
        client.mutateWith(student()).get().uri("/api/v1/feed/attachments/9/file").exchange().expectStatus().isNotFound();
    }

    @Test
    void discardingAnUploadAnswers204() {
        when(service.discard(42L, 5L)).thenReturn(Mono.empty());
        client.mutateWith(student()).delete().uri("/api/v1/feed/attachments/5").exchange().expectStatus().isNoContent();
        verify(service).discard(42L, 5L);
    }
}
