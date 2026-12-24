package io.github.aiops.workbench.generation;

import java.util.Map;
import java.util.UUID;

import io.github.aiops.workbench.security.AccessControl.Field;
import io.github.aiops.workbench.security.AccessControl.ObjectKey;

/** Test-only bridge exposing package-private mid-call hook for integration tests without polluting public API. */
public final class AiRuntimeTestHooks {
    private AiRuntimeTestHooks() {}

    public static AiRuntimeService.ExecutionResult executeWithHook(
            AiRuntimeService runtime, ObjectKey target, UUID requestId, String capabilityCode,
            String version, long evidenceRevision, Map<Field, Map<String, Object>> rawSections,
            Runnable beforeProvider) {
        return runtime.executeWithHook(target, requestId, capabilityCode, version,
                evidenceRevision, rawSections, beforeProvider);
    }
}
