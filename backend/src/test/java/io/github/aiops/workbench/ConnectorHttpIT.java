package io.github.aiops.workbench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.connector.ConnectorIngestService;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import io.github.aiops.workbench.security.AuthService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "workbench.auth.mode=local"
})
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class ConnectorHttpIT {
    @LocalServerPort int port;
    @Autowired Flyway flyway;
    @Autowired ObjectMapper json;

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

    private void grantManage(ObjectKey target, UUID subject) {
        provision(db -> {
            db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(target.merchantId().toString(), subject.toString()).query((rs, n) -> rs.getString(1)).single();
            db.sql("""
                    insert into object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
                    select ?, ?, ?, ?, ?, f.field, a.op
                    from (values ('SUMMARY'), ('ORIGINAL')) as f(field)
                    cross join (values ('READ'), ('EDIT')) as a(op)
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
        return json.readTree(res.body()).required("accessToken").asString();
    }

    private static Map<String, Object> lotEnvelope(String connId, String eventId, String rev, String dataClass, String lotRef) {
        var env = new LinkedHashMap<String, Object>();
        env.put("contractVersion", "1.0");
        env.put("recordType", "catalog.lot");
        env.put("sourceSystem", "odoo-sandbox");
        env.put("connectionId", connId);
        env.put("sourceEventId", eventId);
        env.put("sourceRevision", rev);
        env.put("observedAt", "2026-12-12T09:00:00+09:00");
        env.put("receivedAt", "2026-12-12T09:01:00+09:00");
        env.put("dataClass", dataClass);
        env.put("locator", "odoo://stock.lot/" + eventId);
        env.put("payload", Map.of(
                "variantRef", "B",
                "lotRef", lotRef,
                "specDigest", "sha256:" + lotRef,
                "effectiveFrom", "2026-12-12T00:00:00Z",
                "sourceDocumentRef", "manual-" + lotRef));
        return env;
    }

    @Test
    void fullConnectorHttpLifecycleRawBatchTopLevelRejectionRevocationAndActionReconciliation() throws Exception {
        UUID merchantA = UUID.randomUUID();
        UUID storeA = UUID.randomUUID();
        UUID storeB = UUID.randomUUID();
        UUID userA = UUID.randomUUID();
        UUID userB = UUID.randomUUID();
        UUID objA = UUID.randomUUID();
        var scopeA = new ObjectKey(merchantA, storeA, Workspace.PRODUCT, objA);
        var scopeB = new ObjectKey(merchantA, storeB, Workspace.PRODUCT, objA);

        seedAccount(merchantA, userA, "conn-a", "Str0ngPass!2026");
        seedAccount(merchantA, userB, "conn-b", "Str0ngPass!2026");
        grantManage(scopeA, userA);
        grantManage(scopeB, userB);

        String connListA = "/api/v1/connectors/connections?storeId=" + storeA + "&workspace=PRODUCT&objectId=" + objA;
        assertEquals(401, call("GET", connListA, null, null).statusCode());

        String tokenA = login(merchantA, "conn-a", "Str0ngPass!2026");
        String tokenB = login(merchantA, "conn-b", "Str0ngPass!2026");

        // 1. Register ACTIVE connection; duplicate returns 409.
        var regBody = Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "connectionId", "conn-odoo-http-01", "sourceSystem", "odoo-sandbox", "adapterKind", "ODOO_SANDBOX");
        var reg = call("POST", "/api/v1/connectors/connections", tokenA, regBody);
        assertEquals(200, reg.statusCode(), reg.body());
        assertEquals("ACTIVE", json.readTree(reg.body()).required("status").asString());
        assertEquals(409, call("POST", "/api/v1/connectors/connections", tokenA, regBody).statusCode());

        // 2. Batch ingest: 1 ACCEPTED (SANDBOX), 1 DEDUPLICATED, 1 CONFLICTED (disguised as LIVE),
        //    1 REJECTED (forged top-level merchantId must NOT be silently stripped by Jackson!).
        var validLot = lotEnvelope("conn-odoo-http-01", "stock.lot:101", "1", "SANDBOX", "B2");
        var dupLot = lotEnvelope("conn-odoo-http-01", "stock.lot:101", "1", "SANDBOX", "B2");
        var conflictLot = lotEnvelope("conn-odoo-http-01", "stock.lot:101", "1", "LIVE", "B2");
        var forgedTopMerchant = lotEnvelope("conn-odoo-http-01", "stock.lot:102", "1", "SANDBOX", "B3");
        forgedTopMerchant.put("merchantId", UUID.randomUUID().toString());

        var ingest = call("POST", "/api/v1/connectors/ingest", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "envelopes", List.of(validLot, dupLot, conflictLot, forgedTopMerchant)));
        assertEquals(200, ingest.statusCode(), ingest.body());
        var report = json.readTree(ingest.body());
        assertEquals(1, report.required("accepted").asInt());
        assertEquals(1, report.required("deduplicated").asInt());
        assertEquals(1, report.required("conflicted").asInt());
        assertEquals(1, report.required("rejected").asInt());
        assertTrue(ingest.body().contains("FORBIDDEN_TENANT_OVERRIDE"));

        // 3. List envelopes and conflicts for Store A; Store B gets 403 on Store A scope and sees empty on Store B.
        var envRes = call("GET", "/api/v1/connectors/envelopes?storeId=" + storeA
                + "&workspace=PRODUCT&objectId=" + objA + "&connectionId=conn-odoo-http-01", tokenA, null);
        assertEquals(200, envRes.statusCode(), envRes.body());
        assertEquals(1, json.readTree(envRes.body()).size());
        assertEquals("SANDBOX", json.readTree(envRes.body()).get(0).required("dataClass").asString());

        var confRes = call("GET", "/api/v1/connectors/conflicts?storeId=" + storeA
                + "&workspace=PRODUCT&objectId=" + objA + "&connectionId=conn-odoo-http-01", tokenA, null);
        assertEquals(200, confRes.statusCode(), confRes.body());
        assertEquals(1, json.readTree(confRes.body()).size());

        // 3b. NUL byte in connectionId must not trigger PostgreSQL 22021 HTTP 500 or abort sibling batch items.
        var nulCidLot = lotEnvelope("conn-odoo-http-01\u0000bad", "lot-http-nul", "rev-1", "SANDBOX", "LOT-HTTP-NUL");
        var siblingAfterNul = lotEnvelope("conn-odoo-http-01", "lot-http-2", "rev-1", "SANDBOX", "LOT-HTTP-2");
        var nulBatch = call("POST", "/api/v1/connectors/ingest", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "envelopes", List.of(nulCidLot, siblingAfterNul)));
        assertEquals(200, nulBatch.statusCode(), nulBatch.body());
        var nulReport = json.readTree(nulBatch.body());
        assertEquals(1, nulReport.required("accepted").asInt());
        assertEquals(1, nulReport.required("rejected").asInt());
        assertEquals("INVALID_FIELD", nulReport.required("results").get(0).required("errors").get(0).required("code").asString());

        assertEquals(400, call("GET", "/api/v1/connectors/envelopes?storeId=" + storeA
                + "&workspace=PRODUCT&objectId=" + objA + "&connectionId=conn%00bad", tokenA, null).statusCode());
        assertEquals(400, call("GET", "/api/v1/connectors/conflicts?storeId=" + storeA
                + "&workspace=PRODUCT&objectId=" + objA + "&connectionId=conn%00bad", tokenA, null).statusCode());

        assertEquals(403, call("GET", connListA, tokenB, null).statusCode());
        var listB = call("GET", "/api/v1/connectors/connections?storeId=" + storeB
                + "&workspace=PRODUCT&objectId=" + objA, tokenB, null);
        assertEquals(200, listB.statusCode());
        assertEquals(0, json.readTree(listB.body()).size());

        // 4. Pause & revoke connection immediately blocks subsequent ingestion with 403; reviving REVOKED returns 409.
        var paused = call("PATCH", "/api/v1/connectors/connections/conn-odoo-http-01/status", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA, "status", "PAUSED"));
        assertEquals(200, paused.statusCode(), paused.body());
        assertEquals(403, call("POST", "/api/v1/connectors/ingest", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "envelopes", List.of(validLot))).statusCode());

        var revoked = call("PATCH", "/api/v1/connectors/connections/conn-odoo-http-01/status", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA, "status", "REVOKED"));
        assertEquals(200, revoked.statusCode(), revoked.body());
        assertEquals(409, call("PATCH", "/api/v1/connectors/connections/conn-odoo-http-01/status", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA, "status", "ACTIVE")).statusCode());

        // 5. Action key pre-reservation -> UNKNOWN -> reconcile -> SUCCEEDED + idempotent replay.
        Map<String, Object> actionParams = Map.of("orderRef", "JP-204", "amount", "3980", "currency", "JPY");
        String digest = ConnectorIngestService.computeActionRequestDigest("refund.simulate", actionParams);
        var reserved = call("POST", "/api/v1/connectors/actions/reserve", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "actionKey", "act:http:204:1", "actionKind", "refund.simulate", "actionParams", actionParams));
        assertEquals(200, reserved.statusCode(), reserved.body());
        assertEquals("RESERVED", json.readTree(reserved.body()).required("status").asString());

        var unknown = call("POST", "/api/v1/connectors/actions/act:http:204:1/unknown", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA, "detail", "Upstream timeout"));
        assertEquals(200, unknown.statusCode(), unknown.body());
        assertEquals("UNKNOWN", json.readTree(unknown.body()).required("status").asString());

        var reconciled = call("POST", "/api/v1/connectors/actions/act:http:204:1/reconcile", tokenA, Map.of(
                "storeId", storeA, "workspace", "PRODUCT", "objectId", objA,
                "expectedRequestDigest", digest, "upstreamSucceeded", true,
                "receiptRef", "RCPT-HTTP-1", "detail", "Confirmed upstream"));
        assertEquals(200, reconciled.statusCode(), reconciled.body());
        assertEquals("SUCCEEDED", json.readTree(reconciled.body()).required("status").asString());

        var fetched = call("GET", "/api/v1/connectors/actions/act:http:204:1?storeId=" + storeA
                + "&workspace=PRODUCT&objectId=" + objA, tokenA, null);
        assertEquals(200, fetched.statusCode(), fetched.body());
        assertEquals("RCPT-HTTP-1", json.readTree(fetched.body()).required("receiptRef").asString());
    }
}
