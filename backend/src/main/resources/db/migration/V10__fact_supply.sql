-- A recorded supply change is distinct from the field approval and the time it takes effect.
-- An empty set withdraws only the stated interval, without creating a fictitious lot.
CREATE TABLE supply_event (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    version bigint NOT NULL CHECK (version > 0),
    actor_id uuid NOT NULL,
    request_id uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    created_at timestamptz NOT NULL,
    evidence_id uuid NOT NULL,
    evidence_revision bigint NOT NULL,
    reason text NOT NULL CHECK (char_length(reason) BETWEEN 1 AND 500),
    lots text[] NOT NULL CHECK (cardinality(lots) <= 20),
    valid_during tstzrange NOT NULL CHECK (NOT isempty(valid_during) AND lower_inc(valid_during)
                                             AND NOT upper_inc(valid_during)),
    start_offset integer NOT NULL,
    end_offset integer NOT NULL,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, mapping, version),
    UNIQUE (merchant_id, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, mapping, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping)
        REFERENCES product_listing (merchant_id, store_id, workspace, object_id, mapping),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_id)
        REFERENCES import_row (merchant_id, store_id, workspace, object_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision)
);

-- Supersede by closing the record period. The surviving parts retain their original event.
CREATE TABLE supply_window (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    version bigint NOT NULL,
    valid_during tstzrange NOT NULL CHECK (NOT isempty(valid_during) AND lower_inc(valid_during)
                                             AND NOT upper_inc(valid_during)),
    start_offset integer NOT NULL,
    end_offset integer NOT NULL,
    recorded_at timestamptz NOT NULL,
    superseded_at timestamptz CHECK (superseded_at > recorded_at),
    known_during tstzrange GENERATED ALWAYS AS (tstzrange(recorded_at, superseded_at, '[)')) STORED,
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, mapping, version)
        REFERENCES supply_event (merchant_id, store_id, workspace, object_id, mapping, version),
    EXCLUDE USING gist (merchant_id WITH =, store_id WITH =, workspace WITH =, object_id WITH =,
                        mapping WITH =, valid_during WITH &&, known_during WITH &&)
);

ALTER TABLE supply_event ENABLE ROW LEVEL SECURITY;
ALTER TABLE supply_event FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_supply ON supply_event
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id, l.store_id, l.workspace, l.object_id, l.mapping) =
              (supply_event.merchant_id, supply_event.store_id, supply_event.workspace,
               supply_event.object_id, supply_event.mapping)));
CREATE POLICY own_supply ON supply_event AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE supply_window ENABLE ROW LEVEL SECURITY;
ALTER TABLE supply_window FORCE ROW LEVEL SECURITY;
CREATE POLICY visible_window ON supply_window
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id, l.store_id, l.workspace, l.object_id, l.mapping) =
              (supply_window.merchant_id, supply_window.store_id, supply_window.workspace,
               supply_window.object_id, supply_window.mapping)));
CREATE POLICY close_window ON supply_window AS RESTRICTIVE FOR UPDATE
    USING (superseded_at IS NULL) WITH CHECK (superseded_at IS NOT NULL);

GRANT SELECT, INSERT ON supply_event, supply_window TO "${runtimeRole}";
GRANT UPDATE (superseded_at) ON supply_window TO "${runtimeRole}";
