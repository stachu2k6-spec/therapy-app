package com.example.demo.infrastructure;

import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.hibernate.autoconfigure.HibernateSettings;
import org.springframework.core.Ordered;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolatedHibernateTest {
    private final DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
    private final VerifiedDataSource source = mock(VerifiedDataSource.class);
    private final OfflineJpa jpa = new OfflineJpa(factory, source);
    private IsolatedHibernate guard;

    @BeforeEach
    void install() {
        guard = new IsolatedHibernate(factory);
    }

    @Test
    void restoresBootOmissionAndPreservesJdbcMetadataAccess() {
        var input = jpa.jpa.getProperties();
        input.put("hibernate.boot.allow_jdbc_metadata_access", "true");
        input.put("hibernate.hbm2ddl.jdbc_metadata_extraction_strategy", "grouped");
        var before = jpa.hibernate.determineHibernateProperties(input, new HibernateSettings());
        assertFalse(before.containsKey("hibernate.hbm2ddl.auto"));
        var result = jpa.customize();
        assertEquals(Ordered.LOWEST_PRECEDENCE, guard.getOrder());
        input.forEach((key, value) -> assertEquals(value, result.get(key)));
        jpa.initialize(result);
        guard.verifyJpa(source);
        verifyNoInteractions(source);
    }

    @ParameterizedTest
    @ValueSource(strings = {"hibernate.hbm2ddl.auto", "jakarta.persistence.schema-generation.database.action",
            "jakarta.persistence.schema-generation.scripts.action"})
    void rejectsMissingBoundAction(String key) {
        jpa.jpa.getProperties().remove(key);
        assertThrows(IllegalStateException.class, jpa::customize);
    }

    @ParameterizedTest
    @ValueSource(strings = {"hibernate.hbm2ddl.auto", "jakarta.persistence.schema-generation.database.action",
            "jakarta.persistence.schema-generation.scripts.action"})
    void requiresEveryActionInFinalMap(String key) {
        var settings = jpa.customize();
        settings.remove(key);
        assertRejectedBeforeInitialization(settings);
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "create-drop", "drop", "update", "validate", "", " NONE "})
    void rejectsUnsafeHibernateActions(String action) {
        var settings = new HashMap<String, Object>(jpa.jpa.getProperties());
        settings.put("hibernate.hbm2ddl.auto", action);
        assertThrows(IllegalStateException.class, () -> guard.customize(settings));
        assertEquals(action, settings.get("hibernate.hbm2ddl.auto"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jakarta.persistence.schema-generation.database.action",
            "jakarta.persistence.schema-generation.scripts.action",
            "jakarta.persistence.schema-generation.database.action.orm",
            "hibernate.hbm2ddl.auto.orm", "javax.persistence.schema-generation.database.action",
            "javax.persistence.schema-generation.scripts.action", "jakarta.persistence.sql-load-script-source",
            "jakarta.persistence.create-database-schemas", "hibernate.hbm2ddl.import_files",
            "hibernate.hbm2ddl.create_namespaces", "hibernate.schema_management_tool",
            "hibernate.query.mutation_strategy.persistent.create_tables"})
    void rejectsConflictsAndAlternativeSchemaControls(String key) {
        jpa.jpa.getProperties().put(key, "create");
        assertThrows(IllegalStateException.class, jpa::customize);
    }

    @Test
    void rejectsMissingBootDdlSetting() {
        jpa.hibernate.setDdlAuto(null);
        assertThrows(IllegalStateException.class, jpa::customize);
    }

    @Test
    void rejectsBootDdlConflictEvenWhenNativeNoneWins() {
        jpa.hibernate.setDdlAuto("update");
        assertThrows(IllegalStateException.class, jpa::customize);
    }

    @Test
    void rejectsJpaGenerateDdl() {
        jpa.jpa.setGenerateDdl(true);
        assertThrows(IllegalStateException.class, jpa::customize);
    }

    @Test
    void rejectsSkippedCustomizerBeforeInitialization() {
        assertRejectedBeforeInitialization(new HashMap<>(jpa.jpa.getProperties()));
    }

    @Test
    void catchesLaterOverwriteBeforeInitialization() {
        HibernatePropertiesCustomizer later = settings -> settings.put("hibernate.hbm2ddl.auto", "update");
        var result = jpa.hibernate.determineHibernateProperties(jpa.jpa.getProperties(),
                new HibernateSettings().hibernatePropertiesCustomizers(List.of(guard, later)));
        assertEquals("update", result.get("hibernate.hbm2ddl.auto"));
        assertRejectedBeforeInitialization(result);
    }

    private void assertRejectedBeforeInitialization(Map<String, Object> settings) {
        assertThrows(IllegalStateException.class, () -> jpa.initialize(settings));
        verify(jpa.builder, never()).afterPropertiesSet();
        verifyNoInteractions(source);
    }

    @Test
    void rejectsOtherCustomizerEvenWithSameOrder() {
        factory.registerSingleton("another", (HibernatePropertiesCustomizer) settings -> fail("Unexpected invocation"));
        assertThrows(IllegalStateException.class, guard::verifyDefinitions);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "extra", "closed", "nullSource", "otherSource", "noInfo", "replacement"})
    void rejectsUnexpectedJpaEvidence(String change) {
        jpa.initialize(jpa.customize());
        var info = (EntityManagerFactoryInfo) jpa.emf;
        switch (change) {
            case "missing" -> factory.destroySingleton("entityManagerFactory");
            case "extra" -> factory.registerSingleton("additional", mock(EntityManagerFactory.class));
            case "closed" -> when(jpa.emf.isOpen()).thenReturn(false);
            case "nullSource" -> when(info.getDataSource()).thenReturn(null);
            case "otherSource" -> {
                var other = mock(VerifiedDataSource.class);
                when(info.getDataSource()).thenReturn(other);
            }
            case "noInfo", "replacement" -> {
                var other = mock(EntityManagerFactory.class);
                when(other.isOpen()).thenReturn(true);
                if (change.equals("noInfo")) {
                    when(jpa.builder.getObject()).thenReturn(other);
                }
                factory.destroySingleton("entityManagerFactory");
                factory.registerSingleton("entityManagerFactory", other);
            }
            default -> fail(change);
        }
        assertThrows(IllegalStateException.class, () -> guard.verifyJpa(source));
        verifyNoInteractions(source);
    }
}
