ALTER TABLE object_access
    DROP CONSTRAINT object_access_operation_check,
    ADD CONSTRAINT object_access_operation_check
        CHECK (operation IN ('READ', 'MODEL_INPUT', 'EXPORT', 'EDIT', 'REVIEW'));

-- A material record can be used by several shops. Each mapping is itself an authorized object.
-- Only trusted provisioning can link listings and physical proof to the material record.
CREATE TABLE product_listing (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace = 'PRODUCT'),
    object_id uuid NOT NULL,
    mapping text NOT NULL CHECK (length(mapping) BETWEEN 1 AND 100),
    sku text NOT NULL,
    variant text NOT NULL,
    market text NOT NULL CHECK (market IN ('US', 'JP', 'HISTORY')),
    shop_id uuid NOT NULL,
    listing_id uuid NOT NULL,
    PRIMARY KEY (merchant_id,store_id,workspace,object_id,mapping),
    UNIQUE (merchant_id,shop_id,listing_id)
);

CREATE TABLE product_proof (
    merchant_id uuid NOT NULL,
    store_id uuid NOT NULL,
    workspace text NOT NULL,
    object_id uuid NOT NULL,
    mapping text NOT NULL,
    id uuid NOT NULL DEFAULT gen_random_uuid(),
    lot text NOT NULL CHECK (length(lot) BETWEEN 1 AND 64),
    label text NOT NULL,
    PRIMARY KEY (merchant_id,id),
    FOREIGN KEY (merchant_id,store_id,workspace,object_id,mapping)
        REFERENCES product_listing (merchant_id,store_id,workspace,object_id,mapping)
);

ALTER TABLE product_listing ENABLE ROW LEVEL SECURITY;
ALTER TABLE product_listing FORCE ROW LEVEL SECURITY;
CREATE POLICY readable_listing ON product_listing
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND EXISTS (SELECT 1 FROM object_access g
           WHERE (g.merchant_id,g.store_id,g.workspace,g.object_id) =
                 (product_listing.merchant_id,shop_id,product_listing.workspace,listing_id)
             AND g.field_name = 'SUMMARY' AND g.operation = 'READ'));
ALTER TABLE product_proof ENABLE ROW LEVEL SECURITY;
ALTER TABLE product_proof FORCE ROW LEVEL SECURITY;
CREATE POLICY readable_proof ON product_proof
    USING (EXISTS (SELECT 1 FROM product_listing l
           WHERE (l.merchant_id,l.store_id,l.workspace,l.object_id,l.mapping) =
                 (product_proof.merchant_id,product_proof.store_id,product_proof.workspace,
                  product_proof.object_id,product_proof.mapping)));
GRANT SELECT ON product_listing, product_proof TO "${runtimeRole}";
