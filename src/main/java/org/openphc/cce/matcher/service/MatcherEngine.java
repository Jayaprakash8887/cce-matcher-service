package org.openphc.cce.matcher.service;

import org.openphc.cce.common.intelligence.IntelligenceActionEvaluator;
import tools.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.hl7.fhir.r4.model.ResourceType;
import org.openphc.cce.matcher.domain.entity.MatcherEventLog;
import org.openphc.cce.common.entity.ProtocolDefinition;
import org.openphc.cce.common.entity.ProtocolInstance;
import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.common.enums.ProcessingStatus;
import org.openphc.cce.common.fhir.FhirExpressionEvaluator;
import org.openphc.cce.common.fhir.ParsedProtocolCache;
import org.openphc.cce.common.fhir.PlanDefinitionParser;
import org.openphc.cce.common.fhir.ResourceTypeDetector;
import org.openphc.cce.common.event.CloudEventMessage;
import org.openphc.cce.common.fhir.ClinicalEventTimeExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Central orchestrator through which all inbound event processing flows.
 * Wires together idempotency, resource extraction, two-tier matching,
 * enrollment, step completion, progressive instantiation, and deviation recording.
 */
@Service
@Transactional
public class MatcherEngine {

    private static final Logger log = LoggerFactory.getLogger(MatcherEngine.class);

    private final MatcherEventLogService eventLogService;
    private final ResourceTypeDetector resourceTypeDetector;
    private final EventCodesExtractor eventCodesExtractor;
    private final TriggerMatchingService triggerMatchingService;
    private final FhirExpressionEvaluator fhirExpressionEvaluator;
    private final ProtocolDefinitionService protocolDefinitionService;
    private final ProtocolInstanceService protocolInstanceService;
    private final StepInstanceService stepInstanceService;
    private final EnrollmentLoader enrollmentLoader;
    private final OrderViolationDetector orderViolationDetector;
    private final ProgressiveInstantiationService progressiveInstantiationService;
    private final MandatoryStepBackfillService mandatoryStepBackfillService;
    private final ParsedProtocolCache parsedProtocolCache;
    private final IntelligenceActionEvaluator intelligenceActionEvaluator;
    private final ClinicalEventTimeExtractor clinicalEventTimeExtractor;

    private final Counter eventsProcessedCounter;
    private final Counter eventsMatchedCounter;
    private final Counter eventsDuplicateCounter;
    private final Counter eventsZeroMatchCounter;
    private final Timer matchingDurationTimer;
    private final Timer eventProcessingTimer;

    public MatcherEngine(MatcherEventLogService eventLogService,
                            ResourceTypeDetector resourceTypeDetector,
                            EventCodesExtractor eventCodesExtractor,
                            TriggerMatchingService triggerMatchingService,
                            FhirExpressionEvaluator fhirExpressionEvaluator,
                            ProtocolDefinitionService protocolDefinitionService,
                            ProtocolInstanceService protocolInstanceService,
                            StepInstanceService stepInstanceService,
                            EnrollmentLoader enrollmentLoader,
                            OrderViolationDetector orderViolationDetector,
                            ProgressiveInstantiationService progressiveInstantiationService,
                            MandatoryStepBackfillService mandatoryStepBackfillService,
                            ParsedProtocolCache parsedProtocolCache,
                            IntelligenceActionEvaluator intelligenceActionEvaluator,
                            ClinicalEventTimeExtractor clinicalEventTimeExtractor,
                            MeterRegistry meterRegistry) {
        this.eventLogService = eventLogService;
        this.resourceTypeDetector = resourceTypeDetector;
        this.eventCodesExtractor = eventCodesExtractor;
        this.triggerMatchingService = triggerMatchingService;
        this.fhirExpressionEvaluator = fhirExpressionEvaluator;
        this.protocolDefinitionService = protocolDefinitionService;
        this.protocolInstanceService = protocolInstanceService;
        this.stepInstanceService = stepInstanceService;
        this.enrollmentLoader = enrollmentLoader;
        this.orderViolationDetector = orderViolationDetector;
        this.progressiveInstantiationService = progressiveInstantiationService;
        this.mandatoryStepBackfillService = mandatoryStepBackfillService;
        this.parsedProtocolCache = parsedProtocolCache;
        this.intelligenceActionEvaluator = intelligenceActionEvaluator;
        this.clinicalEventTimeExtractor = clinicalEventTimeExtractor;

        this.eventsProcessedCounter = Counter.builder("cce.events.processed")
                .description("Total inbound events processed")
                .register(meterRegistry);
        this.eventsMatchedCounter = Counter.builder("cce.events.matched")
                .tag("status", "matched")
                .description("Events that matched at least one trigger")
                .register(meterRegistry);
        this.eventsDuplicateCounter = Counter.builder("cce.events.duplicate")
                .description("Duplicate events skipped via idempotency check")
                .register(meterRegistry);
        this.eventsZeroMatchCounter = Counter.builder("cce.events.matched")
                .tag("status", "zero_match")
                .description("Events that matched no triggers")
                .register(meterRegistry);
        this.matchingDurationTimer = Timer.builder("cce.step.matching.duration")
                .description("Time taken for trigger matching pipeline")
                .register(meterRegistry);
        this.eventProcessingTimer = Timer.builder("cce.events.processing.duration")
                .description("Total time taken to process an inbound event end-to-end")
                .register(meterRegistry);
    }

