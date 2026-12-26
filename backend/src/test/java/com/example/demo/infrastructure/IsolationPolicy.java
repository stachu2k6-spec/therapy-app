package com.example.demo.infrastructure;

import java.sql.SQLException;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class IsolationPolicy {
    record Endpoint(String host, int port) {}

    // Trusted pin and independently resolved inspection evidence use the same named fields.
    // The inspector must establish index -> platform manifest -> config linkage.
    record Image(String indexDigest, String platformManifestDigest, String configId) {
        boolean complete() {
            return digest(indexDigest) && digest(platformManifestDigest) && digest(configId);
        }

        private static boolean digest(String value) {
            return value != null && value.matches("sha256:[0-9a-f]{64}");
        }
    }

    record Ownership(String containerId, String fixtureToken, Endpoint endpoint, Image approvedImage) {}

    // Only report a binding after verifying a single publication for 5432/tcp on the local daemon.
    record Inspection(String containerId, String fixtureToken, boolean running, boolean localDaemon,
                      int containerPort, String protocol, Endpoint binding, Image image) {}

    @FunctionalInterface
    interface Inspector {
        Inspection inspect() throws SQLException;
    }

    @FunctionalInterface
    interface ExternalKeys {
        // All untrusted source names before precedence resolution, including shadowed entries.
        Collection<String> names();
    }

    private static final Pattern SEPARATORS = Pattern.compile("[^a-z0-9]");
    private static final List<String> FORBIDDEN = List.of(
            "dburl", "dbusername", "dbuser", "dbpassword", "dbhost", "dbport", "dbname",
            "database", "datasource", "jdbc", "postgres", "pghost", "pgport", "pgdatabase",
            "pguser", "pgpassword", "pgpassfile", "pgservice", "pgoptions",
            "therapystorage",
            "spring", "contextinitializerclasses", "configlocation",
            "hibernate", "jakartapersistence", "javaxpersistence", "jpa", "flyway", "liquibase",
            "docker", "testcontainers", "tchost", "hubimagenameprefix", "imagenamesubstitutor");

    static void checkExternalKeys(Collection<String> names) throws SQLException {
        require(names != null);
        for (String name : names) {
            require(name != null);
            String key = SEPARATORS.matcher(name.toLowerCase(Locale.ROOT)).replaceAll("");
            require(!key.isEmpty() && FORBIDDEN.stream().noneMatch(key::startsWith));
        }
    }

    private final Ownership owner;
    private final Inspector inspector;
    private final ExternalKeys keys;

    IsolationPolicy(Ownership owner, Inspector inspector, ExternalKeys keys) {
        this.owner = owner;
        this.inspector = inspector;
        this.keys = keys;
    }

    Endpoint verify() throws SQLException {
        require(keys != null && inspector != null && owner != null);
        checkExternalKeys(keys.names());
        require(owner.containerId() != null && owner.containerId().matches("[0-9a-f]{64}"));
        require(owner.fixtureToken() != null && !owner.fixtureToken().isBlank());
        Endpoint endpoint = owner.endpoint();
        require(endpoint != null && "127.0.0.1".equals(endpoint.host()));
        require(endpoint.port() > 0 && endpoint.port() <= 65535 && endpoint.port() != 5432);
        require(owner.approvedImage() != null && owner.approvedImage().complete());

        Inspection observed = inspector.inspect();
        require(observed != null && observed.running() && observed.localDaemon());
        require(owner.containerId().equals(observed.containerId())
                && owner.fixtureToken().equals(observed.fixtureToken()));
        require(observed.containerPort() == 5432 && "tcp".equals(observed.protocol())
                && endpoint.equals(observed.binding()));
        require(owner.approvedImage().equals(observed.image()));
        return endpoint;
    }

    private static void require(boolean valid) throws SQLException {
        if (!valid) {
            throw new SQLException("Isolation evidence rejected");
        }
    }
}
