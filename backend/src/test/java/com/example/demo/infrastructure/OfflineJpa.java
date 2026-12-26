package com.example.demo.infrastructure;

import jakarta.persistence.EntityManagerFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.boot.hibernate.autoconfigure.HibernateProperties;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.hibernate.autoconfigure.HibernateSettings;
import org.springframework.boot.jpa.autoconfigure.JpaProperties;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;

import javax.sql.DataSource;
import java.util.Map;

import static org.mockito.Mockito.*;

// Exercise Boot's real property processing without constructing a persistence unit.
final class OfflineJpa {
    final JpaProperties jpa = new JpaProperties();
    final HibernateProperties hibernate = new HibernateProperties();
    final LocalContainerEntityManagerFactoryBean builder = mock(LocalContainerEntityManagerFactoryBean.class);
    final EntityManagerFactory emf = mock(EntityManagerFactory.class,
            withSettings().extraInterfaces(EntityManagerFactoryInfo.class));
    private final DefaultListableBeanFactory factory;

    OfflineJpa(DefaultListableBeanFactory factory, DataSource source) {
        this.factory = factory;
        jpa.getProperties().put("hibernate.hbm2ddl.auto", "none");
        jpa.getProperties().put("jakarta.persistence.schema-generation.database.action", "none");
        jpa.getProperties().put("jakarta.persistence.schema-generation.scripts.action", "none");
        hibernate.setDdlAuto("none");
        factory.registerSingleton("jpaProperties", jpa);
        factory.registerSingleton("hibernateProperties", hibernate);
        when(emf.isOpen()).thenReturn(true);
        when(((EntityManagerFactoryInfo) emf).getDataSource()).thenReturn(source);
        when(builder.getObject()).thenReturn(emf);
    }

    Map<String, Object> customize() {
        var customizers = factory.getBeanProvider(HibernatePropertiesCustomizer.class).orderedStream().toList();
        return hibernate.determineHibernateProperties(jpa.getProperties(),
                new HibernateSettings().hibernatePropertiesCustomizers(customizers));
    }

    void initialize(Map<String, Object> settings) {
        when(builder.getJpaPropertyMap()).thenReturn(settings);
        factory.initializeBean(builder, "entityManagerFactory");
        factory.registerSingleton("entityManagerFactory", emf);
    }
}
