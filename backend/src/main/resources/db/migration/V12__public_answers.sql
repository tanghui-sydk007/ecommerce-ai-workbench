ALTER TABLE object_access
    DROP CONSTRAINT object_access_operation_check,
    ADD CONSTRAINT object_access_operation_check
        CHECK (operation IN ('READ','MODEL_INPUT','EXPORT','EDIT','REVIEW','READ_PUBLIC'));

-- Both the staff ledger and the restricted projection recheck exactly the same authority.
-- Reference columns explicitly so that new fields can be added to decisions in later migrations.
CREATE VIEW trusted_decision AS
    SELECT d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.id
    FROM fact_decision d JOIN review_authority a
        ON (a.merchant_id,a.store_id,a.workspace,a.object_id,a.mapping,a.id) =
           (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.authority_id)
     WHERE a.revoked_at IS NULL AND a.trusted_during @> statement_timestamp()
       AND (a.row_id,a.source_version,a.lot,a.part,a.purposes) =
           (d.row_id,d.source_version,d.lot,d.part,d.purposes)
       AND a.valid_during @> d.valid_during
       AND ((a.kind = 'UPSTREAM' AND NOT d.self_review)
         OR (a.kind = 'SELF' AND d.self_review AND a.subject_id = d.actor_id));

-- Do not expose decision identifiers through the READ_PUBLIC policy below.
CREATE VIEW staff_trust WITH (security_barrier = true) AS
    SELECT d.* FROM trusted_decision d JOIN product_listing l USING (merchant_id,store_id,workspace,object_id,mapping)
    WHERE EXISTS (SELECT 1 FROM object_access g
        WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
              (l.merchant_id,l.shop_id,l.workspace,l.listing_id)
          AND g.field_name = 'SUMMARY' AND g.operation = 'READ');
GRANT SELECT ON staff_trust TO "${runtimeRole}";

-- Only the view owner gains this limited SELECT policy. Keeping it off the application
-- role prevents a READ_PUBLIC grant opening the listing, proof or review tables directly.
CREATE POLICY preview_listing ON product_listing FOR SELECT TO CURRENT_USER
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
        AND market <> 'HISTORY' AND EXISTS (SELECT 1 FROM object_access g
            WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                  (product_listing.merchant_id,shop_id,product_listing.workspace,listing_id)
              AND g.field_name = 'SUMMARY' AND g.operation = 'READ_PUBLIC'));

-- Private to the migration role. The answer and copy projections share the same
-- statement-time snapshot and evidence checks; only they may expose selected fields.
CREATE VIEW available_evidence AS
    SELECT a.merchant_id,a.store_id,a.workspace,a.object_id,a.revision
    FROM audit_entry a JOIN source_rev s ON (s.merchant_id,s.store_id,s.workspace,s.object_id,s.id) =
        (a.merchant_id,a.store_id,a.workspace,a.object_id,a.source_rev_id)
    WHERE a.operation = 'CITE' AND s.withdrawn_at IS NULL;

CREATE VIEW current_supply AS
    SELECT w.merchant_id,w.store_id,w.workspace,w.object_id,w.mapping,unnest(e.lots) AS lot
    FROM supply_window w JOIN supply_event e USING (merchant_id,store_id,workspace,object_id,mapping,version)
    JOIN available_evidence v ON (v.merchant_id,v.store_id,v.workspace,v.object_id,v.revision) =
        (e.merchant_id,e.store_id,e.workspace,e.object_id,e.evidence_revision)
    WHERE w.superseded_at IS NULL AND w.valid_during @> statement_timestamp();

CREATE VIEW current_approved AS
    SELECT d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.lot,d.attribute,
           d.part,d.approved_value,d.unit,d.level,d.id,d.row_id,d.source_version,d.evidence_revision,g.purpose
    FROM fact_grant g JOIN fact_decision d ON
        (g.merchant_id,g.store_id,g.workspace,g.object_id,g.mapping,g.lot,g.attribute,g.decision_id) =
        (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.lot,d.attribute,d.id)
    JOIN available_evidence v ON (v.merchant_id,v.store_id,v.workspace,v.object_id,v.revision) =
        (d.merchant_id,d.store_id,d.workspace,d.object_id,d.evidence_revision)
    WHERE g.superseded_at IS NULL AND g.valid_during @> statement_timestamp()
      AND (d.authority_id IS NULL OR EXISTS (SELECT 1 FROM trusted_decision t
          WHERE (t.merchant_id,t.store_id,t.workspace,t.object_id,t.mapping,t.id) =
                (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.id)));

-- Missing terms must survive the joins, so a partially approved mixture cannot read as complete.
CREATE VIEW public_answer WITH (security_barrier = true) AS
SELECT l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping,l.sku,s.lot IS NOT NULL AS supplied,
       d.part,d.approved_value,d.unit,d.level
FROM product_listing l
LEFT JOIN current_supply s USING (merchant_id,store_id,workspace,object_id,mapping)
LEFT JOIN current_approved d ON (l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping,s.lot) =
        (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.lot)
    AND d.purpose = 'ANSWER'
    AND d.attribute = CASE l.sku WHEN 'CABLE-01' THEN 'thickness' WHEN 'REFILL-01' THEN 'quantity' END
WHERE l.market <> 'HISTORY'
  AND EXISTS (SELECT 1 FROM object_access g
      WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
            (l.merchant_id,l.shop_id,l.workspace,l.listing_id)
        AND g.field_name = 'SUMMARY' AND g.operation = 'READ_PUBLIC')
  AND EXISTS (SELECT 1 FROM object_access g
      WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
            (l.merchant_id,l.store_id,l.workspace,l.object_id)
        AND g.field_name = 'SUMMARY' AND g.operation = 'READ_PUBLIC');

GRANT SELECT ON public_answer TO "${runtimeRole}";
