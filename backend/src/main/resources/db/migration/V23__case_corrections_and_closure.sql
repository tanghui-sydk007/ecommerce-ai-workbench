-- Shared correction targets, per-case requirements, observation-time evidence,
-- explicit closures with basis snapshots, and database-enforced single reopening per closure cycle.

CREATE TABLE case_correction (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    correction_id uuid NOT NULL,
    mapping text NOT NULL CHECK (length(trim(mapping)) > 0),
    slot_key text NOT NULL CHECK (length(trim(slot_key)) > 0),
    goal_key text NOT NULL CHECK (length(trim(goal_key)) > 0),
    expected_value text NOT NULL CHECK (length(trim(expected_value)) > 0),
    target_rev text NOT NULL CHECK (length(trim(target_rev)) > 0),
    operation_ref text,
    changed_at timestamptz NOT NULL,
    owner_id uuid NOT NULL,
    verifier_id uuid NOT NULL,
    due_at timestamptz,
    revision bigint NOT NULL DEFAULT 1 CHECK (revision >= 1),
    closed_at timestamptz,
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, correction_id)
);

-- At most one active ongoing correction per stable location and normalized goal.
CREATE UNIQUE INDEX case_correction_active_once
    ON case_correction (merchant_id, store_id, mapping, slot_key, goal_key)
    WHERE closed_at IS NULL;

CREATE TABLE case_correction_event (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    correction_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision >= 1),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    reason text NOT NULL CHECK (length(trim(reason)) > 0),
    goal_key text NOT NULL,
    expected_value text NOT NULL,
    target_rev text NOT NULL,
    operation_ref text,
    changed_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, correction_id, revision),
    UNIQUE (merchant_id, store_id, correction_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, correction_id)
        REFERENCES case_correction (merchant_id, store_id, correction_id)
);

-- Each case owns its own proof requirements; shared corrections never hold a global close switch.
CREATE TABLE case_requirement (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    object_id uuid NOT NULL,
    requirement_id uuid NOT NULL,
    item_key text NOT NULL CHECK (length(trim(item_key)) > 0),
    rev_no int NOT NULL DEFAULT 1 CHECK (rev_no >= 1),
    proof_kind text NOT NULL CHECK (proof_kind IN ('COMMUNICATION','DISPLAY_CURRENT','DISPLAY_CHANGE','SUBMISSION','MISSHIP')),
    required boolean NOT NULL DEFAULT true,
    correction_id uuid,
    owner_id uuid NOT NULL,
    verifier_id uuid NOT NULL,
    due_at timestamptz,
    status text NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','VERIFIED','EXCLUDED')),
    excluded_reason text,
    verified_by uuid,
    verified_at timestamptz,
    verification_note text,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, object_id, requirement_id),
    UNIQUE (merchant_id, store_id, object_id, item_key, rev_no),
    UNIQUE (merchant_id, store_id, object_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, object_id)
        REFERENCES case_contact (merchant_id, store_id, object_id),
    FOREIGN KEY (merchant_id, store_id, correction_id)
        REFERENCES case_correction (merchant_id, store_id, correction_id),
    CHECK ((proof_kind IN ('DISPLAY_CURRENT','DISPLAY_CHANGE','SUBMISSION')) = (correction_id IS NOT NULL)),
    CHECK ((status = 'EXCLUDED') = (excluded_reason IS NOT NULL AND length(trim(excluded_reason)) > 0)),
    CHECK ((status = 'VERIFIED') = (verified_by IS NOT NULL AND verified_at IS NOT NULL))
);

CREATE INDEX case_requirement_by_correction
    ON case_requirement (merchant_id, store_id, correction_id)
    WHERE correction_id IS NOT NULL;

