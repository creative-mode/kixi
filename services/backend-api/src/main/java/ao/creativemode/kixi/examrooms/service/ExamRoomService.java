package ao.creativemode.kixi.examrooms.service;

import java.time.LocalDateTime;
import java.time.Clock;
import java.time.Duration;
import java.util.List;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.annotation.Transactional;

import ao.creativemode.kixi.academic.repository.ClassRepository;
import ao.creativemode.kixi.examrooms.dto.ExamRoomInvitationResponse;
import ao.creativemode.kixi.examrooms.dto.ExamRoomParticipantRequest;
import ao.creativemode.kixi.examrooms.dto.ExamRoomParticipantResponse;
import ao.creativemode.kixi.examrooms.dto.ExamRoomRequest;
import ao.creativemode.kixi.examrooms.dto.ExamRoomResponse;
import ao.creativemode.kixi.examrooms.dto.ExamRoomStudentResponse;
import ao.creativemode.kixi.examrooms.dto.ExamRoomQuestionResponse;
import ao.creativemode.kixi.examrooms.model.ExamRoom;
import ao.creativemode.kixi.examrooms.model.ExamRoomParticipant;
import ao.creativemode.kixi.examrooms.model.ExamRoomStatus;
import ao.creativemode.kixi.examrooms.model.ExamRoomPhase;
import ao.creativemode.kixi.examrooms.repository.ExamRoomParticipantRepository;
import ao.creativemode.kixi.examrooms.repository.ExamRoomRepository;
import ao.creativemode.kixi.exams.repository.StatementRepository;
import ao.creativemode.kixi.exams.model.Statement;
import ao.creativemode.kixi.exams.repository.QuestionRepository;
import ao.creativemode.kixi.exams.repository.QuestionOptionRepository;
import ao.creativemode.kixi.exams.dto.questionoption.QuestionOptionResponse;
import ao.creativemode.kixi.exams.service.StatementWriteAccessService;
import ao.creativemode.kixi.identity.repository.AccountRepository;
import ao.creativemode.kixi.identity.repository.AccountRoleRepository;
import ao.creativemode.kixi.identity.repository.RoleRepository;
import ao.creativemode.kixi.institutions.repository.EnrollmentRepository;
import ao.creativemode.kixi.shared.exception.ApiException;
import ao.creativemode.kixi.shared.service.ExamRoomAccess;
import ao.creativemode.kixi.simulations.model.Simulation;
import ao.creativemode.kixi.simulations.model.SimulationStatus;
import ao.creativemode.kixi.simulations.repository.SimulationRepository;
import ao.creativemode.kixi.simulations.service.SimulationSubmissionService;
import ao.creativemode.kixi.simulations.service.SimulationDeadlineService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class ExamRoomService implements ExamRoomAccess {
    private static final Duration EXPIRATION_STEP_TIMEOUT = Duration.ofMinutes(5);
    private final ExamRoomRepository rooms;
    private final ExamRoomParticipantRepository participants;
    private final SimulationRepository simulations;
    private final AccountRepository accounts;
    private final StatementRepository statements;
    private final ClassRepository classes;
    private final EnrollmentRepository enrollments;
    private final StatementWriteAccessService statementWriteAccess;
    private final AccountRoleRepository accountRoles;
    private final RoleRepository roles;
    private final QuestionRepository questions;
    private final QuestionOptionRepository options;
    private final Clock clock;
    private final SimulationSubmissionService submissionService;
    private final SimulationDeadlineService simulationDeadlineService;

    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments, StatementWriteAccessService statementWriteAccess,
            AccountRoleRepository accountRoles, RoleRepository roles, QuestionRepository questions,
            QuestionOptionRepository options) {
        this(rooms, participants, simulations, accounts, statements, classes, enrollments, statementWriteAccess,
                accountRoles, roles, questions, options, Clock.systemDefaultZone(), (SimulationSubmissionService) null);
    }

    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments, StatementWriteAccessService statementWriteAccess,
            AccountRoleRepository accountRoles, RoleRepository roles, QuestionRepository questions,
            QuestionOptionRepository options, Clock clock, @Lazy SimulationSubmissionService submissionService) {
        this(rooms, participants, simulations, accounts, statements, classes, enrollments, statementWriteAccess,
                accountRoles, roles, questions, options, clock, null, submissionService);
    }

    @Autowired
    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments, StatementWriteAccessService statementWriteAccess,
            AccountRoleRepository accountRoles, RoleRepository roles, QuestionRepository questions,
            QuestionOptionRepository options, Clock clock, SimulationDeadlineService simulationDeadlineService,
            @Lazy SimulationSubmissionService submissionService) {
        this.rooms = rooms;
        this.participants = participants;
        this.simulations = simulations;
        this.accounts = accounts;
        this.statements = statements;
        this.classes = classes;
        this.enrollments = enrollments;
        this.statementWriteAccess = statementWriteAccess;
        this.accountRoles = accountRoles;
        this.roles = roles;
        this.questions = questions;
        this.options = options;
        this.clock = clock;
        this.submissionService = submissionService;
        this.simulationDeadlineService = simulationDeadlineService;
    }

    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments, StatementWriteAccessService statementWriteAccess,
            AccountRoleRepository accountRoles, RoleRepository roles, QuestionRepository questions,
            QuestionOptionRepository options, Clock clock) {
        this(rooms, participants, simulations, accounts, statements, classes, enrollments, statementWriteAccess,
                accountRoles, roles, questions, options, clock, null, null);
    }

    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments, StatementWriteAccessService statementWriteAccess,
            AccountRoleRepository accountRoles, RoleRepository roles, QuestionRepository questions,
            QuestionOptionRepository options, Clock clock, SimulationDeadlineService simulationDeadlineService) {
        this(rooms, participants, simulations, accounts, statements, classes, enrollments, statementWriteAccess,
                accountRoles, roles, questions, options, clock, simulationDeadlineService, null);
    }

    public ExamRoomService(ExamRoomRepository rooms, ExamRoomParticipantRepository participants,
            SimulationRepository simulations, AccountRepository accounts, StatementRepository statements,
            ClassRepository classes, EnrollmentRepository enrollments) {
        this(rooms, participants, simulations, accounts, statements, classes, enrollments,
                null, null, null, null, null, Clock.systemDefaultZone(), null, null);
    }

    public Mono<ExamRoomResponse> create(ExamRoomRequest data, Long teacherAccountId) {
        return create(data, teacherAccountId, false);
    }

    public Mono<ExamRoomResponse> create(ExamRoomRequest data, Long teacherAccountId, boolean admin) {
        if (!data.endsAt().isAfter(data.startsAt())) {
            return Mono.error(ApiException.badRequest("The exam room end must be after its start"));
        }
        return statements.findByIdAndDeletedAtIsNull(data.statementId())
                 .switchIfEmpty(Mono.error(ApiException.notFound("Statement not found")))
                .flatMap(statement -> {
                    if (!admin && statement.getClassId() == null && data.classId() != null) {
                        return Mono.error(ApiException.forbidden("A teacher may only create a room for an assigned class"));
                    }
                    if (statement.getClassId() != null
                            && (data.classId() == null || !data.classId().equals(statement.getClassId()))) {
                        return Mono.error(ApiException.forbidden("The room class must match the statement class"));
                    }
                    return statementWriteAccess == null
                            ? Mono.just(statement)
                            : statementWriteAccess.requireCanWrite(data.statementId(), teacherAccountId, admin)
                                .thenReturn(statement);
                })
                .then(data.classId() == null ? Mono.empty()
                        : classes.findByIdAndDeletedAtIsNull(data.classId())
                            .switchIfEmpty(Mono.error(ApiException.notFound("Class not found"))))
                .then(accounts.findById(teacherAccountId)
                        .switchIfEmpty(Mono.error(ApiException.notFound("Account not found"))))
                .then(Mono.defer(() -> {
                     ExamRoom room = new ExamRoom();
                     room.setStatementId(data.statementId());
                     room.setClassId(data.classId());
                    room.setTeacherAccountId(teacherAccountId);
                    room.setStartsAt(data.startsAt());
                    room.setEndsAt(data.endsAt());
                    room.setDurationMinutes(data.durationMinutes());
                    return rooms.save(room);
        })).map(this::toResponse);
    }

    public Flux<ExamRoomResponse> findMine(Long teacherAccountId) {
        return rooms.findByTeacherAccountIdOrderByCreatedAtDesc(teacherAccountId).map(this::toResponse);
    }

    /** Every room, optionally narrowed to one school: the integration account owns none, so it reads them all (#600). */
    public Flux<ExamRoomResponse> findAllRooms(Long institutionId) {
        Flux<ExamRoom> all = institutionId == null ? rooms.findAllByOrderByCreatedAtDesc() : rooms.findAllByInstitutionId(institutionId);
        return all.map(this::toResponse);
    }

    /** The same list narrowed to one school; without a school it is the whole list. */
    public Flux<ExamRoomResponse> findMine(Long teacherAccountId, Long institutionId) {
        if (institutionId == null) {
            return findMine(teacherAccountId);
        }
        return rooms.findByTeacherAccountIdAndInstitutionId(teacherAccountId, institutionId)
                .map(this::toResponse);
    }

    /**
     * The student's invitations, newest first, with the room's state and window and
     * the server time, so the student page can show "abre em", "a decorrer" or
     * "terminou" without a request per room.
     */
    public Flux<ExamRoomInvitationResponse> mineAsStudent(Long accountId) {
        LocalDateTime now = LocalDateTime.now(clock);
        return participants.findByAccountIdOrderByCreatedAtDesc(accountId)
                .concatMap(participant -> rooms.findById(participant.getExamRoomId())
                        .flatMap(room -> Mono.zip(
                                        statements.findByIdAndDeletedAtIsNull(room.getStatementId())
                                                .map(statement -> statement.getTitle() == null ? "" : statement.getTitle())
                                                .defaultIfEmpty(""),
                                        participant.getSimulationId() == null
                                                ? Mono.just("")
                                                : simulations.findById(participant.getSimulationId())
                                                        .map(simulation -> simulation.getStatus() == null
                                                                ? "" : simulation.getStatus().name())
                                                        .defaultIfEmpty(""))
                                .map(tuple -> new ExamRoomInvitationResponse(
                                        participant.getExamRoomId(),
                                        participant.getAccountId(),
                                        participant.getSimulationId(),
                                        participant.getJoinedAt(),
                                        room.getStatementId(),
                                        tuple.getT1().isEmpty() ? null : tuple.getT1(),
                                        room.getStatus(),
                                        room.getStartsAt(),
                                        room.getEndsAt(),
                                        room.getDurationMinutes(),
                                        tuple.getT2().isEmpty() ? null : tuple.getT2(),
                                        now))));
    }

    @Transactional
    public Mono<ExamRoomParticipantResponse> addParticipant(Long roomId, ExamRoomParticipantRequest request,
            Long caller, boolean admin) {
        return managedRoom(roomId, caller, admin).flatMap(room -> {
            if (request.classId() != null && room.getClassId() != null
                    && !request.classId().equals(room.getClassId())) {
                return Mono.error(ApiException.forbidden("The invitation class must match the room class"));
            }
            Mono<List<Long>> targetAccounts = request.accountId() != null
                    ? accounts.findById(request.accountId()).switchIfEmpty(Mono.error(ApiException.notFound("Account not found")))
                            .map(account -> List.of(account.getId()))
                    : classes.findByIdAndDeletedAtIsNull(request.classId())
                            .switchIfEmpty(Mono.error(ApiException.notFound("Class not found")))
                            .then(enrollments.findAllByClassIdAndDeletedAtIsNull(request.classId())
                                    .map(enrollment -> enrollment.getAccountId()).collectList());
            return targetAccounts.flatMap(accountsToInvite -> Flux.fromIterable(accountsToInvite)
                    .concatMap(accountId -> validateStudent(room, accountId).thenReturn(accountId))
                    .collectList()
                    .flatMapMany(validatedAccounts -> Flux.fromIterable(validatedAccounts)
                            .concatMap(accountId -> addOne(room, accountId)))
                    .last())
                    .switchIfEmpty(Mono.error(ApiException.badRequest("The class has no active students")));
        });
    }

    private Mono<Void> validateStudent(ExamRoom room, Long accountId) {
        if (accountRoles == null || roles == null) return Mono.empty();
        if (room.getClassId() == null) {
            return Mono.error(ApiException.conflict("This legacy room is not scoped to a class"));
        }
        return accounts.findById(accountId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Account not found")))
                .flatMap(account -> roles.findByNameAndDeletedAtIsNull("STUDENT")
                        .flatMap(role -> accountRoles.existsByAccountIdAndRoleIdAndDeletedAtIsNull(accountId, role.getId()))
                        .filter(Boolean::booleanValue)
                        .switchIfEmpty(Mono.error(ApiException.forbidden("The invited account must be a STUDENT"))))
                .then(enrollments.findAllByClassIdAndDeletedAtIsNull(room.getClassId())
                        .filter(enrollment -> accountId.equals(enrollment.getAccountId()))
                        .hasElements()
                        .filter(Boolean::booleanValue)
                        .switchIfEmpty(Mono.error(ApiException.forbidden("The student is not enrolled in this room class")))
                        .then());
    }

    /**
     * A room is only for students tied to the school: an invitation outlives the enrollment that
     * justified it, and a student whose link to the room's class was cancelled must not keep
     * sitting its papers. Without that link only simulations remain open to the account.
     */
    private Mono<Void> requireLinkedToSchool(ExamRoom room, Long accountId) {
        if (room.getClassId() == null || enrollments == null) return Mono.empty();
        Flux<ao.creativemode.kixi.institutions.model.Enrollment> roll =
                enrollments.findAllByClassIdAndDeletedAtIsNull(room.getClassId());
        if (roll == null) return Mono.empty();
        return roll.filter(enrollment -> accountId.equals(enrollment.getAccountId()))
                .hasElements()
                .filter(Boolean::booleanValue)
                .switchIfEmpty(Mono.error(ApiException.forbidden(
                        "Only students linked to the school can take exam rooms")))
                .then();
    }

    private Mono<ExamRoomParticipantResponse> addOne(ExamRoom room, Long accountId) {
        return participants.findByExamRoomIdAndAccountId(room.getId(), accountId)
                .map(ExamRoomService::toParticipantResponse)
                .switchIfEmpty(Mono.defer(() -> {
                    ExamRoomParticipant participant = new ExamRoomParticipant();
                    participant.setExamRoomId(room.getId());
                    participant.setAccountId(accountId);
                    return participants.save(participant);
                }).map(ExamRoomService::toParticipantResponse))
                .onErrorMap(DataIntegrityViolationException.class,
                        e -> ApiException.conflict("The account is already invited to this room"));
    }

    @Transactional
    public Mono<ExamRoomParticipantResponse> join(Long roomId, Long accountId) {
        return lockedRoom(roomId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Exam room not found")))
                .flatMap(room -> participants.findByExamRoomIdAndAccountId(roomId, accountId)
                        .switchIfEmpty(Mono.error(ApiException.forbidden("The student is not invited to this room")))
                        .flatMap(participant -> requireLinkedToSchool(room, accountId).thenReturn(participant))
                        .flatMap(participant -> {
                            LocalDateTime now = LocalDateTime.now(clock);
                             if (room.getStatus() == ExamRoomStatus.CLOSED || room.getStatus() == ExamRoomStatus.DRAFT) {
                                 return Mono.error(ApiException.conflict("The exam room is not open"));
                             }
                             // OPEN is only an attendance phase. The teacher controls when
                             // access to the paper begins by transitioning the room to RUNNING.
                             if (room.getStatus() == ExamRoomStatus.OPEN) {
                                  if (!now.isBefore(room.getEndsAt())) {
                                      return Mono.error(ApiException.conflict("The exam room has ended"));
                                  }
                                  participant.setJoinedAt(LocalDateTime.now(clock));
                                 return saveParticipant(participant);
                             }
                             if (now.isBefore(room.getStartsAt())) {
                                return Mono.error(ApiException.conflict("The exam room has not started"));
                            }
                            if (!now.isBefore(room.getEndsAt())) {
                                return Mono.error(ApiException.conflict("The exam room has ended"));
                            }
                            if (participant.getSimulationId() != null) {
                                Mono<Simulation> existingSimulation = simulations.findById(participant.getSimulationId());
                                if (existingSimulation == null) return Mono.just(participant);
                                return existingSimulation
                                        .filter(simulation -> simulation.getDeletedAt() == null)
                                        .switchIfEmpty(Mono.error(ApiException.conflict(
                                                "The room invitation points to a deleted simulation")))
                                        .thenReturn(participant);
                            }
                            Simulation simulation = new Simulation();
                            simulation.setAccountId(accountId);
                            simulation.setStatementId(room.getStatementId());
                            simulation.setStartedAt(now);
                            simulation.setStatus(SimulationStatus.IN_PROGRESS);
                            simulation.setExamRoomId(room.getId());
                            simulation.setExamRoomDurationMinutes(room.getDurationMinutes());
                             return existingOrInsert(roomId, accountId, simulation, now)
                                      .flatMap(saved -> {
                                          participant.setSimulationId(saved.getId());
                                          Mono<Integer> claimed = participants.claimSimulation(participant.getId(), saved.getId());
                                          if (claimed == null) return participants.save(participant);
                                          return claimed.flatMap(count -> count == 1
                                                  ? participants.findByExamRoomIdAndAccountId(roomId, accountId)
                                                      .defaultIfEmpty(participant)
                                                  : participants.findByExamRoomIdAndAccountId(roomId, accountId)
                                                      .switchIfEmpty(Mono.error(ApiException.conflict("Could not claim the invitation"))));
                                      });
                          }).map(saved -> room.getStatus() == ExamRoomStatus.OPEN
                                  ? new ExamRoomParticipantResponse(saved.getExamRoomId(), saved.getAccountId(),
                                          null, saved.getJoinedAt())
                                  : toParticipantResponse(saved)));
    }

    private Mono<Simulation> existingOrInsert(Long roomId, Long accountId, Simulation simulation, LocalDateTime now) {
        Mono<Simulation> existing = simulations.findByExamRoomIdAndAccountIdAndDeletedAtIsNull(roomId, accountId);
        if (existing == null) existing = Mono.empty();
        Mono<Simulation> inserted = simulations.insertExamRoomSimulation(accountId, simulation.getStatementId(), roomId,
                simulation.getExamRoomDurationMinutes(), now);
        Mono<Simulation> afterConflict = simulations.findByExamRoomIdAndAccountIdAndDeletedAtIsNull(roomId, accountId);
        return existing.switchIfEmpty(inserted.switchIfEmpty(afterConflict));
    }

    public Mono<ExamRoomStudentResponse> studentView(Long roomId, Long accountId) {
        return rooms.findById(roomId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Exam room not found")))
                .filter(room -> room.getStatus() == ExamRoomStatus.RUNNING
                        && !LocalDateTime.now(clock).isBefore(room.getStartsAt())
                        && LocalDateTime.now(clock).isBefore(room.getEndsAt()))
                .switchIfEmpty(Mono.error(ApiException.conflict("The exam room is not accepting answers")))
                .flatMap(room -> requireLinkedToSchool(room, accountId).thenReturn(room))
                .flatMap(room -> participants.findByExamRoomIdAndAccountId(roomId, accountId)
                        .filter(participant -> participant.getSimulationId() != null)
                        .switchIfEmpty(Mono.error(ApiException.notFound("Exam room not found")))
                        .flatMap(participant -> simulations.findById(participant.getSimulationId())
                                .filter(simulation -> simulation.getDeletedAt() == null)
                                .switchIfEmpty(Mono.error(ApiException.conflict(
                                        "The room invitation points to a missing or deleted simulation")))
                                .flatMap(simulation -> {
                                    if (simulationDeadlineService == null) {
                                        return Mono.error(ApiException.conflict(
                                                "Simulation availability could not be validated"));
                                    }
                                    Mono<Boolean> accepts = simulationDeadlineService.acceptsAnswers(
                                            simulation, LocalDateTime.now(clock));
                                    return (accepts == null ? Mono.just(false) : accepts)
                                            .defaultIfEmpty(false)
                                            .filter(Boolean::booleanValue)
                                            .switchIfEmpty(Mono.error(ApiException.conflict(
                                                    "The simulation is no longer accepting answers")))
                                            .thenReturn(simulation);
                                })
                                .flatMap(simulation -> studentQuestions(room.getStatementId())
                                .map(items -> new ExamRoomStudentResponse(roomId, participant.getSimulationId(),
                                        room.getStatus(), room.getStartsAt(), room.getEndsAt(), room.getDurationMinutes(), items)))));
    }

    /**
     * What a student answers in a room: the leaves of the paper, each with its options but never the
     * answer key. The common statement of a group is not a question: it is shown above its items
     * through {@code parentText}.
     */
    private Mono<List<ExamRoomQuestionResponse>> studentQuestions(Long statementId) {
        return questions.findAllByStatementIdOrderedByOrderIndex(statementId)
                .collectList()
                .flatMap(all -> {
                    java.util.Map<Long, String> parentText = all.stream()
                            .filter(ao.creativemode.kixi.exams.model.Question::isGroup)
                            .collect(java.util.stream.Collectors.toMap(
                                    ao.creativemode.kixi.exams.model.Question::getId,
                                    ao.creativemode.kixi.exams.model.Question::getText,
                                    (first, later) -> first));
                    return Flux.fromIterable(all)
                            .filter(ao.creativemode.kixi.exams.model.Question::isAnswerable)
                            .concatMap(question -> options.findAllByQuestionIdOrderedByOrderIndex(question.getId())
                                    .map(option -> new QuestionOptionResponse(option.getId(), option.getQuestionId(),
                                            option.getOptionLabel(), option.getOptionText(), null,
                                            option.getOrderIndex(), option.getCreatedAt(), option.getUpdatedAt(), null))
                                    .collectList()
                                    .map(questionOptions -> new ExamRoomQuestionResponse(question.getId(),
                                            question.getStatementId(), question.getNumber(), question.getText(),
                                            question.getQuestionType(), question.getMaxScore(), question.getOrderIndex(),
                                            question.getPageIndex(), questionOptions, question.getCreatedAt(),
                                            question.getUpdatedAt(), question.getParentId(), question.getLabel(),
                                            question.getParentId() == null ? null : parentText.get(question.getParentId()))))
                            .collectList();
                });
    }

    @Override
    public Mono<Boolean> canAccessSimulation(Long roomId, Long simulationId, Long simulationAccountId,
            Long accountId, boolean admin, boolean teacher) {
        if (admin) return Mono.just(true);
        return rooms.findById(roomId).flatMap(room -> {
            if (teacher && accountId.equals(room.getTeacherAccountId())) return Mono.just(true);
            return participants.findByExamRoomIdAndAccountId(roomId, accountId)
                    .map(participant -> accountId.equals(simulationAccountId)
                            && simulationId.equals(participant.getSimulationId()));
        }).defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> hasOpenOrRunningRoom(Long statementId) {
        Mono<Boolean> exists = rooms.existsOpenOrRunningByStatementId(statementId);
        return (exists == null ? Mono.just(false) : exists).defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> hasNonClosedRoom(Long statementId) {
        Mono<Boolean> exists = rooms.existsNonClosedByStatementId(statementId);
        return (exists == null ? Mono.just(false) : exists).defaultIfEmpty(false);
    }

    /**
     * Taken by every simulation started outside a room. Shared, not exclusive: with
     * {@code FOR UPDATE} here the simulations of one statement queued behind each other,
     * and a class of 500 starting the same exam waited seconds for a row lock (#124).
     * Opening a room still takes the exclusive lock, so the two stay mutually exclusive.
     */
    @Override
    public Mono<Void> lockStatementForSimulation(Long statementId) {
        return lockStatement(statements.lockForShare(statementId), statementId);
    }

    /** Taken when a room opens: waits for in-flight simulations and blocks new ones. */
    private Mono<Void> lockStatementForRoom(Long statementId) {
        return lockStatement(statements.lockForUpdate(statementId), statementId);
    }

    private Mono<Void> lockStatement(Mono<Statement> locked, Long statementId) {
        Mono<Statement> fallback = statements.findByIdAndDeletedAtIsNull(statementId);
        Mono<Statement> lookup = locked == null ? fallback : locked;
        if (lookup == null) lookup = Mono.empty();
        return lookup
                .switchIfEmpty(Mono.error(ApiException.notFound("Statement not found")))
                .then();
    }

    @Override
    public Mono<LocalDateTime> effectiveRoomDeadline(Long roomId, LocalDateTime durationDeadline) {
        return rooms.findById(roomId)
                .map(room -> durationDeadline == null || room.getEndsAt().isBefore(durationDeadline)
                        ? room.getEndsAt() : durationDeadline);
    }

    @Override
    public Mono<Boolean> roomClosed(Long roomId) {
        return rooms.findById(roomId)
                .map(room -> room.getStatus() == ExamRoomStatus.CLOSED)
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Void> lockRoomForSimulation(Long roomId) {
        return lockedRoom(roomId).then();
    }

    @Override
    public Mono<Boolean> acceptsSimulationAnswers(Long roomId, LocalDateTime now) {
        return rooms.findById(roomId)
                .map(room -> room.getStatus() == ExamRoomStatus.RUNNING
                        && !now.isBefore(room.getStartsAt()) && now.isBefore(room.getEndsAt()))
                .defaultIfEmpty(false);
    }

    @Override
    public Mono<Boolean> answerKeyVisible(Long roomId) {
        return rooms.findById(roomId)
                .map(room -> room.getStatus() == ExamRoomStatus.CLOSED)
                .defaultIfEmpty(false);
    }

    @Transactional
    public Mono<ExamRoomResponse> transition(Long id, Long caller, boolean admin, ExamRoomStatus next) {
        return managedRoom(id, caller, admin).then(lockedRoom(id)).flatMap(room -> transitionLocked(room, next, false));
    }

    @Transactional
    public Mono<ExamRoomResponse> closeIfExpired(Long id, LocalDateTime now) {
        return lockedRoom(id).timeout(EXPIRATION_STEP_TIMEOUT)
                .filter(room -> (room.getStatus() == ExamRoomStatus.OPEN || room.getStatus() == ExamRoomStatus.RUNNING)
                        && !room.getEndsAt().isAfter(now))
                .flatMap(room -> transitionLocked(room, ExamRoomStatus.CLOSED, true));
    }

    private Mono<ExamRoomResponse> transitionLocked(ExamRoom room, ExamRoomStatus next, boolean expiration) {
        Long id = room.getId();
        if (next == ExamRoomStatus.CLOSED && room.getStatus() == ExamRoomStatus.CLOSED) {
            return Mono.just(toResponse(room));
        }
        boolean valid = (next == ExamRoomStatus.OPEN && room.getStatus() == ExamRoomStatus.DRAFT)
                || (next == ExamRoomStatus.RUNNING && room.getStatus() == ExamRoomStatus.OPEN)
                || (next == ExamRoomStatus.CLOSED && (room.getStatus() == ExamRoomStatus.OPEN
                        || room.getStatus() == ExamRoomStatus.RUNNING));
        if (!valid) return Mono.error(ApiException.conflict("Invalid exam room state transition"));
        LocalDateTime now = LocalDateTime.now(clock);
        if (next == ExamRoomStatus.OPEN && !now.isBefore(room.getEndsAt())) {
            return Mono.error(ApiException.conflict("The exam room has ended"));
        }
        if (next == ExamRoomStatus.RUNNING
                && (now.isBefore(room.getStartsAt()) || !now.isBefore(room.getEndsAt()))) {
            return Mono.error(ApiException.conflict("The exam room is outside its active window"));
        }
        Mono<Void> statementLock = next == ExamRoomStatus.OPEN
                ? lockStatementForRoom(room.getStatementId()) : Mono.empty();
        Mono<Void> lockSimulations = next == ExamRoomStatus.CLOSED ? lockRoomSimulations(id) : Mono.empty();
        if (expiration) lockSimulations = lockSimulations.timeout(EXPIRATION_STEP_TIMEOUT);
        Mono<Void> finalize = next == ExamRoomStatus.CLOSED ? finalizeRoom(id, expiration) : Mono.empty();
        return statementLock.then(lockSimulations).then(finalize)
                .then(Mono.defer(() -> rooms.transition(id, room.getStatus(), next)))
                .filter(count -> count == 1)
                .switchIfEmpty(Mono.error(ApiException.conflict("Exam room changed concurrently")))
                .then(rooms.findById(id)).map(updated -> toResponse(updated, true));
    }

    private Mono<Void> finalizeRoom(Long roomId, boolean expiration) {
        if (submissionService == null) return Mono.empty();
        return finalizePage(roomId, 0L, expiration);
    }

    private Mono<Void> finalizePage(Long roomId, long afterId, boolean expiration) {
        Mono<List<Long>> page = simulations.findPendingRoomSimulationIds(roomId, afterId).collectList();
        if (expiration) page = page.timeout(EXPIRATION_STEP_TIMEOUT);
        return page.flatMap(ids -> {
            if (ids.isEmpty()) return Mono.empty();
            Flux<Simulation> completed = Flux.fromIterable(ids)
                    .concatMap(id -> submissionService.submit(id, null, true));
            // Bound inactivity per submission, not the duration of the room transaction.
            if (expiration) completed = completed.timeout(EXPIRATION_STEP_TIMEOUT);
            return completed.then(Mono.defer(() -> finalizePage(roomId, ids.get(ids.size() - 1), expiration)));
        });
    }

    private Mono<ExamRoom> managedRoom(Long id, Long caller, boolean admin) {
        Mono<ExamRoom> room = admin ? rooms.findById(id) : rooms.findByIdAndTeacherAccountId(id, caller);
        return room.switchIfEmpty(Mono.error(ApiException.forbidden("Only the room owner or ADMIN can manage it")));
    }

    private Mono<ExamRoom> lockedRoom(Long id) {
        return Mono.defer(() -> {
            Mono<ExamRoom> locked = rooms.lockForUpdate(id);
            return locked == null ? rooms.findById(id) : locked;
        });
    }

    private Mono<Void> lockRoomSimulations(Long roomId) {
        Flux<Simulation> locked = simulations.lockByExamRoomId(roomId);
        return locked == null ? Mono.empty() : locked.then();
    }

    private Mono<ExamRoomParticipant> saveParticipant(ExamRoomParticipant participant) {
        Mono<ExamRoomParticipant> saved = participants.save(participant);
        return saved == null ? Mono.just(participant) : saved;
    }

    private ExamRoomResponse toResponse(ExamRoom room) {
        return toResponse(room, false);
    }

    private ExamRoomResponse toResponse(ExamRoom room, boolean transitioned) {
        return new ExamRoomResponse(room.getId(), room.getStatementId(), room.getClassId(), room.getTeacherAccountId(), room.getStartsAt(),
                room.getEndsAt(), room.getDurationMinutes(), room.getStatus(),
                ExamRoomPhase.at(room.getStatus(), room.getStartsAt(), room.getEndsAt(), LocalDateTime.now(clock)), transitioned);
    }

    private static ExamRoomParticipantResponse toParticipantResponse(ExamRoomParticipant participant) {
        return new ExamRoomParticipantResponse(participant.getExamRoomId(), participant.getAccountId(),
                participant.getSimulationId(), participant.getJoinedAt());
    }
}
