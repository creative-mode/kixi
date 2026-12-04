package ao.creativemode.kixi.simulations.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ao.creativemode.kixi.exams.model.Question;
import ao.creativemode.kixi.exams.model.QuestionOption;
import ao.creativemode.kixi.exams.model.Statement;
import ao.creativemode.kixi.exams.repository.QuestionOptionRepository;
import ao.creativemode.kixi.exams.repository.QuestionRepository;
import ao.creativemode.kixi.exams.repository.StatementRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.SimulationCardUpdater;
import ao.creativemode.kixi.shared.service.TeachingAssignmentAuthorizer;
import ao.creativemode.kixi.simulations.model.Simulation;
import ao.creativemode.kixi.simulations.model.SimulationAnswer;
import ao.creativemode.kixi.simulations.model.SimulationAnswerStatus;
import ao.creativemode.kixi.simulations.model.SimulationStatus;
import ao.creativemode.kixi.simulations.repository.SimulationAnswerRepository;
import ao.creativemode.kixi.simulations.repository.SimulationRepository;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class SimulationSubmissionServiceTest {

    private SimulationRepository simulations;
    private SimulationAnswerRepository answers;
    private QuestionRepository questions;
    private QuestionOptionRepository options;
    private StatementRepository statements;
    private TeachingAssignmentAuthorizer teachingAuthorizer;
    private SimulationCardUpdater cardUpdater;
    private SimulationSubmissionService service;

    @BeforeEach
    void setUp() {
        simulations = mock(SimulationRepository.class);
        answers = mock(SimulationAnswerRepository.class);
        questions = mock(QuestionRepository.class);
        options = mock(QuestionOptionRepository.class);
        statements = mock(StatementRepository.class);
        teachingAuthorizer = mock(TeachingAssignmentAuthorizer.class);
        cardUpdater = mock(SimulationCardUpdater.class);
        lenient().when(cardUpdater.refresh(anyLong(), anyDouble(), anyInt())).thenReturn(Mono.empty());
        service = new SimulationSubmissionService(simulations, answers, questions, options, statements,
                teachingAuthorizer, cardUpdater);
        when(simulations.claimSubmission(10L)).thenReturn(Mono.just(1));
        when(simulations.lockForAnswerWriteByAnswerId(30L)).thenReturn(Mono.just(roomSimulation()));
    }

    /** Uma prova de sala: a única com revisão do professor. {@link #simulation} sem sala é uma simulação livre. */
    private Simulation roomSimulation() {
        Simulation simulation = simulation(SimulationStatus.FINISHED);
        simulation.setExamRoomId(55L);
        return simulation;
    }

    @Test
    void aTeacherCannotGradeAnAnswerOfAFreeSimulation() {
        when(simulations.lockForAnswerWriteByAnswerId(30L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pendingAnswer()));

        StepVerifier.create(service.grade(30L, 4.5, 7L, false))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(ApiException.class);
                    assertThat(((ApiException) error).getStatus().value()).isEqualTo(409);
                })
                .verify();
        verify(answers, never()).save(any());
        verifyNoInteractions(teachingAuthorizer);
    }

    @Test
    void theAiGradeOfAFreeSimulationIsFinal() {
        when(simulations.lockForAnswerWriteByAnswerId(30L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.findByIdAndDeletedAtIsNull(10L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.just(pending));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.aiGrade(30L, 4.0, "Bom", "PARCIAL", 0.9))
                .assertNext(response -> assertThat(response.reviewStatus()).isEqualTo(SimulationAnswerStatus.AI_GRADED))
                .verifyComplete();
        verify(cardUpdater).refresh(10L, 4.0, 0);
    }

    @Test
    void scoresAllCorrectAnswersAndUsesServerTime() {
        Simulation simulation = simulation(SimulationStatus.IN_PROGRESS);
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.just(simulation));
        when(questions.findAllByStatementIdAndDeletedAtIsNull(20L)).thenReturn(Flux.just(question(1L, 2), question(2L, 3)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L)))
                .thenReturn(Flux.just(answer(1L, 101L), answer(2L, 201L)));
        when(options.findAllByQuestionIdInAndDeletedAtIsNull(anyCollection()))
                .thenReturn(Flux.just(option(101L, 1L, true), option(201L, 2L, true)));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.submit(10L, 7L, false))
                .assertNext(result -> {
                    assertThat(result.getFinalScore()).isEqualTo(5.0);
                    assertThat(result.getStatus()).isEqualTo(SimulationStatus.FINISHED);
                    assertThat(result.getTimeSpentSeconds()).isNotNegative();
                }).verifyComplete();
        verify(answers).save(org.mockito.ArgumentMatchers.argThat(a ->
                a.getQuestionId().equals(1L) && a.getIsCorrect() && a.getScoreObtained() == 2f));
    }

    @Test
    void theCommonStatementOfAGroupIsNeitherGradedNorLeftPendingForReview() {
        // Issue #247: a group header has nothing to answer. Without this it would reach the
        // teacher's queue as an open answer nobody wrote, and every group would hang a
        // "pending review" on a finished simulation for good.
        Simulation simulation = simulation(SimulationStatus.IN_PROGRESS);
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.just(simulation));
        Question header = question(1L, 0);
        header.setQuestionType("group");
        header.setMaxScore(null);
        Question item = question(2L, 2);
        item.setParentId(1L);
        item.setLabel("a");
        when(questions.findAllByStatementIdAndDeletedAtIsNull(20L)).thenReturn(Flux.just(header, item));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L)))
                .thenReturn(Flux.just(answer(2L, 201L)));
        when(options.findAllByQuestionIdInAndDeletedAtIsNull(anyCollection()))
                .thenReturn(Flux.just(option(201L, 2L, true)));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.submit(10L, 7L, false))
                .assertNext(result -> assertThat(result.getFinalScore()).isEqualTo(2.0))
                .verifyComplete();

        verify(answers, org.mockito.Mockito.times(1)).save(any());
        verify(answers).save(org.mockito.ArgumentMatchers.argThat(a -> a.getQuestionId().equals(2L)));
    }

    @Test
    void scoresPartialAnswersAndLeavesOpenQuestionPendingReview() {
        Simulation simulation = simulation(SimulationStatus.IN_PROGRESS);
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.just(simulation));
        Question choice = question(1L, 2);
        Question open = question(2L, 4);
        open.setQuestionType("open");
        when(questions.findAllByStatementIdAndDeletedAtIsNull(20L)).thenReturn(Flux.just(choice, open));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L)))
                .thenReturn(Flux.just(answer(1L, 102L), answer(2L, null)));
        when(options.findAllByQuestionIdInAndDeletedAtIsNull(anyCollection()))
                .thenReturn(Flux.just(option(101L, 1L, true), option(102L, 1L, false)));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.submit(10L, 7L, false))
                .assertNext(result -> assertThat(result.getFinalScore()).isEqualTo(0.0))
                .verifyComplete();
        verify(answers).save(org.mockito.ArgumentMatchers.argThat(a ->
                a.getQuestionId().equals(2L)
                        && a.getReviewStatus() == SimulationAnswerStatus.PENDING_REVIEW
                        && a.getScoreObtained() == null));
    }

    @Test
    void persistsBlankObjectiveAnswersAsIncorrectZero() {
        Simulation simulation = simulation(SimulationStatus.IN_PROGRESS);
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.just(simulation));
        when(questions.findAllByStatementIdAndDeletedAtIsNull(20L)).thenReturn(Flux.just(question(1L, 2)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.empty());
        when(options.findAllByQuestionIdInAndDeletedAtIsNull(anyCollection()))
                .thenReturn(Flux.just(option(101L, 1L, true)));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.submit(10L, 7L, false))
                .assertNext(result -> assertThat(result.getFinalScore()).isEqualTo(0.0))
                .verifyComplete();
        verify(answers).save(org.mockito.ArgumentMatchers.argThat(a ->
                a.getQuestionId().equals(1L) && Boolean.FALSE.equals(a.getIsCorrect())
                        && a.getScoreObtained() == 0f));
    }

    @Test
    void rejectsDoubleSubmission() {
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L))
                .thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        StepVerifier.create(service.submit(10L, 7L, false))
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(ApiException.class))
                .verify();
        verify(answers, never()).save(any());
    }

    @Test
    void explicitSubmitFinalizesEvenWhenAnswerWindowHasExpired() {
        SimulationDeadlineService deadlines = mock(SimulationDeadlineService.class);
        SimulationSubmissionService finalizer = new SimulationSubmissionService(
                simulations, answers, questions, options, statements, teachingAuthorizer, deadlines,
                java.time.Clock.systemDefaultZone());
        Simulation simulation = simulation(SimulationStatus.IN_PROGRESS);
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.just(simulation));
        when(simulations.claimSubmission(10L)).thenReturn(Mono.just(1));
        when(questions.findAllByStatementIdAndDeletedAtIsNull(20L)).thenReturn(Flux.empty());
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.empty());
        when(simulations.save(any())).thenReturn(Mono.just(simulation));

        StepVerifier.create(finalizer.submit(10L, 7L, false))
                .assertNext(result -> assertThat(result.getStatus()).isEqualTo(SimulationStatus.FINISHED))
                .verifyComplete();
        verifyNoInteractions(deadlines);
    }

    @Test
    void doesNotAllowAStudentToSubmitSomebodyElsesSimulation() {
        when(simulations.findByIdAndAccountIdAndDeletedAtIsNull(10L, 7L)).thenReturn(Mono.empty());
        StepVerifier.create(service.submit(10L, 7L, false))
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(ApiException.class))
                .verify();
        verify(simulations, never()).save(any());
    }

    @Test
    void letsAnAssignedTeacherGradeAnOpenAnswer() {
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        question.setStatementId(20L);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(statements.findByIdAndDeletedAtIsNull(20L)).thenReturn(Mono.just(statement()));
        when(teachingAuthorizer.requireAssignedTo(7L, false, 3L, 4L)).thenReturn(Mono.empty());
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.findByIdAndDeletedAtIsNull(10L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.just(pending));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.grade(30L, 4.5, 7L, false))
                .assertNext(response -> {
                    assertThat(response.reviewStatus()).isEqualTo(SimulationAnswerStatus.GRADED);
                    assertThat(response.scoreObtained()).isEqualTo(4.5f);
                    assertThat(response.isCorrect()).isFalse();
                }).verifyComplete();
        verify(teachingAuthorizer).requireAssignedTo(7L, false, 3L, 4L);
    }

    @Test
    void correctingAnOpenAnswerBringsThePublishedCardUpToDate() {
        // kixi#464: the card was published with 4/20 and one open answer pending. Grading
        // the open answer moves the attempt to 13/20, and the card must follow - while the
        // other open answer that is still pending keeps the provisional warning alive.
        SimulationAnswer objective = answer(1L, 101L);
        objective.setScoreObtained(4f);
        objective.setReviewStatus(SimulationAnswerStatus.AUTO_GRADED);
        SimulationAnswer open = pendingAnswer();
        SimulationAnswer stillPending = pendingAnswer();
        stillPending.setId(31L);
        stillPending.setQuestionId(3L);
        Question question = question(2L, 9);
        question.setStatementId(20L);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(open));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.findByIdAndDeletedAtIsNull(10L))
                .thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L)))
                .thenReturn(Flux.just(objective, open, stillPending));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.grade(30L, 9.0, 99L, true))
                .assertNext(response -> {
                    assertThat(response.reviewStatus()).isEqualTo(SimulationAnswerStatus.GRADED);
                    assertThat(response.scoreObtained()).isEqualTo(9.0f);
                })
                .verifyComplete();

        verify(cardUpdater).refresh(10L, 13.0, 1);
    }

    @Test
    void rejectsGradingWhenTeacherIsNotAssignedToTheStatement() {
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        question.setStatementId(20L);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(statements.findByIdAndDeletedAtIsNull(20L)).thenReturn(Mono.just(statement()));
        when(teachingAuthorizer.requireAssignedTo(7L, false, 3L, 4L))
                .thenReturn(Mono.error(ApiException.forbidden("Teacher is not assigned")));

        StepVerifier.create(service.grade(30L, 4.5, 7L, false))
                .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(ApiException.class))
                .verify();
        verify(answers, never()).save(any());
    }

    @Test
    void requiresInstitutionAccessToGradeAStatementWithoutAClass() {
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        question.setStatementId(20L);
        Statement schoolStatement = statement();
        schoolStatement.setClassId(null);
        schoolStatement.setInstitutionId(8L);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(statements.findByIdAndDeletedAtIsNull(20L)).thenReturn(Mono.just(schoolStatement));
        when(teachingAuthorizer.requireCanAuthor(7L, false, 8L, 4L)).thenReturn(Mono.empty());
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.findByIdAndDeletedAtIsNull(10L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.just(pending));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.grade(30L, 4.5, 7L, false))
            .assertNext(response -> assertThat(response.reviewStatus()).isEqualTo(SimulationAnswerStatus.GRADED))
            .verifyComplete();

        verify(teachingAuthorizer).requireCanAuthor(7L, false, 8L, 4L);
        verify(teachingAuthorizer, never()).requireAssignedTo(any(), org.mockito.ArgumentMatchers.anyBoolean(),
            any(), any());
    }

    @Test
    void rejectsNonAdminGradingWhenStatementHasNoClassOrInstitution() {
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        question.setStatementId(20L);
        Statement unscopedStatement = statement();
        unscopedStatement.setClassId(null);
        unscopedStatement.setInstitutionId(null);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(statements.findByIdAndDeletedAtIsNull(20L)).thenReturn(Mono.just(unscopedStatement));

        StepVerifier.create(service.grade(30L, 4.5, 7L, false))
            .expectErrorSatisfies(error -> assertThat(error).isInstanceOf(ApiException.class))
            .verify();

        verifyNoInteractions(teachingAuthorizer);
        verify(answers, never()).save(any());
    }

    @Test
    void administratorsCanGradeWithoutAClassAssignment() {
        SimulationAnswer pending = pendingAnswer();
        Question question = question(2L, 5);
        question.setStatementId(20L);
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question));
        when(answers.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));
        when(simulations.findByIdAndDeletedAtIsNull(10L)).thenReturn(Mono.just(simulation(SimulationStatus.FINISHED)));
        when(answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(10L))).thenReturn(Flux.just(pending));
        when(simulations.save(any())).thenAnswer(call -> Mono.just(call.getArgument(0)));

        StepVerifier.create(service.grade(30L, 5.0, 99L, true))
                .assertNext(response -> assertThat(response.isCorrect()).isTrue())
                .verifyComplete();
        verifyNoInteractions(teachingAuthorizer, statements);
    }

    @Test
    void rejectsGradingAnAnswerThatWasAlreadyGraded() {
        SimulationAnswer pending = pendingAnswer();
        SimulationAnswer graded = pendingAnswer();
        graded.setReviewStatus(SimulationAnswerStatus.GRADED);
        graded.setScoreObtained(3.0f);
        when(answers.findByIdAndDeletedAtIsNull(30L))
                .thenReturn(Mono.just(pending), Mono.just(graded));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question(2L, 5)));

        StepVerifier.create(service.grade(30L, 4.5, 99L, true))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(ApiException.class);
                    assertThat(((ApiException) error).getStatus().value()).isEqualTo(409);
                })
                .verify();

        assertThat(graded.getScoreObtained()).isEqualTo(3.0f);
        verify(answers, never()).save(any());
    }

    @Test
    void rejectsScoreAboveQuestionMaximumWithoutSaving() {
        SimulationAnswer pending = pendingAnswer();
        when(answers.findByIdAndDeletedAtIsNull(30L)).thenReturn(Mono.just(pending));
        when(questions.findByIdAndDeletedAtIsNull(2L)).thenReturn(Mono.just(question(2L, 5)));

        StepVerifier.create(service.grade(30L, 5.1, 99L, true))
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(ApiException.class);
                    assertThat(((ApiException) error).getStatus().value()).isEqualTo(400);
                })
                .verify();

        verify(answers, never()).save(any());
    }

    private Simulation simulation(SimulationStatus status) {
        Simulation simulation = new Simulation();
        simulation.setId(10L);
        simulation.setAccountId(7L);
        simulation.setStatementId(20L);
        simulation.setStartedAt(LocalDateTime.now().minusMinutes(3));
        simulation.setStatus(status);
        return simulation;
    }

    private Question question(Long id, int maxScore) {
        Question question = new Question();
        question.setId(id);
        question.setMaxScore((double) maxScore);
        return question;
    }

    private SimulationAnswer answer(Long questionId, Long optionId) {
        SimulationAnswer answer = new SimulationAnswer();
        answer.setSimulationId(10L);
        answer.setQuestionId(questionId);
        answer.setSelectedOptionId(optionId);
        return answer;
    }

    private QuestionOption option(Long id, Long questionId, boolean correct) {
        QuestionOption option = new QuestionOption();
        option.setId(id);
        option.setQuestionId(questionId);
        option.setIsCorrect(correct);
        return option;
    }

    private SimulationAnswer pendingAnswer() {
        SimulationAnswer answer = new SimulationAnswer();
        answer.setId(30L);
        answer.setSimulationId(10L);
        answer.setQuestionId(2L);
        answer.setReviewStatus(SimulationAnswerStatus.PENDING_REVIEW);
        return answer;
    }

    private Statement statement() {
        Statement statement = new Statement();
        statement.setId(20L);
        statement.setClassId(3L);
        statement.setSubjectId(4L);
        return statement;
    }
}
