package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PersistentStorageWriteFailureTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aFailedPutPreservesMemoryAndTheOriginalFileAndAllowsRetry(boolean batch) throws IOException {
        Path path = directory.resolve("store.json");
        Path saved = directory.resolve("saved.json");
        PersistentStorage<String, String> store = new PersistentStorage<>(path, STRINGS);
        store.put("keep", "old");
        byte[] original = Files.readAllBytes(path);
        Files.move(path, saved);
        Files.createDirectory(path);
        Files.writeString(path.resolve("blocker"), "nonempty");
        try {
            assertThrows(StorageException.class, () -> {
                if (batch) {
                    store.putAll(Map.of("keep", "new", "added", "value"));
                } else {
                    store.put("keep", "new");
                }
            });
            assertEquals("old", store.get("keep").orElseThrow());
            assertTrue(store.get("added").isEmpty());
            assertArrayEquals(original, Files.readAllBytes(saved));
        } finally {
            Files.delete(path.resolve("blocker"));
            Files.delete(path);
            Files.move(saved, path);
        }
        store.putAll(Map.of("keep", "new", "added", "value"));
        PersistentStorage<String, String> reader = new PersistentStorage<>(path, STRINGS);
        reader.load();
        assertEquals("new", reader.get("keep").orElseThrow());
        assertEquals("value", reader.get("added").orElseThrow());
    }

    @Test
    void conditionalPersistReportsFailureAndRetainsExactIdentityChecks() throws IOException {
        Path path = directory.resolve("store.json");
        Path saved = directory.resolve("saved.json");
        PersistentStorage<String, String> store = new PersistentStorage<>(path, STRINGS);
        String current = new String("value");
        store.put("keep", current);
        Files.move(path, saved);
        Files.createDirectory(path);
        Files.writeString(path.resolve("blocker"), "nonempty");
        try {
            assertFalse(store.persistIfCurrent("keep", new String("value")));
            assertFalse(store.persistIfCurrent("absent", current));
            assertThrows(StorageException.class, () -> store.persistIfCurrent("keep", current));
            assertSame(current, store.get("keep").orElseThrow());
        } finally {
            Files.delete(path.resolve("blocker"));
            Files.delete(path);
            Files.move(saved, path);
        }
        assertTrue(store.persistIfCurrent("keep", current));
    }
}
