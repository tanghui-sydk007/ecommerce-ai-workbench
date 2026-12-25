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
    void verifiesValidHs256TokenIncludingArrayAudAndNbf() throws Exception {
        long exp = NOW.plusSeconds(600).getEpochSecond();
        long nbf = NOW.minusSeconds(10).getEpochSecond();
        String valid = signHs256("{\"alg\":\"HS256\",\"typ\":\"JWT\"}",
                "{\"iss\":\"https://idp.example.test\",\"aud\":[\"other\",\"workbench-api\"],\"sub\":\"user-1\",\"nbf\":"
                        + nbf + ",\"exp\":" + exp + "}",
                SECRET);
        var claims = verifier.verify(valid);
        assertEquals("https://idp.example.test", claims.issuer());
        assertEquals("user-1", claims.subject());
        assertEquals(Instant.ofEpochSecond(exp), claims.expiresAt());
    }

    @Test
    void rejectsNullJsonOutOfRangeEpochBadClaimsMalformedTokensAndShortSecret() throws Exception {
        long exp = NOW.plusSeconds(600).getEpochSecond();
        assertThrows(IllegalArgumentException.class, () -> new OidcVerifier.HmacJwtVerifier(
                "https://idp.example.test", "workbench-api", "short".getBytes(StandardCharsets.UTF_8),
                Clock.fixed(NOW, ZoneOffset.UTC)));

        for (String bad : new String[]{
                null, "", "only.two", "bnVsbA.e30.e30", "!!!.e30.e30",
                signHs256("null", "{\"iss\":\"https://idp.example.test\"}", SECRET),
                signHs256("{\"alg\":\"HS256\"}", "null", SECRET),
                signHs256("{\"alg\":\"none\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"exp\":" + exp + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"exp\":"
                                + NOW.getEpochSecond() + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"exp\":999999999999999999}",
                        SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"nbf\":"
                                + NOW.plusSeconds(30).getEpochSecond() + ",\"exp\":" + exp + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://evil.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"exp\":" + exp + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"wrong-aud\",\"sub\":\"u\",\"exp\":" + exp + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"   \",\"exp\":" + exp + "}", SECRET),
                signHs256("{\"alg\":\"HS256\"}",
                        "{\"iss\":\"https://idp.example.test\",\"aud\":\"workbench-api\",\"sub\":\"u\",\"exp\":" + exp + "}",
                        "different-32-byte-secret-value-for-testing!".getBytes(StandardCharsets.UTF_8))
        }) {
            assertThrows(AccessDeniedException.class, () -> verifier.verify(bad), "Expected rejection for: " + bad);
        }
    }
}
