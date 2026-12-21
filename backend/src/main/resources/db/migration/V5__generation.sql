-- Fixed responses only. Amounts here are whole simulation units, never money.
CREATE TABLE generation_budget (
    merchant_id uuid NOT NULL,
    budget_day date NOT NULL,
    daily_limit integer NOT NULL DEFAULT 100 CHECK (daily_limit >= 0),
    reserved integer NOT NULL DEFAULT 0 CHECK (reserved >= 0),
    spent integer NOT NULL DEFAULT 0 CHECK (spent >= 0),
    PRIMARY KEY (merchant_id, budget_day),
    CHECK (spent + reserved <= daily_limit)
);

CREATE TABLE generation_job (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    job_no bigint GENERATED ALWAYS AS IDENTITY,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    evidence_revision bigint NOT NULL,
    draft_version bigint NOT NULL CHECK (draft_version >= 0),
    template text NOT NULL,
    mode text NOT NULL CHECK (mode IN ('NORMAL', 'DISABLED', 'TIMEOUT')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, request_id),
    UNIQUE (merchant_id, store_id, workspace, object_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision)
);

-- A fixed job has a single attempt. A timeout keeps its reservation until a receipt arrives.
CREATE TABLE generation_attempt (
    merchant_id uuid NOT NULL,
    job_id uuid NOT NULL,
    status text NOT NULL CHECK (status IN ('READY', 'DISABLED', 'PAUSED', 'NO_BUDGET', 'UNKNOWN', 'LATE', 'STALE')),
    budget_day date,
    cost integer,
    candidate text,
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, job_id),
    FOREIGN KEY (merchant_id, job_id) REFERENCES generation_job (merchant_id, id),
    FOREIGN KEY (merchant_id, budget_day) REFERENCES generation_budget (merchant_id, budget_day),
    CHECK ((status IN ('READY', 'LATE')) = (candidate IS NOT NULL)),
    CHECK ((status IN ('READY', 'LATE', 'UNKNOWN', 'STALE')) = (budget_day IS NOT NULL)),
    CHECK (cost IS NOT DISTINCT FROM CASE WHEN status = 'UNKNOWN' THEN NULL
                                        WHEN budget_day IS NULL THEN 0 ELSE 1 END)
);

-- Append-only manual revisions, including explicit adoption. Never update these on a callback.
CREATE TABLE generation_review (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    draft text NOT NULL CHECK (length(draft) BETWEEN 1 AND 4000),
    adopted_run_id uuid,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, version),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES object_revision (merchant_id, store_id, workspace, object_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, adopted_run_id)
        REFERENCES generation_job (merchant_id, store_id, workspace, object_id, id)
);

ALTER TABLE generation_budget ENABLE ROW LEVEL SECURITY;
ALTER TABLE generation_budget FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_budget ON generation_budget
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);

ALTER TABLE generation_job ENABLE ROW LEVEL SECURITY;
ALTER TABLE generation_job FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_jobs ON generation_job
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE generation_attempt ENABLE ROW LEVEL SECURITY;
ALTER TABLE generation_attempt FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_attempts ON generation_attempt
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY settle_once ON generation_attempt AS RESTRICTIVE FOR UPDATE
    USING (status = 'UNKNOWN') WITH CHECK (status IN ('LATE', 'STALE'));

ALTER TABLE generation_review ENABLE ROW LEVEL SECURITY;
ALTER TABLE generation_review FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_reviews ON generation_review
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

GRANT SELECT, INSERT (merchant_id, budget_day), UPDATE (reserved, spent) ON generation_budget TO "${runtimeRole}";
GRANT SELECT, INSERT ON generation_job, generation_attempt, generation_review TO "${runtimeRole}";
GRANT UPDATE (status, cost, candidate, updated_at) ON generation_attempt TO "${runtimeRole}";
