-- One queue position per original object. The append-only event contains its assignee.
CREATE TABLE assignment (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    due_at timestamptz NOT NULL,
    requires_original boolean NOT NULL DEFAULT false,
    revision bigint NOT NULL DEFAULT 1 CHECK (revision > 0),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id)
);

CREATE TABLE assignment_event (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    revision bigint NOT NULL CHECK (revision > 0),
    actor_id uuid NOT NULL,
    previous_owner_id uuid,
    owner_id uuid,
    owner_grants bytea,
    operation text NOT NULL CHECK (operation IN ('INITIALIZE', 'CLAIM', 'RELEASE', 'TRANSFER')),
    reason text NOT NULL CHECK (reason IN ('SPEC_REVIEW', 'MISSING_PROOF', 'HANDOFF', 'CORRECTION', 'ABSENCE', 'REASSIGNED')),
    evidence_revision bigint,
    request_key uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, revision),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, operation, request_key),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES assignment (merchant_id, store_id, workspace, object_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision),
    CHECK ((owner_id IS NULL) = (owner_grants IS NULL)),
    CHECK (CASE operation
        WHEN 'INITIALIZE' THEN revision = 1 AND previous_owner_id IS NULL
        WHEN 'CLAIM' THEN revision > 1 AND owner_id IS NOT NULL AND owner_id = actor_id
        WHEN 'RELEASE' THEN revision > 1 AND owner_id IS NULL AND previous_owner_id IS NOT DISTINCT FROM actor_id
        WHEN 'TRANSFER' THEN revision > 1 AND owner_id IS NOT NULL AND owner_id <> actor_id
            AND previous_owner_id IS NOT DISTINCT FROM actor_id
    END)
);

ALTER TABLE assignment ENABLE ROW LEVEL SECURITY;
ALTER TABLE assignment FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_assignments ON assignment
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
        AND EXISTS (SELECT 1 FROM object_access g
            WHERE (g.merchant_id, g.store_id, g.workspace, g.object_id) =
                  (assignment.merchant_id, assignment.store_id, assignment.workspace, assignment.object_id)
              AND g.field_name = 'SUMMARY' AND g.operation = 'READ')
        AND (NOT requires_original OR EXISTS (SELECT 1 FROM object_access g
            WHERE (g.merchant_id, g.store_id, g.workspace, g.object_id) =
                  (assignment.merchant_id, assignment.store_id, assignment.workspace, assignment.object_id)
              AND g.field_name = 'ORIGINAL' AND g.operation = 'READ')));

ALTER TABLE assignment_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE assignment_event FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_assignment_events ON assignment_event
    USING (EXISTS (SELECT 1 FROM assignment a
            WHERE (a.merchant_id, a.store_id, a.workspace, a.object_id) =
                  (assignment_event.merchant_id, assignment_event.store_id,
                   assignment_event.workspace, assignment_event.object_id)));
CREATE POLICY own_event ON assignment_event AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

-- Only check the named recipient for this object, preserving the current merchant and RLS.
-- Restore the caller before returning. Errors roll back the transaction-local switch.
-- A later regrant must not silently restore a former owner's claim.
CREATE FUNCTION assignment_grants(p_store uuid, p_workspace text, p_object uuid, p_recipient uuid)
RETURNS bytea LANGUAGE plpgsql STRICT SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    actor text := nullif(current_setting('workbench.subject', true), '');
    needs_original boolean;
    qualification bytea;
BEGIN
    -- The assignment's own RLS checks the caller before we inspect the recipient.
    SELECT requires_original INTO needs_original
      FROM public.assignment
     WHERE merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND store_id = p_store AND workspace = p_workspace AND object_id = p_object;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    PERFORM set_config('workbench.subject', p_recipient::text, true);
    SELECT sha256(convert_to(string_agg(extract(epoch FROM created_at)::text, '/' ORDER BY field_name, operation), 'UTF8'))
      INTO qualification
      FROM public.object_access
     WHERE merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = p_recipient AND store_id = p_store
       AND workspace = p_workspace AND object_id = p_object
       AND ((field_name = 'SUMMARY' AND operation IN ('READ', 'EDIT'))
            OR (needs_original AND field_name = 'ORIGINAL' AND operation = 'READ'))
    HAVING count(*) = CASE WHEN needs_original THEN 3 ELSE 2 END;
    PERFORM set_config('workbench.subject', actor, true);
    RETURN qualification;
END;
$$;

REVOKE ALL ON FUNCTION assignment_grants(uuid, text, uuid, uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION assignment_grants(uuid, text, uuid, uuid) TO "${runtimeRole}";
GRANT SELECT, INSERT ON assignment, assignment_event TO "${runtimeRole}";
GRANT UPDATE (revision) ON assignment TO "${runtimeRole}";
