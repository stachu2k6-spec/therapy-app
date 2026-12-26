package com.example.demo.infrastructure;

import com.example.demo.DemoApplication;
import com.example.demo.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.mock.web.MockServletContext;
import org.springframework.orm.jpa.EntityManagerFactoryInfo;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolatedSpringApplicationTest implements IsolatedSpringApplication.Bootstrap {
    private static final Path ROOT = Path.of("synthetic", "owned").toAbsolutePath().normalize();
    private static final String CLOSED = "closeContext closePostgres closeStorage";
    private static final String REGISTERED = "storage root postgres context install register";
    private final TestStorage storage = mock(TestStorage.class);
    private final IsolatedPostgres postgres = mock(IsolatedPostgres.class);
    private final ConfigurableApplicationContext context = mock(ConfigurableApplicationContext.class);
    private final VerifiedDataSource source = mock(VerifiedDataSource.class);
    private final DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
    private final OfflineJpa jpa = new OfflineJpa(factory, source);
    private BeanFactoryPostProcessor guard;
    private final List<String> events = new ArrayList<>();
    private final List<String> keys = new ArrayList<>(List.of("PATH"));
    private final RuntimeException primary = new RuntimeException("primary");
    private ConfigurableEnvironment environment;
    private Runnable onRegister = () -> {};
    private Runnable onRefresh = () -> {};
    private String failure;
    private int refreshes;
    private int connections;

    @BeforeEach
    void configureDoubles() throws Exception {
        when(storage.root()).thenAnswer(call -> {
            event("root");
            return ROOT;
        });
        when(postgres.dataSource()).thenReturn(source);
        when(source.getConnection()).thenAnswer(call -> {
            connections++;
            throw new AssertionError("Unexpected connection");
        });
        doAnswer(call -> {
            event("install");
            environment = call.getArgument(0);
            return null;
        }).when(context).setEnvironment(any());
        when(context.getEnvironment()).thenAnswer(call -> environment);
        when(context.getBeanFactory()).thenReturn(factory);
        doAnswer(call -> {
            guard = call.getArgument(0);
            return null;
        }).when(context).addBeanFactoryPostProcessor(any());
        doAnswer(call -> {
            refreshes++;
            event("refresh");
            guard.postProcessBeanFactory(factory);
            jpa.initialize(jpa.customize());
            onRefresh.run();
            return null;
        }).when(context).refresh();
        when(context.getBean(StorageProperties.class)).thenReturn(new StorageProperties(ROOT));
        doAnswer(call -> event("closeContext")).when(context).close();
        doAnswer(call -> event("closePostgres")).when(postgres).close();
        doAnswer(call -> event("closeStorage")).when(storage).close();
    }

    private Void event(String name) {
        events.add(name);
        if (name.equals(failure)) {
            throw primary;
        }
        return null;
    }

    @Override
    public List<String> names() {
        return keys;
    }

    @Override
    public TestStorage acquireStorage() {
        event("storage");
        return storage;
    }

    @Override
    public IsolatedPostgres acquirePostgres() {
        event("postgres");
        return postgres;
    }

    @Override
    public ConfigurableApplicationContext createContext() {
        event("context");
        return context;
    }

    @Override
    public void register(ConfigurableApplicationContext application, IsolatedPostgres database) {
        assertSame(context, application);
        assertSame(postgres, database);
        assertSame(source, factory.getSingleton("dataSource"));
        assertEquals(ROOT.toString(), environment.getProperty("therapy.storage.root"));
        event("register");
        onRegister.run();
    }

    @Override
    public void verify(ConfigurableApplicationContext application, IsolatedPostgres database) {
        assertSame(context, application);
        assertSame(postgres, database);
        event("verify");
    }

    private void runScoped() throws Exception {
        IsolatedSpringApplication.run(this, application -> {
            assertSame(context, application);
            event("callback");
        });
    }

    private void assertEvents(String expected) {
        assertEquals(expected, String.join(" ", events));
        assertEquals(expected.contains("refresh") ? 1 : 0, refreshes);
        assertEquals(0, connections);
    }

    @Test
    void ownsResourcesUntilCallbackReturns() throws Exception {
        runScoped();
        assertEvents(REGISTERED + " refresh verify callback verify " + CLOSED);
        org.mockito.Mockito.verify(storage, times(2)).verifyOwnership();
    }

    @Test
    void registersOnlyTheApplicationSourceWithoutRefreshingOrOpeningConnections() throws Exception {
        var live = new IsolatedSpringApplication.Live();
        var policy = new SpringIsolationPolicy(ROOT, List::of);
        try (var web = live.createContext()) {
            web.setEnvironment(policy.environment());
            new IsolatedSpringConfiguration(web, policy, source);
            live.register(web, postgres);
            assertInstanceOf(MockServletContext.class, web.getServletContext());
            assertFalse(web.isActive());
            assertSame(policy.environment(), web.getEnvironment());
            assertEquals(ROOT, policy.verify().root());
            assertEquals(DemoApplication.class.getName(), web.getBeanDefinition("demoApplication").getBeanClassName());
            assertFalse(web.getBeanFactory().containsSingleton("demoApplication"));
            assertNull(web.getEnvironment().getProperty("spring.datasource.url"));
            verifyNoInteractions(source);
        }
    }

    @Test
    void applicationComponentScanDoesNotFindTestInfrastructure() throws SQLException {
        var policy = new SpringIsolationPolicy(ROOT, List::of);
        var scanner = new ClassPathScanningCandidateComponentProvider(true, policy.environment());
        var candidates = scanner.findCandidateComponents(DemoApplication.class.getPackageName()).stream()
                .map(definition -> definition.getBeanClassName()).toList();
        assertTrue(candidates.contains(DemoApplication.class.getName()));
        assertFalse(candidates.stream().anyMatch(name -> name.startsWith(getClass().getPackageName() + ".")
                || name.endsWith("Test") || name.endsWith("IT")));
    }

    @Test
    void rejectsWrongLiveSourceBeforeOpeningAConnection() {
        when(context.isActive()).thenReturn(true);
        var other = mock(DataSource.class);
        when(context.getBean(DataSource.class)).thenReturn(other);
        assertThrows(IllegalStateException.class, () -> new IsolatedSpringApplication.Live().verify(context, postgres));
        assertEquals(0, connections);
    }

    @Test
    void rejectsLostStorageOwnershipBeforeCallback() throws Exception {
        var lost = new IOException("lost ownership");
        doThrow(lost).when(storage).verifyOwnership();
        assertSame(lost, assertThrows(IOException.class, this::runScoped));
        assertEvents(REGISTERED + " refresh " + CLOSED);
    }

    @Test
    void rejectsCallbackChangesBeforeReleasingFixtures() {
        assertThrows(SQLException.class, () -> IsolatedSpringApplication.run(this, application -> {
            event("callback");
            keys.add("THERAPY_STORAGE_ROOT");
        }));
        assertEvents(REGISTERED + " refresh verify callback " + CLOSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"THERAPY_STORAGE_ROOT", "spring.config.import", "DB_URL", "DOCKER_HOST"})
    void rejectsRawOverridesBeforeAnyAcquisition(String key) {
        keys.add(key);
        failure = "storage";
        assertThrows(SQLException.class, this::runScoped);
        assertEvents("");
    }

    @Test
    void rejectsInvalidStorageBeforePostgres() {
        doReturn(Path.of("relative")).when(storage).root();
        failure = "postgres";
        assertThrows(SQLException.class, this::runScoped);
        assertEvents("storage closeStorage");
    }

    @Test
    void detectsExternalChangeDuringStorageAcquisition() {
        doAnswer(call -> {
            keys.add("SPRING_DATASOURCE_URL");
            return ROOT;
        }).when(storage).root();
        failure = "postgres";
        assertThrows(SQLException.class, this::runScoped);
        assertEvents("storage closeStorage");
    }

    @ParameterizedTest
    @CsvSource({
            "storage, storage",
            "root, storage root closeStorage",
            "postgres, storage root postgres closeStorage",
            "context, storage root postgres context closePostgres closeStorage",
            "install, storage root postgres context install " + CLOSED,
            "register, " + REGISTERED + " " + CLOSED,
            "refresh, " + REGISTERED + " refresh " + CLOSED,
            "verify, " + REGISTERED + " refresh verify " + CLOSED,
            "callback, " + REGISTERED + " refresh verify callback " + CLOSED
    })
    void closesExactlyTheAcquiredResources(String stage, String expected) {
        failure = stage;
        assertSame(primary, assertThrows(RuntimeException.class, this::runScoped));
        assertEvents(expected);
    }

    @Test
    void rejectsAlreadyActiveContext() {
        when(context.isActive()).thenReturn(true);
        assertThrows(IllegalStateException.class, this::runScoped);
        assertEvents("storage root postgres context " + CLOSED);
    }

    @Test
    void rejectsEnvironmentReplacementBeforeRefresh() {
        onRegister = () -> environment = mock(ConfigurableEnvironment.class);
        assertThrows(IllegalStateException.class, this::runScoped);
        assertEvents(REGISTERED + " " + CLOSED);
    }

    @ParameterizedTest
    @ValueSource(strings = {"external", "profile", "source"})
    void rejectsRegistrationChangesBeforeRefreshOrConnection(String change) {
        onRegister = () -> {
            switch (change) {
                case "external" -> keys.add("THERAPY_STORAGE_ROOT");
                case "profile" -> environment.setActiveProfiles("dev");
                case "source" -> environment.getPropertySources().addLast(
                        new MapPropertySource("lower", Map.of("spring.jpa.hibernate.ddl-auto", "update")));
                default -> fail(change);
            }
        };
        onRefresh = () -> {
            try {
                postgres.dataSource().getConnection();
            } catch (SQLException e) {
                throw new AssertionError(e);
            }
        };
        assertThrows(SQLException.class, this::runScoped);
        assertEvents(REGISTERED + " " + CLOSED);
    }

    @Test
    void rejectsConfigurationChangeDuringRefreshBeforeCallback() {
        onRefresh = () -> keys.add("spring.config.import");
        assertThrows(SQLException.class, this::runScoped);
        assertEvents(REGISTERED + " refresh " + CLOSED);
    }

    @Test
    void closesScopeOnReplacementDuringRefresh() {
        onRefresh = () -> {
            factory.destroySingleton("dataSource");
            factory.registerSingleton("dataSource", mock(VerifiedDataSource.class));
        };
        assertThrows(IllegalStateException.class, this::runScoped);
        assertEvents(REGISTERED + " refresh " + CLOSED);
    }

    @Test
    void closesScopeOnWrongJpaDataSource() {
        onRefresh = () -> when(((EntityManagerFactoryInfo) jpa.emf).getDataSource()).thenReturn(null);
        assertThrows(IllegalStateException.class, this::runScoped);
        assertEvents(REGISTERED + " refresh " + CLOSED);
    }

    @Test
    void rejectsWrongBoundStorageBeforeCallback() {
        when(context.getBean(StorageProperties.class)).thenReturn(new StorageProperties(ROOT.resolve("other")));
        assertThrows(SQLException.class, this::runScoped);
        assertEvents(REGISTERED + " refresh " + CLOSED);
    }

    @Test
    void preservesCheckedCallbackFailureAndSuppressesAllCleanupFailures() throws Exception {
        var callback = new Exception("callback");
        var first = new IllegalStateException("context");
        var second = new IllegalStateException("postgres");
        var third = new java.io.IOException("storage");
        doThrow(first).when(context).close();
        doThrow(second).when(postgres).close();
        doThrow(third).when(storage).close();
        var thrown = assertThrows(Exception.class, () -> IsolatedSpringApplication.run(this, application -> {
            throw callback;
        }));
        assertSame(callback, thrown);
        assertArrayEquals(new Throwable[]{first, second, third}, thrown.getSuppressed());
    }

    @Test
    void contextFactoryFailureRetainsBothCleanupFailures() throws Exception {
        failure = "context";
        var database = new IllegalStateException("postgres");
        var directory = new java.io.IOException("storage");
        doThrow(database).when(postgres).close();
        doThrow(directory).when(storage).close();
        var thrown = assertThrows(RuntimeException.class, this::runScoped);
        assertSame(primary, thrown);
        assertArrayEquals(new Throwable[]{database, directory}, thrown.getSuppressed());
        assertEvents("storage root postgres context");
    }

    @Test
    void firstCleanupFailureBecomesPrimaryAfterSuccess() throws Exception {
        var second = new IllegalStateException("postgres");
        failure = "closeContext";
        doAnswer(call -> {
            event("closePostgres");
            throw second;
        }).when(postgres).close();
        var thrown = assertThrows(RuntimeException.class, this::runScoped);
        assertSame(primary, thrown);
        assertArrayEquals(new Throwable[]{second}, thrown.getSuppressed());
        assertEvents(REGISTERED + " refresh verify callback verify " + CLOSED);
    }
}
