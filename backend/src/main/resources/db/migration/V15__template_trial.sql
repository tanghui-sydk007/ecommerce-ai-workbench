-- Trials share the fixed executor's scoped request key, attempt and simulated daily budget.
-- The active implementation remains in template. A proposal is never an installable version.
ALTER TABLE generation_job
    ADD COLUMN trial_version text,
    ADD COLUMN trial_budget integer,
    ADD CONSTRAINT fixed_trial CHECK (
        (trial_version IS NULL AND trial_budget IS NULL)
        OR (trial_version IS NOT NULL AND trial_budget IS NOT NULL AND trial_budget > 0
            AND trial_version <> template AND mode = 'NORMAL')
    );
