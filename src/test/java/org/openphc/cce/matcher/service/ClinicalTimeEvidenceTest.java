package org.openphc.cce.matcher.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.openphc.cce.common.entity.StepInstance;
import org.openphc.cce.matcher.domain.repository.MatcherEventLogRepository;

import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ClinicalTimeEvidenceTest {

    @Mock private MatcherEventLogRepository eventLogRepository;

    private ClinicalTimeEvidence evidence;
    private final UUID oneEvent = UUID.randomUUID();
    private final UUID otherEvent = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        evidence = new ClinicalTimeEvidence(eventLogRepository);
    }

    @Test
    void bothEventsCarriedAClinicalTime_theyAreComparable() {
        when(eventLogRepository.findClinicallyTimedIds(any())).thenReturn(Set.of(oneEvent, otherEvent));

        assertTrue(evidence.bothClinical(step(oneEvent), step(otherEvent)));
    }

    @Test
    void oneFallback_orARowFromBeforeTheFlag_isNotComparable() {
        // A NULL occurred_at_clinical (rows written before V10) is not returned, so reads as a fallback.
        when(eventLogRepository.findClinicallyTimedIds(any())).thenReturn(Set.of(oneEvent));

        assertFalse(evidence.bothClinical(step(oneEvent), step(otherEvent)));
    }

    @Test
    void aStepCompletedByNoLoggedEvent_isNotComparable_andNothingIsQueried() {
        assertFalse(evidence.bothClinical(step(oneEvent), step(null)));
        verify(eventLogRepository, never()).findClinicallyTimedIds(any());
    }

    private static StepInstance step(UUID matchedEventId) {
        return StepInstance.builder().id(UUID.randomUUID()).matchedEventId(matchedEventId).build();
    }
}
