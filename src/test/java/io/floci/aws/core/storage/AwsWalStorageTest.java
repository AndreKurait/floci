package io.floci.aws.core.storage;

import io.floci.aws.testing.FileSystemAssumptions;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** The journaled store of this emulator; {@link WalStorageTest} checks the one of floci-core. */
class AwsWalStorageTest {

    @TempDir
    Path tempDir;

    @Test
    void walReplayRestoresUncompactedWrites() {
        Path snapshotPath = tempDir.resolve("replay-snapshot.json");
        Path walPath = tempDir.resolve("replay-data.wal");

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        store1.put("key1", "value1");
        store1.put("key2", "value2");
        store1.delete("key1");

        // Load a second instance from the same WAL (before compaction)
        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        assertTrue(store2.get("key1").isEmpty());
        assertEquals("value2", store2.get("key2").orElseThrow());

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void walWritesBinaryFormat() throws IOException {
        Path walPath = tempDir.resolve("binary-check.wal");
        Path snapshotPath = tempDir.resolve("binary-check-snapshot.json");

        WalStorage<String, String> store = loaded(snapshotPath, walPath);
        store.put("k", "v");
        store.delete("d");

        // Read raw binary WAL and verify structure (CBOR-encoded payloads)
        ObjectMapper cborMapper = StorageJson.cborMapper();
        try (DataInputStream in = new DataInputStream(Files.newInputStream(walPath))) {
            // First entry: PUT
            assertEquals(WalStorage.OP_PUT, in.readByte());
            int keyLen = in.readInt();
            assertTrue(keyLen > 0);
            byte[] keyBytes = in.readNBytes(keyLen);
            // CBOR short string "k" starts with 0x61 (major type 3, length 1)
            assertEquals((byte) 0x61, keyBytes[0], "CBOR string type byte expected");
            assertEquals("k", cborMapper.readValue(keyBytes, String.class));
            int valueLen = in.readInt();
            assertTrue(valueLen > 0);
            byte[] valueBytes = in.readNBytes(valueLen);
            assertEquals((byte) 0x61, valueBytes[0], "CBOR string type byte expected");
            assertEquals("v", cborMapper.readValue(valueBytes, String.class));

            // Second entry: DELETE
            assertEquals(WalStorage.OP_DELETE, in.readByte());
            int delKeyLen = in.readInt();
            byte[] delKeyBytes = in.readNBytes(delKeyLen);
            assertEquals((byte) 0x61, delKeyBytes[0], "CBOR string type byte expected");
            assertEquals("d", cborMapper.readValue(delKeyBytes, String.class));

            // No more data
            assertEquals(0, in.available());
        }

        store.shutdown();
    }

    @Test
    void truncatedWalEntryIsSkippedGracefully() throws IOException {
        Path walPath = tempDir.resolve("truncated.wal");
        Path snapshotPath = tempDir.resolve("truncated-snapshot.json");

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        store1.put("good", "data");
        store1.put("another", "entry");

        // Truncate the WAL file mid-entry (chop off last few bytes)
        long walSize = Files.size(walPath);
        try (RandomAccessFile raf = new RandomAccessFile(walPath.toFile(), "rw")) {
            raf.setLength(walSize - 3);
        }

        // Load a new instance — should recover the first complete entry
        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        assertEquals("data", store2.get("good").orElseThrow());
        // The truncated second entry may or may not be recovered depending on where truncation hit

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void putAllEntriesAreReplayedByAFreshInstance() {
        Path snapshotPath = tempDir.resolve("batch-snapshot.json");
        Path walPath = tempDir.resolve("batch-data.wal");

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        store1.put("key1", "old");
        store1.putAll(Map.of("key1", "new", "key2", "value2", "key3", "value3"));

        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        assertEquals("new", store2.get("key1").orElseThrow());
        assertEquals("value2", store2.get("key2").orElseThrow());
        assertEquals("value3", store2.get("key3").orElseThrow());

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void putAllOfAnEmptyBatchLeavesTheWalUntouched() throws IOException {
        Path walPath = tempDir.resolve("data.wal");
        WalStorage<String, String> storage = loaded(tempDir.resolve("snapshot.json"), walPath);
        try {
            storage.put("key1", "value1");
            long sizeBeforeEmptyBatch = Files.size(walPath);

            storage.putAll(Map.of());

            assertEquals(sizeBeforeEmptyBatch, Files.size(walPath));
        } finally {
            storage.shutdown();
        }
    }

    @Test
    void flushOfAnUnchangedStoreLeavesTheSnapshotUntouched() throws IOException {
        Path snapshotPath = tempDir.resolve("idle-snapshot.json");
        Path walPath = tempDir.resolve("idle-data.wal");

        WalStorage<String, String> store = loaded(snapshotPath, walPath);
        store.put("key1", "value1");
        store.flush();

        // Nothing changed since the last snapshot, so a flush has nothing to write: a marker
        // placed in the file afterwards must survive it.
        Files.writeString(snapshotPath, "left alone");
        store.flush();
        assertEquals("left alone", Files.readString(snapshotPath));

        store.put("key2", "value2");
        store.flush();
        assertTrue(Files.readString(snapshotPath).contains("key2"));

        store.delete("key2");
        store.flush();
        assertFalse(Files.readString(snapshotPath).contains("key2"));

        store.shutdown();
    }

    @Test
    void entriesReplayedFromTheWalAreCompactedByTheNextFlush() throws IOException {
        Path snapshotPath = tempDir.resolve("replayed-snapshot.json");
        Path walPath = tempDir.resolve("replayed-data.wal");

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        store1.put("key1", "value1");

        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        store2.flush();

        assertTrue(Files.readString(snapshotPath).contains("key1"));
        assertEquals(0L, Files.size(walPath));

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void appendsAfterATornTailAreReplayedOnTheNextLoad() throws IOException {
        Path walPath = tempDir.resolve("torn.wal");
        Path snapshotPath = tempDir.resolve("torn-snapshot.json");

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        store1.put("good", "data");
        store1.put("another", "entry");
        try (RandomAccessFile raf = new RandomAccessFile(walPath.toFile(), "rw")) {
            raf.setLength(Files.size(walPath) - 3);
        }

        // A restart after the crash keeps running and appends behind the torn record.
        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        store2.put("later", "write");

        WalStorage<String, String> store3 = loaded(snapshotPath, walPath);
        assertEquals("data", store3.get("good").orElseThrow());
        assertEquals("write", store3.get("later").orElseThrow());

        store1.shutdown();
        store2.shutdown();
        store3.shutdown();
    }

    @Test
    void aNegativeRecordLengthFailsLoadAndLeavesTheLogAlone() throws IOException {
        Path walPath = tempDir.resolve("negative.wal");
        Path snapshotPath = tempDir.resolve("negative-snapshot.json");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(walPath))) {
            writePutRecord(out, "good", "data");
            out.writeByte(WalStorage.OP_PUT);
            out.writeInt(Integer.MIN_VALUE);
        }

        WalStorage<String, String> store = store(snapshotPath, walPath);
        byte[] log = Files.readAllBytes(walPath);
        assertThrows(StorageException.class, store::load);

        store.shutdown();
        assertArrayEquals(log, Files.readAllBytes(walPath));
    }

    @Test
    void aRecordLengthBeyondTheFileEndIsTreatedAsATornTail() throws IOException {
        Path walPath = tempDir.resolve("oversized.wal");
        Path snapshotPath = tempDir.resolve("oversized-snapshot.json");
        try (DataOutputStream out = new DataOutputStream(Files.newOutputStream(walPath))) {
            writePutRecord(out, "good", "data");
            out.writeByte(WalStorage.OP_PUT);
            out.writeInt(Integer.MAX_VALUE);
            out.write(new byte[] {0x61, 0x78});
        }

        WalStorage<String, String> store1 = store(snapshotPath, walPath);
        assertDoesNotThrow(store1::load);
        assertEquals("data", store1.get("good").orElseThrow());
        assertEquals(1, store1.keys().size());
        store1.put("later", "write");

        WalStorage<String, String> store2 = loaded(snapshotPath, walPath);
        assertEquals("data", store2.get("good").orElseThrow());
        assertEquals("write", store2.get("later").orElseThrow());

        store1.shutdown();
        store2.shutdown();
    }

    @Test
    void aSnapshotThatCannotBeReadFailsLoadAndStays() throws IOException {
        Path snapshotPath = tempDir.resolve("corrupt-snapshot.json");
        Path walPath = tempDir.resolve("corrupt-data.wal");
        String unreadableContents = "{ not valid json";
        Files.writeString(snapshotPath, unreadableContents);

        WalStorage<String, String> store = store(snapshotPath, walPath);
        try {
            assertThrows(StorageException.class, store::load);
        } finally {
            store.shutdown();
        }
        assertEquals(unreadableContents, Files.readString(snapshotPath));
    }

    @Test
    void aWalThatCannotBeEmptiedStaysOpenForLaterChanges() throws IOException {
        // The WAL lives apart from the snapshot, so only emptying the WAL can be made to fail.
        Path snapshotPath = tempDir.resolve("stuck-snapshot.json");
        Path walDirectory = Files.createDirectories(tempDir.resolve("stuck-wal"));
        Path walPath = walDirectory.resolve("data.wal");
        // The test makes the directory read-only through POSIX permissions, which Windows lacks.
        FileSystemAssumptions.assumePosixPermissions(walDirectory);
        Set<PosixFilePermission> original = Files.getPosixFilePermissions(walDirectory);

        WalStorage<String, String> store1 = loaded(snapshotPath, walPath);
        WalStorage<String, String> store2 = null;
        try {
            store1.put("key1", "value1");
            Files.setPosixFilePermissions(walDirectory, PosixFilePermissions.fromString("r-xr-xr-x"));
            // A root user writes through the read-only mode, so there is nothing to test there.
            assumeFalse(Files.isWritable(walDirectory), "the directory stays writable for this user");

            store1.flush();
            assertTrue(Files.exists(walPath), "the WAL could not be deleted");
            store1.put("later", "write");

            store2 = loaded(snapshotPath, walPath);
            assertEquals("value1", store2.get("key1").orElseThrow());
            assertEquals("write", store2.get("later").orElseThrow());
        } finally {
            Files.setPosixFilePermissions(walDirectory, original);
            store1.shutdown();
            if (store2 != null) {
                store2.shutdown();
            }
        }
    }

    private static WalStorage<String, String> store(Path snapshotPath, Path walPath) {
        return new WalStorage<>(snapshotPath, walPath, new TypeReference<Map<String, String>>() {}, 600000);
    }

    private static WalStorage<String, String> loaded(Path snapshotPath, Path walPath) {
        WalStorage<String, String> store = store(snapshotPath, walPath);
        store.load();
        return store;
    }

    /** Writes one PUT record in the documented WAL layout, independent of the store's writer. */
    private static void writePutRecord(DataOutputStream out, String key, String value) throws IOException {
        ObjectMapper cbor = StorageJson.cborMapper();
        byte[] keyBytes = cbor.writeValueAsBytes(key);
        byte[] valueBytes = cbor.writeValueAsBytes(value);
        out.writeByte(WalStorage.OP_PUT);
        out.writeInt(keyBytes.length);
        out.write(keyBytes);
        out.writeInt(valueBytes.length);
        out.write(valueBytes);
    }
}
