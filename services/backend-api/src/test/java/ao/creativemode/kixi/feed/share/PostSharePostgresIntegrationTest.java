package ao.creativemode.kixi.feed.share;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import ao.creativemode.kixi.identity.service.JwtService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/**
 * Sharing a post (kixi#700) end to end with real scope, SQL, PostgreSQL and Flyway: simple share and quote, the
 * idempotent repost, no chains, visibility inherited from the original, blocks, a deleted original, undo, the
 * recommended feed without repeats and the author's notification.
 */
@SpringBootTest(properties = {
        "spring.r2dbc.pool.max-size=2",
        "spring.r2dbc.pool.initial-size=0",
        "app.jwt.secret=feed-integration-test-secret-which-is-long-enough",
        "app.simulations.expiry-enabled=false",
        "ocr.service.url=http://127.0.0.1:1",
        "ocr.service.api-key=test"
})
@EnabledIfEnvironmentVariable(named = "KIXI_POSTGRES_TESTS", matches = "true")
class PostSharePostgresIntegrationTest {
    private static final long AUTHOR = 700401L;
    private static final long SHARER = 700402L;
    private static final long CLASSMATE = 700403L;
    private static final long OTHER_SCHOOL = 700404L;
    private static final long OTHER_SCHOOL_MATE = 700405L;
    private static final long OTHER_COURSE_STUDENT = 700406L;
    private static final String ALL = "700401,700402,700403,700404,700405,700406";
    private static final long INSTITUTION = 700401L;
    private static final long OTHER_INSTITUTION = 700402L;
    private static final long YEAR = 700401L;
    private static final long OTHER_YEAR = 700402L;
    private static final long COURSE = 700401L;
    private static final long OTHER_COURSE = 700402L;
    private static final long OTHER_SCHOOL_COURSE = 700403L;
    private static final long CLASS = 700401L;
    private static final long CLASS_OTHER_COURSE = 700402L;
    private static final long CLASS_OTHER_SCHOOL = 700403L;

    @Autowired
    private ApplicationContext context;
    @Autowired
    private DatabaseClient database;
    @Autowired
    private JwtService jwtService;

    private WebTestClient client;
    private String authorToken;
    private String sharerToken;
    private String classmateToken;
    private String otherSchoolToken;
    private String otherSchoolMateToken;
    private String otherCourseToken;

    @DynamicPropertySource
    static void postgres(DynamicPropertyRegistry registry) {
        String host = env("KIXI_POSTGRES_HOST", "localhost");
        String port = env("KIXI_POSTGRES_PORT", "5433");
        String name = env("KIXI_POSTGRES_DATABASE", "kixi_exam_room_it");
        String user = env("KIXI_POSTGRES_USER", "kixi");
        String password = env("KIXI_POSTGRES_PASSWORD", "kixi_secret");
        registry.add("spring.r2dbc.url", () -> "r2dbc:postgresql://" + host + ":" + port + "/" + name);
        registry.add("spring.r2dbc.username", () -> user);
        registry.add("spring.r2dbc.password", () -> password);
        registry.add("spring.flyway.url", () -> "jdbc:postgresql://" + host + ":" + port + "/" + name);
        registry.add("spring.flyway.user", () -> user);
        registry.add("spring.flyway.password", () -> password);
    }

