package io.floci.aws.core.storage;

import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * A Region view of an explicitly versioned, factory-owned account store. Scope framing works for published and
 * custom labels alike. The factory imports legacy data before handing out the store; live reads never fall back to
 * the retained legacy files, so deleting a migrated record cannot resurrect it.
 *
 * <p>A record an older Floci stored in a Region no partition knows ({@code floci.partitions.allow-unknown-regions})
 * has the key {@code <region>/<key>}, which cannot be told from a default-Region key with a slash, so the import keeps
 * it there under that whole key. The Region the label names reads the same record too, and replaces or deletes it: it
 * stays found in both places it was found in, and there is one of it. New records are framed and seen in one Region.
 */
// Qualified because the core backend import and the compatibility extension share a name.
public final class RegionScopedStorage<V> implements io.floci.aws.core.storage.StorageBackend<String, V> {

    private static final VersionedRegionKeys REGIONS = VersionedRegionKeys.INSTANCE;
    private final StorageBackend<String, V> delegate;
    private final RegionResolver regions;
    // The Region the import gave the keys that named no known Region; null where no import recorded one.
    private final String importRegion;

    public RegionScopedStorage(StorageFactory factory, RegionResolver regions, String service, String file,
                               TypeReference<Map<String, V>> type) {
        this(factory, regions, service, file, type, WriteProfile.DEFAULT);
    }

    public RegionScopedStorage(StorageFactory factory, RegionResolver regions, String service, String file,
                               TypeReference<Map<String, V>> type, WriteProfile profile) {
        this(factory.createRegional(service, file, type, profile, regions.getDefaultRegion()), regions);
    }

    private RegionScopedStorage(StorageBackend<String, V> delegate, RegionResolver regions) {
        this.delegate = delegate;
        this.regions = regions;
        this.importRegion = delegate instanceof RegionalStorageDataset<V> dataset ? dataset.importRegion() : null;
    }

    /** An explicit v2 view for a caller that already owns a versioned backend; it performs no format guessing. */
    static <V> RegionScopedStorage<V> versioned(StorageBackend<String, V> delegate, RegionResolver regions) {
        return new RegionScopedStorage<>(delegate, regions);
    }

    @Override
    public void put(String key, V value) {
        String imported = importedKey(key);
        if (imported == null) {
            delegate.put(prefix() + key, value);
        } else {
            delegate.apply(StorageBatch.of(Map.of(prefix() + key, value), Set.of(imported)));
        }
    }

    /** Publishes one regional batch, which also takes the place of the imported records under its keys. */
    @Override
    public void putAllAtomically(Map<String, V> entries) {
        if (entries.keySet().stream().anyMatch(key -> importedKey(key) != null)) {
            apply(StorageBatch.puts(entries));
            return;
        }
        Map<String, V> scoped = new LinkedHashMap<>();
        String regionPrefix = prefix();
        entries.forEach((key, value) -> scoped.put(regionPrefix + key, value));
        delegate.putAllAtomically(scoped);
    }

    @Override
    public void deleteAllAtomically(Set<String> keys) {
        apply(StorageBatch.deletes(keys));
    }

    @Override
    public void flushOrThrow() {
        StorageOperations.flushOrThrow(delegate);
    }

    @Override
    public Optional<V> get(String key) {
        return delegate.get(prefix() + key).or(() -> {
            String imported = importedKey(key);
            return imported == null ? Optional.empty() : delegate.get(imported);
        });
    }

    /** Reads the named account and Region in place, including from a request in another account or Region. */
    public Optional<V> readInAccount(String accountId, String region, String key) {
        return AccountAwareStorageBackend.readInAccount(delegate, accountId, REGIONS.prefix(region) + key)
                .or(() -> labelsImports(region)
                        ? AccountAwareStorageBackend.readInAccount(delegate, accountId, importPrefix(region) + key)
                        : Optional.empty());
    }

    @Override
    public void delete(String key) {
        String imported = importedKey(key);
        if (imported == null) {
            delegate.delete(prefix() + key);
        } else {
            delegate.apply(StorageBatch.deletes(Set.of(prefix() + key, imported)));
        }
    }

