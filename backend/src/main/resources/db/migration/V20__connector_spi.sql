-- Platform-agnostic external connector SPI:
-- Store-scoped connections, immutable read-only envelope ledger, conflict journal,
-- and action-key pre-reservation / UNKNOWN reconciliation ledger with PostgreSQL FORCE RLS.

CREATE TABLE connector_connection (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    connection_id text NOT NULL CHECK (connection_id ~ '^[a-zA-Z0-9._-]{3,64}$'),
    source_system text NOT NULL CHECK (source_system ~ '^[a-z][a-z0-9._-]{1,63}$'),
    adapter_kind text NOT NULL CHECK (adapter_kind IN (
        'FILE_IMPORT', 'ODOO_SANDBOX', 'STOREFRONT_SANDBOX', 'HELPDESK_SANDBOX'
    )),
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'PAUSED', 'REVOKED')),
    created_by uuid NOT NULL,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, connection_id)
);

CREATE TABLE connector_envelope (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    connection_id text NOT NULL,
    record_type text NOT NULL CHECK (record_type IN (
        'catalog.variant', 'catalog.lot', 'catalog.supply_window',
        'fulfillment.order_line', 'fulfillment.shipment', 'fulfillment.return_refund',
        'channel.listing', 'channel.submission_receipt', 'channel.page_observation',
        'support.thread', 'support.message'
    )),
    source_system text NOT NULL CHECK (source_system ~ '^[a-z][a-z0-9._-]{1,63}$'),
    source_event_id text NOT NULL CHECK (length(trim(source_event_id)) BETWEEN 1 AND 256),
    source_revision text NOT NULL CHECK (length(trim(source_revision)) BETWEEN 1 AND 128),
    data_class text NOT NULL CHECK (data_class IN ('DEMO', 'TEST', 'LIVE')),
    locator text NOT NULL CHECK (length(trim(locator)) BETWEEN 1 AND 512),
    observed_at timestamptz NOT NULL,
    received_at timestamptz NOT NULL,
    ingested_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    content_digest text NOT NULL CHECK (content_digest ~ '^[0-9a-f]{64}$'),
    payload_json jsonb NOT NULL CHECK (jsonb_typeof(payload_json) = 'object'),
    ingested_by uuid NOT NULL,
    PRIMARY KEY (merchant_id, id),
    UNIQUE (merchant_id, store_id, connection_id, source_system, source_event_id, source_revision),
    FOREIGN KEY (merchant_id, store_id, connection_id)
        REFERENCES connector_connection (merchant_id, store_id, connection_id),
    CHECK (observed_at <= received_at AND received_at <= ingested_at)
);

CREATE TABLE connector_conflict (
    merchant_id uuid NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    store_id uuid NOT NULL,
    connection_id text NOT NULL,
    record_type text NOT NULL CHECK (record_type IN (
        'catalog.variant', 'catalog.lot', 'catalog.supply_window',
        'fulfillment.order_line', 'fulfillment.shipment', 'fulfillment.return_refund',
        'channel.listing', 'channel.submission_receipt', 'channel.page_observation',
        'support.thread', 'support.message'
    )),
    source_system text NOT NULL,
    source_event_id text NOT NULL,
    source_revision text NOT NULL,
    existing_digest text NOT NULL CHECK (existing_digest ~ '^[0-9a-f]{64}$'),
    incoming_digest text NOT NULL CHECK (incoming_digest ~ '^[0-9a-f]{64}$'),
    existing_envelope_id uuid NOT NULL,
    detected_by uuid NOT NULL,
    detected_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id),
    FOREIGN KEY (merchant_id, existing_envelope_id)
        REFERENCES connector_envelope (merchant_id, id),
    CHECK (existing_digest <> incoming_digest)
);

