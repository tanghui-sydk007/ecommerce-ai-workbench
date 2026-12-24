package io.github.aiops.workbench.generation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import io.github.aiops.workbench.evidence.Revisions;
import io.github.aiops.workbench.evidence.Revisions.Purpose;
import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.Identity;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;
import io.github.aiops.workbench.security.AccessControl.Workspace;
import io.github.aiops.workbench.security.AuthMode;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Formal-auth HTTP API for the governed AI runtime and versioned capability catalog.
 * Enabled only when {@code workbench.auth.mode} is active; merchant identity is always server-bound.
 */
@Lazy
@RestController
@RequestMapping("/api/v1/ai")
@Conditional(AuthMode.EnabledCondition.class)
class AiRuntimeController {
    record RegisterCapabilityRequest(UUID storeId, Workspace workspace, UUID objectId, String code, String version,
                                     Purpose purpose, Set<Field> allowedFields, ModelTier tier,
                                     ProviderMode providerMode, Integer maxUnits) {}

    record ScopeRequest(UUID storeId, Workspace workspace, UUID objectId) {}

    record ExecutionRequest(UUID storeId, Workspace workspace, UUID objectId, UUID requestId,
                            Long evidenceRevision, Map<Field, Map<String, Object>> sections) {}

    private final AiCapabilityCatalog catalog;
    private final AiRuntimeService runtime;

    AiRuntimeController(AiCapabilityCatalog catalog, AiRuntimeService runtime) {
        this.catalog = catalog;
        this.runtime = runtime;
    }

    @GetMapping("/capabilities")
    List<AiCapabilityCatalog.Capability> listCapabilities(
            Authentication authentication,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId) {
        return catalog.list(scopeTarget(authentication, storeId, workspace, objectId));
    }

    @PostMapping("/capabilities")
    AiCapabilityCatalog.Capability registerDraft(
            Authentication authentication,
            @RequestBody RegisterCapabilityRequest request) {
        if (request == null || request.maxUnits() == null) {
            throw new IllegalArgumentException("Capability definition and maxUnits are required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return catalog.registerDraft(target, request.code(), request.version(), request.purpose(),
                request.allowedFields(), request.tier(), request.providerMode(), request.maxUnits());
    }

    @PostMapping("/capabilities/{code}/{version}/trial")
    AiRuntimeService.ExecutionResult trial(
            Authentication authentication,
            @PathVariable String code,
            @PathVariable String version,
            @RequestBody ExecutionRequest request) {
        if (request == null || request.requestId() == null || request.evidenceRevision() == null
                || request.sections() == null) {
            throw new IllegalArgumentException("requestId, evidenceRevision, and sections are required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return runtime.trial(target, request.requestId(), code, version, request.evidenceRevision(), request.sections());
    }

    @PostMapping("/capabilities/{code}/{version}/activate")
    AiCapabilityCatalog.Capability activate(
            Authentication authentication,
            @PathVariable String code,
            @PathVariable String version,
            @RequestBody ScopeRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Scope is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return catalog.activate(target, code, version);
    }

    @PostMapping("/capabilities/{code}/{version}/retire")
    AiCapabilityCatalog.Capability retire(
            Authentication authentication,
            @PathVariable String code,
            @PathVariable String version,
            @RequestBody ScopeRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Scope is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return catalog.retire(target, code, version);
    }

    @PostMapping("/capabilities/{code}/{version}/execute")
    AiRuntimeService.ExecutionResult execute(
            Authentication authentication,
            @PathVariable String code,
            @PathVariable String version,
            @RequestBody ExecutionRequest request) {
        if (request == null || request.requestId() == null || request.evidenceRevision() == null
                || request.sections() == null) {
            throw new IllegalArgumentException("requestId, evidenceRevision, and sections are required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return runtime.execute(target, request.requestId(), code, version, request.evidenceRevision(), request.sections());
    }

    @GetMapping("/audit")
    List<AiRuntimeService.ExecutionResult> auditHistory(
            Authentication authentication,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId) {
        return runtime.auditHistory(scopeTarget(authentication, storeId, workspace, objectId));
    }

    private static ObjectKey scopeTarget(Authentication authentication, UUID storeId, Workspace workspace, UUID objectId) {
        if (authentication == null || !(authentication.getPrincipal() instanceof Identity identity)) {
            throw new AccessDeniedException("Unauthenticated");
        }
        if (storeId == null || workspace == null || objectId == null) {
            throw new IllegalArgumentException("storeId, workspace, and objectId are required");
        }
        return new ObjectKey(identity.merchantId(), storeId, workspace, objectId);
    }

    @ExceptionHandler({
            IllegalArgumentException.class,
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class
    })
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String, String> badRequest(Exception e) {
        return Map.of("error", "bad_request");
    }

    @ExceptionHandler(AccessDeniedException.class)
    @ResponseStatus(HttpStatus.FORBIDDEN)
    Map<String, String> forbidden(AccessDeniedException e) {
        return Map.of("error", "forbidden");
    }

    @ExceptionHandler({Generations.Conflict.class, Revisions.Conflict.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict(RuntimeException e) {
        return Map.of("error", "conflict");
    }
}
