package com.example.demo.infrastructure;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.UserDefinedFileAttributeView;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Close after all users of the test filesystem have stopped writing. */
public final class TestStorage implements AutoCloseable {
    private final Entry directory = new Entry();
    private final Entry marker = new Entry();
    private final Entry storage = new Entry();
    private boolean closed;

    enum Step {
        DIRECTORY_CREATED, DIRECTORY_OWNED, BEFORE_MARKER_CREATE, MARKER_CREATED, MARKER_OWNED,
        ROOT_CREATED, BEFORE_ATTRIBUTE_WRITE, ROOT_OWNED
    }

    @FunctionalInterface
    interface Probe {
        void reached(Step step, Path path) throws IOException;
    }

    private TestStorage(Path parent, Probe probe, Step forceAttributeAt) throws IOException {
        validateParent(parent);
        try {
            // Assign only after CREATE_NEW succeeds. A collision never becomes a cleanup target.
            directory.path = Files.createTempDirectory(parent, "therapy-test-");
            directory.identify(Step.DIRECTORY_CREATED, probe, forceAttributeAt);
            probe.reached(Step.DIRECTORY_OWNED, directory.path);

            Path markerName = directory.path.resolve(".therapy-" + UUID.randomUUID());
            probe.reached(Step.BEFORE_MARKER_CREATE, markerName);
            verifyDirectory();
            marker.path = Files.createFile(markerName);
            marker.identify(Step.MARKER_CREATED, probe, forceAttributeAt);
            probe.reached(Step.MARKER_OWNED, marker.path);
            verifyMarker();

            storage.path = Files.createDirectory(directory.path.resolve("storage"));
            storage.identify(Step.ROOT_CREATED, probe, forceAttributeAt);
            probe.reached(Step.ROOT_OWNED, storage.path);
            verifyOwnership();
        } catch (IOException | RuntimeException | Error failure) {
            try {
                rollback();
            } catch (IOException | RuntimeException | Error cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public static TestStorage create() throws IOException {
        return new TestStorage(temporaryParent(), (step, path) -> {}, null);
    }

    // Tests can interrupt acquisition or demand stronger evidence, never supply a target.
    synchronized TestStorage createNestedForTest(Probe probe, Step forceAttributeAt) throws IOException {
        verifyOwnership();
        return new TestStorage(root(), probe, forceAttributeAt);
    }

    public Path root() {
        return storage.path;
    }

    private static Path temporaryParent() throws IOException {
        String value = System.getProperty("java.io.tmpdir");
        if (value == null || value.isBlank()) {
            throw new IOException("Missing temporary directory");
        }
        return Path.of(value);
    }

    static Path checkoutRoot() throws IOException {
        var source = TestStorage.class.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            throw new IOException("Missing TestStorage code source");
        }
        try {
            return discoverCheckout(source.getLocation().toURI());
        } catch (URISyntaxException e) {
            throw new IOException("Invalid TestStorage code source", e);
        }
    }

    static Path discoverCheckout(URI location) throws IOException {
        if (!"file".equalsIgnoreCase(location.getScheme()) || location.getAuthority() != null
                || location.isOpaque() || location.getPath().startsWith("//")) {
            throw new IOException("Expected a local code source");
        }
        Path classes;
        try {
            classes = Path.of(location);
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid code source path", e);
        }
        if (!classes.isAbsolute() || !Files.isDirectory(classes, NOFOLLOW_LINKS)) {
            throw new IOException("Expected a compiled classes directory");
        }
        for (Path dir = classes.toRealPath(); dir.getParent() != null; dir = dir.getParent()) {
            Path git = dir.resolve(".git");
            if (Files.notExists(git, NOFOLLOW_LINKS)) {
                continue;
            }
            Path pom = dir.resolve("backend/pom.xml");
            if (!Files.isDirectory(git, NOFOLLOW_LINKS) || !git.toRealPath().equals(git)
                    || !Files.isRegularFile(pom, NOFOLLOW_LINKS) || !pom.toRealPath().equals(pom)) {
                throw new IOException("Invalid checkout layout");
            }
            return dir;
        }
        throw new IOException("Cannot locate checkout from TestStorage code source");
    }

    static void validateParent(Path parent) throws IOException {
        if (!parent.isAbsolute() || parent.getParent() == null || !parent.equals(parent.normalize())
                || parent.toString().startsWith("\\\\")) {
            throw new IOException("Unsafe temporary directory");
        }
        Path checkout = checkoutRoot();
        if (parent.startsWith(checkout)) {
            throw new IOException("Temporary storage must be outside the checkout");
        }
        Path current = parent.getRoot();
        for (Path part : parent) {
            current = current.resolve(part);
            checkedDirectory(current);
            Path real = current.toRealPath();
            if (!real.equals(current) || real.startsWith(checkout)) {
                throw new IOException("Redirected or in-project temporary directory");
            }
        }
    }

    private static BasicFileAttributes checkedEntry(Path path) throws IOException {
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        // Windows junctions and other reparse points need not report isSymbolicLink().
        if (attrs.isSymbolicLink() || attrs.isOther() || (File.separatorChar == '\\'
                && ((int) Files.getAttribute(path, "dos:attributes", NOFOLLOW_LINKS) & 0x400) != 0)) {
            throw new IOException("Refusing filesystem redirection");
        }
        return attrs;
    }

    private static BasicFileAttributes checkedDirectory(Path path) throws IOException {
        BasicFileAttributes attrs = checkedEntry(path);
        if (!attrs.isDirectory()) {
            throw new IOException("Expected a directory");
        }
        return attrs;
    }

    private static UserDefinedFileAttributeView attributes(Path path) throws IOException {
        var view = Files.getFileAttributeView(path, UserDefinedFileAttributeView.class, NOFOLLOW_LINKS);
        if (view == null) {
            throw new IOException("Cannot establish storage ownership without file keys or attributes");
        }
        return view;
    }

    private static final class Entry {
        private Path path;
        private BasicFileAttributes identity;
        private String attribute;

        void identify(Step created, Probe probe, Step forceAttributeAt) throws IOException {
            var observed = checkedEntry(path);
            boolean correctType = created == Step.MARKER_CREATED ? observed.isRegularFile() : observed.isDirectory();
            if (!correctType || !path.toRealPath().equals(path)) {
                throw new IOException("Unexpected storage entry: " + path);
            }
            probe.reached(created, path);
            // A creation timestamp alone cannot authorize rollback on keyless filesystems.
            if (observed.fileKey() == null || created == forceAttributeAt) {
                attribute = "therapy-" + UUID.randomUUID();
                probe.reached(Step.BEFORE_ATTRIBUTE_WRITE, path);
                if (attributes(path).write(attribute, ByteBuffer.wrap(new byte[]{1})) != 1) {
                    throw new IOException("Cannot mark storage ownership");
                }
            }
            identity = observed;
        }

        void verify() throws IOException {
            if (identity == null) {
                throw new IOException("Cannot safely remove entry without complete ownership evidence: " + path);
            }
            var actual = checkedEntry(path);
            boolean same = identity.fileKey() != null
                    ? identity.fileKey().equals(actual.fileKey())
                    : identity.creationTime().equals(actual.creationTime());
            if (!same || !path.toRealPath().equals(path) || actual.isDirectory() != identity.isDirectory()
                    || actual.isRegularFile() != identity.isRegularFile()
                    || (actual.isRegularFile() && actual.size() != 0)) {
                throw new IOException("Test storage entry was replaced: " + path);
            }
            if (attribute != null) {
                var view = attributes(path);
                var value = ByteBuffer.allocate(1);
                if (view.size(attribute) != 1 || view.read(attribute, value) != 1 || value.get(0) != 1) {
                    throw new IOException("Invalid storage ownership attribute: " + path);
                }
            }
        }
    }

    private void verifyDirectory() throws IOException {
        validateParent(directory.path.getParent());
        directory.verify();
    }

    private void verifyMarker() throws IOException {
        verifyDirectory();
        marker.verify();
    }

    synchronized void verifyOwnership() throws IOException {
        verifyMarker();
        storage.verify();
    }

    // Stop at the first uncertain entry. Keep its ownership chain intact and never
    // traverse contents: even the newly created root may contain an unrelated file.
    private void rollback() throws IOException {
        if (storage.path != null) {
            verifyOwnership();
            Files.delete(storage.path);
        }
        if (marker.path != null) {
            verifyMarker();
            Files.delete(marker.path);
        }
        if (directory.path != null) {
            verifyDirectory();
            Files.delete(directory.path);
        }
    }

    private void collect(Path path, List<Path> deletionOrder) throws IOException {
        Path root = root();
        if (!path.startsWith(root) || !path.equals(path.normalize())) {
            throw new IOException("Outside owned storage");
        }
        if (checkedEntry(path).isDirectory()) {
            if (!Files.getFileStore(root).equals(Files.getFileStore(path))) {
                throw new IOException("Refusing to cross a filesystem boundary");
            }
            try (var entries = Files.newDirectoryStream(path)) {
                for (Path entry : entries) {
                    collect(entry, deletionOrder);
                }
            }
        }
        deletionOrder.add(path);
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        verifyOwnership();
        Path root = root();
        List<Path> deletionOrder = new ArrayList<>();
        collect(root, deletionOrder);
        for (Path entry : deletionOrder) {
            verifyOwnership();
            Path current = root;
            for (Path part : root.relativize(entry)) {
                current = current.resolve(part);
                checkedEntry(current);
            }
            Files.delete(entry);
        }
        verifyMarker();
        Files.delete(marker.path);
        verifyDirectory();
        Files.delete(directory.path);
        closed = true;
    }
}
