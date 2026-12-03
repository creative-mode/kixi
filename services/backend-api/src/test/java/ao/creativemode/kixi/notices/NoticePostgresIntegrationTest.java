package ao.creativemode.kixi.notices;

import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import ao.creativemode.kixi.identity.service.JwtService;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;

/** Avisos da escola: quem emite, a quem chegam, isolamento entre escolas e lido/não lido, contra PostgreSQL. */
@SpringBootTest(properties = {
        "spring.r2dbc.pool.max-size=2",
        "spring.r2dbc.pool.initial-size=0",
        "app.simulations.expiry-poll-ms=86400000",
        "app.simulations.expiry-enabled=false",
        "app.jwt.secret=integration-test-secret-which-is-long-enough",
        "ocr.service.url=http://127.0.0.1:1",
        "ocr.service.api-key=test"
})
class NoticePostgresIntegrationTest {

    private static final long ADMIN = 698001L;
    private static final long COORD_A = 698002L;       // coordena a escola A
    private static final long COORD_B = 698003L;       // coordena a escola B
    private static final long TEACHER_12 = 698004L;    // escola A, leciona a turma de 12.ª
    private static final long TEACHER_10 = 698005L;    // escola A, leciona a turma de 10.ª
    private static final long STUDENT_12 = 698006L;    // escola A, matriculado na turma de 12.ª
    private static final long STUDENT_10 = 698007L;    // escola A, matriculado na turma de 10.ª
    private static final long STUDENT_B = 698008L;     // escola B
    private static final long TEACHER_B = 698009L;     // escola B
    private static final long INST_A = 698001L;
    private static final long INST_B = 698002L;
    private static final long CLASS_12 = 698001L;
    private static final long CLASS_10 = 698002L;
    private static final long CLASS_B = 698003L;
    private static final String ACCOUNTS = "698001, 698002, 698003, 698004, 698005, 698006, 698007, 698008, 698009";

    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private DatabaseClient database;
    @Autowired
    private JwtService jwtService;

    private WebTestClient client;

