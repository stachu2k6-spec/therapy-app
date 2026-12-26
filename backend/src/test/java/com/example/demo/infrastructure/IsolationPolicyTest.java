package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolationPolicy.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.sql.SQLException;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class IsolationPolicyTest {
    static final String ID = "a".repeat(64);
    static final Endpoint LOCAL = new Endpoint("127.0.0.1", 49152);
    static final Image PIN = new Image(digest("1"), digest("2"), digest("3"));
    static final Ownership OWNER = new Ownership(ID, "fixture", LOCAL, PIN);
    static final Inspection VALID = inspected(LOCAL, PIN);

    private static String digest(String digit) {
        return "sha256:" + digit.repeat(64);
    }

    private static Inspection inspected(Endpoint endpoint, Image image) {
        return new Inspection(ID, "fixture", true, true, 5432, "tcp", endpoint, image);
    }

    private void reject(Ownership owner, Inspection inspection, String... names) {
        var factory = mock(VerifiedDataSource.ConnectionFactory.class);
        var policy = new IsolationPolicy(owner, () -> inspection, () -> List.of(names));
        var source = new VerifiedDataSource(policy, new VerifiedDataSource.Identity("db", "role", 160001, "cluster"),
                factory, mock(VerifiedDataSource.IdentityReader.class));
        assertThrows(SQLException.class, source::getConnection);
        verifyNoInteractions(factory);
    }

    @Test
    void acceptsMatchingEvidenceAndUnrelatedKeys() throws SQLException {
        var policy = new IsolationPolicy(OWNER, () -> VALID,
                () -> List.of("PATH", "java.version", "therapy.locale", "storage.root"));
        assertEquals(LOCAL, policy.verify());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "therapy.storage.root", "THERAPY_STORAGE_ROOT", "therapy-storage-root",
            "therapyStorageRoot", "ThErApY.storage_ROOT", "therapystorageroot",
            "therapy.storage", "therapy.storage.bucket", "therapy.storage.upload.max-size",
            "DB_URL", "db.username", "Db-Password", "PGPASSWORD", "POSTGRES_USER",
            "spring.datasource.url", "SPRING_DATASOURCE_USERNAME", "spring.dataSource.pass-word",
            "SPRING_DATASOURCE_HIKARI_JDBCURL", "spring.datasource.jndi-name",
            "spring.jpa.properties.hibernate.connection.url", "HIBERNATE_CONNECTION_PROVIDER_CLASS",
            "jakarta.persistence.jdbc.url", "JAVAX_PERSISTENCE_NON_JTA_DATA_SOURCE",
            "spring.jpa.hibernate.ddl-auto", "SPRING_JPA_GENERATEDDL", "hibernate.hbm2ddl.auto",
            "jakarta.persistence.schema-generation.database.action", "SPRING_SQL_INIT_MODE",
            "spring.sql.init.schema-locations", "spring.datasource.initialization-mode",
            "spring.flyway.url", "SPRING_FLYWAY_PASSWORD", "flyway.user", "spring.liquibase.user",
            "LIQUIBASE_COMMAND_URL", "spring.liquibase.enabled", "spring.flyway.clean-disabled",
            "SPRING_PROFILES_ACTIVE", "spring.profiles.include[0]", "spring.profiles.group.it[0]",
            "spring.profiles.default", "SPRING_CONFIG_IMPORT", "spring.config.additional-location",
            "SPRING_CONFIG_LOCATION", "spring.config.name", "SPRING_APPLICATION_JSON",
            "DOCKER_HOST", "docker.context", "docker.tls.verify", "DOCKER_CERT_PATH",
            "TESTCONTAINERS_HOST_OVERRIDE", "testcontainers.docker.socket.override", "docker.client.strategy"
    })
    void rejectsExternalOverridesBeforeOpening(String name) {
        reject(OWNER, VALID, "PATH", name);
    }

    @Test
    void rejectsShadowedExternalStorageRootBeforeInspection() throws SQLException {
        // A trusted root wins precedence, but ExternalKeys still reports the shadowed name.
        var inspector = mock(Inspector.class);
        var policy = new IsolationPolicy(OWNER, inspector, () -> List.of("PATH", "THERAPY_STORAGE_ROOT"));
        assertThrows(SQLException.class, policy::verify);
        verifyNoInteractions(inspector);
    }

    @Test
    void requiresOwnershipEndpointAndPin() {
        reject(null, VALID);
        reject(OWNER, null);
        reject(new Ownership(null, "fixture", LOCAL, PIN), VALID);
        reject(new Ownership(ID, " ", LOCAL, PIN), VALID);
        reject(new Ownership(ID, "fixture", null, PIN), VALID);
        reject(new Ownership(ID, "fixture", LOCAL, null), VALID);
        Image malformed = new Image("sha256:short", PIN.platformManifestDigest(), PIN.configId());
        reject(new Ownership(ID, "fixture", LOCAL, malformed), inspected(LOCAL, malformed));
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "0.0.0.0", "192.0.2.1", "127.0.0.1.evil", "::1"})
    void rejectsUnexpectedHostsEvenWhenBindingsAgree(String host) {
        rejectEndpoint(new Endpoint(host, 49152));
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 5432, 65536})
    void rejectsInvalidOrDevelopmentPorts(int port) {
        rejectEndpoint(new Endpoint("127.0.0.1", port));
    }

    private void rejectEndpoint(Endpoint endpoint) {
        reject(new Ownership(ID, "fixture", endpoint, PIN), inspected(endpoint, PIN));
    }

    static Stream<Inspection> invalidInspections() {
        return Stream.of(
                new Inspection("b".repeat(64), "fixture", true, true, 5432, "tcp", LOCAL, PIN),
                new Inspection(ID, "another", true, true, 5432, "tcp", LOCAL, PIN),
                new Inspection(ID, null, true, true, 5432, "tcp", LOCAL, PIN),
                new Inspection(ID, "fixture", false, true, 5432, "tcp", LOCAL, PIN),
                new Inspection(ID, "fixture", true, false, 5432, "tcp", LOCAL, PIN),
                new Inspection(ID, "fixture", true, true, 5433, "tcp", LOCAL, PIN),
                new Inspection(ID, "fixture", true, true, 5432, "udp", LOCAL, PIN),
                inspected(null, PIN), inspected(new Endpoint("127.0.0.1", 49153), PIN),
                inspected(new Endpoint("0.0.0.0", 49152), PIN), inspected(LOCAL, null),
                inspected(LOCAL, new Image(digest("4"), PIN.platformManifestDigest(), PIN.configId())),
                inspected(LOCAL, new Image(PIN.indexDigest(), digest("4"), PIN.configId())),
                inspected(LOCAL, new Image(PIN.indexDigest(), PIN.platformManifestDigest(), digest("4"))));
    }

    @ParameterizedTest
    @MethodSource("invalidInspections")
    void rejectsUnverifiedInspection(Inspection inspection) {
        reject(OWNER, inspection);
    }
}
