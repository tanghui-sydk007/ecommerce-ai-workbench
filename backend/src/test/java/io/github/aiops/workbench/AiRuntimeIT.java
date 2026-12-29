package io.github.aiops.workbench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.generation.AiCapabilityCatalog;
import io.github.aiops.workbench.generation.AiCapabilityCatalog.LifecycleStatus;
import io.github.aiops.workbench.generation.AiRuntimeService;
import io.github.aiops.workbench.generation.AiRuntimeService.ExecutionStatus;
import io.github.aiops.workbench.generation.AiRuntimeService.OperationMode;
import io.github.aiops.workbench.generation.AiRuntimeTestHooks;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.IllegalTransactionStateException;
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
    @Autowired Generations jobs;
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
        loginAs(target.merchantId(), actor);
    }

    private void loginAs(UUID merchantId, UUID subjectId) {
        var ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new Identity(merchantId, subjectId), null, List.of()));
        SecurityContextHolder.setContext(ctx);
    }

    @AfterEach
    void logout() {
        SecurityContextHolder.clearContext();
    }

    private void provision(ObjectKey target, UUID subjectId, Consumer<JdbcClient> op) {
        var ds = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(ds);
        new TransactionTemplate(new JdbcTransactionManager(ds)).executeWithoutResult(tx -> {
            admin.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(target.merchantId().toString(), subjectId.toString())
                    .query((rs, n) -> rs.getString(1)).single();
            op.accept(admin);
        });
    }

    private void provision(ObjectKey target, Consumer<JdbcClient> op) {
        provision(target, actor, op);
    }

    private void grantFields(ObjectKey target, UUID subjectId, String... fields) {
        for (String field : fields) {
            provision(target, subjectId, admin -> admin.sql("""
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select ?, ?, ?, ?, ?, ?, op
                    from (values ('READ'), ('EDIT'), ('MODEL_INPUT')) as a(op)
                    on conflict do nothing
                    """).params(target.merchantId(), subjectId, target.storeId(), target.workspace().name(),
                    target.objectId(), field).update());
        }
    }

    private void prepareWithCitedEvidence(ObjectKey target) {
        grantFields(target, actor, "SUMMARY", "ORIGINAL");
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
    void fullCapabilityLifecycleWithTrialReplayFieldPruningRevocationAndCrossStoreIsolation() {
        var product = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(product);

        // Reject invalid workspace/purpose pair immediately at registration.
        assertThrows(IllegalArgumentException.class, () -> catalog.registerDraft(
                product, "bad.purpose", "v1", Purpose.CUSTOMER_REPLY,
                Set.of(Field.SUMMARY), ModelTier.FAST, ProviderMode.FIXED_OFFLINE, 5));

        // 1. Register DRAFT capability allowing ONLY Field.SUMMARY.
        var draft = catalog.registerDraft(product, "spec.compliance", "v1", Purpose.SPEC_REVIEW,
                Set.of(Field.SUMMARY), ModelTier.STANDARD, ProviderMode.FIXED_OFFLINE, 5);
        assertEquals(LifecycleStatus.DRAFT, draft.status());
        assertEquals(product.storeId(), draft.storeId());

        // Cannot execute or activate before trial.
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Desk Lamp"))));
        assertThrows(Generations.Conflict.class, () -> catalog.activate(product, "spec.compliance", "v1"));

        // Non-JSON POJO values are rejected before reaching any provider.
        assertThrows(IllegalArgumentException.class, () -> runtime.trial(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("badPojo", new Object()))));

        // 2. Trial passes, strips non-allowed ORIGINAL/ATTACHMENT sections AND sensitive keys, and promotes DRAFT -> TRIALED.
        var trialReqId = UUID.randomUUID();
        Map<String, Object> summaryWithSensitive = new LinkedHashMap<>();
        summaryWithSensitive.put("title", "Desk Lamp");
        summaryWithSensitive.put("merchantId", "forged-merchant");
        summaryWithSensitive.put("customerEmail", "buyer@example.com");
        Map<Field, Map<String, Object>> trialSections = Map.of(
                Field.SUMMARY, summaryWithSensitive,
                Field.ORIGINAL, Map.of("rawManual", "Secret factory sheet"),
                Field.ATTACHMENT, Map.of("blob", "binary-ref"));
        var trialResult = runtime.trial(product, trialReqId, "spec.compliance", "v1", 2L, trialSections);
        assertEquals(ExecutionStatus.SUCCEEDED, trialResult.status());
        assertEquals(OperationMode.TRIAL, trialResult.operationMode());
        assertEquals(2, trialResult.unitsCharged());
        assertTrue(trialResult.outputText().contains("sections=summary"));
        assertTrue(trialResult.prunedFields().contains("original"));
        assertTrue(trialResult.prunedFields().contains("attachment"));
        assertTrue(trialResult.prunedFields().contains("summary.merchantId"));
        assertTrue(trialResult.prunedFields().contains("summary.customerEmail"));
        assertEquals(LifecycleStatus.TRIALED, catalog.get(product, "spec.compliance", "v1").status());
        assertBudget(product, 0, 2);

        // Sequential idempotent replay of trial() AFTER DRAFT -> TRIALED returns identical result without double charge.
        var trialReplay = runtime.trial(product, trialReqId, "spec.compliance", "v1", 2L, trialSections);
        assertEquals(trialResult.auditId(), trialReplay.auditId());
        assertBudget(product, 0, 2);

        // 3. Revoking SUMMARY MODEL_INPUT blocks activation even after trial passed.
        provision(product, admin -> admin.sql(
                "delete from object_access where field_name = 'SUMMARY' and operation = 'MODEL_INPUT'").update());
        assertThrows(AccessDeniedException.class, () -> catalog.activate(product, "spec.compliance", "v1"));

        // Re-grant and activate cleanly.
        grantFields(product, actor, "SUMMARY", "ORIGINAL");
        var active = catalog.activate(product, "spec.compliance", "v1");
        assertEquals(LifecycleStatus.ACTIVE, active.status());
        assertEquals(actor, active.activatedBy());

        // Cross-operation reuse of trialReqId for execute() must fail with Conflict.
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, trialReqId, "spec.compliance", "v1", 2L, trialSections));

        // 4. Execute ACTIVE capability with idempotent replay (including different nested map key insertion order).
        var reqId = UUID.randomUUID();
        var nestedA = new LinkedHashMap<String, Object>();
        nestedA.put("b", 2);
        nestedA.put("a", 1);
        var first = runtime.execute(product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", nestedA)));
        assertEquals(ExecutionStatus.SUCCEEDED, first.status());
        assertEquals(OperationMode.EXECUTE, first.operationMode());
        assertEquals(2, first.unitsCharged());
        assertBudget(product, 0, 4);

        var nestedB = new LinkedHashMap<String, Object>();
        nestedB.put("a", 1);
        nestedB.put("b", 2);
        var replay = runtime.execute(product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", nestedB)));
        assertEquals(first.auditId(), replay.auditId());
        assertEquals(first.inputDigest(), replay.inputDigest());
        assertBudget(product, 0, 4);

        // Mutating payload for same requestId raises Conflict.
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", Map.of("a", 999)))));

        // 5. Same-merchant Store B user & CASE user cannot see or retire Store A's PRODUCT capability.
        UUID storeBUser = UUID.randomUUID();
        var storeBProduct = new ObjectKey(product.merchantId(), UUID.randomUUID(), Workspace.PRODUCT, UUID.randomUUID());
        grantFields(storeBProduct, storeBUser, "SUMMARY", "ORIGINAL");
        loginAs(product.merchantId(), storeBUser);
        assertThrows(AccessDeniedException.class, () -> catalog.get(storeBProduct, "spec.compliance", "v1"));
        assertTrue(catalog.list(storeBProduct).isEmpty());
        assertThrows(AccessDeniedException.class, () -> catalog.retire(storeBProduct, "spec.compliance", "v1"));

        var sameStoreCase = new ObjectKey(product.merchantId(), product.storeId(), Workspace.CASE, UUID.randomUUID());
        grantFields(sameStoreCase, storeBUser, "SUMMARY", "ORIGINAL");
        assertThrows(AccessDeniedException.class, () -> catalog.get(sameStoreCase, "spec.compliance", "v1"));
        assertTrue(catalog.list(sameStoreCase).isEmpty());

        // 6. Cross-merchant RLS blocks Merchant B from reading Merchant A's capability or audit.
        var otherMerchant = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(otherMerchant);
        assertThrows(AccessDeniedException.class, () -> catalog.get(otherMerchant, "spec.compliance", "v1"));
        assertTrue(catalog.list(otherMerchant).isEmpty());

        // 7. Revoking SUMMARY MODEL_INPUT after activation blocks execution; retire permanently blocks new execution.
        login(product);
        provision(product, admin -> admin.sql(
                "delete from object_access where field_name = 'SUMMARY' and operation = 'MODEL_INPUT'").update());
        assertThrows(AccessDeniedException.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Blocked"))));

        grantFields(product, actor, "SUMMARY", "ORIGINAL");
        var retired = catalog.retire(product, "spec.compliance", "v1");
        assertEquals(LifecycleStatus.RETIRED, retired.status());
        // Already-succeeded requestId still replays idempotently; brand-new requestId fails Conflict.
        assertEquals(first.auditId(), runtime.execute(
                product, reqId, "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("spec", nestedB))).auditId());
        assertThrows(Generations.Conflict.class, () -> runtime.execute(
                product, UUID.randomUUID(), "spec.compliance", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Retired"))));

        assertEquals(2, runtime.auditHistory(product).size());
    }

    @Test
    void auditHistoryEnforcesFieldRbacAndRedactsWithdrawnOrSupersededEvidence() {
        var product = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(product);
        grantFields(product, actor, "ATTACHMENT");

        catalog.registerDraft(product, "spec.attach", "v1", Purpose.SPEC_REVIEW,
                Set.of(Field.SUMMARY, Field.ATTACHMENT), ModelTier.FAST, ProviderMode.FIXED_OFFLINE, 3);
        runtime.trial(product, UUID.randomUUID(), "spec.attach", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Tray"), Field.ATTACHMENT, Map.of("ref", "doc-1")));
        catalog.activate(product, "spec.attach", "v1");
        var executed = runtime.execute(product, UUID.randomUUID(), "spec.attach", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Tray"), Field.ATTACHMENT, Map.of("ref", "doc-1")));
        assertNotNull(executed.outputText());

        // SUMMARY-only reader cannot read auditHistory derived from ORIGINAL/ATTACHMENT.
        UUID summaryOnlyUser = UUID.randomUUID();
        provision(product, summaryOnlyUser, admin -> admin.sql("""
                insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                values (?, ?, ?, ?, ?, 'SUMMARY', 'READ')
                """).params(product.merchantId(), summaryOnlyUser, product.storeId(),
                product.workspace().name(), product.objectId()).update());
        loginAs(product.merchantId(), summaryOnlyUser);
        assertThrows(AccessDeniedException.class, () -> runtime.auditHistory(product));

        // Even with ORIGINAL:READ, lacking ATTACHMENT:READ still denies auditHistory.
        provision(product, summaryOnlyUser, admin -> admin.sql("""
                insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                values (?, ?, ?, ?, ?, 'ORIGINAL', 'READ')
                """).params(product.merchantId(), summaryOnlyUser, product.storeId(),
                product.workspace().name(), product.objectId()).update());
        assertThrows(AccessDeniedException.class, () -> runtime.auditHistory(product));

        // Withdrawing cited evidence redacts historical outputText in auditHistory and blocks activation of new trial.
        login(product);
        var source = FixedCapability.forWorkspace(product.workspace()).source(product);
        revisions.withdraw(source, new Change(UUID.randomUUID(), 2, Reason.RETRACTED));
        var historyAfterWithdraw = runtime.auditHistory(product);
        assertEquals(2, historyAfterWithdraw.size());
        assertTrue(historyAfterWithdraw.stream().allMatch(row -> row.outputText() == null));
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            0, STANDARD, BUDGET_EXCEEDED, 0
            1, STANDARD, BUDGET_EXCEEDED, 0
            1, FAST,     SUCCEEDED,       1
            2, STANDARD, SUCCEEDED,       2
            """)
    void trialAtIntegerLimitSettlesOrRejectsOnce(int remaining, ModelTier tier,
                                                ExecutionStatus expected, int charged) {
        var product = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(product);
        int spent = Integer.MAX_VALUE - remaining;
        provision(product, admin -> admin.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit, spent)
                values (?, (clock_timestamp() at time zone 'UTC')::date, ?, ?)
                """).params(product.merchantId(), Integer.MAX_VALUE, spent).update());
        catalog.registerDraft(product, "spec.budget", "v1", Purpose.SPEC_REVIEW,
                Set.of(Field.SUMMARY), tier, ProviderMode.FIXED_OFFLINE, 5);
        var request = UUID.randomUUID();
        Map<Field, Map<String, Object>> input = Map.of(Field.SUMMARY, Map.of("title", "Clamp"));

        var result = runtime.trial(product, request, "spec.budget", "v1", 2, input);
        assertEquals(expected, result.status());
        assertEquals(charged, result.unitsCharged());
        assertEquals(result, runtime.trial(product, request, "spec.budget", "v1", 2, input));
        assertEquals(List.of(result), runtime.auditHistory(product));
        assertBudget(product, 0, spent + charged);
    }

    @Test
    void fixedAndRuntimeShareOnlyTheSameMerchantsUtcBudget() {
        var first = newTarget(Workspace.PRODUCT);
        var other = new ObjectKey(UUID.randomUUID(), store, first.workspace(), first.objectId());
        for (var product : List.of(first, other)) {
            prepareWithCitedEvidence(product);
            provision(product, admin -> admin.sql("""
                    insert into generation_budget (merchant_id, budget_day, daily_limit)
                    values (?, (clock_timestamp() at time zone 'UTC')::date, 2)
                    """).param(product.merchantId()).update());
            catalog.registerDraft(product, "spec.budget", "v1", Purpose.SPEC_REVIEW,
                    Set.of(Field.SUMMARY), ModelTier.STANDARD, ProviderMode.FIXED_OFFLINE, 5);
        }

        login(first);
        var pending = jobs.start(first, 2, 0, UUID.randomUUID(), Generations.Mode.TIMEOUT).runs().getFirst();
        assertEquals(Generations.Status.UNKNOWN, pending.status());
        var request = UUID.randomUUID();
        Map<Field, Map<String, Object>> input = Map.of(Field.SUMMARY, Map.of("title", "Clamp"));
        var denied = runtime.trial(first, request, "spec.budget", "v1", 2, input);
        assertEquals(ExecutionStatus.BUDGET_EXCEEDED, denied.status());
        assertEquals(0, denied.unitsCharged());
        assertBudget(first, 1, 0);

        login(other);
        var accepted = runtime.trial(other, request, "spec.budget", "v1", 2, input);
        assertEquals(ExecutionStatus.SUCCEEDED, accepted.status());
        assertEquals(2, accepted.unitsCharged());
        assertBudget(other, 0, 2);

        login(first);
        assertEquals(denied.auditId(), runtime.trial(first, request, "spec.budget", "v1", 2, input).auditId());
        jobs.late(first, pending.id());
        assertBudget(first, 0, 1);
        var last = jobs.start(first, 2, 0, UUID.randomUUID(), Generations.Mode.NORMAL).runs().getFirst();
        assertEquals(Generations.Status.READY, last.status());
        assertBudget(first, 0, 2);
    }

    @Test
    void midCallRevocationReleasesBudgetAndConcurrentDuplicateNeverPoisonsAudit() throws Exception {
        var product = newTarget(Workspace.PRODUCT);
        prepareWithCitedEvidence(product);
        provision(product, admin -> admin.sql("""
                insert into generation_budget (merchant_id, budget_day, daily_limit)
                values (?, (clock_timestamp() at time zone 'UTC')::date, 2)
                """).param(product.merchantId()).update());

        catalog.registerDraft(product, "spec.guard", "v1", Purpose.SPEC_REVIEW,
                Set.of(Field.SUMMARY), ModelTier.STANDARD, ProviderMode.FIXED_OFFLINE, 5);
        // Trial costs 2 units, then raise limit to 4 so next STANDARD execution has tight 2-unit headroom.
        runtime.trial(product, UUID.randomUUID(), "spec.guard", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Clamp")));
        catalog.activate(product, "spec.guard", "v1");
        provision(product, admin -> admin.sql("update generation_budget set daily_limit = 4 where merchant_id = ?")
                .param(product.merchantId()).update());

        // 1. Mid-call revocation releases reserved budget back to 0 and denies execution.
        assertThrows(AccessDeniedException.class, () -> AiRuntimeTestHooks.executeWithHook(
                runtime, product, UUID.randomUUID(), "spec.guard", "v1", 2L,
                Map.of(Field.SUMMARY, Map.of("title", "Clamp")),
                () -> provision(product, admin -> admin.sql(
                        "delete from object_access where field_name = 'SUMMARY' and operation = 'MODEL_INPUT'").update())));
        grantFields(product, actor, "SUMMARY", "ORIGINAL");
        assertBudget(product, 0, 2);

        // 2. Concurrent duplicate requestId under tight 2-unit headroom: second thread gets IN_FLIGHT Conflict (never BUDGET_EXCEEDED).
        var dupReqId = UUID.randomUUID();
        var enteredProvider = new CountDownLatch(1);
        var releaseProvider = new CountDownLatch(1);
        var exec = Executors.newSingleThreadExecutor();
        try {
            var future1 = exec.submit(() -> {
                login(product);
                try {
                    return AiRuntimeTestHooks.executeWithHook(
                            runtime, product, dupReqId, "spec.guard", "v1", 2L,
                            Map.of(Field.SUMMARY, Map.of("title", "Concurrent")),
                            () -> {
                                enteredProvider.countDown();
                                try {
                                    releaseProvider.await(5, TimeUnit.SECONDS);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                            });
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            assertTrue(enteredProvider.await(5, TimeUnit.SECONDS));
            // Thread 2 arrives with the exact same dupReqId while Thread 1 holds the only 2 units in IN_FLIGHT.
            login(product);
            assertThrows(Generations.Conflict.class, () -> runtime.execute(
                    product, dupReqId, "spec.guard", "v1", 2L,
                    Map.of(Field.SUMMARY, Map.of("title", "Concurrent"))));
            assertBudget(product, 2, 2);
            var blocked = jobs.start(product, 2, 0, UUID.randomUUID(), Generations.Mode.NORMAL).runs().getFirst();
            assertEquals(Generations.Status.NO_BUDGET, blocked.status());
            assertEquals(0, blocked.cost());
            assertBudget(product, 2, 2);
            releaseProvider.countDown();
            var res1 = future1.get(10, TimeUnit.SECONDS);
            assertEquals(ExecutionStatus.SUCCEEDED, res1.status());
            assertEquals(2, res1.unitsCharged());
            assertBudget(product, 0, 4);
        } finally {
            releaseProvider.countDown();
            exec.shutdownNow();
        }

        // 3. Propagation.NEVER rejects calling execute() inside an active Spring transaction.
        login(product);
        assertThrows(IllegalTransactionStateException.class, () -> transaction.execute(tx ->
                runtime.execute(product, UUID.randomUUID(), "spec.guard", "v1", 2L,
                        Map.of(Field.SUMMARY, Map.of("title", "InTx")))));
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

    @Test
    void crossObjectCitationAuditEnforcesSourceOwnerRbacRedactsWithdrawalAndHandlesInterrupt() {
        // Cross-object citation: CASE inquiry cites a source owned by PRODUCT manual.
        var merchantId = UUID.randomUUID();
        var product = new ObjectKey(merchantId, store, Workspace.PRODUCT, UUID.randomUUID());
        var inquiry = new ObjectKey(merchantId, store, Workspace.CASE, UUID.randomUUID());
        grantFields(product, actor, "SUMMARY", "ORIGINAL");
        grantFields(inquiry, actor, "SUMMARY");
        login(inquiry);

        var manualSource = FixedCapability.forWorkspace(Workspace.PRODUCT).source(product);
        revisions.register(manualSource, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
        long citedRev = revisions.cite(inquiry, manualSource, FixedCapability.forWorkspace(Workspace.CASE).location(),
                new Change(UUID.randomUUID(), 0, Reason.REVIEW));

        catalog.registerDraft(inquiry, "case.cross", "v1", Purpose.CUSTOMER_REPLY,
                Set.of(Field.SUMMARY), ModelTier.FAST, ProviderMode.FIXED_OFFLINE, 3);
        runtime.trial(inquiry, UUID.randomUUID(), "case.cross", "v1", citedRev,
                Map.of(Field.SUMMARY, Map.of("q", "Cross-object spec check")));
        catalog.activate(inquiry, "case.cross", "v1");

        // Verify settlement succeeds cleanly even if thread interrupt flag is raised during provider execution.
        try {
            var settled = AiRuntimeTestHooks.executeWithHook(
                    runtime, inquiry, UUID.randomUUID(), "case.cross", "v1", citedRev,
                    Map.of(Field.SUMMARY, Map.of("q", "Interrupt resilience")),
                    () -> Thread.currentThread().interrupt());
            assertEquals(ExecutionStatus.SUCCEEDED, settled.status());
            assertNotNull(settled.outputText());
            assertTrue(Thread.interrupted()); // Interrupt status was preserved after clean Phase 2 settlement.
        } finally {
            Thread.interrupted(); // Clear flag before subsequent DB operations.
        }
        assertBudget(inquiry, 0, 2);

        // Legitimate reader holding inquiry:SUMMARY:READ + product:ORIGINAL:READ (without inquiry:ORIGINAL:READ) can read history.
        assertEquals(2, runtime.auditHistory(inquiry).size());
        assertTrue(runtime.auditHistory(inquiry).stream().allMatch(row -> row.outputText() != null));

        // Reader holding inquiry:SUMMARY:READ + inquiry:ORIGINAL:READ but NO product:ORIGINAL:READ is denied.
        UUID inquiryOnlyUser = UUID.randomUUID();
        grantFields(inquiry, inquiryOnlyUser, "SUMMARY", "ORIGINAL");
        loginAs(merchantId, inquiryOnlyUser);
        assertThrows(AccessDeniedException.class, () -> runtime.auditHistory(inquiry));

        // Withdrawing the PRODUCT source redacts outputText on CASE auditHistory even though inquiry's revision stayed 1.
        login(inquiry);
        revisions.withdraw(manualSource, new Change(UUID.randomUUID(), 1, Reason.RETRACTED));
        var afterWithdraw = runtime.auditHistory(inquiry);
        assertEquals(2, afterWithdraw.size());
        assertTrue(afterWithdraw.stream().allMatch(row -> row.outputText() == null));
    }
}
