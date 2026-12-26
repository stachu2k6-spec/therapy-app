package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolationPolicy.Endpoint;
import com.example.demo.infrastructure.IsolationPolicy.Image;
import com.example.demo.infrastructure.IsolationPolicy.Inspection;
import com.example.demo.infrastructure.IsolationPolicy.Ownership;
import com.example.demo.infrastructure.VerifiedDataSource.Identity;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Ports;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.postgresql.PGProperty;
import org.postgresql.jdbc.PgConnection;
import org.postgresql.util.HostSpec;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.dockerclient.NpipeSocketClientProviderStrategy;
import org.testcontainers.dockerclient.TransportConfig;
import org.testcontainers.images.RemoteDockerImage;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.ImageNameSubstitutor;
import org.testcontainers.utility.TestcontainersConfiguration;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;

final class IsolatedPostgres implements AutoCloseable {
    private static final Image APPROVED = new Image(
            "sha256:5bf055c7e002b432aea71501b03b09c53097f68e4456a87529efb48637fae579",
            "sha256:07315615d76e42127d2030b527f049d8a0af49e64f2b6fe6fcde26f9ce4bf786",
            "sha256:d476eb14946f8bdb46d61e914fdba97ba0d471db07f0d96b111235dff4b1489c");
    private static final String REPOSITORY = "docker.io/library/postgres";
    static final String DIGEST_REF = REPOSITORY + "@" + APPROVED.indexDigest();
    static final String PIN = REPOSITORY + ":18.7@" + APPROVED.indexDigest();
    private static final String LABEL = "com.example.demo.fixture";
    private static final String LOOPBACK = "127.0.0.1";
    private static final ExposedPort POSTGRES = ExposedPort.tcp(5432);
    private static final SecureRandom RANDOM = new SecureRandom();

    // Administrative bootstrap role only. A restricted role needs its own identity reader.
    private static final String IDENTITY_SQL = """
            SELECT current_database(), current_user, current_setting('server_version_num'),
                   system_identifier::text FROM pg_catalog.pg_control_system()
            """;

    private final String database = "db_" + randomHex(16);
    private final String role = "role_" + randomHex(16);
    private final String password = randomHex(32);
    private final String token = randomHex(32);
    private final DockerClient docker;
    private final String daemonId;
    private final GenericContainer<?> container;
    private Evidence evidence;
    private String id;
    private IsolationPolicy policy;
    private Identity identity;
    private VerifiedDataSource source;

    private IsolatedPostgres(DockerClient docker) {
        this.docker = docker;
        daemonId = localDaemon();
        var image = DockerImageName.parse(DIGEST_REF);
        require(DIGEST_REF.equals(ImageNameSubstitutor.instance().apply(image).asCanonicalNameString()));
        // Pull by digest alone. DockerImageName treats a tag before @ as part of the repository.
        container = new GenericContainer<>(new RemoteDockerImage(image)
                .withImageNameSubstitutor(ImageNameSubstitutor.noop()));
        require(container.getCreateContainerCmdModifiers().isEmpty());
        container.withReuse(false).withStartupAttempts(1)
                .withLabel(LABEL, token)
                .withEnv("POSTGRES_DB", database)
                .withEnv("POSTGRES_USER", role)
                .withEnv("POSTGRES_PASSWORD_FILE", "/run/fixture-password")
                .withCopyToContainer(Transferable.of(password, 0444), "/run/fixture-password")
                .withExposedPorts(5432)
                .withCreateContainerCmdModifier(this::configure)
                .waitingFor(Wait.forSuccessfulCommand(
                        "test \"$(cat /proc/1/comm)\" = postgres && "
                        + "pg_isready -q -t 2 -h 127.0.0.1 -p 5432 -U \"$POSTGRES_USER\" -d \"$POSTGRES_DB\"")
                        .withStartupTimeout(Duration.ofSeconds(90)));
    }