    @Override
    public void deleteDurably(String key) {
        String imported = importedKey(key);
        if (imported != null) {
            // First, so a failure between the two cannot bring the older value back.
            delegate.deleteDurably(imported);
        }
        delegate.deleteDurably(prefix() + key);
    }

    @Override
    public void apply(StorageBatch<String, V> batch) {
        String prefix = prefix();
        Map<String, V> puts = new LinkedHashMap<>();
        Set<String> deletes = new LinkedHashSet<>();
        batch.puts().forEach((key, value) -> {
            puts.put(prefix + key, value);
            addImported(key, deletes);
        });
        batch.deletes().forEach(key -> {
            deletes.add(prefix + key);
            addImported(key, deletes);
        });
        delegate.apply(StorageBatch.of(puts, deletes));
    }

    @Override
    public List<V> scan(Predicate<String> keyFilter) {
        List<V> values = new ArrayList<>();
        for (String key : keys()) {
            if (keyFilter.test(key)) {
                get(key).ifPresent(values::add);
            }
        }
        return values;
    }

    public record RegionEntry<V>(String region, String key, V value) { }

    /**
     * Every Region of the request's account, with explicit scope provenance for workers. An imported record that names
     * a Region no partition knows comes once, as the default Region's {@code <region>/<key>}.
     */
    public List<RegionEntry<V>> scanEveryRegion() {
        List<RegionEntry<V>> entries = new ArrayList<>();
        for (String stored : delegate.keys()) {
            String region = REGIONS.requireScope(stored);
            String key = stored.substring(REGIONS.prefix(region).length());
            delegate.get(stored).ifPresent(value -> entries.add(new RegionEntry<>(region, key, value)));
        }
        return entries;
    }

    @Override
    public Set<String> keys() {
        String prefix = prefix();
        String imports = importPrefixHere();
        Set<String> keys = new LinkedHashSet<>();
        for (String stored : delegate.keys()) {
            String key = logicalKey(stored, prefix, imports);
            if (key != null) {
                keys.add(key);
            }
        }
        return keys;
    }

    void deleteMatchingAtomically(Predicate<String> keyFilter, Predicate<V> valueFilter) {
        String prefix = prefix();
        String imports = importPrefixHere();
        StorageOperations.deleteMatchingAtomically(delegate, stored -> {
            String key = logicalKey(stored, prefix, imports);
            return key != null && keyFilter.test(key);
        }, valueFilter);
    }

    @Override
    public void clear() {
        apply(StorageBatch.deletes(keys()));
    }

    @Override
    public void flush() {
        delegate.flush();
    }

    @Override
    public void checkpoint() {
        delegate.checkpoint();
    }

    @Override
    public void load() {
        delegate.load();
    }

    private String prefix() {
        return REGIONS.prefix(regions.getRegion());
    }

    /** The key {@code stored} has under {@code prefix} or, unless null, {@code imports}; null for another Region's. */
    private static String logicalKey(String stored, String prefix, String imports) {
        REGIONS.requireScope(stored);
        if (stored.startsWith(prefix)) {
            return stored.substring(prefix.length());
        }
        return imports != null && stored.startsWith(imports) ? stored.substring(imports.length()) : null;
    }

    /** Whether an older Floci's records of {@code region} were imported as default-Region keys that start with it. */
    private boolean labelsImports(String region) {
        return !region.equals(importedInto()) && !RegionResolver.isKnownRegion(region);
    }

    private String importedInto() {
        return importRegion == null ? regions.getDefaultRegion() : importRegion;
    }

    private String importPrefix(String region) {
        return REGIONS.prefix(importedInto()) + AwsRegionKeys.INSTANCE.prefix(region);
    }

    /** What starts the imported records the request's Region also reads, null for a Region with none. */
    private String importPrefixHere() {
        String region = regions.getRegion();
        return labelsImports(region) ? importPrefix(region) : null;
    }

    /** Where an imported record of the request's Region is stored, null when there is none under {@code key}. */
    private String importedKey(String key) {
        String imports = importPrefixHere();
        return imports != null && delegate.get(imports + key).isPresent() ? imports + key : null;
    }

    private void addImported(String key, Set<String> deletes) {
        String imported = importedKey(key);
        if (imported != null) {
            deletes.add(imported);
        }
    }
}
