-- Trusted provisioning identifies the destination shop and listing, never the proposed SKU.
CREATE TABLE product_destination (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL CHECK (length(btrim(mapping)) BETWEEN 1 AND 100),
    market text NOT NULL CHECK (market IN ('US', 'JP')),
    shop_id uuid NOT NULL,
    listing_id uuid NOT NULL,
    PRIMARY KEY (merchant_id,store_id,workspace,object_id,mapping),
    UNIQUE (merchant_id,shop_id,listing_id)
);
ALTER TABLE product_destination ENABLE ROW LEVEL SECURITY;
ALTER TABLE product_destination FORCE ROW LEVEL SECURITY;
CREATE POLICY provision_destination ON product_destination FOR INSERT TO CURRENT_USER
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid);
CREATE POLICY editable_destination ON product_destination FOR SELECT
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND EXISTS (SELECT 1 FROM object_access g
           WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                 (product_destination.merchant_id,shop_id,product_destination.workspace,listing_id)
             AND g.field_name = 'SUMMARY' AND g.operation = 'EDIT')
       AND EXISTS (SELECT 1 FROM object_access g
           WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                 (product_destination.merchant_id,product_destination.store_id,
                  product_destination.workspace,product_destination.object_id)
             AND g.field_name = 'SUMMARY' AND g.operation = 'EDIT'));
GRANT SELECT ON product_destination TO "${runtimeRole}";

ALTER TABLE product_listing
    ADD COLUMN confirmed_by uuid,
    ADD COLUMN confirmed_at timestamptz,
    ADD CHECK ((confirmed_by IS NULL) = (confirmed_at IS NULL));
CREATE POLICY confirmed_destination ON product_listing AS RESTRICTIVE FOR INSERT TO "${runtimeRole}"
    WITH CHECK (confirmed_by = nullif(current_setting('workbench.subject', true), '')::uuid
       AND confirmed_at = statement_timestamp()
       AND length(btrim(sku)) BETWEEN 1 AND 100 AND length(btrim(variant)) BETWEEN 1 AND 64
       AND EXISTS (SELECT 1 FROM product_destination d
            WHERE (d.merchant_id,d.store_id,d.workspace,d.object_id,d.mapping,d.market,d.shop_id,d.listing_id) =
                  (product_listing.merchant_id,product_listing.store_id,product_listing.workspace,
                   product_listing.object_id,product_listing.mapping,product_listing.market,
                   product_listing.shop_id,product_listing.listing_id)));
GRANT INSERT ON product_listing TO "${runtimeRole}";

-- An explicit conflict resolution is one revision per shop, with both immutable sources.
ALTER TABLE fact_decision
    ADD COLUMN rejected_id uuid,
    ADD COLUMN condition_text text NOT NULL DEFAULT '',
    ADD FOREIGN KEY (merchant_id,store_id,workspace,object_id,rejected_id)
        REFERENCES import_row (merchant_id,store_id,workspace,object_id,id),
    ADD CHECK ((rejected_id IS NULL AND condition_text = '') OR
               (rejected_id IS NOT NULL AND rejected_id <> row_id AND action = 'APPROVE'
                AND length(btrim(condition_text)) BETWEEN 1 AND 500));
