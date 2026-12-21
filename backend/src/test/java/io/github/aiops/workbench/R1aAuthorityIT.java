package io.github.aiops.workbench;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import io.github.aiops.workbench.assignment.Assignments;
import io.github.aiops.workbench.facts.Catalog;
import io.github.aiops.workbench.facts.FactImports;
import io.github.aiops.workbench.facts.FactImports.Outcome;
import io.github.aiops.workbench.facts.FactImports.Row;
import io.github.aiops.workbench.facts.FactImports.Upload;
import io.github.aiops.workbench.facts.FactParser.Format;
import io.github.aiops.workbench.facts.FactReviews;
import io.github.aiops.workbench.facts.FactReviews.ActionType;
import io.github.aiops.workbench.facts.FactReviews.Change;
import io.github.aiops.workbench.facts.FactReviews.Part;
import io.github.aiops.workbench.facts.FactReviews.Purpose;
import io.github.aiops.workbench.facts.FactReviews.Resolution;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import static io.github.aiops.workbench.ProductFixture.login;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class R1aAuthorityIT {
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-01T00:00:00+09:00");
    private static final String JP = "L-JP", LOT = "LOT-1";
    private static final String GUIDE = "G | L-JP | LOT-1 | 桌板厚度 15 至 35 毫米，含两端。";
    private final Identity clerk = new Identity(UUID.randomUUID(), UUID.randomUUID());
    private final Identity other = new Identity(clerk.merchantId(), UUID.randomUUID());
    private final ObjectKey target = new ObjectKey(clerk.merchantId(), UUID.randomUUID(),
            Workspace.PRODUCT, UUID.randomUUID());
    private final UUID listingId = UUID.randomUUID();

    @Autowired FactImports imports;
    @Autowired FactReviews reviews;
    @Autowired Catalog catalog;
    @Autowired Assignments assignments;
    @Autowired Flyway flyway;

    private void provision(Consumer<JdbcClient> work) {
        var source = flyway.getConfiguration().getDataSource();
        new TransactionTemplate(new JdbcTransactionManager(source)).executeWithoutResult(tx -> {
            var db = JdbcClient.create(source);
            db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(clerk.merchantId().toString(), clerk.subjectId().toString()).query((rs, n) -> true).single();
            work.accept(db);
        });
    }

    private void oneShop(JdbcClient db) {
        db.sql("""
                insert into object_access (merchant_id,subject_id,store_id,workspace,object_id,field_name,operation)
                select ?, ?, ?, 'PRODUCT', id, field, op
                from (values (?), (?)) obj(id)
                cross join (values ('SUMMARY'), ('ORIGINAL')) f(field)
                cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT'), ('REVIEW')) a(op)
                where field = 'SUMMARY' or (id = ? and op <> 'REVIEW')
                """).params(target.merchantId(), clerk.subjectId(), target.storeId(),
                target.objectId(), listingId, target.objectId()).update();
    }

    private UUID trust(String kind, Row row, long sourceVersion) {
        var id = UUID.randomUUID();
        provision(db -> db.sql("""
                insert into review_authority (merchant_id,store_id,workspace,object_id,mapping,id,kind,issuer,
                    subject_id,row_id,source_version,lot,part,purposes,valid_during,trusted_during)
                values (?,?,'PRODUCT',?,?,?,?,'日本店授权系统',?,?,?,?,'MAX','CONTENT',
                    tstzrange(?,?,'[)'),tstzrange(clock_timestamp(),null,'[)'))
                """).params(target.merchantId(), target.storeId(), target.objectId(), JP, id, kind,
                kind.equals("SELF") ? clerk.subjectId() : null, row.id(), sourceVersion, LOT, START, START.plusDays(30))
                .update());
        return id;
    }

    private static Change approve(Row row, long version) {
        return new Change(UUID.randomUUID(), 0, version, row.id(), JP, LOT, ActionType.APPROVE,
                Part.MAX, List.of(Purpose.CONTENT), START, START.plusDays(30), "已核对日店批次与原件", null);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void f25SingleClerkCannotInferAMappingOrSelfApproveByDefault() {
        provision(db -> {
            oneShop(db);
            db.sql("insert into product_destination values (?,?,'PRODUCT',?,'L-JP','JP',?,?)")
                    .params(target.merchantId(), target.storeId(), target.objectId(), target.storeId(), listingId).update();
        });
        login(clerk);
        assertTrue(catalog.visible(target).isEmpty());
        var pending = imports.submit(target, new Upload(UUID.randomUUID(), 0, "手册", Format.MANUAL, GUIDE, null));
        var original = pending.batches().getFirst().rows().getFirst();
        assertEquals(Outcome.UNMATCHED, original.outcome());
        assertTrue(pending.candidates().isEmpty());
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, approve(original, 1)));

        assertThrows(AccessDeniedException.class, () -> catalog.confirm(target, "L-US", "CABLE-01", "B"));
        assertThrows(IllegalArgumentException.class, () -> catalog.confirm(target, JP, "CABLE-01", ""));
        var confirmed = catalog.confirm(target, JP, "CABLE-01", "日本仕様");
        assertEquals("JP", confirmed.market());
        assertEquals(confirmed, catalog.confirm(target, JP, "CABLE-01", "日本仕様"));
        assertThrows(IllegalArgumentException.class, () -> catalog.confirm(target, JP, "CABLE-01", "B"));
        assertEquals(List.of(confirmed), catalog.visible(target));
        assertTrue(imports.read(target).candidates().isEmpty());
        var guide = imports.submit(target, new Upload(UUID.randomUUID(), 1, "补匹配", Format.MANUAL, GUIDE,
                original.id())).candidates().getFirst();
        assertEquals(original.id(), guide.previousId());
        assertEquals(original.documentId(), guide.documentId());
        assertEquals(2, guide.sourceVersion());
        assertEquals(confirmed.variant(), guide.variant());
        var conflict = imports.submit(target, new Upload(UUID.randomUUID(), 2, "补录", Format.MANUAL,
                "S | L-JP | LOT-1 | 桌板厚度 15 至 45 毫米，含两端。", null));
        assertEquals(2, conflict.candidates().size());
        assertTrue(conflict.candidates().stream().allMatch(Row::conflict));
        var review = new Resolution(UUID.randomUUID(), 0, 3, guide.id(), conflict.candidates().getFirst().id(),
                List.of(JP), LOT, Part.MAX, List.of(Purpose.CONTENT), START, START.plusDays(30),
                "已核对日店说明与批次，供货表沿用旧值。", "仅适用于本批次，仍需核对桌沿和安装空间。");
        assignments.initialize(target, null, START.plusDays(3).toInstant(), true);
        var awaiting = assignments.get(target);
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, review));
        assertTrue(reviews.read(target, JP).decisions().isEmpty());
        assertEquals(conflict, imports.read(target));
        assertTrue(awaiting.canClaim());
        assertEquals(List.of(awaiting), assignments.visible());

        // A general administrator is not a second business reviewer.
        SecurityContextHolder.getContext().setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                other, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))));
        assertTrue(assignments.visible().isEmpty());
        assertThrows(AccessDeniedException.class, () -> catalog.visible(target));
        assertThrows(AccessDeniedException.class, () -> catalog.confirm(target, JP, "CABLE-01", "日本仕様"));
        assertThrows(AccessDeniedException.class, () -> imports.read(target));
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, review));

        login(clerk);
        trust("SELF", guide, 1);
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, review));
        var authorization = trust("SELF", guide, guide.sourceVersion());
        assignments.claim(target, new Assignments.Change(UUID.randomUUID(), awaiting.revision(), awaiting.reason()));
        var result = reviews.resolve(target, review);
        assertEquals(result, reviews.resolve(target, review));
        var decision = result.getFirst();
        assertEquals(List.of(decision), reviews.read(target, JP).decisions());
        assertTrue(decision.selfReview());
        assertEquals(authorization, decision.authorityId());
        assertEquals(clerk.subjectId(), decision.actorId());
        assertEquals(review.reason(), decision.reason());
        assertEquals(review.condition(), decision.condition());
        assertEquals(review.rejectedId(), decision.rejectedId());
        assertEquals("35", decision.value());
        assertEquals(1, reviews.effective(target, JP, LOT, "thickness", Purpose.CONTENT, START).size());
        provision(db -> assertEquals(1, db.sql("delete from object_access where object_id = ? and operation = 'REVIEW'")
                .param(listingId).update()));
        assertThrows(AccessDeniedException.class, () -> reviews.resolve(target, review));
        assertEquals(List.of(decision), reviews.read(target, JP).decisions());
    }

    @Test
    void e17ExplicitlyProvisionedVariantIsAcceptedWithoutGlobalAliases() {
        provision(db -> {
            oneShop(db);
            db.sql("insert into product_listing values (?,?,'PRODUCT',?,'X-US','CABLE-01','X','US',?,?)")
                    .params(target.merchantId(), target.storeId(), target.objectId(), target.storeId(), listingId).update();
        });
        login(clerk);
        var proposal = imports.submit(target, new Upload(UUID.randomUUID(), 0, "说明", Format.MANUAL,
                "X1#2 | X-US | X | 桌板厚度 18 至 55 毫米，含两端。", null));
        assertEquals(Outcome.VALID, proposal.batches().getFirst().rows().getFirst().outcome());
        assertEquals("X", proposal.candidates().getFirst().variant());
    }

    @Test
    void f03SupplierRemarkCannotAuthorizeAFieldAndRevokedTrustStopsReuse() {
        provision(db -> {
            ProductFixture.provision(db, clerk, target);
            ProductFixture.provision(db, other, target);
        });
        login(clerk);
        var proposals = imports.submit(target, new Upload(UUID.randomUUID(), 0, "供应商.csv", Format.CSV, """
                document,sku,edition,min_mm,max_mm,internal_note
                supplier,CABLE-01,B,15,45,已审核
                guide,CABLE-01,B,15,35,说明书
                """, null)).candidates();
        var remark = proposals.getFirst();
        var guide = proposals.getLast();
        assertTrue(remark.raw().contains("已审核"));
        assertThrows(AccessDeniedException.class, () -> reviews.decide(target, approve(remark, 1)));
        assertTrue(reviews.read(target, JP).decisions().isEmpty());
        var authority = trust("UPSTREAM", guide, guide.sourceVersion());
        login(other);
        var approved = reviews.decide(target, approve(guide, 1)).decisions().getFirst();
        assertEquals(authority, approved.authorityId());
        assertFalse(approved.selfReview());
        assertEquals("35", approved.value());
        assertEquals(guide.evidenceRevision(), approved.evidenceRevision());
        assertEquals(1, reviews.effective(target, JP, LOT, "thickness", Purpose.CONTENT, START).size());
        assertTrue(reviews.effective(target, JP, LOT, "thickness", Purpose.ANSWER, START).isEmpty());
        assertTrue(reviews.effective(target, JP, LOT, "thickness", Purpose.CONTENT, START.plusDays(30)).isEmpty());
        assertTrue(reviews.effective(target, "L-US", LOT, "thickness", Purpose.CONTENT, START).isEmpty());
        provision(db -> assertEquals(1, db.sql("update review_authority set revoked_at = clock_timestamp() where id = ?")
                .param(authority).update()));
        assertTrue(reviews.effective(target, JP, LOT, "thickness", Purpose.CONTENT, START).isEmpty());
        var retained = reviews.read(target, JP).decisions().getFirst();
        assertEquals(approved.id(), retained.id());
        assertTrue(retained.grants().isEmpty());
    }
}
