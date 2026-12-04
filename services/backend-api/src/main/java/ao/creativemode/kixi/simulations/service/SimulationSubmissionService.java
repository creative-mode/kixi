package ao.creativemode.kixi.simulations.service;

import ao.creativemode.kixi.exams.model.Question;
import ao.creativemode.kixi.exams.model.QuestionOption;
import ao.creativemode.kixi.exams.model.Statement;
import ao.creativemode.kixi.exams.repository.QuestionOptionRepository;
import ao.creativemode.kixi.exams.repository.QuestionRepository;
import ao.creativemode.kixi.exams.repository.StatementRepository;
import ao.creativemode.kixi.gamification.service.GamificationService;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.TeachingAssignmentAuthorizer;
import ao.creativemode.kixi.simulations.dto.simulationanswer.SimulationAnswerResponse;
import ao.creativemode.kixi.simulations.model.Simulation;
import ao.creativemode.kixi.simulations.model.SimulationAnswer;
import ao.creativemode.kixi.simulations.model.SimulationAnswerStatus;
import ao.creativemode.kixi.simulations.model.SimulationStatus;
import ao.creativemode.kixi.simulations.repository.SimulationAnswerRepository;
import ao.creativemode.kixi.simulations.repository.SimulationRepository;
import ao.creativemode.kixi.shared.service.ExamRoomAccess;
import ao.creativemode.kixi.shared.service.SimulationCardUpdater;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class SimulationSubmissionService {

    private final SimulationRepository simulations;
    private final SimulationAnswerRepository answers;
    private final QuestionRepository questions;
    private final QuestionOptionRepository options;
    private final StatementRepository statements;
    private final TeachingAssignmentAuthorizer teachingAuthorizer;
    private final SimulationDeadlineService deadlineService;
    private final Clock clock;
    private final ExamRoomAccess examRooms;
    private final GamificationService gamification;
    private final SimulationCardUpdater cardUpdater;

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, null,
                Clock.systemDefaultZone(), null, null, null);
    }

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer, SimulationCardUpdater cardUpdater) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, null,
                Clock.systemDefaultZone(), null, null, cardUpdater);
    }

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer,
            SimulationDeadlineService deadlineService) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, deadlineService,
                Clock.systemDefaultZone(), null, null, null);
    }

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer,
            SimulationDeadlineService deadlineService, Clock clock) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, deadlineService, clock,
                null, null, null);
    }

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer,
            SimulationDeadlineService deadlineService, Clock clock,
            ExamRoomAccess examRooms) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, deadlineService, clock,
                examRooms, null, null);
    }

    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer,
            SimulationDeadlineService deadlineService, Clock clock,
            ExamRoomAccess examRooms, GamificationService gamification) {
        this(simulations, answers, questions, options, statements, teachingAuthorizer, deadlineService, clock,
                examRooms, gamification, null);
    }

    @Autowired
    public SimulationSubmissionService(SimulationRepository simulations,
            SimulationAnswerRepository answers, QuestionRepository questions,
            QuestionOptionRepository options, StatementRepository statements,
            TeachingAssignmentAuthorizer teachingAuthorizer,
            SimulationDeadlineService deadlineService, Clock clock,
            ExamRoomAccess examRooms, GamificationService gamification,
            SimulationCardUpdater cardUpdater) {
        this.simulations = simulations;
        this.answers = answers;
        this.questions = questions;
        this.options = options;
        this.statements = statements;
        this.teachingAuthorizer = teachingAuthorizer;
        this.deadlineService = deadlineService;
        this.clock = clock;
        this.examRooms = examRooms;
        this.gamification = gamification;
        this.cardUpdater = cardUpdater;
    }

    @Transactional
    public Mono<Simulation> submit(Long id, Long accountId, boolean staff) {
        Mono<Simulation> lookup = staff
                ? simulations.findByIdAndDeletedAtIsNull(id)
                : simulations.findByIdAndAccountIdAndDeletedAtIsNull(id, accountId);
        return lookup.switchIfEmpty(Mono.error(() -> ApiException.notFound("Simulation not found: " + id)))
                .flatMap(simulation -> {
                    if (simulation.getStatus() != SimulationStatus.IN_PROGRESS) {
                        return Mono.error(ApiException.conflict("Simulation has already been submitted"));
                    }
                     // Every room mutation takes the room lock before the simulation lock.
                     return lockForFinalization(simulation).then(simulations.claimSubmission(id)).flatMap(claimed -> {
                        if (claimed != 1) {
                            return Mono.error(ApiException.conflict("Simulation has already been submitted"));
                        }
                        simulation.setStatus(SimulationStatus.FINISHED);
                        return correct(simulation);
                    });
                });
    }

    private Mono<Void> lockForFinalization(Simulation simulation) {
        Mono<Void> roomLock = Mono.justOrEmpty(simulation.getExamRoomId())
                .flatMap(roomId -> examRooms == null ? Mono.empty() : examRooms.lockRoomForSimulation(roomId))
                .then();
        Mono<Simulation> simulationLock = simulations.lockForAnswerWrite(simulation.getId());
        return roomLock.then(simulationLock == null ? Mono.empty() : simulationLock.then());
    }

    private Mono<Simulation> simulationForAnswer(Long simulationId) {
        Mono<Simulation> simulation = simulations.findByIdAndDeletedAtIsNull(simulationId);
        if (simulation != null) return simulation;
        Simulation placeholder = new Simulation();
        placeholder.setId(simulationId);
        return Mono.just(placeholder);
    }

    private Mono<Statement> statementOrDefault(Long statementId) {
        // Inclui o enunciado virtual de um treino (kixi#729): a simulação já provou quem é o dono.
        Mono<Statement> statement = statements.findAnyByIdAndDeletedAtIsNull(statementId);
        return (statement == null ? Mono.<Statement>empty() : statement).defaultIfEmpty(new Statement());
    }

    private Mono<Simulation> correct(Simulation simulation) {
        return Mono.zip(
                questions.findAllByStatementIdAndDeletedAtIsNull(simulation.getStatementId()).collectList().map(all -> QuestionSelection.answerable(simulation, all)),
                answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(simulation.getId())).collectList(),
                statementOrDefault(simulation.getStatementId()))
            .flatMap(tuple -> correctQuestions(simulation, tuple.getT1(), tuple.getT2(), tuple.getT3().getSubjectId()));
    }

    private Mono<Simulation> correctQuestions(Simulation simulation, List<Question> questions,
            List<SimulationAnswer> existingAnswers, Long subjectId) {
        if (questions.isEmpty()) {
            return finish(simulation, List.of(), questions, subjectId);
        }
        return options.findAllByQuestionIdInAndDeletedAtIsNull(questions.stream().map(Question::getId).toList())
            .collectList()
            .flatMap(allOptions -> {
                List<SimulationAnswer> corrected = questions.stream().map(question -> {
                    SimulationAnswer answer = existingAnswers.stream()
                            .filter(candidate -> candidate.getQuestionId().equals(question.getId()))
                            .findFirst().orElseGet(() -> {
                                SimulationAnswer blank = new SimulationAnswer();
                                blank.setSimulationId(simulation.getId());
                                blank.setQuestionId(question.getId());
                                return blank;
                            });
                    List<QuestionOption> questionOptions = allOptions.stream()
                            .filter(option -> option.getQuestionId().equals(question.getId())).toList();
                    // The approval gate defines objective questions by the existence of
                    // active alternatives; question_type may be "open" or unset.
                    boolean objective = !questionOptions.isEmpty();
                    if (!objective) {
                        answer.setScoreObtained(null);
                        answer.setIsCorrect(null);
                        answer.setReviewStatus(SimulationAnswerStatus.PENDING_REVIEW);
                    } else {
                        boolean isCorrect = answer.getSelectedOptionId() != null && questionOptions.stream()
                                .anyMatch(option -> option.getId().equals(answer.getSelectedOptionId())
                                        && Boolean.TRUE.equals(option.getIsCorrect()));
                        answer.setIsCorrect(isCorrect);
                        answer.setScoreObtained(isCorrect ? (question.getMaxScore() == null ? 0f
                                : question.getMaxScore().floatValue()) : 0f);
                        answer.setReviewStatus(SimulationAnswerStatus.AUTO_GRADED);
                    }
                    answer.setUpdatedAt(LocalDateTime.now());
                    return answer;
                }).toList();
                return Flux.fromIterable(corrected).concatMap(answers::save).collectList()
                    .then(finish(simulation, corrected, questions, subjectId));
            });
    }

    private Mono<Simulation> finish(Simulation simulation, List<SimulationAnswer> corrected,
            List<Question> questions, Long subjectId) {
        double score = corrected.stream().filter(answer -> answer.getScoreObtained() != null)
                .mapToDouble(SimulationAnswer::getScoreObtained).sum();
        LocalDateTime finishedAt = LocalDateTime.now(clock);
        simulation.setFinalScore(score);
        simulation.setFinishedAt(finishedAt);
        simulation.setTimeSpentSeconds((int) Math.max(0,
                Duration.between(simulation.getStartedAt(), finishedAt).getSeconds()));
        simulation.setStatus(SimulationStatus.FINISHED);
        simulation.setUpdatedAt(finishedAt);
        return simulations.save(simulation).flatMap(saved -> {
            if (gamification == null) return Mono.just(saved);
            double maximumScore = questions.stream().filter(question -> question.getMaxScore() != null)
                    .mapToDouble(Question::getMaxScore).sum();
            return gamification.simulationFinished(saved.getId(), saved.getAccountId(), subjectId,
                    score, maximumScore, saved.getTimeSpentSeconds(), finishedAt, true).thenReturn(saved);
        });
    }

    @Transactional
    public Mono<SimulationAnswerResponse> grade(Long answerId, Double score,
            Long accountId, boolean admin) {
        return grade(answerId, score, accountId, admin, false);
    }

    /**
     * Corrige uma resposta pendente de revisão ou, com {@code rectify}, rectifica uma já corrigida (uma reclamação deferida,
     * kixi#509): só uma ou só a outra, para uma rectificação nunca passar por primeira correção nem o contrário. A nota final da
     * simulação é recalculada nos dois casos.
     */
    @Transactional
    public Mono<SimulationAnswerResponse> grade(Long answerId, Double score,
            Long accountId, boolean admin, boolean rectify) {
        // Keep the pre-lock lookup so a missing answer returns its specific 404;
        // the second lookup below is the authoritative snapshot after the lock.
        return answers.findByIdAndDeletedAtIsNull(answerId)
            .switchIfEmpty(Mono.error(ApiException.notFound("Simulation answer not found")))
            .flatMap(answer -> {
                Mono<Simulation> answerLock = simulations.lockForAnswerWriteByAnswerId(answerId);
                Mono<Simulation> acquiredLock = answerLock == null ? Mono.empty() : answerLock;
                return acquiredLock
                    .switchIfEmpty(Mono.error(ApiException.notFound("Simulation not found")))
                    .flatMap(locked -> answers.findByIdAndDeletedAtIsNull(answerId)
                        .switchIfEmpty(Mono.error(ApiException.notFound("Simulation answer not found")))
                        .flatMap(lockedAnswer -> {
                            // Uma simulação (o aluno treina sozinho, sem sala) não depende do professor: as abertas são
                            // corrigidas pela IA e o resultado é final. Só uma prova de sala tem revisão humana. A conta do
                            // motor e o administrador (`admin` inclui a INTEGRATION) e a rectificação de uma reclamação
                            // continuam a poder gravar.
                            if (!rectify && !admin && locked.getExamRoomId() == null) {
                                return Mono.<SimulationAnswerResponse>error(ApiException.conflict(
                                    "Uma simulação é corrigida pela IA, sem revisão do professor; só as provas de sala se revêem"));
                            }
                            return gradeLockedAnswer(lockedAnswer, score, accountId, admin, rectify);
                        }));
            });
    }

    private Mono<SimulationAnswerResponse> gradeLockedAnswer(SimulationAnswer answer, Double score,
            Long accountId, boolean admin, boolean rectify) {
        return questions.findByIdAndDeletedAtIsNull(answer.getQuestionId())
                .switchIfEmpty(Mono.error(ApiException.notFound("Question not found")))
                .flatMap(question -> authorizeGrading(question, accountId, admin).then(Mono.defer(() -> {
                    if (rectify) {
                        // Uma reclamação deferida rectifica uma nota dada por uma pessoa, a da IA (kixi#542) ou a correção
                        // automática de uma objetiva (o motor rectifica-a, vaga 1B B1); só o que ainda está por corrigir não.
                        if (answer.getReviewStatus() != SimulationAnswerStatus.GRADED
                                && answer.getReviewStatus() != SimulationAnswerStatus.AI_GRADED
                                && answer.getReviewStatus() != SimulationAnswerStatus.AUTO_GRADED) {
                            return Mono.error(ApiException.conflict("Only graded answers can be rectified"));
                        }
                        // A correção automática de uma objetiva só a rectifica o motor (ao deferir uma reclamação) e a administração:
                        // um professor não muda directamente a nota de uma resposta auto-corrigida. `admin` inclui a conta INTEGRATION.
                        if (answer.getReviewStatus() == SimulationAnswerStatus.AUTO_GRADED && !admin) {
                            return Mono.error(ApiException.conflict(
                                "An automatically graded answer can only be rectified by the school ops engine or an administrator"));
                        }
                    } else if (answer.getReviewStatus() != SimulationAnswerStatus.PENDING_REVIEW) {
                        return Mono.error(ApiException.conflict("Only answers pending review can be graded"));
                    }
                    if (question.getMaxScore() != null && score > question.getMaxScore()) {
                        return Mono.error(ApiException.badRequest("Score cannot exceed the question maximum"));
                    }
                    answer.setScoreObtained(score.floatValue());
                    answer.setIsCorrect(question.getMaxScore() != null && score >= question.getMaxScore());
                    answer.setReviewStatus(SimulationAnswerStatus.GRADED);
                    answer.setUpdatedAt(LocalDateTime.now());
                    return answers.save(answer).flatMap(saved -> refreshFinalScore(saved.getSimulationId())
                            .then(toResponse(saved)));
                })));
    }

    /**
     * Guarda a correção que a IA fez no fluxo do motor a uma resposta aberta (kixi#542): a nota, a observação e a confiança.
     * Só se aplica a respostas por corrigir ou já corrigidas pela IA (repetir o mesmo corpo não altera nada); uma resposta
     * corrigida por uma pessoa ou por rectificação nunca é substituída pela IA, e as objetivas não passam por aqui.
     */
    @Transactional
    public Mono<SimulationAnswerResponse> aiGrade(Long answerId, Double score, String feedback, String level, Double confidence) {
        return answers.findByIdAndDeletedAtIsNull(answerId)
            .switchIfEmpty(Mono.error(ApiException.notFound("Simulation answer not found")))
            .flatMap(first -> {
                Mono<Simulation> answerLock = simulations.lockForAnswerWriteByAnswerId(answerId);
                Mono<Simulation> acquiredLock = answerLock == null ? Mono.empty() : answerLock;
                return acquiredLock
                    .switchIfEmpty(Mono.error(ApiException.notFound("Simulation not found")))
                    .then(answers.findByIdAndDeletedAtIsNull(answerId)
                        .switchIfEmpty(Mono.error(ApiException.notFound("Simulation answer not found"))))
                    .flatMap(answer -> questions.findByIdAndDeletedAtIsNull(answer.getQuestionId())
                        .switchIfEmpty(Mono.error(ApiException.notFound("Question not found")))
                        .flatMap(question -> aiGradeLocked(answer, question, score, feedback, level, confidence)));
            });
    }

    private Mono<SimulationAnswerResponse> aiGradeLocked(SimulationAnswer answer, Question question, Double score,
            String feedback, String level, Double confidence) {
        SimulationAnswerStatus status = answer.getReviewStatus();
        if (status != SimulationAnswerStatus.PENDING_REVIEW && status != SimulationAnswerStatus.AI_GRADED) {
            return Mono.error(ApiException.conflict(status == SimulationAnswerStatus.GRADED
                    ? "The answer was already corrected by a person: the AI grade does not replace it"
                    : "Only open answers pending review can be graded by the AI"));
        }
        if (question.getMaxScore() != null && score > question.getMaxScore()) {
            return Mono.error(ApiException.badRequest("Score cannot exceed the question maximum"));
        }
        if (status == SimulationAnswerStatus.AI_GRADED && sameAiGrade(answer, score, feedback, level, confidence)) {
            return toResponse(answer);
        }
        answer.setScoreObtained(score.floatValue());
        answer.setIsCorrect(question.getMaxScore() != null && score >= question.getMaxScore());
        answer.setReviewStatus(SimulationAnswerStatus.AI_GRADED);
        answer.setAiFeedback(feedback);
        answer.setAiLevel(level);
        answer.setAiConfidence(confidence);
        answer.setAiGradedAt(LocalDateTime.now(clock));
        answer.setUpdatedAt(LocalDateTime.now());
        return answers.save(answer).flatMap(saved -> refreshFinalScore(saved.getSimulationId()).then(toResponse(saved)));
    }

    private static boolean sameAiGrade(SimulationAnswer answer, Double score, String feedback, String level, Double confidence) {
        return answer.getScoreObtained() != null && answer.getScoreObtained() == score.floatValue()
                && java.util.Objects.equals(answer.getAiFeedback(), feedback)
                && java.util.Objects.equals(answer.getAiLevel(), level)
                && java.util.Objects.equals(answer.getAiConfidence(), confidence);
    }

    private Mono<Void> authorizeGrading(Question question, Long accountId, boolean admin) {
        if (admin) {
            return Mono.empty();
        }
        return statements.findByIdAndDeletedAtIsNull(question.getStatementId())
            .switchIfEmpty(Mono.error(ApiException.notFound("Statement not found")))
            .flatMap(statement -> {
                if (statement.getClassId() != null) {
                    return teachingAuthorizer.requireAssignedTo(
                        accountId, false, statement.getClassId(), statement.getSubjectId());
                }
                if (statement.getInstitutionId() != null) {
                    return teachingAuthorizer.requireCanAuthor(
                        accountId, false, statement.getInstitutionId(), statement.getSubjectId());
                }
                return Mono.error(ApiException.forbidden(
                    "Only administrators can grade statements without a class or institution"));
            });
    }

    private Mono<Void> refreshFinalScore(Long simulationId) {
        return Mono.zip(simulations.findByIdAndDeletedAtIsNull(simulationId),
                answers.findAllBySimulationIdInAndDeletedAtIsNull(List.of(simulationId)).collectList())
            .flatMap(tuple -> {
                Simulation simulation = tuple.getT1();
                if (simulation.getStatus() != SimulationStatus.FINISHED) {
                    return Mono.empty();
                }
                List<SimulationAnswer> answers = tuple.getT2();
                double score = answers.stream().filter(answer -> answer.getScoreObtained() != null)
                        .mapToDouble(SimulationAnswer::getScoreObtained).sum();
                int pendingReviewCount = (int) answers.stream()
                        .filter(answer -> answer.getReviewStatus() == SimulationAnswerStatus.PENDING_REVIEW)
                        .count();
                simulation.setFinalScore(score);
                // Uma correção que chega (da IA ou de uma pessoa) desfaz o aviso de que a correção tinha falhado (kixi#609).
                simulation.setCorrectionFailedAt(null);
                simulation.setCorrectionFailureReason(null);
                if (gamification == null) {
                    return simulations.save(simulation)
                            .then(refreshPublishedCard(simulationId, score, pendingReviewCount));
                }
                return Mono.zip(
                        questions.findAllByStatementIdAndDeletedAtIsNull(simulation.getStatementId()).collectList().map(all -> QuestionSelection.answerable(simulation, all)),
                        statementOrDefault(simulation.getStatementId()))
                    .flatMap(context -> simulations.save(simulation).flatMap(saved -> {
                        double maximumScore = context.getT1().stream().filter(question -> question.getMaxScore() != null)
                                .mapToDouble(Question::getMaxScore).sum();
                        return gamification.simulationFinished(saved.getId(), saved.getAccountId(),
                                context.getT2().getSubjectId(), score, maximumScore, saved.getTimeSpentSeconds(),
                                saved.getFinishedAt(), false)
                                .then(refreshPublishedCard(simulationId, score, pendingReviewCount));
                    }));
            });
    }

    /**
     * A published card froze its score when the student posted it (kixi#464).
     * Correcting an open answer moves the attempt's score and the number of
     * answers still pending, so both are written back to the card here. There
     * may be no card at all - the attempt may never have been published - and
     * that is not an error.
     */
    private Mono<Void> refreshPublishedCard(Long simulationId, double finalScore, int pendingReviewCount) {
        return cardUpdater == null
                ? Mono.empty()
                : cardUpdater.refresh(simulationId, finalScore, pendingReviewCount);
    }

    private Mono<SimulationAnswerResponse> toResponse(SimulationAnswer answer) {
        return simulationForAnswer(answer.getSimulationId()).flatMap(simulation -> {
            Mono<Boolean> visible;
            if (examRooms == null) {
                visible = Mono.just(true);
            } else if (simulation.getExamRoomId() == null) {
                Mono<Boolean> active = examRooms.hasNonClosedRoom(simulation.getStatementId());
                visible = (active == null ? Mono.just(false) : active)
                        .defaultIfEmpty(false).map(value -> !value);
            } else {
                visible = examRooms.answerKeyVisible(simulation.getExamRoomId()).defaultIfEmpty(false);
            }
            return visible.map(answerKeyVisible -> new SimulationAnswerResponse(answer.getId(), answer.getSimulationId(),
                    answer.getQuestionId(), answer.getSelectedOptionId(), answer.getAnswerText(),
                    answerKeyVisible ? answer.getScoreObtained() : null,
                    answerKeyVisible ? answer.getIsCorrect() : null,
                    answerKeyVisible ? answer.getReviewStatus() : null, answer.getAnsweredAt(), answer.getCreatedAt(),
                    answer.getUpdatedAt(), answer.getDeletedAt(),
                    answerKeyVisible ? answer.getAiFeedback() : null, answerKeyVisible ? answer.getAiLevel() : null,
                    answerKeyVisible ? answer.getAiConfidence() : null, answerKeyVisible ? answer.getAiGradedAt() : null));
        });
    }
}
