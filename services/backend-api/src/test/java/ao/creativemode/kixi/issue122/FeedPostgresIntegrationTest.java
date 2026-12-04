package ao.creativemode.kixi.issue122;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import ao.creativemode.kixi.identity.service.JwtService;
import ao.creativemode.kixi.shared.service.SimulationCardUpdater;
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

/** The feed's main HTTP path with real scope, repositories, PostgreSQL and Flyway. */
@SpringBootTest(properties = {
        "spring.r2dbc.pool.max-size=2",
        "spring.r2dbc.pool.initial-size=0",
        "app.jwt.secret=feed-integration-test-secret-which-is-long-enough",
        "app.simulations.expiry-enabled=false",
        "ocr.service.url=http://127.0.0.1:1",
        "ocr.service.api-key=test"
})
@EnabledIfEnvironmentVariable(named = "KIXI_POSTGRES_TESTS", matches = "true")
class FeedPostgresIntegrationTest {
    private static final long STUDENT = 122401L;
    private static final long OTHER_STUDENT = 122402L;
    private static final long CLASSMATE = 122403L;
    /** The moderator of issue #313. 122404 on purpose: 122403 is already the classmate above,
     *  and two accounts on one id is a fixture that lies rather than one that fails. */
    private static final long ADMIN = 122404L;
    private static final long INSTITUTION = 122401L;
    private static final long OTHER_INSTITUTION = 122402L;
    private static final long YEAR = 122401L;
    private static final long COURSE = 122401L;
    private static final long OTHER_COURSE = 122402L;
    private static final long CLASS = 122401L;
    private static final long OTHER_CLASS = 122402L;

    @Autowired
    private ApplicationContext context;
    @Autowired
    private DatabaseClient database;
    @Autowired
    private JwtService jwtService;
    @Autowired
    private SimulationCardUpdater cardUpdater;

