package ao.creativemode.kixi.examrooms.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.http.HttpStatus;

import ao.creativemode.kixi.academic.repository.ClassRepository;
import ao.creativemode.kixi.examrooms.dto.ExamRoomParticipantRequest;
import ao.creativemode.kixi.examrooms.dto.ExamRoomRequest;
import ao.creativemode.kixi.examrooms.model.*;
import ao.creativemode.kixi.examrooms.repository.*;
import ao.creativemode.kixi.exams.model.Statement;
import ao.creativemode.kixi.exams.repository.StatementRepository;
import ao.creativemode.kixi.exams.repository.QuestionOptionRepository;
import ao.creativemode.kixi.exams.repository.QuestionRepository;
import ao.creativemode.kixi.exams.model.Question;
import ao.creativemode.kixi.exams.model.QuestionOption;
import ao.creativemode.kixi.identity.model.Account;
import ao.creativemode.kixi.identity.repository.AccountRepository;
import ao.creativemode.kixi.identity.repository.AccountRoleRepository;
import ao.creativemode.kixi.identity.repository.RoleRepository;
import ao.creativemode.kixi.institutions.repository.EnrollmentRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.simulations.model.Simulation;
import ao.creativemode.kixi.simulations.model.SimulationStatus;
import ao.creativemode.kixi.simulations.service.SimulationDeadlineService;
import ao.creativemode.kixi.simulations.repository.SimulationRepository;
import ao.creativemode.kixi.simulations.service.SimulationSubmissionService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

class ExamRoomServiceTest {
    private ExamRoomRepository rooms;
    private ExamRoomParticipantRepository participants;
    private SimulationRepository simulations;
    private SimulationDeadlineService deadlineService;
    private AccountRepository accounts;
    private StatementRepository statements;
    private ClassRepository classes;
    private EnrollmentRepository enrollments;
    private QuestionOptionRepository options;
    private QuestionRepository questions;
    private ExamRoomService service;
    private final LocalDateTime start = LocalDateTime.now().minusMinutes(30);

    @BeforeEach
    void setUp() {
        rooms = mock(ExamRoomRepository.class);
        participants = mock(ExamRoomParticipantRepository.class);
        simulations = mock(SimulationRepository.class);
        deadlineService = mock(SimulationDeadlineService.class);
        when(deadlineService.acceptsAnswers(any(Simulation.class), any(LocalDateTime.class)))
                .thenAnswer(invocation -> Mono.just(
                        invocation.getArgument(0, Simulation.class).getStatus() == SimulationStatus.IN_PROGRESS));
        accounts = mock(AccountRepository.class);
        statements = mock(StatementRepository.class);
        classes = mock(ClassRepository.class);
        enrollments = mock(EnrollmentRepository.class);
        options = mock(QuestionOptionRepository.class);
        questions = mock(QuestionRepository.class);
        service = new ExamRoomService(rooms, participants, simulations, accounts, statements, classes, enrollments,
                null, null, null, questions, options, Clock.systemDefaultZone(), deadlineService);
    }

    @Test
    void closingAnAlreadyClosedRoomIsIdempotentAfterAuthorization() {
        ExamRoom room = room(20L, ExamRoomStatus.CLOSED);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        StepVerifier.create(service.transition(20L, 7L, false, ExamRoomStatus.CLOSED))
                .assertNext(response -> assertThat(response.status()).isEqualTo(ExamRoomStatus.CLOSED))
                .verifyComplete();
        verify(rooms, never()).transition(anyLong(), any(), any());
        verifyNoInteractions(simulations);
    }

    @Test
    void automaticCloseRechecksDeadlineAfterTakingTheLock() {
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        LocalDateTime now = LocalDateTime.of(2026, 10, 15, 10, 0);
        room.setEndsAt(now.plusSeconds(1));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        StepVerifier.create(service.closeIfExpired(20L, now)).verifyComplete();
        verify(rooms, never()).transition(anyLong(), any(), any());
        verifyNoInteractions(simulations);
    }

