package io.github.aiops.workbench;

import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ContextConfiguration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ContextConfiguration(initializers = InfrastructureIT.LocalServices.class)
public class InfrastructureIT extends HttpContract {
    public static class LocalServices implements ApplicationContextInitializer<ConfigurableApplicationContext> {
        private static final Pattern POSTGRES = Pattern.compile(
                "jdbc:postgresql://127\\.0\\.0\\.1:([1-9][0-9]{0,4})/[a-zA-Z0-9_-]+");

        @Override
        public void initialize(ConfigurableApplicationContext context) {
            var env = context.getEnvironment();
            var runtimeUser = env.getRequiredProperty("spring.datasource.username").strip();
            var migrationUser = env.getRequiredProperty("spring.flyway.user").strip();
            var runtimePassword = env.getRequiredProperty("spring.datasource.password");
            var migrationPassword = env.getRequiredProperty("spring.flyway.password");
            if (runtimeUser.isEmpty() || migrationUser.isEmpty() || runtimeUser.equalsIgnoreCase(migrationUser)
                    || runtimePassword.isBlank() || migrationPassword.isBlank() || runtimePassword.equals(migrationPassword)) {
                throw new IllegalStateException("Integration tests require separate application and migration credentials");
            }
            var postgres = POSTGRES.matcher(env.getRequiredProperty("spring.datasource.url"));
            var host = env.getRequiredProperty("spring.data.redis.host");
            var port = env.getRequiredProperty("spring.data.redis.port");
            if (!postgres.matches() || Integer.parseInt(postgres.group(1)) > 65535
                    || !host.equals("127.0.0.1") || !port.matches("[1-9][0-9]{0,4}") || Integer.parseInt(port) > 65535
                    || env.containsProperty("spring.flyway.url")
                    || env.containsProperty("spring.datasource.hikari.jdbc-url")
                    || env.containsProperty("spring.datasource.hikari.username")
                    || env.containsProperty("spring.datasource.hikari.password")
                    || env.containsProperty("spring.datasource.jndi-name")
                    || env.containsProperty("spring.data.redis.url")
                    || env.containsProperty("spring.data.redis.cluster.nodes")
                    || env.containsProperty("spring.data.redis.sentinel.master")) {
                throw new IllegalStateException("Integration tests require isolated services on 127.0.0.1 with explicit ports");
            }
        }
    }

    @Test
    void databaseAndCacheAreAvailable() throws Exception {
        assertProbe("liveness", 200, "UP");
        assertProbe("readiness", 200, "UP");
        assertProbe("cache", 200, "UP");
    }

    @Test
    void migrationIsAppliedAndVisibleToRuntime(@Autowired Flyway flyway, @Autowired JdbcClient jdbc) {
        assertTrue(Arrays.stream(flyway.info().applied()).anyMatch(migration ->
                MigrationVersion.fromVersion("1").equals(migration.getVersion())
                        && migration.getState() == MigrationState.SUCCESS));
        assertEquals(1, jdbc.sql("select 1").query(Integer.class).single());
        assertTrue(jdbc.sql("select exists (select 1 from pg_extension where extname = 'btree_gist')")
                .query(Boolean.class).single());
    }

    @Test
    void separateRuntimeRoleCannotCreateObjectsOrBypassPolicies(
            @Autowired Environment env, @Autowired JdbcClient jdbc, @Autowired Flyway flyway) {
        var migration = JdbcClient.create(flyway.getConfiguration().getDataSource());
        assertEquals(env.getRequiredProperty("spring.flyway.user"),
                migration.sql("select current_user").query(String.class).single());
        assertEquals(env.getRequiredProperty("spring.datasource.username"),
                jdbc.sql("select current_user").query(String.class).single());
        assertFalse(jdbc.sql("""
                select rolsuper or rolbypassrls or has_schema_privilege('public', 'CREATE')
                       or has_database_privilege(current_database(), 'CREATE')
                from pg_roles where rolname = current_user
                """).query(Boolean.class).single());
    }

    @Test
    void cacheRoundTripHasABoundedLifetime(@Autowired StringRedisTemplate redis) {
        String key = "workbench:it:" + UUID.randomUUID();
        var lifetime = Duration.ofSeconds(15);
        assertEquals(Boolean.TRUE, redis.opsForValue().setIfAbsent(key, "ready", lifetime));
        assertEquals("ready", redis.opsForValue().get(key));
        Long remaining = redis.getExpire(key, TimeUnit.MILLISECONDS);
        assertTrue(remaining != null && remaining > 0 && remaining <= lifetime.toMillis());
    }
}
