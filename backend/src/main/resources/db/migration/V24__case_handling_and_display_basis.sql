-- An inbox can require original editing for handling as well as the usual read/summary grants.
-- Keep existing assignment fingerprints. A temporarily disabled editor cannot block another claimant.
ALTER TABLE assignment ADD COLUMN requires_original_edit boolean NOT NULL DEFAULT false
    CHECK (NOT requires_original_edit OR requires_original);

CREATE OR REPLACE FUNCTION assignment_grants(p_store uuid, p_workspace text, p_object uuid, p_recipient uuid)
RETURNS bytea LANGUAGE plpgsql STRICT SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    actor text := nullif(current_setting('workbench.subject', true), '');
    needs_original boolean;
    needs_edit boolean;
    qualification bytea;
BEGIN
    SELECT requires_original, requires_original_edit INTO needs_original, needs_edit
    FROM public.assignment
    WHERE merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
      AND store_id = p_store AND workspace = p_workspace AND object_id = p_object;
    IF NOT FOUND THEN
        RETURN NULL;
    END IF;
    PERFORM set_config('workbench.subject', p_recipient::text, true);
    SELECT sha256(convert_to(string_agg(extract(epoch FROM created_at)::text, '/' ORDER BY field_name, operation)
             FILTER (WHERE NOT (field_name = 'ORIGINAL' AND operation = 'EDIT')), 'UTF8'))
      INTO qualification
      FROM public.object_access
     WHERE merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = p_recipient AND store_id = p_store
       AND workspace = p_workspace AND object_id = p_object
       AND ((field_name = 'SUMMARY' AND operation IN ('READ', 'EDIT'))
            OR (needs_original AND field_name = 'ORIGINAL' AND operation = 'READ')
            OR (needs_edit AND field_name = 'ORIGINAL' AND operation = 'EDIT'))
    HAVING count(*) = CASE WHEN needs_edit THEN 4 WHEN needs_original THEN 3 ELSE 2 END;
    PERFORM set_config('workbench.subject', actor, true);
    RETURN qualification;
END;
$$;

-- Only a verified live-page dependency can pin a ledger version. Other closure kinds keep NULL.
ALTER TABLE case_closure_basis ADD COLUMN display_version bigint
    CHECK (display_version IS NULL OR (display_version > 0 AND correction_id IS NOT NULL
        AND proof_kind = 'DISPLAY_CURRENT' AND requirement_status = 'VERIFIED'));

-- Mirror V23's selective reopening boundary. A product writer need not be allowed to read any case.
-- Bind the triggering event to this merchant, material, listing and writer. Return no ticket data or counts.
CREATE FUNCTION reopen_display_dependents(p_store uuid, p_correction uuid, p_material uuid,
                                         p_event bigint, p_invalidated bigint[])
RETURNS void LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    tenant uuid := nullif(current_setting('workbench.merchant', true), '')::uuid;
    actor uuid := nullif(current_setting('workbench.subject', true), '')::uuid;
    target public.case_correction%ROWTYPE;
BEGIN
    SELECT c.* INTO STRICT target
    FROM public.case_correction c
    JOIN public.display_record d ON (d.merchant_id,d.store_id,d.mapping) = (c.merchant_id,c.store_id,c.mapping)
    WHERE c.merchant_id=tenant AND c.store_id=p_store AND c.correction_id=p_correction
      AND d.workspace='PRODUCT' AND d.object_id=p_material AND d.version=p_event
      AND d.actor_id=actor AND d.command='RECORD'
      AND EXISTS (SELECT FROM public.object_access g WHERE g.merchant_id=tenant AND g.subject_id=actor
          AND g.store_id=p_store AND g.workspace='PRODUCT' AND g.field_name='SUMMARY' AND g.operation='EDIT')
      AND EXISTS (SELECT FROM public.object_access g WHERE g.merchant_id=tenant AND g.subject_id=actor
          AND g.store_id=p_store AND g.workspace='PRODUCT' AND g.object_id=p_material
          AND g.field_name='ORIGINAL' AND g.operation='EDIT');

    INSERT INTO public.case_reopening (merchant_id,store_id,closure_id,correction_id,reopened_by,reason)
    SELECT tenant,p_store,b.closure_id,p_correction,actor,
        '商品实见与结案依据不符，复核 ' || target.mapping || ' / ' || target.slot_key || ' · 记录 v' || p_event
    FROM public.case_closure_basis b
    JOIN public.case_closure c USING (merchant_id,store_id,closure_id)
    JOIN public.display_record original
      ON (original.merchant_id,original.store_id,original.workspace,original.object_id,original.mapping,original.version)
       = (b.merchant_id,b.store_id,'PRODUCT',p_material,target.mapping,b.display_version)
    WHERE b.merchant_id=tenant AND b.store_id=p_store AND b.correction_id=p_correction
      AND original.command='RECORD' AND original.body #>> '{evidence,kind}'='OBSERVATION'
      AND original.body #>> '{evidence,location,slot}'=target.slot_key
      AND c.subject_kind='CASE' AND c.result='RESOLVED'
      AND b.proof_kind='DISPLAY_CURRENT' AND b.requirement_status='VERIFIED'
      AND b.display_version < p_event AND b.display_version = ANY(p_invalidated)
    ON CONFLICT (merchant_id,store_id,closure_id) DO NOTHING;
END;
$$;

REVOKE ALL ON FUNCTION reopen_display_dependents(uuid,uuid,uuid,bigint,bigint[]) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION reopen_display_dependents(uuid,uuid,uuid,bigint,bigint[]) TO "${runtimeRole}";
