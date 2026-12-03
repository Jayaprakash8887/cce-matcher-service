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
import java.util.HashMap;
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
 * Events arrive late or in batches — an offline facility, a replay, a back-fill — so three checks
 * follow each completion:
 * <ul>
 *   <li>{@link #detectOrderViolations}: the completed step against its predecessors. A predecessor
 *       counts as not done if it is outstanding, or was completed at a clinical time after this step's
 *       (see {@link StepInstanceScope#hasStepInstanceNotDoneBy}).</li>
 *   <li>{@link #withdrawResolvedViolations}: the completed step as a predecessor, against steps already
 *       completed after it. Their violation, recorded because this event had not yet arrived, is
 *       withdrawn once it shows the predecessor was done first.</li>
 *   <li>{@link #recordRevealedViolations}: the completed step as a predecessor, against steps already
 *       completed before it. When they completed, this step may not have counted as outstanding: it had
 *       no step instance yet, or its SLA was already {@code MISSED}. Its event now shows it was done
 *       after them, so their violation is recorded.</li>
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

        // Once per step instance: completing one that is not NOT_STARTED is refused, so this cannot run
        // twice for one.
        recordViolation(completedStepInstance, incompletePrerequisites);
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
        if (doneAt == null || !isMandatory(enrollment, predecessorId)) {
            return; // only a mandatory predecessor is ever named in a violation
        }

        // Completed steps that name it as a predecessor, done at or after it, in whose scope it counts.
        Map<UUID, StepInstance> candidates = completedSuccessors(enrollment, completedStepInstance,
                successor -> !doneAt.isAfter(successor.getCompletedAt()));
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

    /**
     * Record the order violations {@code completedStepInstance} reveals: steps that name it as a mandatory
     * predecessor and were completed before its clinical time, with no violation naming it.
     *
     * <p>When such a step completed, this one did not count as outstanding, so
     * {@link #detectOrderViolations} found nothing to record:
     * <ul>
     *   <li>it had no step instance yet — backfill creates it after the check;</li>
     *   <li>or its SLA was already {@code MISSED}, which counts as settled (see
     *       {@link StepInstanceScope#isOutstanding}).</li>
     * </ul>
     * This event now shows it was done after them. Had the events arrived the other way round,
     * {@link #detectOrderViolations} would have recorded the violation. So it is recorded now, and arrival
     * order makes no difference.
     *
     * <p>Only where both completions carry a genuine clinical time, as for withdrawal. Done at the same
     * instant counts as in order.
     *
     * <p>For each such step:
     * <ul>
     *   <li>no {@code ORDER_VIOLATION}: one is recorded naming this step, and intelligence is evaluated
     *       for it, as {@link #detectOrderViolations} does;</li>
     *   <li>an {@code ORDER_VIOLATION} naming other prerequisites: this step is added to its
     *       {@code incompletePrerequisites}. Nothing new is raised;</li>
     *   <li>one already naming this step: left alone. So a replay records nothing twice.</li>
     * </ul>
     *
     * <p>Cheap on the usual path: events in order leave no completed successor to look at, so no query
     * is made.
     */
    public void recordRevealedViolations(Enrollment enrollment, StepInstance completedStepInstance) {
        String predecessorId = completedStepInstance.getActionId();
        OffsetDateTime doneAt = completedStepInstance.getCompletedAt();
        if (doneAt == null || !isMandatory(enrollment, predecessorId)) {
            return; // only a mandatory predecessor is ever named in a violation
        }

        // Completed steps that name it as a predecessor, done before it, in whose scope it counts. Ordered
        // by arrival unless both times are clinical, so only those pairs are judged again.
        Map<UUID, StepInstance> doneBefore = completedSuccessors(enrollment, completedStepInstance,
                successor -> successor.getCompletedAt().isBefore(doneAt));
        doneBefore.values().removeIf(successor -> !clinicalTimeEvidence.bothClinical(successor, completedStepInstance));
        if (doneBefore.isEmpty()) {
            return;
        }

        Map<UUID, Deviation> violations = new HashMap<>();
        for (Deviation deviation : deviationRecorder.findDeviations(doneBefore.values(),
                DeviationType.ORDER_VIOLATION)) {
            violations.put(deviation.getStepInstance().getId(), deviation);
        }
        for (StepInstance successor : doneBefore.values()) {
            Deviation violation = violations.get(successor.getId());
            if (violation == null) {
                recordViolation(successor, List.of(predecessorId));
            } else if (!incompletePrerequisites(violation).contains(predecessorId)) {
                addPrerequisite(violation, successor, predecessorId);
            }
        }
    }

    /**
     * Record an {@code ORDER_VIOLATION} against {@code successor} for the mandatory prerequisites it was
     * done before, and evaluate intelligence for it.
     */
    private void recordViolation(StepInstance successor, List<String> incompletePrerequisites) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("incompletePrerequisites", incompletePrerequisites);
        // Key kept as-is: it is persisted in deviation.metadata and read downstream.
        metadata.put("completedActionId", successor.getActionId());

        Deviation deviation = deviationRecorder.recordDeviation(successor, DeviationType.ORDER_VIOLATION, metadata);

        log.warn("Order violation detected: step {} (actionId={}) completed before "
                        + "prerequisite steps {}",
                successor.getId(), successor.getActionId(), incompletePrerequisites);

        intelligenceActionEvaluator.evaluateOnDeviation(successor, deviation);
    }

    /** Add a prerequisite to an existing {@code ORDER_VIOLATION}'s {@code incompletePrerequisites}. */
    private void addPrerequisite(Deviation violation, StepInstance successor, String predecessorId) {
        List<String> incompletePrerequisites = new ArrayList<>(incompletePrerequisites(violation));
        incompletePrerequisites.add(predecessorId);
        Map<String, Object> metadata = metadataOf(violation);
        metadata.put("incompletePrerequisites", incompletePrerequisites);
        deviationRecorder.reviseMetadata(violation, metadata);
        log.warn("Order violation {} of step {} (actionId={}) now also names {}, recorded after it; "
                        + "prerequisites: {}",
                violation.getId(), successor.getId(), successor.getActionId(), predecessorId,
                incompletePrerequisites);
    }

    /**
     * The completed step instances that name {@code predecessor}'s step as an immediate predecessor,
     * pass {@code completedWhen}, and in whose scope {@code predecessor} counts, by id.
     * {@code completedWhen} is tested first, so the scope is looked up only for those that pass it.
     */
    private Map<UUID, StepInstance> completedSuccessors(Enrollment enrollment, StepInstance predecessor,
                                                        Predicate<StepInstance> completedWhen) {
        String predecessorId = predecessor.getActionId();
        Map<UUID, StepInstance> successors = new LinkedHashMap<>();
        for (PlanDefinitionParser.StepMetadata step : enrollment.protocol().steps()) {
            if (!enrollment.protocol().dependencyGraph().predecessorsOf(step.id()).contains(predecessorId)) {
                continue;
            }
            for (StepInstance successor : enrollment.stepInstancesOf(step.id())) {
                if (successor.getStepStatus() == StepStatus.COMPLETED
                        && successor.getCompletedAt() != null
                        && completedWhen.test(successor)
                        && countsFor(enrollment, predecessorId, predecessor, successor)) {
                    successors.put(successor.getId(), successor);
                }
            }
        }
        return successors;
    }

    /** Whether a step is mandatory ({@code requiredBehavior="must"}): only those are named in a violation. */
    private static boolean isMandatory(Enrollment enrollment, String stepActionId) {
        return PlanDefinitionParser.mustStepIds(enrollment.protocol().steps()).contains(stepActionId);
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
