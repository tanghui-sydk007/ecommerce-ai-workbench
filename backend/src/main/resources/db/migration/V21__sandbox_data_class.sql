-- Extend source_rev.data_class and connector_envelope.data_class to support the isolated SANDBOX tier.
-- Dynamically drops the unnamed inline data_class CHECK constraints created in V3 and V20.
DO $$
DECLARE
    rec record;
BEGIN
    FOR rec IN
        SELECT conrelid::regclass AS tbl, conname
        FROM pg_constraint
        WHERE contype = 'c'
          AND conrelid IN ('source_rev'::regclass, 'connector_envelope'::regclass)
          AND pg_get_constraintdef(oid) LIKE '%data_class%'
    LOOP
        EXECUTE format('ALTER TABLE %s DROP CONSTRAINT %I', rec.tbl, rec.conname);
    END LOOP;
END
$$;

ALTER TABLE source_rev
    ADD CONSTRAINT source_rev_data_class_check
    CHECK (data_class IN ('DEMO', 'TEST', 'LIVE', 'SANDBOX'));

ALTER TABLE connector_envelope
    ADD CONSTRAINT connector_envelope_data_class_check
    CHECK (data_class IN ('DEMO', 'TEST', 'LIVE', 'SANDBOX'));
