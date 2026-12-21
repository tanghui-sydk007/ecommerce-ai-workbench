package io.github.aiops.workbench;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

/** Provision a random material record in an isolated test, using the migration role's transaction. */
public final class ProductFixture {
    private ProductFixture() {}

    public static void login(Identity actor) {
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(actor, null, List.of()));
        SecurityContextHolder.setContext(context);
    }

    public static void provision(JdbcClient admin, Identity actor, ObjectKey m) {
        admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                .params(actor.merchantId().toString(), actor.subjectId().toString()).query((rs, n) -> true).single();
        grants(admin, actor, m.storeId(), m.objectId(), true);
        for (var code : List.of("L-US", "L-JP", "L-BOX", "H-A")) {
            var shop = code.equals("L-JP") ? id(m, "jp") : m.storeId();
            var listing = id(m, code);
            grants(admin, actor, shop, listing, false);
            boolean box = code.equals("L-BOX"), history = code.equals("H-A");
            int created = admin.sql("""
                    insert into product_listing values (?, ?, 'PRODUCT', ?, ?, ?, ?, ?, ?, ?)
                    on conflict do nothing
                    """).params(m.merchantId(), m.storeId(), m.objectId(), code, box ? "REFILL-01" : "CABLE-01",
                    box ? "盒装" : history ? "A" : "B", history ? "HISTORY" : code.equals("L-JP") ? "JP" : "US",
                    shop, listing).update();
            if (created == 0 || history) continue;
            for (var lot : box ? List.of("旧包装", "新包装") : List.of("LOT-1", "LOT-2")) {
                admin.sql("""
                        insert into product_proof (merchant_id,store_id,workspace,object_id,mapping,lot,label)
                        values (?, ?, 'PRODUCT', ?, ?, ?, ?)
                        """).params(m.merchantId(), m.storeId(), m.objectId(), code, lot, "实物标签 · " + lot).update();
            }
        }
    }

    private static UUID id(ObjectKey record, String name) {
        return UUID.nameUUIDFromBytes((record + "/" + name).getBytes(StandardCharsets.UTF_8));
    }

    private static void grants(JdbcClient admin, Identity user, UUID store, UUID object, boolean materials) {
        admin.sql("""
                insert into object_access
                    (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                select ?, ?, ?, 'PRODUCT', ?, field, op
                from (values ('SUMMARY'), ('ORIGINAL')) f(field)
                cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT'), ('REVIEW'), ('EXPORT')) a(op)
                where field = 'SUMMARY' or (? and op not in ('REVIEW','EXPORT'))
                on conflict do nothing
                """).params(user.merchantId(), user.subjectId(), store, object, materials).update();
    }
}
