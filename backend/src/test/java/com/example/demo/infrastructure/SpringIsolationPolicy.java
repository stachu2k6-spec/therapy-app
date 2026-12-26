package com.example.demo.infrastructure;

import com.example.demo.StorageProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;
import org.springframework.web.context.support.StandardServletEnvironment;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.Map;

import static java.util.Map.entry;

final class SpringIsolationPolicy {
    private static final String STORAGE = "therapy.storage.root";
    private final Path root;
    private final IsolationPolicy.ExternalKeys external;
    private final StandardServletEnvironment environment;
    private final MapPropertySource trusted;
    private final PropertySource<?> adapter;

    // The caller owns temporary directory creation and filesystem verification.
    static SpringIsolationPolicy create(Path verifiedRoot) throws SQLException {
        return new SpringIsolationPolicy(verifiedRoot, IsolatedPostgres::externalKeys);
    }

    SpringIsolationPolicy(Path verifiedRoot, IsolationPolicy.ExternalKeys external) throws SQLException {
        IsolationPolicy.checkExternalKeys(external.names());
        require(verifiedRoot != null && verifiedRoot.isAbsolute() && verifiedRoot.getParent() != null
                && verifiedRoot.equals(verifiedRoot.normalize()) && !verifiedRoot.toString().contains("${"));
        this.root = verifiedRoot;
        this.external = external;
        environment = new StandardServletEnvironment() {
            @Override
            protected void customizePropertySources(MutablePropertySources sources) {
                // Never install servlet, JNDI, JVM or OS sources, even temporarily.
            }
        };
        trusted = new MapPropertySource("isolatedInfrastructure", settings(root));
        environment.getPropertySources().addLast(trusted);
        ConfigurationPropertySources.attach(environment);
        adapter = environment.getPropertySources().get("configurationProperties");
        verifyEnvironment();
    }

    private static Map<String, Object> settings(Path root) {
        return Map.ofEntries(
                entry("spring.jpa.hibernate.ddl-auto", "none"),
                entry("spring.jpa.properties.hibernate.hbm2ddl.auto", "none"),
                entry("spring.jpa.generate-ddl", "false"),
                entry("spring.jpa.properties.jakarta.persistence.schema-generation.database.action", "none"),
                entry("spring.jpa.properties.jakarta.persistence.schema-generation.scripts.action", "none"),
                entry("spring.sql.init.mode", "never"),
                entry("spring.flyway.enabled", "false"),
                entry("spring.liquibase.enabled", "false"),
                entry("spring.jpa.show-sql", "false"),
                entry("spring.jpa.properties.hibernate.show_sql", "false"),
                entry("logging.level.org.hibernate.SQL", "OFF"),
                entry("logging.level.org.hibernate.orm.jdbc.bind", "OFF"),
                entry("spring.autoconfigure.exclude",
                        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration,"
                        + "org.springframework.boot.jdbc.autoconfigure.JndiDataSourceAutoConfiguration,"
                        + "org.springframework.boot.jdbc.autoconfigure.XADataSourceAutoConfiguration"),
                entry("spring.jackson.deserialization.fail-on-null-for-primitives", "false"),
                entry(STORAGE, root.toString()));
    }

    StandardServletEnvironment environment() {
        return environment;
    }

    StorageProperties verify() throws SQLException {
        IsolationPolicy.checkExternalKeys(external.names());
        return verifyEnvironment();
    }

    private StorageProperties verifyEnvironment() throws SQLException {
        // Check the entire backing chain by identity before any profile lookup or binding.
        var sources = environment.getPropertySources();
        require(adapter != null && sources.size() == 2);
        var iterator = sources.iterator();
        require(iterator.next() == adapter && iterator.next() == trusted);
        require(environment.getActiveProfiles().length == 0
                && Arrays.equals(environment.getDefaultProfiles(), new String[]{"default"}));
        var expected = settings(root);
        require(expected.equals(trusted.getSource()));
        for (var setting : expected.entrySet()) {
            require(setting.getValue().equals(environment.getProperty(setting.getKey())));
        }
        var storage = Binder.get(environment).bind("therapy.storage", StorageProperties.class)
                .orElseThrow(() -> new SQLException("Missing isolated storage binding"));
        verifyStorage(storage);
        return storage;
    }

    void verifyStorage(StorageProperties storage) throws SQLException {
        require(storage != null && root.equals(storage.root()));
    }

    private static void require(boolean valid) throws SQLException {
        if (!valid) {
            throw new SQLException("Spring isolation evidence rejected");
        }
    }
}
