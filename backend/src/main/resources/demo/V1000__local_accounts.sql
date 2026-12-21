-- Only tools/dev.py demo adds this location, on a disposable database. Never replay grants at login.
DO $$
DECLARE
    tenant uuid;
    actor uuid;
BEGIN
    FOREACH tenant IN ARRAY ARRAY['${east}'::uuid, '${west}'::uuid] LOOP
        PERFORM set_config('workbench.merchant', tenant::text, true);
        FOR actor IN SELECT DISTINCT subject_id FROM (VALUES
            ('00000000-0000-0000-0000-000000000001'::uuid),
            ('00000000-0000-0000-0000-000000000002'::uuid)
        ) AS staff(subject_id) LOOP
            PERFORM set_config('workbench.subject', actor::text, true);
            INSERT INTO object_access
                (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
            SELECT tenant, actor, '00000000-0000-0000-0000-000000000003', area,
                   '00000000-0000-0000-0000-000000000004', field, op
              FROM (VALUES ('PRODUCT'), ('CASE')) AS workspace(area)
             CROSS JOIN (VALUES ('ORIGINAL'), ('SUMMARY')) AS fields(field)
             CROSS JOIN (VALUES ('READ'), ('EDIT'), ('MODEL_INPUT')) AS actions(op);
        END LOOP;
    END LOOP;
END;
$$;
