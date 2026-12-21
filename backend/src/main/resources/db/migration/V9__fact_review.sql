-- Only the provisioning role imports an upstream approval or a scoped self-review exception.
-- Row identity pins the exact product, field, raw evidence and submitted revision.
CREATE TABLE review_authority (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    kind text NOT NULL CHECK (kind IN ('UPSTREAM', 'SELF')),
    issuer text NOT NULL CHECK (btrim(issuer) <> ''),
    subject_id uuid,
    row_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    lot text NOT NULL,
    part text NOT NULL CHECK (part IN ('FULL', 'MAX')),
    purposes text NOT NULL,
    valid_during tstzrange NOT NULL CHECK (NOT isempty(valid_during) AND lower_inc(valid_during)
                                          AND NOT upper_inc(valid_during)),
    trusted_during tstzrange NOT NULL,
    revoked_at timestamptz,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping)
        REFERENCES product_listing (merchant_id, store_id, workspace, object_id, mapping),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, row_id)
        REFERENCES import_row (merchant_id, store_id, workspace, object_id, id),
    CHECK ((kind = 'SELF') = (subject_id IS NOT NULL))
);

CREATE TABLE fact_decision (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    created_at timestamptz NOT NULL,
    import_version bigint NOT NULL CHECK (import_version > 0),
    row_id uuid NOT NULL,
    source_version bigint NOT NULL,
    evidence_revision bigint NOT NULL,
    lot text NOT NULL CHECK (char_length(lot) <= 64),
    attribute text NOT NULL,
    part text NOT NULL CHECK (part IN ('FULL', 'MAX')),
    approved_value text NOT NULL,
    unit text NOT NULL,
    level text NOT NULL,
    action text NOT NULL CHECK (action IN ('APPROVE','REJECT','RETURN','CORRECT','REVOKE','SUSPEND')),
    purposes text NOT NULL,
    valid_during tstzrange NOT NULL CHECK (NOT isempty(valid_during) AND lower_inc(valid_during)
                                          AND NOT upper_inc(valid_during)),
    start_offset integer NOT NULL,
    end_offset integer NOT NULL,
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
    predecessor_id uuid,
    authority_id uuid,
    self_review boolean NOT NULL,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, version),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, actor_id, request_id),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, id, lot, attribute),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping)
        REFERENCES product_listing (merchant_id, store_id, workspace, object_id, mapping),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, row_id)
        REFERENCES import_row (merchant_id, store_id, workspace, object_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, predecessor_id)
        REFERENCES fact_decision (merchant_id, store_id, workspace, object_id, mapping, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, authority_id)
        REFERENCES review_authority (merchant_id, store_id, workspace, object_id, mapping, id),
    CHECK ((action IN ('CORRECT','REVOKE','SUSPEND')) = (predecessor_id IS NOT NULL)),
    CHECK ((action IN ('APPROVE','CORRECT')) = (approved_value <> '')),
    CHECK (NOT self_review OR authority_id IS NOT NULL)
);

-- FULL and MAX both include the upper limit, so they cannot overlap for the same use.
CREATE TABLE fact_grant (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    decision_id uuid NOT NULL,
    lot text NOT NULL,
    attribute text NOT NULL,
    purpose text NOT NULL CHECK (purpose IN ('CONTENT','ANSWER','INTERNAL')),
    valid_during tstzrange NOT NULL CHECK (NOT isempty(valid_during) AND lower_inc(valid_during)
                                          AND NOT upper_inc(valid_during)),
    start_offset integer NOT NULL,
    end_offset integer NOT NULL,
    recorded_at timestamptz NOT NULL,
    superseded_at timestamptz CHECK (superseded_at > recorded_at),
    known_during tstzrange GENERATED ALWAYS AS (tstzrange(recorded_at, superseded_at, '[)')) STORED,
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, decision_id, lot, attribute)
        REFERENCES fact_decision (merchant_id, store_id, workspace, object_id, mapping, id, lot, attribute),
    EXCLUDE USING gist (merchant_id WITH =, store_id WITH =, workspace WITH =, object_id WITH =,
        mapping WITH =, lot WITH =, attribute WITH =, purpose WITH =,
        valid_during WITH &&, known_during WITH &&)
);

ALTER TABLE review_authority ENABLE ROW LEVEL SECURITY;
ALTER TABLE review_authority FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_review_authority ON review_authority
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id, l.store_id, l.workspace, l.object_id, l.mapping) =
              (review_authority.merchant_id, review_authority.store_id, review_authority.workspace,
               review_authority.object_id, review_authority.mapping)));

ALTER TABLE fact_decision ENABLE ROW LEVEL SECURITY;
ALTER TABLE fact_decision FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_decisions ON fact_decision
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id, l.store_id, l.workspace, l.object_id, l.mapping) =
              (fact_decision.merchant_id, fact_decision.store_id, fact_decision.workspace,
               fact_decision.object_id, fact_decision.mapping)));
CREATE POLICY own_decisions ON fact_decision AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE fact_grant ENABLE ROW LEVEL SECURITY;
ALTER TABLE fact_grant FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_grants ON fact_grant
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id, l.store_id, l.workspace, l.object_id, l.mapping) =
              (fact_grant.merchant_id, fact_grant.store_id, fact_grant.workspace,
               fact_grant.object_id, fact_grant.mapping)));
CREATE POLICY close_grant ON fact_grant AS RESTRICTIVE FOR UPDATE
    USING (superseded_at IS NULL) WITH CHECK (superseded_at IS NOT NULL);

GRANT SELECT ON review_authority TO "${runtimeRole}";
GRANT SELECT, INSERT ON fact_decision, fact_grant TO "${runtimeRole}";
GRANT UPDATE (superseded_at) ON fact_grant TO "${runtimeRole}";
