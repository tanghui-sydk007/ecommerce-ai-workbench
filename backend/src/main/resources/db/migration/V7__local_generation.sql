-- A local extractor has no external call, no reservation and no free-text draft.
-- Structured candidates and their individual citations live in the owning module.
ALTER TABLE generation_attempt
    DROP CONSTRAINT generation_attempt_status_check,
    ADD CONSTRAINT generation_attempt_status_check CHECK (
        status IN ('READY', 'DISABLED', 'PAUSED', 'NO_BUDGET', 'UNKNOWN', 'LATE', 'STALE', 'LOCAL')
    );
