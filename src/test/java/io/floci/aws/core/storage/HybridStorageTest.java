package io.floci.aws.core.storage;

import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class HybridStorageTest {

    @TempDir
    Path tempDir;

    private HybridStorage<String, String> storage;

    @BeforeEach
    void setUp() {
        Path filePath = tempDir.resolve("hybrid-test.json");
        storage = new HybridStorage<>(filePath, new TypeReference<>() {
        }, 60000);
    }

    @AfterEach
    void tearDown() {
        storage.shutdown();
    }

    @Test
    void putAndGetFromMemory() {
        storage.put("key1", "value1");
        assertEquals("value1", storage.get("key1").orElseThrow());
    }

    @Test
    void explicitFlushPersistsData() {
        Path filePath = tempDir.resolve("flush-test.json");
        HybridStorage<String, String> store1 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store1.put("key1", "value1");
        store1.flush();
        store1.shutdown();

        HybridStorage<String, String> store2 = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);
        store2.load();
        assertEquals("value1", store2.get("key1").orElseThrow());
        store2.shutdown();
    }

    @Test
    void aFileThatCannotBeReadFailsLoadAndStaysAfterAShutdown() throws Exception {
        Path filePath = tempDir.resolve("corrupt-hybrid-store.json");
        String unreadableContents = "{ not valid json";
        Files.writeString(filePath, unreadableContents);
        HybridStorage<String, String> loadedStorage = new HybridStorage<>(filePath, new TypeReference<Map<String, String>>() {}, 60000);

        try {
            assertThrows(StorageException.class, loadedStorage::load);
        } finally {
            loadedStorage.shutdown();
        }
        assertEquals(unreadableContents, Files.readString(filePath));
    }

    @Test
    void aBackgroundFlushReplacesTheFileOnlyOnceTheNewOneIsOnTheDisk() throws Exception {
        Path file = tempDir.resolve("synced.json");
        Files.writeString(file, "{\"key\":\"old\"}");
        AtomicBoolean failed = new AtomicBoolean();
        CompletableFuture<String> atTheNextSync = new CompletableFuture<>();
        HybridStorage<String, String> store = new HybridStorage<>(file, new TypeReference<>() {}, 20);
        store.setFileSync(written -> {
            if (failed.compareAndSet(false, true)) {
                throw new IOException("synthetic sync failure");
            }
            atTheNextSync.complete(Files.readString(file) + Files.readString(written).replaceAll("\\s", ""));
            StoreFile.force(written);
        });
        try {
            store.load();
            store.put("key", "new");
            assertEquals("{\"key\":\"old\"}{\"key\":\"new\"}", atTheNextSync.get(20, TimeUnit.SECONDS));
        } finally {
            store.shutdown();
        }
        assertEquals("{\"key\":\"new\"}", Files.readString(file).replaceAll("\\s", ""));
    }

    @Test
    void aFlushWaitsForTheBackgroundFlushInProgress() throws Exception {
        Path file = tempDir.resolve("overlapping.json");
        HybridStorage<String, List<String>> before = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
        before.put("key", List.of("one"));
        before.shutdown();
        CountDownLatch written = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        HybridStorage<String, List<String>> store = new HybridStorage<>(file, new TypeReference<>() {}, 20);
        store.setFileSync(next -> {
            written.countDown();
            assertDoesNotThrow(() -> goOn.await(20, TimeUnit.SECONDS));
        });
        try {
            store.load();
            store.put("key", new ArrayList<>(List.of("one", "two")));
            assertTrue(written.await(20, TimeUnit.SECONDS));
            store.get("key").orElseThrow().removeLast(); // now the store holds what the file still says
            Thread request = Thread.ofPlatform().start(store::flush);
            ThreadStates.awaitParkedOrDone(request);
            goOn.countDown();
            request.join(TimeUnit.SECONDS.toMillis(20));
            assertTrue(store.stopWorkers(), "the background flush is through");
            assertEquals("{\"key\":[\"one\"]}", Files.readString(file).replaceAll("\\s", ""));
        } finally {
            goOn.countDown();
            store.shutdown();
        }
    }

    @Test
    void aDurableWriteARequestWaitsForIsSyncedByTheNextBackgroundFlush() throws Exception {
        Path file = tempDir.resolve("waited-for.json");
        AtomicInteger syncs = new AtomicInteger();
        List<Consumer<HybridStorage<String, String>>> writes = List.of(store -> store.putAllDurably(Map.of("key", "value")),
                HybridStorage::flushOrThrow);
        for (Consumer<HybridStorage<String, String>> write : writes) {
            Files.deleteIfExists(file);
            syncs.set(0);
            HybridStorage<String, String> store = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
            store.setFileSync(written -> {
                StoreFile.force(written);
                syncs.incrementAndGet();
            });
            try {
                write.accept(store);
                assertTrue(Files.exists(file), "the write does not wait for the background flush");
                assertEquals(0, syncs.get(), "nor for the disk");
            } finally {
                store.shutdown();
            }
            assertEquals(1, syncs.get());
        }
    }

    @Test
    void aFlushAndAClearAreOnTheDiskWhenTheyReturnAndAreNotRepeated() {
        List<Consumer<HybridStorage<String, String>>> writes = List.of(HybridStorage::flush, HybridStorage::clear);
        for (Consumer<HybridStorage<String, String>> write : writes) {
            AtomicInteger syncs = new AtomicInteger();
            HybridStorage<String, String> store = new HybridStorage<>(tempDir.resolve("flushed.json"),
                    new TypeReference<>() {}, 60_000);
            store.setFileSync(written -> syncs.incrementAndGet());
            try {
                store.put("key", "value");
                write.accept(store);
                assertEquals(1, syncs.get());
                store.flush();
            } finally {
                store.shutdown();
            }
            assertEquals(1, syncs.get());
        }
    }

    @Test
    void aFlushThatFailsIsRepeated() throws Exception {
        Path file = tempDir.resolve("failed.json");
        AtomicBoolean failed = new AtomicBoolean();
        HybridStorage<String, String> store = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
        store.setFileSync(written -> {
            if (failed.compareAndSet(false, true)) {
                throw new IOException("synthetic sync failure");
            }
        });
        store.put("key", "value");
        store.flush();
        assertFalse(Files.exists(file));
        store.shutdown();
        assertEquals("{\"key\":\"value\"}", Files.readString(file).replaceAll("\\s", ""));
    }

    @Test
    void aShutdownOnAnInterruptedThreadWritesTheLastChange() {
        Path file = tempDir.resolve("interrupted.json");
        HybridStorage<String, String> store = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
        store.put("key", "value");
        Thread.currentThread().interrupt();
        try {
            store.shutdown();
        } finally {
            assertTrue(Thread.interrupted());
        }
        assertEquals(Map.of("key", "value"), StoreFile.read(file, new TypeReference<Map<String, String>>() {}));
    }

    @Test
    void aClearEmptiesTheFileOfAStoreWhoseEntriesWereDeletedSinceTheLastFlush() throws Exception {
        Path file = tempDir.resolve("deleted.json");
        HybridStorage<String, String> store = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
        try {
            store.put("key", "value");
            store.flush();
            store.delete("key");
            store.clear();
            assertEquals("{ }", Files.readString(file).strip());
        } finally {
            store.shutdown();
        }
    }

    @Test
    void aShutdownWritesOnlyAStoreThatChanged() throws Exception {
        Path file = tempDir.resolve("values-changed-in-place.json");
        FileTime longAgo = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
        // Each start: what it does to the store, and whether the file has to be written.
        Map<Consumer<HybridStorage<String, List<String>>>, Boolean> starts = new LinkedHashMap<>();
        starts.put(HybridStorage::clear, false);
        starts.put(store -> store.put("key", new ArrayList<>(List.of("one"))), true);
        starts.put(store -> assertEquals(List.of("one"), store.get("key").orElseThrow()), false);
        starts.put(store -> store.get("key").orElseThrow().add("two"), true);
        starts.put(store -> store.get("key").orElseThrow().removeLast(), true);
        starts.put(store -> assertEquals(List.of("one"), store.get("key").orElseThrow()), false);
        starts.put(HybridStorage::clear, true);
        starts.put(store -> store.clear(), false);
        for (Map.Entry<Consumer<HybridStorage<String, List<String>>>, Boolean> start : starts.entrySet()) {
            boolean existed = Files.exists(file);
            HybridStorage<String, List<String>> store = new HybridStorage<>(file, new TypeReference<>() {}, 60_000);
            store.load();
            start.getKey().accept(store);
            store.shutdown();
            if (start.getValue()) {
                assertNotEquals(longAgo, Files.getLastModifiedTime(file));
                Files.setLastModifiedTime(file, longAgo);
            } else {
                assertEquals(existed, Files.exists(file));
                assertTrue(!existed || Files.getLastModifiedTime(file).equals(longAgo), "the file was not touched");
            }
        }
    }

    @Test
    void dynamoTableWithLocalSecondaryIndexSurvivesRestart() {
        Path filePath = tempDir.resolve("dynamodb-tables.json");
        TypeReference<Map<String, TableDefinition>> type = new TypeReference<>() {};
        TableDefinition table = new TableDefinition(
                "ConfigTable",
                List.of(new KeySchemaElement("pk", "HASH"), new KeySchemaElement("sk", "RANGE")),
                List.of(new AttributeDefinition("pk", "S"), new AttributeDefinition("sk", "S"),
                        new AttributeDefinition("lsiSk", "S")));
        table.setLocalSecondaryIndexes(List.of(new LocalSecondaryIndex(
                "lsi", List.of(new KeySchemaElement("pk", "HASH"),
                        new KeySchemaElement("lsiSk", "RANGE")), null, "ALL")));

        HybridStorage<String, TableDefinition> store1 = new HybridStorage<>(filePath, type, 60000);
        store1.put("000000000000/us-east-1::ConfigTable", table);
        store1.shutdown();

        HybridStorage<String, TableDefinition> store2 = new HybridStorage<>(filePath, type, 60000);
        store2.load();
        TableDefinition restored = store2.get("000000000000/us-east-1::ConfigTable").orElseThrow();
        assertEquals("lsiSk", restored.getLocalSecondaryIndexes().getFirst().getSortKeyName());
        store2.shutdown();
    }

    @Test
    void deleteRemovesFromMemory() {
        storage.put("key1", "value1");
        storage.delete("key1");
        assertTrue(storage.get("key1").isEmpty());
    }

    @Test
    void scanWorks() {
        storage.put("a.1", "v1");
        storage.put("a.2", "v2");
        storage.put("b.1", "v3");

        List<String> results = storage.scan(key -> key.startsWith("a."));
        assertEquals(2, results.size());
    }

    @Test
    void scanReturnsMutableList() {
        storage.put("a", "1");
        storage.put("b", "2");
        List<String> result = storage.scan(key -> true);
        assertDoesNotThrow(() -> result.sort(String::compareTo));
        assertDoesNotThrow(() -> result.add("3"));
    }

    @Test
    void clearRemovesAll() {
        storage.put("key1", "value1");
        storage.put("key2", "value2");
        storage.clear();
        assertTrue(storage.get("key1").isEmpty());
        assertTrue(storage.get("key2").isEmpty());
    }
}
