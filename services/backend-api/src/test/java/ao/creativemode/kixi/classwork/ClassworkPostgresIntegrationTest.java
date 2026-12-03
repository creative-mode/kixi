package ao.creativemode.kixi.classwork;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

import ao.creativemode.kixi.identity.service.JwtService;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.http.client.MultipartBodyBuilder;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.web.reactive.function.BodyInserters;

/**
 * Materiais e notas de turma contra um PostgreSQL migrado pelo Flyway: o professor só mexe nas suas atribuições, o
 * coordenador só lê, o aluno só vê o que é seu (turma inteira ou dirigido a ele) e nunca a nota de outro.
 */
@SpringBootTest(properties = {
        "spring.r2dbc.pool.max-size=2",
        "spring.r2dbc.pool.initial-size=0",
        "app.simulations.expiry-poll-ms=86400000",
        "app.simulations.expiry-enabled=false",
        "app.jwt.secret=integration-test-secret-which-is-long-enough",
        "ocr.service.url=http://127.0.0.1:1",
        "ocr.service.api-key=test"
})
class ClassworkPostgresIntegrationTest {

    private static final long ADMIN = 970001L;
    private static final long TEACHER_A = 970002L;   // turma 970001 + disciplina 970001
    private static final long TEACHER_B = 970003L;   // turma 970002 + disciplina 970002
    private static final long ANA = 970004L;         // turma 970001
    private static final long BRUNO = 970005L;       // turma 970001
    private static final long CARLA = 970006L;       // turma 970002
    private static final long COORD = 970007L;
    private static final String[] ACCOUNTS = {"970001", "970002", "970003", "970004", "970005", "970006", "970007"};

    @Autowired
    private ApplicationContext applicationContext;
    @Autowired
    private DatabaseClient database;
    @Autowired
    private JwtService jwtService;

    private WebTestClient client;
    private long assignmentA;
    private long assignmentB;