    static {
        if (!"true".equalsIgnoreCase(System.getenv("KIXI_POSTGRES_TESTS"))) {
            throw new IllegalStateException("NoticePostgresIntegrationTest requires KIXI_POSTGRES_TESTS=true and PostgreSQL");
        }
    }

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
        client = WebTestClient.bindToApplicationContext(applicationContext).apply(springSecurity())
                .configureClient().responseTimeout(Duration.ofSeconds(20)).build();
        clean();
        sql("INSERT INTO accounts (id, username, email, password_hash, email_verified) SELECT i, 'it-698-' || i, 'it-698-' || i || '@example.com', 'x', true "
                + "FROM generate_series(698001, 698009) i");
        role(ADMIN, "ADMIN");
        role(COORD_A, "COORDINATOR");
        role(COORD_B, "COORDINATOR");
        role(TEACHER_12, "TEACHER");
        role(TEACHER_10, "TEACHER");
        role(TEACHER_B, "TEACHER");
        role(STUDENT_12, "STUDENT");
        role(STUDENT_10, "STUDENT");
        role(STUDENT_B, "STUDENT");
        sql("INSERT INTO institutions (id, code, name, created_at, updated_at) VALUES "
                + "(698001, 'IT698A', 'Escola A', now(), now()), (698002, 'IT698B', 'Escola B', now(), now())");
        sql("INSERT INTO school_years (id, start_year, end_year, created_at, updated_at) VALUES (698001, 2301, 2302, now(), now())");
        sql("INSERT INTO courses (id, code, name, institution_id, created_at, updated_at) VALUES "
                + "(698001, 'C698A', 'Informática', 698001, now(), now()), (698002, 'C698B', 'Contabilidade', 698002, now(), now())");
        sql("INSERT INTO classes (id, code, grade, course_id, school_year_id, institution_id, created_at, updated_at) VALUES "
                + "(698001, 'A12', 12, 698001, 698001, 698001, now(), now()), (698002, 'A10', 10, 698001, 698001, 698001, now(), now()), "
                + "(698003, 'B12', 12, 698002, 698001, 698002, now(), now())");
        sql("INSERT INTO institution_coordinators (institution_id, account_id) VALUES (698001, " + COORD_A + "), (698002, " + COORD_B + ")");
        sql("INSERT INTO teachers (id, account_id, first_name, last_name, created_at, updated_at) VALUES "
                + "(698004, 698004, 'Prof', 'Doze', now(), now()), (698005, 698005, 'Prof', 'Dez', now(), now()), (698009, 698009, 'Prof', 'Bê', now(), now())");
        sql("INSERT INTO institution_teachers (institution_id, teacher_id) VALUES (698001, 698004), (698001, 698005), (698002, 698009)");
        sql("INSERT INTO subjects (id, code, name, created_at, updated_at) VALUES (698001, 'M698', 'Matemática', now(), now())");
        sql("INSERT INTO teaching_assignments (teacher_id, class_id, subject_id, school_year_id, created_at) VALUES "
                + "(698004, 698001, 698001, 698001, now()), (698005, 698002, 698001, 698001, now()), (698009, 698003, 698001, 698001, now())");
        sql("INSERT INTO users (id, account_id, first_name, last_name) SELECT i, i, 'Aluno', 'Teste' FROM generate_series(698006, 698008) i");
        sql("INSERT INTO institution_students (institution_id, user_id) VALUES (698001, 698006), (698001, 698007), (698002, 698008)");
        sql("INSERT INTO enrollments (account_id, class_id, school_year_id, status) VALUES "
                + "(698006, 698001, 698001, 'ACTIVE'), (698007, 698002, 698001, 'ACTIVE'), (698008, 698003, 698001, 'ACTIVE')");
    }

    @AfterEach
    void clean() {
        sql("DELETE FROM institution_notices WHERE institution_id IN (698001, 698002)");
        sql("DELETE FROM notification_reads WHERE account_id IN (" + ACCOUNTS + ")");
        sql("DELETE FROM enrollments WHERE account_id IN (" + ACCOUNTS + ")");
        sql("DELETE FROM institution_students WHERE institution_id IN (698001, 698002)");
        sql("DELETE FROM users WHERE account_id IN (" + ACCOUNTS + ")");
        sql("DELETE FROM teaching_assignments WHERE teacher_id IN (698004, 698005, 698009)");
        sql("DELETE FROM institution_teachers WHERE institution_id IN (698001, 698002)");
        sql("DELETE FROM teachers WHERE id IN (698004, 698005, 698009)");
        sql("DELETE FROM institution_coordinators WHERE institution_id IN (698001, 698002)");
        sql("DELETE FROM classes WHERE id IN (698001, 698002, 698003)");
        sql("DELETE FROM courses WHERE id IN (698001, 698002)");
        sql("DELETE FROM subjects WHERE id = 698001");
        sql("DELETE FROM school_years WHERE id = 698001");
        sql("DELETE FROM institutions WHERE id IN (698001, 698002)");
        sql("DELETE FROM account_roles WHERE account_id IN (" + ACCOUNTS + ")");
        sql("DELETE FROM accounts WHERE id IN (" + ACCOUNTS + ")");
    }

    private String notice(long inst, String audience, String extra) {
        return "{\"institutionId\":" + inst + ",\"title\":\"Reunião geral\",\"body\":\"Sexta às 10h\\nSala 3\",\"audience\":\"" + audience + "\""
                + (extra.isEmpty() ? "" : "," + extra) + "}";
    }

    private long publish(String token, String json) {
        AtomicLong id = new AtomicLong();
        bearer(token).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange()
                .expectStatus().isCreated().expectBody().jsonPath("$.id").value(v -> id.set(((Number) v).longValue()));
        return id.get();
    }

    private int countFor(long account, String role) {
        AtomicLong n = new AtomicLong();
        bearer(token(account, role)).get().uri("/api/v1/me/notices").exchange().expectStatus().isOk().expectBody()
                .jsonPath("$.items.length()").value(v -> n.set(((Number) v).longValue()));
        return (int) n.get();
    }

    @Test
    void onlyTheCoordinatorOfTheSchoolOrTheAdminIssues() {
        String json = notice(INST_A, "BOTH", "");
        for (String[] who : new String[][] {{String.valueOf(TEACHER_12), "TEACHER"}, {String.valueOf(STUDENT_12), "STUDENT"}}) {
            bearer(token(Long.parseLong(who[0]), who[1])).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(json).exchange().expectStatus().isForbidden();
            bearer(token(Long.parseLong(who[0]), who[1])).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectStatus().isForbidden();
        }
        // sem sessão
        client.post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange().expectStatus().isUnauthorized();
        // o coordenador da escola B não emite nem lê na escola A, e a resposta não revela que a escola existe
        bearer(token(COORD_B, "COORDINATOR")).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON).bodyValue(json).exchange()
                .expectStatus().isNotFound();
        bearer(token(COORD_B, "COORDINATOR")).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectStatus().isNotFound();
        bearer(token(COORD_B, "COORDINATOR")).get().uri("/api/v1/notices?institutionId=999999999").exchange().expectStatus().isNotFound();
        // o coordenador da escola emite; o ADMIN também
        publish(token(COORD_A, "COORDINATOR"), json);
        publish(token(ADMIN, "ADMIN"), json);
        sqlCount("SELECT COUNT(*) FROM institution_notice_audit a JOIN institution_notices n ON n.id = a.notice_id WHERE n.institution_id = 698001 AND a.action = 'CREATED'", 2);
    }

    @Test
    void audienceDecidesWhoSeesIt() {
        publish(token(COORD_A, "COORDINATOR"), notice(INST_A, "TEACHERS", ""));
        publish(token(COORD_A, "COORDINATOR"), notice(INST_A, "STUDENTS", ""));
        publish(token(COORD_A, "COORDINATOR"), notice(INST_A, "BOTH", ""));
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_12, "STUDENT")).isEqualTo(2);
        // outra escola nunca vê nada
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_B, "STUDENT")).isZero();
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_B, "TEACHER")).isZero();
        // o coordenador e o admin não são destinatários só por o serem
        org.assertj.core.api.Assertions.assertThat(countFor(COORD_A, "COORDINATOR")).isZero();
        org.assertj.core.api.Assertions.assertThat(countFor(ADMIN, "ADMIN")).isZero();
        // o aluno nunca vê o aviso só de professores, mesmo pedindo-o pelo id
        long onlyTeachers = publish(token(COORD_A, "COORDINATOR"), notice(INST_A, "TEACHERS", ""));
        bearer(token(STUDENT_12, "STUDENT")).post().uri("/api/v1/me/notices/" + onlyTeachers + "/read").exchange().expectStatus().isNotFound();
        bearer(token(STUDENT_B, "STUDENT")).post().uri("/api/v1/me/notices/" + onlyTeachers + "/read").exchange().expectStatus().isNotFound();
    }

    @Test
    void targetsRestrictToClassesCoursesAndGrades() {
        String coord = token(COORD_A, "COORDINATOR");
        publish(coord, notice(INST_A, "BOTH", "\"targets\":[{\"kind\":\"GRADE\",\"refId\":12}]"));
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_12, "STUDENT")).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_10, "STUDENT")).isZero();
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isEqualTo(1);
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_10, "TEACHER")).isZero();
        // por turma e por curso
        publish(coord, notice(INST_A, "STUDENTS", "\"targets\":[{\"kind\":\"CLASS\",\"refId\":" + CLASS_10 + "}]"));
        publish(coord, notice(INST_A, "STUDENTS", "\"targets\":[{\"kind\":\"COURSE\",\"refId\":698001}]"));
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_10, "STUDENT")).isEqualTo(2);
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_12, "STUDENT")).isEqualTo(2);
        // a restrição tem de ser da escola: turma e curso da outra escola dão 422
        bearer(coord).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(notice(INST_A, "BOTH", "\"targets\":[{\"kind\":\"CLASS\",\"refId\":" + CLASS_B + "}]")).exchange().expectStatus().isEqualTo(422);
        bearer(coord).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(notice(INST_A, "BOTH", "\"targets\":[{\"kind\":\"COURSE\",\"refId\":698002}]")).exchange().expectStatus().isEqualTo(422);
        // quem não está matriculado em nenhuma turma não entra num aviso restrito
        sql("UPDATE enrollments SET status = 'CANCELLED' WHERE account_id = " + STUDENT_12);
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_12, "STUDENT")).isZero(); // todos os avisos são restritos e já não há turma
    }

    @Test
    void readUnreadAndTheBellMarkAllRead() {
        String coord = token(COORD_A, "COORDINATOR");
        long a = publish(coord, notice(INST_A, "STUDENTS", ""));
        long b = publish(coord, notice(INST_A, "STUDENTS", ""));
        String student = token(STUDENT_12, "STUDENT");
        bearer(student).get().uri("/api/v1/me/notices").exchange().expectBody().jsonPath("$.unread").isEqualTo(2);
        bearer(student).post().uri("/api/v1/me/notices/" + a + "/read").exchange().expectStatus().isNoContent();
        bearer(student).post().uri("/api/v1/me/notices/" + a + "/read").exchange().expectStatus().isNoContent();   // idempotente
        bearer(student).get().uri("/api/v1/me/notices").exchange().expectBody().jsonPath("$.unread").isEqualTo(1);
        // quem gere vê quantos leram
        bearer(coord).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectStatus().isOk().expectBody()
                .jsonPath("$[?(@.id==" + a + ")].recipients").isEqualTo(2)
                .jsonPath("$[?(@.id==" + a + ")].readers").isEqualTo(1)
                .jsonPath("$[?(@.id==" + b + ")].readers").isEqualTo(0);
        // «Marcar tudo como lido» do sino (infraestrutura existente) conta para os avisos já emitidos
        bearer(student).post().uri("/api/v1/me/notifications/read").exchange().expectStatus().isOk();
        bearer(student).get().uri("/api/v1/me/notices").exchange().expectBody().jsonPath("$.unread").isEqualTo(0);
        bearer(coord).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectBody()
                .jsonPath("$[?(@.id==" + b + ")].readers").isEqualTo(1);
        // um aviso novo volta a contar como por ler
        publish(coord, notice(INST_A, "STUDENTS", ""));
        bearer(student).get().uri("/api/v1/me/notices").exchange().expectBody().jsonPath("$.unread").isEqualTo(1);
        // marcar todos
        bearer(student).post().uri("/api/v1/me/notices/read").exchange().expectStatus().isNoContent();
        bearer(student).get().uri("/api/v1/me/notices").exchange().expectBody().jsonPath("$.unread").isEqualTo(0);
    }

    @Test
    void editWithdrawExpiryAndIsolationOfManagement() {
        String coord = token(COORD_A, "COORDINATOR");
        long id = publish(coord, notice(INST_A, "BOTH", "\"priority\":\"IMPORTANT\""));
        // outro coordenador não edita nem retira (404, não 403)
        String other = token(COORD_B, "COORDINATOR");
        bearer(other).put().uri("/api/v1/notices/" + id).contentType(MediaType.APPLICATION_JSON).bodyValue(notice(INST_A, "BOTH", "")).exchange().expectStatus().isNotFound();
        bearer(other).delete().uri("/api/v1/notices/" + id).exchange().expectStatus().isNotFound();
        // editar muda o público
        bearer(coord).put().uri("/api/v1/notices/" + id).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(notice(INST_A, "TEACHERS", "\"priority\":\"NORMAL\"")).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.audience").isEqualTo("TEACHERS").jsonPath("$.priority").isEqualTo("NORMAL");
        org.assertj.core.api.Assertions.assertThat(countFor(STUDENT_12, "STUDENT")).isZero();
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isEqualTo(1);
        // expirado deixa de aparecer a quem recebe
        sql("UPDATE institution_notices SET expires_at = now() - interval '1 minute' WHERE id = " + id);
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isZero();
        bearer(coord).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectBody().jsonPath("$[0].expired").isEqualTo(true);
        sql("UPDATE institution_notices SET expires_at = NULL WHERE id = " + id);
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isEqualTo(1);
        // retirar: some de quem recebe e da lista de gestão; há auditoria
        bearer(coord).delete().uri("/api/v1/notices/" + id).exchange().expectStatus().isNoContent();
        org.assertj.core.api.Assertions.assertThat(countFor(TEACHER_12, "TEACHER")).isZero();
        bearer(coord).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectBody().jsonPath("$.length()").isEqualTo(0);
        bearer(coord).delete().uri("/api/v1/notices/" + id).exchange().expectStatus().isNotFound();
        sqlCount("SELECT COUNT(*) FROM institution_notice_audit WHERE notice_id = " + id, 3);
    }

    @Test
    void invalidContentIsRefused() {
        String coord = token(COORD_A, "COORDINATOR");
        for (String bad : List.of(
                notice(INST_A, "BOTH", "\"linkUrl\":\"javascript:alert(1)\""),
                notice(INST_A, "BOTH", "\"attachmentUrl\":\"https://evil.ao/x.png\""),
                notice(INST_A, "NOBODY", ""),
                "{\"institutionId\":698001,\"title\":\"<b>x</b>\",\"body\":\"y\",\"audience\":\"BOTH\"}",
                "{\"institutionId\":698001,\"title\":\"x\",\"body\":\"" + "y".repeat(1001) + "\",\"audience\":\"BOTH\"}",
                notice(INST_A, "BOTH", "\"expiresAt\":\"2001-01-01T00:00:00Z\""))) {
            bearer(coord).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON).bodyValue(bad).exchange().expectStatus().isBadRequest();
        }
        long id = publish(coord, notice(INST_A, "BOTH", "\"linkUrl\":\"https://escola.ao/x\""));
        bearer(coord).get().uri("/api/v1/notices?institutionId=" + INST_A).exchange().expectBody().jsonPath("$[0].id").isEqualTo(id)
                .jsonPath("$[0].linkUrl").isEqualTo("https://escola.ao/x");
    }

    @Test
    void emittingIsRateLimited() {
        String coord = token(COORD_A, "COORDINATOR");
        sql("DELETE FROM api_abuse_rate_limits");
        for (int i = 0; i < 40; i++) {
            publish(coord, notice(INST_A, "BOTH", ""));
        }
        bearer(coord).post().uri("/api/v1/notices").contentType(MediaType.APPLICATION_JSON).bodyValue(notice(INST_A, "BOTH", "")).exchange()
                .expectStatus().isEqualTo(429);
        sql("DELETE FROM api_abuse_rate_limits");
    }

    @Test
    void optionsAndInstitutionsOfTheManager() {
        bearer(token(COORD_A, "COORDINATOR")).get().uri("/api/v1/notices/institutions").exchange().expectBody()
                .jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].id").isEqualTo(INST_A);
        bearer(token(COORD_A, "COORDINATOR")).get().uri("/api/v1/notices/options?institutionId=" + INST_A).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.classes.length()").isEqualTo(2).jsonPath("$.grades.length()").isEqualTo(2)
                .jsonPath("$.courses.length()").isEqualTo(1);
        bearer(token(COORD_A, "COORDINATOR")).get().uri("/api/v1/notices/options?institutionId=" + INST_B).exchange().expectStatus().isNotFound();
    }

    private void sqlCount(String query, long expected) {
        Long value = database.sql(query).map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
        org.assertj.core.api.Assertions.assertThat(value).isEqualTo(expected);
    }

    private void role(long account, String role) {
        sql("INSERT INTO account_roles (account_id, role_id) SELECT " + account + ", id FROM roles WHERE name = '" + role + "'");
    }

    private String token(long account, String role) {
        return jwtService.generateToken(account, List.of(role));
    }

    private void sql(String statement) {
        database.sql(statement).fetch().rowsUpdated().block(Duration.ofSeconds(10));
    }

    private WebTestClient bearer(String token) {
        return client.mutate().defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
