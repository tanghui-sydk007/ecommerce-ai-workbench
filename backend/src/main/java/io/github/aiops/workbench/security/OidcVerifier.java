package io.github.aiops.workbench.security;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.security.access.AccessDeniedException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies signed OIDC ID tokens before resolving local merchant membership.
 * Never trusts unsigned tokens, wrong issuers/audiences, or client-supplied merchant/role hints.
 */
public interface OidcVerifier {
    record VerifiedClaims(String issuer, String subject, Instant expiresAt) {}

    VerifiedClaims verify(String idToken);

    /**
     * Built-in HS256 JWT verifier for controlled OIDC/federated deployments and integration tests.
     * Uses constant-time signature comparison and strict alg/iss/aud/exp/nbf validation.
     */
    final class HmacJwtVerifier implements OidcVerifier {
        private static final JsonMapper MAPPER = JsonMapper.builder().build();
        private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
        private final String expectedIssuer;
        private final String expectedAudience;
        private final byte[] secret;
        private final Clock clock;

        public HmacJwtVerifier(String expectedIssuer, String expectedAudience, byte[] secret, Clock clock) {
            if (expectedIssuer == null || expectedIssuer.isBlank()
                    || expectedAudience == null || expectedAudience.isBlank()
                    || secret == null || secret.length < 32 || clock == null) {
                throw new IllegalArgumentException("Issuer, audience, >=32-byte secret, and clock are required");
            }
            this.expectedIssuer = expectedIssuer;
            this.expectedAudience = expectedAudience;
            this.secret = secret.clone();
            this.clock = clock;
        }

        @Override
        public VerifiedClaims verify(String idToken) {
            if (idToken == null || idToken.isBlank()) throw invalid();
            String[] parts = idToken.split("\\.", -1);
            if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
                throw invalid();
            }
            byte[] providedSig;
            Map<String, Object> header;
            Map<String, Object> claims;
            try {
                header = MAPPER.readValue(Base64.getUrlDecoder().decode(parts[0]), MAP_TYPE);
                claims = MAPPER.readValue(Base64.getUrlDecoder().decode(parts[1]), MAP_TYPE);
                providedSig = Base64.getUrlDecoder().decode(parts[2]);
            } catch (RuntimeException e) {
                throw invalid();
            }
            if (header == null || claims == null || !"HS256".equals(header.get("alg"))) {
                throw invalid();
            }
            byte[] expectedSig = sign(parts[0] + "." + parts[1]);
            if (!MessageDigest.isEqual(expectedSig, providedSig)) {
                throw invalid();
            }
            String iss = stringClaim(claims, "iss");
            String sub = stringClaim(claims, "sub");
            if (!expectedIssuer.equals(iss) || sub == null || sub.isBlank() || !audienceMatches(claims.get("aud"))) {
                throw invalid();
            }
            Instant now = clock.instant();
            Instant exp = epochClaim(claims, "exp");
            if (exp == null || !exp.isAfter(now)) {
                throw invalid();
            }
            if (claims.containsKey("nbf")) {
                Instant nbf = epochClaim(claims, "nbf");
                if (nbf == null || nbf.isAfter(now)) {
                    throw invalid();
                }
            }
            return new VerifiedClaims(iss, sub, exp);
        }

        private byte[] sign(String signingInput) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                return mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 unavailable", e);
            }
        }

        private boolean audienceMatches(Object aud) {
            if (aud instanceof String s) return expectedAudience.equals(s);
            if (aud instanceof Iterable<?> list) {
                for (Object item : list) {
                    if (expectedAudience.equals(item)) return true;
                }
            }
            return false;
        }

        private static String stringClaim(Map<String, Object> claims, String name) {
            return claims.get(name) instanceof String s ? s : null;
        }

        private static Instant epochClaim(Map<String, Object> claims, String name) {
            Object raw = claims.get(name);
            if (raw instanceof Integer || raw instanceof Long) {
                try {
                    return Instant.ofEpochSecond(((Number) raw).longValue());
                } catch (java.time.DateTimeException e) {
                    return null;
                }
            }
            return null;
        }

        private static AccessDeniedException invalid() {
            return new AccessDeniedException("Invalid OIDC token");
        }
    }
}
