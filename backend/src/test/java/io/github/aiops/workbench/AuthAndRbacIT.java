package io.github.aiops.workbench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.github.aiops.workbench.security.AccessAdminService;
import io.github.aiops.workbench.security.AccessControl;
import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "workbench.auth.mode=dual",
        "workbench.auth.oidc.issuer=https://idp.workbench.test",
        "workbench.auth.oidc.audience=workbench-api",
        "workbench.auth.oidc.hmac-secret=workbench-it-oidc-hmac-secret-32-bytes!!"
})
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
class AuthAndRbacIT {
    private static final String OIDC_SECRET = "workbench-it-oidc-hmac-secret-32-bytes!!";

    @LocalServerPort int port;
    @Autowired Flyway flyway;
    @Autowired AuthService auth;
    @Autowired AccessAdminService accessAdmin;
    @Autowired AccessControl access;
    @Autowired TransactionTemplate tx;
    @Autowired ObjectMapper json;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private void provision(java.util.function.Consumer<JdbcClient> action) {
        var ds = flyway.getConfiguration().getDataSource();
        var admin = JdbcClient.create(ds);
        new TransactionTemplate(new JdbcTransactionManager(ds)).executeWithoutResult(status -> action.accept(admin));
    }

    private void seedAccount(UUID merchant, UUID subject, String username, String displayName,
                             String rawPassword, String oidcIssuer, String oidcSubject, String status) {
        String hash = rawPassword == null ? null : AuthService.hashPassword(rawPassword);
        provision(db -> db.sql("""
                insert into auth_account (merchant_id, subject_id, username, display_name, password_hash,
                    oidc_issuer, oidc_subject, status)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """).params(merchant, subject, username, displayName, hash, oidcIssuer, oidcSubject, status).update());
    }

    private void grantStoreAdmin(UUID merchant, UUID subject, UUID store) {
        provision(db -> {
            db.sql("select set_config('workbench.merchant', ?, true), set_config('workbench.subject', ?, true)")
                    .params(merchant.toString(), subject.toString()).query((rs, n) -> rs.getString(1)).single();
            db.sql("insert into store_access_admin (merchant_id, subject_id, store_id) values (?, ?, ?)")
                    .params(merchant, subject, store).update();
        });
    }

