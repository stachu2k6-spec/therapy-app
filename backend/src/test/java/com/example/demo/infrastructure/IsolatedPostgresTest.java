package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolationPolicy.Image;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

import static java.nio.charset.StandardCharsets.UTF_8;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IsolatedPostgresTest {
    private static final ExposedPort TCP = ExposedPort.tcp(5432);
    private static final Ports.Binding LOCAL = Ports.Binding.bindIpAndPort("127.0.0.1", 49152);

    @Test
    void skipsOnlyWindowsEnvironmentBookkeeping() throws SQLException {
        var names = IsolatedPostgres.environmentKeys(Set.of("=::", "PATH"), true);
        assertEquals(List.of("PATH"), names);
        IsolationPolicy.checkExternalKeys(names);
        names.add("=::"); // Same name from a JVM property must still fail.
        assertThrows(SQLException.class, () -> IsolationPolicy.checkExternalKeys(names));
    }

    @Test
    void rejectsBookkeepingNameOutsideWindows() {
        var names = IsolatedPostgres.environmentKeys(Set.of("=::"), false);
        assertThrows(SQLException.class, () -> IsolationPolicy.checkExternalKeys(names));
    }

    @Test
    void rejectsMalformedAndProtectedKeysAlongsideWindowsBookkeeping() {
        for (String key : List.of("", "=", "=:", "=:::", "==::", "=:: ", "::", "=::DB_PASSWORD",
                "=SPRING_DATASOURCE_URL", "PGHOST", "DOCKER_HOST", "TESTCONTAINERS_REUSE_ENABLE")) {
            var names = IsolatedPostgres.environmentKeys(Set.of("=::", key), true);
            assertThrows(SQLException.class, () -> IsolationPolicy.checkExternalKeys(names), key);
        }
    }

    @Test
    void acceptsOnlyOneConcreteLoopbackPublication() {
        assertEquals(new IsolationPolicy.Endpoint("127.0.0.1", 49152),
                IsolatedPostgres.binding(new Ports(TCP, LOCAL)));
        rejected(new Ports());
        rejected(new Ports(ExposedPort.udp(5432), LOCAL));
        rejected(new Ports(ExposedPort.tcp(5433), LOCAL));
        for (String host : new String[]{"", "0.0.0.0", "::", "::1", "localhost", "127.0.0.2"}) {
            rejected(new Ports(TCP, new Ports.Binding(host, "49152")));
        }
        for (String port : new String[]{null, "", "0", "5432", "65536", "5000-5010"}) {
            rejected(new Ports(TCP, new Ports.Binding("127.0.0.1", port)));
        }
    }

    @Test
    void rejectsAdditionalPortsAndAdditionalBindingsOnTheSamePort() {
        var ports = new Ports(TCP, LOCAL);
        ports.bind(ExposedPort.tcp(8080), LOCAL);
        rejected(ports);
        var duplicate = new Ports(TCP, LOCAL);
        duplicate.bind(TCP, Ports.Binding.bindIpAndPort("0.0.0.0", 49153));
        rejected(duplicate);
    }

    private static void rejected(Ports ports) {
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.binding(ports));
    }

    private static final String INDEX = "application/vnd.oci.image.index.v1+json";
    private static final String MANIFEST = "application/vnd.oci.image.manifest.v1+json";
    private static final String CONFIG = "application/vnd.oci.image.config.v1+json";
    private static final String PLATFORM = """
            {"os":"linux","architecture":"amd64"}""";
    private static final UnaryOperator<String> KEEP = value -> value;

    private record Blob(String path, byte[] bytes) {
        Blob(String json) {
            this("blobs/sha256/" + hash(json), json.getBytes(UTF_8));
        }

        String digest() {
            return "sha256:" + path.substring("blobs/sha256/".length());
        }

        private static String hash(String json) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(json.getBytes(UTF_8)));
            } catch (NoSuchAlgorithmException e) {
                throw new AssertionError(e);
            }
        }
    }

    private record Chain(Blob index, Blob manifest, Blob config) {
        Image image() {
            return new Image(index.digest(), manifest.digest(), config.digest());
        }

        List<Blob> blobs() {
            return List.of(index, manifest, config);
        }

        void reject() {
            rejectedArchive(image(), archive(blobs()));
        }
    }

    // Rehash each edited document and rebuild its parents so descriptor failures
    // are independent of the three byte-level digest checks.
    private static Chain chain(UnaryOperator<String> editIndex, UnaryOperator<String> editManifest, String metadata) {
        var config = new Blob(metadata);
        var manifest = new Blob(editManifest.apply("""
                {"schemaVersion":2,"mediaType":"%s","layers":[],
                 "config":{"mediaType":"%s","digest":"%s","size":%d}}
                """.formatted(MANIFEST, CONFIG, config.digest(), config.bytes.length)));
        var index = new Blob(editIndex.apply("""
                {"schemaVersion":2,"mediaType":"%s","manifests":[
                 {"mediaType":"%s","digest":"%s","size":%d,"platform":%s}]}
                """.formatted(INDEX, MANIFEST, manifest.digest(), manifest.bytes.length, PLATFORM)));
        return new Chain(index, manifest, config);
    }

    private static byte[] archive(List<Blob> blobs) {
        return archive(blobs, null);
    }

    private static byte[] archive(List<Blob> blobs, Blob contiguousFile) {
        var out = new ByteArrayOutputStream();
        try (var tar = new TarArchiveOutputStream(out, 512)) {
            for (var blob : blobs) {
                var entry = blob == contiguousFile
                        ? new TarArchiveEntry(blob.path, (byte) '7') : new TarArchiveEntry(blob.path);
                entry.setSize(blob.bytes.length);
                tar.putArchiveEntry(entry);
                tar.write(blob.bytes);
                tar.closeArchiveEntry();
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return out.toByteArray();
    }

    private static void rejectedArchive(Image image, byte[] bytes) {
        assertThrows(IllegalStateException.class,
                () -> IsolatedPostgres.verifyArchive(new ByteArrayInputStream(bytes), image));
    }

    @Test
    void verifiesOriginalBlobsInEveryOrderIgnoringGeneratedIndexAndLayers() {
        var chain = chain(s -> s.replace("[", """
                [{"digest":"sha256:%s","platform":{"os":"linux","architecture":"arm64"},
                  "mediaType":"%s","size":42},
                """.formatted("1".repeat(64), MANIFEST)), KEEP, PLATFORM);
        for (var first : chain.blobs()) {
            for (var second : chain.blobs()) {
                if (first == second) {
                    continue;
                }
                var order = new ArrayList<>(chain.blobs());
                order.remove(first);
                order.remove(second);
                order.add(0, first);
                order.add(1, new Blob("index.json", "{}".getBytes(UTF_8)));
                order.add(2, new Blob("layer", new byte[1_048_577]));
                order.add(3, second);
                assertEquals(new IsolatedPostgres.Evidence(chain.image(), chain.manifest.bytes.length),
                        IsolatedPostgres.verifyArchive(new ByteArrayInputStream(archive(order)), chain.image()));
            }
        }
    }

    @Test
    void rejectsMissingDuplicateEmptyOversizedAndTamperedBytesForEachDigest() {
        // All three documents end in whitespace. Mutating it keeps JSON and descriptor sizes valid.
        var chain = chain(KEEP, KEEP, PLATFORM + "\n");
        for (var target : chain.blobs()) {
            var entries = new ArrayList<>(chain.blobs());
            entries.add(target);
            rejectedArchive(chain.image(), archive(entries));
            entries.removeIf(target::equals);
            entries.add(new Blob("index.json", chain.index.bytes));
            rejectedArchive(chain.image(), archive(entries));
            var changed = target.bytes.clone();
            changed[changed.length - 1] = ' ';
            for (var bytes : List.of(new byte[0], new byte[1_048_577], changed)) {
                entries.add(new Blob(target.path, bytes));
                rejectedArchive(chain.image(), archive(entries));
                entries.remove(entries.size() - 1);
            }
        }
    }

    @Test
    void rejectsNonRegularTargetWithMatchingBytes() {
        var chain = chain(KEEP, KEEP, PLATFORM);
        rejectedArchive(chain.image(), archive(chain.blobs(), chain.index));
    }

    @Test
    void rejectsTruncatedBlobsMissingEndRecordsAndTrailingEntries() {
        var chain = chain(KEEP, KEEP, PLATFORM);
        var bytes = archive(chain.blobs());
        for (int length : new int[]{513, 1537, 2561, bytes.length - 512, bytes.length - 1}) {
            rejectedArchive(chain.image(), Arrays.copyOf(bytes, length));
        }
        var extra = Arrays.copyOf(bytes, bytes.length + 512);
        extra[bytes.length] = 1;
        rejectedArchive(chain.image(), extra);
    }

    @Test
    void rejectsInvalidDigestSizeAndTypeOnBothDescriptorLinks() {
        List<UnaryOperator<String>> edits = List.of(
                s -> s.replaceFirst("sha256:[a-f0-9]{64}", "sha256:" + "0".repeat(64)),
                s -> s.replace("digest", "missing"),
                s -> s.replace("size", "missing"),
                s -> s.replaceFirst("\"size\":\\d+", "\"size\":1"),
                s -> s.replaceFirst("\"size\":(\\d+)", "\"size\":\"$1\""),
                s -> s.replaceFirst("\"size\":(\\d+)", "\"size\":$1.0"),
                s -> s.replaceFirst("\"size\":\\d+", "\"size\":4294967297"),
                s -> s.replace("\"size\"", "\"size\":1,\"size\""));
        for (var edit : edits) {
            chain(edit, KEEP, PLATFORM).reject();
            chain(KEEP, edit, PLATFORM).reject();
        }
        chain(s -> s.replace(MANIFEST, CONFIG), KEEP, PLATFORM).reject();
        chain(KEEP, s -> s.replace(CONFIG, MANIFEST), PLATFORM).reject();
        chain(KEEP, s -> s.replace("config\"", "absent\""), PLATFORM).reject();
    }

    @Test
    void rejectsWrongMissingOrAmbiguousPlatform() {
        for (String metadata : List.of("{}", PLATFORM.replace("linux", "windows"),
                PLATFORM.replace("amd64", "arm64"), PLATFORM.replace("\"amd64\"", "null"))) {
            chain(s -> s.replace(PLATFORM, metadata), KEEP, PLATFORM).reject();
            chain(KEEP, KEEP, metadata).reject();
        }
        chain(s -> s.replace("platform", "missing"), KEEP, PLATFORM).reject();
        chain(s -> s.replace("]}", "," + s.substring(s.indexOf('[') + 1)), KEEP, PLATFORM).reject();
    }

    @Test
    void rejectsMalformedDocumentsEvenWithMatchingHashes() {
        for (String invalid : List.of("{", "[]", "null", " ", PLATFORM + "{}")) {
            chain(s -> invalid, KEEP, PLATFORM).reject();
            chain(KEEP, s -> invalid, PLATFORM).reject();
            chain(KEEP, KEEP, invalid).reject();
        }
        chain(s -> s.replace(INDEX, CONFIG), KEEP, PLATFORM).reject();
        chain(KEEP, s -> s.replace(MANIFEST, INDEX), PLATFORM).reject();
        chain(s -> s.replace("Version\":2", "Version\":1"), KEEP, PLATFORM).reject();
        chain(KEEP, s -> s.replace("Version\":2", "Version\":1"), PLATFORM).reject();
        chain(s -> s.replace("manifests", "missing"), KEEP, PLATFORM).reject();
        chain(KEEP, s -> s.replace("layers", "missing"), PLATFORM).reject();
    }

    @Test
    void requiresIndexIdAndMatchingPostgresRepositoryOnLinuxAmd64() {
        String index = "sha256:5bf055c7e002b432aea71501b03b09c53097f68e4456a87529efb48637fae579";
        String config = "sha256:d476eb14946f8bdb46d61e914fdba97ba0d471db07f0d96b111235dff4b1489c";
        for (String repo : List.of("postgres", "library/postgres", "docker.io/library/postgres")) {
            IsolatedPostgres.requireImageIdentity(index, "linux", "amd64", List.of(repo + "@" + index));
        }
        var refs = List.of("postgres@" + index);
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.requireImageIdentity(config, "linux", "amd64", refs));
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.requireImageIdentity(index, "linux", "arm64", refs));
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.requireImageIdentity(index, "windows", "amd64", refs));
        for (var ref : List.of("other@" + index, "postgres@" + config)) {
            assertThrows(IllegalStateException.class,
                    () -> IsolatedPostgres.requireImageIdentity(index, "linux", "amd64", List.of(ref)));
        }
    }

    @Test
    void requiresCompleteRawContainerManifestDescriptor() {
        var chain = chain(KEEP, KEEP, PLATFORM);
        var evidence = IsolatedPostgres.verifyArchive(new ByteArrayInputStream(archive(chain.blobs())), chain.image());
        String key = "ImageManifestDescriptor";
        var fields = Map.<String, Object>of("digest", chain.manifest.digest(), "mediaType", MANIFEST,
                "size", evidence.manifestSize(), "platform", Map.of("os", "linux", "architecture", "amd64"));
        IsolatedPostgres.requireContainerDescriptor(Map.of(key, fields), evidence);
        var changed = new HashMap<>(fields);
        changed.put("size", (long) evidence.manifestSize());
        IsolatedPostgres.requireContainerDescriptor(Map.of(key, changed), evidence);
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.requireContainerDescriptor(null, evidence));
        assertThrows(IllegalStateException.class, () -> IsolatedPostgres.requireContainerDescriptor(Map.of(), evidence));
        assertThrows(IllegalStateException.class,
                () -> IsolatedPostgres.requireContainerDescriptor(Map.of(key, "invalid"), evidence));
        var invalid = Map.of("digest", List.of(chain.index.digest(), chain.config.digest(), "invalid"),
                "mediaType", List.of(INDEX, CONFIG),
                "size", List.of(1, (double) evidence.manifestSize(), String.valueOf(evidence.manifestSize())),
                "platform", List.of("linux/amd64", Map.of(), Map.of("os", "linux", "architecture", "arm64"),
                        Map.of("os", "windows", "architecture", "amd64")));
        for (var field : fields.keySet()) {
            changed.clear();
            changed.putAll(fields);
            changed.remove(field);
            assertThrows(IllegalStateException.class,
                    () -> IsolatedPostgres.requireContainerDescriptor(Map.of(key, changed), evidence));
            for (var value : invalid.get(field)) {
                changed.put(field, value);
                assertThrows(IllegalStateException.class,
                        () -> IsolatedPostgres.requireContainerDescriptor(Map.of(key, changed), evidence));
            }
        }
    }
}
