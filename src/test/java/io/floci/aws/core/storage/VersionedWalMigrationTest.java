package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBatch;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VersionedWalMigrationTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    @Test
    void versionedMixedBatchesSurviveMigrationAndFurtherWrites() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        byte[] original = writeCoreJournal(snapshot, journal);
        WalStorage<String, String> store = new WalStorage<>(snapshot, journal, STRINGS, 3_600_000);
        try {
            store.load();
            assertEquals(Set.of("keep", "replacement"), store.keys());
            assertEquals("new", store.get("replacement").orElseThrow());
            assertFalse(store.get("removed").isPresent());
            assertArrayEquals(original, Files.readAllBytes(archives().getFirst()));
            store.applyAtomically(Map.of("later", "value", "keep", "discarded"), Set.of("keep"));
        } finally {
            store.stopWorkers();
        }
        WalStorage<String, String> reopened = new WalStorage<>(snapshot, journal, STRINGS, 3_600_000);
        try {
            reopened.load();
            assertEquals(Set.of("replacement", "later"), reopened.keys());
            assertEquals("value", reopened.get("later").orElseThrow());
            assertEquals(1, archives().size());
        } finally {
            reopened.stopWorkers();
        }
    }

    @Test
    void readOnlyVersionedReplayDoesNotMigrateOrRewriteFiles() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        byte[] original = writeCoreJournal(snapshot, journal);
        assertEquals(Map.of("keep", "value", "replacement", "new"),
                WalStorage.readContents(snapshot, journal, STRINGS));
        assertArrayEquals(original, Files.readAllBytes(journal));
        assertFalse(Files.exists(snapshot));
        assertTrue(archives().isEmpty());
    }

    @Test
    void incompleteAndUnknownHeadersLeaveAllFilesUntouched() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        byte[] unknown = WalFormat.header();
        unknown[unknown.length - 1]++;
        for (byte[] header : List.of(Arrays.copyOf(WalFormat.header(), 3), unknown)) {
            Files.writeString(snapshot, "{\"old\":\"value\"}");
            Files.write(journal, header);
            assertThrows(UncheckedIOException.class, () -> VersionedWalMigration.migrate(snapshot, journal, STRINGS));
            assertArrayEquals(header, Files.readAllBytes(journal));
            assertEquals("{\"old\":\"value\"}", Files.readString(snapshot));
            assertTrue(archives().isEmpty());
        }
    }

    @Test
    void failedSnapshotReplacementRetainsOriginalJournalAndAnExactArchive() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        byte[] original = writeCoreJournal(snapshot, journal);
        Path blockedTemporary = snapshot.resolveSibling(snapshot.getFileName() + ".tmp");
        Files.createDirectory(blockedTemporary);
        Files.writeString(blockedTemporary.resolve("block"), "retained");
        assertThrows(RuntimeException.class, () -> VersionedWalMigration.migrate(snapshot, journal, STRINGS));
        assertArrayEquals(original, Files.readAllBytes(journal));
        assertArrayEquals(original, Files.readAllBytes(archives().getFirst()));
        assertFalse(Files.exists(snapshot));
        Files.delete(blockedTemporary.resolve("block"));
        Files.delete(blockedTemporary);
        VersionedWalMigration.migrate(snapshot, journal, STRINGS);
        assertFalse(Files.exists(journal));
        assertEquals(2, archives().size());
        for (Path archive : archives()) {
            assertArrayEquals(original, Files.readAllBytes(archive));
        }
    }

    @Test
    void retryAfterSnapshotReplacementReplaysIdempotently() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        byte[] original = writeCoreJournal(snapshot, journal);
        VersionedWalMigration.migrate(snapshot, journal, STRINGS);
        byte[] finalSnapshot = Files.readAllBytes(snapshot);
        Files.write(journal, original);
        VersionedWalMigration.migrate(snapshot, journal, STRINGS);
        assertArrayEquals(finalSnapshot, Files.readAllBytes(snapshot));
        assertFalse(Files.exists(journal));
        assertEquals(2, archives().size());
    }

    @Test
    void headerlessMixedBatchesKeepTheirOriginalFormat() throws Exception {
        Path snapshot = directory.resolve("store.json");
        Path journal = directory.resolve("store.wal");
        WalStorage<String, String> original = new WalStorage<>(snapshot, journal, STRINGS, 3_600_000);
        try {
            original.load();
            original.applyAtomically(Map.of("keep", "value"), Set.of("absent"));
        } finally {
            original.stopWorkers();
        }
        byte[] bytes = Files.readAllBytes(journal);
        VersionedWalMigration.migrate(snapshot, journal, STRINGS);
        assertArrayEquals(bytes, Files.readAllBytes(journal));
        assertTrue(archives().isEmpty());
        assertFalse(Files.exists(snapshot));
    }

    private byte[] writeCoreJournal(Path snapshot, Path journal) throws Exception {
        io.floci.core.storage.WalStorage<String, String> core =
                new io.floci.core.storage.WalStorage<>(snapshot, journal, STRINGS, 3_600_000, WalDialect.AWS_CBOR);
        byte[] bytes;
        try {
            core.load();
            core.put("removed", "old");
            core.put("keep", "value");
            core.apply(new StorageBatch<>(Map.of("replacement", "new"), Set.of("removed")));
            bytes = Files.readAllBytes(journal);
        } finally {
            core.shutdown();
            // Preserve the pre-compaction journal as if the writer had exited before shutdown.
            Files.deleteIfExists(snapshot);
        }
        Files.write(journal, bytes);
        return bytes;
    }

    private List<Path> archives() throws Exception {
        try (Stream<Path> paths = Files.list(directory)) {
            return paths.filter(path -> path.getFileName().toString().endsWith(".migrated")).sorted().toList();
        }
    }
}
