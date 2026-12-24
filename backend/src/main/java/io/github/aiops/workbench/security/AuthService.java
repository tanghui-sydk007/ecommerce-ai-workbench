package io.github.aiops.workbench.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Identity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Dual-track formal authentication service supporting controlled local credentials
 * and verified OIDC identity binding. Issues opaque bearer tokens stored only as SHA-256 hashes.
 */
@Lazy
@Service
public class AuthService {
    private static final Logger AUDIT = LoggerFactory.getLogger(AuthService.class);
    private static final Duration SESSION_TTL = Duration.ofHours(8);
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final PasswordEncoder ENCODER = new BCryptPasswordEncoder(10);
    // Precomputed dummy BCrypt hash used when an account is not found to reduce timing oracle differences.
    private static final String DUMMY_HASH = ENCODER.encode("workbench-dummy-timing-guard-v1");

    public enum AuthMethod { LOCAL, OIDC }

    public record SessionToken(UUID sessionId, String token, Identity identity, String displayName,
                               AuthMethod authMethod, Instant expiresAt) {}

    public record AuthenticatedSession(UUID sessionId, Identity identity, String displayName,
                                       AuthMethod authMethod, Instant expiresAt) {}

    private record LocalAccountRow(UUID merchantId, UUID subjectId, String displayName,
                                   String passwordHash, String status, long tokenVersion) {}

    private record OidcAccountRow(UUID merchantId, UUID subjectId, String displayName,
                                  String status, long tokenVersion) {}

    private final JdbcClient jdbc;
    private final AccessControl access;
    private final ObjectProvider<OidcVerifier> oidcVerifier;
    private final Environment env;
    private final Clock clock;

    AuthService(JdbcClient jdbc, AccessControl access, ObjectProvider<OidcVerifier> oidcVerifier,
                Environment env, Clock clock) {
        this.jdbc = jdbc;
        this.access = access;
        this.oidcVerifier = oidcVerifier;
        this.env = env;
        this.clock = clock;
    }

    public static String hashPassword(String rawPassword) {
        if (rawPassword == null || rawPassword.length() < 8
                || rawPassword.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalArgumentException("Password must be at least 8 chars and at most 72 UTF-8 bytes");
        }
        return ENCODER.encode(rawPassword);
    }

    @Transactional
    public SessionToken loginLocal(UUID merchantId, String username, String rawPassword) {
        if (!AuthMode.resolve(env).allowsLocal()) {
            throw new AccessDeniedException("Local login disabled");
        }
        if (merchantId == null || username == null || username.isBlank()
                || rawPassword == null || rawPassword.isEmpty()
                || rawPassword.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw unauthorized();
        }
        var row = jdbc.sql("""
                select merchant_id, subject_id, display_name, password_hash, status, token_version
                from auth_lookup_local_account(?, ?)
                """).params(merchantId, username.trim()).query(LocalAccountRow.class).optional();
        String storedHash = row.map(LocalAccountRow::passwordHash).orElse(null);
        boolean matched = ENCODER.matches(rawPassword, storedHash != null ? storedHash : DUMMY_HASH);
        if (row.isEmpty() || storedHash == null || !matched || !"ACTIVE".equals(row.get().status())) {
            AUDIT.warn("auth_local_denied merchant={}", merchantId);
            throw unauthorized();
        }
        var account = row.get();
        return issue(account.merchantId(), account.subjectId(), account.displayName(),
                AuthMethod.LOCAL, account.tokenVersion(), clock.instant().plus(SESSION_TTL));
    }

    @Transactional
    public SessionToken loginOidc(String idToken) {
        if (!AuthMode.resolve(env).allowsOidc()) {
            throw new AccessDeniedException("OIDC login disabled");
        }
        var verifier = oidcVerifier.getIfAvailable();
        if (verifier == null) {
            throw new AccessDeniedException("OIDC provider not configured");
        }
        OidcVerifier.VerifiedClaims claims;
        try {
            claims = verifier.verify(idToken);
        } catch (AccessDeniedException e) {
            throw unauthorized();
        }
        var row = jdbc.sql("""
                select merchant_id, subject_id, display_name, status, token_version
                from auth_lookup_oidc_account(?, ?)
                """).params(claims.issuer(), claims.subject()).query(OidcAccountRow.class).optional();
        if (row.isEmpty() || !"ACTIVE".equals(row.get().status())) {
            AUDIT.warn("auth_oidc_denied issuer={}", claims.issuer());
            throw unauthorized();
        }
        var account = row.get();
        Instant cap = clock.instant().plus(SESSION_TTL);
        Instant expiresAt = claims.expiresAt().isBefore(cap) ? claims.expiresAt() : cap;
        return issue(account.merchantId(), account.subjectId(), account.displayName(),
                AuthMethod.OIDC, account.tokenVersion(), expiresAt);
    }

    @Transactional(readOnly = true)
    public Optional<AuthenticatedSession> authenticateBearer(String authorizationHeader) {
        String raw = extractBearer(authorizationHeader);
        if (raw == null) return Optional.empty();
        String hash = sha256Hex(raw);
        return jdbc.sql("""
                select session_id, merchant_id, subject_id, display_name, auth_method, expires_at
                from auth_resolve_session(?)
                """).param(hash).query((rs, n) -> new AuthenticatedSession(
                rs.getObject("session_id", UUID.class),
                new Identity(rs.getObject("merchant_id", UUID.class), rs.getObject("subject_id", UUID.class)),
                rs.getString("display_name"),
                AuthMethod.valueOf(rs.getString("auth_method")),
                rs.getObject("expires_at", OffsetDateTime.class).toInstant()
        )).optional();
    }

    @Transactional
    public boolean logout(String authorizationHeader) {
        String raw = extractBearer(authorizationHeader);
        if (raw == null) return false;
        return Boolean.TRUE.equals(jdbc.sql("select auth_revoke_session(?)")
                .param(sha256Hex(raw)).query(Boolean.class).single());
    }

    @Transactional
    public long revokeAllMine() {
        var identity = access.bindCurrentIdentity();
        try {
            long version = jdbc.sql("select auth_revoke_all_my_sessions()").query(Long.class).single();
            AUDIT.info("auth_sessions_revoked merchant={} subject={} version={}",
                    identity.merchantId(), identity.subjectId(), version);
            return version;
        } catch (DataAccessException e) {
            throw new AccessDeniedException("Unable to revoke sessions");
        }
    }

    private SessionToken issue(UUID merchantId, UUID subjectId, String displayName,
                               AuthMethod method, long tokenVersion, Instant expiresAt) {
        if (!expiresAt.isAfter(clock.instant())) throw unauthorized();
        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        String hash = sha256Hex(rawToken);
        try {
            UUID sessionId = jdbc.sql("select auth_issue_session(?, ?, ?, ?, ?, ?)")
                    .params(merchantId, subjectId, hash, method.name(), tokenVersion,
                            OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
                    .query(UUID.class).single();
            return new SessionToken(sessionId, rawToken, new Identity(merchantId, subjectId),
                    displayName, method, expiresAt);
        } catch (DataAccessException e) {
            throw unauthorized();
        }
    }

    static String extractBearer(String header) {
        if (header == null || !header.startsWith("Bearer ")) return null;
        String token = header.substring(7).trim();
        if (token.length() < 32 || token.length() > 256 || !token.matches("[A-Za-z0-9_-]+")) return null;
        return token;
    }

    static String sha256Hex(String value) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static BadCredentialsException unauthorized() {
        return new BadCredentialsException("Invalid credentials");
    }
}
