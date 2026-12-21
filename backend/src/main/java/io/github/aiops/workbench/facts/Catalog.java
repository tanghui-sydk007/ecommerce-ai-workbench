package io.github.aiops.workbench.facts;

import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Only previously provisioned shop destinations can receive a confirmed product match. */
@Lazy
@Service
@Transactional
public class Catalog {
    public record Listing(String mapping, String sku, String variant, String market) {}
    public record Proof(UUID id, String mapping, String lot, String label) {}
    private record Entry(Listing listing, ObjectKey scope) {}

    private static final String TARGET = " merchant_id = ? and store_id = ? and workspace = 'PRODUCT' and object_id = ? ";
    private final AccessControl access;
    private final JdbcClient jdbc;

    Catalog(AccessControl access, JdbcClient jdbc) {
        this.access = access;
        this.jdbc = jdbc;
    }

    private void readable(ObjectKey m) {
        if (m.workspace() != Workspace.PRODUCT) throw new AccessDeniedException("Unavailable");
        access.require(m, Field.SUMMARY, Action.READ);
        access.require(m, Field.ORIGINAL, Action.READ);
    }

    public List<Listing> visible(ObjectKey m) {
        readable(m);
        // RLS also checks the listing's own shop and object READ grant.
        return jdbc.sql("select mapping, sku, variant, market from product_listing where " + TARGET
                        + " order by (mapping = 'L-US') desc, mapping")
                .params(m.merchantId(), m.storeId(), m.objectId()).query(Listing.class).list();
    }

    /** Bind once. An identical retry is harmless, a different product cannot overwrite a confirmed listing. */
    public Listing confirm(ObjectKey m, String mapping, String sku, String variant) {
        readable(m);
        var actor = access.require(m, Field.SUMMARY, Action.EDIT);
        if (mapping == null || mapping.isBlank() || sku == null || sku.isBlank() || sku.length() > 100
                || variant == null || variant.isBlank() || variant.length() > 64
                || sku.codePoints().anyMatch(Character::isISOControl)
                || variant.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("请确认店铺、商品编号与款式。");
        }
        var scope = jdbc.sql("select shop_id, listing_id from product_destination where " + TARGET + " and mapping = ?")
                .params(m.merchantId(), m.storeId(), m.objectId(), mapping)
                .query((rs, n) -> new ObjectKey(m.merchantId(), rs.getObject("shop_id", UUID.class), Workspace.PRODUCT,
                        rs.getObject("listing_id", UUID.class)))
                .optional().orElseThrow(() -> new AccessDeniedException("Unavailable"));
        access.require(scope, Field.SUMMARY, Action.READ);
        access.require(scope, Field.SUMMARY, Action.EDIT);
        jdbc.sql("""
                insert into product_listing (merchant_id,store_id,workspace,object_id,mapping,sku,variant,market,
                                             shop_id,listing_id,confirmed_by,confirmed_at)
                select merchant_id,store_id,workspace,object_id,mapping,?,?,market,shop_id,listing_id,?,statement_timestamp()
                from product_destination where
                """ + TARGET + " and mapping = ? on conflict do nothing")
                .params(sku.strip(), variant.strip(), actor.subjectId(), m.merchantId(), m.storeId(), m.objectId(), mapping)
                .update();
        var result = authorize(m, mapping, Action.EDIT);
        if (!scope.equals(result.scope()) || !result.listing().sku().equals(sku.strip())
                || !result.listing().variant().equals(variant.strip())) {
            throw new IllegalArgumentException("已有其他商品映射，请核对。");
        }
        return result.listing();
    }

    public List<Proof> proofs(ObjectKey m) {
        readable(m);
        return jdbc.sql("select id, mapping, lot, label from product_proof where " + TARGET + " order by mapping, lot")
                .params(m.merchantId(), m.storeId(), m.objectId()).query(Proof.class).list();
    }

    public Listing require(ObjectKey m, String mapping, Action action) {
        return authorize(m, mapping, action).listing();
    }

    public ObjectKey scope(ObjectKey m, String mapping, Action action) {
        return authorize(m, mapping, action).scope();
    }

    private Entry authorize(ObjectKey m, String mapping, Action action) {
        readable(m);
        if (action != Action.READ) access.require(m, Field.SUMMARY, action);
        var entry = jdbc.sql("select * from product_listing where " + TARGET + " and mapping = ?")
                .params(m.merchantId(), m.storeId(), m.objectId(), mapping)
                .query((rs, n) -> new Entry(
                        new Listing(mapping, rs.getString("sku"), rs.getString("variant"), rs.getString("market")),
                        new ObjectKey(m.merchantId(), rs.getObject("shop_id", UUID.class), Workspace.PRODUCT,
                                rs.getObject("listing_id", UUID.class))))
                .optional().orElseThrow(() -> new AccessDeniedException("Unavailable"));
        access.require(entry.scope(), Field.SUMMARY, action);
        return entry;
    }
}
