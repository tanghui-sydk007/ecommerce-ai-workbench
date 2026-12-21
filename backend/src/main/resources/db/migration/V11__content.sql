-- A placement is one authorized listing with one locale. Only SAVE advances draft_version.
-- The original check is frozen for each action. Its references also have relational identities.
CREATE TABLE copy_action (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL CHECK (mapping IN ('L-US', 'L-JP')),
    version bigint NOT NULL CHECK (version > 0),
    id uuid NOT NULL,
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    operation text NOT NULL CHECK (operation IN ('GENERATE','TIMEOUT','LATE','SAVE','CONFIRM','EXPORT')),
    draft_version bigint NOT NULL CHECK (draft_version BETWEEN 0 AND version),
    run_id uuid,
    draft jsonb,
    report jsonb,
    confirmation_id uuid,
    file_name text,
    file_body text,
    created_at timestamptz NOT NULL,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, version),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping)
        REFERENCES product_listing (merchant_id, store_id, workspace, object_id, mapping),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, run_id)
        REFERENCES copy_action (merchant_id, store_id, workspace, object_id, mapping, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, confirmation_id)
        REFERENCES copy_action (merchant_id, store_id, workspace, object_id, mapping, id),
    CHECK (operation = 'SAVE' OR (operation = 'LATE') = (run_id IS NOT NULL)),
    CHECK ((operation IN ('GENERATE','TIMEOUT','SAVE')) = (draft IS NOT NULL)),
    CHECK ((operation <> 'LATE') = (report IS NOT NULL)),
    CHECK ((operation = 'EXPORT') = (confirmation_id IS NOT NULL)),
    CHECK ((operation = 'EXPORT') = (file_name IS NOT NULL)),
    CHECK ((operation = 'EXPORT') = (file_body IS NOT NULL))
);

CREATE UNIQUE INDEX copy_draft_version ON copy_action
    (merchant_id, store_id, workspace, object_id, mapping, draft_version) WHERE operation = 'SAVE';
CREATE UNIQUE INDEX copy_late_once ON copy_action
    (merchant_id, store_id, workspace, object_id, mapping, run_id) WHERE operation = 'LATE';

CREATE TABLE copy_reference (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    action_id uuid NOT NULL,
    slot text NOT NULL CHECK (slot IN ('title','feature','spec','condition')),
    decision_id uuid NOT NULL,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, action_id, slot, decision_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, action_id)
        REFERENCES copy_action (merchant_id, store_id, workspace, object_id, mapping, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, decision_id)
        REFERENCES fact_decision (merchant_id, store_id, workspace, object_id, mapping, id)
);

CREATE INDEX copy_decision_usage ON copy_reference (merchant_id, decision_id);

ALTER TABLE copy_action ENABLE ROW LEVEL SECURITY;
ALTER TABLE copy_action FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_copy ON copy_action
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping) =
              (copy_action.merchant_id,copy_action.store_id,copy_action.workspace,copy_action.object_id,copy_action.mapping))
        AND 2 = (SELECT count(*) FROM object_access g
            WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                  (copy_action.merchant_id,copy_action.store_id,copy_action.workspace,copy_action.object_id)
              AND g.field_name IN ('SUMMARY','ORIGINAL') AND g.operation = 'READ'));
CREATE POLICY own_copy ON copy_action AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE copy_reference ENABLE ROW LEVEL SECURITY;
ALTER TABLE copy_reference FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_copy_reference ON copy_reference
    USING (EXISTS (SELECT 1 FROM copy_action c
        WHERE (c.merchant_id,c.store_id,c.workspace,c.object_id,c.mapping,c.id) =
              (copy_reference.merchant_id,copy_reference.store_id,copy_reference.workspace,
               copy_reference.object_id,copy_reference.mapping,copy_reference.action_id)));

GRANT SELECT, INSERT ON copy_action, copy_reference TO "${runtimeRole}";

-- A successful server-side handoff is an audit event only. No draft or business version is advanced.
CREATE TABLE copy_file_access (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    file_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    actor_id uuid NOT NULL,
    served_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, file_id)
        REFERENCES copy_action (merchant_id, store_id, workspace, object_id, mapping, id)
);

CREATE INDEX copy_readers ON copy_file_access
    (merchant_id, store_id, workspace, object_id, mapping, file_id, actor_id);

ALTER TABLE copy_file_access ENABLE ROW LEVEL SECURITY;
ALTER TABLE copy_file_access FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_copy_access ON copy_file_access
    USING (EXISTS (SELECT 1 FROM copy_action c
        WHERE c.operation = 'EXPORT' AND (c.merchant_id,c.store_id,c.workspace,c.object_id,c.mapping,c.id) =
              (copy_file_access.merchant_id,copy_file_access.store_id,copy_file_access.workspace,
               copy_file_access.object_id,copy_file_access.mapping,copy_file_access.file_id)));
CREATE POLICY own_copy_access ON copy_file_access AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

GRANT SELECT, INSERT ON copy_file_access TO "${runtimeRole}";