-- Immutable evidence stream for shared corrections; same event key with different digest stays disputed.
CREATE TABLE case_correction_evidence (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    correction_id uuid NOT NULL,
    evidence_id uuid NOT NULL,
    kind text NOT NULL CHECK (kind IN ('ACCEPTED','OBSERVATION')),
    source text NOT NULL CHECK (length(trim(source)) > 0),
    event_key text NOT NULL CHECK (length(trim(event_key)) > 0),
    source_rev text NOT NULL CHECK (length(trim(source_rev)) > 0),
    digest text NOT NULL CHECK (length(trim(digest)) > 0),
    disputed boolean NOT NULL DEFAULT false,
    observed_value text,
    observed_rev text,
    operation_ref text,
    coverage text NOT NULL DEFAULT 'CLEAR' CHECK (coverage IN ('CLEAR','PARTIAL','UNREADABLE','FAILED')),
    evidence_ref text NOT NULL CHECK (length(trim(evidence_ref)) > 0),
    observed_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    PRIMARY KEY (merchant_id, store_id, correction_id, evidence_id),
    UNIQUE (merchant_id, store_id, correction_id, source, event_key, source_rev, digest),
    UNIQUE (merchant_id, store_id, correction_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, correction_id)
        REFERENCES case_correction (merchant_id, store_id, correction_id),
    CHECK (observed_at <= received_at),
    CHECK (kind <> 'ACCEPTED' OR (operation_ref IS NOT NULL AND length(trim(operation_ref)) > 0))
);

CREATE INDEX case_correction_evidence_order
    ON case_correction_evidence (merchant_id, store_id, correction_id, observed_at DESC, recorded_at);

-- Explicit human closure cycles; models can never auto-close.
CREATE TABLE case_closure (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    closure_id uuid NOT NULL,
    subject_kind text NOT NULL CHECK (subject_kind IN ('CASE','CORRECTION')),
    case_object_id uuid,
    correction_id uuid,
    cycle int NOT NULL CHECK (cycle >= 1),
    result text NOT NULL CHECK (result IN ('RESOLVED','EXCLUDED','UNRESOLVED_STOPPED')),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    reason text NOT NULL CHECK (length(trim(reason)) > 0),
    residual_risk text,
    review_condition text,
    closed_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, closure_id),
    UNIQUE (merchant_id, store_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, case_object_id)
        REFERENCES case_contact (merchant_id, store_id, object_id),
    FOREIGN KEY (merchant_id, store_id, correction_id)
        REFERENCES case_correction (merchant_id, store_id, correction_id),
    CHECK (
        (subject_kind = 'CASE' AND case_object_id IS NOT NULL AND correction_id IS NULL)
        OR (subject_kind = 'CORRECTION' AND correction_id IS NOT NULL AND case_object_id IS NULL)
    ),
    CHECK (
        (result = 'UNRESOLVED_STOPPED')
        = (residual_risk IS NOT NULL AND length(trim(residual_risk)) > 0
           AND review_condition IS NOT NULL AND length(trim(review_condition)) > 0)
    )
);

CREATE UNIQUE INDEX case_closure_case_cycle
    ON case_closure (merchant_id, store_id, case_object_id, cycle)
    WHERE subject_kind = 'CASE';

CREATE UNIQUE INDEX case_closure_corr_cycle
    ON case_closure (merchant_id, store_id, correction_id, cycle)
    WHERE subject_kind = 'CORRECTION';

-- Exact snapshot of requirements used to justify a case closure; drives selective reopening.
CREATE TABLE case_closure_basis (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    closure_id uuid NOT NULL,
    object_id uuid NOT NULL,
    requirement_id uuid NOT NULL,
    correction_id uuid,
    proof_kind text NOT NULL,
    requirement_status text NOT NULL CHECK (requirement_status IN ('VERIFIED','EXCLUDED','OPEN')),
    PRIMARY KEY (merchant_id, store_id, closure_id, requirement_id),
    FOREIGN KEY (merchant_id, store_id, closure_id)
        REFERENCES case_closure (merchant_id, store_id, closure_id),
    FOREIGN KEY (merchant_id, store_id, object_id, requirement_id)
        REFERENCES case_requirement (merchant_id, store_id, object_id, requirement_id)
);