    /**
     * Main entry point for all inbound clinical events.
     */
    public void processInboundEvent(CloudEventMessage event) {
        eventProcessingTimer.record(() -> doProcessInboundEvent(event));
    }

    private void doProcessInboundEvent(CloudEventMessage event) {
        eventsProcessedCounter.increment();

        // A redelivered or resent event is already in the log under the same (cloudevents_id, source),
        // which is unique, so a second row cannot be written: inserting one threw, the listener retried
        // the same insert, and the event ended up dead-lettered. The first row is the record of the
        // event; a repeat is only counted.
        if (eventLogService.isDuplicate(event.getId(), event.getSource())) {
            log.info("Duplicate event detected: cloudeventsId={}, source={}", event.getId(), event.getSource());
            eventsDuplicateCounter.increment();
            return;
        }

        MatcherEventLog eventLog = eventLogService.recordEvent(event, ProcessingStatus.ZERO_MATCH);

        // An explicit actionid extension bypasses both matching tiers, so short-circuit before extracting —
        // walking the payload for codes would be wasted work on this path.
        if (event.getActionid() != null && !event.getActionid().isBlank()) {
            processExplicitMatch(event, eventLog);
            return;
        }

        JsonNode eventData = event.getData();
        ResourceType resourceType = resourceTypeDetector.detect(eventData);
        List<CodePathTriple> codes = eventCodesExtractor.extractCodes(eventData);

        List<MatchedStep> finalMatches = matchingDurationTimer.record(() ->
                performTwoTierMatching(resourceType, codes, eventData));

        // Each match is a step, in one protocol, that the event completes. With none, the event's log row
        // keeps the ZERO_MATCH it was recorded with.
        if (finalMatches != null && !finalMatches.isEmpty()) {
            for (MatchedStep match : finalMatches) {
                processMatch(match, event, eventLog);
            }
            eventLogService.updateStatus(eventLog, ProcessingStatus.MATCHED);
            eventsMatchedCounter.increment();

            log.info("Event processing complete: cloudeventsId={}, matches={}",
                    event.getId(), finalMatches.size());
        } else {
            eventsZeroMatchCounter.increment();
            log.info("No matches for event: cloudeventsId={}, resourceType={}",
                    event.getId(), resourceType);
        }
    }

    /**
     * Process an explicit match — bypass Tier 1/2 entirely.
     * Uses the actionid and protocolinstanceid CloudEvent extensions.
     */
    void processExplicitMatch(CloudEventMessage event, MatcherEventLog eventLog) {
        String stepActionId = event.getActionid();
        String protocolInstanceIdStr = event.getProtocolinstanceid();

        if (protocolInstanceIdStr == null || protocolInstanceIdStr.isBlank()) {
            // An explicit match names the enrollment as well as the step: without it there is nothing to
            // complete.
            log.warn("Explicit match requested but protocolInstanceId is missing: cloudeventsId={}",
                    event.getId());
            return;
        }

        UUID protocolInstanceId = UUID.fromString(protocolInstanceIdStr);
        ProtocolInstance protocolInstance = protocolInstanceService.findById(protocolInstanceId);

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OccurrenceTime occurrence = resolveOccurrence(event, now, eventLog);
        processMatchedStep(protocolInstance, stepActionId, event, eventLog, now, occurrence);

        eventLogService.updateStatus(eventLog, ProcessingStatus.MATCHED);
        eventsMatchedCounter.increment();

        log.info("Explicit match processed: cloudeventsId={}, actionId={}, protocolInstanceId={}",
                event.getId(), stepActionId, protocolInstanceId);
    }

