-- The summary has no raw ticket, order or buyer identifiers. Keys are scoped source digests.
CREATE TABLE case_contact (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL,
    workspace text NOT NULL DEFAULT 'CASE' CHECK (workspace = 'CASE'),
    source text NOT NULL, ticket_key text NOT NULL, order_key text, buyer_key text,
    edition text, messages int NOT NULL DEFAULT 0 CHECK (messages >= 0),
    revision bigint NOT NULL DEFAULT 0 CHECK (revision >= 0),
    PRIMARY KEY (merchant_id, store_id, object_id),
    UNIQUE (merchant_id, store_id, source, ticket_key),
    UNIQUE (merchant_id, store_id, object_id, source),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES assignment (merchant_id, store_id, workspace, object_id)
);

CREATE TABLE case_order_ref (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL,
    ticket text NOT NULL, order_ref text, line_ref text, ordered_at timestamptz, applied_at timestamptz,
    market text NOT NULL, source_zone text NOT NULL, due_at timestamptz NOT NULL, deadline_ref text NOT NULL,
    deadline_observed_at timestamptz NOT NULL,
    label_edition text, label_mapping text, label_lot text, label_ref text, label_observed_at timestamptz,
    PRIMARY KEY (merchant_id, store_id, object_id),
    FOREIGN KEY (merchant_id, store_id, object_id) REFERENCES case_contact
);

-- Multiple deliveries may carry one message. An inconsistent replay is recorded without replacing it.
CREATE TABLE case_delivery (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL, source text NOT NULL,
    delivery text NOT NULL, event_key text NOT NULL, digest text NOT NULL,
    disposition text NOT NULL CHECK (disposition IN ('ACCEPTED','DUPLICATE','CONFLICT','LINKED','TIME_DISPUTED')),
    source_rev int, line_ref text,
    CHECK ((disposition = 'LINKED') = (source_rev IS NOT NULL AND line_ref IS NOT NULL)),
    received_at timestamptz NOT NULL, recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, source, delivery, digest),
    FOREIGN KEY (merchant_id, store_id, object_id, source) REFERENCES case_contact (merchant_id, store_id, object_id, source)
);
CREATE UNIQUE INDEX case_delivery_once ON case_delivery (merchant_id, store_id, source, delivery)
    WHERE disposition IN ('ACCEPTED','DUPLICATE');
-- An unchanged revision may receive its line later. Do not rewrite the original message.
CREATE UNIQUE INDEX case_line_once ON case_delivery (merchant_id, store_id, source, event_key, source_rev)
    WHERE disposition = 'LINKED';

-- A later revision must still belong to the original contact, even if the actor cannot see it.
CREATE TABLE case_message_owner (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL, source text NOT NULL,
    external_message text NOT NULL,
    PRIMARY KEY (merchant_id, store_id, source, external_message),
    UNIQUE (merchant_id, store_id, object_id, source, external_message),
    FOREIGN KEY (merchant_id, store_id, object_id, source) REFERENCES case_contact (merchant_id, store_id, object_id, source)
);

CREATE TABLE case_message (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL, source text NOT NULL,
    external_message text NOT NULL, source_rev int NOT NULL CHECK (source_rev > 0),
    excerpt text NOT NULL CHECK (length(excerpt) BETWEEN 1 AND 500), line_ref text,
    digest text NOT NULL, received_at timestamptz NOT NULL, recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, source, external_message, source_rev),
    FOREIGN KEY (merchant_id, store_id, object_id, source, external_message)
        REFERENCES case_message_owner (merchant_id, store_id, object_id, source, external_message),
    FOREIGN KEY (merchant_id, store_id, object_id, source) REFERENCES case_contact (merchant_id, store_id, object_id, source)
);
CREATE INDEX case_timeline ON case_message (merchant_id, store_id, object_id, received_at);

