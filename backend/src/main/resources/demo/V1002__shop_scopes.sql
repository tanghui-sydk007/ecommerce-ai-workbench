DO $$
DECLARE
    tenant uuid;
    actor uuid;
    home uuid := '00000000-0000-0000-0000-000000000003';
    japan uuid := '00000000-0000-0000-0000-000000000009';
    material uuid := '00000000-0000-0000-0000-000000000005';
    item record;
    lot_name text;
BEGIN
    FOREACH tenant IN ARRAY ARRAY['${east}'::uuid, '${west}'::uuid] LOOP
        PERFORM set_config('workbench.merchant', tenant::text, true);
        FOREACH actor IN ARRAY ARRAY['00000000-0000-0000-0000-000000000001'::uuid,
                                     '00000000-0000-0000-0000-000000000002'::uuid] LOOP
            PERFORM set_config('workbench.subject', actor::text, true);
            INSERT INTO object_access
                (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
            SELECT tenant,actor,home,'PRODUCT',material,'SUMMARY',op
              FROM (VALUES ('REVIEW'),('EXPORT')) AS extra(op);
            FOR item IN SELECT * FROM (VALUES
                ('L-US','CABLE-01','B','US',home,'00000000-0000-0000-0000-000000000006'::uuid),
                ('L-JP','CABLE-01','B','JP',japan,'00000000-0000-0000-0000-000000000007'::uuid),
                ('L-BOX','REFILL-01','盒装','US',home,'00000000-0000-0000-0000-000000000008'::uuid),
                ('H-A','CABLE-01','A','HISTORY',home,'00000000-0000-0000-0000-000000000010'::uuid)
            ) AS mapped(code,sku,variant,market,shop,listing) LOOP
                INSERT INTO object_access
                    (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                SELECT tenant,actor,item.shop,'PRODUCT',item.listing,'SUMMARY',op
                  FROM (VALUES ('READ'),('EDIT'),('REVIEW'),('MODEL_INPUT'),('EXPORT')) AS actions(op);
                INSERT INTO product_listing
                VALUES (tenant,home,'PRODUCT',material,item.code,item.sku,item.variant,item.market,item.shop,item.listing)
                ON CONFLICT DO NOTHING;
                IF FOUND AND item.market <> 'HISTORY' THEN
                    FOREACH lot_name IN ARRAY (CASE WHEN item.code = 'L-BOX' THEN ARRAY['旧包装','新包装']
                                                  ELSE ARRAY['LOT-1','LOT-2'] END) LOOP
                        INSERT INTO product_proof (merchant_id,store_id,workspace,object_id,mapping,lot,label)
                        VALUES (tenant,home,'PRODUCT',material,item.code,lot_name,'实物标签 · ' || lot_name);
                    END LOOP;
                END IF;
            END LOOP;
        END LOOP;
    END LOOP;
END;
$$;
