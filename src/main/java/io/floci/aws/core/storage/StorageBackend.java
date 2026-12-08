package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBatch;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The fork's storage guarantees on top of floci-core's shared backend API.
 *
 * <p>The legacy mixed operation makes deletions win; the core batch operation makes puts win.
 * Both enter the same atomic backend operation, with their respective overlap rule preserved.
 *
 * @param <K> the key type
 * @param <V> the value type
 */
// Qualified because the core contract and this compatibility extension share the same name.
public interface StorageBackend<K, V> extends io.floci.core.storage.StorageBackend<K, V> {

    void put(K key, V value);

    /**
     * Persist a live value only while this exact object remains stored under the key.
     * Coordinate the identity check with deletion, clearing and replacement. This never
     * inserts a missing record and retains the backend's normal write durability.
     */
    default boolean persistIfCurrent(K key, V value) {
        throw new UnsupportedOperationException("Conditional persistence is not supported by this backend");
    }

    /**
     * Store several entries as one logical write. Backends that can persist a batch more
     * efficiently should override this method; the default preserves compatibility for
     * lightweight and service-specific implementations.
     */
    default void putAll(Map<K, V> entries) {
        entries.forEach(this::put);
    }

    /**
     * Publish replacement values as one batch, including in snapshots and WAL replay.
     * Callers must not mutate values already stored here. Persistent and WAL backends
     * report write failures before publishing; hybrid retains its asynchronous durability.
     * Unsupported backends reject the operation without changing any entries.
     */
    default void putAllAtomically(Map<K, V> entries) {
        throw new UnsupportedOperationException("Atomic batches are not supported by this backend");
    }

    /** Atomic batch persisted before publication, including in hybrid mode; memory remains volatile. */
    default void putAllDurably(Map<K, V> entries) {
        throw new UnsupportedOperationException("Durable atomic batches are not supported by this backend");
    }

    Optional<V> get(K key);

    void delete(K key);

    /** Remove keys as one storage commit, with the same durability guarantees as atomic puts. */
    default void deleteAllAtomically(Set<K> keys) {
        throw new UnsupportedOperationException("Atomic deletions are not supported by this backend");
    }

    /**
     * Replace values and remove keys as one storage commit. Deletion wins when a key
     * occurs in both arguments. Values must not be mutated after publication. This has
     * the same durability guarantees as atomic puts, including asynchronous hybrid writes.
     * Unsupported backends reject the operation without changing any entries.
     */
    default void applyAtomically(Map<K, V> entries, Set<K> keys) {
        throw new UnsupportedOperationException("Mixed atomic batches are not supported by this backend");
    }

    /** Applies a core batch while retaining the legacy mixed operation's deletion rule. */
    @Override
    default void apply(StorageBatch<K, V> batch) {
        Set<K> deletions = new LinkedHashSet<>(batch.deletes());
        deletions.removeAll(batch.puts().keySet());
        applyAtomically(batch.puts(), deletions);
    }

    /** A core checkpoint has the same checked durability boundary as the legacy flush. */
    @Override
    default void checkpoint() {
        flushOrThrow();
    }

    /**
     * Return a new mutable list of values whose keys pass the filter. Callers may sort,
     * filter, or otherwise mutate the returned list without affecting the underlying store.
     */
    List<V> scan(Predicate<K> keyFilter);

    /** Return all keys in this store. */
    Set<K> keys();

    /** Whether the store holds no entries. */
    default boolean isEmpty() {
        return keys().isEmpty();
    }

    /** Persist data to disk if applicable. */
    void flush();

    /** Persist current state and report failure before a dependent durable outcome is acknowledged. */
    default void flushOrThrow() {
        throw new UnsupportedOperationException("Checked persistence is not supported by this backend");
    }

    /** Load data from disk on startup. */
    void load();

    /** Clear all data. */
    void clear();
}
