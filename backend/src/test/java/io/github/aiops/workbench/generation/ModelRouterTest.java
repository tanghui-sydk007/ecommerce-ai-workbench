package io.github.aiops.workbench.generation;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.aiops.workbench.generation.ModelProvider.FixedOfflineProvider;
import io.github.aiops.workbench.generation.ModelProvider.ModelRequest;
import io.github.aiops.workbench.generation.ModelProvider.ModelResponse;
import io.github.aiops.workbench.generation.ModelProvider.OpenAiCompatibleProvider;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ModelRouterTest {
    private static final String DIGEST = "a".repeat(64);

    @Test
    void fixedOfflineRoutesAllTiersDeterministicallyAndRespectsMaxUnits() {
        var router = new ModelRouter(List.of(new FixedOfflineProvider()));

        var fast = router.route(ProviderMode.FIXED_OFFLINE, new ModelRequest(
                "spec.review", "v1", ModelTier.FAST, Map.of("summary", Map.of("title", "Lamp")), DIGEST, 10));
        assertTrue(fast.response().isPresent());
        assertEquals("fixed-offline-v1", fast.resolvedProvider());
        assertEquals(1, fast.response().get().unitsUsed());
        assertNull(fast.fallbackReason());
        assertTrue(fast.response().get().outputText().contains("tier=FAST"));
        assertTrue(fast.response().get().outputText().contains("sections=summary"));

        var reasoningCapped = router.route(ProviderMode.FIXED_OFFLINE, new ModelRequest(
                "spec.review", "v1", ModelTier.REASONING, Map.of("summary", Map.of("sku", "A1")), DIGEST, 2));
        assertTrue(reasoningCapped.response().isPresent());
        assertEquals(2, reasoningCapped.response().get().unitsUsed());
    }

    @Test
    void openAiProviderFailsClosedOnMissingConfigNonHttpsAndSsrfTargets() {
        var emptyEnv = new MockEnvironment();
        var openAi = new OpenAiCompatibleProvider(emptyEnv);
        var router = new ModelRouter(List.of(new FixedOfflineProvider(), openAi));

        var missingConfig = router.route(ProviderMode.OPENAI_COMPATIBLE, new ModelRequest(
                "reply.draft", "v1", ModelTier.STANDARD, Map.of("summary", Map.of("q", "size")), DIGEST, 5));
        assertTrue(missingConfig.response().isEmpty());
        assertEquals("openai-compatible", missingConfig.resolvedProvider());
        assertNotNull(missingConfig.fallbackReason());

        for (String badUrl : List.of(
                "http://example.com/v1",
                "https://127.0.0.1/v1",
                "https://[::1]/v1",
                "https://169.254.169.254/latest",
                "https://10.0.0.5/v1",
                "https://0.1.2.3/v1",
                "https://255.255.255.255/v1",
                "https://localhost/v1",
                "https://localhost./v1",
                "https://metadata.google.internal./v1",
                "https://user:pass@api.example.com/v1",
                "https://api.example.com/v1?x=1",
                "https://api.example.com/v1#frag")) {
            assertTrue(OpenAiCompatibleProvider.validateEndpoint(badUrl).isEmpty(),
                    "Should reject unsafe endpoint: " + badUrl);
        }

        var customModelsEnv = new MockEnvironment()
                .withProperty("workbench.ai.openai.model-fast", "qwen-turbo")
                .withProperty("workbench.ai.openai.model-reasoning", "deepseek-r1");
        var customOpenAi = new OpenAiCompatibleProvider(customModelsEnv);
        assertEquals("qwen-turbo", customOpenAi.resolveModel(ModelTier.FAST));
        assertEquals("deepseek-chat", customOpenAi.resolveModel(ModelTier.STANDARD));
        assertEquals("deepseek-r1", customOpenAi.resolveModel(ModelTier.REASONING));
    }

    @Test
    void routerRejectsInvalidProviderOutputNulBytesExcessiveUnitsAndMissingProvider() {
        ModelProvider excessiveUnits = new ModelProvider() {
            @Override
            public boolean supports(ProviderMode mode) {
                return mode == ProviderMode.FIXED_OFFLINE;
            }

            @Override
            public String name() {
                return "broken-provider";
            }

            @Override
            public Optional<ModelResponse> invoke(ModelRequest request) {
                return Optional.of(new ModelResponse("broken-provider", "ok", request.maxUnits() + 5));
            }
        };

        var router = new ModelRouter(List.of(excessiveUnits));
        var invalidUnits = router.route(ProviderMode.FIXED_OFFLINE, new ModelRequest(
                "spec.review", "v1", ModelTier.FAST, Map.of("summary", Map.of("k", "v")), DIGEST, 2));
        assertTrue(invalidUnits.response().isEmpty());
        assertEquals("broken-provider", invalidUnits.resolvedProvider());
        assertTrue(invalidUnits.fallbackReason().contains("invalid output or unit count"));

        ModelProvider nulProvider = new ModelProvider() {
            @Override
            public boolean supports(ProviderMode mode) {
                return mode == ProviderMode.FIXED_OFFLINE;
            }

            @Override
            public String name() {
                return "nul-provider";
            }

            @Override
            public Optional<ModelResponse> invoke(ModelRequest request) {
                return Optional.of(new ModelResponse("   " + "x".repeat(80), "bad\u0000text", 1));
            }
        };
        var nulRouter = new ModelRouter(List.of(nulProvider));
        var nulResult = nulRouter.route(ProviderMode.FIXED_OFFLINE, new ModelRequest(
                "spec.review", "v1", ModelTier.FAST, Map.of("summary", Map.of("k", "v")), DIGEST, 2));
        assertTrue(nulResult.response().isEmpty());

        var missingMode = router.route(ProviderMode.OPENAI_COMPATIBLE, new ModelRequest(
                "spec.review", "v1", ModelTier.FAST, Map.of("summary", Map.of("k", "v")), DIGEST, 2));
        assertTrue(missingMode.response().isEmpty());
        assertEquals("none", missingMode.resolvedProvider());

        assertThrows(IllegalArgumentException.class, () -> router.route(null, null));
    }
}
