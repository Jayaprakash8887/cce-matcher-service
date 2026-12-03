package org.openphc.cce.matcher.service;

import tools.jackson.databind.json.JsonMapper;
import org.openphc.cce.common.sla.SlaThresholdReader;
import org.openphc.cce.common.deviation.DeviationRecorder;
import org.openphc.cce.common.intelligence.IntelligenceActionEvaluator;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openphc.cce.common.entity.Deviation;
import org.openphc.cce.common.history.StateTransitionHistoryWriter;
import org.openphc.cce.common.entity.ProtocolDefinition;
import org.openphc.cce.common.entity.ProtocolInstance;
import org.openphc.cce.common.entity.StepGroupInstance;
import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.common.enums.*;
import org.openphc.cce.common.repository.StepGroupInstanceRepository;
import org.openphc.cce.common.repository.StepInstanceRepository;
import org.openphc.cce.common.fhir.ClinicalEventTimeExtractor;
import org.openphc.cce.common.fhir.ParsedProtocolCache;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hl7.fhir.r4.model.ResourceType;
import org.openphc.cce.common.fhir.PlanDefinitionParser;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class StepInstanceServiceTest {

    @Mock
    private StepInstanceRepository stepInstanceRepository;

    @Mock
    private ParsedProtocolCache parsedProtocolCache;

    @Mock
    private DeviationRecorder deviationRecorder;


    @Mock
    private IntelligenceActionEvaluator intelligenceActionEvaluator;

    // Default (unstubbed) false: every completion time a fallback, i.e. the arrival-order rule.
    @Mock
    private ClinicalTimeEvidence clinicalTimeEvidence;

    @Mock
    private StateTransitionHistoryWriter stateTransitionHistoryWriter;

    @Mock
    private StepSlaScheduleService slaScheduleService;

    // Reads are the shared cce-common-util implementation; only the write path stays in matcher.
    @Mock
    private SlaThresholdReader slaThresholdReader;

    @Mock
    private StepGroupInstanceRepository groupInstanceRepository;

    @Mock
    private ProtocolInstanceService protocolInstanceService;

    private StepInstanceService service;
    private EnrollmentLoader enrollmentLoader;
    private OrderViolationDetector orderViolationDetector;
    private ProgressiveInstantiationService progressiveInstantiationService;
    private MandatoryStepBackfillService mandatoryStepBackfillService;
    private StepCreationService stepCreationService;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        stepCreationService = new StepCreationService(stepInstanceRepository, slaScheduleService,
                stateTransitionHistoryWriter);
        StepInstanceScope stepInstanceScope = new StepInstanceScope(groupInstanceRepository);
        StepGroupService stepGroupService =
                new StepGroupService(groupInstanceRepository, stepCreationService, stepInstanceScope, ZoneOffset.UTC);
        enrollmentLoader = new EnrollmentLoader(protocolInstanceService, stepInstanceRepository, parsedProtocolCache);
        service = new StepInstanceService(stepInstanceRepository, enrollmentLoader, stateTransitionHistoryWriter,
                slaScheduleService, stepGroupService, stepCreationService);
        orderViolationDetector =
                new OrderViolationDetector(stepInstanceScope, deviationRecorder, intelligenceActionEvaluator,
                        clinicalTimeEvidence);
        progressiveInstantiationService = new ProgressiveInstantiationService(stepGroupService, stepInstanceScope,
                stepCreationService, slaThresholdReader);
        mandatoryStepBackfillService =
                new MandatoryStepBackfillService(stepGroupService, stepInstanceScope, stepCreationService);

        // Default: no SLA thresholds. Tests that care stub them per step via buildStep/stubThresholds.
        lenient().when(slaThresholdReader.getThresholds(any()))
                .thenReturn(new SlaThresholdReader.SlaThresholds(null, null));

        // Default: a protocol with no steps, so tests that only assert SLA/status outcomes need not
        // describe a graph. Tests that care override this via stubProtocol.
        lenient().when(parsedProtocolCache.get(any(), any()))
                .thenReturn(new ParsedProtocolCache.ParsedProtocol(
                        List.of(), PlanDefinitionParser.buildDependencyGraph(List.of())));
    }

    /**
     * What {@code MatcherEngine.processMatchedStep} does with a step instance: complete it, then run what
     * follows from the completion, in the same order.
     */
    private void completeAndFollowUp(StepInstance stepInstance, UUID matchedEventId, String completedBySource,
                                     OffsetDateTime occurredAt, boolean clinicalTime) {
        service.completeStepInstance(stepInstance, matchedEventId, completedBySource, occurredAt, clinicalTime);
        Enrollment enrollment = enrollmentLoader.lockAndLoad(stepInstance.getProtocolInstance());
        orderViolationDetector.detectOrderViolations(enrollment, stepInstance);
        orderViolationDetector.withdrawResolvedViolations(enrollment, stepInstance);
        orderViolationDetector.recordRevealedViolations(enrollment, stepInstance);
        progressiveInstantiationService.instantiateDependents(enrollment, stepInstance);
        mandatoryStepBackfillService.backfillMissingMandatorySteps(enrollment, stepInstance);
    }

    /** Stub the parsed-protocol cache to return {@code steps} and the graph derived from them. */
    private void stubProtocol(List<PlanDefinitionParser.StepMetadata> steps) {
        when(parsedProtocolCache.get(any(), any())).thenReturn(
                new ParsedProtocolCache.ParsedProtocol(
                        steps, PlanDefinitionParser.buildDependencyGraph(steps)));
    }

    @Nested
    class CreateStep {

        @Test
        void createsStepNotStartedAndSlaPending() {
            ProtocolInstance protocolInstance = buildProtocolInstance();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            OffsetDateTime missedDate = dueDate.plusDays(3);

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                s.setId(UUID.randomUUID());
                return s;
            });

            StepInstance result = stepCreationService.createStep(protocolInstance, "bp-check", 0,
                    dueDate, missedDate, "must");

            assertNotNull(result.getId());
            assertEquals("bp-check", result.getActionId());
            assertEquals(0, result.getRepeatIndex());
            assertEquals(StepStatus.NOT_STARTED, result.getStepStatus());
            assertNull(result.getSlaStatus(), "sla_status is null until a threshold falls due");
            // The thresholds are scheduled as step_sla_state_transition rows, not stored on the step.
            verify(slaScheduleService).schedule(result, dueDate, missedDate);
            // The initial NOT_STARTED/PENDING status is recorded in append-only history.
            verify(stateTransitionHistoryWriter).recordStepInstanceTransition(eq(result), any());
        }
    }

    /** Which step instance an event completes, found or created (see {@code stepInstanceForEvent}). */
    @Nested
    class StepInstanceForEvent {

        private final OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        @BeforeEach
        void saveAssignsIds() {
            lenient().when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance stepInstance = invocation.getArgument(0);
                if (stepInstance.getId() == null) stepInstance.setId(UUID.randomUUID());
                return stepInstance;
            });
        }

        @Test
        void anOpenStepInstance_isTheOneCompleted() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            StepInstance open = buildStepWithProtocol(protocolInstance, "bp-check",
                    StepStatus.NOT_STARTED, null, null, null);
            when(stepInstanceRepository.findByProtocolInstanceIdAndActionIdAndStepStatus(
                    protocolInstance.getId(), "bp-check", StepStatus.NOT_STARTED)).thenReturn(List.of(open));

            assertSame(open, service.stepInstanceForEvent(protocolInstance, "bp-check", now, now));
            verify(stepInstanceRepository, never()).save(any());
        }

        @Test
        void noOpenStepInstance_createsOneDueNow_missedAfterTolerance() {
            // Due at the event's clock reading, the instant a future-dated completion is clamped to, so
            // the step it completes lands on its due date.
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            stubProtocol(List.of(new PlanDefinitionParser.StepMetadata("first-step", "First Step",
                    List.of(), List.of(), null, 5, "must", List.of())));

            StepInstance created = service.stepInstanceForEvent(protocolInstance, "first-step", now,
                    now.minusHours(1));

            assertEquals("first-step", created.getActionId());
            assertEquals(0, created.getRepeatIndex());
            assertEquals("must", created.getRequiredBehavior());
            assertNull(created.getStepGroupInstance());
            assertEquals(now, scheduledFor("first-step").dueDate());
            assertEquals(now.plusDays(5), scheduledFor("first-step").missedDate(),
                    "missed date stays due date + tolerance");
        }

        @Test
        void anActionTheProtocolDoesNotDeclare_getsABareStepInstance() {
            // An explicit match can name an action the protocol doesn't declare.
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            StepInstance created = service.stepInstanceForEvent(protocolInstance, "undeclared", now, now);

            assertEquals("undeclared", created.getActionId());
            assertNull(created.getRequiredBehavior());
            assertEquals(now, scheduledFor("undeclared").dueDate());
            assertNull(scheduledFor("undeclared").missedDate(), "no deadline");
        }

        @Test
        void aStepInAGroup_isCreatedInItsGroupInstance_notLookedForAcrossTheEnrollment() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            PlanDefinitionParser.StepMetadata bp = new PlanDefinitionParser.StepMetadata("bp", "BP",
                    List.of(), List.of(), null, null, "must", List.of(), "visit-2");
            PlanDefinitionParser.GroupMetadata visit = new PlanDefinitionParser.GroupMetadata("visit-2", "Visit 2",
                    null, List.of(), null, null, "must", null, null, null, List.of());
            when(parsedProtocolCache.get(any(), any())).thenReturn(new ParsedProtocolCache.ParsedProtocol(
                    List.of(bp), PlanDefinitionParser.buildDependencyGraph(List.of(bp), List.of(visit)), List.of(visit)));
            when(groupInstanceRepository.save(any(StepGroupInstance.class))).thenAnswer(invocation -> {
                StepGroupInstance groupInstance = invocation.getArgument(0);
                groupInstance.setId(UUID.randomUUID());
                return groupInstance;
            });

            StepInstance created = service.stepInstanceForEvent(protocolInstance, "bp", now, now);

            // The group decides which instance the event goes to before any step instance is looked for.
            assertEquals("visit-2", created.getStepGroupInstance().getGroupActionId());
            verify(stepInstanceRepository, never()).findByProtocolInstanceIdAndActionIdAndStepStatus(any(), any(), any());
        }
    }

    @Nested
    class CompleteStep {

        @Test
        void completion_recordsTheEventButLeavesTheSlaUnjudged() {
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            UUID eventId = UUID.randomUUID();
            completeAndFollowUp(step, eventId, "test-source", null, false);

            assertEquals(StepStatus.COMPLETED, step.getStepStatus());
            // Matcher records that the work happened and when; whether that was timely is the
            // Step SLA Service's judgement, made when the due date falls and compared against
            // the completed_at recorded here. Writing MET here would be a second writer on the column.
            assertNull(step.getSlaStatus(), "sla_status is Step SLA's to write, not Matcher's");
            assertNotNull(step.getCompletedAt());
            assertEquals(eventId, step.getMatchedEventId());
            assertEquals("test-source", step.getCompletedBySource());

            // The COMPLETED transition is recorded in append-only history.
            verify(stateTransitionHistoryWriter).recordStepInstanceTransition(eq(step), any(OffsetDateTime.class));
        }

        @Test
        void completionBeforeTheDueDate_schedulesTheMetTransition() {
            // The one SLA thing completion does: schedule the verdict. Writing MET here would make
            // this service a second writer of sla_status — the row hands the question over instead.
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));
            step.setDueDate(dueDate);
            step.setRequiredBehavior("must");

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            verify(slaScheduleService).scheduleMetIfOnTime(eq(step), any(OffsetDateTime.class));
            assertNull(step.getSlaStatus(), "sla_status is still Step SLA's to write");
        }

        @Test
        void aClinicalTimeOnAStepAlreadyJudged_schedulesBothCompletionRows() {
            // The event arrived after a deadline judged the step; its clinical time may revise that.
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.MISSED, dueDate, dueDate.plusDays(1));
            step.setDueDate(dueDate);
            step.setRequiredBehavior("must");
            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            OffsetDateTime clinical = dueDate.minusMinutes(5);

            service.completeStepInstance(step, UUID.randomUUID(), "test-source", clinical, true);

            verify(slaScheduleService).scheduleMetIfOnTime(step, clinical);
            verify(slaScheduleService).scheduleOverdueIfLateButNotMissed(step, clinical);
        }

        @Test
        void aFallbackTimeOnAStepAlreadyJudged_schedulesNoRevision() {
            // An envelope time held back for days can fall before the due date, but it says when the event
            // was sent, not when the work was done: the verdict already reached stands.
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.MISSED, dueDate, dueDate.plusDays(1));
            step.setDueDate(dueDate);
            step.setRequiredBehavior("must");
            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.completeStepInstance(step, UUID.randomUUID(), "test-source", dueDate.minusMinutes(5), false);

            verify(slaScheduleService, never()).scheduleMetIfOnTime(any(), any());
            verify(slaScheduleService, never()).scheduleOverdueIfLateButNotMissed(any(), any());
        }

        @Test
        void noTimeAtAll_isTheProcessingClock_soAPassedDeadlineCannotBeMet() {
            // The last-resort fallback is the arrival itself: after any deadline that has passed. The
            // MET row is still asked for an unjudged step — its own check finds the work late.
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(1));
            step.setDueDate(dueDate);
            step.setRequiredBehavior("must");
            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));

            service.completeStepInstance(step, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<OffsetDateTime> completedAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(slaScheduleService).scheduleMetIfOnTime(eq(step), completedAt.capture());
            assertTrue(completedAt.getValue().isAfter(dueDate));
            verify(slaScheduleService, never()).scheduleOverdueIfLateButNotMissed(any(), any());
        }

        @Test
        void completedAfterDueButBeforeMissed_slaStaysOverdue() {
            OffsetDateTime pastDue = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);
            OffsetDateTime futureMissed = OffsetDateTime.now(ZoneOffset.UTC).plusDays(5);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.OVERDUE, pastDue, futureMissed);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            // Recorded late, so the breach stands even though the work is now done
            assertEquals(StepStatus.COMPLETED, step.getStepStatus());
            assertEquals(SlaStatus.OVERDUE, step.getSlaStatus());
        }

        @Test
        void completedAfterMissedDate_slaStaysMissed() {
            OffsetDateTime pastDue = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
            OffsetDateTime pastMissed = OffsetDateTime.now(ZoneOffset.UTC).minusDays(3);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.MISSED, pastDue, pastMissed);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            // The pairing the old single-column model could not express: done, but missed
            assertEquals(StepStatus.COMPLETED, step.getStepStatus());
            assertEquals(SlaStatus.MISSED, step.getSlaStatus());
        }

        @Test
        void alreadyCompleted_throwsIllegalState() {
            StepInstance step = buildStep(StepStatus.COMPLETED, SlaStatus.MET, null, null);

            assertThrows(IllegalStateException.class,
                    () -> completeAndFollowUp(step, UUID.randomUUID(), "src", null, false));
        }

        @Test
        void slaAlreadyMissed_isStillCompletableByALateEvent() {
            // Completability depends on StepStatus alone. Under the old single-column model a MISSED
            // step was terminal, so a late event created a second row instead of recording the
            // arrival against the step that was actually missed.
            OffsetDateTime pastDue = OffsetDateTime.now(ZoneOffset.UTC).minusDays(10);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.MISSED,
                    pastDue, pastDue.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            assertDoesNotThrow(() -> completeAndFollowUp(step, UUID.randomUUID(), "src", null, false));

            assertEquals(StepStatus.COMPLETED, step.getStepStatus());
            assertEquals(SlaStatus.MISSED, step.getSlaStatus(), "the breach must survive the completion");
            assertNotNull(step.getCompletedAt());
        }

        @Test
        void optionalStepClosedOutWithSlaMet_isStillCompletableByALateEvent() {
            // An optional step closed out without an event keeps NOT_STARTED, so a later arrival is
            // recorded against it rather than spawning a duplicate row.
            OffsetDateTime futureDue = OffsetDateTime.now(ZoneOffset.UTC).plusDays(5);
            StepInstance step = buildStep(StepStatus.NOT_STARTED, SlaStatus.MET, futureDue, null);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            assertDoesNotThrow(() -> completeAndFollowUp(step, UUID.randomUUID(), "src", null, false));

            assertEquals(StepStatus.COMPLETED, step.getStepStatus());
            assertEquals(SlaStatus.MET, step.getSlaStatus());
        }
    }

    @Nested
    class ProgressiveInstantiation {

        @Test
        void completedStepWithRelatedActions_afterEnd_useCompletedAt() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "initial-enrollment",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            // Mock parser to return action metadata with relatedActions

            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("initial-enrollment", "Enrollment",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("bp-check", "BP Check",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("initial-enrollment", "after-end",
                                    BigDecimal.valueOf(7), "d")),
                            null, 3, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            // Verify: the completed step + the dependent step
            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeast(2)).save(captor.capture());

            List<StepInstance> savedSteps = captor.getAllValues();
            StepInstance dependentStep = savedSteps.stream()
                    .filter(s -> "bp-check".equals(s.getActionId()))
                    .findFirst()
                    .orElse(null);

            assertNotNull(dependentStep, "Dependent step bp-check should be created");
            assertEquals(StepStatus.NOT_STARTED, dependentStep.getStepStatus());
            assertNull(dependentStep.getSlaStatus(), "sla_status is null until a threshold falls due");
            SlaThresholdReader.SlaThresholds scheduled = scheduledFor("bp-check");
            assertNotNull(scheduled.dueDate());
            assertNotNull(scheduled.missedDate());
            // after-end uses completedAt as base — the due date should be ~7 days from completedAt
            assertTrue(scheduled.dueDate().isAfter(step.getCompletedAt().plusDays(6)));
        }

        @Test
        void completedStepWithRelatedActions_afterStart_useDueDate() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "initial-enrollment",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));


            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("initial-enrollment", "Enrollment",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("bp-check", "BP Check",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("initial-enrollment", "after-start",
                                    BigDecimal.valueOf(14), "d")),
                            null, 3, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeast(2)).save(captor.capture());

            StepInstance dependentStep = captor.getAllValues().stream()
                    .filter(s -> "bp-check".equals(s.getActionId()))
                    .findFirst()
                    .orElse(null);

            assertNotNull(dependentStep, "Dependent step bp-check should be created");
            // after-start uses the predecessor's scheduled due date as base
            OffsetDateTime expectedDue = dueDate.plusDays(14);
            assertEquals(expectedDue.toLocalDate(), scheduledFor("bp-check").dueDate().toLocalDate());
        }

        @Test
        void recurringSteps_createsMultipleInstances() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "initial-enrollment",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));


            // Target action has timing: count=3, period=7 days
            PlanDefinitionParser.TimingInfo timing = new PlanDefinitionParser.TimingInfo(
                    3, 1, BigDecimal.valueOf(7), "d");

            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("initial-enrollment", "Enrollment",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("bp-check", "BP Check",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("initial-enrollment", "after-end",
                                    BigDecimal.valueOf(7), "d")),
                            timing, 3, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeast(4)).save(captor.capture());

            List<StepInstance> bpSteps = captor.getAllValues().stream()
                    .filter(s -> "bp-check".equals(s.getActionId()))
                    .toList();

            assertEquals(3, bpSteps.size(), "Should create 3 recurring step instances");

            // Verify repeat indices
            assertEquals(0, bpSteps.get(0).getRepeatIndex());
            assertEquals(1, bpSteps.get(1).getRepeatIndex());
            assertEquals(2, bpSteps.get(2).getRepeatIndex());

            // Verify staggered due dates (each 7 days apart)
            List<SlaThresholdReader.SlaThresholds> bpSchedules = scheduledForAll("bp-check");
            OffsetDateTime firstDue = bpSchedules.get(0).dueDate();
            assertEquals(firstDue.plusDays(7).toLocalDate(), bpSchedules.get(1).dueDate().toLocalDate());
            assertEquals(firstDue.plusDays(14).toLocalDate(), bpSchedules.get(2).dueDate().toLocalDate());

            // Each should have overdue and missed dates
            for (StepInstance s : bpSteps) {
                assertNotNull(scheduledForAll("bp-check").get(bpSteps.indexOf(s)).missedDate());
            }
        }

        @Test
        void relatedStepAlreadyExists_isNotRecreated() {
            // Regression: a target step may already exist (created reactively by its own
            // trigger, or a redelivered event). Progressive instantiation must NOT create a
            // duplicate — otherwise the duplicate goes overdue/missed and raises a spurious
            // deviation. This also guarantees nesting (organizational only) never spawns
            // duplicate parent/sibling steps.
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "initial-enrollment",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            // A bp-check step instance already exists in this enrollment
            StepInstance existingBpCheck = buildStepWithProtocol(protocolInstance, "bp-check",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any()))
                    .thenReturn(List.of(step, existingBpCheck));

            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("initial-enrollment", "Enrollment",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("bp-check", "BP Check",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("initial-enrollment", "after-end",
                                    BigDecimal.valueOf(7), "d")),
                            null, 3, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeastOnce()).save(captor.capture());

            boolean createdDuplicate = captor.getAllValues().stream()
                    .anyMatch(s -> "bp-check".equals(s.getActionId()));
            assertFalse(createdDuplicate, "Existing bp-check step must not be re-created");
        }

        /**
         * Fan-in: `review` depends on both `intake` (just completed) and `labs`. It must wait for
         * `labs` while that is still in flight, so its due date anchors to the last prerequisite
         * to finish rather than whichever completed first.
         */
        private List<PlanDefinitionParser.StepMetadata> fanInGraph() {
            return List.of(
                    new PlanDefinitionParser.StepMetadata("intake", "Intake",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("labs", "Labs",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("review", "Review",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("intake", "after-end",
                                    BigDecimal.valueOf(2), "d"),
                            new PlanDefinitionParser.RelatedStepInfo("labs", "after-end",
                                    BigDecimal.valueOf(2), "d")),
                            null, 1, "must", List.of()));
        }

        private List<StepInstance> completeIntakeWithLabsIn(ProtocolInstance protocolInstance,
                                                            SlaStatus labsSlaStatus) {
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance intake = buildStepWithProtocol(protocolInstance, "intake",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));
            StepInstance labs = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("labs")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .slaStatus(labsSlaStatus)
                    .requiredBehavior("must")
                    .build();

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any()))
                    .thenReturn(List.of(intake, labs));

            stubProtocol(fanInGraph());

            completeAndFollowUp(intake, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeastOnce()).save(captor.capture());
            return captor.getAllValues();
        }

        @Test
        void beforeRelationship_onThePredecessor_stillInstantiatesTheDependent() {
            // A protocol may state the ordering from the other end: visit-encounter declares
            // "before vitals-recording" rather than vitals-recording declaring "after-end
            // visit-encounter". Both must create vitals-recording when visit-encounter completes.
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "visit-encounter",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("visit-encounter", "Visit",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals-recording", "before",
                                    BigDecimal.valueOf(2), "d")),
                            null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("vitals-recording", "Vitals",
                            List.of(), List.of(), null, 1, "must", List.of())));

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);

            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeast(2)).save(captor.capture());

            StepInstance dependent = captor.getAllValues().stream()
                    .filter(s -> "vitals-recording".equals(s.getActionId()))
                    .findFirst().orElse(null);

            assertNotNull(dependent, "a 'before' edge on the predecessor must still create the dependent");
            assertEquals(StepStatus.NOT_STARTED, dependent.getStepStatus());
            assertNull(dependent.getSlaStatus(), "sla_status is null until a threshold falls due");
            // before-* normalizes to after-end: anchored to the predecessor's completion + 2d
            assertEquals(step.getCompletedAt().plusDays(2).toLocalDate(),
                    scheduledFor(dependent.getActionId()).dueDate().toLocalDate());
        }

        @Test
        void fanIn_otherPrerequisiteStillInFlight_defersCreation() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            List<StepInstance> saved = completeIntakeWithLabsIn(protocolInstance, SlaStatus.OVERDUE);

            assertFalse(saved.stream().anyMatch(s -> "review".equals(s.getActionId())),
                    "review must wait while its other prerequisite (labs) is still DUE");
        }

        @Test
        void fanIn_otherPrerequisiteTerminal_createsImmediately() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            // labs already MISSED — it will never complete, so waiting would strand review
            List<StepInstance> saved = completeIntakeWithLabsIn(protocolInstance, SlaStatus.MISSED);

            assertTrue(saved.stream().anyMatch(s -> "review".equals(s.getActionId())),
                    "review must be created once no prerequisite can still complete");
        }
    }

    @Nested
    class OffsetUnits {

        /**
         * The FHIR timing unit on a {@code relatedAction} offset decides when the dependent step is
         * due, so a unit read as the wrong duration silently moves every SLA on that edge.
         */
        @ParameterizedTest(name = "offset of 3{0} from completion")
        @CsvSource({"min,MINUTES,3", "h,HOURS,3", "d,DAYS,3", "wk,DAYS,21"})
        void fixedLengthUnitsAreConvertedToTheirDuration(String unit, ChronoUnit expectedUnit, long expectedAmount) {
            OffsetDateTime completedAt = dueDateFor(unit, 3);

            assertEquals(completedAt.plus(expectedAmount, expectedUnit), scheduledFor("bp-check").dueDate());
        }

        @Test
        void monthsAreCalendarMonthsRatherThanThirtyDays() {
            // plusMonths keeps the day-of-month, so a step due "1 month" after a 31 January
            // completion falls at the end of February rather than 2 March.
            OffsetDateTime completedAt = dueDateFor("mo", 1);

            assertEquals(completedAt.plusMonths(1), scheduledFor("bp-check").dueDate());
        }

        @Test
        void yearsAreCalendarYears() {
            OffsetDateTime completedAt = dueDateFor("a", 2);

            assertEquals(completedAt.plusYears(2), scheduledFor("bp-check").dueDate());
        }

        @Test
        void anOffsetWithNoUnitFallsBackToTheBaseTime() {
            // Rather than guessing a unit and scheduling the step at an arbitrary distance, the
            // dependent step becomes due as soon as its prerequisite completes.
            OffsetDateTime completedAt = dueDateFor(null, 5);

            assertEquals(completedAt, scheduledFor("bp-check").dueDate());
        }

        @Test
        void noOffsetAtAllMakesTheStepDueOnCompletion() {
            OffsetDateTime completedAt = dueDateFor("d", null);

            assertEquals(completedAt, scheduledFor("bp-check").dueDate());
        }

        @Test
        void anUnrecognizedUnitIsRejectedRatherThanSilentlyIgnored() {
            // Treating an unknown unit as zero would schedule the step immediately and look like a
            // working protocol; failing here surfaces the bad definition instead.
            assertThrows(IllegalArgumentException.class, () -> dueDateFor("fortnight", 2));
        }

        /**
         * Completes a prerequisite whose dependent step carries the given offset, and returns the
         * completion time the offset is measured from.
         */
        private OffsetDateTime dueDateFor(String unit, Integer amount) {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime dueDate = OffsetDateTime.now(ZoneOffset.UTC).plusDays(7);
            StepInstance step = buildStepWithProtocol(protocolInstance, "initial-enrollment",
                    StepStatus.NOT_STARTED, null, dueDate, dueDate.plusDays(3));

            lenient().when(stepInstanceRepository.save(any(StepInstance.class))).thenAnswer(invocation -> {
                StepInstance s = invocation.getArgument(0);
                if (s.getId() == null) s.setId(UUID.randomUUID());
                return s;
            });
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(any())).thenReturn(List.of(step));

            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("initial-enrollment", "Enrollment",
                            List.of(), List.of(), null, null, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("bp-check", "BP Check",
                            List.of(), List.of(new PlanDefinitionParser.RelatedStepInfo(
                                    "initial-enrollment", "after-end",
                                    amount == null ? null : BigDecimal.valueOf(amount), unit)),
                            null, 3, "must", List.of())));

            completeAndFollowUp(step, UUID.randomUUID(), "test-source", null, false);
            return step.getCompletedAt();
        }
    }

    @Nested
    class OrderViolationDetection {

        @Test
        void completingStep_withIncompleteMustPredecessor_createsOrderViolation() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            // Predecessor step (vitals-recording) still PENDING
            StepInstance predecessorStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("vitals-recording")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")                    .build();
            stubThresholds(predecessorStep, OffsetDateTime.now(ZoneOffset.UTC).plusDays(1), null);

            // Successor step (chief-complaints) being completed
            StepInstance completedStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("chief-complaints")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")                    .build();
            stubThresholds(completedStep, OffsetDateTime.now(ZoneOffset.UTC).plusDays(7), null);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(predecessorStep, completedStep));


            // vitals-recording has relatedAction pointing to chief-complaints
            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("vitals-recording", "Vitals",
                            List.of(), List.of(), null, 1, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("chief-complaints", "Chief Complaints",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals-recording", "after-end",
                                    BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of()));
            stubProtocol(actions);

            Deviation deviation = Deviation.builder().id(UUID.randomUUID()).build();
            when(deviationRecorder.recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(deviation);

            completeAndFollowUp(completedStep, UUID.randomUUID(), "test-source", null, false);

            verify(deviationRecorder).recordDeviation(
                    eq(completedStep), eq(DeviationType.ORDER_VIOLATION),
                    argThat(metadata -> {
                        @SuppressWarnings("unchecked")
                        List<String> incomplete = (List<String>) metadata.get("incompletePrerequisites");
                        return incomplete != null && incomplete.contains("vitals-recording");
                    }));
            verify(intelligenceActionEvaluator).evaluateOnDeviation(completedStep, deviation);
        }

        @Test
        void completingStep_withCompletedMustPredecessor_noOrderViolation() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            // Predecessor step already COMPLETED
            StepInstance predecessorStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("vitals-recording")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.COMPLETED)
                    .slaStatus(SlaStatus.MET)
                    .requiredBehavior("must")
                    .build();

            StepInstance completedStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("chief-complaints")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")                    .build();
            stubThresholds(completedStep, OffsetDateTime.now(ZoneOffset.UTC).plusDays(7), null);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(predecessorStep, completedStep));


            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("vitals-recording", "Vitals",
                            List.of(), List.of(), null, 1, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("chief-complaints", "Chief Complaints",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals-recording", "after-end",
                                    BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(completedStep, UUID.randomUUID(), "test-source", null, false);

            verify(deviationRecorder, never()).recordDeviation(
                    any(), eq(DeviationType.ORDER_VIOLATION), any());
        }

        @Test
        void completingStep_withIncompleteCouldPredecessor_noOrderViolation() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            // Predecessor step is optional (could) and still PENDING — not a violation
            StepInstance predecessorStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("history-assessment")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("could")
                    .build();

            StepInstance completedStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("lab-order")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")                    .build();
            stubThresholds(completedStep, OffsetDateTime.now(ZoneOffset.UTC).plusDays(7), null);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(predecessorStep, completedStep));


            // lab-order comes after history-assessment (could)
            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("history-assessment", "History",
                            List.of(), List.of(), null, 1, "could", List.of()),
                    new PlanDefinitionParser.StepMetadata("lab-order", "Lab Order",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("history-assessment", "after-end",
                                    BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(completedStep, UUID.randomUUID(), "test-source", null, false);

            verify(deviationRecorder, never()).recordDeviation(
                    any(), eq(DeviationType.ORDER_VIOLATION), any());
        }

        @Test
        void completingFirstStep_noPredecessors_noOrderViolation() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();

            // First step in chain — no predecessors
            StepInstance completedStep = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId("visit-encounter")
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")                    .build();
            stubThresholds(completedStep, OffsetDateTime.now(ZoneOffset.UTC).plusDays(7), null);

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(completedStep));


            // visit-encounter declares no prerequisite — it heads the chain
            List<PlanDefinitionParser.StepMetadata> actions = List.of(
                    new PlanDefinitionParser.StepMetadata("visit-encounter", "Visit",
                            List.of(), List.of(), null, 1, "must", List.of()),
                    new PlanDefinitionParser.StepMetadata("vitals-recording", "Vitals",
                            List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("visit-encounter", "after-start",
                                    BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of()));
            stubProtocol(actions);

            completeAndFollowUp(completedStep, UUID.randomUUID(), "test-source", null, false);

            verify(deviationRecorder, never()).recordDeviation(
                    any(), eq(DeviationType.ORDER_VIOLATION), any());
        }
    }

    /**
     * Order judged by clinical time: whichever of two events arrives last, the deviations left are the
     * ones the clinical times call for. vitals (must) comes before review (must).
     */
    @Nested
    class OrderByClinicalTime {

        private final OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        private ProtocolInstance protocolInstance;
        private StepInstance vitals;
        private StepInstance review;

        @BeforeEach
        void journey() {
            protocolInstance = buildProtocolInstanceWithDefinition();
            vitals = openStep("vitals");
            review = openStep("review");
            lenient().when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            lenient().when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, review));
            // Both events carried a clinical time, unless a test says otherwise.
            lenient().when(clinicalTimeEvidence.bothClinical(any(), any())).thenReturn(true);
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("vitals", "Vitals", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("review", "Review", List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals", "after-end", BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of())));
        }

        private StepInstance openStep(String actionId) {
            StepInstance step = StepInstance.builder()
                    .id(UUID.randomUUID())
                    .protocolInstance(protocolInstance)
                    .actionId(actionId)
                    .repeatIndex(0)
                    .stepStatus(StepStatus.NOT_STARTED)
                    .requiredBehavior("must")
                    .build();
            stubThresholds(step, now.plusDays(1), null);
            return step;
        }

        private Deviation violationOf(StepInstance step, List<String> incompletePrerequisites) {
            Map<String, Object> metadata = new java.util.LinkedHashMap<>();
            metadata.put("incompletePrerequisites", incompletePrerequisites);
            metadata.put("completedActionId", step.getActionId());
            return Deviation.builder().id(UUID.randomUUID()).stepInstance(step)
                    .deviationType(DeviationType.ORDER_VIOLATION)
                    .metadata(objectMapper.valueToTree(metadata)).build();
        }

        @Test
        void stepsDoneInOrder_eventsArrivingReversed_theViolationIsWithdrawn() {
            // The review's event arrives first: vitals is still outstanding, so a violation is recorded.
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            verify(intelligenceActionEvaluator).evaluateOnDeviation(review, violation);

            // Then the vitals' event, taken a minute before the review.
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder).withdrawDeviation(eq(violation), anyString());
            verify(deviationRecorder, never()).reviseMetadata(any(), any());
            // Nothing is raised for a withdrawal.
            verify(intelligenceActionEvaluator, times(1)).evaluateOnDeviation(any(), any());
        }

        @Test
        void stepsDoneInOrder_eventsArrivingInOrder_noViolationAndNothingToWithdraw() {
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            // No completed successor when vitals completed, so not even a lookup.
            verify(deviationRecorder, never()).findDeviations(anyCollection(), any());
        }

        @Test
        void stepsDoneOutOfOrder_eventsArrivingInOrder_isAViolation() {
            // Vitals' event arrives first but vitals was taken after the review: the review was done
            // while vitals was outstanding, whatever order the events came in.
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder).recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION),
                    argThat(metadata -> List.of("vitals").equals(metadata.get("incompletePrerequisites"))));
        }

        @Test
        void stepsDoneOutOfOrder_eventsArrivingReversed_theViolationStays() {
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            // Vitals was done after the review: its completion resolves nothing, and the violation
            // already names it, so nothing is added either.
            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
            verify(deviationRecorder, times(1)).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            verify(deviationRecorder, never()).reviseMetadata(any(), any());
        }

        @Test
        void bothRecordedAtTheSameInstant_reviewArrivingFirst_isNoViolation() {
            // One encounter recording both: the order check is inclusive, as the SLA is.
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));
            OffsetDateTime encounter = now.minusMinutes(5);

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", encounter, true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", encounter, true);

            verify(deviationRecorder).withdrawDeviation(eq(violation), anyString());
        }

        @Test
        void bothRecordedAtTheSameInstant_vitalsArrivingFirst_isNoViolation() {
            OffsetDateTime encounter = now.minusMinutes(5);

            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", encounter, true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", encounter, true);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
        }

        @Test
        void eventsArrivingReversed_withoutClinicalTimes_keepTheArrivalOrderViolation() {
            // Either time a fallback (envelope or clock): the pair is not ordered by those times — the
            // review was recorded while vitals was outstanding, and that violation stands.
            when(clinicalTimeEvidence.bothClinical(any(), any())).thenReturn(false);
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            lenient().when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
            verify(deviationRecorder, never()).reviseMetadata(any(), any());
        }

        @Test
        void eventsArrivingInOrder_withAFallbackTime_raiseNoNewViolation() {
            // Vitals' completion time is a fallback later than the review's clinical time: under the
            // arrival rule vitals was done first, so no violation is invented from the comparison.
            when(clinicalTimeEvidence.bothClinical(any(), any())).thenReturn(false);

            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
        }

        @Test
        void aViolationNamingAnotherOutstandingPrerequisite_keepsIt() {
            // review also waits on triage (must), still outstanding: the violation stays, naming only it.
            StepInstance triage = openStep("triage");
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, triage, review));
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("vitals", "Vitals", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("triage", "Triage", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("review", "Review", List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals", "after-end", BigDecimal.ZERO, "d"),
                            new PlanDefinitionParser.RelatedStepInfo("triage", "after-end", BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of())));
            Deviation violation = violationOf(review, List.of("triage", "vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
            verify(deviationRecorder).reviseMetadata(eq(violation), argThat(metadata ->
                    List.of("triage").equals(metadata.get("incompletePrerequisites"))
                            && metadata.containsKey("completedActionId")));
        }

        @Test
        void aViolationNotNamingTheCompletedStep_isLeftAlone() {
            Deviation violation = violationOf(review, List.of("something-else"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
            verify(deviationRecorder, never()).reviseMetadata(any(), any());
        }

        @Test
        void anOptionalStepNamesNoViolation_soItsCompletionLooksForNone() {
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("vitals", "Vitals", List.of(), List.of(), null, 1, "could",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("review", "Review", List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals", "after-end", BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of())));
            vitals.setRequiredBehavior("could");

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).findDeviations(anyCollection(), any());
        }

        // ── A date with no time of day ──

        @Test
        void vitalsWithATime_thenAPrescriptionWithADateOnly_arrivingInOrder_isNoViolationAndNoRevision() {
            // Vitals at 09:15 (+03:00), then a prescription whose authoredOn is only that day. The date
            // resolves to midnight, before the vitals, but means the whole day: it cannot order the two.
            // So it is not a genuine clinical time, and the pair keeps the arrival order.
            StepInstance prescription = openStep("prescription");
            prescription.setSlaStatus(SlaStatus.OVERDUE); // already judged: its due date passed on the clock
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, prescription));
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("vitals", "Vitals", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("prescription", "Prescription", List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals", "after-end", BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of())));
            Set<UUID> genuine = new java.util.HashSet<>();
            when(clinicalTimeEvidence.bothClinical(any(), any())).thenAnswer(call ->
                    genuine.contains(call.<StepInstance>getArgument(0).getMatchedEventId())
                            && genuine.contains(call.<StepInstance>getArgument(1).getMatchedEventId()));

            completeAtClinicalTime(vitals, "Observation", "effectiveDateTime", "2026-07-16T09:15:00+03:00", genuine);
            completeAtClinicalTime(prescription, "MedicationRequest", "authoredOn", "2026-07-16", genuine);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            // A verdict already reached is not revised from a date.
            verify(slaScheduleService, never()).scheduleMetIfOnTime(eq(prescription), any());
            verify(slaScheduleService, never()).scheduleOverdueIfLateButNotMissed(eq(prescription), any());
        }

        /**
         * Complete {@code step} from a payload whose clinical-time field holds {@code value}, read by the real
         * extractor. Genuine, as {@code MatcherEngine} decides, only with a time of day.
         */
        private void completeAtClinicalTime(StepInstance step, String resourceType, String field, String value,
                                            Set<UUID> genuine) {
            ClinicalEventTimeExtractor.ClinicalTime clinicalTime =
                    new ClinicalEventTimeExtractor(new SimpleMeterRegistry()).extractWithPrecision(
                            ResourceType.fromCode(resourceType),
                            objectMapper.valueToTree(Map.of("resourceType", resourceType, field, value)));
            UUID eventId = UUID.randomUUID();
            if (clinicalTime.timeOfDay()) {
                genuine.add(eventId);
            }
            completeAndFollowUp(step, eventId, "test-source", clinicalTime.time(), clinicalTime.timeOfDay());
        }

        // ── A predecessor done after its successor, whose event arrives last ──
        // When review completed, vitals did not count as outstanding, so no violation was recorded then.
        // Vitals' late event shows it was done after the review. Whichever event arrives first, the
        // review ends with one ORDER_VIOLATION naming vitals.

        @Test
        void vitalsBackfilled_reviewArrivingFirst_recordsTheViolationWhenVitalsArrives() {
            // Vitals has no step instance when the review completes: backfill creates it afterwards.
            List<StepInstance> rows = new ArrayList<>(List.of(review));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenAnswer(call -> new ArrayList<>(rows));
            when(stepInstanceRepository.save(any())).thenAnswer(call -> {
                StepInstance saved = call.getArgument(0);
                if (saved.getId() == null) {
                    saved.setId(UUID.randomUUID()); // as the database assigns one
                }
                if (rows.stream().noneMatch(row -> row == saved)) {
                    rows.add(saved);
                }
                return saved;
            });
            Deviation violation = stubViolationRecorded();

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            StepInstance backfilledVitals = rows.stream()
                    .filter(row -> row.getActionId().equals("vitals")).findFirst().orElseThrow();

            completeAndFollowUp(backfilledVitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            assertViolationRecordedOnce(violation);
        }

        @Test
        void vitalsBackfilled_vitalsArrivingFirst_recordsTheSameViolation() {
            // The other arrival order: vitals' event comes first and creates its step instance.
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, review));
            Deviation violation = stubViolationRecorded();

            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            assertViolationRecordedOnce(violation);
        }

        @Test
        void vitalsMissed_reviewArrivingFirst_recordsTheViolationWhenVitalsArrives() {
            // Vitals' SLA is already MISSED when the review completes, so it counts as settled.
            vitals.setSlaStatus(SlaStatus.MISSED);
            Deviation violation = stubViolationRecorded();

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            assertViolationRecordedOnce(violation);
        }

        @Test
        void vitalsMissed_vitalsArrivingFirst_recordsTheSameViolation() {
            vitals.setSlaStatus(SlaStatus.MISSED);
            Deviation violation = stubViolationRecorded();

            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            assertViolationRecordedOnce(violation);
        }

        @Test
        void vitalsMissed_doneBeforeTheReview_isNoViolation() {
            vitals.setSlaStatus(SlaStatus.MISSED);

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
        }

        @Test
        void vitalsMissed_withoutClinicalTimes_keepsTheArrivalOrder() {
            // Either time a fallback: vitals' late event cannot show it was done after the review.
            vitals.setSlaStatus(SlaStatus.MISSED);
            when(clinicalTimeEvidence.bothClinical(any(), any())).thenReturn(false);

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            verify(deviationRecorder, never()).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            verify(deviationRecorder, never()).findDeviations(anyCollection(), any());
        }

        @Test
        void aRevealedViolation_runAgain_isNotRecordedTwice() {
            // A replay runs the checks again: the violation already names vitals, so nothing changes.
            vitals.setSlaStatus(SlaStatus.MISSED);
            Deviation violation = stubViolationRecorded();
            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));

            orderViolationDetector.recordRevealedViolations(enrollmentLoader.lockAndLoad(protocolInstance), vitals);

            assertViolationRecordedOnce(violation);
            verify(deviationRecorder, never()).reviseMetadata(any(), any());
        }

        @Test
        void aViolationNamingAnotherPrerequisite_gainsTheLateOne() {
            // review was done while triage was outstanding, and before vitals, which was MISSED then.
            StepInstance triage = openStep("triage");
            vitals.setSlaStatus(SlaStatus.MISSED);
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, triage, review));
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("vitals", "Vitals", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("triage", "Triage", List.of(), List.of(), null, 1, "must",
                            List.of()),
                    new PlanDefinitionParser.StepMetadata("review", "Review", List.of(), List.of(
                            new PlanDefinitionParser.RelatedStepInfo("vitals", "after-end", BigDecimal.ZERO, "d"),
                            new PlanDefinitionParser.RelatedStepInfo("triage", "after-end", BigDecimal.ZERO, "d")),
                            null, 1, "must", List.of())));
            Deviation violation = violationOf(review, List.of("triage"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            when(deviationRecorder.findDeviations(anyCollection(), eq(DeviationType.ORDER_VIOLATION)))
                    .thenReturn(List.of(violation));

            completeAndFollowUp(review, UUID.randomUUID(), "test-source", now.minusMinutes(2), true);
            completeAndFollowUp(vitals, UUID.randomUUID(), "test-source", now.minusMinutes(1), true);

            verify(deviationRecorder, times(1)).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            verify(deviationRecorder).reviseMetadata(eq(violation), argThat(metadata ->
                    List.of("triage", "vitals").equals(metadata.get("incompletePrerequisites"))
                            && metadata.containsKey("completedActionId")));
            // The violation was raised once, when it was recorded.
            verify(intelligenceActionEvaluator, times(1)).evaluateOnDeviation(any(), any());
        }

        /** The review's ORDER_VIOLATION naming vitals, returned when it is recorded. */
        private Deviation stubViolationRecorded() {
            Deviation violation = violationOf(review, List.of("vitals"));
            when(deviationRecorder.recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION), any()))
                    .thenReturn(violation);
            return violation;
        }

        /** The review has exactly one ORDER_VIOLATION, naming vitals, raised once. */
        private void assertViolationRecordedOnce(Deviation violation) {
            verify(deviationRecorder, times(1)).recordDeviation(any(), eq(DeviationType.ORDER_VIOLATION), any());
            verify(deviationRecorder).recordDeviation(eq(review), eq(DeviationType.ORDER_VIOLATION),
                    argThat(metadata -> List.of("vitals").equals(metadata.get("incompletePrerequisites"))
                            && "review".equals(metadata.get("completedActionId"))));
            verify(intelligenceActionEvaluator, times(1)).evaluateOnDeviation(review, violation);
            verify(deviationRecorder, never()).withdrawDeviation(any(), any());
        }
    }

    @Nested
    class BackfillMissingMandatorySteps {

        /**
         * The emr-service-protocol journey: an explicit forward chain. Nesting is not modelled here
         * because it carries no ordering of its own — the chain is what {@code relatedAction}
         * declares. Mandatory ("must"): vitals-recording, consultation, diagnosis.
         */
        private List<PlanDefinitionParser.StepMetadata> emrJourney() {
            return List.of(
                    action("visit-encounter", null, null),
                    action("vitals-recording", "visit-encounter", "must"),
                    action("consultation", "vitals-recording", "must"),
                    action("chief-complaints", "consultation", null),
                    action("history-assessment", "chief-complaints", "could"),
                    action("lab-order", "history-assessment", null),
                    action("lab-results", "lab-order", null),
                    action("diagnosis", "lab-results", "must"),
                    action("treatment", "diagnosis", null),
                    action("referral", "treatment", "could"));
        }

        private PlanDefinitionParser.StepMetadata action(String id, String prerequisiteActionId,
                                                         String requiredBehavior) {
            return action(id, prerequisiteActionId, requiredBehavior, 1);
        }

        /** A step that comes after {@code prerequisiteActionId} — relatedAction names what it depends on. */
        private PlanDefinitionParser.StepMetadata action(String id, String prerequisiteActionId,
                                                         String requiredBehavior,
                                                         Integer toleranceDays) {
            List<PlanDefinitionParser.RelatedStepInfo> related = prerequisiteActionId == null
                    ? List.of()
                    : List.of(new PlanDefinitionParser.RelatedStepInfo(
                            prerequisiteActionId, "after-end", BigDecimal.ZERO, "d"));
            return new PlanDefinitionParser.StepMetadata(id, id, List.of(), related,
                    null, toleranceDays, requiredBehavior, List.of());
        }

        private void stubGraph(List<PlanDefinitionParser.StepMetadata> steps) {
            stubProtocol(steps);
        }

        private Map<String, StepInstance> capturedStepsExcept(String... actionIds) {
            ArgumentCaptor<StepInstance> captor = ArgumentCaptor.forClass(StepInstance.class);
            verify(stepInstanceRepository, atLeastOnce()).save(captor.capture());
            Set<String> excluded = Set.of(actionIds);
            return captor.getAllValues().stream()
                    .filter(s -> !excluded.contains(s.getActionId()))
                    .collect(Collectors.toMap(StepInstance::getActionId, s -> s, (a, b) -> a));
        }

        @Test
        void stepCompletedWithNoPrecedingRows_backfillsMandatoryStepsAsPending() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC).minusDays(1);

            // Only `treatment` was ever recorded — its predecessors have no step_instance row,
            // so the journey view shows them as "not started" and the scheduler cannot see them.
            StepInstance treatment = buildStepWithProtocol(protocolInstance, "treatment",
                    StepStatus.NOT_STARTED, null, occurredAt.minusHours(2), occurredAt.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(treatment));
            stubGraph(emrJourney());

            completeAndFollowUp(treatment, UUID.randomUUID(), "ebuzima", occurredAt, true);

            Map<String, StepInstance> backfilled = capturedStepsExcept("treatment");

            // Mandatory only: history-assessment/referral are `could`, and visit-encounter,
            // chief-complaints, lab-order, lab-results declare no requiredBehavior.
            assertEquals(Set.of("vitals-recording", "consultation", "diagnosis"), backfilled.keySet());
            backfilled.values().forEach(step -> {
                assertEquals(StepStatus.NOT_STARTED, step.getStepStatus());
                assertNull(step.getSlaStatus(), "sla_status is null until a threshold falls due");
                assertEquals("must", step.getRequiredBehavior());
                assertEquals(0, step.getRepeatIndex());
                // Anchored to the clinical completion time, with tolerance-derived thresholds so
                // the evaluator drives them OVERDUE then MISSED if they are never recorded.
                SlaThresholdReader.SlaThresholds scheduled = scheduledFor(step.getActionId());
                assertEquals(treatment.getCompletedAt(), scheduled.dueDate());
                assertEquals(treatment.getCompletedAt().plusDays(1), scheduled.missedDate());
            });
        }

        @Test
        void mandatoryStepWithExistingTerminalRow_notBackfilledAgain() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);

            StepInstance missedDiagnosis = buildStepWithProtocol(protocolInstance, "diagnosis",
                    StepStatus.NOT_STARTED, SlaStatus.MISSED, occurredAt.minusDays(5), occurredAt.minusDays(4));
            StepInstance treatment = buildStepWithProtocol(protocolInstance, "treatment",
                    StepStatus.NOT_STARTED, null, occurredAt.minusHours(2), occurredAt.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(missedDiagnosis, treatment));
            stubGraph(emrJourney());

            completeAndFollowUp(treatment, UUID.randomUUID(), "ebuzima", occurredAt, true);

            // A mandatory action with any row — here a terminal MISSED one — is left alone.
            assertEquals(Set.of("vitals-recording", "consultation"),
                    capturedStepsExcept("treatment", "diagnosis").keySet());
        }

        @Test
        void inOrderCompletion_noMandatoryGap_backfillsNothing() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);

            StepInstance visit = buildStepWithProtocol(protocolInstance, "visit-encounter",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(3), occurredAt.minusHours(2));
            StepInstance vitals = buildStepWithProtocol(protocolInstance, "vitals-recording",
                    StepStatus.NOT_STARTED, null, occurredAt.minusHours(1), occurredAt.plusDays(1));
            vitals.setRequiredBehavior("must");

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(visit, vitals));
            stubGraph(emrJourney());

            completeAndFollowUp(vitals, UUID.randomUUID(), "ebuzima", occurredAt, true);

            // `consultation` is created by progressive instantiation (vitals-recording's dependent),
            // and nothing else — no mandatory action is missing at this point in the journey.
            assertEquals(Set.of("consultation"), capturedStepsExcept("vitals-recording").keySet());
        }

        @Test
        void completingNestedSubStep_doesNotBackfillMandatoryStepStillAheadInChain() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);

            StepInstance vitals = buildStepWithProtocol(protocolInstance, "vitals-recording",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(3), occurredAt.minusHours(2));
            StepInstance consultation = buildStepWithProtocol(protocolInstance, "consultation",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(2), occurredAt.minusHours(1));
            StepInstance chiefComplaints = buildStepWithProtocol(protocolInstance, "chief-complaints",
                    StepStatus.NOT_STARTED, null, occurredAt.minusHours(1), occurredAt.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, consultation, chiefComplaints));
            stubGraph(emrJourney());

            completeAndFollowUp(chiefComplaints, UUID.randomUUID(), "ebuzima", occurredAt, true);

            // `diagnosis` is mandatory and shares the completed step's nesting group, but the
            // forward chain has not reached it — backfilling it here would stamp it with this
            // completion's time and flatten the schedule its own relatedAction offsets define.
            // It stays out until progress past it appears (or its own trigger fires), and protocol
            // completion is gated on it regardless. `history-assessment` is `could`, so progressive
            // instantiation skips it too — nothing at all is created.
            assertTrue(capturedStepsExcept("chief-complaints").isEmpty());
        }

        @Test
        void mandatoryStepAheadIsBackfilledOnceProgressPastItAppears() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);

            StepInstance vitals = buildStepWithProtocol(protocolInstance, "vitals-recording",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(3), occurredAt.minusHours(2));
            StepInstance consultation = buildStepWithProtocol(protocolInstance, "consultation",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(2), occurredAt.minusHours(1));
            StepInstance chiefComplaints = buildStepWithProtocol(protocolInstance, "chief-complaints",
                    StepStatus.COMPLETED, SlaStatus.MET, occurredAt.minusHours(1), occurredAt);
            // `treatment` arrives on its own trigger, skipping over `diagnosis`
            StepInstance treatment = buildStepWithProtocol(protocolInstance, "treatment",
                    StepStatus.NOT_STARTED, null, occurredAt.minusMinutes(30), occurredAt.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(vitals, consultation, chiefComplaints, treatment));
            stubGraph(emrJourney());

            completeAndFollowUp(treatment, UUID.randomUUID(), "ebuzima", occurredAt, true);

            // `diagnosis` is now a predecessor of observed progress, so it is genuinely late and
            // gets materialized.
            assertEquals(Set.of("diagnosis"), capturedStepsExcept("treatment").keySet());
        }

        @Test
        void actionWithoutToleranceDays_backfilledWithoutOverdueAndMissedDates() {
            ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
            OffsetDateTime occurredAt = OffsetDateTime.now(ZoneOffset.UTC);

            StepInstance consultation = buildStepWithProtocol(protocolInstance, "consultation",
                    StepStatus.NOT_STARTED, null, occurredAt.minusHours(1), occurredAt.plusDays(1));

            when(stepInstanceRepository.save(any())).thenAnswer(i -> i.getArgument(0));
            when(stepInstanceRepository.findByProtocolInstanceId(protocolInstance.getId()))
                    .thenReturn(List.of(consultation));
            stubGraph(List.of(
                    action("vitals-recording", null, "must", null),
                    action("consultation", "vitals-recording", "must", null)));

            completeAndFollowUp(consultation, UUID.randomUUID(), "ebuzima", occurredAt, true);

            StepInstance backfilled = capturedStepsExcept("consultation").get("vitals-recording");
            assertNotNull(backfilled);
            assertEquals(StepStatus.NOT_STARTED, backfilled.getStepStatus());
            assertNull(backfilled.getSlaStatus(), "sla_status is null until a threshold falls due");
            SlaThresholdReader.SlaThresholds scheduled = scheduledFor("vitals-recording");
            assertEquals(consultation.getCompletedAt(), scheduled.dueDate());
            // No tolerance-days extension: there is no MISSED_DATE_REACHED row to schedule.
            assertNull(scheduled.missedDate());
        }
    }

    // ── Helpers ──

    private ProtocolInstance buildProtocolInstance() {
        return ProtocolInstance.builder()
                .id(UUID.randomUUID())
                .patientId("patient-1")
                .status(ProtocolInstanceStatus.ACTIVE)
                .build();
    }

    private ProtocolInstance buildProtocolInstanceWithDefinition() {
        ProtocolDefinition protocolDef = ProtocolDefinition.builder()
                .id(UUID.randomUUID())
                .url("http://openphc.org/PlanDefinition/anc-high-risk")
                .version("1.0.0")
                .definition(objectMapper.createObjectNode().put("resourceType", "PlanDefinition"))
                .build();

        return ProtocolInstance.builder()
                .id(UUID.randomUUID())
                .patientId("patient-1")
                .protocolDefinition(protocolDef)
                .status(ProtocolInstanceStatus.ACTIVE)
                .build();
    }

    private StepInstance buildStep(StepStatus stepStatus, SlaStatus slaStatus,
                                   OffsetDateTime dueDate, OffsetDateTime missedDate) {
        ProtocolInstance protocolInstance = buildProtocolInstanceWithDefinition();
        StepInstance step = StepInstance.builder()
                .id(UUID.randomUUID())
                .protocolInstance(protocolInstance)
                .actionId("action-1")
                .repeatIndex(0)
                .stepStatus(stepStatus)
                .slaStatus(slaStatus)
                .build();
        stubThresholds(step, dueDate, missedDate);
        return step;
    }

    private StepInstance buildStepWithProtocol(ProtocolInstance protocolInstance, String actionId,
                                               StepStatus stepStatus, SlaStatus slaStatus,
                                               OffsetDateTime dueDate, OffsetDateTime missedDate) {
        StepInstance step = StepInstance.builder()
                .id(UUID.randomUUID())
                .protocolInstance(protocolInstance)
                .actionId(actionId)
                .repeatIndex(0)
                .stepStatus(stepStatus)
                .slaStatus(slaStatus)
                .build();
        stubThresholds(step, dueDate, missedDate);
        return step;
    }

    /**
     * The thresholds {@code createStep} scheduled for the step with the given actionId — captured from
     * the schedule call, since they are no longer stored on the step itself.
     */
    private SlaThresholdReader.SlaThresholds scheduledFor(String actionId) {
        return scheduledForAll(actionId).stream().findFirst().orElse(null);
    }

    /** Every set of thresholds scheduled for {@code actionId}, in creation order (recurring steps). */
    private List<SlaThresholdReader.SlaThresholds> scheduledForAll(String actionId) {
        ArgumentCaptor<StepInstance> stepCaptor = ArgumentCaptor.forClass(StepInstance.class);
        ArgumentCaptor<OffsetDateTime> dueCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<OffsetDateTime> missedCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(slaScheduleService, atLeastOnce())
                .schedule(stepCaptor.capture(), dueCaptor.capture(), missedCaptor.capture());

        List<SlaThresholdReader.SlaThresholds> matches = new ArrayList<>();
        List<StepInstance> steps = stepCaptor.getAllValues();
        for (int i = 0; i < steps.size(); i++) {
            if (actionId.equals(steps.get(i).getActionId())) {
                matches.add(new SlaThresholdReader.SlaThresholds(
                        dueCaptor.getAllValues().get(i), missedCaptor.getAllValues().get(i)));
            }
        }
        return matches;
    }

    /** Stand in for the step_sla_state_transition rows this step would have been scheduled with. */
    private void stubThresholds(StepInstance step, OffsetDateTime dueDate, OffsetDateTime missedDate) {
        lenient().when(slaThresholdReader.getThresholds(step.getId()))
                .thenReturn(new SlaThresholdReader.SlaThresholds(dueDate, missedDate));
    }
}
