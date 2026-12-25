package io.github.aiops.workbench.connector;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.connector.ConnectorEnvelope.BatchIngestReport;
import io.github.aiops.workbench.connector.ConnectorEnvelope.ConflictRecord;
import io.github.aiops.workbench.connector.ConnectorEnvelope.StoredEnvelope;
import io.github.aiops.workbench.connector.ConnectorIngestService.ActionRecord;
import io.github.aiops.workbench.connector.ConnectorIngestService.AdapterKind;
import io.github.aiops.workbench.connector.ConnectorIngestService.Connection;
import io.github.aiops.workbench.connector.ConnectorIngestService.ConnectionStatus;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Formal-auth HTTP API for the platform-agnostic external connector SPI.
 * Enabled only when {@code workbench.auth.mode} is active; merchant identity is strictly server-bound.
 */
@Lazy
@RestController
@RequestMapping("/api/v1/connectors")
@Conditional(AuthMode.EnabledCondition.class)
class ConnectorController {
    record RegisterConnectionRequest(UUID storeId, Workspace workspace, UUID objectId,
                                     String connectionId, String sourceSystem, AdapterKind adapterKind) {}

    record UpdateStatusRequest(UUID storeId, Workspace workspace, UUID objectId, ConnectionStatus status) {}

    record IngestBatchRequest(UUID storeId, Workspace workspace, UUID objectId,
                              List<Map<String, Object>> envelopes) {}

    record ReserveActionRequest(UUID storeId, Workspace workspace, UUID objectId,
                                String actionKey, String actionKind, Map<String, Object> actionParams) {}

    record SettleActionRequest(UUID storeId, Workspace workspace, UUID objectId,
                               String expectedRequestDigest, String receiptRef) {}

    record MarkUnknownRequest(UUID storeId, Workspace workspace, UUID objectId, String detail) {}

    record ReconcileActionRequest(UUID storeId, Workspace workspace, UUID objectId,
                                  String expectedRequestDigest, Boolean upstreamSucceeded,
                                  String receiptRef, String detail) {}

    private final ConnectorIngestService service;

    ConnectorController(ConnectorIngestService service) {
        this.service = service;
    }

    @GetMapping("/connections")
    List<Connection> listConnections(
            Authentication authentication,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId) {
        return service.listConnections(scopeTarget(authentication, storeId, workspace, objectId));
    }

    @PostMapping("/connections")
    Connection registerConnection(
            Authentication authentication,
            @RequestBody RegisterConnectionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Connection definition is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.registerConnection(target, request.connectionId(), request.sourceSystem(), request.adapterKind());
    }

    @PatchMapping("/connections/{connectionId}/status")
    Connection updateConnectionStatus(
            Authentication authentication,
            @PathVariable String connectionId,
            @RequestBody UpdateStatusRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Status update is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.updateConnectionStatus(target, connectionId, request.status());
    }

    @PostMapping("/ingest")
    BatchIngestReport ingestBatch(
            Authentication authentication,
            @RequestBody IngestBatchRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Ingest request is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.ingestRawBatch(target, request.envelopes());
    }

    @GetMapping("/envelopes")
    List<StoredEnvelope> listEnvelopes(
            Authentication authentication,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId,
            @RequestParam String connectionId) {
        return service.listEnvelopes(scopeTarget(authentication, storeId, workspace, objectId), connectionId);
    }

    @GetMapping("/conflicts")
    List<ConflictRecord> listConflicts(
            Authentication authentication,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId,
            @RequestParam String connectionId) {
        return service.listConflicts(scopeTarget(authentication, storeId, workspace, objectId), connectionId);
    }

    @GetMapping("/actions/{actionKey}")
    ActionRecord getAction(
            Authentication authentication,
            @PathVariable String actionKey,
            @RequestParam UUID storeId,
            @RequestParam Workspace workspace,
            @RequestParam UUID objectId) {
        return service.getAction(scopeTarget(authentication, storeId, workspace, objectId), actionKey);
    }

    @PostMapping("/actions/reserve")
    ActionRecord reserveAction(
            Authentication authentication,
            @RequestBody ReserveActionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Action reservation is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.reserveAction(target, request.actionKey(), request.actionKind(), request.actionParams());
    }

    @PostMapping("/actions/{actionKey}/settle")
    ActionRecord settleAction(
            Authentication authentication,
            @PathVariable String actionKey,
            @RequestBody SettleActionRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Action settlement is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.settleAction(target, actionKey, request.expectedRequestDigest(), request.receiptRef());
    }

    @PostMapping("/actions/{actionKey}/unknown")
    ActionRecord markUnknown(
            Authentication authentication,
            @PathVariable String actionKey,
            @RequestBody MarkUnknownRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Unknown detail is required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.markActionUnknown(target, actionKey, request.detail());
    }

    @PostMapping("/actions/{actionKey}/reconcile")
    ActionRecord reconcileAction(
            Authentication authentication,
            @PathVariable String actionKey,
            @RequestBody ReconcileActionRequest request) {
        if (request == null || request.upstreamSucceeded() == null) {
            throw new IllegalArgumentException("Reconciliation parameters and upstreamSucceeded are required");
        }
        var target = scopeTarget(authentication, request.storeId(), request.workspace(), request.objectId());
        return service.reconcileAction(target, actionKey, request.expectedRequestDigest(),
                request.upstreamSucceeded(), request.receiptRef(), request.detail());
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

    @ExceptionHandler(ConnectorIngestService.Conflict.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict(ConnectorIngestService.Conflict e) {
        return Map.of("error", "conflict");
    }
}
