package com.example.demo.infrastructure;

import com.example.demo.StorageProperties;
import org.springframework.beans.factory.BeanDefinitionStoreException;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Objects;

// Programmatic only: no component stereotype, configuration annotation or @Bean methods.
final class IsolatedSpringConfiguration {
    private static final String NAME = "dataSource";
    private final ConfigurableApplicationContext context;
    private final SpringIsolationPolicy policy;
    private final VerifiedDataSource source;
    private final DefaultListableBeanFactory factory;
    private final IsolatedHibernate hibernate;
    private boolean checkedBeforeInstantiation;

    IsolatedSpringConfiguration(ConfigurableApplicationContext context, SpringIsolationPolicy policy,
                                VerifiedDataSource source) {
        this.context = context;
        this.policy = policy;
        this.source = Objects.requireNonNull(source);
        if (context.isActive() || context.getParent() != null
                || !(context.getBeanFactory() instanceof DefaultListableBeanFactory beans)
                || beans.getParentBeanFactory() != null || beans.isBeanNameInUse(NAME)) {
            throw new IllegalStateException("Expected an unrefreshed, independent factory with dataSource available");
        }
        factory = beans;
        factory.setAllowBeanDefinitionOverriding(false);
        // Manual singletons have no Spring destruction callback. Only the fixture closes this object.
        factory.registerSingleton(NAME, source);
        hibernate = new IsolatedHibernate(factory);
    }

    void beforeRefresh() throws SQLException {
        verify();
        // A regular programmatic BFPP runs after registry processors, including configuration parsing.
        context.addBeanFactoryPostProcessor(beans -> {
            if (beans != factory) {
                throw new IllegalStateException("Unexpected bean factory");
            }
            try {
                verify();
                checkedBeforeInstantiation = true;
            } catch (SQLException ex) {
                throw new BeanDefinitionStoreException("Spring isolation check failed", ex);
            }
        });
    }

    void afterRefresh() throws SQLException {
        if (!checkedBeforeInstantiation) {
            throw new IllegalStateException("Missing pre-instantiation isolation check");
        }
        verify();
    }

    void verifyApplication() throws SQLException {
        hibernate.verifyJpa(source);
        StorageProperties storage = context.getBean(StorageProperties.class);
        policy.verifyStorage(storage);
        var root = storage.root();
        String uri = root.toUri().toASCIIString();
        if (!root.isAbsolute() || !root.equals(root.normalize())
                || !root.resolve("patients").equals(storage.patientDirectory())
                || !(uri.endsWith("/") ? uri : uri + "/").equals(storage.resourceLocation())) {
            throw new SQLException("Inconsistent storage binding");
        }
    }

    // Only types exposed by Spring's non-eager metadata lookup can be checked in advance.
    // Opaque suppliers/FactoryBeans, later registry changes and arbitrary application code
    // can perform work before the post-refresh check. This is not a sandbox for such code.
    private void verify() throws SQLException {
        if (context.getEnvironment() != policy.environment() || context.getParent() != null
                || context.getBeanFactory() != factory || factory.getParentBeanFactory() != null
                || factory.isAllowBeanDefinitionOverriding()) {
            throw new IllegalStateException("Unexpected Spring context configuration");
        }
        policy.verify();
        hibernate.verifyDefinitions();
        if (factory.containsBeanDefinition(NAME) || factory.isAlias(NAME)
                || factory.getSingleton(NAME) != source) {
            throw new IllegalStateException("Reserved dataSource registration changed");
        }
        String[] names = factory.getBeanNamesForType(DataSource.class, true, false);
        if (names.length != 1 || !NAME.equals(names[0])) {
            throw new IllegalStateException("Expected only the fixture dataSource");
        }
    }
}
