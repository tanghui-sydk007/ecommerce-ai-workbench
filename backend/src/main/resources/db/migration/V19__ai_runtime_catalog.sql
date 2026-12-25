-- AI runtime capability catalog (store-scoped, DRAFT -> TRIALED -> ACTIVE -> RETIRED)
-- and single-transition idempotent execution route audit with PostgreSQL FORCE RLS.

CREATE TABLE ai_capability (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    capability_code text NOT NULL CHECK (capability_code ~ '^[a-z][a-z0-9._-]{1,63}$'),
    version text NOT NULL CHECK (version ~ '^v[1-9][0-9]{0,8}$'),
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    purpose text NOT NULL CHECK (purpose IN ('SPEC_REVIEW', 'CUSTOMER_REPLY')),
    allowed_fields text[] NOT NULL
        CHECK (cardinality(allowed_fields) >= 1 AND allowed_fields <@ ARRAY['SUMMARY', 'ORIGINAL', 'ATTACHMENT']::text[]),
    model_tier text NOT NULL CHECK (model_tier IN ('FAST', 'STANDARD', 'REASONING')),
    provider_mode text NOT NULL CHECK (provider_mode IN ('FIXED_OFFLINE', 'OPENAI_COMPATIBLE')),
    max_units integer NOT NULL CHECK (max_units BETWEEN 1 AND 100),
    status text NOT NULL DEFAULT 'DRAFT' CHECK (status IN ('DRAFT', 'TRIALED', 'ACTIVE', 'RETIRED')),
    created_by uuid NOT NULL,
    trialed_by uuid,
    activated_by uuid,
    trial_object_id uuid,
    trial_evidence_revision bigint CHECK (trial_evidence_revision IS NULL OR trial_evidence_revision >= 1),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, capability_code, version),
    FOREIGN KEY (merchant_id, store_id, workspace, trial_object_id, trial_evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision),
    CHECK (purpose = CASE workspace WHEN 'PRODUCT' THEN 'SPEC_REVIEW' ELSE 'CUSTOMER_REPLY' END),
    CHECK (status NOT IN ('TRIALED', 'ACTIVE') OR (trialed_by IS NOT NULL
            AND trial_object_id IS NOT NULL AND trial_evidence_revision IS NOT NULL)),
    CHECK (status <> 'ACTIVE' OR activated_by IS NOT NULL)
);

CREATE TABLE ai_route_audit (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    operation_mode text NOT NULL CHECK (operation_mode IN ('TRIAL', 'EXECUTE')),
    capability_code text NOT NULL,
    capability_version text NOT NULL,
    evidence_revision bigint NOT NULL CHECK (evidence_revision >= 1),
    requested_tier text NOT NULL CHECK (requested_tier IN ('FAST', 'STANDARD', 'REASONING')),
    resolved_provider text NOT NULL CHECK (length(trim(resolved_provider)) BETWEEN 1 AND 64),
    pruned_fields text[] NOT NULL DEFAULT ARRAY[]::text[],
    input_digest text NOT NULL CHECK (input_digest ~ '^[0-9a-f]{64}$'),
    status text NOT NULL CHECK (status IN ('IN_FLIGHT', 'SUCCEEDED', 'FALLBACK_MANUAL', 'RATE_LIMITED', 'BUDGET_EXCEEDED', 'DENIED')),
    output_text text,
    fallback_reason text,
    units_charged integer NOT NULL CHECK (units_charged >= 0),
    reserved_units integer NOT NULL DEFAULT 0 CHECK (reserved_units >= 0),
    budget_day date,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, capability_code, capability_version)
        REFERENCES ai_capability (merchant_id, store_id, capability_code, version),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision),
    CHECK ((status = 'SUCCEEDED') = (output_text IS NOT NULL)),
    CHECK ((status = 'SUCCEEDED') OR units_charged = 0),
    CHECK ((status = 'IN_FLIGHT') = (reserved_units > 0 AND budget_day IS NOT NULL))
);

ALTER TABLE ai_capability ENABLE ROW LEVEL SECURITY;
ALTER TABLE ai_capability FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_ai_capability ON ai_capability
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY actor_create_ai_capability ON ai_capability AS RESTRICTIVE FOR INSERT
    WITH CHECK (created_by = nullif(current_setting('workbench.subject', true), '')::uuid
            AND status = 'DRAFT');
CREATE POLICY capability_lifecycle_update ON ai_capability AS RESTRICTIVE FOR UPDATE
    USING (status <> 'RETIRED')
    WITH CHECK (
        (status = 'TRIALED' AND trialed_by = nullif(current_setting('workbench.subject', true), '')::uuid)
        OR (status = 'ACTIVE' AND activated_by = nullif(current_setting('workbench.subject', true), '')::uuid)
        OR status = 'RETIRED'
    );

ALTER TABLE ai_route_audit ENABLE ROW LEVEL SECURITY;
ALTER TABLE ai_route_audit FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_ai_route_audit ON ai_route_audit
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);
CREATE POLICY settle_route_audit_once ON ai_route_audit AS RESTRICTIVE FOR UPDATE
    USING (status = 'IN_FLIGHT' AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid)
    WITH CHECK (status <> 'IN_FLIGHT' AND reserved_units = 0 AND budget_day IS NULL);

GRANT SELECT, INSERT ON ai_capability TO "${runtimeRole}";
GRANT UPDATE (status, trialed_by, activated_by, trial_object_id, trial_evidence_revision, updated_at)
    ON ai_capability TO "${runtimeRole}";
GRANT SELECT, INSERT ON ai_route_audit TO "${runtimeRole}";
GRANT UPDATE (status, resolved_provider, output_text, fallback_reason, units_charged, reserved_units, budget_day)
    ON ai_route_audit TO "${runtimeRole}";
