package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Wraps the storage backend for Lambda Layer Versions.
 * Keys follow the pattern: layer::{region}::{layerName}::{version}
 *
 * <p>A version that was deleted while functions had it stays in the storage. Only {@link #getForFunction} finds it.
 */
@ApplicationScoped
public class LambdaLayerStore {

    private final StorageBackend<String, LambdaLayerVersion> backend;
    /** The highest number of a version that was deleted, by layer. */
    private final StorageBackend<String, Long> deletedVersions;

    @Inject
    public LambdaLayerStore(StorageFactory storageFactory) {
        this.backend = storageFactory.create("lambda", "lambda-layers.json",
                new TypeReference<Map<String, LambdaLayerVersion>>() {});
        this.deletedVersions = storageFactory.create("lambda", "lambda-deleted-layer-versions.json",
                new TypeReference<Map<String, Long>>() {});
    }

    LambdaLayerStore(StorageBackend<String, LambdaLayerVersion> backend) {
        this(backend, backend instanceof AccountAwareStorageBackend<LambdaLayerVersion> aware
                ? AccountAwareStorageBackend.inMemory(aware.defaultAccountId()) : new InMemoryStorage<>());
    }

    LambdaLayerStore(StorageBackend<String, LambdaLayerVersion> backend, StorageBackend<String, Long> deletedVersions) {
        this.backend = backend;
        this.deletedVersions = deletedVersions;
    }

    public void save(String region, LambdaLayerVersion layerVersion) {
        backend.put(key(region, layerVersion.getLayerName(), layerVersion.getVersion()), layerVersion);
    }

    /** As {@link #save}, in the account {@code accountId} that owns the version, for a caller of another account. */
    public void saveForAccount(String accountId, String region, LambdaLayerVersion layerVersion) {
        AccountAwareStorageBackend.putInAccount(backend, accountId,
                key(region, layerVersion.getLayerName(), layerVersion.getVersion()), layerVersion);
    }

    public Optional<LambdaLayerVersion> get(String region, String layerName, long version) {
        return backend.get(key(region, layerName, version)).filter(layer -> !layer.isDeleted());
    }

    /** Resolves an owned layer from an async worker without a request account context. */
    public Optional<LambdaLayerVersion> getForAccount(
            String accountId, String region, String layerName, long version) {
        return getForFunction(accountId, region, layerName, version).filter(layer -> !layer.isDeleted());
    }

    /** As {@link #getForAccount}, for a function that has the layer: also one that was deleted since. */
    public Optional<LambdaLayerVersion> getForFunction(
            String accountId, String region, String layerName, long version) {
        if (backend instanceof AccountAwareStorageBackend<LambdaLayerVersion> aware) {
            return aware.getForAccountMigratingLegacy(accountId, key(region, layerName, version),
                    layer -> accountId.equals(AwsArnUtils.accountOrDefault(layer.getLayerVersionArn(), "")));
        }
        return backend.get(key(region, layerName, version));
    }

    /**
     * Returns all versions of a given layer in a region, sorted by version ascending.
     */
    public List<LambdaLayerVersion> listVersions(String region, String layerName) {
        return scan(layerKey(region, layerName))
                .sorted((a, b) -> Long.compare(a.getVersion(), b.getVersion()))
                .toList();
    }

    /**
     * The number the next version of a layer gets. "Lambda never reuses a version number for a layer name", whichever of
     * its versions are deleted (Lambda Developer Guide, "Deleting a layer version").
     */
    public long nextVersion(String region, String layerName) {
        String layer = layerKey(region, layerName);
        long stored = backend.scan(k -> k.startsWith(layer)).stream()
                .mapToLong(LambdaLayerVersion::getVersion).max().orElse(0);
        return Math.max(stored, deletedVersions.get(layer).orElse(0L)) + 1;
    }

    /**
     * The versions of every account that functions keep: those that are deleted, and those that are kept for accounts
     * their policy no longer shares them with. What decides whether each stays is the functions that have it.
     */
    List<LambdaLayerVersion> listKeptForFunctions() {
        return AccountAwareStorageBackend.valuesInEveryAccount(backend, key -> key.startsWith("layer::")).stream()
                .filter(layer -> layer.isDeleted()
                        || (layer.getKeptForAccounts() != null && !layer.getKeptForAccounts().isEmpty()))
                .toList();
    }

    private Stream<LambdaLayerVersion> scan(String prefix) {
        return backend.scan(k -> k.startsWith(prefix)).stream().filter(layer -> !layer.isDeleted());
    }

    /**
     * Returns every version of every layer in a region, ordered by layer name then version
     * ascending. ListLayers needs all versions, not just the latest of each: under a
     * CompatibleRuntime or CompatibleArchitecture filter, LatestMatchingVersion is the newest
     * version that matches, which may not be the newest version overall.
     */
    public List<LambdaLayerVersion> listAllVersions(String region) {
        return scan("layer::" + region + "::")
                .sorted(Comparator.comparing(LambdaLayerVersion::getLayerName)
                        .thenComparingLong(LambdaLayerVersion::getVersion))
                .toList();
    }

    /**
     * Returns all distinct layers in a region (latest version of each).
     */
    public List<LambdaLayerVersion> listLayers(String region) {
        // Group by layer name and return the latest version of each
        return scan("layer::" + region + "::")
                .collect(Collectors.groupingBy(LambdaLayerVersion::getLayerName))
                .values().stream()
                .map(versions -> versions.stream()
                        .max((a, b) -> Long.compare(a.getVersion(), b.getVersion()))
                        .orElseThrow())
                .toList();
    }

    public void delete(String region, String layerName, long version) {
        String layer = layerKey(region, layerName);
        deletedVersions.put(layer, Math.max(version, deletedVersions.get(layer).orElse(0L)));
        backend.delete(key(region, layerName, version));
    }

    /** As {@link #delete}, in the account {@code accountId} that owns the version, for a caller of another account. */
    public void deleteForAccount(String accountId, String region, String layerName, long version) {
        String layer = layerKey(region, layerName);
        long highest = AccountAwareStorageBackend.getInAccount(deletedVersions, accountId, layer).orElse(0L);
        AccountAwareStorageBackend.putInAccount(deletedVersions, accountId, layer, Math.max(version, highest));
        AccountAwareStorageBackend.deleteInAccount(backend, accountId, key(region, layerName, version));
    }

    /**
     * Deletes all versions of a layer.
     */
    public void deleteAll(String region, String layerName) {
        listVersions(region, layerName).forEach(lv -> delete(region, lv.getLayerName(), lv.getVersion()));
    }

    private static String layerKey(String region, String layerName) {
        return "layer::" + region + "::" + layerName + "::";
    }

    private static String key(String region, String layerName, long version) {
        return layerKey(region, layerName) + version;
    }
}
