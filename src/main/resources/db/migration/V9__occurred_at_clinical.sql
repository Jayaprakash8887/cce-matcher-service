-- ==============================================================================
-- CCE Matcher Service — record whether an event's occurrence time is clinical
-- ==============================================================================
-- Flyway Migration: V9
-- Database: PostgreSQL 16
--
-- A completion is stamped with the event's clinical time when the FHIR payload carries one with a
-- time of day. Otherwise it is stamped with a fallback: a date with no time of day (midnight), the
-- CloudEvent envelope time, or the processing clock (also a clinical time in the future, clamped to
-- the clock). A new ORDER_VIOLATION is judged by clinical time. Comparing a fallback — when the event
-- was sent or seen — with a clinical time would order work by transmission again. So the matcher
-- records, per event, whether the time its completions carry is genuine, and compares two completions
-- only when both are.
--
-- Recorded on matcher_event_log, the row step_instance.matched_event_id already points at, rather than
-- on step_instance: that entity is shared with the Step SLA Service, which would then need this column
-- before it could read a step at all.
--
-- Nullable, no backfill: rows written before this release are NULL, which every reader treats as a
-- fallback — their pairs keep the arrival-order behaviour. The column is outside the ClickHouse
-- matcher_event_logs projection, which names the fields it reads, so CDC needs no change.
-- ==============================================================================

ALTER TABLE matcher_event_log
    ADD COLUMN IF NOT EXISTS occurred_at_clinical BOOLEAN;

COMMENT ON COLUMN matcher_event_log.occurred_at_clinical IS
    'true: completions were stamped with the clinical time from the payload, with a time of day; false/NULL: a fallback (a date only, envelope time, processing clock, or a clamped future time)';
