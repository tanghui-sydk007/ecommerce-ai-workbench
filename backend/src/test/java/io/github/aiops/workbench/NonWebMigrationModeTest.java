package io.github.aiops.workbench;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.security.web.SecurityFilterChain;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Verifies that one-shot non-web migration runs ({@code --spring.main.web-application-type=none})
 * boot cleanly without failing on missing servlet {@code HttpSecurity} beans.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.flyway.enabled=false",
        "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration"
})
class NonWebMigrationModeTest {
    @Test
    void bootsWithoutServletSecurityFilterChains(@Autowired ObjectProvider<SecurityFilterChain> chains) {
        assertEquals(0L, chains.orderedStream().count());
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Indicators {
        @Bean
        HealthIndicator dbHealthIndicator() {
            return () -> Health.up().build();
        }

        @Bean
        HealthIndicator redisHealthIndicator() {
            return () -> Health.up().build();
        }
    }
}
