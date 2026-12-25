package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.elasticache.ElastiCacheTagResourceArn.TagResourceRef;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.elasticache.model.ServerlessCache.CacheUsageLimits;
import io.floci.aws.services.elasticache.model.ServerlessCache.DataStorage;
import io.floci.aws.services.elasticache.model.ServerlessCache.EcpuPerSecond;
import io.floci.aws.services.elasticache.model.ServerlessCacheSnapshot;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

@ApplicationScoped
public class ElastiCacheServerlessService implements Resettable {
    private static final Logger LOG = Logger.getLogger(ElastiCacheServerlessService.class);

    /** The file of the caches, which {@link ElastiCacheService} reads too. */
    static final String STORE = "elasticache-serverless-caches.json";

    /** The file of the snapshots of the caches, which outlive the cache they were taken of. */
    static final String SNAPSHOT_STORE = "elasticache-serverless-snapshots.json";

    /**
     * The file of the RDB archives of those snapshots, as base64 text under the key of the snapshot's record. A record
     * is written after its archive and removed before it, so a record that is there always has its archive.
     */
    static final String SNAPSHOT_DATA_STORE = "elasticache-serverless-snapshot-data.json";

    private final AccountAwareStorageBackend<ServerlessCache> caches;
    private final AccountAwareStorageBackend<ServerlessCacheSnapshot> snapshots;
    private final AccountAwareStorageBackend<String> snapshotArchives;
    private final RegionResolver resolver;
    private final ElastiCacheService runtime;
    private final ElastiCacheMemcachedService memcached;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    @Inject
    public ElastiCacheServerlessService(StorageFactory factory, RegionResolver resolver, ElastiCacheService runtime,
                                        ElastiCacheMemcachedService memcached) {
        this.caches = factory.create("elasticache", STORE,
                new TypeReference<Map<String, ServerlessCache>>() {});
        this.snapshots = factory.create("elasticache", SNAPSHOT_STORE,
                new TypeReference<Map<String, ServerlessCacheSnapshot>>() {});
        this.snapshotArchives = factory.create("elasticache", SNAPSHOT_DATA_STORE,
                new TypeReference<Map<String, String>>() {});
        this.resolver = resolver;
        this.runtime = runtime;
        this.memcached = memcached;
    }

