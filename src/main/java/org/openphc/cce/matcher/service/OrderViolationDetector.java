package org.openphc.cce.matcher.service;

import org.openphc.cce.common.deviation.DeviationRecorder;
import org.openphc.cce.common.entity.Deviation;
import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.common.enums.DeviationType;
import org.openphc.cce.common.enums.StepStatus;
import org.openphc.cce.common.fhir.PlanDefinitionParser;
import org.openphc.cce.common.intelligence.IntelligenceActionEvaluator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import tools.jackson.databind.JsonNode;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Order violations, one of the checks that follow a step instance's completion: a step done before one
 * of its mandatory predecessors is recorded as an {@code ORDER_VIOLATION} deviation.
 *
 * <h2>Judged by clinical time</h2>
 * Order is the order the work was done in, not the order its events arrived in (decided 2026-12-01).
 * Events arrive late or in batches — an offline facility, a replay, a back-fill — so two checks follow
 * each completion:
 * <ul>
 *   <li>{@link #detectOrderViolations}: the completed step against its predecessors. A predecessor
 *       counts as not done if it is outstanding, or was completed at a clinical time after this step's
 *       (see {@link StepInstanceScope#hasStepInstanceNotDoneBy}).</li>
 *   <li>{@link #withdrawResolvedViolations}: the completed step as a predecessor, against steps already
 *       completed after it. Their violation, recorded because this event had not yet arrived, is
 *       withdrawn once it shows the predecessor was done first.</li>
 * </ul>
 * Arrival order then makes no difference: whichever event arrives last, the deviations left are the
 * ones the clinical times call for.
 *
 * <p>Only genuine clinical times are compared. Where either completion's time is a fallback — the
 * envelope time or the processing clock, when the payload carried no clinical time (see
 * {@link ClinicalTimeEvidence}) — that pair keeps the arrival-order behaviour: a predecessor completed
 * first counts as done, and a violation recorded while it was outstanding stands.
 */
@Service
@Transactional
public class OrderViolationDetector {

    private static final Logger log = LoggerFactory.getLogger(OrderViolationDetector.class);

    private final StepInstanceScope stepInstanceScope;
    private final DeviationRecorder deviationRecorder;
    private final IntelligenceActionEvaluator intelligenceActionEvaluator;
    private final ClinicalTimeEvidence clinicalTimeEvidence;

    public OrderViolationDetector(StepInstanceScope stepInstanceScope,
                                  DeviationRecorder deviationRecorder,
                                  IntelligenceActionEvaluator intelligenceActionEvaluator,
                                  ClinicalTimeEvidence clinicalTimeEvidence) {
        this.stepInstanceScope = stepInstanceScope;
        this.deviationRecorder = deviationRecorder;
        this.intelligenceActionEvaluator = intelligenceActionEvaluator;
        this.clinicalTimeEvidence = clinicalTimeEvidence;
    }

    /**
     * Detect order violations: when a step completes, check whether any of its mandatory
     * ({@code requiredBehavior="must"}) immediate predecessors had not been done by the step's clinical
     * time, where the step completed — still outstanding, or completed later (see
     * {@link StepInstanceScope#hasStepInstanceNotDoneBy}). The immediate predecessors of
     * step X are the prerequisites the normalized dependency graph records for it (see
     * {@link PlanDefinitionParser#buildDependencyGraph}).
     */
    public void detectOrderViolations(Enrollment enrollment, StepInstance completedStepInstance) {
        String completedStepId = completedStepInstance.getActionId();
        Set<String> mustStepIds = PlanDefinitionParser.mustStepIds(enrollment.protocol().steps());

        // Its mandatory immediate predecessors that are still outstanding where it completed.
        List<String> incompletePrerequisites = enrollment.protocol().dependencyGraph()
                .predecessorsOf(completedStepId).stream()
                .distinct()
                .filter(mustStepIds::contains)
                .filter(predecessorId -> stepInstanceScope.hasStepInstanceNotDoneBy(enrollment, predecessorId,
                        completedStepInstance, comparableWith(completedStepInstance)))
                .toList();
        if (incompletePrerequisites.isEmpty()) {
            return;
        }

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("incompletePrerequisites", incompletePrerequisites);
        // Key kept as-is: it is persisted in deviation.metadata and read downstream.
        metadata.put("completedActionId", completedStepId);

        // Once per step instance: completing one that is not NOT_STARTED is refused, so this cannot run
        // twice for one.
        Deviation deviation = deviationRecorder.recordDeviation(completedStepInstance,
                DeviationType.ORDER_VIOLATION, metadata);

        log.warn("Order violation detected: step {} (actionId={}) completed before "
                        + "prerequisite steps {}",
                completedStepInstance.getId(), completedStepId, incompletePrerequisites);

        intelligenceActionEvaluator.evaluateOnDeviation(completedStepInstance, deviation);
    }

    /**
     * Withdraw the order violations {@code completedStepInstance} resolves: steps that name it as a
     * mandatory predecessor, were completed at or after its clinical time, and recorded an
     * {@code ORDER_VIOLATION} only because this event had not arrived yet.
     *
     * <p>Only where both completions carry a genuine clinical time; otherwise the arrival-order
     * behaviour holds and the violation stands.
     *
     * <p>Each such violation is judged again for this predecessor alone, by the same rule
     * {@link #detectOrderViolations} applies — {@link StepInstanceScope#hasStepInstanceNotDoneBy} at the
     * successor's clinical time, where the successor completed. When it no longer holds, the predecessor
     * leaves the deviation's {@code incompletePrerequisites}; a deviation left with none is withdrawn
     * (deleted — see {@link DeviationRecorder#withdrawDeviation}), one that still names others keeps
     * them. Other prerequisites are not re-judged here: their own completion does that.
     *
     * <p>Nothing is raised for a withdrawal, and an intelligence action the violation already raised is
     * not recalled.
     *
     * <p>Cheap on the usual path: events in order leave no completed successor to look at, so no query
     * is made.
     */
    public void withdrawResolvedViolations(Enrollment enrollment, StepInstance completedStepInstance) {
        String predecessorId = completedStepInstance.getActionId();
        OffsetDateTime doneAt = completedStepInstance.getCompletedAt();
        if (doneAt == null
                || !PlanDefinitionParser.mustStepIds(enrollment.protocol().steps()).contains(predecessorId)) {
            return; // only a mandatory predecessor is ever named in a violation
        }

        // Completed steps that name it as a predecessor, done at or after it, in whose scope it counts.
        Map<UUID, StepInstance> candidates = new LinkedHashMap<>();
        for (PlanDefinitionParser.StepMetadata step : enrollment.protocol().steps()) {
            if (!enrollment.protocol().dependencyGraph().predecessorsOf(step.id()).contains(predecessorId)) {
                continue;
            }
            for (StepInstance successor : enrollment.stepInstancesOf(step.id())) {
                if (successor.getStepStatus() == StepStatus.COMPLETED
                        && successor.getCompletedAt() != null
                        && !doneAt.isAfter(successor.getCompletedAt())
                        && countsFor(enrollment, predecessorId, completedStepInstance, successor)) {
                    candidates.put(successor.getId(), successor);
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }

        for (Deviation deviation : deviationRecorder.findDeviations(candidates.values(),
                DeviationType.ORDER_VIOLATION)) {
            StepInstance successor = candidates.get(deviation.getStepInstance().getId());
            List<String> incompletePrerequisites = incompletePrerequisites(deviation);
            if (successor == null || !incompletePrerequisites.contains(predecessorId)
                    // Ordered by arrival unless both times are clinical: the successor was done while
                    // this predecessor was outstanding, and that stands.
                    || !clinicalTimeEvidence.bothClinical(successor, completedStepInstance)
                    || stepInstanceScope.hasStepInstanceNotDoneBy(enrollment, predecessorId, successor,
                            comparableWith(successor))) {
                continue;
            }

            List<String> remaining = new ArrayList<>(incompletePrerequisites);
            remaining.remove(predecessorId);
            if (remaining.isEmpty()) {
                deviationRecorder.withdrawDeviation(deviation,
                        "prerequisite %s was recorded at %s, by the time %s was recorded at %s".formatted(
                                predecessorId, doneAt, successor.getActionId(), successor.getCompletedAt()));
            } else {
                Map<String, Object> metadata = metadataOf(deviation);
                metadata.put("incompletePrerequisites", remaining);
                deviationRecorder.reviseMetadata(deviation, metadata);
                log.info("Order violation {} of step {} (actionId={}) no longer names {}, recorded at {}; "
                                + "still outstanding: {}",
                        deviation.getId(), successor.getId(), successor.getActionId(), predecessorId, doneAt,
                        remaining);
            }
        }
    }

    /** Whether a step instance's completion time may be compared with {@code work}'s: both clinical. */
    private Predicate<StepInstance> comparableWith(StepInstance work) {
        return stepInstance -> clinicalTimeEvidence.bothClinical(work, stepInstance);
    }

    /** Whether {@code predecessor} is one of {@code predecessorId}'s step instances that count for {@code successor}. */
    private boolean countsFor(Enrollment enrollment, String predecessorId, StepInstance predecessor,
                              StepInstance successor) {
        return stepInstanceScope.stepInstancesInScope(enrollment, predecessorId, successor.getStepGroupInstance())
                .stream().anyMatch(stepInstance -> stepInstance.getId().equals(predecessor.getId()));
    }

    private static List<String> incompletePrerequisites(Deviation deviation) {
        List<String> ids = new ArrayList<>();
        JsonNode metadata = deviation.getMetadata();
        JsonNode listed = metadata != null ? metadata.get("incompletePrerequisites") : null;
        if (listed != null && listed.isArray()) {
            for (JsonNode id : listed) {
                ids.add(id.asString());
            }
        }
        return ids;
    }

    /** The deviation's metadata as a map, keys in their stored order, values as stored. */
    private static Map<String, Object> metadataOf(Deviation deviation) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (deviation.getMetadata() != null) {
            for (Map.Entry<String, JsonNode> field : deviation.getMetadata().properties()) {
                metadata.put(field.getKey(), field.getValue());
            }
        }
        return metadata;
    }
}
