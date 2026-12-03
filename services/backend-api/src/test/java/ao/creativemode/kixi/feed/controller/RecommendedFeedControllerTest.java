package ao.creativemode.kixi.feed.controller;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockAuthentication;

import ao.creativemode.kixi.feed.dto.recommended.RecommendedFeedResponse;
import ao.creativemode.kixi.feed.dto.recommended.RecommendedItem;
import ao.creativemode.kixi.feed.service.RecommendedFeedService;
import ao.creativemode.kixi.identity.config.CorsConfig;
import ao.creativemode.kixi.identity.config.CorsProperties;
import ao.creativemode.kixi.identity.config.SecurityConfig;
import ao.creativemode.kixi.identity.security.JwtAuthenticationFilter;
import ao.creativemode.kixi.identity.service.JwtService;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.security.RequestIdWebFilter;
import ao.creativemode.kixi.shared.service.CurrentAccountService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.reactive.WebFluxTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClientConfigurer;
import reactor.core.publisher.Mono;

/** kixi#674: GET /api/v1/feed/recommended over HTTP with the real security chain. */
@WebFluxTest(controllers = RecommendedFeedController.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-only-secret-that-is-at-least-32-characters",
        "app.jwt.expiration-ms=86400000"
})
@Import({SecurityConfig.class, CorsConfig.class, CorsProperties.class,
        CurrentAccountService.class, JwtAuthenticationFilter.class, RequestIdWebFilter.class})
class RecommendedFeedControllerTest {

    @Autowired
    private WebTestClient client;

    @MockBean
    private JwtService jwtService;

    @MockBean
    private RecommendedFeedService service;

    @Test
    void anonymousCannotReadTheRecommendedFeed() {
        client.get().uri("/api/v1/feed/recommended").exchange().expectStatus().isUnauthorized();
    }

    @Test
    void aStudentGetsAPageOfItemsWithTheirReason() {
        when(service.recommended(42L, 2, 5)).thenReturn(Mono.just(new RecommendedFeedResponse(
                List.of(new RecommendedItem(RecommendedItem.KIND_STATEMENT, "Porque tentaste «Exame»", false, null,
                        new RecommendedItem.StatementSuggestion(9L, "Exame 2024", "Exame", "Matemática", "Escola A", null, 3))),
                2, 5, true)));

        client.mutateWith(student()).get().uri("/api/v1/feed/recommended?page=2&size=5")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.items[0].kind").isEqualTo("statement_suggestion")
                .jsonPath("$.items[0].reason").isEqualTo("Porque tentaste «Exame»")
                .jsonPath("$.items[0].statement.id").isEqualTo(9)
                .jsonPath("$.items[0].post").doesNotExist()
                .jsonPath("$.hasMore").isEqualTo(true);
    }

    @Test
    void theFirstPageOfTenIsTheDefault() {
        when(service.recommended(42L, 1, 10)).thenReturn(Mono.just(new RecommendedFeedResponse(List.of(), 1, 10, false)));

        client.mutateWith(student()).get().uri("/api/v1/feed/recommended").exchange().expectStatus().isOk();

        verify(service).recommended(42L, 1, 10);
    }

    @Test
    void aBadPageSizeIsABadRequest() {
        when(service.recommended(42L, 1, 500)).thenReturn(Mono.error(ApiException.badRequest("size must be between 1 and 20")));

        client.mutateWith(student()).get().uri("/api/v1/feed/recommended?size=500")
                .exchange().expectStatus().isBadRequest();
    }

    private static WebTestClientConfigurer student() {
        return mockAuthentication(new UsernamePasswordAuthenticationToken(
                "42", null, List.of(new SimpleGrantedAuthority("ROLE_STUDENT"))));
    }
}
