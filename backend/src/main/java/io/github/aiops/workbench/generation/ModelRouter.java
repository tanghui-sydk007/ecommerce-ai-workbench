package io.github.aiops.workbench.generation;

import java.util.List;
import java.util.Optional;

import io.github.aiops.workbench.generation.ModelProvider.ModelRequest;
import io.github.aiops.workbench.generation.ModelProvider.ModelResponse;
import org.springframework.stereotype.Component;

/** Routes field-pruned model requests to the configured provider mode with graceful fallback. */
@Component
public class ModelRouter {
    public record RouteOutcome(String resolvedProvider, Optional<ModelResponse> response, String fallbackReason) {}

    private final List<ModelProvider> providers;

    public ModelRouter(List<ModelProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    public RouteOutcome route(ProviderMode mode, ModelRequest request) {
        if (mode == null || request == null) {
            throw new IllegalArgumentException("Provider mode and request are required");
        }
        var provider = providers.stream().filter(p -> p.supports(mode)).findFirst();
        if (provider.isEmpty()) {
            return new RouteOutcome("none", Optional.empty(), "No provider registered for mode " + mode);
        }
        var selected = provider.get();
        Optional<ModelResponse> response = selected.invoke(request);
        if (response.isEmpty()) {
            return new RouteOutcome(selected.name(), Optional.empty(),
                    "Provider " + selected.name() + " unavailable; fallback to manual handling");
        }
        var valid = response.get();
        if (valid.outputText() == null || valid.outputText().isBlank() || valid.outputText().indexOf('\u0000') >= 0
                || valid.unitsUsed() < 1 || valid.unitsUsed() > request.maxUnits()) {
            return new RouteOutcome(selected.name(), Optional.empty(),
                    "Provider " + selected.name() + " returned invalid output or unit count");
        }
        String resolvedName = valid.providerName() == null || valid.providerName().isBlank()
                ? selected.name() : valid.providerName().trim();
        if (resolvedName.length() > 64) resolvedName = resolvedName.substring(0, 64);
        return new RouteOutcome(resolvedName, Optional.of(valid), null);
    }
}
