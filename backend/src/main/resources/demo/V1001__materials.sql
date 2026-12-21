-- Provision once for the two demo accounts, never when opening a task.
DO $$
DECLARE
    tenant uuid;
    actor uuid;
BEGIN
    FOREACH tenant IN ARRAY ARRAY['${east}'::uuid, '${west}'::uuid] LOOP
        PERFORM set_config('workbench.merchant', tenant::text, true);
        FOREACH actor IN ARRAY ARRAY['00000000-0000-0000-0000-000000000001'::uuid,
                                     '00000000-0000-0000-0000-000000000002'::uuid] LOOP
            PERFORM set_config('workbench.subject', actor::text, true);
            INSERT INTO object_access
                (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
            SELECT merchant_id, subject_id, store_id, workspace,
                   '00000000-0000-0000-0000-000000000005', field_name, operation
              FROM object_access
             WHERE merchant_id = tenant AND subject_id = actor AND workspace = 'PRODUCT'
               AND object_id = '00000000-0000-0000-0000-000000000004';
        END LOOP;
    END LOOP;
END;
$$;
