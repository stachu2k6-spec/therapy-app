package com.example.demo.infrastructure;

import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.hibernate.autoconfigure.HibernateProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.orm.jpa.AbstractEntityManagerFactoryBean;
import org.springframework.web.context.support.GenericWebApplicationContext;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;

class IsolatedSpringApplicationNegativeIT {
    private enum Scenario { COMPETITOR, REPLACEMENT, SCHEMA, BEAN, NORMAL, CALLBACK }

    @Test
    void rejectsCompetingDataSourceBeforeSupplierRuns() {
        var probe = new Probe(Scenario.COMPETITOR);
        var failure = probe.reject(IllegalStateException.class);
        assertEquals("Expected only the fixture dataSource", failure.getMessage());
        assertTrue(probe.web.getBeanFactory().containsBeanDefinition("competingDataSource"));
    }

    @Test
    void rejectsReservedDataSourceReplacementBeforeSupplierRuns() {
        var probe = new Probe(Scenario.REPLACEMENT);
        var failure = probe.reject(IllegalStateException.class);
        assertEquals("Reserved dataSource registration changed", failure.getMessage());
        assertTrue(probe.web.getBeanFactory().containsBeanDefinition("dataSource"));
    }

    @Test
    void rejectsConflictingDdlBeforeHibernateInitialization() {
        var probe = new Probe(Scenario.SCHEMA);
        var failure = probe.reject(BeanCreationException.class);
        var cause = assertInstanceOf(IllegalStateException.class, failure.getMostSpecificCause());
        assertEquals("Rejected Hibernate or JPA isolation evidence", cause.getMessage());
        assertTrue(Arrays.stream(cause.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals(IsolatedHibernate.class.getName())
                        && frame.getMethodName().equals("customize")));
        assertEquals(1, probe.conflicts);
        assertEquals(0, probe.factoryInitializations);
    }

    @Test
    void releasesFixturesAfterApplicationBeanFailure() {
        var probe = new Probe(Scenario.BEAN);
        var failure = probe.reject(BeanCreationException.class);
        assertSame(probe.deliberate, failure.getMostSpecificCause());
        assertNotNull(probe.emf);
        assertFalse(probe.emf.isOpen());
    }

    @Test
    void destroysContextWhileBothFixturesAreStillOwned() throws Exception {
        var probe = new Probe(Scenario.NORMAL);
        probe.run();
        assertEquals(1, probe.callbacks);
        probe.assertReleased();
        assertFalse(probe.emf.isOpen());
    }

    @Test
    void rejectsRetainedDataSourceAfterCallbackFailure() {
        var probe = new Probe(Scenario.CALLBACK);
        var failure = assertThrows(IllegalStateException.class, probe::run);
        assertSame(probe.deliberate, failure);
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(1, probe.callbacks);
        probe.assertReleased();
        assertFalse(probe.emf.isOpen());
    }

    // Only this test can choose a fault. All acquisition, registration and verification
    // use the same live implementation as the public scoped entry point.
    private static final class Probe implements IsolatedSpringApplication.Bootstrap {
        private final IsolatedSpringApplication.Live live = new IsolatedSpringApplication.Live();
        private final Scenario scenario;
        private final IllegalStateException deliberate = new IllegalStateException("Deliberate test failure");
        private TestStorage storage;
        private IsolatedPostgres postgres;
        private GenericWebApplicationContext web;
        private VerifiedDataSource source;
        private EntityManagerFactory emf;
        private int supplierCalls;
        private int conflicts;
        private int factoryInitializations;
        private int callbacks;
        private int destructions;
        private Throwable destructionFailure;

        Probe(Scenario scenario) {
            this.scenario = scenario;
        }

        @Override
        public List<String> names() {
            return live.names();
        }

        @Override
        public TestStorage acquireStorage() throws Exception {
            storage = live.acquireStorage();
            return storage;
        }

        @Override
        public IsolatedPostgres acquirePostgres() throws Exception {
            postgres = live.acquirePostgres();
            return postgres;
        }

        @Override
        public GenericWebApplicationContext createContext() {
            web = live.createContext();
            return web;
        }