    private List<MatchedStep> performTwoTierMatching(ResourceType resourceType, List<CodePathTriple> codes,
                                                       JsonNode eventData) {
        List<MatchedStep> finalMatches = new ArrayList<>();

        List<MatchedStep> tier1Matches = triggerMatchingService.findStructuralMatches(resourceType, codes);
        List<ConditionOnlyTrigger> conditionOnlyTriggers = triggerMatchingService.getConditionOnlyTriggers();

        // Tier 2: a Tier 1 structural match still has to satisfy its trigger condition, if it has one
        for (MatchedStep match : tier1Matches) {
            PlanDefinitionParser.StepMetadata stepMetadata =
                    stepMetadata(match.protocolDefinitionId(), match.stepActionId());
            if (stepMetadata == null) {
                continue; // the protocol doesn't declare the matched action: nothing to check or complete
            }

            boolean hasCondition = stepMetadata.triggers().stream()
                    .anyMatch(trigger -> trigger.condition() != null);

            if (!hasCondition || evaluateTriggerConditions(stepMetadata, eventData)) {
                finalMatches.add(match);
            }
        }

        // Triggers with a condition and no data[] are matched on the condition alone
        for (ConditionOnlyTrigger trigger : conditionOnlyTriggers) {
            boolean result = fhirExpressionEvaluator.evaluate(
                    trigger.conditionLanguage(), trigger.conditionExpression(), eventData);
            if (result) {
                finalMatches.add(new MatchedStep(trigger.protocolDefinitionId(), trigger.stepActionId()));
            }
        }

        return finalMatches;
    }

    /**
     * Whether any of the step's trigger conditions holds for the event: one is enough. A trigger with no
     * condition is skipped; the caller asks only when at least one trigger has a condition.
     */
    private boolean evaluateTriggerConditions(PlanDefinitionParser.StepMetadata stepMetadata,
                                               JsonNode eventData) {
        for (PlanDefinitionParser.TriggerInfo trigger : stepMetadata.triggers()) {
            if (trigger.condition() != null) {
                boolean result = fhirExpressionEvaluator.evaluate(
                        trigger.condition().language(),
                        trigger.condition().expression(),
                        eventData);
                if (result) {
                    return true;
                }
            }
        }
        return false;
    }

    private void processMatch(MatchedStep match, CloudEventMessage event, MatcherEventLog eventLog) {
        ProtocolDefinition protocolDef = protocolDefinitionService.findById(match.protocolDefinitionId());
        String patientId = event.getSubject();

        // Both enrolment and completion are stamped with the CLINICAL occurrence time, NOT the
        // processing clock, so enrolled_at and completed_at reflect when the patient actually
        // entered care and when the act actually happened — unaffected by ingestion lag (offline
        // sync, batch, DLQ replay). resolveOccurrence falls back to the envelope time, then now().
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OccurrenceTime occurrence = resolveOccurrence(event, now, eventLog);

        // Idempotent — returns the existing instance if the patient is already enrolled
        ProtocolInstance protocolInstance = protocolInstanceService.enrollPatient(
                patientId, protocolDef, occurrence.at());

        processMatchedStep(protocolInstance, match.stepActionId(), event, eventLog, now, occurrence);
    }

    /**
     * The core flow for one matched step in one enrollment, for a trigger match and an explicit match
     * alike:
     * <ol>
     *   <li>the step instance the event completes, found or created (see
     *       {@link StepInstanceService#stepInstanceForEvent});</li>
     *   <li>its completion;</li>
     *   <li>what follows from the completion, in this order: the order-violation check (this step against
     *       its predecessors, then — judged by clinical time — the violations of steps already completed
     *       after it that this event resolves, and of steps completed before it that it reveals),
     *       progressive instantiation, then backfill. Backfill runs last on purpose: a backfilled step
     *       instance must not count as an incomplete prerequisite of the completion that revealed it, nor be
     *       created for a step that progressive instantiation has just created. If its own event later
     *       shows it was done after that completion, it is recorded then;</li>
     *   <li>intelligence actions.</li>
     * </ol>
     */
    private void processMatchedStep(ProtocolInstance protocolInstance, String stepActionId,
                                    CloudEventMessage event, MatcherEventLog eventLog,
                                    OffsetDateTime now, OccurrenceTime occurrence) {
        StepInstance stepInstance = stepInstanceService.stepInstanceForEvent(protocolInstance, stepActionId, now,
                occurrence.at());
        stepInstanceService.completeStepInstance(stepInstance, eventLog.getId(), event.getSource(), occurrence.at(),
                occurrence.clinical());

        // What follows from the completion. It may create step instances and open a step group instance,
        // so it works on the enrollment as read under its lock.
        Enrollment enrollment = enrollmentLoader.lockAndLoad(protocolInstance);
        orderViolationDetector.detectOrderViolations(enrollment, stepInstance);
        orderViolationDetector.withdrawResolvedViolations(enrollment, stepInstance);
        orderViolationDetector.recordRevealedViolations(enrollment, stepInstance);
        progressiveInstantiationService.instantiateDependents(enrollment, stepInstance);
        mandatoryStepBackfillService.backfillMissingMandatorySteps(enrollment, stepInstance);

        intelligenceActionEvaluator.evaluateOnCompletion(stepInstance, event.getData());
    }

