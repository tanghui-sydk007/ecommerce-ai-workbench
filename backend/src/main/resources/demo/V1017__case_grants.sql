-- Each local colleague handles one ticket. Only aggregate access is shared.
DO $$
DECLARE
    tenant uuid := '${east}';
    staff uuid;
    own uuid;
    japan uuid := '00000000-0000-0000-0000-000000000009';
BEGIN
    PERFORM set_config('workbench.merchant',tenant::text,true);
    FOR staff, own IN SELECT * FROM (VALUES
        ('00000000-0000-0000-0000-000000000002'::uuid,'00000000-0000-0000-0000-000000000101'::uuid),
        ('00000000-0000-0000-0000-000000000001'::uuid,'00000000-0000-0000-0000-000000000102'::uuid)
    ) AS pairs(actor,ticket) LOOP
        PERFORM set_config('workbench.subject',staff::text,true);
        INSERT INTO object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
        SELECT tenant,staff,japan,'CASE',ticket,'SUMMARY','READ'
        FROM (VALUES ('00000000-0000-0000-0000-000000000101'::uuid),
                     ('00000000-0000-0000-0000-000000000102'::uuid)) AS tickets(ticket);
        INSERT INTO object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
        SELECT tenant,staff,japan,'CASE',own,field,op FROM (VALUES
            ('SUMMARY','EDIT'), ('SUMMARY','MODEL_INPUT'), ('ORIGINAL','READ'), ('ORIGINAL','EDIT'), ('ORIGINAL','MODEL_INPUT'),
            ('ORIGINAL','EXPORT'), ('ATTACHMENT','READ'), ('ATTACHMENT','EXPORT')
        ) AS grant_list(field,op);
    END LOOP;
END;
$$;

-- Inspect only the two provisioned role slots. No ticket table or user-supplied identifier.
CREATE FUNCTION demo_case_staff_gap() RETURNS boolean LANGUAGE plpgsql SECURITY INVOKER
SET search_path = pg_catalog, public
AS $$
DECLARE
    original text := current_setting('workbench.subject',true);
    colleague uuid;
    target uuid;
    staffed boolean;
BEGIN
    IF original IS DISTINCT FROM '00000000-0000-0000-0000-000000000001'
       OR current_setting('workbench.merchant',true) IS DISTINCT FROM '${east}' THEN
        RETURN false;
    END IF;
    FOREACH target IN ARRAY ARRAY['00000000-0000-0000-0000-000000000101'::uuid,
                                  '00000000-0000-0000-0000-000000000102'::uuid] LOOP
        FOREACH colleague IN ARRAY ARRAY['00000000-0000-0000-0000-000000000001'::uuid,
                                         '00000000-0000-0000-0000-000000000002'::uuid] LOOP
            PERFORM set_config('workbench.subject',colleague::text,true);
            SELECT count(*)=3 INTO staffed FROM public.object_access
                WHERE store_id='00000000-0000-0000-0000-000000000009' AND workspace='CASE'
                AND object_id=target AND ((field_name='SUMMARY' AND operation IN ('EDIT','READ'))
                    OR (field_name='ORIGINAL' AND operation='READ'));
            EXIT WHEN staffed;
        END LOOP;
        PERFORM set_config('workbench.subject',original,true);
        IF NOT staffed THEN RETURN true; END IF;
    END LOOP;
    RETURN false;
END;
$$;
REVOKE ALL ON FUNCTION demo_case_staff_gap() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION demo_case_staff_gap() TO "${runtimeRole}";
