package com.example.demo.infrastructure;

import com.example.demo.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SpringIsolationPolicyTest {
    private static final Path ROOT = Path.of("synthetic", "isolated").toAbsolutePath().normalize();

    private static SpringIsolationPolicy policy() throws SQLException {
        return new SpringIsolationPolicy(ROOT, () -> List.of("PATH", "java.version", "therapy.locale"));
    }

    private static MapPropertySource trusted(SpringIsolationPolicy policy) {
        return assertInstanceOf(MapPropertySource.class,
                policy.environment().getPropertySources().get("isolatedInfrastructure"));
    }

    @Test
    void constructsFreshRestrictedEnvironmentsAndBindsStorage() throws SQLException {
        var policy = policy();
        var environment = policy.environment();
        assertNotSame(environment, policy().environment());
        assertEquals(2, environment.getPropertySources().size());
        assertEquals(0, environment.getActiveProfiles().length);
        assertNull(environment.getProperty("java.version"));
        assertNull(environment.getProperty("PATH"));
        ConfigurationPropertySources.attach(environment);
        assertEquals(ROOT, policy.verify().root());
    }

    @Test
    void trustedSettingsAreImmutableAndContainOnlyExpectedEntries() throws SQLException {
        var settings = trusted(policy()).getSource();
        assertThrows(UnsupportedOperationException.class, () -> settings.put("spring.jpa.show-sql", "true"));
        assertEquals(15, settings.size());
        assertEquals("none", settings.get("spring.jpa.hibernate.ddl-auto"));
        assertEquals("none", settings.get("spring.jpa.properties.hibernate.hbm2ddl.auto"));
        assertEquals("false", settings.get("spring.jpa.generate-ddl"));
        for (String target : List.of("database", "scripts")) {
            assertEquals("none", settings.get("spring.jpa.properties.jakarta.persistence.schema-generation."
                    + target + ".action"));
        }
        assertEquals("never", settings.get("spring.sql.init.mode"));
        assertEquals("false", settings.get("spring.flyway.enabled"));
        assertEquals("false", settings.get("spring.liquibase.enabled"));
        assertEquals("false", settings.get("spring.jpa.show-sql"));
        assertEquals("false", settings.get("spring.jpa.properties.hibernate.show_sql"));
        assertEquals("OFF", settings.get("logging.level.org.hibernate.SQL"));
        assertEquals("OFF", settings.get("logging.level.org.hibernate.orm.jdbc.bind"));
        assertEquals("org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.DataSourceInitializationAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.JndiDataSourceAutoConfiguration,"
                + "org.springframework.boot.jdbc.autoconfigure.XADataSourceAutoConfiguration",
                settings.get("spring.autoconfigure.exclude"));
        assertEquals("false", settings.get("spring.jackson.deserialization.fail-on-null-for-primitives"));
        assertEquals(ROOT.toString(), settings.get("therapy.storage.root"));
        assertTrue(settings.keySet().stream().noneMatch(key -> key.startsWith("spring.datasource.")
                || key.startsWith("spring.config.")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DB_URL", "SPRING_DATASOURCE_PASSWORD", "spring.config.import",
            "spring.profiles.active", "spring.jpa.hibernate.ddl-auto", "SPRING_SQL_INIT_MODE",
            "spring.flyway.enabled", "spring.liquibase.enabled", "hibernate.show_sql",
            "DOCKER_HOST", "TESTCONTAINERS_HOST_OVERRIDE", "therapy.storage.root",
            "THERAPY_STORAGE_ROOT", "therapyStorageBucket", "=::"})
    void rejectsRawExternalNamesBeforeBuildingEnvironment(String name) {
        assertThrows(SQLException.class, () -> new SpringIsolationPolicy(ROOT, () -> List.of("PATH", name)));
    }

    @Test
    void windowsExceptionAppliesOnlyToTheExactEnvironmentEntry() throws SQLException {
        var keys = Set.of("=::", "PATH");
        new SpringIsolationPolicy(ROOT, () -> IsolatedPostgres.environmentKeys(keys, true));
        assertThrows(SQLException.class, () -> new SpringIsolationPolicy(ROOT,
                () -> IsolatedPostgres.environmentKeys(keys, false)));
        assertThrows(SQLException.class, () -> new SpringIsolationPolicy(ROOT,
                () -> IsolatedPostgres.environmentKeys(Set.of("=:::"), true)));
    }

    @Test
    void rechecksRawNamesEvenWhenTrustedSettingsWouldWin() throws SQLException {
        var names = new ArrayList<>(List.of("PATH"));
        var policy = new SpringIsolationPolicy(ROOT, () -> names);
        names.add("THERAPY_STORAGE_ROOT");
        assertEquals(ROOT.toString(), policy.environment().getProperty("therapy.storage.root"));
        assertThrows(SQLException.class, policy::verify);
    }

    @ParameterizedTest
    @ValueSource(strings = {"systemProperties", "systemEnvironment", "applicationConfig", "random", "custom"})
    void rejectsEvenUnrelatedAdditionalSources(String name) throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().addLast(new MapPropertySource(name, Map.of("safe", "value")));
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsShadowedSourceBehindGenuineAdapter() throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().addLast(new MapPropertySource("lower",
                Map.of("spring.jpa.hibernate.ddl-auto", "update", "therapy.storage.root", "wrong")));
        assertEquals("none", policy.environment().getProperty("spring.jpa.hibernate.ddl-auto"));
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsNonEnumerableSourceWithoutConsultingIt() throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().addFirst(new PropertySource<Object>("opaque") {
            @Override
            public Object getProperty(String name) {
                throw new AssertionError("Unexpected property lookup");
            }
        });
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsIdenticalMapUnderTrustedName() throws SQLException {
        var policy = policy();
        var source = trusted(policy);
        policy.environment().getPropertySources().replace(source.getName(),
                new MapPropertySource(source.getName(), source.getSource()));
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsImpersonatedAdapter() throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().replace("configurationProperties",
                new MapPropertySource("configurationProperties", Map.of()));
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsGenuineAdapterFromAnotherEnvironment() throws SQLException {
        var policy = policy();
        var foreign = policy().environment().getPropertySources();
        foreign.addLast(new MapPropertySource("hidden", Map.of("spring.config.import", "untrusted")));
        policy.environment().getPropertySources().replace("configurationProperties",
                foreign.get("configurationProperties"));
        assertThrows(SQLException.class, policy::verify);
    }

    @ParameterizedTest
    @ValueSource(strings = {"configurationProperties", "isolatedInfrastructure"})
    void rejectsMissingSource(String name) throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().remove(name);
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsReorderedSources() throws SQLException {
        var policy = policy();
        policy.environment().getPropertySources().addFirst(trusted(policy));
        assertThrows(SQLException.class, policy::verify);
    }

    @ParameterizedTest
    @ValueSource(strings = {"spring.jpa.hibernate.ddl-auto", "spring.sql.init.mode", "spring.flyway.enabled",
            "spring.liquibase.enabled", "spring.jpa.show-sql", "spring.autoconfigure.exclude",
            "spring.jackson.deserialization.fail-on-null-for-primitives", "therapy.storage.root"})
    void rejectsModifiedTrustedSettings(String key) throws SQLException {
        var policy = policy();
        var source = trusted(policy);
        var changed = new HashMap<>(source.getSource());
        changed.put(key, "changed");
        policy.environment().getPropertySources().replace(source.getName(),
                new MapPropertySource(source.getName(), changed));
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsActiveProfiles() throws SQLException {
        var policy = policy();
        policy.environment().setActiveProfiles("test", "dev");
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsChangedDefaultProfile() throws SQLException {
        var policy = policy();
        policy.environment().setDefaultProfiles("dev");
        assertThrows(SQLException.class, policy::verify);
    }

    @Test
    void rejectsMissingOrIncorrectStorageBinding() throws SQLException {
        var policy = policy();
        assertThrows(SQLException.class, () -> policy.verifyStorage(null));
        assertThrows(SQLException.class, () -> policy.verifyStorage(new StorageProperties(ROOT.resolve("other"))));
    }

    @Test
    void rejectsInvalidRootInputs() {
        for (Path invalid : List.of(Path.of("relative"), ROOT.getRoot(), ROOT.resolve(".."),
                ROOT.resolve("${untrusted}"))) {
            assertThrows(SQLException.class, () -> new SpringIsolationPolicy(invalid, List::of));
        }
        assertThrows(SQLException.class, () -> new SpringIsolationPolicy(null, List::of));
    }
}
