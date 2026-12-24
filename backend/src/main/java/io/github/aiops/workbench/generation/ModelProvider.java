package io.github.aiops.workbench.generation;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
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
     * Fails closed to {@link Optional#empty()} when unconfigured, non-HTTPS, private/loopback host, or unreachable.
     */
    @Component
    final class OpenAiCompatibleProvider implements ModelProvider {
        private static final JsonMapper JSON = JsonMapper.builder().build();
        private static final int MAX_RESPONSE_BYTES = 256 * 1024;
        private final Environment env;
        private final HttpClient client;

        OpenAiCompatibleProvider(Environment env) {
            this.env = env;
            this.client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(5))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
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

        static Optional<URI> validateEndpoint(String baseUrl) {
            if (baseUrl == null || baseUrl.isBlank()) return Optional.empty();
            try {
                URI parsed = URI.create(baseUrl.trim());
                if (!"https".equalsIgnoreCase(parsed.getScheme())) return Optional.empty();
                String host = parsed.getHost();
                if (host == null || host.isBlank()) return Optional.empty();
                if (parsed.getRawUserInfo() != null || parsed.getRawQuery() != null
                        || parsed.getRawFragment() != null) {
                    return Optional.empty();
                }
                if (isBlockedHost(host)) return Optional.empty();
                String normalized = baseUrl.trim().endsWith("/") ? baseUrl.trim() : baseUrl.trim() + "/";
                return Optional.of(URI.create(normalized + "chat/completions"));
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }

        private static boolean isBlockedHost(String host) {
            String lower = host.toLowerCase(Locale.ROOT);
            while (lower.endsWith(".")) {
                lower = lower.substring(0, lower.length() - 1);
            }
            if (lower.isEmpty() || lower.equals("localhost") || lower.endsWith(".localhost")
                    || lower.endsWith(".local") || lower.endsWith(".internal")) {
                return true;
            }
            try {
                InetAddress[] resolved = InetAddress.getAllByName(lower);
                if (resolved.length == 0) return true;
                for (InetAddress addr : resolved) {
                    if (addr.isAnyLocalAddress() || addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || addr.isSiteLocalAddress() || addr.isMulticastAddress()) {
                        return true;
                    }
                    byte[] raw = addr.getAddress();
                    // Reject IPv6 Unique Local Addresses (fc00::/7), IPv4 0.0.0.0/8, CGNAT (100.64.0.0/10), and 240.0.0.0/4.
                    if (raw.length == 16 && (raw[0] & 0xfe) == 0xfc) return true;
                    if (raw.length == 4) {
                        int first = raw[0] & 0xff;
                        if (first == 0 || (first & 0xf0) == 240) return true;
                        if (first == 100 && (raw[1] & 0xc0) == 64) return true;
                    }
                }
                return false;
            } catch (Exception e) {
                return true;
            }
        }

        @Override
        public Optional<ModelResponse> invoke(ModelRequest request) {
            if (request == null || request.prunedPayload() == null) return Optional.empty();
            String apiKey = env.getProperty("workbench.ai.openai.api-key");
            String baseUrl = env.getProperty("workbench.ai.openai.base-url");
            if (apiKey == null || apiKey.isBlank()) return Optional.empty();
            var endpoint = validateEndpoint(baseUrl);
            if (endpoint.isEmpty()) return Optional.empty();
            try {
                String model = resolveModel(request.tier());
                var body = Map.of(
                        "model", model,
                        "temperature", 0,
                        "messages", List.of(
                                Map.of("role", "system", "content",
                                        "Deterministic e-commerce workbench assistant. Cite only supplied pruned facts."),
                                Map.of("role", "user", "content", JSON.writeValueAsString(request.prunedPayload()))));
                var httpRequest = HttpRequest.newBuilder(endpoint.get())
                        .timeout(Duration.ofSeconds(15))
                        .header("Authorization", "Bearer " + apiKey.trim())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                        .build();
                var response = client.send(httpRequest, HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    if (response.statusCode() < 200 || response.statusCode() >= 300) {
                        return Optional.empty();
                    }
                    String rawBody = readBoundedUtf8(in, MAX_RESPONSE_BYTES);
                    if (rawBody == null) return Optional.empty();
                    var root = JSON.readTree(rawBody);
                    var choices = root.path("choices");
                    if (!choices.isArray() || choices.isEmpty()) return Optional.empty();
                    String content = choices.get(0).path("message").path("content").asString("");
                    if (content.isBlank() || content.indexOf('\u0000') >= 0) return Optional.empty();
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

        private static String readBoundedUtf8(InputStream in, int maxBytes) throws Exception {
            var out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }
}