CREATE TABLE connector_action_key (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    action_key text NOT NULL CHECK (action_key ~ '^[a-zA-Z0-9:._-]{4,128}$'),
    action_kind text NOT NULL CHECK (action_kind ~ '^[a-z][a-z0-9._-]{1,63}$'),
    request_digest text NOT NULL CHECK (request_digest ~ '^[0-9a-f]{64}$'),
    status text NOT NULL DEFAULT 'RESERVED' CHECK (status IN ('RESERVED', 'SUCCEEDED', 'UNKNOWN', 'FAILED')),
    actor_id uuid NOT NULL,
    receipt_ref text,
    error_detail text CHECK (error_detail IS NULL OR length(error_detail) <= 512),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, store_id, action_key),
    CHECK ((status = 'SUCCEEDED' AND receipt_ref IS NOT NULL AND length(trim(receipt_ref)) BETWEEN 1 AND 256)
        OR (status <> 'SUCCEEDED' AND receipt_ref IS NULL))
);

ALTER TABLE connector_connection ENABLE ROW LEVEL SECURITY;
ALTER TABLE connector_connection FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_connector_connection ON connector_connection
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY actor_create_connector_connection ON connector_connection AS RESTRICTIVE FOR INSERT
    WITH CHECK (created_by = nullif(current_setting('workbench.subject', true), '')::uuid
            AND status = 'ACTIVE');
CREATE POLICY connector_connection_status_update ON connector_connection AS RESTRICTIVE FOR UPDATE
    USING (status <> 'REVOKED')
    WITH CHECK (status IN ('ACTIVE', 'PAUSED', 'REVOKED'));

ALTER TABLE connector_envelope ENABLE ROW LEVEL SECURITY;
ALTER TABLE connector_envelope FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_connector_envelope ON connector_envelope
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND ingested_by = nullif(current_setting('workbench.subject', true), '')::uuid);
CREATE POLICY active_connection_envelope ON connector_envelope AS RESTRICTIVE FOR INSERT
    WITH CHECK (EXISTS (
        SELECT 1 FROM connector_connection c
         WHERE c.merchant_id = connector_envelope.merchant_id
           AND c.store_id = connector_envelope.store_id
           AND c.connection_id = connector_envelope.connection_id
           AND c.source_system = connector_envelope.source_system
           AND c.status = 'ACTIVE'
    ));

ALTER TABLE connector_conflict ENABLE ROW LEVEL SECURITY;
ALTER TABLE connector_conflict FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_connector_conflict ON connector_conflict
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND detected_by = nullif(current_setting('workbench.subject', true), '')::uuid);
CREATE POLICY active_connection_conflict ON connector_conflict AS RESTRICTIVE FOR INSERT
    WITH CHECK (EXISTS (
        SELECT 1 FROM connector_connection c
         WHERE c.merchant_id = connector_conflict.merchant_id
           AND c.store_id = connector_conflict.store_id
           AND c.connection_id = connector_conflict.connection_id
           AND c.source_system = connector_conflict.source_system
           AND c.status = 'ACTIVE'
    ));

ALTER TABLE connector_action_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE connector_action_key FORCE ROW LEVEL SECURITY;
CREATE POLICY merchant_connector_action_key ON connector_action_key
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid)
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY actor_reserve_action_key ON connector_action_key AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid
            AND status = 'RESERVED');
CREATE POLICY settle_action_key_transition ON connector_action_key AS RESTRICTIVE FOR UPDATE
    USING (status IN ('RESERVED', 'UNKNOWN'))
    WITH CHECK (status IN ('SUCCEEDED', 'UNKNOWN', 'FAILED'));

GRANT SELECT, INSERT ON connector_connection TO "${runtimeRole}";
GRANT UPDATE (status, updated_at) ON connector_connection TO "${runtimeRole}";
GRANT SELECT, INSERT ON connector_envelope TO "${runtimeRole}";
GRANT SELECT, INSERT ON connector_conflict TO "${runtimeRole}";
GRANT SELECT, INSERT ON connector_action_key TO "${runtimeRole}";
GRANT UPDATE (status, receipt_ref, error_detail, updated_at) ON connector_action_key TO "${runtimeRole}";
