package io.github.aiops.workbench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.generation.AiCapabilityCatalog;
import io.github.aiops.workbench.generation.AiCapabilityCatalog.LifecycleStatus;
import io.github.aiops.workbench.generation.AiRuntimeService;
import io.github.aiops.workbench.generation.AiRuntimeService.ExecutionStatus;
import io.github.aiops.workbench.generation.FixedCapability;
import io.github.aiops.workbench.generation.Generations;
import io.github.aiops.workbench.generation.ModelTier;
import io.github.aiops.workbench.generation.ProviderMode;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class AiRuntimeIT {
    @Autowired AiCapabilityCatalog catalog;
    @Autowired AiRuntimeService runtime;
    @Autowired Revisions revisions;
    @Autowired AccessControl access;
    @Autowired Flyway flyway;
    @Autowired JdbcClient jdbc;
    @Autowired TransactionTemplate transaction;

    private final UUID actor = UUID.randomUUID();
    private final UUID store = UUID.randomUUID();

    private ObjectKey newTarget(Workspace workspace) {
        return new ObjectKey(UUID.randomUUID(), store, workspace, UUID.randomUUID());
    }

    private void login(ObjectKey target) {
        var ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new Identity(target.merchantId(), actor), null, List.of()));
        SecurityContextHolder.setContext(ctx);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void provision(ObjectKey target, Consumer<JdbcClient> op) {
        var ds = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(ds);
        new TransactionTemplate(new JdbcTransactionManager(ds)).executeWithoutResult(tx -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(target.merchantId().toString(), actor.toString())
                    .query((rs, n) -> rs.getString(1)).single();
            op.accept(admin);
        });
    }

    private void grantAllModelAccess(ObjectKey target) {
        provision(target, admin -> admin.sql("""
                insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                select ?, ?, ?, ?, ?, field, op
                from (values ('SUMMARY'), ('ORIGINAL')) as f(field)
                cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT')) as a(op)
                on conflict do nothing
                """).params(target.merchantId(), actor, target.storeId(), target.workspace().name(),
                target.objectId()).update());
    }

    private void prepareWithCitedEvidence(ObjectKey target) {
        grantAllModelAccess(target);
        login(target);
        var fixed = FixedCapability.forWorkspace(target.workspace());
        var source = fixed.source(target);
        revisions.register(source, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
        revisions.cite(target, source, fixed.location(), new Change(UUID.randomUUID(), 1, Reason.REVIEW));
    }

    private void assertBudget(ObjectKey target, int reserved, int spent) {
        transaction.executeWithoutResult(tx -> {
            access.require(target, Field.SUMMARY, Action.READ);
            assertEquals(1, jdbc.sql("select count(*) from generation_budget where reserved = ? and spent = ?")
                    .params(reserved, spent).query(Integer.class).single());
        });
    }

    @Test
    void fullCapabilityLifecycleWithFieldPruningIdempotencyRevocationAndRls() {
        var product = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(product);

        // 1. Register DRAFT capability allowing ONLY Field.SUMMARY.
        var draft = catalog.registerDraft(product, "spec.compliance", "v1", Purpose.SPEC_REVIEW,
                Set.of(Field.SUMMARY), ModelTier.STANDARD, ProviderMode.FIXED_OFFLINE, 5);
        assertEquals(LifecycleStatus.DRAFT, draft.status());

        // Cannot execute or activate before trial.
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Desk Lamp"))));
        assertThrows(Generations.Conflict.class, () -> catalog.activate(product, "spec.compliance", "v1"));

        // 2. Trial passes, strips non-allowed ORIGINAL/ATTACHMENT sections AND sensitive keys, and promotes DRAFT -> TRIALED.
        Map<String, Object> summaryWithSensitive = new LinkedHashMap<>();
        summaryWithSensitive.put("title", "Desk Lamp");
        summaryWithSensitive.put("merchantId", "forged-merchant");
        summaryWithSensitive.put("customerEmail", "buyer@example.com");
        var trialResult = runtime.trial(product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(
                        Field.SUMMARY, summaryWithSensitive,
                        Field.ORIGINAL, Map.of("rawManual", "Secret factory sheet"),
                        Field.ATTACHMENT, Map.of("blob", "binary-ref")));
        assertEquals(ExecutionStatus.SUCCEEDED, trialResult.status());
        assertEquals(2, trialResult.unitsCharged());
        assertTrue(trialResult.outputText().contains("sections=summary"));
        assertTrue(trialResult.prunedFields().contains("original"));
        assertTrue(trialResult.prunedFields().contains("attachment"));
        assertTrue(trialResult.prunedFields().contains("summary.merchantId"));
        assertTrue(trialResult.prunedFields().contains("summary.customerEmail"));
        assertEquals(LifecycleStatus.TRIALED, catalog.get(product, "spec.compliance", "v1").status());
        assertBudget(product, 0, 2);

        // 3. Revoking SUMMARY MODEL_INPUT blocks activation even after trial passed.
        provision(product, admin -> admin.sql(
                "delete from object_access where field_name = 'SUMMARY' and operation = 'MODEL_INPUT'").update());
        assertThrows(AccessDeniedException.class, () -> catalog.activate(product, "spec.compliance", "v1"));

        // Re-grant and activate cleanly.
        grantAllModelAccess(product);
        var active = catalog.activate(product, "spec.compliance", "v1");
        assertEquals(LifecycleStatus.ACTIVE, active.status());
        assertEquals(actor, active.activatedBy());

        // 4. Execute ACTIVE capability with idempotent replay (including different nested map key insertion order).
        var reqId = UUID.randomUUID();
        var nestedA = new LinkedHashMap<String, Object>();
        nestedA.put("b", 2);
        nestedA.put("a", 1);
        var first = runtime.execute(product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", nestedA)));
        assertEquals(ExecutionStatus.SUCCEEDED, first.status());
        assertEquals(2, first.unitsCharged());
        assertBudget(product, 0, 4);

        var nestedB = new LinkedHashMap<String, Object>();
        nestedB.put("a", 1);
        nestedB.put("b", 2);
        var replay = runtime.execute(product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", nestedB)));
        assertEquals(first.auditId(), replay.auditId());
        assertEquals(first.inputDigest(), replay.inputDigest());
        assertBudget(product, 0, 4); // No double charge on replay.

        // Mutating payload for same requestId raises Conflict.
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", Map.of("a", 999)))));

        // 5. Cross-merchant RLS blocks Merchant B from reading/executing Merchant A's capability or audit.
        var otherMerchant = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(otherMerchant);
        assertThrows(AccessDeniedException.class, () -> catalog.get(otherMerchant, "spec.compliance", "v1"));
        assertTrue(catalog.list(otherMerchant).isEmpty());

        // 6. Revoking SUMMARY MODEL_INPUT after activation immediately blocks execution; retire permanently blocks execution.
        login(product);
        provision(product, admin -> admin.sql(
                "delete from object_access where field_name = 'SUMMARY' and operation = 'MODEL_INPUT'").update());
        assertThrows(AccessDeniedException.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Blocked"))));

        grantAllModelAccess(product);
        var retired = catalog.retire(product, "spec.compliance", "v1");
        assertEquals(LifecycleStatus.RETIRED, retired.status());
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Retired"))));

        assertEquals(2, runtime.auditHistory(product).size());
    }

    @Test
    void unconfiguredOpenAiFallsBackCleanlyWithoutBudgetLeakAndZeroBudgetBlocks() {
        var inquiry = newTarget(Workspace.CASE);
        prepareWithCitedEvidence(inquiry);

        catalog.registerDraft(inquiry, "case.reply", "v1", Purpose.CUSTOMER_REPLY,
                Set.of(Field.SUMMARY), ModelTier.FAST, ProviderMode.OPENAI_COMPATIBLE, 3);

        // Unconfigured OpenAI provider degrades to FALLBACK_MANUAL, releases budget, and keeps capability in DRAFT.
        var fallback = runtime.trial(inquiry, UUID.randomUUID(), "case.reply", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("question", "How tall is the stand?")));
        assertEquals(ExecutionStatus.FALLBACK_MANUAL, fallback.status());
        assertNull(fallback.outputText());
        assertNotNull(fallback.fallbackReason());
        assertEquals(0, fallback.unitsCharged());
        assertBudget(inquiry, 0, 0);
        assertEquals(LifecycleStatus.DRAFT, catalog.get(inquiry, "case.reply", "v1").status());

        // Exhausted daily budget returns BUDGET_EXCEEDED without charging units.
        var zeroBudgetCase = newTarget(Workspace.CASE);
        prepareWithCitedEvidence(zeroBudgetCase);
        provision(zeroBudgetCase, admin -> admin.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit)
                values (?, (clock_timestamp() at time zone 'UTC')::date, 0)
                """).param(zeroBudgetCase.merchantId()).update());
        catalog.registerDraft(zeroBudgetCase, "case.reply", "v2", Purpose.CUSTOMER_REPLY,
                Set.of(Field.SUMMARY), ModelTier.FAST, ProviderMode.FIXED_OFFLINE, 3);

        var blocked = runtime.trial(zeroBudgetCase, UUID.randomUUID(), "case.reply", "v2", 2L,
                Map.of(Field.SUMMARY, Map.of("question", "Zero budget check")));
        assertEquals(ExecutionStatus.BUDGET_EXCEEDED, blocked.status());
        assertEquals(0, blocked.unitsCharged());
        assertBudget(zeroBudgetCase, 0, 0);
        assertEquals(LifecycleStatus.DRAFT, catalog.get(zeroBudgetCase, "case.reply", "v2").status());
    }
}
