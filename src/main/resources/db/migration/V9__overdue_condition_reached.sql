-- ==============================================================================
-- CCE Matcher Service — a late-arriving event is judged by its clinical time
-- ==============================================================================
-- Flyway Migration: V9
-- Database: PostgreSQL 16
--
-- Decided 2026-12-01: a step recorded on time is not counted as missed because its event arrived
-- after the deadline. The Step SLA Service judges a deadline when it falls, from what has been
-- recorded by then; an event delivered later (an offline facility, a replay, a back-fill) used to
-- leave that verdict standing. It is now revised from the event's clinical time:
--
--   * recorded by the due date            -> MET     (the existing MET_CONDITION_REACHED row),
--                                            OVERDUE and MISSED deviations withdrawn;
--   * recorded late but by the missed date -> OVERDUE (the new OVERDUE_CONDITION_REACHED row),
--                                            MISSED deviation withdrawn.
--
-- Matcher writes the OVERDUE_CONDITION_REACHED row when such a completing event lands, exactly as it
-- writes MET_CONDITION_REACHED: process_by and next_attempt_at are the completed_at, so it is due at
-- once. This migration only admits the new transition_type.
--
-- Past verdicts are NOT rewritten, as V7 reasons: steps already judged OVERDUE/MISSED whose
-- completed_at shows otherwise were reported, and alerts were raised for them. Correcting them (and
-- withdrawing their deviations) is a separate decision; it would mean re-queueing their processed
-- MET_CONDITION_REACHED rows and inserting OVERDUE_CONDITION_REACHED rows for them.
--
-- DEPLOY ORDER: the Step SLA Service of this release must be running before Matcher writes the new
-- rows. An older Step SLA Service cannot map 'OVERDUE_CONDITION_REACHED' to its enum, so every fetch
-- that reaches such a row fails and SLA evaluation stalls. Deploy Step SLA first — it has no schema
-- change of its own — then Matcher.
-- ==============================================================================

ALTER TABLE step_sla_state_transition
    DROP CONSTRAINT IF EXISTS step_sla_state_transition_type_check;

ALTER TABLE step_sla_state_transition
    ADD CONSTRAINT step_sla_state_transition_type_check
        CHECK (transition_type IN ('DUE_DATE_REACHED', 'MISSED_DATE_REACHED', 'MET_CONDITION_REACHED',
                                   'OVERDUE_CONDITION_REACHED'));
