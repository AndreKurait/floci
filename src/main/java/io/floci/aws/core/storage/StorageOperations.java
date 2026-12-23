package io.floci.aws.core.storage;

import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

public final class StorageOperations {

    private StorageOperations() {}

    /** Persist a current value through the fork contract; memory needs only an identity check. */
    public static <K, V> boolean persistIfCurrent(StorageBackend<K, V> store, K key, V value) {
        if (store instanceof InMemoryStorage<?, ?>) {
            synchronized (store) {
                return value != null && store.get(key).orElse(null) == value;
            }
        }
        return requiredLegacy(store).persistIfCurrent(key, value);
    }

    /** Memory keeps its volatile contract; disk backends must persist before publication. */
    public static <K, V> void putAllDurably(StorageBackend<K, V> store, Map<K, V> entries) {
        if (store instanceof InMemoryStorage<?, ?>) {
            store.putAllAtomically(entries);
            return;
        }
        requiredLegacy(store).putAllDurably(entries);
    }

    /** Applies the legacy deletion-wins rule, including when the delegate uses core batches. */
    public static <K, V> void applyAtomically(StorageBackend<K, V> store, Map<K, V> entries, Set<K> keys) {
        if (store instanceof InMemoryStorage<?, ?>) {
            Map<K, V> puts = new LinkedHashMap<>(Map.copyOf(entries));
            Set<K> deletes = Set.copyOf(keys);
            puts.keySet().removeAll(deletes);
            store.apply(StorageBatch.of(puts, deletes));
            return;
        }
        requiredLegacy(store).applyAtomically(entries, keys);
    }

    /** A memory checkpoint is a no-op; other backends must implement checked persistence. */
    public static <K, V> void flushOrThrow(StorageBackend<K, V> store) {
        if (store instanceof InMemoryStorage<?, ?>) {
            store.checkpoint();
            return;
        }
        requiredLegacy(store).flushOrThrow();
    }

    // Qualified to distinguish the fork's guarantees from the imported core interface.
    private static <K, V> io.floci.aws.core.storage.StorageBackend<K, V> requiredLegacy(StorageBackend<K, V> store) {
        if (store instanceof io.floci.aws.core.storage.StorageBackend<K, V> compatible) {
            return compatible;
        }
        throw new UnsupportedOperationException("The backend does not support the fork's persistence guarantees");
    }

    public static void deleteByPrefix(StorageBackend<String, ?> store, String prefix) {
        store.keys().stream()
                .filter(key -> key.startsWith(prefix))
                .toList()
                .forEach(store::delete);
    }

    /** Deletes matching values in one commit, preserving account ownership of legacy keys. */
    public static <V> void deleteMatchingAtomically(StorageBackend<String, V> store, Predicate<V> valueFilter) {
        deleteMatchingAtomically(store, key -> true, valueFilter);
    }

    /**
     * As above; with {@code keyFilter}, only among the keys it accepts, each as {@code store} names it: a
     * Region view's logical key, an account store's account-relative key or unprefixed legacy key.
     */
    public static <V> void deleteMatchingAtomically(StorageBackend<String, V> store, Predicate<String> keyFilter,
                                                    Predicate<V> valueFilter) {
        if (store instanceof AccountAwareStorageBackend<V> accountAware) {
            accountAware.deleteMatchingIncludingLegacyAtomically(keyFilter, valueFilter);
        } else if (store instanceof RegionScopedStorage<V> regional) {
            regional.deleteMatchingAtomically(keyFilter, valueFilter);
        } else {
            Set<String> keys = new LinkedHashSet<>();
            for (String key : store.keys()) {
                if (keyFilter.test(key) && store.get(key).filter(valueFilter).isPresent()) {
                    keys.add(key);
                }
            }
            store.deleteAllAtomically(keys);
        }
    }
}
