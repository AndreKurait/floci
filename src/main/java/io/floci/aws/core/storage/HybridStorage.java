package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonExceptions;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageJson;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Hybrid storage: in-memory reads with async flush to disk.
 * Writes go to memory immediately, then flushed to disk periodically.
 */
public class HybridStorage<K, V> implements StorageBackend<K, V>, StorageWorkerLifecycle {

    private static final Logger LOG = Logger.getLogger(HybridStorage.class);

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;
    private final ScheduledExecutorService scheduler;
    private final Object flushLock = new Object();
    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private volatile StoreFile.Sync fileSync = StoreFile::force;
    // Set when the data directory is released: another emulator may own the file, so nothing writes it.
    private volatile boolean released;

    public HybridStorage(Path filePath, TypeReference<Map<K, V>> typeReference, long flushIntervalMs) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();

        this.scheduler = StorageFiles.scheduleEvery("hybrid-storage-flush", flushIntervalMs, this::flushIfDirty);
    }

    @Override
    public synchronized boolean persistIfCurrent(K key, V value) {
        if (value == null || store.get(key) != value) {
            return false;
        }
        requireOpen();
        dirty.set(true);
        return true;
    }

    @Override
    public synchronized void put(K key, V value) {
        requireOpen();
        store.put(key, value);
        dirty.set(true);
    }


    @Override
    public synchronized void putAllAtomically(Map<K, V> entries) {
        if (entries.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.putAll(Map.copyOf(entries));
        store = candidate;
        dirty.set(true);
    }

    @Override
    public synchronized void putAllDurably(Map<K, V> entries) {
        synchronized (flushLock) {
            requireOpen();
            ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
            candidate.putAll(Map.copyOf(entries));
            try {
                writeUnsynced(candidate);
            } catch (JacksonException | IOException exception) {
                throw new UncheckedIOException("Failed to persist atomic batch to " + filePath, JacksonExceptions.asIOException(exception));
            }
            store = candidate;
        }
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        store.remove(key);
        dirty.set(true);
    }

    @Override
    public synchronized void deleteAllAtomically(Set<K> keys) {
        if (keys.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.keySet().removeAll(Set.copyOf(keys));
        store = candidate;
        dirty.set(true);
    }

    @Override
    public synchronized void applyAtomically(Map<K, V> entries, Set<K> keys) {
        Map<K, V> replacements = Map.copyOf(entries);
        Set<K> deletions = Set.copyOf(keys);
        if (replacements.isEmpty() && deletions.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.putAll(replacements);
        candidate.keySet().removeAll(deletions);
        store = candidate;
        dirty.set(true);
    }

    @Override
    public List<V> scan(Predicate<K> keyFilter) {
        return store.entrySet().stream()
                .filter(e -> keyFilter.test(e.getKey()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toCollection(ArrayList::new));
    }

    @Override
    public Set<K> keys() {
        return Set.copyOf(store.keySet());
    }

    @Override
    public boolean isEmpty() {
        return store.isEmpty();
    }

    @Override
    public void flush() {
        // A reset and a shutdown flush every store, also the ones nothing changed. The lock is taken first: a
        // background flush clears the mark before it writes, and callers count on the file when this returns.
        synchronized (flushLock) {
            // A value may have changed in place, without a mark.
            if (dirty.getAndSet(false) || !savedAsIs()) {
                persistToDisk();
            }
        }
    }

    @Override
    public synchronized void load() {
        requireOpen();
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        Map<K, V> data;
        try {
            data = StoreFile.read(filePath, typeReference);
        } catch (StorageException e) {
            // A shutdown flushes, and that must not replace the file.
            released = true;
            throw e;
        }
        store.clear();
        store.putAll(data);
        LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
    }

    @Override
    public synchronized void clear() {
        if (store.isEmpty() && !dirty.get() && savedAsIs()) {
            return;
        }
        store.clear();
        dirty.set(false);
        persistToDisk();
    }

    @Override
    public boolean stopWorkers() {
        if (!StorageFiles.stop(scheduler)) {
            return false;
        }
        release();
        return true;
    }

    @Override
    public boolean workersStopped() {
        return scheduler.isTerminated();
    }

    @Override
    public void shutdown() {
        boolean stopped = StorageFiles.stop(scheduler);
        try {
            flush();
        } finally {
            if (stopped) {
                release();
            }
        }
    }

    private synchronized void release() {
        synchronized (flushLock) {
            released = true;
        }
    }

    private void requireOpen() {
        if (released) {
            throw new StorageException("Storage was released: " + filePath);
        }
    }

    private void flushIfDirty() {
        if (dirty.compareAndSet(true, false)) {
            persistToDisk();
        }
    }

    @Override
    public void flushOrThrow() {
        synchronized (flushLock) {
            requireOpen();
            try {
                writeUnsynced(store);
            } catch (JacksonException | IOException exception) {
                dirty.set(true);
                throw new UncheckedIOException("Failed to persist data to " + filePath, JacksonExceptions.asIOException(exception));
            }
        }
    }

    private void persistToDisk() {
        synchronized (flushLock) {
            if (released) {
                LOG.debugv("Storage {0} was released; changes remain in memory only", filePath);
                return;
            }
            Map<K, V> snapshot = store;
            try {
                StoreFile.replaceSynced(filePath, file -> objectMapper.writeValue(file.toFile(), snapshot), fileSync);
                LOG.debugv("Flushed {0} entries to {1}", snapshot.size(), filePath);
            } catch (JacksonException | IOException e) {
                LOG.errorv(e, "Failed to persist data to {0}", filePath);
                dirty.set(true);
            }
        }
    }

    void setFileSync(StoreFile.Sync sync) {
        this.fileSync = sync;
    }

    /** Whether the file holds just what a write would put there. An empty store needs none. */
    private boolean savedAsIs() {
        if (!Files.exists(filePath)) {
            return store.isEmpty();
        }
        try (InputStream saved = new BufferedInputStream(Files.newInputStream(filePath))) {
            objectMapper.writeValue(new OutputStream() {
                @Override
                public void write(int b) throws IOException {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    byte[] next = saved.readNBytes(length);
                    if (!Arrays.equals(next, 0, next.length, bytes, offset, offset + length)) {
                        throw new IOException("differs");
                    }
                }
            }, store);
            return saved.read() < 0;
        } catch (IOException | JacksonException differs) {
            return false;
        }
    }

    /** For a request that waits. The store stays marked, so the next background flush writes the file with a sync. */
    private void writeUnsynced(Map<K, V> entries) throws IOException {
        StorageFiles.writeAtomically(filePath, file -> objectMapper.writeValue(file.toFile(), entries));
        dirty.set(true);
    }
}
