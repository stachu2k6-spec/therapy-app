package com.example.demo;

import com.example.demo.infrastructure.IsolatedSpringApplication;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DemoApplicationIT {

    @Test
    void contextLoads() throws Exception {
        IsolatedSpringApplication.run(context -> {
            assertTrue(assertInstanceOf(ConfigurableApplicationContext.class, context).isActive());
            assertTrue(context.getBean(EntityManagerFactory.class).isOpen());
            assertNotNull(context.getBean(StorageProperties.class));
        });
    }
}
