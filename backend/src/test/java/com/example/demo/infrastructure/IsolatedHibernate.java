package com.example.demo.infrastructure;

import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.hibernate.autoconfigure.HibernateProperties;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.jpa.autoconfigure.JpaProperties;
import org.springframework.boot.sql.init.AbstractScriptDatabaseInitializer;
import org.springframework.core.Ordered;
import org.springframework.jdbc.datasource.init.DataSourceInitializer;
import org.springframework.jdbc.datasource.init.DatabasePopulator;
import org.springframework.orm.jpa.AbstractEntityManagerFactoryBean;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.util.ClassUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.hibernate.cfg.SchemaToolingSettings.*;

final class IsolatedHibernate implements HibernatePropertiesCustomizer, Ordered {
    private static final String NAME = "isolatedHibernate";
    private static final String EMF = "entityManagerFactory";
    private static final Set<String> ACTIONS = Set.of(HBM2DDL_AUTO, JAKARTA_HBM2DDL_DATABASE_ACTION,
            JAKARTA_HBM2DDL_SCRIPTS_ACTION);
    private final DefaultListableBeanFactory factory;
    private boolean customized;
    private AbstractEntityManagerFactoryBean checked;

    IsolatedHibernate(DefaultListableBeanFactory factory) {
        this.factory = factory;
        require(!factory.isBeanNameInUse(NAME));
        factory.registerSingleton(NAME, this);
        factory.addBeanPostProcessor(new BeanPostProcessor() {
            @Override
            public Object postProcessBeforeInitialization(Object bean, String name) {
                if (bean instanceof AbstractEntityManagerFactoryBean emf) {
                    // Inspect the builder's merged map before afterPropertiesSet starts Hibernate.
                    require(EMF.equals(name) && customized && checked == null);
                    verifyDefinitions();
                    validate(emf.getJpaPropertyMap());
                    checked = emf;
                }
                return bean;
            }
        });
    }

    @Override
    public int getOrder() {
        return LOWEST_PRECEDENCE;
    }

    @Override
    public void customize(Map<String, Object> properties) {
        verifyDefinitions();
        var jpa = factory.getBean(JpaProperties.class);
        require(!jpa.isGenerateDdl() && "none".equals(factory.getBean(HibernateProperties.class).getDdlAuto()));
        validate(jpa.getProperties());
        // Boot 4.2 removes an explicit "none" before calling customizers. Only restore
        // that omission after checking both original bound settings. Never overwrite a conflict.
        if (!properties.containsKey(HBM2DDL_AUTO)) {
            properties.put(HBM2DDL_AUTO, "none");
        }
        validate(properties);
        customized = true;
    }

    static void validate(Map<String, ?> properties) {
        for (String action : ACTIONS) {
            require("none".equals(properties.get(action)));
        }
        for (String key : properties.keySet()) {
            if (ACTIONS.contains(key)) {
                continue;
            }
            // Also reject contributor-specific actions, legacy aliases and script sources.
            require(!key.startsWith("hibernate.hbm2ddl.auto")
                    && !key.startsWith("hibernate.hbm2ddl.import_files")
                    && !key.equals("hibernate.hbm2ddl.create_namespaces")
                    && !key.equals("hibernate.schema_management_tool")
                    && !key.startsWith("jakarta.persistence.schema-generation.")
                    && !key.startsWith("javax.persistence.schema-generation.")
                    && !key.endsWith(".create-database-schemas")
                    && !key.endsWith(".sql-load-script-source")
                    && !(key.startsWith("hibernate.query.mutation_strategy.")
                    && (key.endsWith(".create_tables") || key.endsWith(".drop_tables"))));
        }
    }

    void verifyDefinitions() {
        // Order alone cannot prevent an equally ordered customizer from running later.
        var names = factory.getBeanNamesForType(HibernatePropertiesCustomizer.class, true, false);
        require(names.length == 1 && NAME.equals(names[0]) && factory.getSingleton(NAME) == this
                && !factory.containsBeanDefinition(NAME) && !factory.isAlias(NAME));
        for (Class<?> type : List.of(AbstractScriptDatabaseInitializer.class,
                DataSourceInitializer.class, DatabasePopulator.class)) {
            require(factory.getBeanNamesForType(type, true, false).length == 0);
        }
        for (String type : List.of("org.flywaydb.core.Flyway",
                "org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer",
                "liquibase.integration.spring.SpringLiquibase")) {
            var loader = factory.getBeanClassLoader();
            if (ClassUtils.isPresent(type, loader)) {
                require(factory.getBeanNamesForType(ClassUtils.resolveClassName(type, loader), true, false).length == 0);
            }
        }
        for (String name : List.of("dataSourceScriptDatabaseInitializer", "dataSourceInitializer",
                "flyway", "flywayInitializer", "flywayMigrationInitializer", "liquibase")) {
            require(!factory.isBeanNameInUse(name));
        }
    }

    void verifyJpa(VerifiedDataSource source) {
        var names = factory.getBeanNamesForType(EntityManagerFactory.class, true, false);
        require(checked != null && names.length == 1 && EMF.equals(names[0]));
        var emf = factory.getBean(EMF, EntityManagerFactory.class);
        require(checked.getObject() == emf && emf.isOpen()
                && emf instanceof EntityManagerFactoryInfo info && info.getDataSource() == source);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Rejected Hibernate or JPA isolation evidence");
        }
    }
}
