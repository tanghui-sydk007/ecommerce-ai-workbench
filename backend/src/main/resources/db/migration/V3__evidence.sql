-- A stable lock and a monotonic revision per object. Business decisions stay in their modules.
CREATE TABLE object_revision (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id)
);

CREATE TABLE source_rev (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    document_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    data_class text NOT NULL CHECK (data_class IN ('DEMO', 'TEST', 'LIVE')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    withdrawn_at timestamptz,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, document_id, version),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES object_revision (merchant_id, store_id, workspace, object_id)
);

-- The immutable result is the new revision number. Keep its request key and
-- parameter digest with the audit entry so replay never reads a cached payload.
CREATE TABLE audit_entry (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    actor_id uuid NOT NULL,
    request_key uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    operation text NOT NULL CHECK (operation IN ('REGISTER', 'CITE', 'WITHDRAW')),
    reason text NOT NULL CHECK (reason IN ('RECEIVED', 'REVIEW', 'CORRECTION', 'MISSING_PROOF', 'RETRACTED')),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    source_rev_id uuid NOT NULL,
    purpose text,
    anchor text,
    position_no integer,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, revision),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, operation, request_key),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES object_revision (merchant_id, store_id, workspace, object_id),
    FOREIGN KEY (merchant_id, source_rev_id) REFERENCES source_rev (merchant_id, id),
    CHECK (CASE WHEN operation = 'CITE' THEN
        purpose IS NOT NULL AND purpose = CASE workspace WHEN 'PRODUCT' THEN 'SPEC_REVIEW' ELSE 'CUSTOMER_REPLY' END
        AND anchor IS NOT NULL AND anchor IN ('PAGE', 'ROW', 'MESSAGE')
        AND position_no IS NOT NULL AND position_no > 0
    ELSE purpose IS NULL AND anchor IS NULL AND position_no IS NULL END)
);

ALTER TABLE object_revision ENABLE ROW LEVEL SECURITY;
ALTER TABLE object_revision FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_revisions ON object_revision
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);

ALTER TABLE source_rev ENABLE ROW LEVEL SECURITY;
ALTER TABLE source_rev FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_sources ON source_rev
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY withdraw_once ON source_rev AS RESTRICTIVE FOR UPDATE
    USING (withdrawn_at IS NULL) WITH CHECK (withdrawn_at IS NOT NULL);

ALTER TABLE audit_entry ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_entry FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_history ON audit_entry
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

GRANT SELECT, INSERT ON object_revision, source_rev, audit_entry TO "${runtimeRole}";
GRANT UPDATE (revision) ON object_revision TO "${runtimeRole}";
GRANT UPDATE (withdrawn_at) ON source_rev TO "${runtimeRole}";
