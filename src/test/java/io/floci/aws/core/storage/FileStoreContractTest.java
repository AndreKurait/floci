package io.floci.aws.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What each file store of this emulator does. {@link HybridStorageTest}, {@link PersistentStorageTest} and
 * {@link WalStorageTest} check the stores of floci-core.
 */
class FileStoreContractTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    enum Kind { HYBRID, PERSISTENT, WAL }

    @TempDir
    Path directory;

    private final List<StorageWorkerLifecycle> opened = new ArrayList<>();

    @AfterEach
    void shutdown() {
        opened.forEach(StorageWorkerLifecycle::shutdown);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aStoreWithoutAFileLoadsEmpty(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        assertTrue(store.keys().isEmpty());
        assertTrue(store.get("nonexistent").isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aDeletedEntryIsGone(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("key1", "value1");
        assertEquals("value1", store.get("key1").orElseThrow());
        store.delete("key1");
        assertTrue(store.get("key1").isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aScanFindsTheMatchingKeys(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("/app/db/host", "localhost");
        store.put("/app/db/port", "5432");
        store.put("/app/cache/host", "redis");
        assertEquals(List.of("5432", "localhost"),
                store.scan(key -> key.startsWith("/app/db/")).stream().sorted().toList());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aScanReturnsAMutableList(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("a", "1");
        store.put("b", "2");
        List<String> result = store.scan(key -> true);
        assertDoesNotThrow(() -> result.sort(String::compareTo));
        assertDoesNotThrow(() -> result.add("3"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aClearRemovesEveryEntry(Kind kind) {
        StorageBackend<String, String> store = open(kind);
        store.put("key1", "value1");
        store.put("key2", "value2");
        store.clear();
        assertTrue(store.get("key1").isEmpty());
        assertTrue(store.get("key2").isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void anotherInstanceReadsWhatWasWritten(Kind kind) {
        StorageBackend<String, String> writer = open(kind);
        writer.put("key1", "value1");
        writer.putAll(Map.of("key2", "value2", "key3", "value3"));
        if (kind != Kind.PERSISTENT) { // it writes its file with each change
            writer.flush();
        }

        StorageBackend<String, String> reader = open(kind);
        assertEquals("value1", reader.get("key1").orElseThrow());
        assertEquals("value2", reader.get("key2").orElseThrow());
        assertEquals("value3", reader.get("key3").orElseThrow());
    }

    private StorageBackend<String, String> open(Kind kind) {
        Path file = directory.resolve("store.json");
        return switch (kind) {
            case HYBRID -> loaded(new HybridStorage<>(file, STRINGS, 60_000));
            case PERSISTENT -> loaded(new PersistentStorage<>(file, STRINGS));
            case WAL -> loaded(new WalStorage<>(file, directory.resolve("store.wal"), STRINGS, 60_000));
        };
    }

    private <S extends StorageBackend<String, String> & StorageWorkerLifecycle> S loaded(S store) {
        store.load();
        opened.add(store);
        return store;
    }
}