    @Test
    void rejectsAnInvalidWindowBeforeWriting() {
        ExamRoomRequest request = new ExamRoomRequest(5L, start, start, 60);

        StepVerifier.create(service.create(request, 9L))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.BAD_REQUEST)
                .verify();
        verifyNoInteractions(statements, accounts, rooms);
    }

    @Test
    void closedRoomPublishesItsRealEndAndSeparateClosedSignal() {
        LocalDateTime endsAt = LocalDateTime.of(2026, 10, 10, 12, 0);
        ExamRoom room = room(20L, ExamRoomStatus.CLOSED);
        room.setEndsAt(endsAt);
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.create(service.effectiveRoomDeadline(20L, endsAt.plusMinutes(30)))
                .expectNext(endsAt)
                .verifyComplete();
        StepVerifier.create(service.roomClosed(20L))
                .expectNext(true)
                .verifyComplete();
    }

    @Test
    void createsRoomOwnedByAuthenticatedTeacher() {
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(new Statement()));
        when(accounts.findById(9L)).thenReturn(Mono.just(account(9L)));
        when(rooms.save(any(ExamRoom.class))).thenAnswer(invocation -> {
            ExamRoom room = invocation.getArgument(0);
            room.setId(20L);
            return Mono.just(room);
        });

        StepVerifier.create(service.create(new ExamRoomRequest(5L, start, start.plusHours(2), 90), 9L))
                .assertNext(response -> {
                    assertThat(response.id()).isEqualTo(20L);
                    assertThat(response.teacherAccountId()).isEqualTo(9L);
                    assertThat(response.status()).isEqualTo(ExamRoomStatus.DRAFT);
                }).verifyComplete();
    }

    private Statement statementOfClass(Long classId) {
        Statement statement = new Statement();
        statement.setId(5L);
        statement.setClassId(classId);
        // `create` assembles the class and account lookups before the statement rules run.
        when(classes.findByIdAndDeletedAtIsNull(3L)).thenReturn(Mono.just(new ao.creativemode.kixi.academic.model.Class()));
        when(accounts.findById(9L)).thenReturn(Mono.just(account(9L)));
        return statement;
    }

    @Test
    void aTeacherCannotUseAStatementWithoutAClassInARoom() {
        Statement paper = statementOfClass(null);
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(paper));

        StepVerifier.create(service.create(new ExamRoomRequest(5L, 3L, start, start.plusHours(2), 90), 9L, false))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.FORBIDDEN
                        && api.getMessage().contains("assigned class"))
                .verify();
        verify(rooms, never()).save(any(ExamRoom.class));
    }

    @Test
    void anAdministratorMayUseAStatementWithoutAClass() {
        Statement paper = statementOfClass(null);
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(paper));
        when(rooms.save(any(ExamRoom.class))).thenAnswer(invocation -> Mono.just(invocation.getArgument(0, ExamRoom.class)));

        StepVerifier.create(service.create(new ExamRoomRequest(5L, 3L, start, start.plusHours(2), 90), 9L, true))
                .expectNextCount(1)
                .verifyComplete();
    }

    @Test
    void theRoomClassMustBeTheStatementClass() {
        Statement paper = statementOfClass(4L);
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(paper));

        StepVerifier.create(service.create(new ExamRoomRequest(5L, 3L, start, start.plusHours(2), 90), 9L, false))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.FORBIDDEN
                        && api.getMessage().contains("must match the statement class"))
                .verify();
        verify(rooms, never()).save(any(ExamRoom.class));
    }

    @Test
    void aTeacherWhoDoesNotTeachTheStatementClassAndSubjectCannotCreateTheRoom() {
        var writeAccess = mock(ao.creativemode.kixi.exams.service.StatementWriteAccessService.class);
        var guarded = new ExamRoomService(rooms, participants, simulations, accounts, statements, classes, enrollments,
                writeAccess, null, null, questions, options, Clock.systemDefaultZone(), deadlineService);
        Statement paper = statementOfClass(3L);
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(paper));
        when(writeAccess.requireCanWrite(5L, 9L, false))
                .thenReturn(Mono.error(ApiException.forbidden("Teacher is not assigned to this class and subject")));

        StepVerifier.create(guarded.create(new ExamRoomRequest(5L, 3L, start, start.plusHours(2), 90), 9L, false))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.FORBIDDEN
                        && api.getMessage().contains("not assigned to this class and subject"))
                .verify();
        verify(rooms, never()).save(any(ExamRoom.class));
    }

    @Test
    void nonParticipantIsForbiddenAndCannotCreateSimulation() {
        ExamRoom room = room(20L, ExamRoomStatus.OPEN);
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.empty());

        StepVerifier.create(service.join(20L, 42L))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.FORBIDDEN)
                .verify();
        verifyNoInteractions(simulations);
    }

    @Test
    void invitedStudentGetsOneSimulationWithRoomConditions() {
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        ExamRoomParticipant participant = participant(20L, 42L);
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        when(simulations.save(any(Simulation.class))).thenAnswer(invocation -> {
            Simulation simulation = invocation.getArgument(0);
            simulation.setId(80L);
            return Mono.just(simulation);
        });
        when(simulations.insertExamRoomSimulation(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            Simulation simulation = new Simulation();
            simulation.setId(80L);
            return Mono.just(simulation);
        });
        when(simulations.findByExamRoomIdAndAccountIdAndDeletedAtIsNull(20L, 42L)).thenReturn(Mono.empty());
        when(participants.save(any(ExamRoomParticipant.class))).thenAnswer(invocation ->
                Mono.just(invocation.getArgument(0)));

        StepVerifier.create(service.join(20L, 42L))
                .assertNext(response -> assertThat(response.simulationId()).isEqualTo(80L))
                .verifyComplete();
        ArgumentCaptor<LocalDateTime> startedAt = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(simulations).insertExamRoomSimulation(eq(42L), eq(5L), eq(20L), eq(90), startedAt.capture());
        assertThat(startedAt.getValue()).isNotNull();
    }

    @Test
    void joiningInOpenOnlyRecordsPresenceAndDoesNotExposeSimulation() {
        ExamRoomParticipant participant = participant(20L, 42L);
        participant.setSimulationId(80L);
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.OPEN)));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));

        StepVerifier.create(service.join(20L, 42L))
                .expectNextMatches(response -> response.simulationId() == null)
                .verifyComplete();
        verifyNoInteractions(simulations);
    }

    @Test
    void joiningWithoutAnActiveLinkToTheRoomClassIsForbidden() {
        ExamRoomParticipant participant = participant(20L, 42L);
        ExamRoom room = room(20L, ExamRoomStatus.OPEN);
        room.setClassId(3L);
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        when(enrollments.findAllByClassIdAndDeletedAtIsNull(3L)).thenReturn(Flux.just(
                new ao.creativemode.kixi.institutions.model.Enrollment(99L, 3L, 1L)));

        StepVerifier.create(service.join(20L, 42L))
                .expectErrorSatisfies(error -> assertThat(((ApiException) error).getStatus())
                        .isEqualTo(HttpStatus.FORBIDDEN))
                .verify();
    }

    @Test
    void joiningWithAnActiveLinkToTheRoomClassSucceeds() {
        ExamRoomParticipant participant = participant(20L, 42L);
        ExamRoom room = room(20L, ExamRoomStatus.OPEN);
        room.setClassId(3L);
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        when(enrollments.findAllByClassIdAndDeletedAtIsNull(3L)).thenReturn(Flux.just(
                new ao.creativemode.kixi.institutions.model.Enrollment(42L, 3L, 1L)));

        StepVerifier.create(service.join(20L, 42L)).expectNextCount(1).verifyComplete();
    }

    @Test
    void invitationsCarryTheRoomStateWindowAndServerTime() {
        ExamRoomParticipant running = participant(20L, 42L);
        running.setSimulationId(80L);
        ExamRoomParticipant waiting = participant(21L, 42L);
        when(participants.findByAccountIdOrderByCreatedAtDesc(42L)).thenReturn(Flux.just(running, waiting));
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.RUNNING)));
        when(rooms.findById(21L)).thenReturn(Mono.just(room(21L, ExamRoomStatus.DRAFT)));
        Statement statement = new Statement("P1", "Redes 12B");
        statement.setId(5L);
        when(statements.findByIdAndDeletedAtIsNull(5L)).thenReturn(Mono.just(statement));
        when(simulations.findById(80L)).thenReturn(Mono.just(simulation(80L)));

        StepVerifier.create(service.mineAsStudent(42L))
                .assertNext(first -> {
                    assertThat(first.roomId()).isEqualTo(20L);
                    assertThat(first.status()).isEqualTo(ExamRoomStatus.RUNNING);
                    assertThat(first.statementTitle()).isEqualTo("Redes 12B");
                    assertThat(first.simulationStatus()).isEqualTo("IN_PROGRESS");
                    assertThat(first.serverTime()).isNotNull();
                })
                .assertNext(second -> {
                    assertThat(second.status()).isEqualTo(ExamRoomStatus.DRAFT);
                    assertThat(second.simulationId()).isNull();
                    assertThat(second.simulationStatus()).isNull();
                })
                .verifyComplete();
    }

    @Test
    void studentViewIncludesOptionsWithoutTheAnswerKey() {
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.RUNNING)));
        ExamRoomParticipant participant = participant(20L, 42L);
        participant.setSimulationId(80L);
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        when(simulations.findById(80L)).thenReturn(Mono.just(simulation(80L)));
        when(deadlineService.acceptsAnswers(any(Simulation.class), any(LocalDateTime.class))).thenReturn(Mono.just(true));
        Question question = new Question();
        question.setId(12L);
        question.setStatementId(5L);
        question.setText("2 + 2?");
        when(questions.findAllByStatementIdOrderedByOrderIndex(5L)).thenReturn(Flux.just(question));
        QuestionOption option = new QuestionOption();
        option.setId(99L);
        option.setQuestionId(12L);
        option.setIsCorrect(true);
        option.setOptionText("4");
        when(options.findAllByQuestionIdOrderedByOrderIndex(12L)).thenReturn(Flux.just(option));

        StepVerifier.create(service.studentView(20L, 42L))
                .assertNext(view -> assertThat(view.questions().get(0).options().get(0).isCorrect()).isNull())
                .verifyComplete();
    }

    @Test
    void studentViewRejectsExpiredIndividualSimulationDeadline() {
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.RUNNING)));
        ExamRoomParticipant participant = participant(20L, 42L);
        participant.setSimulationId(80L);
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        Simulation inProgress = simulation(80L);
        inProgress.setStatus(SimulationStatus.IN_PROGRESS);
        when(simulations.findById(80L)).thenReturn(Mono.just(inProgress));
        when(deadlineService.acceptsAnswers(any(Simulation.class), any(LocalDateTime.class))).thenReturn(Mono.just(false));

        StepVerifier.create(service.studentView(20L, 42L))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.CONFLICT)
                .verify();
        verifyNoInteractions(questions, options);
    }

    @Test
    void studentViewRejectsTerminalSimulation() {
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.RUNNING)));
        ExamRoomParticipant participant = participant(20L, 42L);
        participant.setSimulationId(80L);
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        Simulation finished = simulation(80L);
        finished.setStatus(SimulationStatus.FINISHED);
        when(simulations.findById(80L)).thenReturn(Mono.just(finished));

        StepVerifier.create(service.studentView(20L, 42L))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.CONFLICT)
                .verify();
        verifyNoInteractions(questions, options);
    }

    @Test
    void studentViewPreservesQuestionAndOptionOrder() {
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.RUNNING)));
        ExamRoomParticipant participant = participant(20L, 42L);
        participant.setSimulationId(80L);
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant));
        when(simulations.findById(80L)).thenReturn(Mono.just(simulation(80L)));
        when(deadlineService.acceptsAnswers(any(Simulation.class), any(LocalDateTime.class))).thenReturn(Mono.just(true));
        Question first = question(12L, 2);
        Question second = question(11L, 1);
        when(questions.findAllByStatementIdOrderedByOrderIndex(5L)).thenReturn(Flux.just(second, first));
        when(options.findAllByQuestionIdOrderedByOrderIndex(12L)).thenReturn(Flux.just(option(101L, 12L, 1), option(102L, 12L, 2)));
        when(options.findAllByQuestionIdOrderedByOrderIndex(11L)).thenReturn(Flux.just(option(201L, 11L, 1)));

        StepVerifier.create(service.studentView(20L, 42L))
                .assertNext(view -> {
                    assertThat(view.questions()).extracting(q -> q.id()).containsExactly(11L, 12L);
                    assertThat(view.questions().get(1).options()).extracting(o -> o.id()).containsExactly(101L, 102L);
                }).verifyComplete();
    }

    @Test
    void automaticCloseAllowsProgressForLongerThanTheInactivityLimit() {
        SimulationSubmissionService submission = mock(SimulationSubmissionService.class);
        ExamRoomService closingService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, Clock.systemUTC(), submission);
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        LocalDateTime now = LocalDateTime.now().plusDays(1);
        Simulation first = simulation(81L);
        Simulation second = simulation(82L);
        Simulation third = simulation(83L);
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        when(simulations.lockByExamRoomId(20L)).thenReturn(Flux.just(first, second, third));
        when(simulations.findPendingRoomSimulationIds(20L, 0L)).thenReturn(Flux.just(81L, 82L, 83L));
        when(simulations.findPendingRoomSimulationIds(20L, 83L)).thenReturn(Flux.empty());
        when(submission.submit(anyLong(), isNull(), eq(true)))
                .thenReturn(Mono.defer(() -> Mono.delay(Duration.ofMinutes(4)).thenReturn(first)));
        when(rooms.transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.withVirtualTime(() -> closingService.closeIfExpired(20L, now))
                .thenAwait(Duration.ofMinutes(12)).expectNextCount(1).verifyComplete();
        verify(submission, times(3)).submit(anyLong(), isNull(), eq(true));
        verify(rooms).transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED);
    }

    @Test
    void closingRoomSubmitsEveryInProgressSimulationBeforeChangingRoomState() {
        SimulationSubmissionService submission = mock(SimulationSubmissionService.class);
        ExamRoomService closingService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, Clock.systemUTC(), submission);
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        Simulation first = new Simulation();
        first.setId(81L);
        first.setStatus(ao.creativemode.kixi.simulations.model.SimulationStatus.IN_PROGRESS);
        Simulation second = new Simulation();
        second.setId(82L);
        second.setStatus(ao.creativemode.kixi.simulations.model.SimulationStatus.IN_PROGRESS);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        when(simulations.lockByExamRoomId(20L)).thenReturn(Flux.just(first, second));
        when(simulations.findPendingRoomSimulationIds(20L, 0L)).thenReturn(Flux.just(81L, 82L));
        when(simulations.findPendingRoomSimulationIds(20L, 82L)).thenReturn(Flux.empty());
        when(submission.submit(anyLong(), isNull(), eq(true))).thenReturn(Mono.just(first));
        when(rooms.transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.create(closingService.transition(20L, 7L, false, ExamRoomStatus.CLOSED))
                .expectNextCount(1).verifyComplete();
        InOrder order = inOrder(submission, rooms);
        order.verify(submission).submit(81L, null, true);
        order.verify(submission).submit(82L, null, true);
        order.verify(rooms).transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED);
    }

    @Test
    void closingRoomDoesNotResubmitFinishedSimulations() {
        SimulationSubmissionService submission = mock(SimulationSubmissionService.class);
        ExamRoomService closingService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, Clock.systemUTC(), submission);
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        Simulation inProgress = simulation(81L);
        Simulation finished = simulation(82L);
        finished.setStatus(SimulationStatus.FINISHED);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        when(simulations.lockByExamRoomId(20L)).thenReturn(Flux.just(inProgress, finished));
        when(simulations.findPendingRoomSimulationIds(20L, 0L)).thenReturn(Flux.just(81L));
        when(simulations.findPendingRoomSimulationIds(20L, 81L)).thenReturn(Flux.empty());
        when(submission.submit(81L, null, true)).thenReturn(Mono.just(inProgress));
        when(rooms.transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.create(closingService.transition(20L, 7L, false, ExamRoomStatus.CLOSED))
                .expectNextCount(1).verifyComplete();
        verify(submission).submit(81L, null, true);
        verify(submission, never()).submit(82L, null, true);
        verify(rooms).transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED);
    }

    @Test
    void closingRoomDoesNotTransitionWhenAutomaticSubmissionFails() {
        SimulationSubmissionService submission = mock(SimulationSubmissionService.class);
        ExamRoomService closingService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, Clock.systemUTC(), submission);
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        Simulation inProgress = simulation(81L);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        when(simulations.lockByExamRoomId(20L)).thenReturn(Flux.just(inProgress));
        when(simulations.findPendingRoomSimulationIds(20L, 0L)).thenReturn(Flux.just(81L));
        when(submission.submit(81L, null, true)).thenReturn(Mono.error(new IllegalStateException("submission failed")));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.create(closingService.transition(20L, 7L, false, ExamRoomStatus.CLOSED))
                .expectErrorMessage("submission failed").verify();
        verify(rooms, never()).transition(anyLong(), any(), eq(ExamRoomStatus.CLOSED));
    }

    @Test
    void classInvitationValidatesAllStudentsBeforeWritingAnyParticipant() {
        AccountRoleRepository accountRoles = mock(AccountRoleRepository.class);
        RoleRepository roles = mock(RoleRepository.class);
        ExamRoomService scopedService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, accountRoles, roles, questions, options);
        ExamRoom room = room(20L, ExamRoomStatus.DRAFT);
        room.setClassId(3L);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(classes.findByIdAndDeletedAtIsNull(3L)).thenReturn(Mono.just(new ao.creativemode.kixi.academic.model.Class()));
        when(enrollments.findAllByClassIdAndDeletedAtIsNull(3L)).thenReturn(Flux.just(
                new ao.creativemode.kixi.institutions.model.Enrollment(41L, 3L, 1L),
                new ao.creativemode.kixi.institutions.model.Enrollment(42L, 3L, 1L)));
        when(accounts.findById(anyLong())).thenAnswer(invocation -> Mono.just(account(invocation.getArgument(0))));
        ao.creativemode.kixi.identity.model.Role studentRole = new ao.creativemode.kixi.identity.model.Role();
        studentRole.setId(9L);
        when(roles.findByNameAndDeletedAtIsNull("STUDENT")).thenReturn(Mono.just(studentRole));
        when(accountRoles.existsByAccountIdAndRoleIdAndDeletedAtIsNull(anyLong(), anyLong()))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0, Long.class).equals(41L)));
        StepVerifier.create(scopedService.addParticipant(20L, new ExamRoomParticipantRequest(null, 3L), 7L, false))
                .expectError(ApiException.class).verify();
        verify(participants, never()).save(any(ExamRoomParticipant.class));
    }

    @Test
    void joiningInOpenBeforeStartsAtRecordsPresence() {
        ExamRoom room = room(20L, ExamRoomStatus.OPEN);
        room.setStartsAt(LocalDateTime.now().plusMinutes(5));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant(20L, 42L)));

        StepVerifier.create(service.join(20L, 42L))
                .expectNextMatches(response -> response.simulationId() == null).verifyComplete();
        verifyNoInteractions(simulations);
    }

    @Test
    void runningBeforeStartsAtCannotCreateSimulation() {
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        room.setStartsAt(LocalDateTime.now().plusMinutes(5));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant(20L, 42L)));

        StepVerifier.create(service.join(20L, 42L))
                .expectError(ApiException.class).verify();
        verifyNoInteractions(simulations);
    }

    @Test
    void closedRoomCannotBeJoined() {
        when(rooms.findById(20L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.CLOSED)));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant(20L, 42L)));

        StepVerifier.create(service.join(20L, 42L))
                .expectError(ApiException.class).verify();
        verifyNoInteractions(simulations);
    }

    @Test
    void rejectsJoiningAtOrAfterTheRoomEnd() {
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        room.setEndsAt(LocalDateTime.now().minusSeconds(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant(20L, 42L)));

        StepVerifier.create(service.join(20L, 42L))
                .expectError(ApiException.class).verify();
        verifyNoInteractions(simulations);
    }

    @Test
    void usesInclusiveStartAndExclusiveEndForBothRoomPhases() {
        LocalDateTime starts = LocalDateTime.of(2026, 10, 10, 12, 0);
        LocalDateTime ends = starts.plusHours(1);
        Clock atStart = Clock.fixed(starts.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        ExamRoomService boundaryService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, atStart);
        ExamRoom running = room(20L, ExamRoomStatus.RUNNING);
        running.setStartsAt(starts);
        running.setEndsAt(ends);
        when(rooms.findById(20L)).thenReturn(Mono.just(running));
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(participant(20L, 42L)));
        when(simulations.findByExamRoomIdAndAccountIdAndDeletedAtIsNull(20L, 42L)).thenReturn(Mono.empty());
        when(simulations.insertExamRoomSimulation(any(), any(), any(), any(), any())).thenReturn(Mono.just(simulation(80L)));
        when(participants.save(any())).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        StepVerifier.create(boundaryService.join(20L, 42L)).expectNextCount(1).verifyComplete();

        Clock atEnd = Clock.fixed(ends.toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        ExamRoomService endedService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, atEnd);
        StepVerifier.create(endedService.join(20L, 42L)).expectError(ApiException.class).verify();

        ExamRoom open = room(20L, ExamRoomStatus.OPEN);
        open.setStartsAt(starts);
        open.setEndsAt(ends);
        when(rooms.findById(20L)).thenReturn(Mono.just(open));
        ExamRoomService openService = new ExamRoomService(rooms, participants, simulations, accounts, statements,
                classes, enrollments, null, null, null, questions, options, atEnd);
        StepVerifier.create(openService.join(20L, 42L)).expectError(ApiException.class).verify();
    }

    @Test
    void transitionUsesTheSameInclusiveStartExclusiveEndWindow() {
        LocalDateTime starts = LocalDateTime.of(2026, 10, 10, 12, 0);
        LocalDateTime ends = starts.plusHours(1);
        ExamRoom draft = room(20L, ExamRoomStatus.DRAFT);
        draft.setStartsAt(starts);
        draft.setEndsAt(ends);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(draft));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(draft));

        ExamRoomService atEnd = boundaryService(ends);
        StepVerifier.create(atEnd.transition(20L, 7L, false, ExamRoomStatus.OPEN))
                .expectError(ApiException.class).verify();

        ExamRoom open = room(20L, ExamRoomStatus.OPEN);
        open.setStartsAt(starts);
        open.setEndsAt(ends);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(open));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(open));
        when(rooms.transition(20L, ExamRoomStatus.OPEN, ExamRoomStatus.RUNNING)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(open));
        when(rooms.existsOpenOrRunningByStatementId(5L)).thenReturn(Mono.just(false));

        StepVerifier.create(boundaryService(starts).transition(20L, 7L, false, ExamRoomStatus.RUNNING))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(atEnd.transition(20L, 7L, false, ExamRoomStatus.RUNNING))
                .expectError(ApiException.class).verify();
    }

    @Test
    void answerWindowIsInclusiveAtStartAndExclusiveAtEnd() {
        LocalDateTime starts = LocalDateTime.of(2026, 10, 10, 12, 0);
        LocalDateTime ends = starts.plusHours(1);
        ExamRoom running = room(20L, ExamRoomStatus.RUNNING);
        running.setStartsAt(starts);
        running.setEndsAt(ends);
        when(rooms.findById(20L)).thenReturn(Mono.just(running));

        StepVerifier.create(boundaryService(starts).acceptsSimulationAnswers(20L, starts))
                .expectNext(true).verifyComplete();
        StepVerifier.create(boundaryService(ends).acceptsSimulationAnswers(20L, ends))
                .expectNext(false).verifyComplete();

        ExamRoomParticipant joined = participant(20L, 42L);
        joined.setSimulationId(80L);
        when(participants.findByExamRoomIdAndAccountId(20L, 42L)).thenReturn(Mono.just(joined));
        when(simulations.findById(80L)).thenReturn(Mono.just(simulation(80L)));
        when(deadlineService.acceptsAnswers(any(Simulation.class), any(LocalDateTime.class))).thenReturn(Mono.just(true));
        when(questions.findAllByStatementIdOrderedByOrderIndex(5L)).thenReturn(Flux.empty());
        StepVerifier.create(boundaryService(starts).studentView(20L, 42L))
                .expectNextCount(1).verifyComplete();
        StepVerifier.create(boundaryService(ends).studentView(20L, 42L))
                .expectError(ApiException.class).verify();
    }

    @Test
    void simulationsShareTheStatementLockInsteadOfQueuingBehindEachOther() {
        when(statements.lockForShare(5L)).thenReturn(Mono.just(new Statement()));

        StepVerifier.create(service.lockStatementForSimulation(5L)).verifyComplete();

        verify(statements).lockForShare(5L);
        verify(statements, never()).lockForUpdate(anyLong());
    }

    @Test
    void openingARoomStillTakesTheStatementLockExclusively() {
        ExamRoom draft = room(20L, ExamRoomStatus.DRAFT);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(draft));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(draft));
        when(statements.lockForUpdate(5L)).thenReturn(Mono.just(new Statement()));
        when(rooms.transition(20L, ExamRoomStatus.DRAFT, ExamRoomStatus.OPEN)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(draft));

        StepVerifier.create(service.transition(20L, 7L, false, ExamRoomStatus.OPEN))
                .expectNextCount(1).verifyComplete();

        verify(statements).lockForUpdate(5L);
        verify(statements, never()).lockForShare(anyLong());
    }

    private ExamRoomService boundaryService(LocalDateTime now) {
        return new ExamRoomService(rooms, participants, simulations, accounts, statements, classes, enrollments,
                null, null, null, questions, options,
                Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC), deadlineService);
    }

    @Test
    void teacherCannotManageAnotherTeachersRoom() {
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.empty());

        StepVerifier.create(service.transition(20L, 7L, false, ExamRoomStatus.OPEN))
                .expectErrorMatches(error -> error instanceof ApiException api
                        && api.getStatus() == HttpStatus.FORBIDDEN)
                .verify();
        verify(rooms, never()).transition(any(), any(), any());
    }

    @Test
    void closingLocksRoomThenItsSimulationsBeforeTransitioning() {
        ExamRoom room = room(20L, ExamRoomStatus.RUNNING);
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room));
        when(rooms.lockForUpdate(20L)).thenReturn(Mono.just(room));
        when(simulations.lockByExamRoomId(20L)).thenReturn(Flux.just(new Simulation()));
        when(rooms.transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED)).thenReturn(Mono.just(1));
        when(rooms.findById(20L)).thenReturn(Mono.just(room));

        StepVerifier.create(service.transition(20L, 7L, false, ExamRoomStatus.CLOSED))
                .expectNextCount(1).verifyComplete();

        InOrder order = inOrder(rooms, simulations);
        order.verify(rooms).lockForUpdate(20L);
        order.verify(simulations).lockByExamRoomId(20L);
        order.verify(rooms).transition(20L, ExamRoomStatus.RUNNING, ExamRoomStatus.CLOSED);
    }

    @Test
    void addsEveryActiveStudentFromAClass() {
        when(rooms.findByIdAndTeacherAccountId(20L, 7L)).thenReturn(Mono.just(room(20L, ExamRoomStatus.DRAFT)));
        ao.creativemode.kixi.academic.model.Class klass = new ao.creativemode.kixi.academic.model.Class();
        klass.setId(3L);
        when(classes.findByIdAndDeletedAtIsNull(3L)).thenReturn(Mono.just(klass));
        when(enrollments.findAllByClassIdAndDeletedAtIsNull(3L)).thenReturn(Flux.just(
                new ao.creativemode.kixi.institutions.model.Enrollment(41L, 3L, 1L),
                new ao.creativemode.kixi.institutions.model.Enrollment(42L, 3L, 1L)));
        when(participants.findByExamRoomIdAndAccountId(any(), any())).thenReturn(Mono.empty());
        when(participants.save(any(ExamRoomParticipant.class))).thenAnswer(invocation ->
                Mono.just(invocation.getArgument(0)));

        StepVerifier.create(service.addParticipant(20L, new ExamRoomParticipantRequest(null, 3L), 7L, false))
                .expectNextCount(1).verifyComplete();
        verify(participants, times(2)).save(any(ExamRoomParticipant.class));
    }

    private static Account account(Long id) {
        Account account = new Account();
        account.setId(id);
        return account;
    }

    private static Question question(Long id, int orderIndex) {
        Question question = new Question();
        question.setId(id);
        question.setStatementId(5L);
        question.setOrderIndex(orderIndex);
        return question;
    }

    private static QuestionOption option(Long id, Long questionId, int orderIndex) {
        QuestionOption option = new QuestionOption();
        option.setId(id);
        option.setQuestionId(questionId);
        option.setOrderIndex(orderIndex);
        return option;
    }

    private static ExamRoom room(Long id, ExamRoomStatus status) {
        ExamRoom room = new ExamRoom();
        room.setId(id);
        room.setStatementId(5L);
        room.setTeacherAccountId(7L);
        room.setStartsAt(LocalDateTime.of(2026, 10, 10, 10, 0));
        room.setEndsAt(LocalDateTime.now().plusMinutes(90));
        room.setDurationMinutes(90);
        room.setStatus(status);
        return room;
    }

    private static ExamRoomParticipant participant(Long roomId, Long accountId) {
        ExamRoomParticipant participant = new ExamRoomParticipant();
        participant.setExamRoomId(roomId);
        participant.setAccountId(accountId);
        return participant;
    }

    private static Simulation simulation(Long id) {
        Simulation simulation = new Simulation();
        simulation.setId(id);
        simulation.setDeletedAt(null);
        simulation.setStatus(SimulationStatus.IN_PROGRESS);
        simulation.setStartedAt(LocalDateTime.now().minusMinutes(1));
        simulation.setStatementId(5L);
        simulation.setAccountId(42L);
        simulation.setExamRoomId(20L);
        simulation.setExamRoomDurationMinutes(90);
        return simulation;
    }

    @Test
    void ownedRoomsNarrowToOneSchoolOnlyWhenAskedTo() {
        ExamRoom inSchool = room(21L, ExamRoomStatus.OPEN);
        ExamRoom any = room(22L, ExamRoomStatus.OPEN);
        when(rooms.findByTeacherAccountIdAndInstitutionId(7L, 3L)).thenReturn(Flux.just(inSchool));
        when(rooms.findByTeacherAccountIdOrderByCreatedAtDesc(7L)).thenReturn(Flux.just(inSchool, any));

        StepVerifier.create(service.findMine(7L, 3L).map(room -> room.id()))
                .expectNext(21L)
                .verifyComplete();
        StepVerifier.create(service.findMine(7L, null).map(room -> room.id()))
                .expectNext(21L, 22L)
                .verifyComplete();
        verify(rooms, never()).findByTeacherAccountIdAndInstitutionId(7L, null);
    }
}
