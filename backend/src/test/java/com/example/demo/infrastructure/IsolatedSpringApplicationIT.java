package com.example.demo.infrastructure;

import com.example.demo.DemoApplication;
import com.example.demo.StorageProperties;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockServletContext;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.handler.AbstractUrlHandlerMapping;
import org.springframework.web.servlet.resource.ResourceHttpRequestHandler;

import javax.sql.DataSource;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class IsolatedSpringApplicationIT {
    private GenericWebApplicationContext web;
    private VerifiedDataSource source;
    private EntityManagerFactory emf;
    private Path root;

    @Test
    void initializesOnlyAgainstOwnedFixturesAndClosesThem() throws Exception {
        IsolatedSpringApplication.run(context -> {
            web = assertInstanceOf(GenericWebApplicationContext.class, context);
            assertTrue(web.isActive());
            assertInstanceOf(MockServletContext.class, web.getServletContext());
            assertNotNull(web.getBean(DemoApplication.class));
            assertNull(web.getParent());
            assertFalse(web.getEnvironment().containsProperty("spring.application.name"));
            assertFalse(web.getEnvironment().containsProperty("spring.datasource.url"));
            assertFalse(web.getEnvironment().containsProperty("spring.datasource.username"));
            assertFalse(web.getEnvironment().containsProperty("spring.datasource.password"));
            assertFalse(web.getEnvironment().containsProperty("local.server.port"));

            assertArrayEquals(new String[]{"dataSource"}, web.getBeanNamesForType(DataSource.class, true, false));
            source = assertInstanceOf(VerifiedDataSource.class, web.getBean("dataSource"));
            assertSame(source, web.getBeanFactory().getSingleton("dataSource"));
            assertFalse(web.containsBeanDefinition("dataSource"));
            var identity = checkDatabase();

            emf = web.getBean(EntityManagerFactory.class);
            assertTrue(emf.isOpen());
            assertSame(source, assertInstanceOf(EntityManagerFactoryInfo.class, emf).getDataSource());
            var effective = emf.getProperties();
            assertEquals("none", effective.get("hibernate.hbm2ddl.auto"));
            assertEquals("none", effective.get("jakarta.persistence.schema-generation.database.action"));
            assertEquals("none", effective.get("jakarta.persistence.schema-generation.scripts.action"));
            assertEquals("never", web.getEnvironment().getRequiredProperty("spring.sql.init.mode"));
            assertEquals("false", web.getEnvironment().getRequiredProperty("spring.flyway.enabled"));
            assertEquals("false", web.getEnvironment().getRequiredProperty("spring.liquibase.enabled"));

            var storage = web.getBean(StorageProperties.class);
            root = storage.root();
            assertEquals(root, Path.of(web.getEnvironment().getRequiredProperty("therapy.storage.root")));
            assertTrue(Files.isDirectory(root, NOFOLLOW_LINKS));
            assertFalse(root.toRealPath().startsWith(TestStorage.checkoutRoot()));
            assertEquals(root.resolve("patients"), storage.patientDirectory());
            assertEquals(root, Path.of(URI.create(storage.resourceLocation())));
            var mapping = web.getBean("resourceHandlerMapping", AbstractUrlHandlerMapping.class);
            var uploads = assertInstanceOf(ResourceHttpRequestHandler.class,
                    mapping.getHandlerMap().get("/uploads/**"));
            assertEquals(1, uploads.getLocations().size());
            assertEquals(root, Path.of(uploads.getLocations().get(0).getURI()));

            // A new verified connection repeats the ownership and database identity checks.
            assertEquals(identity, checkDatabase());
        });

        assertFalse(web.isActive());
        assertFalse(emf.isOpen());
        assertEquals("Fixture closed", assertThrows(SQLException.class, source::getConnection).getMessage());
        assertTrue(Files.notExists(root.getParent(), NOFOLLOW_LINKS));
        // IsolatedPostgres.close also verifies removal of the exact owned container.
    }

    private VerifiedDataSource.Identity checkDatabase() throws SQLException {
        try (var connection = source.getConnection()) {
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            var identity = IsolatedPostgres.readIdentity(connection);
            assertEquals(180007, identity.serverVersionNum());
            // All relation kinds (including sequences) plus schema-scoped routines, types, etc.
            try (var statement = connection.createStatement();
                 var rows = statement.executeQuery("""
                         WITH user_namespaces AS (
                             SELECT oid, nspname FROM pg_catalog.pg_namespace
                             WHERE nspname !~ '^pg_' AND nspname <> 'information_schema'
                         )
                         SELECT current_setting('transaction_read_only'),
                                EXISTS (SELECT FROM user_namespaces WHERE nspname <> 'public')
                             OR EXISTS (SELECT FROM pg_catalog.pg_class c
                                        JOIN user_namespaces n ON c.relnamespace = n.oid)
                             OR EXISTS (SELECT FROM pg_catalog.pg_depend d
                                        JOIN user_namespaces n ON d.refobjid = n.oid
                                        WHERE d.refclassid = 'pg_catalog.pg_namespace'::regclass)
                             OR EXISTS (SELECT FROM pg_catalog.pg_extension WHERE extname <> 'plpgsql')
                             OR EXISTS (SELECT FROM pg_catalog.pg_event_trigger)
                         """)) {
                assertTrue(rows.next());
                assertEquals("on", rows.getString(1));
                assertFalse(rows.getBoolean(2), "Unexpected objects in disposable database");
                assertFalse(rows.next());
            }
            connection.rollback();
            return identity;
        }
    }
}
