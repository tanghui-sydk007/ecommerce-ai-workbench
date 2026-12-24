package io.github.aiops.workbench.security;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import static org.junit.jupiter.api.Assertions.*;

class OidcVerifierTest {
    private static final Instant NOW = Instant.parse("2026-12-24T08:00:00Z");
    private static final byte[] SECRET = "workbench-test-oidc-hmac-secret-32bytes!".getBytes(StandardCharsets.UTF_8);
    private final OidcVerifier verifier = new OidcVerifier.HmacJwtVerifier(
            "https://idp.example.test", "workbench-api", SECRET, Clock.fixed(NOW, ZoneOffset.UTC));

    static String signHs256(String headerJson, String payloadJson, byte[] secret) throws Exception {
        String h = Base64.getUrlEncoder().withoutPadding().encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String p = Base64.getUrlEncoder().withoutPadding().encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        String sig = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(mac.doFinal((h + "." + p).getBytes(StandardCharsets.UTF_8)));
        return h + "." + p + "." + sig;
    }

    @Test
    void verifiesValidHs256TokenAndRejectsTamperedExpiredOrWrongIssuerTokens() throws Exception {
        long exp = NOW.plusSeconds(600).getEpochSecond();
        String valid = signHs256("{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
                "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"user-1\",\"exp\":" + exp + "}",
                SECRET);
        var claims = verifier.verify(valid);
        assertEquals("https://idp.example.test", claims.issuer());
        assertEquals("user-1", claims.subject());
        assertEquals(Instant.ofEpochSecond(exp), claims.expiresAt());

        String expired = signHs256("{\"alg\":\"HS256\"}",
                "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"user-1\",\"exp\":"
                        + NOW.minusSeconds(1).getEpochSecond() + "}",
                SECRET);
        assertThrows(AccessDeniedException.class, () -> verifier.verify(expired));

        String wrongIssuer = signHs256("{\"alg\":\"HS256\"}",
                "{\"iss\":\"https://evil.example.test\",\"aud\":\"workbench-api\",\"sub\":\"user-1\",\"exp\":" + exp + "}",
                SECRET);
        assertThrows(AccessDeniedException.class, () -> verifier.verify(wrongIssuer));

        String wrongAlg = signHs256("{\"alg\":\"none\"}",
                "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"user-1\",\"exp\":" + exp + "}",
                SECRET);
        assertThrows(AccessDeniedException.class, () -> verifier.verify(wrongAlg));

        String wrongSecret = signHs256("{\"alg\":\"HS256\"}",
                "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"user-1\",\"exp\":" + exp + "}",
                "different-32-byte-secret-value-for-testing!".getBytes(StandardCharsets.UTF_8));
        assertThrows(AccessDeniedException.class, () -> verifier.verify(wrongSecret));
    }
}
