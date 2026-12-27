-- Two disposable originals. The product operator sees neither order nor any attachment.
DO $$
DECLARE
    tenant uuid := '${east}';
    agent uuid := '00000000-0000-0000-0000-000000000002';
BEGIN
    PERFORM set_config('workbench.merchant',tenant::text,true);
    PERFORM set_config('workbench.subject',agent::text,true);
    INSERT INTO object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
    SELECT tenant,agent,'00000000-0000-0000-0000-000000000003','CASE',ticket,field,op
    FROM (VALUES ('00000000-0000-0000-0000-000000000201'::uuid),
                 ('00000000-0000-0000-0000-000000000202'::uuid)) AS tickets(ticket)
    CROSS JOIN (VALUES ('SUMMARY'),('ORIGINAL')) AS fields(field)
    CROSS JOIN (VALUES ('READ'),('EDIT')) AS operations(op);
END;
$$;