    @BeforeEach
    void fixture() {
        client = WebTestClient.bindToApplicationContext(context).apply(springSecurity())
                .configureClient().responseTimeout(Duration.ofSeconds(20)).build();
        String mine = "(SELECT id FROM posts WHERE author_account_id IN (" + ALL + "))";
        sql("UPDATE posts SET shared_post_id = NULL WHERE author_account_id IN (" + ALL + ")");
        sql("DELETE FROM post_reports WHERE post_id IN " + mine);
        sql("DELETE FROM post_comments WHERE post_id IN " + mine);
        sql("DELETE FROM post_reactions WHERE post_id IN " + mine);
        sql("DELETE FROM posts WHERE author_account_id IN (" + ALL + ")");
        sql("DELETE FROM moderation_blocks WHERE account_low IN (" + ALL + ") OR account_high IN (" + ALL + ")");
        sql("DELETE FROM feed_rate_limits WHERE rate_key LIKE 'account:7004%'");
        sql("DELETE FROM enrollments WHERE account_id = 700407");
        sql("DELETE FROM account_roles WHERE account_id = 700407");
        sql("DELETE FROM users WHERE account_id = 700407");
        sql("DELETE FROM accounts WHERE id = 700407");
        sql("DELETE FROM enrollments WHERE account_id IN (" + ALL + ")");
        sql("DELETE FROM account_roles WHERE account_id IN (" + ALL + ")");
        sql("DELETE FROM users WHERE account_id IN (" + ALL + ")");
        sql("DELETE FROM accounts WHERE id IN (" + ALL + ")");
        sql("DELETE FROM classes WHERE id IN (" + CLASS + "," + CLASS_OTHER_COURSE + "," + CLASS_OTHER_SCHOOL + ")");
        sql("DELETE FROM courses WHERE id IN (" + COURSE + "," + OTHER_COURSE + "," + OTHER_SCHOOL_COURSE + ")");
        sql("DELETE FROM institutions WHERE id IN (" + INSTITUTION + "," + OTHER_INSTITUTION + ")");
        sql("DELETE FROM school_years WHERE id IN (" + YEAR + "," + OTHER_YEAR + ")");

        sql("INSERT INTO institutions (id, code, name, created_at, updated_at) VALUES (" + INSTITUTION
                + ", 'I700A', 'Partilha A', now(), now()), (" + OTHER_INSTITUTION + ", 'I700B', 'Partilha B', now(), now())");
        sql("INSERT INTO school_years (id, start_year, end_year, created_at, updated_at) VALUES (" + YEAR
                + ", 2524, 2525, now(), now()), (" + OTHER_YEAR + ", 2525, 2526, now(), now())");
        sql("INSERT INTO courses (id, code, name, institution_id, created_at, updated_at) VALUES (" + COURSE
                + ", 'C700A', 'Curso A', " + INSTITUTION + ", now(), now()), (" + OTHER_COURSE + ", 'C700B', 'Curso B', "
                + INSTITUTION + ", now(), now()), (" + OTHER_SCHOOL_COURSE + ", 'C700C', 'Curso C', " + OTHER_INSTITUTION
                + ", now(), now())");
        sql("INSERT INTO classes (id, code, grade, course_id, school_year_id, institution_id, created_at, updated_at) VALUES ("
                + CLASS + ", 'P700A', 12, " + COURSE + ", " + YEAR + ", " + INSTITUTION + ", now(), now()), ("
                + CLASS_OTHER_COURSE + ", 'P700B', 12, " + OTHER_COURSE + ", " + OTHER_YEAR + ", " + INSTITUTION
                + ", now(), now()), (" + CLASS_OTHER_SCHOOL + ", 'P700C', 12, " + OTHER_SCHOOL_COURSE + ", " + YEAR + ", "
                + OTHER_INSTITUTION + ", now(), now())");
        sql("INSERT INTO accounts (id, username, email, password_hash, email_verified, active) VALUES "
                + "(700401, 'sh-700-a', 'sh-700-a@kixi.test', 'x', true, true), "
                + "(700402, 'sh-700-b', 'sh-700-b@kixi.test', 'x', true, true), "
                + "(700403, 'sh-700-c', 'sh-700-c@kixi.test', 'x', true, true), "
                + "(700404, 'sh-700-d', 'sh-700-d@kixi.test', 'x', true, true), "
                + "(700405, 'sh-700-e', 'sh-700-e@kixi.test', 'x', true, true), "
                + "(700406, 'sh-700-f', 'sh-700-f@kixi.test', 'x', true, true)");
        sql("INSERT INTO users (account_id, first_name, last_name) VALUES (700401, 'Ana', 'Neto'), "
                + "(700402, 'Bruno', 'Silva'), (700403, 'Carla', 'Dias'), (700404, 'Dino', 'Costa'), "
                + "(700405, 'Eva', 'Lopes'), (700406, 'Filipe', 'Reis')");
        sql("INSERT INTO account_roles (account_id, role_id) SELECT a.id, r.id FROM (VALUES (700401), (700402), (700403), "
                + "(700404), (700405), (700406)) AS a(id) CROSS JOIN roles r WHERE r.name = 'STUDENT'");
        sql("INSERT INTO enrollments (account_id, class_id, school_year_id, status, created_at, updated_at) VALUES "
                + "(700401, " + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now()), "
                + "(700402, " + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now()), "
                + "(700403, " + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now()), "
                + "(700404, " + CLASS_OTHER_SCHOOL + ", " + YEAR + ", 'ACTIVE', now(), now()), "
                + "(700405, " + CLASS_OTHER_SCHOOL + ", " + YEAR + ", 'ACTIVE', now(), now()), "
                + "(700406, " + CLASS_OTHER_COURSE + ", " + OTHER_YEAR + ", 'ACTIVE', now(), now())");
        authorToken = jwtService.generateToken(AUTHOR, List.of("STUDENT"));
        sharerToken = jwtService.generateToken(SHARER, List.of("STUDENT"));
        classmateToken = jwtService.generateToken(CLASSMATE, List.of("STUDENT"));
        otherSchoolToken = jwtService.generateToken(OTHER_SCHOOL, List.of("STUDENT"));
        otherSchoolMateToken = jwtService.generateToken(OTHER_SCHOOL_MATE, List.of("STUDENT"));
        otherCourseToken = jwtService.generateToken(OTHER_COURSE_STUDENT, List.of("STUDENT"));
    }

    @Test
    void aSimpleShareEmbedsTheOriginalAndRepeatingItChangesNothing() {
        long original = createPost(authorToken, "Uma dúvida de Matemática", false);

        AtomicLong share = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange()
                .expectStatus().isCreated().expectBody()
                .jsonPath("$.type").isEqualTo("share")
                .jsonPath("$.content").isEqualTo("")
                .jsonPath("$.authorAccountId").isEqualTo((int) SHARER)
                .jsonPath("$.sharedPost.id").isEqualTo((int) original)
                .jsonPath("$.sharedPost.available").isEqualTo(true)
                .jsonPath("$.sharedPost.authorName").isEqualTo("Ana N.")
                .jsonPath("$.sharedPost.excerpt").isEqualTo("Uma dúvida de Matemática")
                .jsonPath("$.shareCount").isEqualTo(1)
                .jsonPath("$.sharedByMe").isEqualTo(true)
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));

        // Again: the same share, answered 200, still one in the count.
        bearer(sharerToken).post().uri(sharesOf(original)).exchange()
                .expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo((int) share.get())
                .jsonPath("$.shareCount").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM posts WHERE type = 'share' AND shared_post_id = " + original)).isEqualTo(1);

        // The original now carries the counter, and each reader sees their own state.
        bearer(authorToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + original + ")].shareCount").isEqualTo(1)
                .jsonPath("$[?(@.id == " + original + ")].sharedByMe").isEqualTo(false)
                .jsonPath("$[?(@.id == " + share.get() + ")].sharedPost.id").isEqualTo((int) original);
        bearer(sharerToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + original + ")].sharedByMe").isEqualTo(true)
                // On the share itself the numbers are the original's: sharing it means sharing the original.
                .jsonPath("$[?(@.id == " + share.get() + ")].shareCount").isEqualTo(1);
    }

    @Test
    void aPostCanBeOpenedByIdOnlyByWhoCouldSeeIt() {
        long original = createPost(authorToken, "Para abrir pelo link", false);
        long open = createPost(authorToken, "Aberta a todo o Kixi", true);
        AtomicLong share = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));

        bearer(classmateToken).get().uri("/api/v1/feed/posts/" + original).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.id").isEqualTo((int) original).jsonPath("$.shareCount").isEqualTo(1);
        bearer(classmateToken).get().uri("/api/v1/feed/posts/" + share.get()).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.sharedPost.excerpt").isEqualTo("Para abrir pelo link");
        bearer(otherSchoolToken).get().uri("/api/v1/feed/posts/" + original).exchange().expectStatus().isNotFound();
        bearer(otherSchoolToken).get().uri("/api/v1/feed/posts/" + open).exchange().expectStatus().isOk();
        bearer(otherSchoolToken).get().uri("/api/v1/feed/posts/9999999").exchange().expectStatus().isNotFound();

        // A share planted in a class that cannot see its original never carries the original out.
        sql("INSERT INTO posts (author_account_id, institution_id, school_year_id, course_id, class_id, type, content, "
                + "is_auto_generated, is_hidden, shared_post_id, created_at, updated_at) VALUES (" + OTHER_COURSE_STUDENT
                + ", " + INSTITUTION + ", " + OTHER_YEAR + ", " + OTHER_COURSE + ", " + CLASS_OTHER_COURSE
                + ", 'share', '', false, false, " + original + ", now(), now())");
        Long planted = database.sql("SELECT MAX(id) FROM posts WHERE author_account_id = " + OTHER_COURSE_STUDENT)
                .map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
        bearer(otherCourseToken).get().uri("/api/v1/feed/posts/" + planted).exchange().expectStatus().isNotFound();

        bearer(authorToken).delete().uri("/api/v1/feed/posts/" + original).exchange().expectStatus().isNoContent();
        bearer(classmateToken).get().uri("/api/v1/feed/posts/" + original).exchange().expectStatus().isNotFound();
        bearer(classmateToken).get().uri("/api/v1/feed/posts/" + share.get()).exchange().expectStatus().isNotFound();
    }

    @Test
    void aQuoteCarriesTheCommentAndSeveralAreAllowed() {
        long original = createPost(authorToken, "Resolução do exercício 3", false);

        shareWithComment(sharerToken, original, "Muito bem explicado, vale a pena ver")
                .expectStatus().isCreated().expectBody()
                .jsonPath("$.type").isEqualTo("quote")
                .jsonPath("$.content").isEqualTo("Muito bem explicado, vale a pena ver")
                .jsonPath("$.sharedPost.id").isEqualTo((int) original);
        shareWithComment(sharerToken, original, "E outra vez, com outra nota").expectStatus().isCreated();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();

        assertThat(count("SELECT COUNT(*) FROM posts WHERE shared_post_id = " + original + " AND type = 'quote'")).isEqualTo(2);
        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + original + ")].shareCount").isEqualTo(3);
    }

    @Test
    void aCommentOverTheLimitIsRefused() {
        long original = createPost(authorToken, "Limite do comentário", false);
        shareWithComment(sharerToken, original, "x".repeat(2001)).expectStatus().isBadRequest();
    }

    @Test
    void nobodySharesTheirOwnPostNorAutomaticOnesNorAnUnknownOne() {
        long original = createPost(authorToken, "A minha própria publicação", false);
        bearer(authorToken).post().uri(sharesOf(original)).exchange().expectStatus().isBadRequest();
        bearer(sharerToken).post().uri(sharesOf(9_999_999L)).exchange().expectStatus().isNotFound();
        assertThat(count("SELECT COUNT(*) FROM posts WHERE shared_post_id IS NOT NULL")).isZero();
    }

    @Test
    void sharingAShareSharesTheOriginalAndNeverBuildsAChain() {
        long original = createPost(authorToken, "A origem da conversa", false);
        AtomicLong share = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));

        bearer(classmateToken).post().uri(sharesOf(share.get())).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.sharedPost.id").isEqualTo((int) original)
                .jsonPath("$.shareCount").isEqualTo(2);
        shareWithComment(classmateToken, share.get(), "Concordo com isto").expectStatus().isCreated().expectBody()
                .jsonPath("$.sharedPost.id").isEqualTo((int) original);

        assertThat(count("SELECT COUNT(*) FROM posts p JOIN posts o ON o.id = p.shared_post_id WHERE o.shared_post_id IS NOT NULL"))
                .isZero();
        // The author of the original cannot share the share of their own post either.
        bearer(authorToken).post().uri(sharesOf(share.get())).exchange().expectStatus().isBadRequest();
    }

    @Test
    void aSchoolOnlyPostCannotBeSharedFromOutsideItsSchool() {
        long original = createPost(authorToken, "Só para a escola A", false);
        bearer(otherSchoolToken).post().uri(sharesOf(original)).exchange().expectStatus().isNotFound();
        // Same school, but a class of another course and school year: not in that student's scope either.
        bearer(otherCourseToken).post().uri(sharesOf(original)).exchange().expectStatus().isNotFound();
        assertThat(count("SELECT COUNT(*) FROM posts WHERE shared_post_id IS NOT NULL")).isZero();
    }

    @Test
    void aShareOfAPostIsOnlyShownToWhoCouldSeeTheOriginal() {
        long original = createPost(authorToken, "Só a turma A vê", false);
        // A share by someone of another course, planted in their class: the original is out of their reach.
        sql("INSERT INTO posts (author_account_id, institution_id, school_year_id, course_id, class_id, type, content, "
                + "is_auto_generated, is_hidden, shared_post_id, created_at, updated_at) VALUES (" + OTHER_COURSE_STUDENT
                + ", " + INSTITUTION + ", " + OTHER_YEAR + ", " + OTHER_COURSE + ", " + CLASS_OTHER_COURSE
                + ", 'share', '', false, false, " + original + ", now(), now())");
        bearer(otherCourseToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .json("[]");
        // A real share by a classmate is visible to the classmates, and the other school sees nothing of it.
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();
        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(2);
        bearer(otherSchoolToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .json("[]");
    }

    @Test
    void aPublicPostCanBeSharedIntoAnotherSchoolButTheShareStaysInTheSharersSchool() {
        long original = createPost(authorToken, "Aberta a todo o Kixi", true);

        bearer(otherSchoolToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.institutionId").isEqualTo((int) OTHER_INSTITUTION)
                .jsonPath("$.classId").isEqualTo((int) CLASS_OTHER_SCHOOL)
                .jsonPath("$.sharedPost.available").isEqualTo(true);

        // The sharer's classmate sees the share with the embedded original although it is from another school.
        bearer(otherSchoolMateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].type").isEqualTo("share")
                .jsonPath("$[0].sharedPost.excerpt").isEqualTo("Aberta a todo o Kixi");
        // Nobody of the author's school or of a third class gets the other school's share in their feed.
        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1);
        bearer(otherCourseToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .json("[]");
    }

    @Test
    void aBlockStopsSharingInBothDirectionsAndHidesTheShare() {
        long original = createPost(authorToken, "Entre bloqueados", false);
        AtomicLong share = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));

        sql("INSERT INTO moderation_blocks (account_low, account_high) VALUES (" + AUTHOR + ", " + SHARER + ")");

        // The block is between the author and the sharer: a classmate in neither side still sees the share.
        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + share.get() + ")]").isNotEmpty();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isNotFound();
        bearer(authorToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + share.get() + ")]").isEmpty();

        // The author of the original blocking a third person hides the share from them too: C blocks A and sees none of it.
        sql("INSERT INTO moderation_blocks (account_low, account_high) VALUES (" + AUTHOR + ", " + CLASSMATE + ")");
        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + share.get() + ")]").isEmpty();
    }

    @Test
    void aDeletedOriginalTakesTheSimpleShareOutAndLeavesTheQuoteWithAPlaceholderThatLeaksNothing() {
        long original = createPost(authorToken, "Vou apagar isto", false);
        AtomicLong share = new AtomicLong();
        AtomicLong quote = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));
        shareWithComment(classmateToken, original, "Isto ajudou-me").expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> quote.set(((Number) v).longValue()));

        bearer(authorToken).delete().uri("/api/v1/feed/posts/" + original).exchange().expectStatus().isNoContent();

        String feed = bearer(sharerToken).get().uri("/api/v1/feed/posts?limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + share.get() + ")]").isEmpty()
                .jsonPath("$[?(@.id == " + quote.get() + ")].sharedPost.available").isEqualTo(false)
                .jsonPath("$[?(@.id == " + quote.get() + ")].content").isEqualTo("Isto ajudou-me")
                .returnResult().toString();
        assertThat(feed).doesNotContain("Vou apagar isto");
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isNotFound();
    }

    @Test
    void aReportedOriginalShowsAsUnavailableInsideAQuote() {
        long original = createPost(authorToken, "Conteúdo denunciado", false);
        AtomicLong quote = new AtomicLong();
        shareWithComment(sharerToken, original, "Vejam isto aqui").expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> quote.set(((Number) v).longValue()));
        report(classmateToken, original);
        report(sharerToken, original);

        bearer(classmateToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + quote.get() + ")].sharedPost.available").isEqualTo(false)
                .jsonPath("$[?(@.id == " + quote.get() + ")].sharedPost.excerpt").doesNotExist();
    }

    @Test
    void undoingRemovesOnlyTheCallersSimpleShareAndIsIdempotent() {
        long original = createPost(authorToken, "Para desfazer", false);
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();
        bearer(classmateToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();
        shareWithComment(sharerToken, original, "Uma citação que fica").expectStatus().isCreated();

        bearer(sharerToken).delete().uri(sharesOf(original)).exchange().expectStatus().isNoContent();
        bearer(sharerToken).delete().uri(sharesOf(original)).exchange().expectStatus().isNoContent();

        assertThat(count("SELECT COUNT(*) FROM posts WHERE type = 'share' AND deleted_at IS NULL AND shared_post_id = "
                + original)).isEqualTo(1);
        bearer(sharerToken).get().uri("/api/v1/feed/posts?limit=10").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id == " + original + ")].sharedByMe").isEqualTo(false)
                .jsonPath("$[?(@.id == " + original + ")].shareCount").isEqualTo(2);
        // And it can be shared again afterwards.
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();
        bearer(sharerToken).delete().uri(sharesOf(9_999_999L)).exchange().expectStatus().isNotFound();
    }

    @Test
    void aShareIsNeitherEditableNorCreatableThroughTheGenericRoute() {
        long original = createPost(authorToken, "Rotas gerais", false);
        AtomicLong share = new AtomicLong();
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(v -> share.set(((Number) v).longValue()));
        bearer(sharerToken).put().uri("/api/v1/feed/posts/" + share.get()).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"content\":\"Mudar o texto da partilha\"}").exchange().expectStatus().isEqualTo(409);
        bearer(sharerToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"SHARE\",\"classId\":" + CLASS + ",\"content\":\"Falso\"}")
                .exchange().expectStatus().isBadRequest();
        // The sharer can delete their own share like any post.
        bearer(sharerToken).delete().uri("/api/v1/feed/posts/" + share.get()).exchange().expectStatus().isNoContent();
    }

    @Test
    void theRecommendedFeedShowsTheStoryOnceAndTheAuthorGetsOneAggregatedNotification() {
        long original = createPost(authorToken, "Uma história só uma vez", false);
        bearer(sharerToken).post().uri(sharesOf(original)).exchange().expectStatus().isCreated();
        shareWithComment(classmateToken, original, "A minha opinião sobre isto").expectStatus().isCreated();

        // The viewer is in the same class as the sharers; the original is also a candidate for the author's classmates.
        String body = new String(bearer(otherCourseToken).get().uri("/api/v1/feed/recommended?size=20").exchange()
                .expectStatus().isOk().expectBody().returnResult().getResponseBody());
        assertThat(body).doesNotContain("Uma história só uma vez");

        // Someone of the same class, who is neither author nor sharer, would get the three as candidates: one stays.
        sql("INSERT INTO accounts (id, username, email, password_hash, email_verified, active) VALUES (700407, 'sh-700-g', "
                + "'sh-700-g@kixi.test', 'x', true, true)");
        sql("INSERT INTO users (account_id, first_name, last_name) VALUES (700407, 'Gil', 'Pinto')");
        sql("INSERT INTO account_roles (account_id, role_id) SELECT 700407, id FROM roles WHERE name = 'STUDENT'");
        sql("INSERT INTO enrollments (account_id, class_id, school_year_id, status, created_at, updated_at) VALUES (700407, "
                + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now())");
        String recommended = jwtService.generateToken(700407L, List.of("STUDENT"));
        // Statement suggestions may come along on a shared database: only the post cards count.
        List<Long> story = database.sql("SELECT id FROM posts WHERE id = " + original + " OR shared_post_id = " + original)
                .map((row, meta) -> row.get(0, Long.class)).all().collectList().block(Duration.ofSeconds(10));
        assertThat(story).hasSize(3);
        bearer(recommended).get().uri("/api/v1/feed/recommended?size=20").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items[?(@.kind == 'post')].post.id").value(ids -> assertThat(((List<?>) ids).stream()
                        .map(id -> ((Number) id).longValue()).filter(story::contains).toList()).hasSize(1));

        bearer(authorToken).get().uri("/api/v1/feed/shares/received").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].postId").isEqualTo((int) original)
                .jsonPath("$[0].shareCount").isEqualTo(2)
                .jsonPath("$[0].lastSharerName").exists();
        bearer(sharerToken).get().uri("/api/v1/feed/shares/received").exchange().expectStatus().isOk().expectBody()
                .json("[]");
    }

    // ---- helpers -----------------------------------------------------------------------------------

    private WebTestClient.ResponseSpec shareWithComment(String token, long postId, String comment) {
        return bearer(token).post().uri(sharesOf(postId)).contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"comment\":\"" + comment + "\"}").exchange();
    }

    private void report(String token, long postId) {
        bearer(token).post().uri("/api/v1/feed/posts/" + postId + "/reports").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"reason\":\"Conteúdo impróprio\"}").exchange().expectStatus().isCreated();
    }

    private static String sharesOf(long postId) {
        return "/api/v1/feed/posts/" + postId + "/shares";
    }

    private long createPost(String token, String content, boolean publicly) {
        AtomicLong postId = new AtomicLong();
        bearer(token).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS + ",\"content\":\"" + content
                        + "\",\"sharePublicly\":" + publicly + "}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));
        return postId.get();
    }

    private long count(String statement) {
        Long total = database.sql(statement).map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
        return total == null ? 0L : total;
    }

    private WebTestClient bearer(String token) {
        return client.mutate().defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    private void sql(String statement) {
        database.sql(statement).fetch().rowsUpdated().block(Duration.ofSeconds(10));
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
