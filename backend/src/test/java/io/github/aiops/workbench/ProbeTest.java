package io.github.aiops.workbench;

import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.flyway.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"
})
class ProbeTest extends HttpContract {
    static boolean hasFrontend() {
        return ProbeTest.class.getResource("/static/index.html") != null;
    }

    @Test
    @EnabledIf("hasFrontend")
    void servesTheBuiltPageAndItsAssetsOnTheApplicationPort() throws Exception {
        var page = request("GET", "/");
        assertEquals(200, page.statusCode());
        var assets = Pattern.compile("(?:src|href)=\"(/assets/[^\"]+)\"")
                .matcher(page.body()).results().map(match -> match.group(1)).toList();
        assertTrue(assets.stream().anyMatch(asset -> asset.endsWith(".js")));
        for (String asset : assets) {
            assertEquals(200, request("GET", asset).statusCode(), asset);
        }
    }

    @Test
    void onlyTheDatabaseFailureBlocksReadiness(@Autowired Indicators indicators) throws Exception {
        assertProbe("cache", 503, "DOWN");
        assertProbe("readiness", 200, "UP");
        indicators.database = Health.down().withDetail("reason", "database offline").build();
        assertProbe("readiness", 503, "DOWN");
        assertProbe("liveness", 200, "UP");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Indicators {
        private volatile Health database = Health.up().build();

        @Bean
        HealthIndicator dbHealthIndicator() {
            return () -> database;
        }

        @Bean
        HealthIndicator redisHealthIndicator() {
            return () -> Health.down().withDetail("reason", "cache offline").build();
        }
    }
}
