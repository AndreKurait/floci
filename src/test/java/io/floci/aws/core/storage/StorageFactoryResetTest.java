package io.floci.aws.core.storage;

import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** The reset that also deletes the files of stores nobody has opened since the start. */
class StorageFactoryResetTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};
    // Framed with a Region, as the keys of a regional store have to be.
    private static final String BEFORE = VersionedRegionKeys.INSTANCE.prefix("us-east-1") + "before";
    private static final String AFTER = VersionedRegionKeys.INSTANCE.prefix("us-east-1") + "after";

    @TempDir
    Path directory;

    /** An open journal is no leftover: deleted under its writer, it would take what is written after the reset with it. */
    @ParameterizedTest
    @CsvSource({"persistent, DEFAULT", "persistent, APPEND_HEAVY", "wal, DEFAULT", "wal, APPEND_HEAVY"})
    void whatIsStoredAfterAResetIsThereAfterACrash(String mode, WriteProfile profile) throws IOException {
        StorageFactory first = open(mode);
        for (AccountAwareStorageBackend<String> store : List.of(plain(first, "used.json", profile),
                plain(first, "unopened.json", profile), regional(first, "regional.json", profile),
                regional(first, "unopened-regional.json", profile))) {
            store.put(BEFORE, "value");
        }
        first.releaseDataDirectory();

        StorageFactory second = open(mode);
        AccountAwareStorageBackend<String> used = plain(second, "used.json", profile);
        AccountAwareStorageBackend<String> unused = plain(second, "unused.json", profile);
        AccountAwareStorageBackend<String> regional = regional(second, "regional.json", profile);
        second.clearAll(Set.of());
        assertEquals(List.of(), filesNamed("unopened"));
        for (AccountAwareStorageBackend<String> store : List.of(used, unused, regional)) {
            assertEquals(Set.of(), store.keys());
            store.put(AFTER, "value");
        }
        second.releaseDataDirectory();

        StorageFactory third = open(mode);
        for (AccountAwareStorageBackend<String> store : List.of(plain(third, "used.json", profile),
                plain(third, "unused.json", profile), regional(third, "regional.json", profile))) {
            assertEquals(Optional.of("value"), store.get(AFTER));
            assertEquals(Optional.empty(), store.get(BEFORE));
        }
        assertEquals(Set.of(), plain(third, "unopened.json", profile).keys());
        assertEquals(Set.of(), regional(third, "unopened-regional.json", profile).keys());
        third.shutdownAll();
    }

    @Test
    void aDatabaseDirectoryThatCannotBeReadIsPassedBy() throws IOException {
        StorageFactory first = open("persistent");
        plain(first, "unopened.json", WriteProfile.DEFAULT).put(BEFORE, "value");
        first.releaseDataDirectory();
        Path database = Files.createDirectories(directory.resolve("rds").resolve("db"));
        Path engineFile = Files.writeString(directory.resolve("rds").resolve("engine.json"), "{}");

        whileClosed(database, () -> {
            StorageFactory second = open("persistent");
            plain(second, "used.json", WriteProfile.DEFAULT);
            second.clearAll(Set.of());
            second.shutdownAll();
        });
        assertEquals(List.of(), filesNamed("unopened"));
        assertTrue(Files.exists(engineFile));
    }

    /** As {@code lost+found} at the top of a volume: the search for unopened stores can't pass by it. */
    @Test
    void aClosedDirectoryBesideTheStoresLeavesOnlyTheUnopenedOnes() throws IOException {
        StorageFactory first = open("persistent");
        plain(first, "used.json", WriteProfile.DEFAULT).put(BEFORE, "value");
        plain(first, "unopened.json", WriteProfile.DEFAULT).put(BEFORE, "value");
        first.releaseDataDirectory();
        Path closed = Files.createDirectory(directory.resolve("lost+found"));

        whileClosed(closed, () -> {
            StorageFactory second = open("persistent");
            AccountAwareStorageBackend<String> used = plain(second, "used.json", WriteProfile.DEFAULT);
            second.clearAll(Set.of());

            assertEquals(Set.of(), used.keys());
            assertEquals(Set.of(BEFORE), plain(second, "unopened.json", WriteProfile.DEFAULT).keys());
            second.shutdownAll();
        });
    }

    private void whileClosed(Path closed, ThrowingRunnable steps) throws IOException {
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(closed);
        Files.setPosixFilePermissions(closed, Set.of());
        try {
            assumeFalse(Files.isReadable(closed), "root reads every directory");
            steps.run();
        } finally {
            Files.setPosixFilePermissions(closed, permissions);
        }
    }

    private interface ThrowingRunnable {
        void run() throws IOException;
    }

    private List<Path> filesNamed(String prefix) throws IOException {
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(file -> file.getFileName().toString().startsWith(prefix)
                    && (file.toString().endsWith(".json") || file.toString().endsWith(".wal"))).toList();
        }
    }

    private static AccountAwareStorageBackend<String> plain(StorageFactory factory, String file, WriteProfile profile) {
        return factory.create("svc", file, TYPE, profile);
    }

    private static AccountAwareStorageBackend<String> regional(StorageFactory factory, String file,
                                                               WriteProfile profile) {
        return factory.createRegional("svc", file, TYPE, profile, "us-east-1");
    }

    private StorageFactory open(String mode) {
        return StorageFactories.open(directory, mode, "000000000000");
    }
}
