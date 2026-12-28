-- V23 wrote the actual observation version in the frozen reason. V24 added
-- structured pins and an edit requirement, but populated them only on new writes.
-- Run as the migration owner, with FORCE RLS still on. These policies live only
-- inside this transaction. No app session or future caller inherits them.
CREATE POLICY upgrade_inbox ON case_contact FOR SELECT TO CURRENT_USER
    USING (source = '美店客服台');
CREATE POLICY upgrade_orders ON case_order_ref FOR SELECT TO CURRENT_USER
    USING (market = 'US');
CREATE POLICY upgrade_edit ON assignment TO CURRENT_USER
    USING (workspace = 'CASE' AND requires_original)
    WITH CHECK (workspace = 'CASE' AND requires_original AND requires_original_edit);
CREATE POLICY upgrade_closures ON case_closure FOR SELECT TO CURRENT_USER
    USING (subject_kind = 'CASE' AND result = 'RESOLVED');
CREATE POLICY upgrade_target ON case_correction FOR SELECT TO CURRENT_USER
    USING (EXISTS (SELECT FROM case_order_ref r WHERE r.market = 'US'
        AND (r.merchant_id,r.store_id,r.label_mapping) =
            (case_correction.merchant_id,case_correction.store_id,case_correction.mapping)));
CREATE POLICY upgrade_observations ON display_record FOR SELECT TO CURRENT_USER
    USING (command = 'RECORD' AND body #>> '{evidence,kind}' = 'OBSERVATION');

-- Keep assignment history and the V23 grant fingerprint intact. Eligibility
-- checks for original editing run independently, including after a revocation.
UPDATE assignment a SET requires_original_edit = true
FROM case_contact t JOIN case_order_ref r USING (merchant_id,store_id,object_id)
WHERE (a.merchant_id,a.store_id,a.object_id) = (t.merchant_id,t.store_id,t.object_id)
  AND a.workspace = 'CASE' AND a.requires_original AND NOT a.requires_original_edit
  AND t.source = '美店客服台' AND r.market = 'US';

-- Only pin a unique, corroborated original. Never infer the version from
-- today's page, the last receipt or the order in which corrections arrived.
WITH legacy AS (
    SELECT b.merchant_id,b.store_id,b.closure_id,b.requirement_id,c.closed_at,
           x.mapping,x.slot_key,x.expected_value,r.label_edition,r.market,
           substring(c.reason from ' · 实见 [^·]+ · ([0-9T:.Z-]+)$') AS observed,
           c.reason
    FROM case_closure_basis b
    JOIN case_closure c USING (merchant_id,store_id,closure_id)
    JOIN case_contact t ON (t.merchant_id,t.store_id,t.object_id) = (b.merchant_id,b.store_id,b.object_id)
    JOIN case_order_ref r ON (r.merchant_id,r.store_id,r.object_id) = (t.merchant_id,t.store_id,t.object_id)
    JOIN case_correction x ON (x.merchant_id,x.store_id,x.correction_id) = (b.merchant_id,b.store_id,b.correction_id)
    WHERE b.display_version IS NULL AND b.proof_kind = 'DISPLAY_CURRENT' AND b.requirement_status = 'VERIFIED'
      AND c.subject_kind = 'CASE' AND c.result = 'RESOLVED'
      AND t.source = '美店客服台' AND r.market = 'US' AND r.label_mapping = x.mapping AND r.label_lot = x.target_rev
), pins AS (
    SELECT l.merchant_id,l.store_id,l.closure_id,l.requirement_id,min(d.version) AS version
    FROM legacy l JOIN display_record d USING (merchant_id,store_id,mapping)
    CROSS JOIN LATERAL (SELECT ' · ' || l.mapping || ' / ' || l.slot_key || ' v' || d.version ||
                               ' · 实见 ' || l.expected_value || ' · ' || l.observed AS suffix) reason
    WHERE d.command = 'RECORD' AND d.recorded_at <= l.closed_at
      AND d.body #>> '{evidence,kind}' = 'OBSERVATION' AND d.body #>> '{evidence,coverage}' = 'CLEAR'
      AND d.body #>> '{evidence,method}' <> 'TRANSCRIPT'
      AND d.body #>> '{evidence,location,slot}' = l.slot_key
      AND d.body #>> '{evidence,market}' = l.market AND d.body #>> '{evidence,variant}' = l.label_edition
      AND d.body #>> '{evidence,value}' = l.expected_value
      AND right(l.reason, length(reason.suffix)) = reason.suffix
      AND CASE WHEN pg_input_is_valid(l.observed, 'timestamptz')
                 AND pg_input_is_valid(d.body #>> '{evidence,observedAt}', 'timestamptz')
            THEN l.observed::timestamptz = (d.body #>> '{evidence,observedAt}')::timestamptz END
    GROUP BY l.merchant_id,l.store_id,l.closure_id,l.requirement_id
    HAVING count(*) = 1
)
UPDATE case_closure_basis b SET display_version = p.version
FROM pins p
WHERE (b.merchant_id,b.store_id,b.closure_id,b.requirement_id) =
      (p.merchant_id,p.store_id,p.closure_id,p.requirement_id)
  AND b.display_version IS NULL;

DROP POLICY upgrade_observations ON display_record;
DROP POLICY upgrade_target ON case_correction;
DROP POLICY upgrade_closures ON case_closure;
DROP POLICY upgrade_edit ON assignment;
DROP POLICY upgrade_orders ON case_order_ref;
DROP POLICY upgrade_inbox ON case_contact;
