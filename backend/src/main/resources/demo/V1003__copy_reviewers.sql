-- The two local demonstrators can review text at both shops, independently of who edits the task.
DO $$
DECLARE
    tenant uuid;
    actor uuid;
BEGIN
    FOREACH tenant IN ARRAY ARRAY['${east}'::uuid, '${west}'::uuid] LOOP
        PERFORM set_config('workbench.merchant', tenant::text, true);
        FOREACH actor IN ARRAY ARRAY['00000000-0000-0000-0000-000000000001'::uuid,
                                     '00000000-0000-0000-0000-000000000002'::uuid] LOOP
            PERFORM set_config('workbench.subject', actor::text, true);
            INSERT INTO copy_review_grant (merchant_id,store_id,workspace,object_id,mapping,subject_id)
            SELECT merchant_id,store_id,workspace,object_id,mapping,actor FROM product_listing
             WHERE merchant_id = tenant AND mapping IN ('L-US','L-JP');
        END LOOP;
    END LOOP;
END;
$$;