        @Override
        public void register(ConfigurableApplicationContext context, IsolatedPostgres database) {
            live.register(context, database);
            source = database.dataSource();
            var factory = web.getDefaultListableBeanFactory();
            assertSame(source, factory.getSingleton("dataSource"));
            // Register before refresh so failed refresh and normal close both exercise destruction.
            factory.registerDisposableBean("fixtureOwnershipProbe", this::observeDestruction);
            switch (scenario) {
                case COMPETITOR, REPLACEMENT -> web.addBeanFactoryPostProcessor(beans -> {
                    // After configuration parsing, immediately before the isolation processor.
                    assertSame(source, beans.getSingleton("dataSource"));
                    String name = scenario == Scenario.COMPETITOR ? "competingDataSource" : "dataSource";
                    web.registerBean(name, DataSource.class, () -> {
                        supplierCalls++;
                        throw new AssertionError("Unexpected datasource supplier invocation");
                    });
                });
                case SCHEMA -> factory.addBeanPostProcessor(new BeanPostProcessor() {
                    @Override
                    public Object postProcessAfterInitialization(Object bean, String name) {
                        if (bean instanceof HibernateProperties bound) {
                            assertEquals("none", bound.getDdlAuto());
                            conflicts++;
                            // Non-writing conflict. Never request create, update or drop.
                            bound.setDdlAuto("validate");
                        }
                        return bean;
                    }

                    @Override
                    public Object postProcessBeforeInitialization(Object bean, String name) {
                        if (bean instanceof AbstractEntityManagerFactoryBean) {
                            factoryInitializations++;
                            throw new AssertionError("Schema conflict reached factory initialization");
                        }
                        return bean;
                    }
                });
                case BEAN -> web.registerBean("deliberatelyFailingBean", Object.class, () -> {
                    emf = web.getBean(EntityManagerFactory.class);
                    assertTrue(emf.isOpen());
                    throw deliberate;
                }, definition -> definition.setDependsOn("entityManagerFactory"));
                case NORMAL, CALLBACK -> { }
            }
        }

        @Override
        public void verify(ConfigurableApplicationContext context, IsolatedPostgres database) throws SQLException {
            live.verify(context, database);
        }

        private void observeDestruction() {
            destructions++;
            // Spring can log and swallow destruction failures. Report them outside the close path.
            try {
                storage.verifyOwnership();
                assertSame(source, postgres.dataSource());
                try (var connection = source.getConnection()) {
                    assertEquals(postgres.identity(), IsolatedPostgres.readIdentity(connection));
                }
            } catch (Throwable failure) {
                destructionFailure = failure;
            }
        }

        void run() throws Exception {
            IsolatedSpringApplication.run(this, application -> {
                callbacks++;
                assertSame(web, application);
                assertSame(source, application.getBean(DataSource.class));
                emf = application.getBean(EntityManagerFactory.class);
                assertTrue(emf.isOpen());
                assertEquals(0, destructions);
                if (scenario == Scenario.CALLBACK) {
                    throw deliberate;
                }
            });
        }

        <T extends RuntimeException> T reject(Class<T> expected) {
            var failure = assertThrows(expected, this::run);
            assertEquals(0, failure.getSuppressed().length, "Unexpected cleanup failure");
            assertEquals(0, callbacks);
            assertReleased();
            return failure;
        }

        void assertReleased() {
            assertEquals(0, supplierCalls);
            assertEquals(1, destructions);
            if (destructionFailure != null) {
                throw new AssertionError("Fixtures unavailable during Spring destruction", destructionFailure);
            }
            assertFalse(web.isActive());
            assertFalse(web.getBeanFactory().containsSingleton("dataSource"));
            assertTrue(Files.notExists(storage.root().getParent(), NOFOLLOW_LINKS));
            // IsolatedPostgres.close also requires removal of its exact container.
            var closed = assertThrows(SQLException.class, () -> {
                try (var ignored = source.getConnection()) {
                    fail("Retained datasource opened a connection");
                }
            });
            assertEquals("Fixture closed", closed.getMessage());
        }
    }
}