CREATE INDEX case_closure_basis_by_correction
    ON case_closure_basis (merchant_id, store_id, correction_id)
    WHERE correction_id IS NOT NULL;

-- Physically guarantees at most one reopening per closure cycle, even under repeated counter-evidence.
CREATE TABLE case_reopening (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    closure_id uuid NOT NULL,
    correction_id uuid NOT NULL,
    evidence_id uuid NOT NULL,
    reopened_by uuid NOT NULL,
    reason text NOT NULL CHECK (length(trim(reason)) > 0),
    reopened_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, closure_id),
    FOREIGN KEY (merchant_id, store_id, closure_id)
        REFERENCES case_closure (merchant_id, store_id, closure_id),
    FOREIGN KEY (merchant_id, store_id, correction_id, evidence_id)
        REFERENCES case_correction_evidence (merchant_id, store_id, correction_id, evidence_id)
);

-- Request idempotency ledger for correction commands.
CREATE TABLE case_correction_request (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    operation text NOT NULL,
    request_id uuid NOT NULL,
    payload_digest bytea NOT NULL CHECK (octet_length(payload_digest) = 32),
    target_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, actor_id, operation, request_id)
);

-- Strict tenant + store + object-grant FORCE RLS on every new table.
ALTER TABLE case_correction ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_correction FORCE ROW LEVEL SECURITY;
CREATE POLICY correction_scope ON case_correction USING (
    merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
    AND EXISTS (
        SELECT 1 FROM object_access g
        WHERE g.merchant_id = case_correction.merchant_id
          AND g.store_id = case_correction.store_id
          AND g.workspace IN ('CASE', 'PRODUCT')
          AND g.field_name = 'SUMMARY'
          AND g.operation = 'READ'
    )
);
CREATE POLICY correction_creator ON case_correction AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        created_by = nullif(current_setting('workbench.subject', true), '')::uuid
        AND EXISTS (
            SELECT 1 FROM object_access g
            WHERE g.merchant_id = case_correction.merchant_id
              AND g.store_id = case_correction.store_id
              AND g.workspace IN ('CASE', 'PRODUCT')
              AND g.field_name = 'SUMMARY'
              AND g.operation = 'EDIT'
        )
    );
CREATE POLICY correction_editor ON case_correction AS RESTRICTIVE FOR UPDATE
    USING (
        EXISTS (
            SELECT 1 FROM object_access g
            WHERE g.merchant_id = case_correction.merchant_id
              AND g.store_id = case_correction.store_id
              AND g.workspace IN ('CASE', 'PRODUCT')
              AND g.field_name = 'SUMMARY'
              AND g.operation = 'EDIT'
        )
    );

ALTER TABLE case_correction_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_correction_event FORCE ROW LEVEL SECURITY;
CREATE POLICY correction_event_scope ON case_correction_event USING (
    EXISTS (
        SELECT 1 FROM case_correction c
        WHERE (c.merchant_id, c.store_id, c.correction_id) =
              (case_correction_event.merchant_id, case_correction_event.store_id, case_correction_event.correction_id)
    )
);
CREATE POLICY correction_event_actor ON case_correction_event AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE case_requirement ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_requirement FORCE ROW LEVEL SECURITY;
CREATE POLICY requirement_scope ON case_requirement USING (
    EXISTS (
        SELECT 1 FROM case_contact c
        WHERE (c.merchant_id, c.store_id, c.object_id) =
              (case_requirement.merchant_id, case_requirement.store_id, case_requirement.object_id)
    )
);
CREATE POLICY requirement_actor ON case_requirement AS RESTRICTIVE FOR INSERT
    WITH CHECK (
        actor_id = nullif(current_setting('workbench.subject', true), '')::uuid
        AND EXISTS (
            SELECT 1 FROM object_access g
            WHERE g.workspace = 'CASE'
              AND (g.merchant_id, g.store_id, g.object_id) =
                  (case_requirement.merchant_id, case_requirement.store_id, case_requirement.object_id)
              AND g.field_name = 'SUMMARY'
              AND g.operation = 'EDIT'
        )
    );