    private WebTestClient client;
    private String studentToken;
    private String otherStudentToken;
    private String classmateToken;
    private String adminToken;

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
        sql("DELETE FROM post_reports WHERE post_id IN (SELECT id FROM posts WHERE author_account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + "))");
        sql("DELETE FROM post_comments WHERE post_id IN (SELECT id FROM posts WHERE author_account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + "))");
        sql("DELETE FROM post_reactions WHERE post_id IN (SELECT id FROM posts WHERE author_account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + "))");
        sql("DELETE FROM posts WHERE author_account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + ")");
        sql("DELETE FROM simulations WHERE id IN (587001, 587002, 587003)");
        sql("DELETE FROM statements WHERE id IN (587001, 587002)");
        sql("DELETE FROM subjects WHERE id = 587001");
        sql("DELETE FROM feed_rate_limits WHERE rate_key IN ('account:" + STUDENT + "','account:" + OTHER_STUDENT
                + "','account:" + CLASSMATE + "','account:" + ADMIN + "')");
        sql("DELETE FROM enrollments WHERE account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + ")");
        sql("DELETE FROM account_roles WHERE account_id IN ("
                + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + ")");
        sql("DELETE FROM users WHERE account_id IN (" + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + ")");
        sql("DELETE FROM accounts WHERE id IN (" + STUDENT + "," + OTHER_STUDENT + "," + CLASSMATE + "," + ADMIN + ")");
        sql("DELETE FROM classes WHERE id IN (" + CLASS + "," + OTHER_CLASS + ")");
        sql("DELETE FROM courses WHERE id IN (" + COURSE + "," + OTHER_COURSE + ")");
        sql("DELETE FROM institutions WHERE id IN (" + INSTITUTION + "," + OTHER_INSTITUTION + ")");
        sql("DELETE FROM school_years WHERE id = " + YEAR);

        sql("INSERT INTO institutions (id, code, name, created_at, updated_at) VALUES (" + INSTITUTION
                + ", 'I122FA', 'Feed #122 A', now(), now()), (" + OTHER_INSTITUTION
                + ", 'I122FB', 'Feed #122 B', now(), now())");
        sql("INSERT INTO school_years (id, start_year, end_year, created_at, updated_at) VALUES (" + YEAR
                + ", 2424, 2425, now(), now())");
        sql("INSERT INTO courses (id, code, name, institution_id, created_at, updated_at) VALUES (" + COURSE
                + ", 'C122FA', 'Feed A', " + INSTITUTION + ", now(), now()), (" + OTHER_COURSE
                + ", 'C122FB', 'Feed B', " + OTHER_INSTITUTION + ", now(), now())");
        sql("INSERT INTO classes (id, code, grade, course_id, school_year_id, institution_id, created_at, updated_at) VALUES ("
                + CLASS + ", 'F122A', 12, " + COURSE + ", " + YEAR + ", " + INSTITUTION + ", now(), now()), ("
                + OTHER_CLASS + ", 'F122B', 12, " + OTHER_COURSE + ", " + YEAR + ", " + OTHER_INSTITUTION + ", now(), now())");
        sql("INSERT INTO accounts (id, username, email, password_hash, email_verified, active) VALUES ("
                + STUDENT + ", 'feed-122-a', 'feed-122-a@kixi.test', 'x', true, true), ("
                + OTHER_STUDENT + ", 'feed-122-b', 'feed-122-b@kixi.test', 'x', true, true), ("
                + CLASSMATE + ", 'feed-122-c', 'feed-122-c@kixi.test', 'x', true, true), ("
                + ADMIN + ", 'feed-122-admin', 'feed-122-admin@kixi.test', 'x', true, true)");
        // The moderator deliberately has no row here: an account with no profile is not a
        // person, and moderation never needs to name it.
        sql("INSERT INTO users (account_id, first_name, last_name) VALUES ("
                + STUDENT + ", 'Ana', 'Neto'), (" + OTHER_STUDENT + ", 'Carla', 'Dias'), ("
                + CLASSMATE + ", 'Bruno', 'Silva')");
        sql("INSERT INTO account_roles (account_id, role_id) SELECT " + ADMIN + ", id FROM roles WHERE name = 'ADMIN'");
        // Um aluno registado tem sempre o papel na base, de onde o login o tira para o token; desde kixi#450 o filtro confirma-o ali.
        sql("INSERT INTO account_roles (account_id, role_id) SELECT a.id, r.id FROM (VALUES ("
                + STUDENT + "), (" + OTHER_STUDENT + "), (" + CLASSMATE + ")) AS a(id) CROSS JOIN roles r WHERE r.name = 'STUDENT'");
        sql("INSERT INTO enrollments (account_id, class_id, school_year_id, status, created_at, updated_at) VALUES ("
                + STUDENT + ", " + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now()), ("
                + OTHER_STUDENT + ", " + OTHER_CLASS + ", " + YEAR + ", 'ACTIVE', now(), now()), ("
                + CLASSMATE + ", " + CLASS + ", " + YEAR + ", 'ACTIVE', now(), now())");
        studentToken = jwtService.generateToken(STUDENT, List.of("STUDENT"));
        otherStudentToken = jwtService.generateToken(OTHER_STUDENT, List.of("STUDENT"));
        classmateToken = jwtService.generateToken(CLASSMATE, List.of("STUDENT"));
        adminToken = jwtService.generateToken(ADMIN, List.of("ADMIN"));
    }

    @Test
    void realFeedPathCreatesListsAndScopesSocialActions() {
        AtomicLong postId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS
                        + ",\"title\":\"Topic\",\"content\":\"A real feed post\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.institutionId").isEqualTo((int) INSTITUTION)
                .jsonPath("$.classId").isEqualTo((int) CLASS)
                .jsonPath("$.commentCount").isEqualTo(0)
                .jsonPath("$.hasReacted").isEqualTo(false)
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));

        long id = postId.get();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=1")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].id").isEqualTo((int) id);
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Useful\"}")
                .exchange().expectStatus().isCreated();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + id + "/reactions")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"reaction\":\"APPLAUSE\"}")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.reacted").isEqualTo(true);
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + id + "/reports")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"reason\":\"Needs review\"}")
                .exchange().expectStatus().isCreated();

        bearer(otherStudentToken).get().uri("/api/v1/feed/posts").exchange()
                .expectStatus().isOk().expectBody().json("[]");
        bearer(otherStudentToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Out of scope\"}")
                .exchange().expectStatus().isNotFound();
    }

    /**
     * The conversation, read back over HTTP with PostgreSQL behind the derived query.
     *
     * <p>Chronological, masked names, and the reader's own row marked — the three things
     * the frontend needs and cannot work out for itself.</p>
     */
    @Test
    void realConversationComesBackOldestFirstWithMaskedNames() {
        long id = createPost(studentToken, "Conversa");
        comment(classmateToken, id, "Primeiro");
        comment(studentToken, id, "Segundo");

        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].content").isEqualTo("Primeiro")
                .jsonPath("$[0].displayName").isEqualTo("Bruno S.")
                .jsonPath("$[0].mine").isEqualTo(false)
                .jsonPath("$[1].content").isEqualTo("Segundo")
                .jsonPath("$[1].displayName").isEqualTo("Ana N.")
                .jsonPath("$[1].mine").isEqualTo(true);

        // The classmate reads the same conversation with the mirror image of "mine".
        bearer(classmateToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].mine").isEqualTo(true)
                .jsonPath("$[1].mine").isEqualTo(false);
    }

    /** Paging is chronological paging: the second page continues, it does not restart. */
    @Test
    void theSecondPageContinuesTheConversation() {
        long id = createPost(studentToken, "Longa");
        comment(studentToken, id, "Um");
        comment(studentToken, id, "Dois");
        comment(studentToken, id, "Tres");

        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments?page=2&limit=2")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].content").isEqualTo("Tres");
    }

    /** A page the server will not serve is refused before any query runs. */
    @Test
    void anUnusablePageIsRefused() {
        long id = createPost(studentToken, "Pagina");
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments?limit=5000")
                .exchange().expectStatus().isBadRequest();
    }

    /** Another school's conversation is 404, not an empty list. */
    @Test
    void anotherSchoolsConversationIs404() {
        long id = createPost(studentToken, "Privada");
        comment(studentToken, id, "Nao deves ler isto");

        bearer(otherStudentToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isNotFound();
    }

    /**
     * kixi#464: the card is a snapshot, but the score is not frozen. Correcting an
     * open answer rewrites the live card and leaves a deleted one alone, which is
     * what {@code deleted_at IS NULL} is there for.
     */
    @Test
    void aCorrectedScoreIsWrittenBackToThePublishedCard() {
        insertSimulationCard(464001L, null);
        insertSimulationCard(464002L, "now()");

        cardUpdater.refresh(464001L, 13.0, 0).block(Duration.ofSeconds(10));
        cardUpdater.refresh(464002L, 13.0, 0).block(Duration.ofSeconds(10));

        assertThat(cardOf(464001L)).isEqualTo(new Card(13.0, 0, false));
        assertThat(cardOf(464002L)).isEqualTo(new Card(4.0, 2, true));
    }

    /** Um cartão de simulação com a nota escondida: o autor vê, a turma não (kixi#612). */
    @Test
    void aPublishedSimulationHidesTheScoreFromEveryoneButTheAuthor() {
        sql("INSERT INTO subjects (id, code, name) VALUES (587001, 'F587', 'Matemática')");
        sql("INSERT INTO statements (id, title, exam_type, duration_minutes, variant, total_max_score, subject_id, class_id,"
                + " school_year_id, visible, needs_review, source) VALUES (587001, 'Exame de Matemática', 'Exame', 90, 'A', 20, 587001, "
                + CLASS + ", " + YEAR + ", true, false, 'manual')");
        sql("INSERT INTO simulations (id, account_id, statement_id, status, final_score, finished_at) VALUES"
                + " (587001, " + STUDENT + ", 587001, 'FINISHED', 14, now())");
        AtomicLong postId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"SIMULATION\",\"classId\":" + CLASS + ",\"simulationId\":587001,\"content\":\"Correu bem\",\"showScore\":false}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.simulation.finalScore").isEqualTo(14.0)
                .jsonPath("$.simulation.paperKind").isEqualTo("Exame")
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));
        long id = postId.get();

        bearer(studentToken).get().uri("/api/v1/feed/posts").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].id").isEqualTo((int) id)
                .jsonPath("$[0].simulation.finalScore").isEqualTo(14.0)
                .jsonPath("$[0].simulation.maxScore").isEqualTo(20.0);

        bearer(classmateToken).get().uri("/api/v1/feed/posts").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].id").isEqualTo((int) id)
                .jsonPath("$[0].simulation.finalScore").doesNotExist()
                .jsonPath("$[0].simulation.maxScore").doesNotExist()
                .jsonPath("$[0].simulation.correctAnswers").doesNotExist()
                .jsonPath("$[0].simulation.totalQuestions").doesNotExist()
                .jsonPath("$[0].simulation.pendingReviewCount").doesNotExist()
                .jsonPath("$[0].simulation.statementTitle").isEqualTo("Exame de Matemática");
    }

    /**
     * kixi#587: o cartão publicado traz o cabeçalho da folha, lido do enunciado no servidor (nunca do pedido), e
     * um cartão antigo, publicado antes das colunas existirem, é preenchido pelo backfill da migração.
     */
    @Test
    void thePublishedCardCarriesThePaperHeaderAndAnOldCardIsBackfilled() throws Exception {
        sql("INSERT INTO subjects (id, code, name) VALUES (587001, 'F587', 'Matemática')");
        sql("INSERT INTO statements (id, title, exam_type, duration_minutes, variant, total_max_score, subject_id, class_id,"
                + " school_year_id, visible, needs_review, source) VALUES (587001, 'Exame de Matemática', 'Exame', 90, 'A', 20, 587001, "
                + CLASS + ", " + YEAR + ", true, false, 'manual')");
        // um enunciado sem classe, disciplina nem ano: o cartão degrada, a publicação não falha
        sql("INSERT INTO statements (id, title, exam_type, duration_minutes, total_max_score, visible, needs_review, source)"
                + " VALUES (587002, 'Teste solto', 'Teste', 45, 10, true, false, 'manual')");
        sql("INSERT INTO simulations (id, account_id, statement_id, status, final_score, finished_at) VALUES"
                + " (587001, " + STUDENT + ", 587001, 'FINISHED', 14, now()),"
                + " (587002, " + CLASSMATE + ", 587002, 'FINISHED', 7, now()),"
                + " (587003, " + OTHER_STUDENT + ", 587001, 'FINISHED', 9, now())");

        // publicar: o cliente não envia o cabeçalho e, se enviasse, não contava
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"SIMULATION\",\"classId\":" + CLASS + ",\"simulationId\":587001,\"content\":\"Correu bem\","
                        + "\"paperKind\":\"Falso\",\"subject\":\"Falsa\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.simulation.paperKind").isEqualTo("Exame")
                .jsonPath("$.simulation.grade").isEqualTo("12ª Classe")
                .jsonPath("$.simulation.subject").isEqualTo("Matemática")
                .jsonPath("$.simulation.durationMinutes").isEqualTo(90)
                .jsonPath("$.simulation.schoolYear").isEqualTo("2424/2425")
                .jsonPath("$.simulation.variant").isEqualTo("A")
                .jsonPath("$.simulation.statementTitle").isEqualTo("Exame de Matemática");
        // e a leitura do feed devolve o mesmo cartão
        bearer(studentToken).get().uri("/api/v1/feed/posts").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].simulation.paperKind").isEqualTo("Exame")
                .jsonPath("$[0].simulation.grade").isEqualTo("12ª Classe")
                .jsonPath("$[0].simulation.schoolYear").isEqualTo("2424/2425")
                .jsonPath("$[0].simulation.variant").isEqualTo("A");

        bearer(classmateToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"SIMULATION\",\"classId\":" + CLASS + ",\"simulationId\":587002}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.simulation.paperKind").isEqualTo("Teste")
                .jsonPath("$.simulation.durationMinutes").isEqualTo(45)
                .jsonPath("$.simulation.grade").doesNotExist()
                .jsonPath("$.simulation.subject").doesNotExist()
                .jsonPath("$.simulation.schoolYear").doesNotExist();

        // um cartão antigo (sem as colunas preenchidas) recebe o cabeçalho pelo backfill da migração
        sql("INSERT INTO posts (author_account_id, institution_id, school_year_id, course_id, class_id, type, content, simulation_id,"
                + " final_score, is_auto_generated, is_hidden, created_at, updated_at) VALUES (" + OTHER_STUDENT + ", " + OTHER_INSTITUTION
                + ", " + YEAR + ", " + OTHER_COURSE + ", " + OTHER_CLASS + ", 'SIMULATION', 'Antigo', 587003, 9.0, false, false, now(), now())");
        String migration = new String(new org.springframework.core.io.ClassPathResource(
                "db/migration/V81__post_card_paper_header.sql").getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        sql(migration.substring(migration.indexOf("UPDATE posts")));
        var old = database.sql("SELECT paper_kind, grade, subject, duration_minutes, school_year, variant FROM posts WHERE simulation_id = 587003")
                .fetch().one().block(Duration.ofSeconds(10));
        assertThat(old).containsEntry("paper_kind", "Exame").containsEntry("grade", "12ª Classe")
                .containsEntry("subject", "Matemática").containsEntry("duration_minutes", 90)
                .containsEntry("school_year", "2424/2425").containsEntry("variant", "A");
        // o backfill é idempotente e não toca no que já estava certo
        sql(migration.substring(migration.indexOf("UPDATE posts")));
        assertThat(database.sql("SELECT COUNT(*) AS n FROM posts WHERE paper_kind = 'Exame' AND simulation_id IN (587001, 587003)")
                .fetch().one().block(Duration.ofSeconds(10))).containsEntry("n", 2L);
    }

    private void insertSimulationCard(long simulationId, String deletedAt) {
        sql("INSERT INTO posts (author_account_id, institution_id, school_year_id, course_id, class_id, type,"
                + " content, simulation_id, final_score, pending_review_count, is_auto_generated, is_hidden,"
                + " created_at, updated_at, deleted_at) VALUES (" + STUDENT + ", " + INSTITUTION + ", " + YEAR
                + ", " + COURSE + ", " + CLASS + ", 'SIMULATION', 'Resultado', " + simulationId
                + ", 4.0, 2, false, false, now(), now(), " + (deletedAt == null ? "NULL" : deletedAt) + ")");
    }

    private Card cardOf(long simulationId) {
        return database.sql("SELECT final_score, pending_review_count, deleted_at IS NOT NULL AS deleted"
                        + " FROM posts WHERE simulation_id = " + simulationId)
                .map((row, meta) -> new Card(
                        row.get("final_score", Double.class),
                        row.get("pending_review_count", Integer.class),
                        row.get("deleted", Boolean.class)))
                .one().block(Duration.ofSeconds(10));
    }

    private record Card(Double finalScore, Integer pendingReviewCount, Boolean deleted) { }

    private long createPost(String token, String content) {
        AtomicLong postId = new AtomicLong();
        bearer(token).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS + ",\"content\":\"" + content + "\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));
        return postId.get();
    }

    private void comment(String token, long postId, String content) {
        bearer(token).post().uri("/api/v1/feed/posts/" + postId + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"" + content + "\"}")
                .exchange().expectStatus().isCreated();
    }

    @Test
    void realFeedPathRejectsForgedScopeAndInvalidPagination() {
        bearer(studentToken).get().uri("/api/v1/feed/posts?classId=" + OTHER_CLASS)
                .exchange().expectStatus().isNotFound();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=0&limit=10")
                .exchange().expectStatus().isBadRequest();
        bearer(studentToken).post().uri("/api/v1/feed/posts")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + OTHER_CLASS + ",\"content\":\"forged\"}")
                .exchange().expectStatus().isNotFound();
    }

    /**
     * A comment taken down by a moderator leaves the feed (issue #313).
     *
     * <p>Four things only a real database can answer: that the PATCH really writes
     * {@code is_hidden}, that the count the feed shows stops counting it, that the
     * conversation itself stops serving it, and that unhiding puts all of it back.
     * The last one matters most - a moderation action that cannot be undone would
     * let a mistake become permanent.</p>
     */
    @Test
    void aHiddenCommentStopsCountingAndUnhidingBringsItBack() {
        AtomicLong postId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS + ",\"content\":\"A post to moderate\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));
        long id = postId.get();

        AtomicLong commentId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Offensive\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> commentId.set(((Number) value).longValue()));
        long comment = commentId.get();

        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].id").isEqualTo((int) id)
                .jsonPath("$[0].commentCount").isEqualTo(1);

        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + comment + "/hide")
                .exchange().expectStatus().isNoContent();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].commentCount").isEqualTo(0);
        // The other half of the criterion: it is not only that the count drops, the
        // conversation stops serving the comment too (#312 made it readable).
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isOk().expectBody().json("[]");

        // Hiding again is the same as having hidden once: still 204, still nothing counted.
        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + comment + "/hide")
                .exchange().expectStatus().isNoContent();

        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + comment + "/unhide")
                .exchange().expectStatus().isNoContent();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].commentCount").isEqualTo(1);
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].id").isEqualTo((int) comment);
    }

    /**
     * The role rule holds over HTTP, and a comment cannot be taken down through a
     * post it does not hang from - even when both posts are the moderator's to act on.
     */
    @Test
    void aStudentCannotModerateACommentAndACommentOfAnotherPostIsNotFound() {
        AtomicLong postId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS + ",\"content\":\"Moderated\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> postId.set(((Number) value).longValue()));
        long id = postId.get();

        AtomicLong otherPostId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"type\":\"TOPIC\",\"classId\":" + CLASS + ",\"content\":\"Another post\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> otherPostId.set(((Number) value).longValue()));

        AtomicLong commentId = new AtomicLong();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Offensive\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> commentId.set(((Number) value).longValue()));

        bearer(studentToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + commentId.get() + "/hide")
                .exchange().expectStatus().isForbidden();
        // Right role, wrong post: the comment is not this thread's, so it stays visible.
        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + otherPostId.get() + "/comments/"
                + commentId.get() + "/hide").exchange().expectStatus().isNotFound();
        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + (id + 100000) + "/comments/"
                + commentId.get() + "/hide").exchange().expectStatus().isNotFound();

        // What the two 404s did not do, read where it actually lives. The row is the
        // claim: an earlier version of this assertion went through the feed with a
        // JsonPath filter ("$[?(@.id == 3)][0].commentCount"), which asks the provider
        // to match a post inside an array it does not index and fails on a response
        // that is perfectly correct - the filter, not the code, was what broke.
        assertThat(visibleComments(id)).isEqualTo(1L);
        assertThat(visibleComments(otherPostId.get())).isZero();
    }

    /** The author rewrites their own post; anyone else gets 403. */
    @Test
    void theAuthorEditsTheirPostAndAnotherStudentCannot() {
        long id = createPost(studentToken, "Texto original");
        bearer(studentToken).put().uri("/api/v1/feed/posts/" + id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Texto revisto\"}")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("Texto revisto")
                .jsonPath("$.edited").isEqualTo(true);

        bearer(classmateToken).put().uri("/api/v1/feed/posts/" + id)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Apropriado\"}")
                .exchange().expectStatus().isForbidden();

        // O selo persiste: a leitura seguinte continua a dizer «editado».
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].edited").isEqualTo(true);
    }

    /** Uma publicação nunca editada diz logo «edited: false». */
    @Test
    void aPostThatWasNeverEditedReportsIt() {
        long id = createPost(studentToken, "Nunca editada");
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].edited").isEqualTo(false);
    }

    /** O autor apaga a publicação; ela sai do feed e a segunda tentativa é 404. */
    @Test
    void theAuthorDeletesTheirPostAndItLeavesEveryListing() {
        long id = createPost(studentToken, "Publicada para apagar");
        bearer(studentToken).delete().uri("/api/v1/feed/posts/" + id)
                .exchange().expectStatus().isNoContent();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody().json("[]");
        bearer(studentToken).delete().uri("/api/v1/feed/posts/" + id)
                .exchange().expectStatus().isNotFound();
    }

    /** O administrador apaga a publicação de outro; o aluno comum não. */
    @Test
    void theAdminCanDeleteSomeoneElsesPostButAStudentCannot() {
        long id = createPost(studentToken, "Precisa de moderação");
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + id)
                .exchange().expectStatus().isNotFound();
        bearer(adminToken).delete().uri("/api/v1/feed/posts/" + id)
                .exchange().expectStatus().isNoContent();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody().json("[]");
    }

    /** Um comentário editado traz o selo «editado» e a contagem desce ao apagá-lo. */
    @Test
    void aCommentIsEditedAndItsDeletionChangesTheCount() {
        long id = createPost(studentToken, "Contagem");
        AtomicLong commentId = new AtomicLong();
        bearer(classmateToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Primeira versão\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> commentId.set(((Number) value).longValue()));

        bearer(classmateToken).put().uri("/api/v1/feed/posts/" + id + "/comments/" + commentId.get())
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Versão revista\"}")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.content").isEqualTo("Versão revista")
                .jsonPath("$.edited").isEqualTo(true);

        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + id + "/comments/" + commentId.get())
                .exchange().expectStatus().isNoContent();

        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=10")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].commentCount").isEqualTo(0);
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + id + "/comments")
                .exchange().expectStatus().isOk().expectBody().json("[]");
        // Segunda vez: o comentário já não existe.
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + id + "/comments/" + commentId.get())
                .exchange().expectStatus().isNotFound();
    }

    /** Uma resposta aceite recusa-se a ser apagada com 409; depois de retirada a aceitação, apaga-se normalmente. */
    @Test
    void anAcceptedAnswerRefusesToBeDeletedWith409AndDeletesAfterRevokingTheAcceptance() {
        long id = createPost(studentToken, "Resposta aceite");
        AtomicLong commentId = new AtomicLong();
        bearer(classmateToken).post().uri("/api/v1/feed/posts/" + id + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"Esta é a resposta\"}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> commentId.set(((Number) value).longValue()));
        long comment = commentId.get();

        bearer(studentToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + comment + "/accept")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.isAccepted").isEqualTo(true);

        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + id + "/comments/" + comment)
                .exchange().expectStatus().isEqualTo(409);

        // Depois de retirar a aceitação, apagar deixa de ser recusado.
        bearer(studentToken).patch().uri("/api/v1/feed/posts/" + id + "/comments/" + comment + "/accept")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.isAccepted").isEqualTo(false);
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + id + "/comments/" + comment)
                .exchange().expectStatus().isNoContent();
    }

    // ── Respostas aninhadas ───────────────────────────────────────────────

    private long commentId(String token, long postId, String content, Long parent) {
        AtomicLong id = new AtomicLong();
        bearer(token).post().uri("/api/v1/feed/posts/" + postId + "/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"content\":\"" + content + "\"" + (parent == null ? "" : ",\"parentCommentId\":" + parent) + "}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.id").value(value -> id.set(((Number) value).longValue()));
        return id.get();
    }

    private void resetRateLimits() {
        sql("DELETE FROM feed_rate_limits WHERE rate_key IN ('account:" + STUDENT + "','account:" + OTHER_STUDENT
                + "','account:" + CLASSMATE + "','account:" + ADMIN + "')");
    }

    @Test
    void repliesAreNestedCountedPagedAndAnsweringAReplyHangsFromTheRoot() {
        long post = createPost(studentToken, "Um fio de conversa");
        long root = commentId(classmateToken, post, "Raiz", null);
        long first = commentId(studentToken, post, "R1", root);
        // Responder a uma resposta liga-a à raiz e guarda a quem se respondeu.
        bearer(classmateToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"content\":\"@Ana N. R2\",\"parentCommentId\":" + first + "}")
                .exchange().expectStatus().isCreated().expectBody()
                .jsonPath("$.parentCommentId").isEqualTo((int) root)
                .jsonPath("$.replyToAccountId").isEqualTo((int) STUDENT);
        commentId(studentToken, post, "R3", root);
        commentId(studentToken, post, "Outra raiz", null);

        // Total do post inclui as respostas.
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=1")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].commentCount").isEqualTo(5);

        // A listagem só tem os comentários de topo, com replyCount e as 2 primeiras respostas.
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(2)
                .jsonPath("$[0].id").isEqualTo((int) root)
                .jsonPath("$[0].replyCount").isEqualTo(3)
                .jsonPath("$[0].replies.length()").isEqualTo(2)
                .jsonPath("$[0].replies[0].content").isEqualTo("R1")
                .jsonPath("$[0].replies[1].content").isEqualTo("@Ana N. R2")
                .jsonPath("$[1].replyCount").isEqualTo(0)
                .jsonPath("$[1].replies.length()").isEqualTo(0);

        // Paginação de topo e de respostas.
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments?page=2&limit=1")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].content").isEqualTo("Outra raiz");
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/replies?page=2&limit=2")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].content").isEqualTo("R3")
                .jsonPath("$[0].mine").isEqualTo(true);
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/replies?limit=500")
                .exchange().expectStatus().isBadRequest();
        // Só há respostas de comentários de topo; uma resposta não tem fio próprio.
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + first + "/replies")
                .exchange().expectStatus().isNotFound();
        // Uma só resposta, para os deep links, diz de que fio é.
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + first)
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.parentCommentId").isEqualTo((int) root);
        bearer(otherStudentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + first)
                .exchange().expectStatus().isNotFound();
        // Outro colégio não lê o fio.
        bearer(otherStudentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/replies")
                .exchange().expectStatus().isNotFound();
    }

    @Test
    void replyValidationAndOnlyTopLevelCommentsCanBeAccepted() {
        long post = createPost(studentToken, "Um fio de conversa");
        long otherPost = createPost(studentToken, "Outra conversa qualquer");
        long root = commentId(classmateToken, post, "Raiz", null);
        long foreign = commentId(classmateToken, otherPost, "De outro post", null);
        long reply = commentId(studentToken, post, "R1", root);

        // Pai de outro post, pai inexistente e conteúdo vazio.
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":" + foreign + "}")
                .exchange().expectStatus().isNotFound();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":99999999}")
                .exchange().expectStatus().isNotFound();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"  \",\"parentCommentId\":" + root + "}")
                .exchange().expectStatus().isBadRequest();
        // Quem não vê o post não responde.
        bearer(otherStudentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":" + root + "}")
                .exchange().expectStatus().isNotFound();

        // Resposta aceite é só de topo.
        bearer(studentToken).patch().uri("/api/v1/feed/posts/" + post + "/comments/" + reply + "/accept")
                .exchange().expectStatus().isBadRequest();
        bearer(studentToken).patch().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/accept")
                .exchange().expectStatus().isOk();

        // O autor edita e apaga a própria resposta; o contador desce e o replyCount também.
        bearer(studentToken).put().uri("/api/v1/feed/posts/" + post + "/comments/" + reply)
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"R1 editada\"}")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.parentCommentId").isEqualTo((int) root).jsonPath("$.edited").isEqualTo(true);
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + post + "/comments/" + reply)
                .exchange().expectStatus().is4xxClientError();
        bearer(studentToken).delete().uri("/api/v1/feed/posts/" + post + "/comments/" + reply)
                .exchange().expectStatus().isNoContent();
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].replyCount").isEqualTo(0).jsonPath("$[0].replies.length()").isEqualTo(0);
    }

    @Test
    void aDeletedParentBecomesAPlaceholderWhileItHasRepliesAndVanishesWithout() {
        long post = createPost(studentToken, "Um fio de conversa");
        long withReplies = commentId(classmateToken, post, "Segredo", null);
        long alone = commentId(classmateToken, post, "Sozinho", null);
        long reply = commentId(studentToken, post, "Resposta", withReplies);
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + post + "/comments/" + withReplies)
                .exchange().expectStatus().isNoContent();
        bearer(classmateToken).delete().uri("/api/v1/feed/posts/" + post + "/comments/" + alone)
                .exchange().expectStatus().isNoContent();

        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.length()").isEqualTo(1)
                .jsonPath("$[0].id").isEqualTo((int) withReplies)
                .jsonPath("$[0].deleted").isEqualTo(true)
                .jsonPath("$[0].content").doesNotExist()
                .jsonPath("$[0].authorAccountId").doesNotExist()
                .jsonPath("$[0].displayName").doesNotExist()
                .jsonPath("$[0].replyCount").isEqualTo(1)
                .jsonPath("$[0].replies[0].content").isEqualTo("Resposta");
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + withReplies + "/replies")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
        // A resposta continua a contar no post; não se responde a um comentário eliminado, mas responde-se à resposta (liga à raiz).
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=1")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].commentCount").isEqualTo(1);
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":" + withReplies + "}")
                .exchange().expectStatus().isNotFound();
        bearer(classmateToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"@Ana N. ok\",\"parentCommentId\":" + reply + "}")
                .exchange().expectStatus().isCreated().expectBody().jsonPath("$.parentCommentId").isEqualTo((int) withReplies);

        // Apagadas todas as respostas, o marcador some.
        bearer(studentToken).delete().uri("/api/v1/feed/posts/" + post + "/comments/" + reply).exchange().expectStatus().isNoContent();
        sql("UPDATE post_comments SET deleted_at = now() WHERE parent_comment_id = " + withReplies);
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(0);
    }

    @Test
    void blockedAuthorsAndModeratedCommentsLeaveTheThread() {
        long post = createPost(studentToken, "Um fio de conversa");
        long root = commentId(studentToken, post, "Raiz", null);
        long fromClassmate = commentId(classmateToken, post, "Do colega", root);
        commentId(studentToken, post, "Minha", root);
        long hiddenRoot = commentId(studentToken, post, "Raiz moderada", null);
        commentId(classmateToken, post, "Sob a moderada", hiddenRoot);

        // Bloqueio entre STUDENT e CLASSMATE: o colega some do fio e do replyCount, e não se responde a ele.
        sql("INSERT INTO moderation_blocks (account_low, account_high) VALUES (" + Math.min(STUDENT, CLASSMATE) + ", " + Math.max(STUDENT, CLASSMATE) + ")");
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[0].replyCount").isEqualTo(1).jsonPath("$[0].replies.length()").isEqualTo(1)
                .jsonPath("$[0].replies[0].content").isEqualTo("Minha");
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/replies")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":" + fromClassmate + "}")
                .exchange().expectStatus().isNotFound();
        sql("DELETE FROM moderation_blocks WHERE account_low = " + Math.min(STUDENT, CLASSMATE));
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + root + "/replies")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(2);

        // Moderar a raiz leva o fio consigo: nem listagem, nem respostas, nem contador, nem nova resposta.
        resetRateLimits();
        bearer(adminToken).patch().uri("/api/v1/feed/posts/" + post + "/comments/" + hiddenRoot + "/hide")
                .exchange().expectStatus().is2xxSuccessful();
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(1);
        bearer(studentToken).get().uri("/api/v1/feed/posts/" + post + "/comments/" + hiddenRoot + "/replies")
                .exchange().expectStatus().isNotFound();
        bearer(studentToken).post().uri("/api/v1/feed/posts/" + post + "/comments")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{\"content\":\"x\",\"parentCommentId\":" + hiddenRoot + "}")
                .exchange().expectStatus().isNotFound();
        bearer(studentToken).get().uri("/api/v1/feed/posts?page=1&limit=1")
                .exchange().expectStatus().isOk().expectBody().jsonPath("$[0].commentCount").isEqualTo(3);
    }

    /** The comments of a post the database still considers visible, hidden or not. */
    private long visibleComments(long postId) {
        Long count = database.sql("SELECT COUNT(*) FROM post_comments"
                        + " WHERE post_id = " + postId + " AND is_hidden = FALSE")
                .map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
        return count == null ? 0L : count;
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