    /**
     * The time an event's completions are stamped with, and whether it is a genuine clinical time: read
     * from the payload, with a time of day, and not clamped. A fallback — the envelope time, the
     * processing clock, a future time clamped to the clock — is an upper bound on when the work happened,
     * not the time it happened. A date with no time of day covers the whole day. Neither is compared with
     * another completion's clinical time (see {@link OrderViolationDetector}) nor used to revise a verdict
     * already reached (see {@link StepInstanceService#completeStepInstance}).
     */
    record OccurrenceTime(OffsetDateTime at, boolean clinical) {}

    /**
     * Resolve the occurrence time to attribute a completion to, clamped by {@link #notAfter} so a
     * bad/future source clock cannot push schedules out, and whether it is a genuine clinical time —
     * recorded on the event's log row, which the completions it makes point at. Precedence:
     * <ol>
     *   <li>Clinical time extracted from the FHIR payload (when the datacontenttype is FHIR and a
     *       clinical field is present) — the real-world time the act happened. Genuine only as
     *       {@link #isGenuine} allows;</li>
     *   <li>the CloudEvent envelope {@code time} — the emitter-adaptor's transmission clock, which
     *       is stable across retries/DLQ replay and closer to the event than our processing time;</li>
     *   <li>{@code now()} — defensive last resort (the envelope time is expected to always be present).</li>
     * </ol>
     * Non-FHIR ({@code application/json}) payloads skip extraction and use the envelope time directly.
     */
    private OccurrenceTime resolveOccurrence(CloudEventMessage event, OffsetDateTime now, MatcherEventLog eventLog) {
        // 1. The clinical time in a FHIR payload, when it has one.
        ClinicalEventTimeExtractor.ClinicalTime clinical = null;
        if (isFhir(event)) {
            ResourceType resourceType = resourceTypeDetector.detect(event.getData());
            clinical = clinicalEventTimeExtractor.extractWithPrecision(resourceType, event.getData());
        }
        // 2. The envelope time, and 3. now() as a last resort.
        OffsetDateTime resolved = clinical != null ? clinical.time()
                : event.getTime() != null ? event.getTime() : OffsetDateTime.now(ZoneOffset.UTC);
        boolean genuine = isGenuine(clinical, now);
        eventLogService.recordOccurredAtClinical(eventLog, genuine);
        return new OccurrenceTime(notAfter(resolved, now), genuine);
    }

    /**
     * Whether a payload's clinical time can order this completion against another, or revise a verdict.
     * It must have a time of day and not be in the future. A date such as {@code 2026-07-16} resolves to
     * midnight, but means the whole day: a prescription authored that day may have followed vitals taken
     * at 09:15. So a date, a month or a year is not genuine, and the pair keeps the arrival order.
     */
    private static boolean isGenuine(ClinicalEventTimeExtractor.ClinicalTime clinical, OffsetDateTime now) {
        return clinical != null && clinical.timeOfDay() && !clinical.time().isAfter(now);
    }

    /**
     * Whether the payload is FHIR (and thus a candidate for clinical-time extraction). The Collector
     * defaults to {@code application/fhir+json}, so a null/absent content type is treated as FHIR.
     */
    private boolean isFhir(CloudEventMessage event) {
        String contentType = event.getDatacontenttype();
        return contentType == null || contentType.toLowerCase().contains("fhir");
    }

    /**
     * The occurrence time, or {@code now} when it is later: work cannot have happened in the future.
     *
     * <p>{@code now} must be the same instant {@link StepInstanceService#stepInstanceForEvent} uses as the
     * due date of a step instance the event creates — one reading of the clock per event. A source whose clock runs ahead, or that
     * labels local time as UTC, sends a future occurrence time. Clamped to a second reading taken a
     * moment after the due date, the completion of the very step the event created landed microseconds
     * after its deadline: no {@code MET_CONDITION_REACHED} row, and an {@code OVERDUE} deviation for
     * on-time work. Clamped to the same instant, it lands on the due date, which counts as on time.
     */
    private static OffsetDateTime notAfter(OffsetDateTime occurredAt, OffsetDateTime now) {
        return occurredAt.isAfter(now) ? now : occurredAt;
    }

    /** A matched action's metadata, or null when the protocol declares no such action. */
    private PlanDefinitionParser.StepMetadata stepMetadata(UUID protocolDefId, String stepActionId) {
        return parsedProtocolCache.get(protocolDefId,
                () -> protocolDefinitionService.findById(protocolDefId).getDefinition().toString()).step(stepActionId);
    }
}
