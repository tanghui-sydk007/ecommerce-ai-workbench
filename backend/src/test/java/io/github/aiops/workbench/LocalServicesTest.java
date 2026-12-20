package io.github.aiops.workbench;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.assertThrows;

class LocalServicesTest {
    private final MockEnvironment env = new MockEnvironment()
            .withProperty("spring.datasource.url", "jdbc:postgresql://127.0.0.1:5432/workbench")
            .withProperty("spring.datasource.username", "runtime")
            .withProperty("spring.datasource.password", "test-runtime")
            .withProperty("spring.flyway.user", "migrator")
            .withProperty("spring.flyway.password", "test-migrator")
            .withProperty("spring.data.redis.host", "127.0.0.1")
            .withProperty("spring.data.redis.port", "6379");

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:postgresql://127.0.0.1:1/workbench", "jdbc:postgresql://127.0.0.1:65535/it_1"})
    void acceptsLocalServicesWithSeparateRoles(String url) {
        env.setProperty("spring.datasource.url", url);
        initialize();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            spring.flyway.user, runtime
            spring.flyway.user, ' Runtime '
            spring.flyway.user, ''
            spring.datasource.username, ' '
            spring.flyway.password, test-runtime
            spring.datasource.password, ''
            spring.datasource.url, jdbc:postgresql://127.0.0.1/it
            spring.datasource.url, jdbc:postgresql://127.0.0.1:0/it
            spring.datasource.url, jdbc:postgresql://127.0.0.1:65536/it
            spring.datasource.url, jdbc:postgresql://192.0.2.1:5432/it
            spring.datasource.url, jdbc:postgresql://127.0.0.1:5432/it?user=migrator
            spring.data.redis.host, 192.0.2.1
            spring.data.redis.port, 65536
            spring.flyway.url, jdbc:postgresql://192.0.2.1:5432/it
            spring.datasource.hikari.username, migrator
            spring.data.redis.url, redis://192.0.2.1:6379
            """)
    void rejectsUnsafeConfigurationBeforeContextRefresh(String key, String value) {
        env.setProperty(key, value);
        assertThrows(IllegalStateException.class, this::initialize);
    }

    private void initialize() {
        try (var context = new GenericApplicationContext()) {
            context.setEnvironment(env);
            new InfrastructureIT.LocalServices().initialize(context);
        }
    }
}
