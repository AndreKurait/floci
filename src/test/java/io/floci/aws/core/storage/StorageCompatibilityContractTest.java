package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBatch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageCompatibilityContractTest {

    @Test
    void coreAndLegacyBatchesKeepTheirRespectiveOverlapRules() {
        InMemoryStorage<String, Integer> store = new InMemoryStorage<>();
        Map<String, Integer> replacements = Map.of("shared", 2, "kept", 3);
        Set<String> deletions = Set.of("shared");
        StorageBatch<String, Integer> batch = StorageBatch.of(replacements, deletions);

        store.apply(batch);

        assertEquals(2, store.get("shared").orElseThrow());
        assertEquals(3, store.get("kept").orElseThrow());
        assertEquals(replacements, batch.puts());
        assertEquals(deletions, batch.deletes());

        store.applyAtomically(replacements, deletions);

        assertTrue(store.get("shared").isEmpty());
        assertEquals(3, store.get("kept").orElseThrow());
        assertEquals(replacements, batch.puts());
        assertEquals(deletions, batch.deletes());
    }

    @Test
    void coreCheckpointPropagatesTheLegacyFlushFailure() {
        IllegalStateException failure = new IllegalStateException("checkpoint failed");
        InMemoryStorage<String, Integer> store = new InMemoryStorage<>() {
            @Override
            public void flushOrThrow() {
                throw failure;
            }
        };

        assertSame(failure, assertThrows(IllegalStateException.class, store::checkpoint));
    }

    @Test
    void coreAndLegacyBatchesRemainAccountScoped() {
        InMemoryStorage<String, Integer> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<Integer> store = new AccountAwareStorageBackend<>(raw, null, "111111111111");
        store.putForAccount("222222222222", "shared", 9);
        assertTrue(store.isEmpty());

        store.apply(StorageBatch.of(Map.of("shared", 2), Set.of("shared")));
        assertEquals(2, store.get("shared").orElseThrow());
        assertEquals(9, store.getForAccount("222222222222", "shared").orElseThrow());

        store.applyAtomically(Map.of("shared", 3), Set.of("shared"));
        assertTrue(store.get("shared").isEmpty());
        assertEquals(9, store.getForAccount("222222222222", "shared").orElseThrow());
    }

    @Test
    void atomicAliasesKeepTheAccountScope() {
        InMemoryStorage<String, Integer> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<Integer> store = new AccountAwareStorageBackend<>(raw, null, "111111111111");
        store.putForAccount("222222222222", "shared", 9);

        store.putAllAtomically(Map.of("shared", 2, "kept", 3));
        store.deleteAllAtomically(Set.of("shared"));

        assertTrue(store.get("shared").isEmpty());
        assertEquals(3, store.get("kept").orElseThrow());
        assertEquals(9, store.getForAccount("222222222222", "shared").orElseThrow());
    }

    @Test
    void repairPagesAndLegacyReadsKeepTheirOriginalKeys() {
        InMemoryStorage<String, Integer> raw = new InMemoryStorage<>();
        AccountAwareStorageBackend<Integer> store = new AccountAwareStorageBackend<>(raw, null, "111111111111");
        raw.put("111111111111/a", 1);
        raw.put("222222222222/b", 2);
        raw.put("legacy", 3);

        assertEquals(3, store.getForAccountIncludingLegacyReadOnly("111111111111", "legacy",
                value -> value == 3).orElseThrow());
        assertTrue(raw.get("legacy").isPresent());
        assertTrue(raw.get("111111111111/legacy").isEmpty());
        assertEquals(Set.of("111111111111/a", "222222222222/b"),
                store.scanAllAccountEntriesAfter(null, 2).keySet());
        Map<String, AccountAwareStorageBackend.AccountEntry<Integer>> next =
                store.scanAllAccountEntriesAfter("222222222222/b", 2);
        assertEquals(Set.of("legacy"), next.keySet());
        assertEquals("111111111111", next.get("legacy").accountId());
        assertEquals("legacy", next.get("legacy").key());
        assertEquals(3, next.get("legacy").value());
    }

    @Test
    void hybridClearPersistsBeforeShutdown(@TempDir Path directory) {
        Path file = directory.resolve("hybrid.json");
        HybridStorage<String, Integer> writer = new HybridStorage<>(
                file, new TypeReference<>() {}, 60_000);
        HybridStorage<String, Integer> reader = new HybridStorage<>(
                file, new TypeReference<>() {}, 60_000);
        try {
            writer.putAllDurably(Map.of("old", 1));
            writer.clear();

            reader.load();

            assertTrue(reader.isEmpty());
        } finally {
            reader.shutdown();
            writer.shutdown();
        }
    }

    @Test
    void coreAndLegacyWalBatchesRetainTheirRulesAfterReplay(@TempDir Path directory) {
        Path snapshot = directory.resolve("snapshot.json");
        Path journal = directory.resolve("data.wal");
        TypeReference<Map<String, Integer>> type = new TypeReference<>() {};
        WalStorage<String, Integer> writer = new WalStorage<>(snapshot, journal, type, 60_000);
        try {
            writer.load();
            writer.apply(StorageBatch.of(Map.of("shared", 2, "kept", 3), Set.of("shared")));
            assertEquals(Map.of("shared", 2, "kept", 3), WalStorage.readContents(snapshot, journal, type));

            writer.applyAtomically(Map.of("shared", 4), Set.of("shared"));
            assertEquals(Map.of("kept", 3), WalStorage.readContents(snapshot, journal, type));
        } finally {
            writer.shutdown();
        }
    }

    @Test
    void coreMemorySupportsLegacyOperationsOnTheSameBackend() {
        // Qualified because this file also exercises the fork's InMemoryStorage.
        io.floci.core.storage.InMemoryStorage<String, String> raw = new io.floci.core.storage.InMemoryStorage<>();
        AccountAwareStorageBackend<String> store = new AccountAwareStorageBackend<>(raw, null, "111111111111");
        String original = new String("original");

        store.putAllDurably(Map.of("shared", original));
        assertSame(original, raw.get("111111111111/shared").orElseThrow());
        assertTrue(store.persistIfCurrent("shared", original));
        assertFalse(store.persistIfCurrent("shared", new String("original")));

        store.applyAtomically(Map.of("shared", "removed", "kept", "value"), Set.of("shared"));
        assertTrue(raw.get("111111111111/shared").isEmpty());
        assertEquals("value", raw.get("111111111111/kept").orElseThrow());

        store.apply(StorageBatch.of(Map.of("shared", "core"), Set.of("shared")));
        assertEquals("core", raw.get("111111111111/shared").orElseThrow());
        store.flushOrThrow();
    }

    @Test
    void unsupportedCoreHybridDurabilityIsRejectedBeforePublication(@TempDir Path directory) {
        // Qualified because the fork's HybridStorage supplies the stronger durable-write operation.
        io.floci.core.storage.HybridStorage<String, String> raw = new io.floci.core.storage.HybridStorage<>(
                directory.resolve("core.json"), new TypeReference<>() {}, 60_000);
        try {
            AccountAwareStorageBackend<String> store = new AccountAwareStorageBackend<>(raw, null, "111111111111");

            assertThrows(UnsupportedOperationException.class, () -> store.putAllDurably(Map.of("new", "value")));
            assertTrue(raw.isEmpty());
        } finally {
            raw.shutdown();
        }
    }
}
