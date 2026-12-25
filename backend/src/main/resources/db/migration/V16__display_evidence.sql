-- Append-only, ordered independently of draft and issue versions. A goal references its own creation.
CREATE TABLE display_record (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    version bigint NOT NULL CHECK (version > 0),
    request_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    target_id uuid NOT NULL,
    command text NOT NULL CHECK (command IN ('CREATE', 'RECORD', 'CLOSE')),
    body jsonb NOT NULL CHECK (jsonb_typeof(body) = 'object'),
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id,store_id,workspace,object_id,mapping,version),
    UNIQUE (merchant_id,store_id,workspace,object_id,mapping,request_id),
    FOREIGN KEY (merchant_id,store_id,workspace,object_id,mapping)
        REFERENCES product_listing (merchant_id,store_id,workspace,object_id,mapping),
    FOREIGN KEY (merchant_id,store_id,workspace,object_id,mapping,target_id)
        REFERENCES display_record (merchant_id,store_id,workspace,object_id,mapping,request_id),
    CHECK ((command = 'CREATE') = (request_id = target_id)),
    CHECK (command <> 'RECORD' OR (body #>> '{evidence,mapping}') IS NOT DISTINCT FROM mapping)
);

ALTER TABLE display_record ENABLE ROW LEVEL SECURITY;
ALTER TABLE display_record FORCE ROW LEVEL SECURITY;
CREATE POLICY display_read ON display_record
    USING (EXISTS (SELECT 1 FROM product_listing l
        WHERE (l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping) =
              (display_record.merchant_id,display_record.store_id,display_record.workspace,
               display_record.object_id,display_record.mapping))
        AND 2 = (SELECT count(*) FROM object_access g
            WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                  (display_record.merchant_id,display_record.store_id,display_record.workspace,display_record.object_id)
              AND g.field_name IN ('SUMMARY','ORIGINAL') AND g.operation = 'READ'));
CREATE POLICY display_actor ON display_record AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

-- A repeat delivery can acknowledge a fresh request without appending a second business event.
CREATE TABLE display_request (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    request_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    parameter_digest bytea NOT NULL CHECK (octet_length(parameter_digest) = 32),
    result_version bigint NOT NULL,
    recorded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id,store_id,workspace,object_id,mapping,request_id),
    FOREIGN KEY (merchant_id,store_id,workspace,object_id,mapping,result_version)
        REFERENCES display_record (merchant_id,store_id,workspace,object_id,mapping,version)
);

ALTER TABLE display_request ENABLE ROW LEVEL SECURITY;
ALTER TABLE display_request FORCE ROW LEVEL SECURITY;
CREATE POLICY display_request_read ON display_request
    USING (EXISTS (SELECT 1 FROM display_record r
        WHERE (r.merchant_id,r.store_id,r.workspace,r.object_id,r.mapping,r.version) =
              (display_request.merchant_id,display_request.store_id,display_request.workspace,
               display_request.object_id,display_request.mapping,display_request.result_version)));
CREATE POLICY display_request_actor ON display_request AS RESTRICTIVE FOR INSERT
    WITH CHECK (actor_id = nullif(current_setting('workbench.subject', true), '')::uuid);

GRANT SELECT, INSERT ON display_record, display_request TO "${runtimeRole}";
