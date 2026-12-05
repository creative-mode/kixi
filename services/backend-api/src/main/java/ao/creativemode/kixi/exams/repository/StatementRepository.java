package ao.creativemode.kixi.exams.repository;

import ao.creativemode.kixi.exams.model.Statement;

import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.r2dbc.repository.R2dbcRepository;
import org.springframework.stereotype.Repository;

import java.util.Collection;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Repository for Statement entity database operations.
 *
 * Provides reactive CRUD operations and custom queries for
 * managing exam statements in the database.
 */
@Repository
public interface StatementRepository extends R2dbcRepository<Statement, Long> {

    /**
     * A student-publishable statement must have a complete answer key: every question that has active
     * options must have an active correct option. Mirrors {@code AnalyticsSql.MISSING_KEY} and
     * {@code QuestionRepository.findQuestionsWithoutCorrectOption()}; kept inline for derived-query
     * replacement in student-visible lookups.
     */
    String ANSWER_KEY_COMPLETE = """
        NOT EXISTS (
            SELECT 1 FROM questions q
            WHERE q.statement_id = s.id AND q.deleted_at IS NULL
              AND EXISTS (
                  SELECT 1 FROM question_options o
                  WHERE o.question_id = q.id AND o.deleted_at IS NULL)
              AND NOT EXISTS (
                  SELECT 1 FROM question_options o
                  WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
        )
        """;