-- Immutable evidence, not a "sent" flag. The current deadline is the last correction or the initial source.
CREATE TABLE case_activity (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL,
    revision bigint NOT NULL, actor_id uuid NOT NULL, request_id uuid NOT NULL, digest text NOT NULL,
    kind text NOT NULL CHECK (kind IN ('LABEL','DRAFT','ADOPT','DISCARD','RECEIPT','END','DEADLINE')),
    draft text, basis text, source_ref text, observed_at timestamptz, due_at timestamptz,
    label_edition text, label_mapping text, label_lot text, deadline_reason text,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, object_id, revision),
    UNIQUE (merchant_id, store_id, object_id, actor_id, request_id),
    UNIQUE (merchant_id, store_id, object_id, kind, source_ref),
    FOREIGN KEY (merchant_id, store_id, object_id) REFERENCES case_contact,
    CHECK ((kind IN ('DRAFT','ADOPT')) = (draft IS NOT NULL AND basis IS NOT NULL)),
    CHECK ((kind IN ('LABEL','RECEIPT','END','DEADLINE')) = (source_ref IS NOT NULL AND observed_at IS NOT NULL)),
    CHECK ((kind = 'DEADLINE') = (due_at IS NOT NULL AND deadline_reason IS NOT NULL)),
    CHECK ((kind = 'LABEL') = (label_edition IS NOT NULL AND label_mapping IS NOT NULL AND label_lot IS NOT NULL))
);

-- A change of owner freezes the missing item, even if later evidence resolves it.
CREATE TABLE case_handoff (
    merchant_id uuid NOT NULL, store_id uuid NOT NULL, object_id uuid NOT NULL,
    workspace text NOT NULL DEFAULT 'CASE' CHECK (workspace='CASE'),
    revision bigint NOT NULL, missing text NOT NULL,
    PRIMARY KEY (merchant_id,store_id,object_id,revision),
    FOREIGN KEY (merchant_id,store_id,workspace,object_id,revision) REFERENCES assignment_event,
    FOREIGN KEY (merchant_id,store_id,object_id) REFERENCES case_contact
);

ALTER TABLE case_contact ENABLE ROW LEVEL SECURITY;
ALTER TABLE case_contact FORCE ROW LEVEL SECURITY;
CREATE POLICY case_scope ON case_contact USING (
    merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
    AND EXISTS (SELECT FROM object_access g WHERE g.workspace = 'CASE'
        AND (g.merchant_id,g.store_id,g.object_id) = (case_contact.merchant_id,case_contact.store_id,case_contact.object_id)
        AND g.field_name = 'SUMMARY' AND g.operation = 'READ')
);
DO $$
DECLARE
    t text;
BEGIN
    FOREACH t IN ARRAY ARRAY['case_order_ref','case_delivery','case_message_owner','case_message','case_activity','case_handoff'] LOOP
        EXECUTE format('ALTER TABLE %I ENABLE ROW LEVEL SECURITY', t);
        EXECUTE format('ALTER TABLE %I FORCE ROW LEVEL SECURITY', t);
        -- Assignments marked requires_original enforce both READ grants.
        EXECUTE format('CREATE POLICY readable_ticket ON %1$I USING (EXISTS (
            SELECT FROM assignment a WHERE a.workspace = ''CASE'' AND a.requires_original
            AND (a.merchant_id,a.store_id,a.object_id) = (%1$I.merchant_id,%1$I.store_id,%1$I.object_id)))', t);
    END LOOP;
END;
$$;
CREATE POLICY case_actor ON case_activity AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);
CREATE POLICY edit_case_summary ON case_contact AS RESTRICTIVE FOR UPDATE
    USING (EXISTS (SELECT FROM object_access g WHERE g.workspace='CASE'
        AND (g.merchant_id,g.store_id,g.object_id) =
            (case_contact.merchant_id,case_contact.store_id,case_contact.object_id)
        AND g.field_name='SUMMARY' AND g.operation='EDIT'));
CREATE POLICY edit_order_link ON case_order_ref AS RESTRICTIVE FOR UPDATE
    USING (2 = (SELECT count(*) FROM object_access g WHERE g.workspace='CASE'
        AND (g.merchant_id,g.store_id,g.object_id) =
            (case_order_ref.merchant_id,case_order_ref.store_id,case_order_ref.object_id)
        AND g.operation='EDIT' AND g.field_name IN ('SUMMARY','ORIGINAL')));
GRANT SELECT, INSERT ON case_contact, case_order_ref, case_delivery, case_message_owner, case_message, case_activity, case_handoff TO "${runtimeRole}";
GRANT UPDATE (order_ref, line_ref, ordered_at, applied_at) ON case_order_ref TO "${runtimeRole}";
GRANT UPDATE (buyer_key, order_key, edition, messages, revision) ON case_contact TO "${runtimeRole}";