CREATE POLICY requirement_editor ON case_requirement AS RESTRICTIVE FOR UPDATE
    USING (
        EXISTS (
            SELECT 1 FROM object_access g
            WHERE g.workspace = 'CASE'
              AND (g.merchant_id, g.store_id, g.object_id) =
                  (case_requirement.merchant_id, case_requirement.store_id, case_requirement.object_id)
              AND g.field_name = 'SUMMARY'
              AND g.operation = 'EDIT'
        )
    );

ALTER TABLE case_correction_evidence ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_correction_evidence FORCE ROW LEVEL SECURITY;
CREATE POLICY correction_evidence_scope ON case_correction_evidence USING (
    EXISTS (
        SELECT 1 FROM case_correction c
        WHERE (c.merchant_id, c.store_id, c.correction_id) =
              (case_correction_evidence.merchant_id, case_correction_evidence.store_id, case_correction_evidence.correction_id)
    )
);
CREATE POLICY correction_evidence_actor ON case_correction_evidence AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE case_closure ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_closure FORCE ROW LEVEL SECURITY;
CREATE POLICY closure_scope ON case_closure USING (
    merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
    AND (
        (subject_kind = 'CASE' AND EXISTS (
            SELECT 1 FROM case_contact c
            WHERE (c.merchant_id, c.store_id, c.object_id) =
                  (case_closure.merchant_id, case_closure.store_id, case_closure.case_object_id)
        ))
        OR (subject_kind = 'CORRECTION' AND EXISTS (
            SELECT 1 FROM case_correction c
            WHERE (c.merchant_id, c.store_id, c.correction_id) =
                  (case_closure.merchant_id, case_closure.store_id, case_closure.correction_id)
        ))
    )
);
CREATE POLICY closure_actor ON case_closure AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE case_closure_basis ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_closure_basis FORCE ROW LEVEL SECURITY;
CREATE POLICY closure_basis_scope ON case_closure_basis USING (
    EXISTS (
        SELECT 1 FROM case_closure c
        WHERE (c.merchant_id, c.store_id, c.closure_id) =
              (case_closure_basis.merchant_id, case_closure_basis.store_id, case_closure_basis.closure_id)
    )
);

ALTER TABLE case_reopening ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_reopening FORCE ROW LEVEL SECURITY;
CREATE POLICY reopening_scope ON case_reopening USING (
    EXISTS (
        SELECT 1 FROM case_closure c
        WHERE (c.merchant_id, c.store_id, c.closure_id) =
              (case_reopening.merchant_id, case_reopening.store_id, case_reopening.closure_id)
    )
);
CREATE POLICY reopening_actor ON case_reopening AS RESTRICTIVE FOR INSERT
    WITH CHECK (reopened_by = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE case_correction_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_correction_request FORCE ROW LEVEL SECURITY;
CREATE POLICY correction_request_scope ON case_correction_request USING (
    merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
    AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid
);

GRANT SELECT, INSERT ON
    case_correction,
    case_correction_event,
    case_requirement,
    case_correction_evidence,
    case_closure,
    case_closure_basis,
    case_reopening,
    case_correction_request
TO "${runtimeRole}";

GRANT UPDATE (
    goal_key, expected_value, target_rev, operation_ref, changed_at,
    owner_id, verifier_id, due_at, revision, closed_at
) ON case_correction TO "${runtimeRole}";

GRANT UPDATE (
    status, excluded_reason, verified_by, verified_at, verification_note,
    owner_id, verifier_id, due_at
) ON case_requirement TO "${runtimeRole}";
