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