    /**
     * Find all active (non-deleted) statements
     */
    @Query("SELECT * FROM statements WHERE deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllByDeletedAtIsNull();

    /**
     * Find all soft-deleted statements
     */
    @Query("SELECT * FROM statements WHERE deleted_at IS NOT NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllByDeletedAtIsNotNull();

    /**
     * Find an active statement by ID
     */
    @Query("SELECT * FROM statements WHERE id = :id AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Mono<Statement> findByIdAndDeletedAtIsNull(Long id);

    /**
     * O enunciado virtual de um treino (kixi#729), só para o seu dono: para qualquer outra conta é «não existe». Os
     * restantes métodos deste repositório não devolvem nunca um enunciado de treino.
     */
    @Query("SELECT * FROM statements WHERE id = :id AND practice_owner_account_id = :ownerAccountId AND deleted_at IS NULL")
    Mono<Statement> findPracticeByIdAndOwner(Long id, Long ownerAccountId);

    /** Qualquer enunciado ativo, de treino ou não: para o código que já provou quem é o dono (a simulação do treino). */
    @Query("SELECT * FROM statements WHERE id = :id AND deleted_at IS NULL")
    Mono<Statement> findAnyByIdAndDeletedAtIsNull(Long id);

    /**
     * The school a statement effectively belongs to: its own column when set,
     * otherwise the class it was set for (and that class's course). Same
     * resolution the catalog filters by, so the community routes and the
     * catalog can never disagree about which school a paper belongs to.
     */
    @Query("""
        SELECT COALESCE(s.institution_id, cl.institution_id, co.institution_id)
        FROM statements s
        LEFT JOIN classes cl ON cl.id = s.class_id
        LEFT JOIN courses co ON co.id = COALESCE(s.course_id, cl.course_id)
        WHERE s.id = :id AND s.deleted_at IS NULL
        """)
    Mono<Long> findEffectiveInstitutionId(Long id);

    @Query("SELECT * FROM statements WHERE id = :id AND deleted_at IS NULL FOR UPDATE")
    Mono<Statement> lockForUpdate(Long id);

    /**
     * Shared lock on the statement row: many holders at once, but none while someone
     * holds {@link #lockForUpdate}. Lets a whole class start simulations of the same
     * statement in parallel while still excluding a room being opened on it.
     */
    @Query("SELECT * FROM statements WHERE id = :id AND deleted_at IS NULL FOR SHARE")
    Mono<Statement> lockForShare(Long id);

    /**
     * Find a visible active statement by ID. Student-facing: also requires a complete answer key,
     * so statements missing gabarito/chave never leak through catalog/read/start paths (#690).
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.id = :id
          AND s.visible = TRUE
          AND s.deleted_at IS NULL
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        """)
    Mono<Statement> findByIdAndVisibleTrueAndDeletedAtIsNull(Long id);

    /**
     * S8: o enunciado faz parte de uma prova que ainda não terminou. É a mesma regra do SQL do tutor, mas só enquanto
     * a prova não acaba: uma sala por fechar (DRAFT, OPEN, RUNNING) ou uma avaliação do plano da pauta que não foi
     * dispensada, nem terminada. Se entra em duas provas, basta uma por terminar. As perguntas e as opções só se leem
     * depois; o catálogo (título, metadados) continua legível.
     *
     * <p>Uma avaliação do plano está terminada quando foi dispensada, quando a prova foi marcada como feita (MAC),
     * quando a sua sala fechou, ou quando a pauta do plano já passou a HOMOLOGADA, RECTIFICADA ou ANULADA (estados finais
     * de {@code term_plans.pauta_status}, que o motor devolve por evento). Esta última regra é a que liberta a P1 e a P2
     * em papel, que não têm sala nem {@code manual_done_at}: sem ela ficavam retidas para sempre (kixi#N1). Enquanto a
     * pauta está EM_CURSO (ou ainda não abriu) a prova de papel continua por terminar.</p>
     */
    @Query("""
        SELECT (EXISTS (SELECT 1 FROM exam_rooms r WHERE r.statement_id = :id AND r.status <> 'CLOSED')
             OR EXISTS (SELECT 1 FROM term_assessments a
                         WHERE a.statement_id = :id
                           AND a.dispensed_at IS NULL
                           AND a.manual_done_at IS NULL
                           AND NOT EXISTS (SELECT 1 FROM term_plans tp
                                            WHERE tp.id = a.plan_id AND tp.pauta_status IN ('HOMOLOGADA', 'RECTIFICADA', 'ANULADA'))
                           AND (a.room_id IS NULL
                                OR NOT EXISTS (SELECT 1 FROM exam_rooms ar WHERE ar.id = a.room_id AND ar.status = 'CLOSED'))))
        """)
    Mono<Boolean> inUnfinishedExam(Long id);

    /** As instituições de que a conta é coordenadora (vazio se não for). */
    @Query("SELECT institution_id FROM institution_coordinators WHERE account_id = :accountId")
    Flux<Long> findCoordinatedInstitutionIds(Long accountId);

    /**
     * The same gate {@code QuestionRepository.findCatalogCandidates} already applies,
     * for the titles that travel alongside the questions it found (issue #218).
     *
     * <p>{@code SimilarQuestionService} used to read these titles with a plain
     * {@code findAllById}, which carries none of the candidate query's filters. Between
     * the two reads a statement could be unpublished or deleted and still arrive with a
     * title in the tutor's sources. This closes that gap by asking the same question
     * twice instead of asking it once and trusting the answer to still hold.</p>
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.id IN (:ids)
          AND s.visible = TRUE
          AND s.deleted_at IS NULL
          AND s.needs_review = FALSE
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        """)
    Flux<Statement> findAllByIdInAndVisibleTrueAndDeletedAtIsNullAndNeedsReviewFalse(Collection<Long> ids);

    /**
     * Find a deleted statement by ID
     */
    Mono<Statement> findByIdAndDeletedAtIsNotNull(Long id);

    /**
     * Find all visible statements. Student-facing: excludes statements missing answer key (#690).
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.visible = TRUE
          AND s.deleted_at IS NULL
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        """)
    Flux<Statement> findAllByVisibleTrueAndDeletedAtIsNull();

    /**
     * Find all statements that need review
     */
    Flux<Statement> findAllByNeedsReviewTrueAndDeletedAtIsNull();

    /**
     * Find statements by school year
     */
    @Query("SELECT * FROM statements WHERE school_year_id = :schoolYearId AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllBySchoolYearIdAndDeletedAtIsNull(Long schoolYearId);

    /**
     * Find visible statements by school year. Student-facing: excludes missing answer key (#690).
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.visible = TRUE
          AND s.school_year_id = :schoolYearId
          AND s.deleted_at IS NULL
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        """)
    Flux<Statement> findAllByVisibleTrueAndSchoolYearIdAndDeletedAtIsNull(Long schoolYearId);

    /**
     * Find statements by subject
     */
    @Query("SELECT * FROM statements WHERE subject_id = :subjectId AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllBySubjectIdAndDeletedAtIsNull(Long subjectId);

    /**
     * Find visible statements by subject. Student-facing: excludes missing answer key (#690).
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.visible = TRUE
          AND s.subject_id = :subjectId
          AND s.deleted_at IS NULL
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        """)
    Flux<Statement> findAllByVisibleTrueAndSubjectIdAndDeletedAtIsNull(Long subjectId);

    /**
     * Find statements by term
     */
    @Query("SELECT * FROM statements WHERE term_id = :termId AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllByTermIdAndDeletedAtIsNull(Long termId);

    /**
     * Find statements by class
     */
    @Query("SELECT * FROM statements WHERE class_id = :classId AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllByClassIdAndDeletedAtIsNull(Long classId);

    /**
     * Find statements by school year and subject
     */
    @Query("SELECT * FROM statements WHERE school_year_id = :schoolYearId AND subject_id = :subjectId AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllBySchoolYearIdAndSubjectIdAndDeletedAtIsNull(Long schoolYearId, Long subjectId);

    /**
     * Find statements by school year, term, and subject
     */
    @Query("SELECT * FROM statements WHERE school_year_id = :schoolYearId AND term_id = :termId AND subject_id = :subjectId "
            + "AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllBySchoolYearIdAndTermIdAndSubjectIdAndDeletedAtIsNull(
            Long schoolYearId, Long termId, Long subjectId);

    /**
     * Find statements created by a specific user
     */
    @Query("SELECT * FROM statements WHERE created_by = :createdBy AND deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Flux<Statement> findAllByCreatedByAndDeletedAtIsNull(Long createdBy);

    /**
     * Find statements by source (manual, ocr, import)
     */
    Flux<Statement> findAllBySourceAndDeletedAtIsNull(String source);

    /**
     * Find statements created via OCR
     */
    @Query("SELECT * FROM statements WHERE source = 'ocr' AND deleted_at IS NULL ORDER BY created_at DESC")
    Flux<Statement> findAllFromOcr();

    /**
     * Find statements by OCR request ID
     */
    Mono<Statement> findByOcrRequestIdAndDeletedAtIsNull(String ocrRequestId);

    /**
     * Find statements with OCR confidence below threshold
     */
    @Query("SELECT * FROM statements WHERE ocr_confidence < :threshold AND deleted_at IS NULL ORDER BY ocr_confidence ASC")
    Flux<Statement> findAllWithLowOcrConfidence(Double threshold);

    /**
     * Find statements by exam type
     */
    Flux<Statement> findAllByExamTypeAndDeletedAtIsNull(String examType);

    /**
     * Find statements by variant
     */
    Flux<Statement> findAllByVariantAndDeletedAtIsNull(String variant);

    /**
     * Count active statements
     */
    @Query("SELECT COUNT(*) FROM statements WHERE deleted_at IS NULL AND practice_owner_account_id IS NULL")
    Mono<Long> countByDeletedAtIsNull();

    /**
     * Count statements needing review
     */
    Mono<Long> countByNeedsReviewTrueAndDeletedAtIsNull();

    /**
     * Count statements by source
     */
    Mono<Long> countBySourceAndDeletedAtIsNull(String source);

    /**
     * Check if a statement exists by ID and is active
     */
    @Query("SELECT EXISTS (SELECT 1 FROM statements WHERE id = :id AND deleted_at IS NULL AND practice_owner_account_id IS NULL)")
    Mono<Boolean> existsByIdAndDeletedAtIsNull(Long id);

    /**
     * Search statements by title (case-insensitive partial match)
     */
    @Query("SELECT * FROM statements WHERE LOWER(title) LIKE LOWER(CONCAT('%', :searchTerm, '%')) AND deleted_at IS NULL AND practice_owner_account_id IS NULL ORDER BY created_at DESC")
    Flux<Statement> searchByTitle(String searchTerm);

    /**
     * Search only visible active statements by title. Student-facing: excludes missing answer key (#690).
     */
    @Query("""
        SELECT * FROM statements s
        WHERE s.visible = TRUE
          AND LOWER(s.title) LIKE LOWER(CONCAT('%', :searchTerm, '%'))
          AND s.deleted_at IS NULL
          AND s.practice_owner_account_id IS NULL
          AND NOT EXISTS (
              SELECT 1 FROM questions q
              WHERE q.statement_id = s.id AND q.deleted_at IS NULL
                AND EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL)
                AND NOT EXISTS (
                    SELECT 1 FROM question_options o
                    WHERE o.question_id = q.id AND o.deleted_at IS NULL AND o.is_correct = TRUE)
          )
        ORDER BY s.created_at DESC
        """)
    Flux<Statement> searchVisibleByTitle(String searchTerm);

    /**
     * Find recent statements with pagination
     */
    @Query("SELECT * FROM statements WHERE deleted_at IS NULL AND practice_owner_account_id IS NULL ORDER BY created_at DESC LIMIT :limit OFFSET :offset")
    Flux<Statement> findRecentStatements(int limit, int offset);

    /**
     * Find statements by multiple filters
     */
    @Query("""
        SELECT * FROM statements
        WHERE deleted_at IS NULL
        AND practice_owner_account_id IS NULL
        AND (:schoolYearId IS NULL OR school_year_id = :schoolYearId)
        AND (:termId IS NULL OR term_id = :termId)
        AND (:subjectId IS NULL OR subject_id = :subjectId)
        AND (:classId IS NULL OR class_id = :classId)
        AND (:examType IS NULL OR exam_type = :examType)
        ORDER BY created_at DESC
        """)
    Flux<Statement> findByFilters(
            Long schoolYearId,
            Long termId,
            Long subjectId,
            Long classId,
            String examType);
}
