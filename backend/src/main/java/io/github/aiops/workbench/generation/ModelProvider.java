package io.github.aiops.workbench.generation;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * Pluggable model provider SPI. Receives ONLY field-pruned, tenant-free payloads.
 * Returning {@link Optional#empty()} signals graceful degradation to {@code FALLBACK_MANUAL}.
 */
public interface ModelProvider {
    record ModelRequest(String capabilityCode, String capabilityVersion, ModelTier tier,
                        Map<String, Object> prunedPayload, String inputDigest, int maxUnits) {}

    record ModelResponse(String providerName, String outputText, int unitsUsed) {}

    boolean supports(ProviderMode mode);

    String name();

    Optional<ModelResponse> invoke(ModelRequest request);

    /** Deterministic offline driver for CI, tests, and air-gapped environments. Zero network calls. */
    @Component
    final class FixedOfflineProvider implements ModelProvider {
        @Override
        public boolean supports(ProviderMode mode) {
            return mode == ProviderMode.FIXED_OFFLINE;
        }

        @Override
        public String name() {
            return "fixed-offline-v1";
        }

        @Override
        public Optional<ModelResponse> invoke(ModelRequest request) {
            if (request == null || request.prunedPayload() == null) return Optional.empty();
            var sections = new TreeSet<>(request.prunedPayload().keySet());
            String digest = request.inputDigest() == null ? "" : request.inputDigest();
            String prefix = digest.substring(0, Math.min(12, digest.length()));
            String summary = "[offline:" + request.capabilityCode() + "@" + request.capabilityVersion()
                    + " tier=" + request.tier()
                    + " sections=" + String.join(",", sections)
                    + " digest=" + prefix + "]";
            int units = Math.min(request.maxUnits(), switch (request.tier()) {
                case FAST -> 1;
                case STANDARD -> 2;
                case REASONING -> 3;
            });
            return Optional.of(new ModelResponse(name(), summary, Math.max(1, units)));
        }
    }

    /**
     * OpenAI-compatible HTTP chat completions provider with per-tier model mapping.
     * Fails closed to {@link Optional#empty()} when unconfigured, non-HTTPS, or unreachable.
     */
    @Component
    final class OpenAiCompatibleProvider implements ModelProvider {
        private static final JsonMapper JSON = JsonMapper.builder().build();
        private final Environment env;

        OpenAiCompatibleProvider(Environment env) {
            this.env = env;
        }

        @Override
        public boolean supports(ProviderMode mode) {
            return mode == ProviderMode.OPENAI_COMPATIBLE;
        }

        @Override
        public String name() {
            return "openai-compatible";
        }

        String resolveModel(ModelTier tier) {
            String key = switch (tier) {
                case FAST -> "workbench.ai.openai.model-fast";
                case STANDARD -> "workbench.ai.openai.model-standard";
                case REASONING -> "workbench.ai.openai.model-reasoning";
            };
            String configured = env.getProperty(key);
            if (configured != null && !configured.isBlank()) return configured.trim();
            return switch (tier) {
                case FAST -> "deepseek-chat";
                case STANDARD -> "deepseek-chat";
                case REASONING -> "deepseek-reasoner";
            };
        }

        @Override
        public Optional<ModelResponse> invoke(ModelRequest request) {
            if (request == null || request.prunedPayload() == null) return Optional.empty();
            String apiKey = env.getProperty("workbench.ai.openai.api-key");
            String baseUrl = env.getProperty("workbench.ai.openai.base-url");
            if (apiKey == null || apiKey.isBlank() || baseUrl == null || baseUrl.isBlank()) {
                return Optional.empty();
            }
            URI endpoint;
            try {
                URI parsed = URI.create(baseUrl.trim());
                if (!"https".equalsIgnoreCase(parsed.getScheme()) || parsed.getHost() == null) {
                    return Optional.empty();
                }
                String normalized = baseUrl.trim().endsWith("/") ? baseUrl.trim() : baseUrl.trim() + "/";
                endpoint = URI.create(normalized + "chat/completions");
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
            try {
                String model = resolveModel(request.tier());
                var body = Map.of(
                        "model", model,
                        "temperature", 0,
                        "messages", List.of(
                                Map.of("role", "system", "content",
                                        "Deterministic e-commerce workbench assistant. Cite only supplied pruned facts."),
                                Map.of("role", "user", "content", JSON.writeValueAsString(request.prunedPayload()))));
                var httpRequest = HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + apiKey.trim())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                        .build();
                try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                    var response = client.send(httpRequest, HttpResponse.BodyHandlers.ofString());
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        return Optional.empty();
                    }
                    var root = JSON.readTree(response.body());
                    var choices = root.path("choices");
                    if (!choices.isArray() || choices.isEmpty()) return Optional.empty();
                    String content = choices.get(0).path("message").path("content").asString("");
                    if (content.isBlank()) return Optional.empty();
                    int units = Math.min(request.maxUnits(), switch (request.tier()) {
                        case FAST -> 1;
                        case STANDARD -> 2;
                        case REASONING -> 3;
                    });
                    String resolvedName = name() + ":" + model;
                    if (resolvedName.length() > 64) resolvedName = resolvedName.substring(0, 64);
                    return Optional.of(new ModelResponse(resolvedName, content.strip(), Math.max(1, units)));
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            } catch (Exception e) {
                return Optional.empty();
            }
        }
    }
}