    private HttpResponse<String> call(String method, String path, String bearer, Object body) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(8));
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

    private static String signOidc(String issuer, String audience, String subject, Instant exp) throws Exception {
        String h = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iss\":\"" + issuer + "\",\"aud\":\"" + audience
                        + "\",\"sub\":\"" + subject + "\",\"exp\":" + exp.getEpochSecond() + "}")
                        .getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(OIDC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.UTF_8)));
        return h + "." + p + "." + sig;
    }

    @Test
    void localAndOidcLoginSessionLifecycleAndInstantRevocation() throws Exception {
        UUID merchant = UUID.randomUUID();
        UUID localUser = UUID.randomUUID();
        UUID oidcUser = UUID.randomUUID();
        UUID disabledUser = UUID.randomUUID();

        seedAccount(merchant, localUser, "linxia", "林夏", "StrongPass!2026", null, null, "ACTIVE");
        seedAccount(merchant, oidcUser, "chenmo", "陈默", null, "https://idp.workbench.test", "oidc-sub-chenmo", "ACTIVE");
        seedAccount(merchant, disabledUser, "inactive", "停用账号", "StrongPass!2026", null, null, "DISABLED");

        // Unauthenticated call returns 401
        assertEquals(401, call("GET", "/api/v1/auth/me", null, null).statusCode());

        // Wrong password and disabled account return 401
        assertEquals(401, call("POST", "/api/v1/auth/login", null,
                Map.of("merchantId", merchant, "username", "linxia", "password", "WrongPass!2026")).statusCode());
        assertEquals(401, call("POST", "/api/v1/auth/login", null,
                Map.of("merchantId", merchant, "username", "inactive", "password", "StrongPass!2026")).statusCode());

        // Valid local login issues opaque bearer token (never stored raw in DB)
        var loginResp = call("POST", "/api/v1/auth/login", null,
                Map.of("merchantId", merchant, "username", "linxia", "password", "StrongPass!2026"));
        assertEquals(200, loginResp.statusCode());
        var loginJson = json.readTree(loginResp.body());
        String localToken = loginJson.required("accessToken").asString();
        assertEquals(merchant.toString(), loginJson.required("merchantId").asString());
        assertEquals(localUser.toString(), loginJson.required("subjectId").asString());
        assertEquals("LOCAL", loginJson.required("authMethod").asString());

        // Session resolves via /api/v1/auth/me
        var meResp = call("GET", "/api/v1/auth/me", localToken, null);
        assertEquals(200, meResp.statusCode());
        assertEquals("林夏", json.readTree(meResp.body()).required("displayName").asString());

        // Issue second token then call /api/v1/auth/revoke-all: both tokens fail immediately
        var secondLogin = call("POST", "/api/v1/auth/login", null,
                Map.of("merchantId", merchant, "username", "linxia", "password", "StrongPass!2026"));
        String secondToken = json.readTree(secondLogin.body()).required("accessToken").asString();
        assertEquals(200, call("POST", "/api/v1/auth/revoke-all", localToken, null).statusCode());
        assertEquals(401, call("GET", "/api/v1/auth/me", localToken, null).statusCode());
        assertEquals(401, call("GET", "/api/v1/auth/me", secondToken, null).statusCode());

        // Valid OIDC login binds verified (issuer, sub) to active merchant account
        String jwt = signOidc("https://idp.workbench.test", "workbench-api", "oidc-sub-chenmo",
                Instant.now().plusSeconds(300));
        var oidcResp = call("POST", "/api/v1/auth/oidc", null, Map.of("idToken", jwt));
        assertEquals(200, oidcResp.statusCode());
        String oidcToken = json.readTree(oidcResp.body()).required("accessToken").asString();
        assertEquals("OIDC", json.readTree(oidcResp.body()).required("authMethod").asString());
        assertEquals(200, call("GET", "/api/v1/auth/me", oidcToken, null).statusCode());

        // Logout invalidates the OIDC session immediately
        assertEquals(200, call("POST", "/api/v1/auth/logout", oidcToken, null).statusCode());
        assertEquals(401, call("GET", "/api/v1/auth/me", oidcToken, null).statusCode());
    }

    @Test
    void storeScopedFieldAdminNeverImpliesDataAccessAndRevokeTakesEffectImmediately() throws Exception {
        UUID merchantA = UUID.randomUUID();
        UUID merchantB = UUID.randomUUID();
        UUID storeJp = UUID.randomUUID();
        UUID storeUs = UUID.randomUUID();
        UUID adminUser = UUID.randomUUID();
        UUID staffUser = UUID.randomUUID();
        UUID foreignStaff = UUID.randomUUID();
        UUID productObj = UUID.randomUUID();

        seedAccount(merchantA, adminUser, "admin_a", "管理员A", "AdminPass!2026", null, null, "ACTIVE");
        seedAccount(merchantA, staffUser, "staff_a", "运营A", "StaffPass!2026", null, null, "ACTIVE");
        seedAccount(merchantB, foreignStaff, "staff_b", "商家B员工", "StaffPass!2026", null, null, "ACTIVE");
        grantStoreAdmin(merchantA, adminUser, storeJp);

        // Login as storeJp admin
        String adminToken = json.readTree(call("POST", "/api/v1/auth/login", null,
                Map.of("merchantId", merchantA, "username", "admin_a", "password", "AdminPass!2026")).body())
                .required("accessToken").asString();

        // Admin grant on storeJp NEVER implies business object_access read for adminUser
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(new Identity(merchantA, adminUser), null, List.of()));
        assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(s ->
                access.require(storeJp, Workspace.PRODUCT, productObj, Field.SUMMARY, Action.READ)));
        SecurityContextHolder.clearContext();

        // Admin CANNOT grant on storeUs (unassigned store) or to foreign merchantB subject
        assertEquals(403, call("POST", "/api/v1/admin/access/grants", adminToken, Map.of(
                "storeId", storeUs, "targetSubjectId", staffUser, "workspace", "PRODUCT",
                "objectId", productObj, "field", "SUMMARY", "action", "READ", "reason", "cross-store attempt")).statusCode());
        assertEquals(403, call("POST", "/api/v1/admin/access/grants", adminToken, Map.of(
                "storeId", storeJp, "targetSubjectId", foreignStaff, "workspace", "PRODUCT",
                "objectId", productObj, "field", "SUMMARY", "action", "READ", "reason", "cross-merchant attempt")).statusCode());

        // Admin grants SUMMARY READ on storeJp to staffUser
        var grantResp = call("POST", "/api/v1/admin/access/grants", adminToken, Map.of(
                "storeId", storeJp, "targetSubjectId", staffUser, "workspace", "PRODUCT",
                "objectId", productObj, "field", "SUMMARY", "action", "READ", "reason", "onboarding jp store"));
        assertEquals(200, grantResp.statusCode());
        assertTrue(json.readTree(grantResp.body()).required("changed").booleanValue());

        // staffUser can now read SUMMARY, still cannot read ORIGINAL
        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(new Identity(merchantA, staffUser), null, List.of()));
        tx.executeWithoutResult(s -> access.require(storeJp, Workspace.PRODUCT, productObj, Field.SUMMARY, Action.READ));
        assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(s ->
                access.require(storeJp, Workspace.PRODUCT, productObj, Field.ORIGINAL, Action.READ)));
        SecurityContextHolder.clearContext();

        // Admin lists grants and sees 1 entry
        var listResp = call("GET", "/api/v1/admin/access/grants?storeId=" + storeJp + "&targetSubjectId=" + staffUser,
                adminToken, null);
        assertEquals(200, listResp.statusCode());
        assertEquals(1, json.readTree(listResp.body()).size());

        // Admin revokes grant; staffUser access fails immediately on next check
        var revokeResp = call("DELETE", "/api/v1/admin/access/grants", adminToken, Map.of(
                "storeId", storeJp, "targetSubjectId", staffUser, "workspace", "PRODUCT",
                "objectId", productObj, "field", "SUMMARY", "action", "READ", "reason", "role transfer"));
        assertEquals(200, revokeResp.statusCode());
        assertTrue(json.readTree(revokeResp.body()).required("changed").booleanValue());

        SecurityContextHolder.getContext().setAuthentication(
                UsernamePasswordAuthenticationToken.authenticated(new Identity(merchantA, staffUser), null, List.of()));
        assertThrows(AccessDeniedException.class, () -> tx.executeWithoutResult(s ->
                access.require(storeJp, Workspace.PRODUCT, productObj, Field.SUMMARY, Action.READ)));
        SecurityContextHolder.clearContext();

        // Audit log contains both GRANT and REVOKE entries for storeJp
        var auditResp = call("GET", "/api/v1/admin/access/audit?storeId=" + storeJp + "&limit=10", adminToken, null);
        assertEquals(200, auditResp.statusCode());
        var auditEntries = json.readTree(auditResp.body());
        assertEquals(2, auditEntries.size());
        assertEquals("REVOKE", auditEntries.get(0).required("mutation").asString());
        assertEquals("GRANT", auditEntries.get(1).required("mutation").asString());
    }
}
