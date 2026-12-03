package org.openphc.cce.matcher.service;

import tools.jackson.databind.json.JsonMapper;
import org.openphc.cce.common.intelligence.IntelligenceActionEvaluator;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.hl7.fhir.r4.model.ResourceType;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openphc.cce.matcher.domain.entity.MatcherEventLog;
import org.openphc.cce.common.entity.ProtocolDefinition;
import org.openphc.cce.common.entity.ProtocolInstance;
import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.common.enums.ProcessingStatus;
import org.openphc.cce.common.enums.ProtocolInstanceStatus;
import org.openphc.cce.common.enums.SlaStatus;
import org.openphc.cce.common.enums.StepStatus;
import org.openphc.cce.common.fhir.FhirExpressionEvaluator;
import org.openphc.cce.common.fhir.ParsedProtocolCache;
import org.openphc.cce.common.fhir.PlanDefinitionParser;
import org.openphc.cce.common.fhir.ResourceTypeDetector;
import org.openphc.cce.common.fhir.UnsupportedExpressionLanguageException;
import org.openphc.cce.common.event.CloudEventMessage;
import org.openphc.cce.common.fhir.ClinicalEventTimeExtractor;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class MatcherEngineTest {

    @Mock private MatcherEventLogService eventLogService;
    @Mock private ResourceTypeDetector resourceTypeDetector;
    @Mock private EventCodesExtractor eventCodesExtractor;
    @Mock private TriggerMatchingService triggerMatchingService;
    @Mock private FhirExpressionEvaluator fhirExpressionEvaluator;
    @Mock private ProtocolDefinitionService protocolDefinitionService;
    @Mock private ProtocolInstanceService protocolInstanceService;
    @Mock private StepInstanceService stepInstanceService;
    @Mock private EnrollmentLoader enrollmentLoader;
    @Mock private OrderViolationDetector orderViolationDetector;
    @Mock private ProgressiveInstantiationService progressiveInstantiationService;
    @Mock private MandatoryStepBackfillService mandatoryStepBackfillService;
    @Mock private ParsedProtocolCache parsedProtocolCache;
    @Mock private IntelligenceActionEvaluator intelligenceActionEvaluator;
    @Mock private ClinicalEventTimeExtractor clinicalEventTimeExtractor;

    private MeterRegistry meterRegistry;
    private MatcherEngine engine;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        objectMapper = JsonMapper.builder().build();
        meterRegistry = new SimpleMeterRegistry();
        engine = new MatcherEngine(eventLogService, resourceTypeDetector, eventCodesExtractor,
                triggerMatchingService, fhirExpressionEvaluator,
                protocolDefinitionService, protocolInstanceService,
                stepInstanceService, enrollmentLoader, orderViolationDetector,
                progressiveInstantiationService, mandatoryStepBackfillService, parsedProtocolCache,
                intelligenceActionEvaluator, clinicalEventTimeExtractor, meterRegistry);
    }

    @Nested
    class DuplicateEvent {

        @Test
        void duplicateEvent_skipsProcessing_andWritesNoSecondLogRow() {
            // (cloudevents_id, source) is unique in matcher_event_log, so a second row for the same
            // event would violate it and send the event round the retry loop to the dead-letter topic.
            CloudEventMessage event = buildEvent();
            when(eventLogService.isDuplicate(event.getId(), event.getSource())).thenReturn(true);

            engine.processInboundEvent(event);

            verify(eventLogService, never()).recordEvent(any(), any());
            verify(triggerMatchingService, never()).findStructuralMatches(any(), any());
            verify(stepInstanceService, never()).completeStepInstance(any(), any(), any(), any(), anyBoolean());

            assertEquals(1.0, meterRegistry.counter("cce.events.duplicate").count());
        }
    }

    @Nested
    class ZeroMatch {

        @Test
        void noMatches_zeroMatchStatusLogged() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Observation), any())).thenReturn(List.of());
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());

            engine.processInboundEvent(event);

            verify(eventLogService, never()).updateStatus(any(), eq(ProcessingStatus.MATCHED));
            assertEquals(1.0, meterRegistry.counter("cce.events.matched", "status", "zero_match").count());
        }
    }

    @Nested
    class SingleMatch {

        @Test
        void singleMatch_enrollmentAndStepCompletion() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance step = buildActionableStep(protocolInstance, "bp-check");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Observation), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "bp-check")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            mockParserReturnsNoCondition(protocolDef, "bp-check");
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("bp-check"), any(), any()))
                    .thenReturn(step);
            Enrollment enrollment = new Enrollment(protocolInstance, null, List.of());
            when(enrollmentLoader.lockAndLoad(protocolInstance)).thenReturn(enrollment);

            engine.processInboundEvent(event);

            verify(protocolInstanceService).enrollPatient(eq("patient-1"), eq(protocolDef), any());
            // The core flow, then what follows from the completion, in order: backfill runs last.
            var inOrder = inOrder(stepInstanceService, enrollmentLoader, orderViolationDetector,
                    progressiveInstantiationService, mandatoryStepBackfillService, intelligenceActionEvaluator);
            inOrder.verify(stepInstanceService).completeStepInstance(
                    eq(step), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            inOrder.verify(enrollmentLoader).lockAndLoad(protocolInstance);
            inOrder.verify(orderViolationDetector).detectOrderViolations(enrollment, step);
            // Then, as a predecessor: the violations of steps already completed after it that it resolves.
            inOrder.verify(orderViolationDetector).withdrawResolvedViolations(enrollment, step);
            // And the violations of steps already completed before it that it reveals.
            inOrder.verify(orderViolationDetector).recordRevealedViolations(enrollment, step);
            inOrder.verify(progressiveInstantiationService).instantiateDependents(enrollment, step);
            inOrder.verify(mandatoryStepBackfillService).backfillMissingMandatorySteps(enrollment, step);
            inOrder.verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step), any());
            verify(eventLogService).updateStatus(eventLog, ProcessingStatus.MATCHED);
            assertEquals(1.0, meterRegistry.counter("cce.events.matched", "status", "matched").count());
        }

        @Test
        void enrollment_usesClinicalOccurrenceTimeNotProcessingClock() {
            // enrolled_at must be based on when the clinical act happened (event_time), not now(),
            // so downstream cohort date-filtering reflects clinical enrollment. Regression guard for
            // the fix that repointed enrollment from OffsetDateTime.now() to resolveOccurredAt(event).
            OffsetDateTime clinicalTime = OffsetDateTime.of(2026, 3, 15, 10, 0, 0, 0, ZoneOffset.UTC);
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance step = buildActionableStep(protocolInstance, "bp-check");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Observation), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "bp-check")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            mockParserReturnsNoCondition(protocolDef, "bp-check");
            // The FHIR payload resolves to a clinical occurrence time distinct from the envelope/processing clock.
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.Observation), any())).thenReturn(withTimeOfDay(clinicalTime));
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("bp-check"), any(), any()))
                    .thenReturn(step);

            engine.processInboundEvent(event);

            ArgumentCaptor<OffsetDateTime> enrolledAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(protocolInstanceService).enrollPatient(eq("patient-1"), eq(protocolDef), enrolledAt.capture());
            assertEquals(clinicalTime, enrolledAt.getValue(),
                    "enrolled_at must be the clinical occurrence time, not the processing clock");
        }
    }

    @Nested
    class MultipleMatches {

        @Test
        void multipleMatches_eachCreatesOwnStep() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId1 = UUID.randomUUID();
            UUID protocolDefId2 = UUID.randomUUID();
            ProtocolDefinition protocolDef1 = buildProtocolDefinition(protocolDefId1);
            ProtocolDefinition protocolDef2 = buildProtocolDefinition(protocolDefId2);
            ProtocolInstance instance1 = buildProtocolInstance(protocolDef1);
            ProtocolInstance instance2 = buildProtocolInstance(protocolDef2);
            StepInstance step1 = buildActionableStep(instance1, "action-a");
            StepInstance step2 = buildActionableStep(instance2, "action-b");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Encounter);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Encounter), any()))
                    .thenReturn(List.of(
                            new MatchedStep(protocolDefId1, "action-a"),
                            new MatchedStep(protocolDefId2, "action-b")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId1)).thenReturn(protocolDef1);
            when(protocolDefinitionService.findById(protocolDefId2)).thenReturn(protocolDef2);

            // Use anyString() since both definitions have same JSON; return action list covering both
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("action-a", "Action A",
                            List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                            List.of(), null, null, null, List.of()),
                    new PlanDefinitionParser.StepMetadata("action-b", "Action B",
                            List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                            List.of(), null, null, null, List.of())));
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef1), any()))
                    .thenReturn(instance1);
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef2), any()))
                    .thenReturn(instance2);
            when(stepInstanceService.stepInstanceForEvent(eq(instance1), eq("action-a"), any(), any())).thenReturn(step1);
            when(stepInstanceService.stepInstanceForEvent(eq(instance2), eq("action-b"), any(), any())).thenReturn(step2);

            engine.processInboundEvent(event);

            verify(stepInstanceService).completeStepInstance(eq(step1), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            verify(stepInstanceService).completeStepInstance(eq(step2), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step1), any());
            verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step2), any());
            verify(eventLogService).updateStatus(eventLog, ProcessingStatus.MATCHED);
        }
    }

    @Nested
    class ConditionOnlyTrigger {

        @Test
        void conditionOnlyTrigger_matchedViaTier2() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance step = buildActionableStep(protocolInstance, "condition-action");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(any(), any())).thenReturn(List.of());
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of(
                    new org.openphc.cce.matcher.service.ConditionOnlyTrigger(
                            protocolDefId, "condition-action", "text/jsonlogic", "{\"==\": [1, 1]}")));
            when(fhirExpressionEvaluator.evaluate(eq("text/jsonlogic"), eq("{\"==\": [1, 1]}"), any()))
                    .thenReturn(true);
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("condition-action"), any(), any()))
                    .thenReturn(step);

            engine.processInboundEvent(event);

            verify(stepInstanceService).completeStepInstance(eq(step), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step), any());
            verify(eventLogService).updateStatus(eventLog, ProcessingStatus.MATCHED);
        }
    }

    @Nested
    class ExplicitMatch {

        @Test
        void explicitMatch_bypassesTierMatching() {
            UUID protocolInstanceId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(UUID.randomUUID());
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            protocolInstance.setId(protocolInstanceId);
            StepInstance step = buildActionableStep(protocolInstance, "explicit-action");

            CloudEventMessage event = buildEvent();
            event.setActionid("explicit-action");
            event.setProtocolinstanceid(protocolInstanceId.toString());

            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(protocolInstanceService.findById(protocolInstanceId)).thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("explicit-action"), any(), any()))
                    .thenReturn(step);

            engine.processInboundEvent(event);

            verify(stepInstanceService).completeStepInstance(eq(step), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            // An explicit match runs what follows from the completion too.
            verify(orderViolationDetector).detectOrderViolations(any(), eq(step));
            verify(progressiveInstantiationService).instantiateDependents(any(), eq(step));
            verify(mandatoryStepBackfillService).backfillMissingMandatorySteps(any(), eq(step));
            verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step), any());
            verify(eventLogService).updateStatus(eventLog, ProcessingStatus.MATCHED);
            // Should NOT call tier matching
            verify(triggerMatchingService, never()).findStructuralMatches(any(), any());
        }
    }

    @Nested
    class ExistingEnrollment {

        @Test
        void existingEnrollment_stepCompletedWithoutReEnrollment() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance existingInstance = buildProtocolInstance(protocolDef);
            StepInstance step = buildActionableStep(existingInstance, "follow-up");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Observation), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "follow-up")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            mockParserReturnsNoCondition(protocolDef, "follow-up");
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(existingInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(existingInstance), eq("follow-up"), any(), any()))
                    .thenReturn(step);

            engine.processInboundEvent(event);

            // enrollPatient is called but returns existing instance (idempotent)
            verify(protocolInstanceService).enrollPatient(eq("patient-1"), eq(protocolDef), any());
            verify(stepInstanceService).completeStepInstance(eq(step), eq(eventLog.getId()), eq(event.getSource()), any(), anyBoolean());
            verify(intelligenceActionEvaluator).evaluateOnCompletion(eq(step), any());
        }
    }

    @Nested
    class Tier2ConditionFails {

        @Test
        void tier2ConditionFails_candidateFilteredOut() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Observation), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "conditional-action")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            // No findById stub: the candidate is filtered out before enrollment, and the parsed-protocol
            // cache takes the definition JSON as a supplier that a cache hit never invokes.

            // Parser returns action with a condition that fails
            mockParserReturnsWithCondition(protocolDef, "conditional-action",
                    "text/jsonlogic", "{\"==\": [1, 0]}");
            when(fhirExpressionEvaluator.evaluate(eq("text/jsonlogic"), eq("{\"==\": [1, 0]}"), any()))
                    .thenReturn(false);

            engine.processInboundEvent(event);

            verify(stepInstanceService, never()).completeStepInstance(any(), any(), any(), any(), anyBoolean());
            verify(eventLogService, never()).updateStatus(any(), eq(ProcessingStatus.MATCHED));
            assertEquals(1.0, meterRegistry.counter("cce.events.matched", "status", "zero_match").count());
        }
    }

    @Nested
    class UnsupportedExpression {

        @Test
        void unsupportedExpressionLanguage_propagatesException() {
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(any(), any())).thenReturn(List.of());
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of(
                    new org.openphc.cce.matcher.service.ConditionOnlyTrigger(
                            protocolDefId, "action-cql", "text/cql", "some-expression")));
            when(fhirExpressionEvaluator.evaluate(eq("text/cql"), any(), any()))
                    .thenThrow(new UnsupportedExpressionLanguageException("text/cql"));

            assertThrows(UnsupportedExpressionLanguageException.class,
                    () -> engine.processInboundEvent(event));
        }
    }

    @Nested
    class FutureDatedEvent {

        // A source whose clock runs ahead, or that labels local time as UTC (Tiberbu sends Kenyan time
        // with +00:00, three hours ahead), sends an occurrence time in the future. The step the event
        // creates is due the moment it is created; completing it must not land after that moment, or
        // the step reads as late (no MET row, an OVERDUE deviation) for work recorded on time.
        //
        // A step instance the event creates is due at the clock reading passed to stepInstanceForEvent as
        // `now` (see StepInstanceServiceTest.StepInstanceForEvent), so these compare the completion time
        // with that reading.

        @Test
        void initialStep_isCompletedAtItsDueDate_andEnrolmentIsNotInTheFuture() {
            OffsetDateTime threeHoursAhead = OffsetDateTime.now(ZoneOffset.UTC).plusHours(3);
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance newStep = buildActionableStep(protocolInstance, "consent-request");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Consent);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Consent), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "consent-request")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("consent-request", "Consent Requested",
                            List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                            List.of(), null, null, "must", List.of())));
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.Consent), any())).thenReturn(withTimeOfDay(threeHoursAhead));
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("consent-request"), any(), any()))
                    .thenReturn(newStep);

            engine.processInboundEvent(event);
            OffsetDateTime afterProcessing = OffsetDateTime.now(ZoneOffset.UTC);

            ArgumentCaptor<OffsetDateTime> dueDate = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).stepInstanceForEvent(eq(protocolInstance), eq("consent-request"),
                    dueDate.capture(), any());
            ArgumentCaptor<OffsetDateTime> completedAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).completeStepInstance(eq(newStep), eq(eventLog.getId()), eq(event.getSource()),
                    completedAt.capture(), eq(false));
            // Clamped to the clock, it is no longer the clinical time: recorded as a fallback.
            verify(eventLogService).recordOccurredAtClinical(eventLog, false);
            ArgumentCaptor<OffsetDateTime> enrolledAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(protocolInstanceService).enrollPatient(eq("patient-1"), eq(protocolDef), enrolledAt.capture());

            assertEquals(dueDate.getValue(), completedAt.getValue(),
                    "a step completed by the event that created it must land on its due date, not after it");
            assertFalse(completedAt.getValue().isAfter(afterProcessing), "completed_at must not be in the future");
            assertEquals(completedAt.getValue(), enrolledAt.getValue(), "enrolled_at must not be in the future either");
        }

        @Test
        void explicitMatch_newStep_isCompletedAtItsDueDate() {
            OffsetDateTime threeHoursAhead = OffsetDateTime.now(ZoneOffset.UTC).plusHours(3);
            UUID protocolInstanceId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(UUID.randomUUID());
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            protocolInstance.setId(protocolInstanceId);
            StepInstance newStep = buildActionableStep(protocolInstance, "new-action");

            CloudEventMessage event = buildEvent();
            event.setActionid("new-action");
            event.setProtocolinstanceid(protocolInstanceId.toString());
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(protocolInstanceService.findById(protocolInstanceId)).thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("new-action"), any(), any()))
                    .thenReturn(newStep);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Observation);
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.Observation), any())).thenReturn(withTimeOfDay(threeHoursAhead));

            engine.processInboundEvent(event);

            ArgumentCaptor<OffsetDateTime> dueDate = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).stepInstanceForEvent(eq(protocolInstance), eq("new-action"),
                    dueDate.capture(), any());
            ArgumentCaptor<OffsetDateTime> completedAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).completeStepInstance(eq(newStep), eq(eventLog.getId()), eq(event.getSource()),
                    completedAt.capture(), eq(false));

            assertEquals(dueDate.getValue(), completedAt.getValue());
        }

        @Test
        void pastOccurrenceTime_isKept_andLandsBeforeTheDueDate() {
            OffsetDateTime anHourAgo = OffsetDateTime.now(ZoneOffset.UTC).minusHours(1);
            CloudEventMessage event = buildEvent();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance newStep = buildActionableStep(protocolInstance, "first-step");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Encounter);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Encounter), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "first-step")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("first-step", "First Step",
                            List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                            List.of(), null, null, "must", List.of())));
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.Encounter), any())).thenReturn(withTimeOfDay(anHourAgo));
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("first-step"), any(), any()))
                    .thenReturn(newStep);

            engine.processInboundEvent(event);

            ArgumentCaptor<OffsetDateTime> dueDate = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).stepInstanceForEvent(eq(protocolInstance), eq("first-step"),
                    dueDate.capture(), any());
            ArgumentCaptor<OffsetDateTime> completedAt = ArgumentCaptor.forClass(OffsetDateTime.class);
            verify(stepInstanceService).completeStepInstance(eq(newStep), eq(eventLog.getId()), eq(event.getSource()),
                    completedAt.capture(), eq(true));
            verify(eventLogService).recordOccurredAtClinical(eventLog, true);

            assertEquals(anHourAgo, completedAt.getValue(), "a past occurrence time is the completion time as it is");
            assertTrue(completedAt.getValue().isBefore(dueDate.getValue()));
        }

        @Test
        void noClinicalTimeInThePayload_theEnvelopeTimeIsUsed_andRecordedAsAFallback() {
            OffsetDateTime envelopeTime = OffsetDateTime.now(ZoneOffset.UTC).minusDays(2);
            CloudEventMessage event = buildEvent();
            event.setTime(envelopeTime);
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);
            UUID protocolDefId = UUID.randomUUID();
            ProtocolDefinition protocolDef = buildProtocolDefinition(protocolDefId);
            ProtocolInstance protocolInstance = buildProtocolInstance(protocolDef);
            StepInstance newStep = buildActionableStep(protocolInstance, "first-step");

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.Encounter);
            when(eventCodesExtractor.extractCodes(event.getData())).thenReturn(List.of());
            when(triggerMatchingService.findStructuralMatches(eq(ResourceType.Encounter), any()))
                    .thenReturn(List.of(new MatchedStep(protocolDefId, "first-step")));
            when(triggerMatchingService.getConditionOnlyTriggers()).thenReturn(List.of());
            when(protocolDefinitionService.findById(protocolDefId)).thenReturn(protocolDef);
            stubProtocol(List.of(
                    new PlanDefinitionParser.StepMetadata("first-step", "First Step",
                            List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                            List.of(), null, null, "must", List.of())));
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.Encounter), any())).thenReturn(null);
            when(protocolInstanceService.enrollPatient(eq("patient-1"), eq(protocolDef), any()))
                    .thenReturn(protocolInstance);
            when(stepInstanceService.stepInstanceForEvent(eq(protocolInstance), eq("first-step"), any(), any()))
                    .thenReturn(newStep);

            engine.processInboundEvent(event);

            // When the event was sent, not when the work was done: neither ordered against a clinical
            // time nor used to revise a verdict.
            verify(stepInstanceService).completeStepInstance(eq(newStep), eq(eventLog.getId()), eq(event.getSource()),
                    eq(envelopeTime), eq(false));
            verify(eventLogService).recordOccurredAtClinical(eventLog, false);
        }
    }

    @Nested
    class TimeOfDay {

        // A FHIR date means the whole day. It resolves to midnight, but cannot say whether a prescription
        // came before or after vitals taken at 09:15 that day. So it is stamped on the completion as
        // before, but recorded as a fallback: not ordered against a clinical time, and no revision.
        // These read the payload with the real extractor.

        private final ClinicalEventTimeExtractor realExtractor = new ClinicalEventTimeExtractor(new SimpleMeterRegistry());

        /** An explicitly matched MedicationRequest event with this {@code authoredOn}. */
        private void processPrescription(String authoredOn, StepInstance prescription, MatcherEventLog eventLog) {
            UUID protocolInstanceId = prescription.getProtocolInstance().getId();
            CloudEventMessage event = buildEvent();
            event.setActionid("prescription");
            event.setProtocolinstanceid(protocolInstanceId.toString());
            event.setData(objectMapper.valueToTree(Map.of(
                    "resourceType", "MedicationRequest", "authoredOn", authoredOn)));

            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(false);
            when(eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH)).thenReturn(eventLog);
            when(protocolInstanceService.findById(protocolInstanceId)).thenReturn(prescription.getProtocolInstance());
            when(stepInstanceService.stepInstanceForEvent(eq(prescription.getProtocolInstance()), eq("prescription"),
                    any(), any())).thenReturn(prescription);
            when(resourceTypeDetector.detect(event.getData())).thenReturn(ResourceType.MedicationRequest);
            when(clinicalEventTimeExtractor.extractWithPrecision(eq(ResourceType.MedicationRequest), any()))
                    .thenAnswer(call -> realExtractor.extractWithPrecision(call.getArgument(0), call.getArgument(1)));

            engine.processInboundEvent(event);
        }

        private StepInstance prescriptionStep() {
            ProtocolInstance protocolInstance = buildProtocolInstance(buildProtocolDefinition(UUID.randomUUID()));
            return buildActionableStep(protocolInstance, "prescription");
        }

        @Test
        void aDateOnly_isStampedButRecordedAsAFallback() {
            StepInstance prescription = prescriptionStep();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            processPrescription("2026-07-16", prescription, eventLog);

            OffsetDateTime midnight = realExtractor.extract(ResourceType.MedicationRequest,
                    objectMapper.valueToTree(Map.of("resourceType", "MedicationRequest", "authoredOn", "2026-07-16")));
            verify(stepInstanceService).completeStepInstance(eq(prescription), eq(eventLog.getId()), any(),
                    eq(midnight), eq(false));
            verify(eventLogService).recordOccurredAtClinical(eventLog, false);
        }

        @Test
        void aTimeOfDayWithAnOffset_isGenuine() {
            StepInstance prescription = prescriptionStep();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            processPrescription("2026-07-16T09:15:00+03:00", prescription, eventLog);

            verify(stepInstanceService).completeStepInstance(eq(prescription), eq(eventLog.getId()), any(),
                    eq(OffsetDateTime.of(2026, 7, 16, 6, 15, 0, 0, ZoneOffset.UTC)), eq(true));
            verify(eventLogService).recordOccurredAtClinical(eventLog, true);
        }

        @Test
        void aMonth_isNotGenuineEither() {
            StepInstance prescription = prescriptionStep();
            MatcherEventLog eventLog = buildEventLog(ProcessingStatus.ZERO_MATCH);

            processPrescription("2026-07", prescription, eventLog);

            verify(stepInstanceService).completeStepInstance(eq(prescription), eq(eventLog.getId()), any(), any(),
                    eq(false));
            verify(eventLogService).recordOccurredAtClinical(eventLog, false);
        }
    }

    @Nested
    class Metrics {

        @Test
        void metricsAreRecordedForProcessedEvents() {
            CloudEventMessage event = buildEvent();
            when(eventLogService.isDuplicate(anyString(), anyString())).thenReturn(true);

            engine.processInboundEvent(event);

            assertEquals(1.0, meterRegistry.counter("cce.events.processed").count());
            assertEquals(1.0, meterRegistry.counter("cce.events.duplicate").count());
        }
    }

    // ── Helpers ──

    /** A clinical time with a time of day, as the extractor returns for {@code 2026-07-16T09:15:00+03:00}. */
    private static ClinicalEventTimeExtractor.ClinicalTime withTimeOfDay(OffsetDateTime time) {
        return new ClinicalEventTimeExtractor.ClinicalTime(time, true);
    }

    private CloudEventMessage buildEvent() {
        return CloudEventMessage.builder()
                .id("ce-" + UUID.randomUUID())
                .source("http://test-facility.openphc.org/ehr")
                .type("org.openphc.clinical.observation.created")
                .specversion("1.0")
                .subject("patient-1")
                .time(OffsetDateTime.now(ZoneOffset.UTC))
                .correlationid(UUID.randomUUID().toString())
                .facilityid("facility-1")
                .data(objectMapper.valueToTree(Map.of("resourceType", "Observation",
                        "code", Map.of("coding", List.of(
                                Map.of("system", "http://loinc.org", "code", "85354-9"))))))
                .build();
    }

    private MatcherEventLog buildEventLog(ProcessingStatus status) {
        return MatcherEventLog.builder()
                .id(UUID.randomUUID())
                .cloudeventsId("ce-" + UUID.randomUUID())
                .source("test-source")
                .receivedAt(OffsetDateTime.now(ZoneOffset.UTC))
                .correlationId(UUID.randomUUID().toString())
                .processingStatus(status)
                .build();
    }

    private ProtocolDefinition buildProtocolDefinition(UUID id) {
        ObjectNode defNode = objectMapper.createObjectNode();
        defNode.put("resourceType", "PlanDefinition");
        defNode.put("url", "http://openphc.org/PlanDefinition/test-protocol");
        defNode.put("version", "1.0.0");

        return ProtocolDefinition.builder()
                .id(id)
                .url("http://openphc.org/PlanDefinition/test-protocol")
                .version("1.0.0")
                .definition(defNode)
                .build();
    }

    private ProtocolInstance buildProtocolInstance(ProtocolDefinition protocolDef) {
        return ProtocolInstance.builder()
                .id(UUID.randomUUID())
                .patientId("patient-1")
                .protocolDefinition(protocolDef)
                .status(ProtocolInstanceStatus.ACTIVE)
                .enrolledAt(OffsetDateTime.now(ZoneOffset.UTC))
                .build();
    }

    private StepInstance buildActionableStep(ProtocolInstance protocolInstance, String actionId) {
        return StepInstance.builder()
                .id(UUID.randomUUID())
                .protocolInstance(protocolInstance)
                .actionId(actionId)
                .repeatIndex(0)
                .stepStatus(StepStatus.NOT_STARTED)
                .build();
    }

    /**
     * Mocks parser to return action metadata with no condition for the given action ID.
     * Used for Tier 2 evaluation pass-through (Scenarios 1/2).
     */
    private void mockParserReturnsNoCondition(ProtocolDefinition protocolDef, String actionId) {
        stubProtocol(List.of(
                new PlanDefinitionParser.StepMetadata(actionId, "Test Action",
                        List.of(new PlanDefinitionParser.TriggerInfo(List.of(), null)),
                        List.of(), null, null, null, List.of())));
    }

    /**
     * Mocks parser to return action metadata with a condition for Tier 2 evaluation.
     */
    private void mockParserReturnsWithCondition(ProtocolDefinition protocolDef, String actionId,
                                                String language, String expression) {
        stubProtocol(List.of(
                new PlanDefinitionParser.StepMetadata(actionId, "Conditional Action",
                        List.of(new PlanDefinitionParser.TriggerInfo(List.of(),
                                new PlanDefinitionParser.ConditionInfo(language, expression))),
                        List.of(), null, null, null, List.of())));
    }

    /** Stub the parsed-protocol cache with the given flattened steps. */
    private void stubProtocol(List<PlanDefinitionParser.StepMetadata> steps) {
        when(parsedProtocolCache.get(any(), any())).thenReturn(
                new ParsedProtocolCache.ParsedProtocol(
                        steps, PlanDefinitionParser.buildDependencyGraph(steps)));
    }
}
