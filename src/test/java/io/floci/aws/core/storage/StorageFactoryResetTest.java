package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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

    /** What lies in the data directory of a run in memory is another run's: its own state is in no file. */
    @Test
    void aResetInMemoryLeavesTheStoresOfAnEarlierRun() throws IOException {
        StorageFactory kept = open("persistent");
        plain(kept, "used.json", WriteProfile.DEFAULT).put(BEFORE, "value");
        plain(kept, "unopened.json", WriteProfile.DEFAULT).put(BEFORE, "value");
        plain(kept, "unopened-journaled.json", WriteProfile.APPEND_HEAVY).put(BEFORE, "value");
        kept.releaseDataDirectory();
        List<Path> files = filesNamed("");

        StorageFactory inMemory = openWithOwnModes("memory", Map.of());
        AccountAwareStorageBackend<String> used = plain(inMemory, "used.json", WriteProfile.DEFAULT);
        used.put(AFTER, "value");
        inMemory.clearAll(filesOfServicesInMemory("memory", Map.of()));
        assertEquals(Set.of(), used.keys());
        inMemory.shutdownAll();

        assertEquals(files, filesNamed(""));
        StorageFactory again = open("persistent");
        assertEquals(Set.of(BEFORE), plain(again, "used.json", WriteProfile.DEFAULT).keys());
        assertEquals(Set.of(BEFORE), plain(again, "unopened.json", WriteProfile.DEFAULT).keys());
        assertEquals(Set.of(BEFORE), plain(again, "unopened-journaled.json", WriteProfile.APPEND_HEAVY).keys());
        again.shutdownAll();
    }

    @Test
    void aStoreThatOpensAfterAResetLeavesItsSeedFileToTheNextStart() throws IOException {
        StorageFactory kept = open("persistent");
        plain(kept, "used.json", WriteProfile.DEFAULT).put(BEFORE, "seed");
        plain(kept, "unopened.json", WriteProfile.DEFAULT).put(BEFORE, "seed");
        kept.releaseDataDirectory();

        StorageFactory run = seeded();
        AccountAwareStorageBackend<String> used = plain(run, "used.json", WriteProfile.DEFAULT);
        assertEquals(Optional.of("seed"), used.get(BEFORE));
        run.clearAll(filesOfServicesInMemory("memory", Map.of()));
        assertEquals(Set.of(), used.keys());
        assertEquals(Set.of(), plain(run, "unopened.json", WriteProfile.DEFAULT).keys());
        run.shutdownAll();

        StorageFactory next = seeded();
        assertEquals(Optional.of("seed"), plain(next, "used.json", WriteProfile.DEFAULT).get(BEFORE));
        assertEquals(Optional.of("seed"), plain(next, "unopened.json", WriteProfile.DEFAULT).get(BEFORE));
        next.shutdownAll();
    }

    @ParameterizedTest
    @CsvSource({
            // Some services keep their state beside those in memory: the reset is theirs alone.
            "memory, persistent, s3tables-buckets.json|rds-instances.json|queries.json|s3tables-regional.json",
            // One service in memory beside those that keep their state, whose names need not tell them.
            "persistent, memory, s3-objects.json|cwlogs-events.json|emr-serverless-applications.json|s3-regional.json"})
    void aResetLeavesTheStoresOfTheServicesInMemory(String mode, String ownMode, String left) throws IOException {
        StorageFactory earlier = open("persistent");
        List<String> plain = List.of("s3-objects.json", "s3tables-buckets.json", "rds-instances.json", "queries.json",
                "cwlogs-events.json", "emr-serverless-applications.json");
        List<String> regional = List.of("s3-regional.json", "s3tables-regional.json");
        plain.forEach(file -> plain(earlier, file, WriteProfile.DEFAULT).put(BEFORE, "value"));
        regional.forEach(file -> regional(earlier, file, WriteProfile.DEFAULT).put(BEFORE, "value"));
        earlier.releaseDataDirectory();
        Files.createDirectory(directory.resolve("regional-v2").resolve("no dataset"));

        Map<String, String> ownModes = Map.of("s3", ownMode, "cloudwatchlogs", ownMode, "emrserverless", ownMode,
                "s3tables", mode, "rds", mode);
        StorageFactory factory = openWithOwnModes(mode, ownModes);
        factory.create("s3", "s3-versions.json", TYPE).put(AFTER, "value");
        factory.clearAll(filesOfServicesInMemory(mode, ownModes));
        factory.shutdownAll();

        StorageFactory later = open("persistent");
        Set<String> kept = plain.stream().filter(file -> plain(later, file, WriteProfile.DEFAULT).keys()
                .contains(BEFORE)).collect(Collectors.toSet());
        regional.stream().filter(file -> regional(later, file, WriteProfile.DEFAULT).keys().contains(BEFORE))
                .forEach(kept::add);
        later.shutdownAll();
        assertEquals(Set.of(left.split("\\|")), kept);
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

    private StorageFactory openWithOwnModes(String mode, Map<String, String> ownModes) {
        return new StorageFactory(config(mode), access(mode, ownModes));
    }

    /** What the reset is told to keep. */
    private Set<Path> filesOfServicesInMemory(String mode, Map<String, String> ownModes) {
        return new EmulatorStorageSettings(config(mode), access(mode, ownModes)).filesOfServicesInMemory();
    }

    private EmulatorConfig config(String mode) {
        EmulatorConfig config = StorageFactories.config(directory, "000000000000");
        when(config.storage().mode()).thenReturn(mode);
        return config;
    }

    private static ServiceConfigAccess access(String mode, Map<String, String> ownModes) {
        ServiceConfigAccess access = mock(ServiceConfigAccess.class);
        when(access.storageMode(anyString()))
                .thenAnswer(call -> ownModes.getOrDefault(call.<String>getArgument(0), mode));
        when(access.storageModes()).thenReturn(ownModes);
        return access;
    }

    /** A run in memory that reads the seed files. */
    private StorageFactory seeded() {
        EmulatorConfig config = config("memory");
        when(config.storage().memory().loadOnStart()).thenReturn(true);
        return StorageFactories.open(config, "memory");
    }

    private StorageFactory open(String mode) {
        return StorageFactories.open(directory, mode, "000000000000");
    }
}
