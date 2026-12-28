import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Event;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.api.migration.JavaMigration;
import org.flywaydb.core.api.resolver.MigrationResolver;
import org.flywaydb.core.internal.callback.SqlScriptCallbackFactory;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resolver.sql.SqlMigrationResolver;
import org.flywaydb.core.internal.resource.ResourceNameParser;
import org.flywaydb.core.internal.scanner.Scanner;
import org.flywaydb.database.postgresql.PostgreSQLDatabaseType;

/** Inspect only. Both directory and nested JAR launches use the same Flyway resolver. */
class MigrationInventory {
    // Same exact keys as the source check. Without its input no datasource setting is accepted.
    private static final Set<String> DATASOURCE_TIMEOUTS =
            Set.of(System.getProperty("preview.datasourceTimeouts", "").split(","));

    private static void require(boolean ok) {
        if (!ok) throw new IllegalArgumentException("Unconfirmed migration inventory");
    }

    public static void main(String[] args) throws Exception {
        require(args.length == 3);
        verify(List.of(Path.of(args[0]).toUri().toURL()), args);
    }

    static void verify(List<URL> roots, String[] args) throws Exception {
        require(Runtime.version().feature() == 21);
        try (var resources = new URLClassLoader(roots.toArray(URL[]::new), ClassLoader.getSystemClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                throw new ClassNotFoundException(name);
            }
        }) {
            checkSettings(resources, "application.properties");
            checkSettings(resources, "application-demo.properties");
            inspect(resources, args[1]);
            inspect(resources, args[1], args[2]);
        }
    }

    private static void checkSettings(ClassLoader loader, String file) throws Exception {
        var settings = new Properties();
        try (var in = loader.getResourceAsStream(file)) {
            settings.load(in);
        }
        boolean base = file.equals("application.properties");
        if (base) require(settings.containsKey("spring.flyway.placeholders.runtimeRole"));
        for (var key : settings.stringPropertyNames()) {
            var normalized = key.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]", "");
            if (normalized.startsWith("springflyway")) {
                var value = settings.getProperty(key);
                require((base && key.equals("spring.flyway.placeholders.runtimeRole")
                        && value.equals("${spring.datasource.username}"))
                        || (file.equals("application-demo.properties")
                        && key.equals("spring.flyway.out-of-order") && value.equals("true")));
            }
            if (normalized.startsWith("springdatasource")) require(DATASOURCE_TIMEOUTS.contains(key));
            require(!normalized.startsWith("springconfig") && !normalized.startsWith("springprofiles")
                    && !normalized.startsWith("springsqlinit") && !normalized.startsWith("springautoconfigureexclude"));
        }
    }

    private static void inspect(ClassLoader loader, String... locations) throws Exception {
        var config = new FluentConfiguration(loader).locations(locations);
        var scanner = new Scanner<JavaMigration>(JavaMigration.class, config, config.getLocations());
        var parsing = new ParsingContext();
        var factory = new PostgreSQLDatabaseType().createSqlScriptFactory(config, parsing);
        var resolver = new SqlMigrationResolver(scanner, null, factory, config, parsing);
        var context = new MigrationResolver.Context(config, scanner, factory, null, null);
        var versions = new TreeSet<MigrationVersion>();
        var scripts = new HashMap<String, String>();
        for (var m : resolver.resolveMigrations(context)) {
            require(m.isVersioned() && versions.add(m.getVersion()));
            require(scripts.put(m.getPhysicalLocation(), m.getScript()) == null);
        }
        var callbacks = new SqlScriptCallbackFactory<Event>(scanner, null, factory, config,
                id -> Optional.ofNullable(Event.fromId(id))).getCallbacks();
        var names = new ResourceNameParser(config);
        int events = 0;
        for (var r : scanner.getResources("", config.getSqlMigrationSuffixes())) {
            var parsed = names.parse(r.getFilename());
            require(parsed.isValid());
            if (Event.fromId(parsed.getPrefix()) != null) {
                events++;
            } else {
                require(r.getRelativePath().equals(scripts.remove(r.getAbsolutePathOnDisk())));
            }
            try (var in = loader.getResourceAsStream(r.getAbsolutePath())) {
                var digest = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
                System.out.println(HexFormat.of().formatHex(digest) + "  " + r.getAbsolutePath());
            }
        }
        require(scripts.isEmpty() && events == callbacks.size());
        System.out.println("END");
    }
}