    static IsolatedPostgres start() throws Exception {
        IsolationPolicy.checkExternalKeys(externalKeys());
        var factory = DockerClientFactory.instance();
        checkTransport(factory);
        var fixture = new IsolatedPostgres(factory.client());
        try {
            fixture.initialize();
            return fixture;
        } catch (Exception | Error failure) {
            try {
                fixture.close();
            } catch (RuntimeException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    static List<String> environmentKeys() {
        return environmentKeys(System.getenv().keySet(), File.separatorChar == '\\');
    }

    static List<String> environmentKeys(Set<String> keys, boolean windows) {
        var names = new ArrayList<>(keys);
        // Windows environment bookkeeping only. System properties are added separately.
        if (windows) {
            names.remove("=::");
        }
        return names;
    }

    static List<String> externalKeys() {
        var names = environmentKeys();
        names.addAll(System.getProperties().stringPropertyNames());
        require(System.getProperty("socksProxyHost") == null
                && Files.notExists(Path.of(System.getProperty("user.home"), ".docker-java.properties"))
                && IsolatedPostgres.class.getResource("/docker-java.properties") == null);
        var config = TestcontainersConfiguration.getInstance();
        // Testcontainers persists its successful strategy between runs.
        var user = config.getUserProperties();
        for (String key : user.stringPropertyNames()) {
            require("docker.client.strategy".equals(key)
                    && NpipeSocketClientProviderStrategy.class.getName().equals(user.getProperty(key)));
        }
        require(config.getClasspathProperties().isEmpty());
        return names;
    }

    private static void checkTransport(DockerClientFactory factory) {
        var transport = factory.getTransportConfig();
        require(factory.isUsing(NpipeSocketClientProviderStrategy.class));
        requireLocalPipe(transport);
    }

    static void requireLocalPipe(TransportConfig transport) {
        require("npipe:////./pipe/docker_engine".equals(transport.getDockerHost().toString())
                && transport.getSslConfig() == null);
    }

    private String localDaemon() {
        checkTransport(DockerClientFactory.instance());
        return checkedDaemon(docker).getId();
    }

    static Info checkedDaemon(DockerClient docker) {
        var info = docker.infoCmd().exec();
        require("Docker Desktop".equals(info.getOperatingSystem())
                && "linux".equals(info.getOsType())
                && Set.of("x86_64", "amd64").contains(info.getArchitecture())
                && info.getId() != null && !info.getId().isBlank());
        return info;
    }

    private void configure(CreateContainerCmd command) {
        require(daemonId.equals(localDaemon()) && DIGEST_REF.equals(command.getImage()));
        evidence = exportedImage(docker);
        inspectedImage();
        command.withImage(PIN).withPlatform("linux/amd64").withExposedPorts(POSTGRES);
        command.getHostConfig().withPublishAllPorts(false)
                .withPortBindings(new Ports(POSTGRES, Ports.Binding.bindIp(LOOPBACK)));
    }

    private static final String INDEX = "application/vnd.oci.image.index.v1+json";
    private static final String MANIFEST = "application/vnd.oci.image.manifest.v1+json";
    private static final String CONFIG = "application/vnd.oci.image.config.v1+json";
    private static final int MAX_BLOB = 1_048_576;
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    record Evidence(Image image, int manifestSize) {}

    static Evidence exportedImage(DockerClient docker) {
        try (var stream = docker.saveImageCmd(DIGEST_REF).exec()) {
            return verifyArchive(stream, APPROVED);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot close image export", e);
        }
    }

    static Evidence verifyArchive(InputStream stream, Image expected) {
        require(expected != null && expected.complete());
        // Docker generates index.json for the export. Only the original digest paths count.
        var targets = Map.of(blobPath(expected.indexDigest()), expected.indexDigest(),
                blobPath(expected.platformManifestDigest()), expected.platformManifestDigest(),
                blobPath(expected.configId()), expected.configId());
        var blobs = new HashMap<String, byte[]>();
        try (var buffered = new BufferedInputStream(stream);
             var tar = new TarArchiveInputStream(buffered, 512)) {
            var sha = MessageDigest.getInstance("SHA-256");
            long end = 0;
            for (var entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                long size = entry.getSize();
                require(entry.isCheckSumOK() && size >= 0);
                end = tar.getBytesRead() + ((size + 511) / 512) * 512;
                String digest = targets.get(entry.getName());
                if (digest == null) {
                    continue;
                }
                require(!blobs.containsKey(digest) && entry.isFile() && !entry.isSparse()
                        && (entry.getLinkFlag() == 0 || entry.getLinkFlag() == '0')
                        && size > 0 && size <= MAX_BLOB);
                byte[] bytes = tar.readNBytes((int) size);
                require(bytes.length == size && digest.equals("sha256:" + HexFormat.of().formatHex(sha.digest(bytes))));
                blobs.put(digest, bytes);
            }
            // With a one-record block, EOF must consume exactly two zero records.
            require(tar.getBytesRead() == end + 1024 && blobs.size() == 3);
            byte[] padding = new byte[512];
            for (int n; (n = buffered.readNBytes(padding, 0, padding.length)) != 0;) {
                require(n == padding.length);
                for (byte value : padding) {
                    require(value == 0);
                }
            }

            var index = document(blobs.get(expected.indexDigest()));
            var manifest = blobs.get(expected.platformManifestDigest());
            var config = blobs.get(expected.configId());
            schema(index, INDEX);
            require(index.path("manifests").isArray());
            int matches = 0;
            for (var descriptor : index.path("manifests")) {
                var platform = descriptor.path("platform");
                if (expected.platformManifestDigest().equals(string(descriptor, "digest"))
                        || ("linux".equals(string(platform, "os")) && "amd64".equals(string(platform, "architecture")))) {
                    requirePlatform(platform);
                    descriptor(descriptor, MANIFEST, expected.platformManifestDigest(), manifest.length);
                    matches++;
                }
            }
            require(matches == 1);
            var parsed = document(manifest);
            schema(parsed, MANIFEST);
            require(parsed.path("layers").isArray());
            descriptor(parsed.path("config"), CONFIG, expected.configId(), config.length);
            requirePlatform(document(config));
            return new Evidence(expected, manifest.length);
        } catch (IOException | NoSuchAlgorithmException | JacksonException e) {
            throw new IllegalStateException("Cannot verify image export", e);
        }
    }

    private static String blobPath(String digest) {
        return "blobs/sha256/" + digest.substring(7);
    }

    static JsonNode document(byte[] bytes) throws IOException {
        var node = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        require(node != null && node.isObject());
        return node;
    }

    static String string(JsonNode node, String key) {
        var field = node.path(key);
        return field.isString() ? field.asString() : null;
    }

    private static void schema(JsonNode document, String type) {
        var version = document.path("schemaVersion");
        require(version.isIntegralNumber() && version.canConvertToInt() && version.intValue() == 2
                && type.equals(string(document, "mediaType")));
    }

    private static void descriptor(JsonNode node, String type, String digest, int length) {
        var size = node.path("size");
        require(type.equals(string(node, "mediaType")) && digest.equals(string(node, "digest"))
                && size.isIntegralNumber() && size.canConvertToInt() && size.intValue() == length);
    }

    private static void requirePlatform(JsonNode node) {
        require("linux".equals(string(node, "os")) && "amd64".equals(string(node, "architecture")));
    }

    static void requireContainerDescriptor(Map<String, Object> raw, Evidence verified) {
        Object field = raw == null ? null : raw.get("ImageManifestDescriptor");
        require(field instanceof Map<?, ?>);
        var descriptor = (Map<?, ?>) field;
        var size = descriptor.get("size");
        require(MANIFEST.equals(descriptor.get("mediaType"))
                && verified.image().platformManifestDigest().equals(descriptor.get("digest"))
                && (Integer.valueOf(verified.manifestSize()).equals(size)
                    || Long.valueOf(verified.manifestSize()).equals(size))
                && descriptor.get("platform") instanceof Map<?, ?> platform
                && "linux".equals(platform.get("os")) && "amd64".equals(platform.get("architecture")));
    }

    private void inspectedImage() {
        var image = docker.inspectImageCmd(DIGEST_REF).exec();
        require(APPROVED.equals(evidence.image()));
        requireImageIdentity(image.getId(), image.getOs(), image.getArch(), image.getRepoDigests());
    }

    static void requireImageIdentity(String id, String os, String arch, List<String> references) {
        requireIndexIdentity(id, os, arch);
        require(approvedReference(references) != null);
    }

    static void requireIndexIdentity(String id, String os, String arch) {
        require("linux".equals(os) && "amd64".equals(arch) && APPROVED.indexDigest().equals(id));
    }

    static String approvedReference(List<String> references) {
        return references == null ? null : references.stream().filter(ref -> DIGEST_REF.equals(ref)
                || ("postgres@" + APPROVED.indexDigest()).equals(ref)
                || ("library/postgres@" + APPROVED.indexDigest()).equals(ref)).findFirst().orElse(null);
    }

    private void initialize() throws Exception {
        container.start();
        id = container.getContainerId();
        var owner = new Ownership(id, token, inspect().binding(), APPROVED);
        policy = new IsolationPolicy(owner, this::inspect, IsolatedPostgres::externalKeys);
        policy.verify();
        var result = container.execInContainer("psql", "-XAtw", "-v", "ON_ERROR_STOP=1",
                "-h", "/var/run/postgresql", "-p", "5432", "-U", role, "-d", database,
                "-c", IDENTITY_SQL);
        require(result.getExitCode() == 0);
        String[] row = result.getStdout().strip().split("[|]", -1);
        require(row.length == 4 && database.equals(row[0]) && role.equals(row[1])
                && "180007".equals(row[2]) && row[3].matches("[1-9][0-9]{0,19}"));
        identity = new Identity(database, role, 180007, row[3]);
        source = verified(identity);
    }

    private Inspection inspect() {
        require(daemonId.equals(localDaemon()));
        inspectedImage();
        return VerifiedContainerInspector.inspect(id, daemonId, evidence, PIN, LABEL);
    }

    static void verifyDescriptor(JsonNode root, Evidence verified) {
        String key = "ImageManifestDescriptor";
        requireContainerDescriptor(Map.of(key, JSON.convertValue(root.path(key), Object.class)), verified);
    }

    static Endpoint binding(Ports ports) {
        var all = ports.getBindings();
        require(all.size() == 1);
        var bindings = all.get(POSTGRES);
        require(bindings != null && bindings.length == 1 && bindings[0] != null);
        var binding = bindings[0];
        require(LOOPBACK.equals(binding.getHostIp()) && binding.getHostPortSpec() != null
                && binding.getHostPortSpec().matches("[1-9][0-9]{0,4}"));
        int port = Integer.parseInt(binding.getHostPortSpec());
        require(port <= 65535 && port != 5432);
        return new Endpoint(binding.getHostIp(), port);
    }

    VerifiedDataSource dataSource() {
        return source;
    }

    Identity identity() {
        return identity;
    }

    VerifiedDataSource withWrongClusterForTest() {
        return verified(new Identity(database, role, 180007, "0"));
    }

    private VerifiedDataSource verified(Identity expected) {
        return new VerifiedDataSource(policy, expected, this::open, IsolatedPostgres::readIdentity);
    }

    private Connection open(Endpoint endpoint) throws SQLException {
        var properties = new Properties();
        PGProperty.PG_HOST.set(properties, endpoint.host());
        PGProperty.PG_PORT.set(properties, endpoint.port());
        PGProperty.PG_DBNAME.set(properties, database);
        PGProperty.USER.set(properties, role);
        PGProperty.PASSWORD.set(properties, password);
        PGProperty.CONNECT_TIMEOUT.set(properties, 5);
        PGProperty.SOCKET_TIMEOUT.set(properties, 10);
        PGProperty.SSL_MODE.set(properties, "disable");
        PGProperty.GSS_ENC_MODE.set(properties, "disable");
        var host = new HostSpec(endpoint.host(), endpoint.port());
        String url = "jdbc:postgresql://" + endpoint.host() + ":" + endpoint.port() + "/" + database;
        return new PgConnection(new HostSpec[]{host}, properties, url);
    }

    static Identity readIdentity(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var rows = statement.executeQuery(IDENTITY_SQL)) {
            if (rows.next()) {
                var value = new Identity(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4));
                if (!rows.next()) {
                    return value;
                }
            }
            throw new SQLException("Unexpected identity row count");
        }
    }

    @Override
    public void close() {
        if (source != null) {
            source.close();
        }
        String created = container.getContainerId();
        if (created != null) {
            require(daemonId.equals(localDaemon()) && created.matches("[0-9a-f]{64}")
                    && (id == null || id.equals(created)));
            try {
                var actual = docker.inspectContainerCmd(created).exec();
                require(created.equals(actual.getId()) && token.equals(actual.getConfig().getLabels().get(LABEL)));
            } catch (NotFoundException gone) {
                return;
            }
            container.stop();
            try {
                docker.inspectContainerCmd(created).exec();
                throw new IllegalStateException("Fixture container still present");
            } catch (NotFoundException gone) {
                // Confirm removal even if Testcontainers swallowed a cleanup error.
            }
        }
    }

    private static String randomHex(int bytes) {
        byte[] value = new byte[bytes];
        RANDOM.nextBytes(value);
        return HexFormat.of().formatHex(value);
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException("Disposable PostgreSQL evidence rejected");
        }
    }
}
