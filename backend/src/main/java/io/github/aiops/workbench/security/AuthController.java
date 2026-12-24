package io.github.aiops.workbench.security;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Action;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@Lazy
@RestController
@RequestMapping("/api/v1")
@ConditionalOnProperty(name = "workbench.auth.mode")
class AuthController {
    record LocalLoginRequest(UUID merchantId, String username, String password) {}
    record OidcLoginRequest(String idToken) {}
    record LoginResponse(UUID sessionId, String accessToken, UUID merchantId, UUID subjectId,
                         String displayName, AuthService.AuthMethod authMethod, Instant expiresAt) {}
    record MeResponse(UUID sessionId, UUID merchantId, UUID subjectId, String displayName,
                      AuthService.AuthMethod authMethod, Instant expiresAt) {}
    record GrantMutationRequest(UUID storeId, UUID targetSubjectId, Workspace workspace, UUID objectId,
                                Field field, Action action, String reason) {}

    private final AuthService auth;
    private final AccessAdminService admin;

    AuthController(AuthService auth, AccessAdminService admin) {
        this.auth = auth;
        this.admin = admin;
    }

    @PostMapping("/auth/login")
    LoginResponse loginLocal(@RequestBody LocalLoginRequest request) {
        if (request == null) throw new IllegalArgumentException("Request body required");
        var issued = auth.loginLocal(request.merchantId(), request.username(), request.password());
        return new LoginResponse(issued.sessionId(), issued.token(), issued.identity().merchantId(),
                issued.identity().subjectId(), issued.displayName(), issued.authMethod(), issued.expiresAt());
    }

    @PostMapping("/auth/oidc")
    LoginResponse loginOidc(@RequestBody OidcLoginRequest request) {
        if (request == null) throw new IllegalArgumentException("Request body required");
        var issued = auth.loginOidc(request.idToken());
        return new LoginResponse(issued.sessionId(), issued.token(), issued.identity().merchantId(),
                issued.identity().subjectId(), issued.displayName(), issued.authMethod(), issued.expiresAt());
    }

    @GetMapping("/auth/me")
    MeResponse me(Authentication authentication) {
        if (authentication == null || !(authentication.getCredentials() instanceof AuthService.AuthenticatedSession s)) {
            throw new AccessDeniedException("Unauthenticated");
        }
        return new MeResponse(s.sessionId(), s.identity().merchantId(), s.identity().subjectId(),
                s.displayName(), s.authMethod(), s.expiresAt());
    }

    @PostMapping("/auth/logout")
    Map<String, Object> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        return Map.of("revoked", auth.logout(authorization));
    }

    @PostMapping("/auth/revoke-all")
    Map<String, Object> revokeAll() {
        return Map.of("tokenVersion", auth.revokeAllMine());
    }

    @GetMapping("/admin/access/grants")
    List<AccessAdminService.GrantEntry> listGrants(@RequestParam UUID storeId, @RequestParam UUID targetSubjectId) {
        return admin.listGrants(storeId, targetSubjectId);
    }

    @PostMapping("/admin/access/grants")
    Map<String, Object> grant(@RequestBody GrantMutationRequest request) {
        if (request == null) throw new IllegalArgumentException("Request body required");
        boolean changed = admin.grant(request.storeId(), request.targetSubjectId(), request.workspace(),
                request.objectId(), request.field(), request.action(), request.reason());
        return Map.of("changed", changed);
    }

    @DeleteMapping("/admin/access/grants")
    Map<String, Object> revoke(@RequestBody GrantMutationRequest request) {
        if (request == null) throw new IllegalArgumentException("Request body required");
        boolean changed = admin.revoke(request.storeId(), request.targetSubjectId(), request.workspace(),
                request.objectId(), request.field(), request.action(), request.reason());
        return Map.of("changed", changed);
    }

    @GetMapping("/admin/access/audit")
    List<AccessAdminService.AuditEntry> audit(@RequestParam UUID storeId,
                                              @RequestParam(defaultValue = "50") int limit) {
        return admin.auditLog(storeId, limit);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> badRequest(IllegalArgumentException e) {
        return Map.of("error", "bad_request");
    }

    @ExceptionHandler(BadCredentialsException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    Map<String, String> unauthorized(BadCredentialsException e) {
        return Map.of("error", "unauthorized");
    }

    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Map<String, String> forbidden(AccessDeniedException e) {
        return Map.of("error", "forbidden");
    }
}
