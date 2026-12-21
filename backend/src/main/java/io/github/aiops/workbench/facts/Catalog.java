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

/** A read-only directory. Ownership of a task alone does not authorize the target shop. */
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
