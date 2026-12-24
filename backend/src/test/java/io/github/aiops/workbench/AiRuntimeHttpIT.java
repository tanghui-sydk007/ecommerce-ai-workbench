package io.github.aiops.workbench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Anchor;
import io.github.aiops.workbench.evidence.Revisions.Change;
import io.github.aiops.workbench.evidence.Revisions.DataClass;
import io.github.aiops.workbench.evidence.Revisions.Location;
import io.github.aiops.workbench.evidence.Revisions.Reason;
import io.github.aiops.workbench.evidence.Revisions.Source;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import io.github.aiops.workbench.security.AuthService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "workbench.auth.mode=local"
})
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class AiRuntimeHttpIT {
    @LocalServerPort int port;
    @Autowired Flyway flyway;
    @Autowired Revisions revisions;
    @Autowired ObjectMapper json;

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    private void provision(java.util.function.Consumer<JdbcClient> action) {
        var ds = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(ds);
        new TransactionTemplate(new JdbcTransactionManager(ds)).executeWithoutResult(status -> action.accept(admin));
    }

    private void seedAccount(UUID merchant, UUID subject, String username, String password) {
        String hash = AuthService.hashPassword(password);
        provision(db -> db.sql("""
                insert into auth_account (merchant_id, subject_id, username, display_name, password_hash, status)
                values (?, ?, ?, ?, ?, 'ACTIVE')
                """).params(merchant, subject, username, username, hash).update());
    }

    private void grantAllProductFields(ObjectKey target, UUID subject) {
        provision(db -> {
            db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(target.merchantId().toString(), subject.toString()).query((rs, n) -> rs.getString(1)).single();
            db.sql("""
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select ?, ?, ?, ?, ?, f.field, a.op
                    from (values ('SUMMARY'), ('ORIGINAL')) as f(field)
                    cross join (values ('READ'), ('EDIT'), ('MODEL_INPUT')) as a(op)
                    on conflict do nothing
                    """).params(target.merchantId(), subject, target.storeId(), target.workspace().name(),
                    target.objectId()).update();
        });
    }

    private HttpResponse<String> call(String method, String path, String bearer, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10));
        if (bearer != null) builder.header("Authorization", "Bearer " + bearer);
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private String login(UUID merchant, String username, String password) throws Exception {
        var res = call("POST", "/api/v1/auth/login", null, Map.of(
                "merchantId", merchant, "username", username, "password", password));
        assertEquals(200, res.statusCode(), res.body());
        return json.readTree(res.body()).get("accessToken").asString();
    }

    @Test
    void fullAiCapabilityLifecycleExecutionAuditReplayAndCrossStoreIsolationOverHttp() throws Exception {
        UUID merchantA = UUID.randomUUID();
        UUID storeA = UUID.randomUUID();
        UUID storeB = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        var targetA = new ObjectKey(merchantA, storeA, Workspace.PRODUCT, productId);
        var targetB = new ObjectKey(merchantA, storeB, Workspace.PRODUCT, productId);

        seedAccount(merchantA, userA, "ops-a", "Str0ngPass!2026");
        seedAccount(merchantA, userB, "ops-b", "Str0ngPass!2026");
        grantAllProductFields(targetA, userA);
        grantAllProductFields(targetB, userB);

        // Register & cite active evidence revision 2 on targetA so trial/activate/execute succeed.
        var ctx = SecurityContextHolder.createEmptyContext();
        ctx.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(
                new Identity(merchantA, userA), null, List.of()));
        SecurityContextHolder.setContext(ctx);
        var source = new Source(targetA, UUID.randomUUID(), 1, DataClass.SANDBOX);
        long regRev = revisions.register(source, new Change(UUID.randomUUID(), 0, Reason.RECEIVED));
        long citeRev = revisions.cite(targetA, source, new Location(Anchor.PAGE, 1),
                new Change(UUID.randomUUID(), regRev, Reason.REVIEW));
        SecurityContextHolder.clearContext();

        String queryA = "/api/v1/ai/capabilities?storeId=" + storeA + "&workspace=PRODUCT&objectId=" + productId;
        // 1. Unauthenticated / invalid bearer rejected with 401.
        assertEquals(401, call("GET", queryA, null, null).statusCode());
        assertEquals(401, call("GET", queryA, "wb_invalid", null).statusCode());

        String tokenA = login(merchantA, "ops-a", "Str0ngPass!2026");
        String tokenB = login(merchantA, "ops-b", "Str0ngPass!2026");

        // 2. Register DRAFT capability, verify duplicate returns 409 and invalid payload returns 400.
        var draftReq = Map.of(
                "storeId", storeA,
                "workspace", "PRODUCT",
                "objectId", productId,
                "code", "spec.extract",
                "version", "v1",
                "purpose", "SPEC_REVIEW",
                "allowedFields", List.of("SUMMARY"),
                "tier", "FAST",
                "providerMode", "FIXED_OFFLINE",
                "maxUnits", 5);
        var created = call("POST", "/api/v1/ai/capabilities", tokenA, draftReq);
        assertEquals(200, created.statusCode(), created.body());
        assertEquals("DRAFT", json.readTree(created.body()).get("status").asString());
        assertEquals(409, call("POST", "/api/v1/ai/capabilities", tokenA, draftReq).statusCode());
        assertEquals(400, call("POST", "/api/v1/ai/capabilities", tokenA, Map.of("storeId", storeA)).statusCode());

        // 3. Trial DRAFT -> TRIALED (verifying PII key stripped from input and recorded in prunedFields).
        var trialRes = call("POST", "/api/v1/ai/capabilities/spec.extract/v1/trial", tokenA, Map.of(
                "storeId", storeA,
                "workspace", "PRODUCT",
                "objectId", productId,
                "requestId", UUID.randomUUID(),
                "evidenceRevision", citeRev,
                "sections", Map.of("SUMMARY", Map.of("title", "Cable Tray B2", "customerEmail", "pii@example.com"))));
        assertEquals(200, trialRes.statusCode(), trialRes.body());
        var trialJson = json.readTree(trialRes.body());
        assertEquals("SUCCEEDED", trialJson.get("status").asString());
        assertTrue(trialRes.body().contains("summary.customerEmail"));

        // 4. Activate TRIALED -> ACTIVE, then execute + idempotent replay on same requestId.
        var activated = call("POST", "/api/v1/ai/capabilities/spec.extract/v1/activate", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", productId));
        assertEquals(200, activated.statusCode(), activated.body());
        assertEquals("ACTIVE", json.readTree(activated.body()).get("status").asString());

        UUID execReqId = UUID.randomUUID();
        var execBody = Map.of(
                "storeId", storeA,
                "workspace", "PRODUCT",
                "objectId", productId,
                "requestId", execReqId,
                "evidenceRevision", citeRev,
                "sections", Map.of("SUMMARY", Map.of("title", "Cable Tray B2", "thickness", "15-32 mm")));
        var exec1 = call("POST", "/api/v1/ai/capabilities/spec.extract/v1/execute", tokenA, execBody);
        assertEquals(200, exec1.statusCode(), exec1.body());
        var exec2 = call("POST", "/api/v1/ai/capabilities/spec.extract/v1/execute", tokenA, execBody);
        assertEquals(200, exec2.statusCode(), exec2.body());
        assertEquals(json.readTree(exec1.body()).get("auditId").asString(),
                json.readTree(exec2.body()).get("auditId").asString());

        // 5. Audit history returns TRIAL + EXECUTE entries (2 total, replay not duplicated).
        var auditRes = call("GET", "/api/v1/ai/audit?storeId=" + storeA + "&workspace=PRODUCT&objectId=" + productId,
                tokenA, null);
        assertEquals(200, auditRes.statusCode(), auditRes.body());
        assertEquals(2, json.readTree(auditRes.body()).size());

        // 6. Store B user cannot read Store A capabilities/audit (403) and sees empty list on Store B.
        assertEquals(403, call("GET", queryA, tokenB, null).statusCode());
        assertEquals(403, call("GET", "/api/v1/ai/audit?storeId=" + storeA + "&workspace=PRODUCT&objectId=" + productId,
                tokenB, null).statusCode());
        var listB = call("GET", "/api/v1/ai/capabilities?storeId=" + storeB + "&workspace=PRODUCT&objectId=" + productId,
                tokenB, null);
        assertEquals(200, listB.statusCode());
        assertEquals(0, json.readTree(listB.body()).size());

        // 7. Retire ACTIVE -> RETIRED; subsequent execution returns 409 conflict.
        var retired = call("POST", "/api/v1/ai/capabilities/spec.extract/v1/retire", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", productId));
        assertEquals(200, retired.statusCode(), retired.body());
        assertEquals("RETIRED", json.readTree(retired.body()).get("status").asString());
        assertEquals(409, call("POST", "/api/v1/ai/capabilities/spec.extract/v1/execute", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", productId,
                "requestId", UUID.randomUUID(), "evidenceRevision", citeRev,
                "sections", Map.of("SUMMARY", Map.of("title", "After retire")))).statusCode());
    }
}
