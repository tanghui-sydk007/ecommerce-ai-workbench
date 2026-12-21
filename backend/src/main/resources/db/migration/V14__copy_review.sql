-- Only trusted provisioning changes these settings. An unconfigured merchant retains manual review.
CREATE TABLE copy_policy (
    merchant_id uuid PRIMARY KEY,
    require_human boolean NOT NULL DEFAULT true
);
ALTER TABLE copy_policy ENABLE ROW LEVEL SECURITY;
ALTER TABLE copy_policy FORCE ROW LEVEL SECURITY;
CREATE POLICY own_copy_policy ON copy_policy
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);

-- Reviewing copy is independent of changing approved facts, editing a draft and downloading files.
CREATE TABLE copy_review_grant (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    subject_id uuid NOT NULL,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, subject_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping)
        REFERENCES product_listing (merchant_id, store_id, workspace, object_id, mapping)
);
ALTER TABLE copy_review_grant ENABLE ROW LEVEL SECURITY;
ALTER TABLE copy_review_grant FORCE ROW LEVEL SECURITY;
CREATE POLICY own_copy_reviews ON copy_review_grant
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = nullif(current_setting('workbench.subject', true), '')::uuid);
GRANT SELECT ON copy_policy, copy_review_grant TO "${runtimeRole}";

-- A reviewer can hold SUMMARY/READ on the material and one listing without ORIGINAL access.
-- Require all three permissions independently, including under the view owner's RLS policies.
CREATE VIEW copy_review_scope WITH (security_barrier = true) AS
SELECT l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping,l.sku,l.variant,l.market
FROM product_listing l JOIN copy_review_grant g USING (merchant_id,store_id,workspace,object_id,mapping)
WHERE g.subject_id = nullif(current_setting('workbench.subject', true), '')::uuid
  AND l.merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
  AND EXISTS (SELECT 1 FROM object_access a
      WHERE (a.merchant_id,a.store_id,a.workspace,a.object_id) =
            (l.merchant_id,l.store_id,l.workspace,l.object_id)
        AND a.field_name = 'SUMMARY' AND a.operation = 'READ')
  AND EXISTS (SELECT 1 FROM object_access a
      WHERE (a.merchant_id,a.store_id,a.workspace,a.object_id) =
            (l.merchant_id,l.shop_id,l.workspace,l.listing_id)
        AND a.field_name = 'SUMMARY' AND a.operation = 'READ');

-- Keep missing approvals in the result. Every supplied lot must support the same claim.
CREATE VIEW copy_review_terms WITH (security_barrier = true) AS
SELECT l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping,s.lot,field.attribute,d.id AS decision_id,
       d.row_id,d.source_version,d.evidence_revision,d.approved_value,d.unit
FROM copy_review_scope l JOIN current_supply s USING (merchant_id,store_id,workspace,object_id,mapping)
CROSS JOIN (VALUES ('thickness'),('color')) AS field(attribute)
LEFT JOIN current_approved d ON
    (l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping,s.lot,field.attribute) =
    (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.lot,d.attribute)
    AND d.purpose = 'CONTENT' AND d.part = 'FULL' AND d.level = 'product';
GRANT SELECT ON copy_review_scope, copy_review_terms TO "${runtimeRole}";

-- Existing exports still refer to their CONFIRM. With automatic clearance an export links to the
-- checked SAVE directly. Never fabricate a human confirmation to satisfy a database constraint.
ALTER TABLE copy_action RENAME COLUMN confirmation_id TO release_basis_id;
-- An author's stated sources may be wrong. Only server-resolved decisions enter copy_reference.
ALTER TABLE copy_action ADD COLUMN stated_decisions jsonb
    CHECK (stated_decisions IS NULL OR (operation = 'SAVE' AND jsonb_typeof(stated_decisions) = 'array'));
CREATE POLICY authorized_copy_confirmation ON copy_action AS RESTRICTIVE FOR INSERT
    WITH CHECK (operation <> 'CONFIRM' OR EXISTS (SELECT 1 FROM copy_review_scope g
        WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id,g.mapping) =
              (copy_action.merchant_id,copy_action.store_id,copy_action.workspace,
               copy_action.object_id,copy_action.mapping)));

-- The runtime role can append and replay its own confirmations only, including their references.
CREATE POLICY own_review ON copy_action
    USING (operation = 'CONFIRM' AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid
       AND EXISTS (SELECT 1 FROM copy_review_scope g
        WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id,g.mapping) =
              (copy_action.merchant_id,copy_action.store_id,copy_action.workspace,
               copy_action.object_id,copy_action.mapping)));

-- Only the view owner can read other staff actions on behalf of a reviewer. Expose the most
-- recent draft and its checks, never old drafts, generated responses, readers or download bodies.
CREATE POLICY review_head ON copy_action FOR SELECT TO CURRENT_USER
    USING (EXISTS (SELECT 1 FROM copy_review_scope g
        WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id,g.mapping) =
              (copy_action.merchant_id,copy_action.store_id,copy_action.workspace,
               copy_action.object_id,copy_action.mapping)));
CREATE VIEW copy_for_review WITH (security_barrier = true) AS
SELECT c.merchant_id,c.store_id,c.workspace,c.object_id,c.mapping,c.version,c.draft_version,
       CASE WHEN c.operation = 'SAVE' THEN c.draft END AS draft,
       CASE WHEN c.operation IN ('SAVE','CONFIRM') THEN c.report END AS report,
       c.stated_decisions
FROM copy_review_scope s JOIN copy_action c USING (merchant_id,store_id,workspace,object_id,mapping)
WHERE c.draft_version = (SELECT a.draft_version FROM copy_action a
    WHERE (a.merchant_id,a.store_id,a.workspace,a.object_id,a.mapping) =
          (s.merchant_id,s.store_id,s.workspace,s.object_id,s.mapping)
    ORDER BY a.version DESC LIMIT 1);
GRANT SELECT ON copy_for_review TO "${runtimeRole}";