    /**
     * Moves the archives that snapshot records still hold, as an earlier build saved them, to the store of archives,
     * then removes the archives that have no record. A record that holds an archive is the one that has not been moved:
     * its archive is written to the store first and the record is rewritten without it second, so a move that stops in
     * between leaves the archive in both places and the next start finishes it. A record without an archive has
     * nothing to move, which is what keeps a move that is done from being done again. An archive with no record is
     * what a snapshot leaves when it stops between its two writes, or a delete between its two removals; nothing
     * reads it, and the next snapshot of that name replaces it.
     */
    @PostConstruct
    void moveArchivesToTheirStore() {
        for (AccountEntry<ServerlessCacheSnapshot> entry : snapshots.scanAllAccountEntries(key -> true)) {
            if (entry.value().getArchive() == null) {
                continue;
            }
            try {
                snapshotArchives.putForAccount(entry.accountId(), entry.key(), entry.value().getArchive());
                snapshots.putForAccount(entry.accountId(), entry.key(), copy(entry.value()));
                LOG.infov("Moved the data of serverless cache snapshot {0} to its own store", entry.key());
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not move the data of serverless cache snapshot {0}, it stays in its record",
                        entry.key());
            }
        }
        for (AccountEntry<String> entry : snapshotArchives.scanAllAccountEntries(key -> true)) {
            if (snapshots.getForAccount(entry.accountId(), entry.key()).isEmpty()) {
                try {
                    snapshotArchives.deleteForAccount(entry.accountId(), entry.key());
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "Could not remove the data of serverless cache snapshot {0} that has no record",
                            entry.key());
                }
            }
        }
    }

    public record CreateServerlessCacheRequest(String serverlessCacheName, String engine, String majorEngineVersion,
                                               String description, List<String> subnetIds, List<String> securityGroupIds,
                                               String userGroupId, String kmsKeyId, CacheUsageLimits cacheUsageLimits,
                                               Integer snapshotRetentionLimit, String dailySnapshotTime,
                                               List<String> snapshotArnsToRestore, Map<String, String> tags) {}

    public record ModifyServerlessCacheRequest(String serverlessCacheName, String description, String engine,
                                               String majorEngineVersion, List<String> securityGroupIds,
                                               String userGroupId, Boolean removeUserGroup, CacheUsageLimits cacheUsageLimits,
                                               Integer snapshotRetentionLimit, String dailySnapshotTime,
                                               boolean resetUnset) {

        /** The API form: an omitted field leaves the stored value unchanged. */
        public ModifyServerlessCacheRequest(String serverlessCacheName, String description, String engine,
                                            String majorEngineVersion, List<String> securityGroupIds,
                                            String userGroupId, Boolean removeUserGroup,
                                            CacheUsageLimits cacheUsageLimits, Integer snapshotRetentionLimit,
                                            String dailySnapshotTime) {
            this(serverlessCacheName, description, engine, majorEngineVersion, securityGroupIds, userGroupId,
                    removeUserGroup, cacheUsageLimits, snapshotRetentionLimit, dailySnapshotTime, false);
        }
    }

    public ServerlessCache createServerlessCache(CreateServerlessCacheRequest request) {
        String name = normalizedName(request.serverlessCacheName());
        String engine = normalizedEngine(request.engine());
        String major = request.majorEngineVersion() == null ? defaultMajor(engine) : request.majorEngineVersion();
        if (!defaultMajor(engine).equals(major)) {
            throw invalid("Only engine version " + defaultMajor(engine) + " is supported for " + engine + ".");
        }
        validateMetadata(request.description(), request.cacheUsageLimits(), request.snapshotRetentionLimit(),
                request.dailySnapshotTime());
        if (request.snapshotArnsToRestore() != null && !request.snapshotArnsToRestore().isEmpty()) {
            throw invalid("Snapshot restore is not supported locally.");
        }
        validateTagCount(request.tags());
        String rawGroup = request.userGroupId();
        String group = normalizedUserGroupId(rawGroup);
        String region = resolver.getRegion();
        validateGroup(group, engine, region);
        runtime.validateServerlessDependencies(request.subnetIds(), request.securityGroupIds(), request.kmsKeyId(), region);
        synchronized (lockFor(name)) {
            if (caches.get(key(name)).isPresent()) {
                throw new AwsException("ServerlessCacheAlreadyExistsFault", "Serverless cache " + name + " already exists.", 400);
            }
            boolean attached = false;
            CacheCluster backing = null;
            try {
                if (group != null) {
                    runtime.attachServerlessCache(group, key(name), engine);
                    attached = true;
                }
                String runtimeId = "serverless-" + UUID.randomUUID();
                ElastiCacheService.CreateCacheClusterRequest backingRequest = new ElastiCacheService.CreateCacheClusterRequest(
                        runtimeId, engine, null, null, 1, null, AuthMode.NO_AUTH, null, null, null,
                        0, null, null, null, null, null, null, false, region, Map.of());
                String account = resolver.getAccountId();
                backing = "memcached".equals(engine)
                        ? memcached.createServerlessBacking(backingRequest, name, account)
                        : runtime.createServerlessBacking(backingRequest, name, account, group);
                ServerlessCache cache = new ServerlessCache();
                cache.setServerlessCacheName(name);
                cache.setEngine(engine);
                cache.setMajorEngineVersion(major);
                cache.setFullEngineVersion(backing.getEngineVersion());
                cache.setDescription(request.description() == null ? "" : request.description());
                cache.setStatus("available");
                cache.setCreateTime(Instant.now());
                cache.setArn(resolver.buildArn("elasticache", region, ElastiCacheResourceType.SERVERLESS_CACHE.resource(name)));
                cache.setEndpoint(backing.getConfigurationEndpoint());
                cache.setReaderEndpoint(backing.getConfigurationEndpoint());
                cache.setRegion(region);
                cache.setAccountId(account);
                cache.setBackingCacheClusterId(runtimeId);
                cache.setSubnetIds(request.subnetIds());
                cache.setSecurityGroupIds(request.securityGroupIds());
                cache.setUserGroupId(group);
                cache.setKmsKeyId(request.kmsKeyId());
                cache.setCacheUsageLimits(request.cacheUsageLimits());
                cache.setSnapshotRetentionLimit(request.snapshotRetentionLimit() == null ? 0 : request.snapshotRetentionLimit());
                cache.setDailySnapshotTime(request.dailySnapshotTime());
                cache.setTags(request.tags());
                caches.put(key(name), cache);
                return copy(cache);
            } catch (RuntimeException exception) {
                // Each step runs on its own so a failed backing delete never leaves the group attached.
                if (backing != null) {
                    try {
                        deleteBacking(engine, backing.getCacheClusterId());
                    } catch (RuntimeException cleanupFailure) {
                        exception.addSuppressed(cleanupFailure);
                    }
                }
                if (attached) {
                    try {
                        runtime.detachServerlessCache(group, key(name));
                    } catch (RuntimeException cleanupFailure) {
                        exception.addSuppressed(cleanupFailure);
                    }
                }
                throw exception;
            }
        }
    }

    public ServerlessCache getServerlessCache(String name) {
        String normalized = normalizedName(name);
        synchronized (lockFor(normalized)) {
            return current(requireCache(normalized));
        }
    }

    public List<ServerlessCache> describeServerlessCaches(String name) {
        if (name != null && !name.isBlank()) {
            return List.of(getServerlessCache(name));
        }
        return caches.scan(key -> key.startsWith(resolver.getRegion() + "/")).stream()
                .map(this::currentOrStored).toList();
    }

    public ServerlessCache modifyServerlessCache(ModifyServerlessCacheRequest request) {
        String name = normalizedName(request.serverlessCacheName());
        validateMetadata(request.description(), request.cacheUsageLimits(), request.snapshotRetentionLimit(),
                request.dailySnapshotTime());
        if (Boolean.TRUE.equals(request.removeUserGroup()) && request.userGroupId() != null) {
            throw new AwsException("InvalidParameterCombination", "UserGroupId and RemoveUserGroup conflict.", 400);
        }
        synchronized (lockFor(name)) {
            ServerlessCache previous = requireCache(name);
            if (request.securityGroupIds() != null) {
                runtime.validateServerlessDependencies(previous.getSubnetIds(), request.securityGroupIds(), null, previous.getRegion());
            }
            if (request.engine() != null && !previous.getEngine().equals(normalizedEngine(request.engine()))
                    || request.majorEngineVersion() != null && !previous.getMajorEngineVersion().equals(request.majorEngineVersion())) {
                throw invalid("Changing engine or engine version is not supported locally.");
            }
            ServerlessCache updated = copy(previous);
            String group = Boolean.TRUE.equals(request.removeUserGroup()) ? null
                    : request.userGroupId() == null ? previous.getUserGroupId() : normalizedUserGroupId(request.userGroupId());
            validateGroup(group, previous.getEngine(), previous.getRegion());
            boolean changedGroup = !Objects.equals(group, previous.getUserGroupId());
            if (changedGroup && group != null) {
                runtime.attachServerlessCache(group, key(name), previous.getEngine());
            }
            try {
                if (changedGroup && !"memcached".equals(previous.getEngine())) {
                    runtime.updateServerlessUserGroup(previous.getBackingCacheClusterId(), previous.getAccountId(), group);
                }
                updated.setUserGroupId(group);
                if (request.description() != null) {
                    updated.setDescription(request.description());
                }
                if (request.securityGroupIds() != null) {
                    updated.setSecurityGroupIds(request.securityGroupIds());
                }
                // CloudFormation sends the whole desired state, so an omitted field goes back to its create default.
                if (request.cacheUsageLimits() != null || request.resetUnset()) {
                    updated.setCacheUsageLimits(request.cacheUsageLimits());
                }
                if (request.snapshotRetentionLimit() != null || request.resetUnset()) {
                    updated.setSnapshotRetentionLimit(
                            request.snapshotRetentionLimit() == null ? 0 : request.snapshotRetentionLimit());
                }
                if (request.dailySnapshotTime() != null || request.resetUnset()) {
                    updated.setDailySnapshotTime(request.dailySnapshotTime());
                }
                caches.put(key(name), updated);
            } catch (RuntimeException exception) {
                if (changedGroup) {
                    try {
                        runtime.updateServerlessUserGroup(previous.getBackingCacheClusterId(), previous.getAccountId(), previous.getUserGroupId());
                        if (group != null) {
                            runtime.detachServerlessCache(group, key(name));
                        }
                    } catch (RuntimeException rollbackFailure) {
                        exception.addSuppressed(rollbackFailure);
                    }
                }
                throw exception;
            }
            if (changedGroup && previous.getUserGroupId() != null) {
                runtime.detachServerlessCache(previous.getUserGroupId(), key(name));
            }
            return current(updated);
        }
    }

    /** Drives the tags to exactly the given set, the way CloudFormation reconciles a resource on update. */
    public ServerlessCache replaceTags(String name, Map<String, String> tags) {
        validateTagCount(tags);
        String normalized = normalizedName(name);
        synchronized (lockFor(normalized)) {
            ServerlessCache updated = copy(requireCache(normalized));
            updated.setTags(tags);
            caches.put(key(normalized), updated);
            return current(updated);
        }
    }

    /**
     * The tags of the serverless cache the ARN names, in the caller's account and the ARN's Region, as
     * {@code ListTagsForResource} reads them, none for one without tags; empty for an ARN of another account or kind,
     * or that is not the whole ARN of a serverless cache this service holds. Read in place, never moving a
     * pre-multi-account entry into the caller's account as the handlers' lookup does. A tag change stores a new map, so
     * the copy read is of one whole set.
     */
    public Optional<Map<String, String>> storedResourceTags(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException expected) {
            // Not an ARN: it names no serverless cache.
            return Optional.empty();
        }
        String resource = parsed.resource();
        if (!"elasticache".equals(parsed.service()) || !resource.startsWith(ElastiCacheResourceType.SERVERLESS_CACHE.prefix())
                || !resolver.getAccountId().equals(parsed.accountId())) {
            return Optional.empty();
        }
        String name = resource.substring(ElastiCacheResourceType.SERVERLESS_CACHE.prefix().length());
        return AccountAwareStorageBackend.readInAccount(caches, parsed.accountId(), key(parsed.region(), name))
                .filter(cache -> arn.equals(cache.getArn()))
                .map(ServerlessCache::getTags);
    }

    /** {@link #storedResourceTags}, none for an ARN that names no serverless cache this service holds. */
    public Map<String, String> storedTags(String arn) {
        return storedResourceTags(arn).orElse(Map.of());
    }

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        if (namesSnapshot(resourceArn)) {
            TagResourceRef ref = parseSnapshotArn(resourceArn, region);
            return snapshotOf(ref).getTags();
        }
        TagResourceRef ref = parseTagResourceArn(resourceArn, region);
        ServerlessCache cache = requireCache(ref.id());
        requireResourceArn(cache.getArn(), ref.resourceArn(), ref.id());
        return cache.getTags();
    }

    public Map<String, String> addTagsToResource(String resourceArn, Map<String, String> tags, String region) {
        if (namesSnapshot(resourceArn)) {
            TagResourceRef ref = parseSnapshotArn(resourceArn, region);
            synchronized (snapshotLock(ref.id())) {
                ServerlessCacheSnapshot snapshot = snapshotOf(ref);
                Map<String, String> previous = snapshot.getTags();
                snapshot.setTags(TagCommits.with(previous, tags));
                TagCommits.put(snapshots, key(ref.id()), snapshot, previous, snapshot::setTags);
                return snapshot.getTags();
            }
        }
        TagResourceRef ref = parseTagResourceArn(resourceArn, region);
        synchronized (lockFor(ref.id())) {
            ServerlessCache cache = requireCache(ref.id());
            requireResourceArn(cache.getArn(), ref.resourceArn(), ref.id());
            Map<String, String> previous = cache.getTags();
            cache.setTags(TagCommits.with(previous, tags));
            TagCommits.put(caches, key(ref.id()), cache, previous, cache::setTags);
            return cache.getTags();
        }
    }

    public Map<String, String> removeTagsFromResource(String resourceArn, List<String> tagKeys, String region) {
        if (namesSnapshot(resourceArn)) {
            TagResourceRef ref = parseSnapshotArn(resourceArn, region);
            synchronized (snapshotLock(ref.id())) {
                ServerlessCacheSnapshot snapshot = snapshotOf(ref);
                Map<String, String> previous = snapshot.getTags();
                snapshot.setTags(TagCommits.without(previous, tagKeys));
                TagCommits.put(snapshots, key(ref.id()), snapshot, previous, snapshot::setTags);
                return snapshot.getTags();
            }
        }
        TagResourceRef ref = parseTagResourceArn(resourceArn, region);
        synchronized (lockFor(ref.id())) {
            ServerlessCache cache = requireCache(ref.id());
            requireResourceArn(cache.getArn(), ref.resourceArn(), ref.id());
            Map<String, String> previous = cache.getTags();
            cache.setTags(TagCommits.without(previous, tagKeys));
            TagCommits.put(caches, key(ref.id()), cache, previous, cache::setTags);
            return cache.getTags();
        }
    }

    private static void validateTagCount(Map<String, String> tags) {
        if (tags != null && tags.size() > 50) {
            throw new AwsException("TagQuotaPerResourceExceeded", "At most 50 tags are supported.", 400);
        }
    }

    public ServerlessCache deleteServerlessCache(String name) {
        return deleteServerlessCache(name, null);
    }

    /**
     * Deletes the cache. A {@code finalSnapshotName} takes a snapshot of it first, and the cache is deleted only once
     * that snapshot exists: one that cannot be taken (a name already in use, a Memcached cache, a cache whose data
     * cannot be read) fails the delete and leaves the cache as it was. The snapshot's name stays locked from the check
     * that it is free until the delete is done, so nothing else takes or removes it meanwhile. A delete that fails
     * after the snapshot keeps it, because it may have destroyed the data before it failed; the retry of that delete
     * takes the snapshot again only while the cache still runs in the container the snapshot was read from, and is
     * refused in another one that holds keys, which that snapshot does not have, and in any container that still runs
     * and cannot be read.
     */
    public ServerlessCache deleteServerlessCache(String name, String finalSnapshotName) {
        String normalized = normalizedName(name);
        String finalName = finalSnapshotName == null ? null : normalizedSnapshotName(finalSnapshotName);
        synchronized (lockFor(normalized)) {
            ServerlessCache cache = requireCache(normalized);
            if (finalName == null) {
                return deleteCache(cache);
            }
            synchronized (snapshotLock(finalName)) {
                takeFinalSnapshot(cache, finalName);
                ServerlessCache deleted = deleteCache(cache);
                settleFinalSnapshot(finalName);
                return deleted;
            }
        }
    }

    private ServerlessCache deleteCache(ServerlessCache cache) {
        String name = cache.getServerlessCacheName();
        try {
            deleteBacking(cache.getEngine(), cache.getBackingCacheClusterId());
        } catch (AwsException e) {
            if (!"CacheClusterNotFound".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.warnv("Backing cluster {0} of serverless cache {1} is already gone, finishing the delete",
                    cache.getBackingCacheClusterId(), name);
        }
        if (cache.getUserGroupId() != null) {
            runtime.detachServerlessCache(cache.getUserGroupId(), key(name));
        }
        caches.delete(key(name));
        ServerlessCache deleted = copy(cache);
        deleted.setStatus("deleting");
        return deleted;
    }

    /**
     * Takes the final snapshot of a delete, whose cache and snapshot-name locks the caller holds, or resumes the one an
     * earlier attempt of the same delete left marked as pending for this cache's backing cluster. That attempt may have
     * destroyed the data before it failed, so this one replaces its snapshot only while the cache still runs in the
     * container the snapshot was read from. In another container, as a restart gives it, the snapshot of the earlier
     * attempt stands while that container holds no key, and the delete is refused once it does, because the keys that
     * were written there since are in no snapshot. The same goes for a container that still runs and cannot be read:
     * what is in it is unknown, so the delete is refused, and the earlier snapshot stands only for a container that is
     * gone. A snapshot of any other kind, or pending for another cache, is never replaced.
     */
    private void takeFinalSnapshot(ServerlessCache cache, String snapshotName) {
        ServerlessCacheSnapshot earlier = snapshots.get(key(snapshotName)).orElse(null);
        if (earlier == null) {
            takeSnapshot(cache, snapshotName, null, Map.of(), true);
            return;
        }
        if (!cache.getBackingCacheClusterId().equals(earlier.getPendingBackingClusterId())) {
            throw nameInUse(snapshotName);
        }
        CacheCluster backing;
        try {
            backing = backingOf(cache);
        } catch (AwsException gone) {
            LOG.warnv("Serverless cache {0} cannot be read again, its final snapshot {1} of an earlier attempt stands",
                    cache.getServerlessCacheName(), snapshotName);
            return;
        }
        if (earlier.getPendingContainerId() == null
                || !earlier.getPendingContainerId().equals(backing.getContainerId())) {
            keepSnapshotOfEarlierAttempt(cache, backing, snapshotName);
            return;
        }
        try {
            takeSnapshot(cache, backing, snapshotName, null, earlier.getTags(), true);
        } catch (AwsException unreadable) {
            if (runtime.serverlessBackingRuns(backing)) {
                throw new AwsException("InvalidServerlessCacheStateFault", "Serverless cache "
                        + cache.getServerlessCacheName() + " still runs and cannot be read again, so the final "
                        + "snapshot " + snapshotName + ", taken by an earlier attempt to delete it, may not hold "
                        + "what was written since. Delete it without a final snapshot name to keep that snapshot "
                        + "as it is. " + unreadable.getMessage(), 400);
            }
            LOG.warnv("Serverless cache {0} no longer runs and cannot be read again, its final snapshot {1} of an "
                    + "earlier attempt stands", cache.getServerlessCacheName(), snapshotName);
        }
    }

    /**
     * Lets the final snapshot of an earlier attempt stand for a cache that no longer runs in the container it was read
     * from, unless that container holds keys, which no snapshot has: then it refuses the delete, and the cache stays as
     * it is. A snapshot name that is free takes the cache as it is.
     */
    private void keepSnapshotOfEarlierAttempt(ServerlessCache cache, CacheCluster backing, String snapshotName) {
        if (runtime.serverlessBackingHoldsKeys(cache.getServerlessCacheName(), backing)) {
            throw new AwsException("InvalidServerlessCacheStateFault", "Serverless cache "
                    + cache.getServerlessCacheName() + " holds data that the final snapshot " + snapshotName
                    + ", taken by an earlier attempt to delete it, does not hold. Delete it with another final "
                    + "snapshot name to keep that data, or without one to keep that snapshot as it is.", 400);
        }
        LOG.warnv("Serverless cache {0} no longer runs in the container its final snapshot {1} was read from, "
                + "the snapshot of the earlier attempt stands", cache.getServerlessCacheName(), snapshotName);
    }

    /**
     * Marks the final snapshot of a delete that went through as an ordinary one. When this fails the snapshot stays
     * pending for the backing cluster of the cache that is gone, which no other cache can ever match.
     */
    private void settleFinalSnapshot(String snapshotName) {
        try {
            ServerlessCacheSnapshot snapshot = snapshots.get(key(snapshotName)).orElse(null);
            if (snapshot != null) {
                snapshot.setPendingBackingClusterId(null);
                snapshot.setPendingContainerId(null);
                snapshots.put(key(snapshotName), snapshot);
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Final snapshot {0} stays marked as pending", snapshotName);
        }
    }

    private void requireNameFree(String snapshotName) {
        if (snapshots.get(key(snapshotName)).isPresent()) {
            throw nameInUse(snapshotName);
        }
    }

    private static AwsException nameInUse(String snapshotName) {
        return new AwsException("ServerlessCacheSnapshotAlreadyExistsFault",
                "Serverless cache snapshot " + snapshotName + " already exists.", 400);
    }

    public ServerlessCacheSnapshot createServerlessCacheSnapshot(String cacheName, String snapshotName,
                                                                 String kmsKeyId, Map<String, String> tags) {
        String name = normalizedName(cacheName);
        String snapshot = normalizedSnapshotName(snapshotName);
        validateTagCount(tags);
        synchronized (lockFor(name)) {
            synchronized (snapshotLock(snapshot)) {
                requireNameFree(snapshot);
                return copy(takeSnapshot(requireCache(name), snapshot, kmsKeyId, tags, false));
            }
        }
    }

    private CacheCluster backingOf(ServerlessCache cache) {
        if ("memcached".equals(cache.getEngine())) {
            throw new AwsException("InvalidServerlessCacheStateFault", "Serverless cache "
                    + cache.getServerlessCacheName() + " runs Memcached, whose data Floci cannot snapshot.", 400);
        }
        try {
            return runtime.getServerlessBacking(cache.getBackingCacheClusterId(), cache.getAccountId());
        } catch (AwsException e) {
            throw new AwsException("InvalidServerlessCacheStateFault", "Serverless cache "
                    + cache.getServerlessCacheName() + " has no backing cache to snapshot.", 400);
        }
    }

    private ServerlessCacheSnapshot takeSnapshot(ServerlessCache cache, String snapshotName, String kmsKeyId,
                                                 Map<String, String> tags, boolean pendingFinal) {
        return takeSnapshot(cache, backingOf(cache), snapshotName, kmsKeyId, tags, pendingFinal);
    }

    /**
     * Takes the snapshot of {@code cache}, whose lock and snapshot-name lock the caller holds, and stores it before it
     * answers, so a caller that goes on to delete the cache does so only with the snapshot in place. Nothing is stored
     * when it cannot be taken. The caller has checked that the name is free, or that it is the pending snapshot of this
     * same cache that this one replaces. A pending snapshot records the backing cluster and the container it was read
     * from.
     */
    private ServerlessCacheSnapshot takeSnapshot(ServerlessCache cache, CacheCluster backing, String snapshotName,
                                                 String kmsKeyId, Map<String, String> tags, boolean pendingFinal) {
        String snapshotKey = key(snapshotName);
        String containerId = backing.getContainerId();
        String archive = runtime.readServerlessArchive(cache.getServerlessCacheName(), backing);
        ServerlessCacheSnapshot snapshot = new ServerlessCacheSnapshot();
        snapshot.setServerlessCacheSnapshotName(snapshotName);
        snapshot.setArn(resolver.buildArn("elasticache", cache.getRegion(),
                ElastiCacheResourceType.SERVERLESS_CACHE_SNAPSHOT.resource(snapshotName)));
        snapshot.setSnapshotType("manual");
        snapshot.setStatus("available");
        snapshot.setKmsKeyId(kmsKeyId);
        snapshot.setCreateTime(Instant.now());
        snapshot.setServerlessCacheName(cache.getServerlessCacheName());
        snapshot.setEngine(cache.getEngine());
        snapshot.setMajorEngineVersion(cache.getMajorEngineVersion());
        snapshot.setBytesUsedForCache(archive.length() * 3L / 4L);
        if (pendingFinal) {
            snapshot.setPendingBackingClusterId(cache.getBackingCacheClusterId());
            snapshot.setPendingContainerId(containerId);
        }
        snapshot.setTags(tags);
        // The archive first: a snapshot that is listed always has its data, and one that stops here has none listed.
        snapshotArchives.put(snapshotKey, archive);
        snapshots.put(snapshotKey, snapshot);
        LOG.infov("Serverless cache snapshot {0} of {1} created", snapshotName, cache.getServerlessCacheName());
        return snapshot;
    }

    /** The snapshots of the request's Region, those of {@code cacheName} and of {@code snapshotName} when given. */
    public List<ServerlessCacheSnapshot> describeServerlessCacheSnapshots(String cacheName, String snapshotName,
                                                                         String snapshotType) {
        if (snapshotName != null && !snapshotName.isBlank()) {
            return List.of(copy(requireSnapshot(normalizedSnapshotName(snapshotName))));
        }
        String cache = cacheName == null || cacheName.isBlank() ? null : normalizedName(cacheName);
        return snapshots.scan(key -> key.startsWith(resolver.getRegion() + "/")).stream()
                .filter(snapshot -> cache == null || cache.equals(snapshot.getServerlessCacheName()))
                .filter(snapshot -> snapshotType == null || snapshotType.isBlank()
                        || snapshotType.equalsIgnoreCase(snapshot.getSnapshotType()))
                .sorted(Comparator.comparing(ServerlessCacheSnapshot::getServerlessCacheSnapshotName))
                .map(ElastiCacheServerlessService::copy).toList();
    }

    public ServerlessCacheSnapshot deleteServerlessCacheSnapshot(String snapshotName) {
        String name = normalizedSnapshotName(snapshotName);
        synchronized (snapshotLock(name)) {
            ServerlessCacheSnapshot snapshot = requireSnapshot(name);
            // The record first: a snapshot that is listed always has its data, and one that stops here has none listed.
            snapshots.delete(key(name));
            removeArchive(name);
            ServerlessCacheSnapshot deleted = copy(snapshot);
            deleted.setStatus("deleting");
            return deleted;
        }
    }

    /** Removes the archive of a snapshot whose record is gone; one that stays is replaced by the next snapshot. */
    private void removeArchive(String snapshotName) {
        try {
            snapshotArchives.delete(key(snapshotName));
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not remove the data of deleted serverless cache snapshot {0}", snapshotName);
        }
    }

    private ServerlessCacheSnapshot requireSnapshot(String name) {
        return snapshots.get(key(name)).orElseThrow(() -> new AwsException("ServerlessCacheSnapshotNotFoundFault",
                "Serverless cache snapshot " + name + " not found.", 404));
    }

    private static String normalizedSnapshotName(String name) {
        if (name == null || name.isBlank() || name.length() > 255) {
            throw invalid("ServerlessCacheSnapshotName must be between 1 and 255 characters.");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private void deleteBacking(String engine, String id) {
        if ("memcached".equals(engine)) {
            memcached.deleteServerlessBacking(id);
        } else {
            runtime.deleteServerlessBacking(id);
        }
    }

    private ServerlessCache current(ServerlessCache cache) {
        ServerlessCache snapshot = copy(cache);
        CacheCluster backing = "memcached".equals(cache.getEngine())
                ? memcached.getServerlessBacking(cache.getBackingCacheClusterId(), cache.getAccountId())
                : runtime.getServerlessBacking(cache.getBackingCacheClusterId(), cache.getAccountId());
        snapshot.setEndpoint(backing.getConfigurationEndpoint());
        snapshot.setReaderEndpoint(backing.getConfigurationEndpoint());
        snapshot.setStatus(backing.getCacheClusterStatus().wireName());
        return snapshot;
    }

    private ServerlessCache currentOrStored(ServerlessCache cache) {
        try {
            return current(cache);
        } catch (AwsException e) {
            LOG.warnv("Serverless cache {0} has no backing cluster, listing its stored state: {1}",
                    cache.getServerlessCacheName(), e.getMessage());
            return copy(cache);
        }
    }

    private ServerlessCache requireCache(String name) {
        return caches.get(key(name)).orElseThrow(() -> new AwsException("ServerlessCacheNotFoundFault",
                "Serverless cache " + name + " not found.", 404));
    }

    private static boolean namesSnapshot(String resourceArn) {
        try {
            return AwsArnUtils.parse(resourceArn).resource()
                    .startsWith(ElastiCacheResourceType.SERVERLESS_CACHE_SNAPSHOT.prefix());
        } catch (IllegalArgumentException expected) {
            // Not an ARN: the parse of the caller's choice reports it.
            return false;
        }
    }

    private TagResourceRef parseSnapshotArn(String resourceArn, String region) {
        return ElastiCacheTagResourceArn.parse(resourceArn, region, resolver,
                ElastiCacheResourceType.SERVERLESS_CACHE_SNAPSHOT.stem());
    }

    private ServerlessCacheSnapshot snapshotOf(TagResourceRef ref) {
        ServerlessCacheSnapshot snapshot = requireSnapshot(ref.id());
        if (!ref.resourceArn().equals(snapshot.getArn())) {
            throw new AwsException("ServerlessCacheSnapshotNotFoundFault",
                    "Serverless cache snapshot " + ref.id() + " not found.", 404);
        }
        return snapshot;
    }

    private TagResourceRef parseTagResourceArn(String resourceArn, String region) {
        return ElastiCacheTagResourceArn.parse(resourceArn, region, resolver,
                ElastiCacheResourceType.SERVERLESS_CACHE.stem());
    }

    private static void requireResourceArn(String actualArn, String requestedArn, String id) {
        if (actualArn == null || !actualArn.equals(requestedArn)) {
            throw new AwsException("ServerlessCacheNotFoundFault",
                    "Serverless cache " + id + " not found.", 404);
        }
    }

    private String key(String name) {
        return key(resolver.getRegion(), name);
    }

    static String key(String region, String name) {
        return region + "/" + name;
    }

    private Object lockFor(String name) {
        return locks.computeIfAbsent(resolver.getAccountId() + "/" + key(name), key -> new Object());
    }

    /**
     * The lock of a snapshot's name. A thread that holds a cache's lock takes this after it, never the other way round;
     * cache names cannot contain the colon, so it never clashes with a cache's lock.
     */
    private Object snapshotLock(String snapshotName) {
        return lockFor("snapshot:" + snapshotName);
    }

    private void validateGroup(String group, String engine, String region) {
        if (group == null) {
            return;
        }
        if ("memcached".equals(engine)) {
            throw new AwsException("InvalidParameterCombination", "Memcached does not support user groups.", 400);
        }
        runtime.validateServerlessAssociation(group, engine);
    }

    private static String normalizedName(String name) {
        if (name == null || !name.matches("[a-zA-Z][a-zA-Z0-9-]{0,39}") || name.endsWith("-") || name.contains("--")) {
            throw invalid("ServerlessCacheName must contain 1 to 40 letters, digits and hyphens and begin with a letter.");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private static String normalizedUserGroupId(String userGroupId) {
        return userGroupId == null ? null : userGroupId.toLowerCase(Locale.ROOT);
    }

    private static String normalizedEngine(String engine) {
        if (engine == null || !List.of("valkey", "redis", "memcached").contains(engine.toLowerCase(Locale.ROOT))) {
            throw invalid("Engine must be valkey, redis or memcached.");
        }
        return engine.toLowerCase(Locale.ROOT);
    }

    private static String defaultMajor(String engine) {
        return switch (engine) {
            case "valkey" -> "8";
            case "redis" -> "7";
            default -> "1.6";
        };
    }

    private static void validateMetadata(String description, CacheUsageLimits limits, Integer retention, String time) {
        if (description != null && description.length() > 255) {
            throw invalid("Description cannot exceed 255 characters.");
        }
        if (retention != null && (retention < 0 || retention > 35)) {
            throw invalid("SnapshotRetentionLimit must be between 0 and 35.");
        }
        if (time != null && !time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw invalid("DailySnapshotTime must be HH:mm.");
        }
        if (limits != null) {
            DataStorage storage = limits.dataStorage();
            if (storage != null) {
                if (!"GB".equals(storage.unit())) {
                    throw invalid("DataStorage.Unit must be GB.");
                }
                validateBounds(storage.minimum(), storage.maximum());
            }
            EcpuPerSecond ecpu = limits.ecpuPerSecond();
            if (ecpu != null) {
                validateBounds(ecpu.minimum(), ecpu.maximum());
            }
        }
    }

    private static void validateBounds(Integer minimum, Integer maximum) {
        if (minimum != null && minimum < 0 || maximum != null && maximum < 1
                || minimum != null && maximum != null && minimum > maximum) {
            throw invalid("Usage limits must be nonnegative and minimum cannot exceed maximum.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }

    @Override
    public void clear() {
        for (ServerlessCache cache : caches.scanAllAccounts()) {
            try {
                deleteBacking(cache.getEngine(), cache.getBackingCacheClusterId());
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not release backing cluster {0} of serverless cache {1} on reset",
                        cache.getBackingCacheClusterId(), cache.getServerlessCacheName());
            }
            if (cache.getUserGroupId() != null) {
                runtime.detachServerlessCache(cache.getUserGroupId(),
                        cache.getRegion() + "/" + cache.getServerlessCacheName());
            }
        }
        caches.clear();
        snapshots.clear();
        snapshotArchives.clear();
    }

    private static ServerlessCacheSnapshot copy(ServerlessCacheSnapshot snapshot) {
        ServerlessCacheSnapshot copy = new ServerlessCacheSnapshot();
        copy.setServerlessCacheSnapshotName(snapshot.getServerlessCacheSnapshotName());
        copy.setArn(snapshot.getArn());
        copy.setSnapshotType(snapshot.getSnapshotType());
        copy.setStatus(snapshot.getStatus());
        copy.setKmsKeyId(snapshot.getKmsKeyId());
        copy.setCreateTime(snapshot.getCreateTime());
        copy.setServerlessCacheName(snapshot.getServerlessCacheName());
        copy.setEngine(snapshot.getEngine());
        copy.setMajorEngineVersion(snapshot.getMajorEngineVersion());
        copy.setBytesUsedForCache(snapshot.getBytesUsedForCache());
        copy.setPendingBackingClusterId(snapshot.getPendingBackingClusterId());
        copy.setPendingContainerId(snapshot.getPendingContainerId());
        copy.setTags(snapshot.getTags());
        return copy;
    }

    private static ServerlessCache copy(ServerlessCache cache) {
        ServerlessCache copy = new ServerlessCache();
        copy.setServerlessCacheName(cache.getServerlessCacheName());
        copy.setEngine(cache.getEngine());
        copy.setMajorEngineVersion(cache.getMajorEngineVersion());
        copy.setFullEngineVersion(cache.getFullEngineVersion());
        copy.setDescription(cache.getDescription());
        copy.setStatus(cache.getStatus());
        copy.setArn(cache.getArn());
        copy.setCreateTime(cache.getCreateTime());
        copy.setEndpoint(cache.getEndpoint());
        copy.setReaderEndpoint(cache.getReaderEndpoint());
        copy.setRegion(cache.getRegion());
        copy.setAccountId(cache.getAccountId());
        copy.setBackingCacheClusterId(cache.getBackingCacheClusterId());
        copy.setUserGroupId(cache.getUserGroupId());
        copy.setKmsKeyId(cache.getKmsKeyId());
        copy.setSnapshotRetentionLimit(cache.getSnapshotRetentionLimit());
        copy.setDailySnapshotTime(cache.getDailySnapshotTime());
        copy.setCacheUsageLimits(cache.getCacheUsageLimits());
        copy.setSubnetIds(cache.getSubnetIds());
        copy.setSecurityGroupIds(cache.getSecurityGroupIds());
        copy.setTags(cache.getTags());
        return copy;
    }

}
