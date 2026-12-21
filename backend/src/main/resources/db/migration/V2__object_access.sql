-- Only the trusted provisioning role can change grants. A grant is an
-- exact tuple, never a wildcard or an implication from a management role.
CREATE TABLE object_access (
    merchant_id uuid NOT NULL,
    subject_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    field_name text NOT NULL CHECK (field_name IN ('SUMMARY', 'ORIGINAL', 'ATTACHMENT')),
    operation text NOT NULL CHECK (operation IN ('READ', 'MODEL_INPUT', 'EXPORT', 'EDIT')),
    created_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
);

ALTER TABLE object_access ENABLE ROW LEVEL SECURITY;
ALTER TABLE object_access FORCE ROW LEVEL SECURITY;

-- PostgreSQL can leave an empty string after a transaction-local setting expires.
CREATE POLICY own_access ON object_access
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = nullif(current_setting('workbench.subject', true), '')::uuid);

GRANT SELECT ON object_access TO "${runtimeRole}";