    static {
        if (!"true".equalsIgnoreCase(System.getenv("KIXI_POSTGRES_TESTS"))) {
            throw new IllegalStateException("ClassworkPostgresIntegrationTest requires KIXI_POSTGRES_TESTS=true and PostgreSQL");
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
        registry.add("storage.local-root", () -> System.getProperty("java.io.tmpdir") + "/kixi-classwork-it");
    }

    @AfterEach
    void limpar() {
        String accounts = String.join(", ", ACCOUNTS);
        sql("DELETE FROM class_material_files WHERE uploaded_by IN (" + accounts + ")");
        sql("DELETE FROM class_material_recipients WHERE account_id IN (" + accounts + ")");
        sql("DELETE FROM class_materials WHERE created_by IN (" + accounts + ")");
        sql("DELETE FROM class_assessment_grades WHERE graded_by IN (" + accounts + ")");
        sql("DELETE FROM class_assessments WHERE created_by IN (" + accounts + ")");
        sql("DELETE FROM institution_coordinators WHERE institution_id = 970001");
        sql("DELETE FROM enrollments WHERE school_year_id = 970001");
        sql("DELETE FROM users WHERE account_id IN (" + accounts + ")");
        sql("DELETE FROM teaching_assignments WHERE teacher_id IN (970002, 970003)");
        sql("DELETE FROM teachers WHERE id IN (970002, 970003)");
        sql("DELETE FROM classes WHERE id IN (970001, 970002)");
        sql("DELETE FROM courses WHERE id = 970001");
        sql("DELETE FROM subjects WHERE id IN (970001, 970002)");
        sql("DELETE FROM school_years WHERE id = 970001");
        sql("DELETE FROM institutions WHERE id = 970001");
        sql("DELETE FROM account_roles WHERE account_id IN (" + accounts + ")");
        sql("DELETE FROM accounts WHERE id IN (" + accounts + ")");
    }

    @BeforeEach
    void fixture() {
        client = WebTestClient.bindToApplicationContext(applicationContext).apply(springSecurity())
                .configureClient().responseTimeout(Duration.ofSeconds(20)).build();
        limpar();
        sql("INSERT INTO accounts (id, username, email, password_hash, email_verified) "
                + "SELECT i, 'it-970-' || i, 'it-970-' || i || '@example.com', 'x', true FROM generate_series(970001, 970007) i");
        role(ADMIN, "ADMIN");
        role(TEACHER_A, "TEACHER");
        role(TEACHER_B, "TEACHER");
        role(ANA, "STUDENT");
        role(BRUNO, "STUDENT");
        role(CARLA, "STUDENT");
        role(COORD, "COORDINATOR");
        sql("INSERT INTO institutions (id, code, name, created_at, updated_at) VALUES (970001, 'IT970', 'Escola 970', now(), now())");
        sql("INSERT INTO school_years (id, start_year, end_year, created_at, updated_at) VALUES (970001, 2681, 2682, now(), now())");
        sql("INSERT INTO courses (id, code, name, institution_id, created_at, updated_at) VALUES (970001, 'C970', 'Informática', 970001, now(), now())");
        sql("INSERT INTO classes (id, code, grade, course_id, school_year_id, institution_id, created_at, updated_at) VALUES "
                + "(970001, '12B', 12, 970001, 970001, 970001, now(), now()), (970002, '11A', 11, 970001, 970001, 970001, now(), now())");
        sql("INSERT INTO subjects (id, code, name, created_at, updated_at) VALUES (970001, 'R970', 'Redes', now(), now()), (970002, 'S970', 'Sistemas', now(), now())");
        sql("INSERT INTO teachers (id, account_id, first_name, last_name, created_at, updated_at) VALUES "
                + "(970002, 970002, 'Helena', 'Teste', now(), now()), (970003, 970003, 'Carlos', 'Teste', now(), now())");
        sql("INSERT INTO teaching_assignments (teacher_id, class_id, subject_id, school_year_id, created_at) VALUES "
                + "(970002, 970001, 970001, 970001, now()), (970003, 970002, 970002, 970001, now())");
        assignmentA = scalar("SELECT id FROM teaching_assignments WHERE teacher_id = 970002");
        assignmentB = scalar("SELECT id FROM teaching_assignments WHERE teacher_id = 970003");
        sql("INSERT INTO users (id, account_id, first_name, last_name) VALUES (970004, 970004, 'Ana', 'Domingos'), "
                + "(970005, 970005, 'Bruno', 'Neto'), (970006, 970006, 'Carla', 'Dias'), (970002, 970002, 'Helena', 'Teste')");
        sql("INSERT INTO enrollments (account_id, class_id, school_year_id) VALUES (970004, 970001, 970001), (970005, 970001, 970001), (970006, 970002, 970001)");
        sql("INSERT INTO institution_coordinators (institution_id, account_id) VALUES (970001, 970007)");
    }

    // ---- materiais ----

    @Test
    void aMaterialForTheWholeClassReachesItsStudentsAndNobodyElse() {
        long id = createMaterial(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Resumo de redes", "audience", "CLASS",
                "note", "Lê até sexta", "links", List.of(Map.of("url", "https://exemplo.ao/redes", "label", "Vídeo"))));
        assertThat(titles(ANA)).containsExactly("Resumo de redes");
        assertThat(titles(BRUNO)).containsExactly("Resumo de redes");
        assertThat(titles(CARLA)).isEmpty();
        bearer(ANA, "STUDENT").get().uri("/api/v1/me/classwork/materials").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].subjectName").isEqualTo("Redes").jsonPath("$[0].recipients").doesNotExist()
                .jsonPath("$[0].links[0].url").isEqualTo("https://exemplo.ao/redes");
        assertThat(id).isPositive();
    }

    @Test
    void aMaterialForChosenStudentsReachesOnlyThem() {
        createMaterial(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Reforço", "audience", "STUDENTS",
                "studentIds", List.of(ANA), "note", "Só para ti"));
        assertThat(titles(ANA)).containsExactly("Reforço");
        assertThat(titles(BRUNO)).isEmpty();
        assertThat(titles(CARLA)).isEmpty();
    }

    @Test
    void recipientsMustBelongToTheClass() {
        bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(Map.of("assignmentId", assignmentA, "title", "x",
                "audience", "STUDENTS", "studentIds", List.of(CARLA), "note", "n")).exchange().expectStatus().isBadRequest();
    }

    @Test
    void onlyTheOwnerTeacherWritesAndTheCoordinatorOnlyReads() {
        Map<String, Object> body = Map.of("assignmentId", assignmentA, "title", "Alheio", "audience", "CLASS", "note", "n");
        bearer(TEACHER_B, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(body).exchange().expectStatus().isForbidden();
        bearer(COORD, "COORDINATOR").post().uri("/api/v1/classwork/materials").bodyValue(body).exchange().expectStatus().isForbidden();
        bearer(ANA, "STUDENT").post().uri("/api/v1/classwork/materials").bodyValue(body).exchange().expectStatus().isForbidden();
        bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(Map.of("assignmentId", 99999999L, "title", "x",
                "audience", "CLASS", "note", "n")).exchange().expectStatus().isNotFound();

        long id = createMaterial(TEACHER_A, body);
        bearer(TEACHER_B, "TEACHER").put().uri("/api/v1/classwork/materials/" + id).bodyValue(body).exchange().expectStatus().isForbidden();
        bearer(TEACHER_B, "TEACHER").delete().uri("/api/v1/classwork/materials/" + id).exchange().expectStatus().isForbidden();
        bearer(TEACHER_B, "TEACHER").get().uri("/api/v1/classwork/materials?assignmentId=" + assignmentA).exchange().expectStatus().isForbidden();
        bearer(COORD, "COORDINATOR").get().uri("/api/v1/classwork/materials?assignmentId=" + assignmentA).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1);
        bearer(COORD, "COORDINATOR").delete().uri("/api/v1/classwork/materials/" + id).exchange().expectStatus().isForbidden();
        bearer(ADMIN, "ADMIN").get().uri("/api/v1/classwork/materials?assignmentId=" + assignmentA).exchange().expectStatus().isOk();
    }

    @Test
    void aWithdrawnMaterialDisappearsFromTheStudent() {
        long id = createMaterial(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Temporário", "audience", "CLASS", "note", "n"));
        bearer(TEACHER_A, "TEACHER").put().uri("/api/v1/classwork/materials/" + id).bodyValue(Map.of("assignmentId", assignmentA,
                "title", "Editado", "audience", "CLASS", "note", "n")).exchange().expectStatus().isOk().expectBody().jsonPath("$.title").isEqualTo("Editado");
        assertThat(titles(ANA)).containsExactly("Editado");
        bearer(TEACHER_A, "TEACHER").delete().uri("/api/v1/classwork/materials/" + id).exchange().expectStatus().isNoContent();
        assertThat(titles(ANA)).isEmpty();
    }

    @Test
    void linksAreOnlyHttpOrHttps() {
        for (String bad : List.of("javascript:alert(1)", "ftp://x.ao/a", "data:text/html,hi", "https://user:pw@x.ao/", "//x.ao")) {
            bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(Map.of("assignmentId", assignmentA, "title", "x",
                    "audience", "CLASS", "links", List.of(Map.of("url", bad)))).exchange().expectStatus().isBadRequest();
        }
    }

    @Test
    void uploadsAreCheckedByTheirRealContent() {
        byte[] pdf = "%PDF-1.4\n1 0 obj<</Type/Page>>endobj\n%%EOF\n".getBytes(StandardCharsets.ISO_8859_1);
        upload(TEACHER_A, "ficha.pdf", pdf).expectStatus().isCreated().expectBody().jsonPath("$.mimeType").isEqualTo("application/pdf");
        byte[] exe = "MZ\u0090\u0000\u0003\u0000\u0000\u0000\u0004\u0000\u0000\u0000ÿÿ\u0000\u0000".getBytes(StandardCharsets.ISO_8859_1);
        upload(TEACHER_A, "ficha.pdf", exe).expectStatus().isEqualTo(415);
        upload(TEACHER_A, "setup.exe", pdf).expectStatus().isEqualTo(415);
        upload(TEACHER_A, "ficha.pdf", "%PDF-1.4 /JavaScript (app.alert(1)) %%EOF".getBytes(StandardCharsets.ISO_8859_1)).expectStatus().isEqualTo(415);
        upload(TEACHER_A, "run.sh", "#!/bin/sh\nrm -rf /\n".getBytes(StandardCharsets.UTF_8)).expectStatus().isEqualTo(415);
        upload(ANA, "ficha.pdf", pdf).expectStatus().isForbidden();
    }

    @Test
    void aFileIsDownloadedOnlyByWhoseMaterialItBelongsTo() {
        byte[] pdf = "%PDF-1.4\n1 0 obj<</Type/Page>>endobj\n%%EOF\n".getBytes(StandardCharsets.ISO_8859_1);
        long file = upload(TEACHER_A, "ficha.pdf", pdf).expectStatus().isCreated().expectBody(Map.class).returnResult().getResponseBody().get("id") instanceof Number n
                ? n.longValue() : -1;
        // solto: só quem o enviou
        bearer(TEACHER_A, "TEACHER").get().uri("/api/v1/classwork/files/" + file).exchange().expectStatus().isOk();
        bearer(TEACHER_B, "TEACHER").get().uri("/api/v1/classwork/files/" + file).exchange().expectStatus().isNotFound();
        // outro professor não o liga ao seu material
        bearer(TEACHER_B, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(Map.of("assignmentId", assignmentB, "title", "x",
                "audience", "CLASS", "fileIds", List.of(file))).exchange().expectStatus().isBadRequest();

        createMaterial(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Ficha", "audience", "STUDENTS", "studentIds", List.of(ANA),
                "fileIds", List.of(file)));
        bearer(ANA, "STUDENT").get().uri("/api/v1/me/classwork/files/" + file).exchange().expectStatus().isOk()
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff").expectHeader().contentType("application/pdf");
        bearer(BRUNO, "STUDENT").get().uri("/api/v1/me/classwork/files/" + file).exchange().expectStatus().isNotFound();
        bearer(CARLA, "STUDENT").get().uri("/api/v1/me/classwork/files/" + file).exchange().expectStatus().isNotFound();
        bearer(TEACHER_B, "TEACHER").get().uri("/api/v1/classwork/files/" + file).exchange().expectStatus().isForbidden();
    }

    // ---- notas ----

    @Test
    void aCollectiveGradeGivesTheSameScoreToTheWholeClassWithExceptions() {
        long id = createAssessment(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Teste 1", "kind", "TESTE", "maxScore", 20,
                "audience", "CLASS", "sameScore", 15, "grades", List.of(Map.of("accountId", BRUNO, "score", 8.5, "comment", "Reforçar"))));
        bearer(ANA, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].score").isEqualTo(15).jsonPath("$[0].maxScore").isEqualTo(20);
        bearer(BRUNO, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].score").isEqualTo(8.5).jsonPath("$[0].gradeComment").doesNotExist().jsonPath("$[0].comment").isEqualTo("Reforçar");
        bearer(CARLA, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(0);
        bearer(TEACHER_A, "TEACHER").get().uri("/api/v1/classwork/assessments/" + id).exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.grades.length()").isEqualTo(2).jsonPath("$.gradedCount").isEqualTo(2).jsonPath("$.studentCount").isEqualTo(2);
    }

    @Test
    void anIndividualGradeKeepsItsOwnMaximumAndAudit() {
        long id = createAssessment(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "Trabalho", "kind", "TRABALHO", "maxScore", 10,
                "weight", 30, "audience", "STUDENTS", "grades", List.of(Map.of("accountId", ANA, "score", 7.5))));
        bearer(ANA, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[0].maxScore").isEqualTo(10).jsonPath("$[0].percent").isEqualTo(75.0).jsonPath("$[0].weight").isEqualTo(30);
        bearer(BRUNO, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(0);

        bearer(ADMIN, "ADMIN").put().uri("/api/v1/classwork/assessments/" + id).bodyValue(Map.of("title", "Trabalho", "kind", "TRABALHO", "maxScore", 10,
                "audience", "STUDENTS", "grades", List.of(Map.of("accountId", ANA, "score", 9)))).exchange().expectStatus().isOk();
        assertThat(scalar("SELECT graded_by FROM class_assessment_grades WHERE account_id = " + ANA)).isEqualTo(TEACHER_A);
        assertThat(scalar("SELECT updated_by FROM class_assessment_grades WHERE account_id = " + ANA)).isEqualTo(ADMIN);
    }

    @Test
    void invalidGradesAreRefusedAndOtherTeachersCannotGrade() {
        Map<String, Object> over = Map.of("assignmentId", assignmentA, "title", "T", "kind", "TESTE", "maxScore", 10, "audience", "STUDENTS",
                "grades", List.of(Map.of("accountId", ANA, "score", 10.5)));
        bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/assessments").bodyValue(over).exchange().expectStatus().isBadRequest();
        Map<String, Object> otherClass = Map.of("assignmentId", assignmentA, "title", "T", "kind", "TESTE", "maxScore", 10, "audience", "STUDENTS",
                "grades", List.of(Map.of("accountId", CARLA, "score", 5)));
        bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/assessments").bodyValue(otherClass).exchange().expectStatus().isBadRequest();
        Map<String, Object> ok = Map.of("assignmentId", assignmentA, "title", "T", "kind", "TESTE", "maxScore", 10, "audience", "STUDENTS",
                "grades", List.of(Map.of("accountId", ANA, "score", 5)));
        bearer(TEACHER_B, "TEACHER").post().uri("/api/v1/classwork/assessments").bodyValue(ok).exchange().expectStatus().isForbidden();
        bearer(ANA, "STUDENT").post().uri("/api/v1/classwork/assessments").bodyValue(ok).exchange().expectStatus().isForbidden();
        Map<String, Object> badKind = Map.of("assignmentId", assignmentA, "title", "T", "kind", "EXAME", "maxScore", 10, "audience", "STUDENTS",
                "grades", List.of(Map.of("accountId", ANA, "score", 5)));
        bearer(TEACHER_A, "TEACHER").post().uri("/api/v1/classwork/assessments").bodyValue(badKind).exchange().expectStatus().isBadRequest();
    }

    @Test
    void aDeletedAssessmentDisappearsFromTheStudentAndOthersCannotDeleteIt() {
        long id = createAssessment(TEACHER_A, Map.of("assignmentId", assignmentA, "title", "T", "kind", "TESTE", "maxScore", 20, "audience", "CLASS", "sameScore", 12));
        bearer(TEACHER_B, "TEACHER").delete().uri("/api/v1/classwork/assessments/" + id).exchange().expectStatus().isForbidden();
        bearer(TEACHER_A, "TEACHER").delete().uri("/api/v1/classwork/assessments/" + id).exchange().expectStatus().isNoContent();
        bearer(ANA, "STUDENT").get().uri("/api/v1/me/classwork/grades").exchange().expectStatus().isOk().expectBody().jsonPath("$.length()").isEqualTo(0);
    }

    @Test
    void theAssignmentListIsScopedToTheCaller() {
        bearer(TEACHER_A, "TEACHER").get().uri("/api/v1/classwork/assignments").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(1).jsonPath("$[0].className").isEqualTo("12B").jsonPath("$[0].studentCount").isEqualTo(2);
        bearer(ANA, "STUDENT").get().uri("/api/v1/classwork/assignments").exchange().expectStatus().isForbidden();
        bearer(TEACHER_B, "TEACHER").get().uri("/api/v1/classwork/assignments/" + assignmentA + "/students").exchange().expectStatus().isForbidden();
    }

    // ---- apoio ----

    private long createMaterial(long teacher, Map<String, Object> body) {
        Map<?, ?> created = bearer(teacher, "TEACHER").post().uri("/api/v1/classwork/materials").bodyValue(body).exchange()
                .expectStatus().isCreated().expectBody(Map.class).returnResult().getResponseBody();
        return ((Number) created.get("id")).longValue();
    }

    private long createAssessment(long teacher, Map<String, Object> body) {
        Map<?, ?> created = bearer(teacher, "TEACHER").post().uri("/api/v1/classwork/assessments").bodyValue(body).exchange()
                .expectStatus().isCreated().expectBody(Map.class).returnResult().getResponseBody();
        return ((Number) created.get("id")).longValue();
    }

    private List<String> titles(long student) {
        return bearer(student, "STUDENT").get().uri("/api/v1/me/classwork/materials").exchange().expectStatus().isOk()
                .expectBodyList(Map.class).returnResult().getResponseBody().stream().map(m -> String.valueOf(m.get("title"))).toList();
    }

    private WebTestClient.ResponseSpec upload(long account, String name, byte[] bytes) {
        MultipartBodyBuilder builder = new MultipartBodyBuilder();
        builder.part("file", new org.springframework.core.io.ByteArrayResource(bytes) {
            @Override
            public String getFilename() {
                return name;
            }
        }).contentType(MediaType.APPLICATION_OCTET_STREAM);
        return bearer(account, account == ANA ? "STUDENT" : "TEACHER").post().uri("/api/v1/classwork/files")
                .body(BodyInserters.fromMultipartData(builder.build())).exchange();
    }

    private void role(long account, String role) {
        sql("INSERT INTO account_roles (account_id, role_id) SELECT " + account + ", id FROM roles WHERE name = '" + role + "'");
    }

    private WebTestClient bearer(long account, String role) {
        String token = jwtService.generateToken(account, List.of(role));
        return client.mutate().defaultHeaders(headers -> headers.setBearerAuth(token)).build();
    }

    private long scalar(String query) {
        return database.sql(query).map((row, meta) -> row.get(0, Long.class)).one().block(Duration.ofSeconds(10));
    }

    private void sql(String statement) {
        database.sql(statement).fetch().rowsUpdated().block(Duration.ofSeconds(10));
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }
}
