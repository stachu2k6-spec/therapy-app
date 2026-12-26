package com.example.demo.infrastructure;

import com.example.demo.StorageProperties;
import com.example.demo.infrastructure.TestStorage.Step;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.EnumMap;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.abort;

class TestStorageTest {
    private static final class InterruptedAcquisition implements TestStorage.Probe {
        final IOException failure = new IOException("Injected acquisition failure");
        final EnumMap<Step, Path> paths = new EnumMap<>(Step.class);
        private final Step stop;
        private final boolean atWrite;

        InterruptedAcquisition(Step stop, boolean atWrite) {
            this.stop = stop;
            this.atWrite = atWrite;
        }

        @Override
        public void reached(Step step, Path path) throws IOException {
            paths.put(step, path);
            if (atWrite ? step == Step.BEFORE_ATTRIBUTE_WRITE && path.equals(paths.get(stop)) : step == stop) {
                throw failure;
            }
        }

        void interrupt(TestStorage sandbox) {
            assertSame(failure, assertThrows(IOException.class,
                    () -> sandbox.createNestedForTest(this, atWrite ? stop : null)));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"DIRECTORY_OWNED", "MARKER_OWNED", "ROOT_OWNED"})
    void removesOnlyCompletedAcquisitions(Step stop) throws IOException {
        try (var sandbox = TestStorage.create()) {
            Path unrelated = Files.writeString(sandbox.root().resolve("unrelated"), "keep");
            var injection = new InterruptedAcquisition(stop, false);
            injection.interrupt(sandbox);
            assertEquals(0, injection.failure.getSuppressed().length);
            assertTrue(Files.notExists(injection.paths.get(Step.DIRECTORY_CREATED), NOFOLLOW_LINKS));
            assertEquals("keep", Files.readString(unrelated));
            sandbox.verifyOwnership();
        }
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"DIRECTORY_CREATED", "MARKER_CREATED", "ROOT_CREATED"})
    void retainsEntriesWithIncompleteIdentity(Step stop) throws IOException {
        checkIncompleteOwnership(stop, false);
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"DIRECTORY_CREATED", "MARKER_CREATED", "ROOT_CREATED"})
    void retainsEntriesWhenOwnershipAttributeCannotBeWritten(Step stop) throws IOException {
        checkIncompleteOwnership(stop, true);
    }

    private void checkIncompleteOwnership(Step stop, boolean atWrite) throws IOException {
        try (var sandbox = TestStorage.create()) {
            var injection = new InterruptedAcquisition(stop, atWrite);
            injection.interrupt(sandbox);
            Path uncertain = injection.paths.get(stop);
            assertTrue(Files.exists(uncertain, NOFOLLOW_LINKS));
            for (Path path : injection.paths.values()) {
                assertTrue(Files.exists(path, NOFOLLOW_LINKS));
            }
            var suppressed = injection.failure.getSuppressed();
            assertEquals(1, suppressed.length);
            assertInstanceOf(IOException.class, suppressed[0]);
            assertTrue(suppressed[0].getMessage().contains("without complete ownership evidence"));
            assertTrue(suppressed[0].getMessage().contains(uncertain.toString()));
        }
    }

    @Test
    void neverAdoptsAnExistingMarkerWhenCreationFails() throws IOException {
        try (var sandbox = TestStorage.create()) {
            var paths = new EnumMap<Step, Path>(Step.class);
            var failure = assertThrows(FileAlreadyExistsException.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        paths.put(step, path);
                        if (step == Step.BEFORE_MARKER_CREATE) {
                            Files.writeString(path, "keep", StandardOpenOption.CREATE_NEW);
                        }
                    }, null));
            assertEquals("keep", Files.readString(paths.get(Step.BEFORE_MARKER_CREATE)));
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(DirectoryNotEmptyException.class, failure.getSuppressed()[0]);
        }
    }

    @Test
    void missingMarkerAtTransferBlocksRootDeletion() throws IOException {
        try (var sandbox = TestStorage.create()) {
            var paths = new EnumMap<Step, Path>(Step.class);
            var failure = assertThrows(NoSuchFileException.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        paths.put(step, path);
                        if (step == Step.ROOT_OWNED) {
                            Files.move(paths.get(Step.MARKER_OWNED), sandbox.root().resolve("saved"));
                        }
                    }, null));
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(NoSuchFileException.class, failure.getSuppressed()[0]);
            assertTrue(Files.isDirectory(paths.get(Step.ROOT_OWNED), NOFOLLOW_LINKS));
        }
    }

    @Test
    void neverAdoptsAnExistingRootWhenCreationFails() throws IOException {
        try (var sandbox = TestStorage.create()) {
            var paths = new EnumMap<Step, Path>(Step.class);
            var failure = assertThrows(FileAlreadyExistsException.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        paths.put(step, path);
                        if (step == Step.MARKER_OWNED) {
                            Files.createDirectory(path.resolveSibling("storage"));
                        }
                    }, null));
            Path marker = paths.get(Step.MARKER_OWNED);
            assertTrue(Files.isDirectory(marker.resolveSibling("storage"), NOFOLLOW_LINKS));
            assertTrue(Files.notExists(marker, NOFOLLOW_LINKS));
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(DirectoryNotEmptyException.class, failure.getSuppressed()[0]);
        }
    }

    @Test
    void neverRecursesIntoPartialRootAndSuppressesDeletionFailure() throws IOException {
        try (var sandbox = TestStorage.create()) {
            var primary = new IllegalStateException("Failure before transfer");
            var paths = new EnumMap<Step, Path>(Step.class);
            var failure = assertThrows(IllegalStateException.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        paths.put(step, path);
                        if (step == Step.ROOT_OWNED) {
                            Files.writeString(path.resolve("unrelated"), "keep");
                            throw primary;
                        }
                    }, null));
            assertSame(primary, failure);
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(DirectoryNotEmptyException.class, failure.getSuppressed()[0]);
            assertEquals("keep", Files.readString(paths.get(Step.ROOT_OWNED).resolve("unrelated")));
            assertTrue(Files.isRegularFile(paths.get(Step.MARKER_OWNED), NOFOLLOW_LINKS));
        }
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"DIRECTORY_OWNED", "MARKER_OWNED", "ROOT_OWNED"})
    void leavesSubstitutedEntriesUntouched(Step replaced) throws IOException {
        try (var sandbox = TestStorage.create()) {
            var paths = new EnumMap<Step, Path>(Step.class);
            var primary = new IOException("Failure after replacement");
            Path saved = sandbox.root().resolve("original");
            var failure = assertThrows(IOException.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        paths.put(step, path);
                        if (step == Step.ROOT_OWNED) {
                            Path target = paths.get(replaced);
                            Files.move(target, saved);
                            if (replaced == Step.MARKER_OWNED) {
                                Files.writeString(target, "keep", StandardOpenOption.CREATE_NEW);
                            } else {
                                Files.createDirectory(target);
                            }
                            throw primary;
                        }
                    }, null));
            assertSame(primary, failure);
            assertEquals(1, failure.getSuppressed().length);
            assertInstanceOf(IOException.class, failure.getSuppressed()[0]);
            assertTrue(Files.exists(saved, NOFOLLOW_LINKS));
            assertTrue(Files.exists(paths.get(replaced), NOFOLLOW_LINKS));
            if (replaced == Step.MARKER_OWNED) {
                assertEquals("keep", Files.readString(paths.get(replaced)));
                assertTrue(Files.isDirectory(paths.get(Step.ROOT_OWNED), NOFOLLOW_LINKS));
            }
        }
    }

    @Test
    void preservesErrorAndCleansUpBeforeTransfer() throws IOException {
        try (var sandbox = TestStorage.create()) {
            var primary = new AssertionError("Construction aborted");
            var failure = assertThrows(AssertionError.class, () ->
                    sandbox.createNestedForTest((step, path) -> {
                        if (step == Step.ROOT_OWNED) {
                            throw primary;
                        }
                    }, null));
            assertSame(primary, failure);
            assertEquals(0, failure.getSuppressed().length);
            try (var entries = Files.list(sandbox.root())) {
                assertTrue(entries.findAny().isEmpty());
            }
        }
    }

    @Test
    void createsEmptyAbsoluteRootOutsideCheckout() throws IOException {
        try (TestStorage storage = TestStorage.create();
             var entries = Files.list(storage.root())) {
            assertTrue(storage.root().isAbsolute());
            assertFalse(storage.root().toRealPath().startsWith(TestStorage.checkoutRoot()));
            assertTrue(entries.findAny().isEmpty());
        }
    }

    @Test
    void closesIndependentFixturesWithoutAffectingEachOther() throws IOException {
        try (TestStorage first = TestStorage.create(); TestStorage second = TestStorage.create()) {
            assertFalse(Files.isSameFile(first.root(), second.root()));
            Path other = Files.writeString(second.root().resolve("sample"), "keep");
            first.close();
            assertEquals("keep", Files.readString(other));
        }
    }

    @Test
    void normalizesPatientDirectoryAndPreservesDevelopmentDefault() {
        StorageProperties storage = new StorageProperties(Path.of("uploads", "unused", ".."));
        assertEquals(Path.of("uploads", "patients").toAbsolutePath(), storage.patientDirectory());
    }

    @Test
    void returnsEscapedDirectoryUriBeforeAndAfterCreation() throws IOException {
        try (TestStorage storage = TestStorage.create()) {
            Path path = storage.root().resolve("space #1");
            StorageProperties properties = new StorageProperties(path);
            String location = properties.resourceLocation();
            assertTrue(location.endsWith("/space%20%231/"));
            assertEquals(path, Path.of(URI.create(location)));
            if (File.separatorChar == '\\') {
                assertTrue(location.matches("file:///[A-Za-z]:/.*"));
            }
            Files.createDirectory(path);
            assertEquals(location, properties.resourceLocation());
        }
    }

    @Test
    void rejectsMissingBlankAndFilesystemRoots() {
        assertThrows(IllegalArgumentException.class, () -> new StorageProperties(null));
        assertThrows(IllegalArgumentException.class, () -> new StorageProperties(Path.of("")));
        assertThrows(IllegalArgumentException.class,
                () -> new StorageProperties(Path.of("").toAbsolutePath().getRoot()));
    }

    @Test
    void discoversMavenAndIntelliJCheckoutsInOneWorkingDirectory() throws IOException {
        try (TestStorage storage = TestStorage.create()) {
            for (String output : new String[]{"backend/target/test-classes", "out/test/backend"}) {
                Path checkout = Files.createTempDirectory(storage.root(), "synthetic checkout ");
                Files.createDirectory(checkout.resolve(".git"));
                Files.createFile(Files.createDirectory(checkout.resolve("backend")).resolve("pom.xml"));
                Path classes = Files.createDirectories(checkout.resolve(output));
                assertEquals(checkout.toRealPath(), TestStorage.discoverCheckout(classes.toUri()));
            }
        }
    }

    @Test
    void rejectsInvalidCodeSources() throws IOException {
        try (TestStorage storage = TestStorage.create()) {
            URI missing = storage.root().resolve("missing").toUri();
            URI file = Files.createFile(storage.root().resolve("classes.jar")).toUri();
            for (URI uri : new URI[]{missing, file, URI.create("file://remote/classes/"),
                    URI.create("jar:file:/classes.jar!/")}) {
                assertThrows(IOException.class, () -> TestStorage.discoverCheckout(uri));
            }
        }
    }

    @Test
    void rejectsIncompleteCheckoutWithoutFallingBackToWorkingDirectory() throws IOException {
        try (TestStorage storage = TestStorage.create()) {
            // Bound the search with an invalid outer checkout.
            Files.createDirectory(storage.root().resolve(".git"));
            Path checkout = Files.createDirectory(storage.root().resolve("nested"));
            URI classes = Files.createDirectories(checkout.resolve("backend/target/test-classes")).toUri();
            Files.createFile(checkout.resolve("backend/pom.xml"));
            assertThrows(IOException.class, () -> TestStorage.discoverCheckout(classes));
            Files.delete(checkout.resolve("backend/pom.xml"));
            Files.createDirectory(checkout.resolve(".git"));
            assertThrows(IOException.class, () -> TestStorage.discoverCheckout(classes));
        }
    }

    @Test
    void rejectsActualCheckoutAndItsBackendDirectory() throws IOException {
        Path checkout = TestStorage.checkoutRoot();
        assertTrue(Files.isRegularFile(checkout.resolve("backend/pom.xml")));
        assertThrows(IOException.class, () -> TestStorage.validateParent(checkout));
        assertThrows(IOException.class, () -> TestStorage.validateParent(checkout.resolve("backend")));
    }

    @Test
    void rejectsUnsafeParentsBeforeCreation() throws IOException {
        assertThrows(IOException.class, () -> TestStorage.validateParent(Path.of("relative")));
        assertThrows(IOException.class, () -> TestStorage.validateParent(TestStorage.checkoutRoot().getRoot()));
        try (TestStorage storage = TestStorage.create()) {
            Path file = Files.createFile(storage.root().resolve("file"));
            assertThrows(IOException.class, () -> TestStorage.validateParent(file));
            assertThrows(IOException.class, () -> TestStorage.validateParent(file.resolve("..")));
        }
    }

    @Test
    void removesOwnedTreeAndAllowsRepeatedClose() throws IOException {
        TestStorage storage = TestStorage.create();
        try (storage) {
            Path patients = new StorageProperties(storage.root()).patientDirectory();
            Files.writeString(Files.createDirectory(patients).resolve("sample.jpg"), "synthetic");
        }
        assertTrue(Files.notExists(storage.root().getParent()));
        storage.close();
    }

    @Test
    void refusesCleanupWithoutOwnershipMarker() throws IOException {
        try (TestStorage storage = TestStorage.create()) {
            Path sample = Files.createFile(storage.root().resolve("sample"));
            Path marker;
            try (var entries = Files.list(storage.root().getParent())) {
                marker = entries.filter(path -> !path.equals(storage.root())).findFirst().orElseThrow();
            }
            Path moved = Files.move(marker, marker.resolveSibling("moved"));
            try {
                assertThrows(IOException.class, storage::close);
                assertTrue(Files.exists(sample));
            } finally {
                Files.move(moved, marker);
            }
        }
    }

    @Test
    void refusesSubstitutedCleanupTarget() throws IOException {
        try (TestStorage storage = TestStorage.create(); TestStorage other = TestStorage.create()) {
            Path original = storage.root().resolveSibling("original");
            Files.writeString(other.root().resolve("sample"), "keep");
            Files.move(storage.root(), original);
            try {
                Files.move(other.root(), storage.root());
                try {
                    assertThrows(IOException.class, storage::close);
                    assertEquals("keep", Files.readString(storage.root().resolve("sample")));
                } finally {
                    Files.move(storage.root(), other.root());
                }
            } finally {
                Files.move(original, storage.root());
            }
        }
    }

    @Test
    void refusesLinkedParentAndAbortsCleanupBeforeDeletingFiles() throws IOException {
        try (TestStorage storage = TestStorage.create(); TestStorage other = TestStorage.create()) {
            Path sample = Files.createFile(storage.root().resolve("sample"));
            Path target = Files.writeString(other.root().resolve("target"), "keep");
            Path link = storage.root().resolve("link");
            try {
                Files.createSymbolicLink(link, other.root());
            } catch (UnsupportedOperationException | FileSystemException e) {
                abort("Cannot create symbolic links on this platform: " + e);
            }
            try {
                assertThrows(IOException.class, () -> TestStorage.validateParent(link));
                assertThrows(IOException.class, storage::close);
                assertTrue(Files.exists(sample));
                assertEquals("keep", Files.readString(target));
            } finally {
                Files.delete(link);
            }
        }
    }
}
