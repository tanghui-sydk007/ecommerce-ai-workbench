-- Even an all-duplicate file gets its own batch, without changing the evidence revision.
CREATE TABLE import_head (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    version bigint NOT NULL DEFAULT 0 CHECK (version >= 0),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id)
);

CREATE TABLE import_batch (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    batch_id uuid NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    file_name text NOT NULL CHECK (char_length(file_name) BETWEEN 1 AND 120),
    format text NOT NULL CHECK (format IN ('CSV', 'TEXT', 'MANUAL')),
    actor_id uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    request_id uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, batch_id),
    UNIQUE (merchant_id, store_id, workspace, object_id, version),
    UNIQUE (merchant_id, store_id, workspace, object_id, actor_id, request_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id)
        REFERENCES import_head (merchant_id, store_id, workspace, object_id)
);

-- One immutable attempt per physical input record, including errors and duplicates.
CREATE TABLE import_row (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    batch_id uuid NOT NULL,
    id uuid NOT NULL,
    line integer NOT NULL CHECK (line > 0),
    raw text NOT NULL,
    record_key text NOT NULL,
    sku text NOT NULL,
    variant text NOT NULL,
    lot text NOT NULL,
    attribute text NOT NULL,
    raw_value text NOT NULL,
    unit text NOT NULL,
    level text NOT NULL,
    qualifiers text NOT NULL,
    normalized_value text NOT NULL,
    normalized_unit text NOT NULL,
    warning text NOT NULL,
    error text NOT NULL,
    outcome text NOT NULL CHECK (outcome IN ('VALID', 'DUPLICATE', 'UNMATCHED', 'FAILED')),
    document_id uuid NOT NULL,
    source_version bigint NOT NULL CHECK (source_version > 0),
    evidence_revision bigint NOT NULL,
    previous_id uuid,
    duplicate_of uuid,
    PRIMARY KEY (merchant_id, store_id, workspace, object_id, id),
    UNIQUE (merchant_id, store_id, workspace, object_id, batch_id, line),
    UNIQUE (merchant_id, store_id, workspace, object_id, previous_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, batch_id)
        REFERENCES import_batch (merchant_id, store_id, workspace, object_id, batch_id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, previous_id)
        REFERENCES import_row (merchant_id, store_id, workspace, object_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, duplicate_of)
        REFERENCES import_row (merchant_id, store_id, workspace, object_id, id),
    FOREIGN KEY (merchant_id, store_id, workspace, object_id, evidence_revision)
        REFERENCES audit_entry (merchant_id, store_id, workspace, object_id, revision),
    CHECK ((outcome = 'DUPLICATE') = (duplicate_of IS NOT NULL)),
    CHECK ((source_version > 1 AND duplicate_of IS NULL) = (previous_id IS NOT NULL)),
    CHECK (outcome <> 'VALID' OR (sku <> '' AND variant <> '' AND error = ''))
);

CREATE UNIQUE INDEX import_original ON import_row
    (merchant_id, store_id, workspace, object_id, document_id, source_version)
    WHERE duplicate_of IS NULL;

ALTER TABLE import_head ENABLE ROW LEVEL SECURITY;
ALTER TABLE import_head FORCE ROW LEVEL SECURITY;
CREATE POLICY readable_imports ON import_head
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
        AND 2 = (SELECT count(*) FROM object_access g
            WHERE (g.merchant_id, g.store_id, g.workspace, g.object_id) =
                  (import_head.merchant_id, import_head.store_id, import_head.workspace, import_head.object_id)
              AND g.field_name IN ('SUMMARY', 'ORIGINAL') AND g.operation = 'READ'));

ALTER TABLE import_batch ENABLE ROW LEVEL SECURITY;
ALTER TABLE import_batch FORCE ROW LEVEL SECURITY;
CREATE POLICY readable_batches ON import_batch
    USING (EXISTS (SELECT 1 FROM import_head h
            WHERE (h.merchant_id, h.store_id, h.workspace, h.object_id) =
                  (import_batch.merchant_id, import_batch.store_id, import_batch.workspace, import_batch.object_id)));
CREATE POLICY own_batch ON import_batch AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE import_row ENABLE ROW LEVEL SECURITY;
ALTER TABLE import_row FORCE ROW LEVEL SECURITY;
CREATE POLICY readable_import_rows ON import_row
    USING (EXISTS (SELECT 1 FROM import_head h
            WHERE (h.merchant_id, h.store_id, h.workspace, h.object_id) =
                  (import_row.merchant_id, import_row.store_id, import_row.workspace, import_row.object_id)));

GRANT SELECT, INSERT ON import_head, import_batch, import_row TO "${runtimeRole}";
GRANT UPDATE (version) ON import_head TO "${runtimeRole}";
