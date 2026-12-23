package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonExceptions;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageFiles;
import io.floci.core.storage.StorageJson;
import io.floci.core.storage.StorageQuarantine;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JSON file-backed persistent storage.
 * Loads all data into memory on startup for fast reads.
 * Write-through on every put/delete.
 * Uses atomic writes (temp file + rename) for safety.
 */
public class PersistentStorage<K, V> implements StorageBackend<K, V>, StorageWorkerLifecycle {

    private static final Logger LOG = Logger.getLogger(PersistentStorage.class);

    private volatile ConcurrentHashMap<K, V> store = new ConcurrentHashMap<>();
    private final Path filePath;
    private final ObjectMapper objectMapper;
    private final TypeReference<Map<K, V>> typeReference;
    // Set when the data directory is released: another emulator may own the file, so nothing writes it.
    private boolean released;

    public PersistentStorage(Path filePath, TypeReference<Map<K, V>> typeReference) {
        this.filePath = filePath;
        this.typeReference = typeReference;
        this.objectMapper = StorageJson.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }

    @Override
    public synchronized boolean persistIfCurrent(K key, V value) {
        if (value == null || store.get(key) != value) {
            return false;
        }
        requireOpen();
        persistChecked();
        return true;
    }

    @Override
    public synchronized void put(K key, V value) {
        putAllChecked(Map.of(key, value));
    }


    @Override
    public synchronized void putAll(Map<K, V> entries) {
        putAllChecked(entries);
    }

    private void putAllChecked(Map<K, V> entries) {
        try {
            putAllAtomically(entries);
        } catch (UncheckedIOException failure) {
            throw new StorageException("Failed to persist data to " + filePath, failure.getCause());
        }
    }

    private void persistChecked() {
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), store));
        } catch (JacksonException | IOException failure) {
            throw new StorageException("Failed to persist data to " + filePath, JacksonExceptions.asIOException(failure));
        }
    }

    @Override
    public synchronized void putAllAtomically(Map<K, V> entries) {
        Map<K, V> replacements = Map.copyOf(entries);
        if (replacements.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.putAll(replacements);
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), candidate));
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to commit atomic batch to " + filePath, JacksonExceptions.asIOException(exception));
        }
        store = candidate;
    }

    @Override
    public void putAllDurably(Map<K, V> entries) {
        putAllAtomically(entries);
    }

    @Override
    public Optional<V> get(K key) {
        return Optional.ofNullable(store.get(key));
    }

    @Override
    public synchronized void delete(K key) {
        store.remove(key);
        persistToDisk();
    }

    @Override
    public synchronized void deleteAllAtomically(Set<K> keys) {
        if (keys.isEmpty()) {
            return;
        }
        requireOpen();
        ConcurrentHashMap<K, V> candidate = new ConcurrentHashMap<>(store);
        candidate.keySet().removeAll(Set.copyOf(keys));
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), candidate));
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to commit atomic deletions to " + filePath, JacksonExceptions.asIOException(exception));
        }
        store = candidate;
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
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), candidate));
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to commit mixed atomic batch to " + filePath, JacksonExceptions.asIOException(exception));
        }
        store = candidate;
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
        persistToDisk();
    }

    @Override
    public synchronized void load() {
        requireOpen();
        if (!Files.exists(filePath)) {
            LOG.debugv("No persistent file found at {0}, starting with empty store", filePath);
            return;
        }
        try {
            Map<K, V> data = objectMapper.readValue(filePath.toFile(), typeReference);
            store.clear();
            store.putAll(data);
            LOG.infov("Loaded {0} entries from {1}", store.size(), filePath);
        } catch (JacksonException e) {
            // Starting empty here silently drops all persisted state for this store, which can leave
            // other services (e.g. CloudFormation) referencing resources that now appear missing
            // (see issue #1634). Quarantine the unreadable file and log loudly so the data loss is
            // detectable rather than masquerading as an empty store.
            StorageQuarantine.quarantine(filePath, JacksonExceptions.asIOException(e), LOG);
        }
    }

    @Override
    public synchronized void clear() {
        store.clear();
        persistToDisk();
    }

    @Override
    public synchronized void flushOrThrow() {
        requireOpen();
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), store));
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException("Failed to persist data to " + filePath, JacksonExceptions.asIOException(exception));
        }
    }

    @Override
    public synchronized boolean stopWorkers() {
        released = true;
        return true;
    }

    @Override
    public boolean workersStopped() {
        return true;
    }

    @Override
    public void shutdown() {
        stopWorkers();
    }

    private void requireOpen() {
        if (released) {
            throw new StorageException("Storage was released: " + filePath);
        }
    }

    private synchronized void persistToDisk() {
        if (released) {
            LOG.debugv("Storage {0} was released; changes remain in memory only", filePath);
            return;
        }
        try {
            StorageFiles.writeAtomically(filePath, tempFile -> objectMapper.writeValue(tempFile.toFile(), store));
        } catch (JacksonException | IOException e) {
            LOG.errorv(e, "Failed to persist data to {0}", filePath);
        }
    }
}
