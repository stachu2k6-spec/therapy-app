package com.example.demo.infrastructure;

import com.example.demo.DemoApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.mock.web.MockServletContext;
import org.springframework.web.context.support.GenericWebApplicationContext;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;

public final class IsolatedSpringApplication {
    private IsolatedSpringApplication() {}

    // Ownership transfers only on successful return. Context creation must not refresh.
    interface Bootstrap extends IsolationPolicy.ExternalKeys {
        TestStorage acquireStorage() throws Exception;
        IsolatedPostgres acquirePostgres() throws Exception;
        ConfigurableApplicationContext createContext() throws Exception;
        void register(ConfigurableApplicationContext context, IsolatedPostgres postgres) throws Exception;
        void verify(ConfigurableApplicationContext context, IsolatedPostgres postgres) throws Exception;
    }

    @FunctionalInterface
    public interface Callback {
        void run(ApplicationContext context) throws Exception;
    }

    /** The context and its resources are borrowed only for the duration of the callback. */
    public static void run(Callback callback) throws Exception {
        run(new Live(), callback);
    }

    static final class Live implements Bootstrap {
        @Override
        public List<String> names() {
            return IsolatedPostgres.externalKeys();
        }

        @Override
        public TestStorage acquireStorage() throws Exception {
            return TestStorage.create();
        }

        @Override
        public IsolatedPostgres acquirePostgres() throws Exception {
            return IsolatedPostgres.start();
        }

        @Override
        public GenericWebApplicationContext createContext() {
            return new GenericWebApplicationContext(new MockServletContext());
        }

        @Override
        public void register(ConfigurableApplicationContext context, IsolatedPostgres postgres) {
            var web = (GenericWebApplicationContext) context;
            new AnnotatedBeanDefinitionReader(web, web.getEnvironment()).register(DemoApplication.class);
        }

        @Override
        public void verify(ConfigurableApplicationContext context, IsolatedPostgres postgres) throws SQLException {
            var source = postgres.dataSource();
            if (!context.isActive() || context.getBean(DataSource.class) != source) {
                throw new IllegalStateException("Application lost its fixture datasource");
            }
            // Opening a fresh connection also rechecks container ownership and the approved image.
            try (var connection = source.getConnection()) {
                if (!postgres.identity().equals(IsolatedPostgres.readIdentity(connection))) {
                    throw new SQLException("Unexpected application database identity");
                }
            }
        }
    }

    static void run(Bootstrap bootstrap, Callback callback) throws Exception {
        Objects.requireNonNull(callback);
        IsolationPolicy.checkExternalKeys(bootstrap.names());
        try (var storage = Objects.requireNonNull(bootstrap.acquireStorage())) {
            // Construction validates the new environment and binds the owned root.
            var policy = new SpringIsolationPolicy(storage.root(), bootstrap);
            try (var postgres = Objects.requireNonNull(bootstrap.acquirePostgres());
                 var context = Objects.requireNonNull(bootstrap.createContext())) {
                if (context.isActive()) {
                    throw new IllegalStateException("Expected an unrefreshed context");
                }
                context.setEnvironment(policy.environment());
                var configuration = new IsolatedSpringConfiguration(context, policy, postgres.dataSource());
                bootstrap.register(context, postgres);
                configuration.beforeRefresh();
                context.refresh();
                verifyScope(bootstrap, storage, postgres, context, configuration);
                callback.run(context);
                verifyScope(bootstrap, storage, postgres, context, configuration);
            }
        }
    }

    private static void verifyScope(Bootstrap bootstrap, TestStorage storage, IsolatedPostgres postgres,
                                    ConfigurableApplicationContext context,
                                    IsolatedSpringConfiguration configuration) throws Exception {
        storage.verifyOwnership();
        configuration.afterRefresh();
        configuration.verifyApplication();
        bootstrap.verify(context, postgres);
    }
}
