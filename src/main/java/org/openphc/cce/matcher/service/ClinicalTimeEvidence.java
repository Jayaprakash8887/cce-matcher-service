package org.openphc.cce.matcher.service;

import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.matcher.domain.repository.MatcherEventLogRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Whether two completions can be ordered by their clinical times.
 *
 * <p>A step's {@code completed_at} is the clinical time of the event that completed it when the payload
 * carried one, and otherwise a fallback — the envelope time or the processing clock — which says when
 * the event was sent or seen, not when the work was done. Comparing a fallback with a clinical time
 * would order work by transmission, the very artefact judging by clinical time exists to remove. So two
 * completions are ordered by {@code completed_at} only when both are genuine clinical times; otherwise
 * the order check keeps the arrival-order behaviour for that pair.
 *
 * <p>Which it was is recorded on the completing event's {@code matcher_event_log} row
 * ({@code occurred_at_clinical}, V10). A row written before that, or a step completed by no logged
 * event, counts as a fallback.
 */
@Service
@Transactional(readOnly = true)
public class ClinicalTimeEvidence {

    private final MatcherEventLogRepository eventLogRepository;

    public ClinicalTimeEvidence(MatcherEventLogRepository eventLogRepository) {
        this.eventLogRepository = eventLogRepository;
    }

    /** Whether both steps were completed at a genuine clinical time. */
    public boolean bothClinical(StepInstance one, StepInstance other) {
        UUID oneEvent = one.getMatchedEventId();
        UUID otherEvent = other.getMatchedEventId();
        if (oneEvent == null || otherEvent == null) {
            return false;
        }
        Set<UUID> clinical = eventLogRepository.findClinicallyTimedIds(List.of(oneEvent, otherEvent));
        return clinical.contains(oneEvent) && clinical.contains(otherEvent);
    }
}
