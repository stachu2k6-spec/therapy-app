package com.example.demo.infrastructure;

import com.example.demo.StorageProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.FactoryBean;
import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.hibernate.autoconfigure.HibernateProperties;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.jdbc.init.DataSourceScriptDatabaseInitializer;
import org.springframework.boot.jpa.autoconfigure.JpaProperties;
import org.springframework.context.annotation.AnnotationConfigUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.datasource.init.DataSourceInitializer;
import org.springframework.jdbc.datasource.init.DatabasePopulator;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolatedSpringConfigurationTest {
    private final GenericApplicationContext context = new GenericApplicationContext();
    private final DefaultListableBeanFactory factory = context.getDefaultListableBeanFactory();
    private final VerifiedDataSource source = mock(VerifiedDataSource.class);
    private final List<String> keys = new ArrayList<>();
    private SpringIsolationPolicy policy;
    private int ordinaryCalls;
    private int competingCalls;

    @BeforeEach
    void prepare() throws SQLException {
        policy = new SpringIsolationPolicy(Path.of("synthetic", "owned").toAbsolutePath().normalize(),
                () -> keys);
        context.setEnvironment(policy.environment());
        context.registerBean("ordinary", Object.class, () -> {
            ordinaryCalls++;
            return new Object();
        });
    }

    @AfterEach
    void close() {
        context.close();
        assertEquals(0, competingCalls);
        verifyNoInteractions(source);
    }

    private IsolatedSpringConfiguration install() {
        return new IsolatedSpringConfiguration(context, policy, source);
    }

    private void compete(String name) {
        context.registerBean(name, DataSource.class, () -> {
            competingCalls++;
            throw new AssertionError("Competing datasource supplier executed");
        });
    }

    private void duringProcessing(Runnable change) {
        context.addBeanFactoryPostProcessor((BeanDefinitionRegistryPostProcessor) registry -> change.run());
    }

    @Test
    void registersExactSingletonWithoutTakingOwnership() throws SQLException {
        var guard = install();
        assertFalse(factory.isAllowBeanDefinitionOverriding());
        assertFalse(factory.containsBeanDefinition("dataSource"));
        assertSame(source, factory.getSingleton("dataSource"));
        guard.beforeRefresh();
        context.refresh();
        guard.afterRefresh();
        assertEquals(1, ordinaryCalls);
        assertSame(source, context.getBean("dataSource", DataSource.class));
        assertSame(source, context.getBean(DataSource.class));
        context.close();
        verifyNoInteractions(source);
    }

    @Test
    void acceptsTrustedBootBindingsWithoutChangingExclusions() {
        install();
        var binder = Binder.get(policy.environment());
        var jpa = binder.bind("spring.jpa", JpaProperties.class).get();
        var hibernate = binder.bind("spring.jpa.hibernate", HibernateProperties.class).get();
        factory.registerSingleton("boundJpa", jpa);
        factory.registerSingleton("boundHibernate", hibernate);
        var customizer = factory.getBean(HibernatePropertiesCustomizer.class);
        var settings = new java.util.HashMap<String, Object>(jpa.getProperties());
        customizer.customize(settings);
        assertEquals("none", settings.get("hibernate.hbm2ddl.auto"));
        assertEquals("none", settings.get("jakarta.persistence.schema-generation.database.action"));
        assertEquals("none", settings.get("jakarta.persistence.schema-generation.scripts.action"));
        assertEquals(4, policy.environment().getRequiredProperty("spring.autoconfigure.exclude").split(",").length);
    }

    @Test
    void acceptsActualStorageBindingAndJpaIdentity() throws SQLException {
        var storage = policy.verify();
        var guard = prepareApplication(storage);
        guard.verifyApplication();
        assertEquals(storage.root().resolve("patients"), storage.patientDirectory());
        assertTrue(storage.resourceLocation().endsWith("/"));
    }

    private IsolatedSpringConfiguration prepareApplication(StorageProperties storage) throws SQLException {
        var guard = install();
        var jpa = new OfflineJpa(factory, source);
        factory.registerSingleton("storage", storage);
        context.registerBean("mockJpaBootstrap", Object.class, () -> {
            jpa.initialize(jpa.customize());
            return new Object();
        });
        guard.beforeRefresh();
        context.refresh();
        guard.afterRefresh();
        return guard;
    }

    @ParameterizedTest
    @ValueSource(strings = {"root", "unnormalized", "patients", "uri", "trailingSlash"})
    void rejectsInconsistentStorage(String change) throws SQLException {
        var expected = policy.verify();
        var storage = mock(StorageProperties.class);
        when(storage.root()).thenReturn(expected.root());
        when(storage.patientDirectory()).thenReturn(expected.patientDirectory());
        when(storage.resourceLocation()).thenReturn(expected.resourceLocation());
        switch (change) {
            case "root" -> when(storage.root()).thenReturn(expected.root().resolve("other"));
            case "unnormalized" -> when(storage.root()).thenReturn(expected.root().resolve("child/.."));
            case "patients" -> when(storage.patientDirectory()).thenReturn(expected.root().resolve("other"));
            case "uri" -> when(storage.resourceLocation()).thenReturn(expected.resourceLocation() + "other/");
            case "trailingSlash" -> when(storage.resourceLocation()).thenReturn(
                    expected.resourceLocation().substring(0, expected.resourceLocation().length() - 1));
            default -> fail(change);
        }
        var guard = prepareApplication(storage);
        assertThrows(SQLException.class, guard::verifyApplication);
    }

    @ParameterizedTest
    @ValueSource(classes = {DataSourceScriptDatabaseInitializer.class, DataSourceInitializer.class,
            DatabasePopulator.class, HibernatePropertiesCustomizer.class})
    void rejectsUnexpectedInfrastructureByTypeWithoutInstantiation(Class<?> type) throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> context.registerBean("unexpected", type, () -> {
            competingCalls++;
            throw new AssertionError("Unexpected infrastructure creation");
        }));
        assertThrows(IllegalStateException.class, context::refresh);
        assertEquals(0, ordinaryCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"flyway", "flywayInitializer", "liquibase", "dataSourceScriptDatabaseInitializer"})
    void rejectsOpaqueInitializerWithReservedName(String name) throws SQLException {
        var guard = install();
        context.registerBean(name, Object.class, () -> {
            competingCalls++;
            throw new AssertionError("Unexpected initializer creation");
        });
        assertThrows(IllegalStateException.class, guard::beforeRefresh);
        assertEquals(0, ordinaryCalls);
    }

    @Test
    void rejectsParentContext() {
        try (var parent = new GenericApplicationContext()) {
            context.setParent(parent);
            assertThrows(IllegalStateException.class, this::install);
            assertFalse(factory.containsSingleton("dataSource"));
        }
    }

    @Test
    void rejectsParentFactoryWithoutParentContext() {
        factory.setParentBeanFactory(new DefaultListableBeanFactory());
        assertThrows(IllegalStateException.class, this::install);
    }

    @Test
    void rejectsPreexistingReservedDefinition() {
        compete("dataSource");
        assertThrows(IllegalStateException.class, this::install);
    }

    @Test
    void rejectsPreexistingReservedSingleton() {
        factory.registerSingleton("dataSource", source);
        assertThrows(IllegalStateException.class, this::install);
    }

    @Test
    void rejectsReservedAlias() {
        factory.registerAlias("other", "dataSource");
        assertThrows(IllegalStateException.class, this::install);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dataSource", "other"})
    void rejectsCompetingDefinitionsBeforeRefresh(String name) {
        var guard = install();
        compete(name);
        assertThrows(IllegalStateException.class, guard::beforeRefresh);
        assertEquals(0, ordinaryCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"dataSource", "other"})
    void rejectsDefinitionsAddedByRegistryProcessor(String name) throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> compete(name));
        assertThrows(IllegalStateException.class, context::refresh);
        assertTrue(factory.containsBeanDefinition(name));
        assertEquals(0, ordinaryCalls);
    }

    // Lite configuration is registered explicitly, without a component stereotype.
    static class AdditionalBeans {
        @Bean
        DataSource competingSource() {
            throw new AssertionError("Competing @Bean method executed");
        }
    }

    @Test
    void rejectsBeanMethodDiscoveredByConfigurationClassProcessing() throws SQLException {
        var guard = install();
        AnnotationConfigUtils.registerAnnotationConfigProcessors(context);
        context.registerBean(AdditionalBeans.class);
        guard.beforeRefresh();
        assertFalse(factory.containsBeanDefinition("competingSource"));
        assertThrows(IllegalStateException.class, context::refresh);
        assertTrue(factory.containsBeanDefinition("competingSource"));
        assertEquals(0, ordinaryCalls);
    }

    @Test
    void rejectsReplacementSingletonDuringProcessing() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(this::replace);
        assertThrows(IllegalStateException.class, context::refresh);
        assertEquals(0, ordinaryCalls);
    }

    private void replace() {
        factory.destroySingleton("dataSource");
        factory.registerSingleton("dataSource", mock(VerifiedDataSource.class));
    }

    @Test
    void rejectsReenabledOverriding() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> factory.setAllowBeanDefinitionOverriding(true));
        assertThrows(IllegalStateException.class, context::refresh);
        assertEquals(0, ordinaryCalls);
    }

    @ParameterizedTest
    @ValueSource(strings = {"external", "profile", "shadowed"})
    void revalidatesConfigurationDuringProcessing(String change) throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> {
            switch (change) {
                case "external" -> keys.add("SPRING_DATASOURCE_URL");
                case "profile" -> context.getEnvironment().setActiveProfiles("dev");
                case "shadowed" -> context.getEnvironment().getPropertySources().addLast(
                        new MapPropertySource("lower", Map.of("therapy.storage.root", "wrong")));
                default -> fail(change);
            }
        });
        var error = assertThrows(BeanDefinitionStoreException.class, context::refresh);
        assertInstanceOf(SQLException.class, error.getCause());
        assertEquals(0, ordinaryCalls);
    }

    @Test
    void rejectsLazyPrototypeWithoutCallingSupplier() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> {
            compete("prototype");
            var definition = factory.getBeanDefinition("prototype");
            definition.setScope("prototype");
            definition.setLazyInit(true);
        });
        assertThrows(IllegalStateException.class, context::refresh);
        assertEquals(0, ordinaryCalls);
    }

    @Test
    void rejectsDeclaredFactoryProductWithoutConstructingFactory() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        duringProcessing(() -> context.registerBean("factory", FactoryBean.class, () -> {
            competingCalls++;
            throw new AssertionError("Unexpected FactoryBean construction");
        }, definition -> definition.setAttribute(FactoryBean.OBJECT_TYPE_ATTRIBUTE, DataSource.class)));
        assertThrows(IllegalStateException.class, context::refresh);
        assertEquals(0, ordinaryCalls);
    }

    static class LazyFactory implements FactoryBean<String> {
        @Override
        public String getObject() {
            throw new AssertionError("Unexpected factory product");
        }

        @Override
        public Class<?> getObjectType() {
            return String.class;
        }
    }

    @Test
    void doesNotInitializeLazyFactoryBeans() throws SQLException {
        var guard = install();
        context.registerBean("lazy", LazyFactory.class, () -> {
            throw new AssertionError("Unexpected FactoryBean construction");
        }, definition -> definition.setLazyInit(true));
        guard.beforeRefresh();
        context.refresh();
        guard.afterRefresh();
        assertFalse(factory.containsSingleton("lazy"));
    }

    @Test
    void rejectsMissingProcessorExecution() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        context.getBeanFactoryPostProcessors().clear();
        context.refresh();
        assertThrows(IllegalStateException.class, guard::afterRefresh);
    }

    @Test
    void detectsPostRefreshReplacement() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        context.refresh();
        replace();
        assertThrows(IllegalStateException.class, guard::afterRefresh);
    }

    @Test
    void detectsAdditionalPostRefreshSingleton() throws SQLException {
        var guard = install();
        guard.beforeRefresh();
        context.refresh();
        factory.registerSingleton("second", mock(DataSource.class));
        assertThrows(IllegalStateException.class, guard::afterRefresh);
    }
}
