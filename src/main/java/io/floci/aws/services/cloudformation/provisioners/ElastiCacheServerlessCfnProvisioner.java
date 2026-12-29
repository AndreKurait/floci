package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheServerlessService;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.ServerlessCache;
import io.floci.aws.services.elasticache.model.ServerlessCache.CacheUsageLimits;
import io.floci.aws.services.elasticache.model.ServerlessCache.DataStorage;
import io.floci.aws.services.elasticache.model.ServerlessCache.EcpuPerSecond;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/** Provisions AWS::ElastiCache::ServerlessCache. Injects only ElastiCacheServerlessService. */
@ApplicationScoped
public class ElastiCacheServerlessCfnProvisioner implements CfnResourceProvisioner {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SERVERLESS_CACHE = "AWS::ElastiCache::ServerlessCache";
    static final String CREATE_ONLY_ATTR = "__FlociCreateOnly";
    /** The final snapshot name each cache the resource owns or displaced is deleted with, by physical id. */
    private static final String FINAL_SNAPSHOTS_ATTR = "__FlociServerlessCacheFinalSnapshots";
    private static final String CREATE_SNAPSHOT = "elasticache:CreateServerlessCacheSnapshot";
    private static final int SNAPSHOT_NAME_MAX_LENGTH = 255;

    private final ElastiCacheServerlessService serverlessService;
    private final ElastiCacheKeyAccess keyAccess;
    private final CfnOperationCaller operationCaller;

    @Inject
    public ElastiCacheServerlessCfnProvisioner(ElastiCacheServerlessService serverlessService,
                                               ElastiCacheKeyAccess keyAccess, CfnOperationCaller operationCaller) {
        this.serverlessService = serverlessService;
        this.keyAccess = keyAccess;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(SERVERLESS_CACHE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "ServerlessCacheName");
        String engine = ctx.resolveOptional(props, "Engine");
        if (name == null || name.isBlank() || engine == null || engine.isBlank()) {
            throw new AwsException("ValidationException", "ServerlessCacheName and Engine are required", 400);
        }
        // The service stores the name in lowercase, so the prior physical id only matches in that form.
        name = name.toLowerCase(Locale.ROOT);
        String finalSnapshotName = requestedFinalSnapshot(props, ctx);
        ServerlessCache cache;
        if (ctx.reusesPriorEntity(name)) {
            cache = modify(r, name, props, ctx);
        } else {
            requireDisplacedSnapshot(r, ctx);
            cache = create(name, engine, props, ctx);
        }
        recordFinalSnapshot(r, cache.getServerlessCacheName(), finalSnapshotName);

        r.setPhysicalId(cache.getServerlessCacheName());
        r.getAttributes().put("ARN", cache.getArn());
        r.getAttributes().put("Status", cache.getStatus());
        if (cache.getFullEngineVersion() != null) {
            r.getAttributes().put("FullEngineVersion", cache.getFullEngineVersion());
        }
        if (cache.getCreateTime() != null) {
            r.getAttributes().put("CreateTime", cache.getCreateTime().toString());
        }
        putEndpoint(r, "Endpoint", cache.getEndpoint());
        putEndpoint(r, "ReaderEndpoint", cache.getReaderEndpoint());
        r.getAttributes().put(CREATE_ONLY_ATTR, createOnlyRecord(props, ctx).toString());
    }

    private ServerlessCache create(String name, String engine, JsonNode props, ProvisionContext ctx) {
        String key = ctx.resolveOptional(props, "KmsKeyId");
        keyAccess.require("CreateServerlessCache", operationCaller.caller(ctx.region()), key,
                ElastiCacheResourceType.SERVERLESS_CACHE, name, ctx.region());
        List<String> subnetIds = ctx.resolveStringList(props, "SubnetIds");
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        List<String> snapshotArns = ctx.resolveStringList(props, "SnapshotArnsToRestore");
        return serverlessService.createServerlessCache(new ElastiCacheServerlessService.CreateServerlessCacheRequest(
                name,
                engine,
                ctx.resolveOptional(props, "MajorEngineVersion"),
                ctx.resolveOptional(props, "Description"),
                subnetIds.isEmpty() ? null : subnetIds,
                securityGroupIds.isEmpty() ? null : securityGroupIds,
                ctx.resolveOptional(props, "UserGroupId"),
                key,
                usageLimits(props, ctx),
                optionalInt(ctx.resolveOptional(props, "SnapshotRetentionLimit")),
                ctx.resolveOptional(props, "DailySnapshotTime"),
                snapshotArns.isEmpty() ? null : snapshotArns,
                ctx.resolveTags(props, "Tags")));
    }

    private ServerlessCache modify(StackResource r, String name, JsonNode props, ProvisionContext ctx) {
        ServerlessCache existing = serverlessService.getServerlessCache(name);
        if (createOnlyPropertiesChanged(r, props, ctx)) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        r.getAttributes().remove(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR);
        if (ctx.changesTagsAlone(r)) {
            MovedTags.move(r, props, ctx, name, this::tagCalls);
            return serverlessService.getServerlessCache(name);
        }
        snapshotBeforeUpdate(r, existing);
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        boolean hadSecurityGroups = existing.getSecurityGroupIds() != null && !existing.getSecurityGroupIds().isEmpty();
        // What the update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = ctx.written(SERVERLESS_CACHE, props);
        // A null list means leave unchanged, so clearing the groups needs an explicit empty one.
        List<String> desiredSecurityGroups = ctx.leaves(SERVERLESS_CACHE, props, "SecurityGroupIds") ? null
                : !securityGroupIds.isEmpty() ? securityGroupIds : hadSecurityGroups ? List.of() : null;
        String description = ctx.leaves(SERVERLESS_CACHE, props, "Description") ? existing.getDescription()
                : ctx.resolveOptional(props, "Description");
        String userGroupId = ctx.resolveOptional(written, "UserGroupId");
        boolean removeUserGroup = userGroupId == null && existing.getUserGroupId() != null
                && !ctx.leaves(SERVERLESS_CACHE, props, "UserGroupId");
        // The request resets what it does not give, so these three keep what the cache has by being given again.
        CacheUsageLimits limits = ctx.leaves(SERVERLESS_CACHE, props, "CacheUsageLimits")
                ? existing.getCacheUsageLimits() : usageLimits(props, ctx);
        Integer retention = ctx.leaves(SERVERLESS_CACHE, props, "SnapshotRetentionLimit")
                ? existing.getSnapshotRetentionLimit()
                : optionalInt(ctx.resolveOptional(props, "SnapshotRetentionLimit"));
        String snapshotTime = ctx.leaves(SERVERLESS_CACHE, props, "DailySnapshotTime")
                ? existing.getDailySnapshotTime() : ctx.resolveOptional(props, "DailySnapshotTime");
        try {
            serverlessService.modifyServerlessCache(new ElastiCacheServerlessService.ModifyServerlessCacheRequest(
                    name,
                    // A removed Description goes back to the empty one a new cache gets.
                    description == null ? "" : description,
                    ctx.resolveOptional(written, "Engine"),
                    ctx.resolveOptional(written, "MajorEngineVersion"),
                    desiredSecurityGroups,
                    userGroupId,
                    removeUserGroup ? Boolean.TRUE : null,
                    limits,
                    retention,
                    snapshotTime,
                    true));
            MovedTags.move(r, props, ctx, name, this::tagCalls);
            return serverlessService.getServerlessCache(name);
        } catch (RuntimeException failure) {
            // The stack skips rollbackUpdate for the resource whose own update failed, unless that is left to it, and
            // the tag step runs after the settings were saved, so the settings are put back here.
            if (!ctx.mayUndo(r)) {
                throw failure;
            }
            try {
                restoreSnapshot(r);
            } catch (RuntimeException restoreFailure) {
                CfnRollback.leaveUndo(r, failure, restoreFailure);
            }
            throw failure;
        }
    }

    private MovedTags.Calls tagCalls(String name, String region) {
        Supplier<Map<String, String>> held = () -> serverlessService.getServerlessCache(name).getTags();
        return new MovedTags.Calls(held,
                keys -> serverlessService.replaceTags(name, TagCommits.without(held.get(), keys)),
                tags -> serverlessService.replaceTags(name, TagCommits.with(held.get(), tags)));
    }

    /** Keeps what an in-place update changes beside the tags, so a failed stack update can put it back. */
    private static void snapshotBeforeUpdate(StackResource r, ServerlessCache existing) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", existing.getServerlessCacheName());
        snapshot.put("description", existing.getDescription() == null ? "" : existing.getDescription());
        snapshot.set("securityGroupIds", MAPPER.valueToTree(
                existing.getSecurityGroupIds() == null ? List.of() : existing.getSecurityGroupIds()));
        if (existing.getUserGroupId() != null) {
            snapshot.put("userGroupId", existing.getUserGroupId());
        }
        if (existing.getCacheUsageLimits() != null) {
            snapshot.set("cacheUsageLimits", MAPPER.valueToTree(existing.getCacheUsageLimits()));
        }
        snapshot.put("snapshotRetentionLimit",
                existing.getSnapshotRetentionLimit() == null ? 0 : existing.getSnapshotRetentionLimit());
        String finalSnapshotName = recordedFinalSnapshot(r, existing.getServerlessCacheName());
        if (finalSnapshotName != null) {
            snapshot.put("finalSnapshotName", finalSnapshotName);
        }
        if (existing.getDailySnapshotTime() != null) {
            snapshot.put("dailySnapshotTime", existing.getDailySnapshotTime());
        }
        r.getAttributes().put(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private void restoreSnapshot(StackResource r) {
        String raw = r.getAttributes().get(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the serverless cache update snapshot for "
                    + r.getLogicalId(), e);
        }
        String name = JsonNodes.asText(snapshot.path("name"));
        List<String> securityGroupIds = new ArrayList<>();
        snapshot.path("securityGroupIds").forEach(id -> securityGroupIds.add(JsonNodes.asText(id)));
        String userGroupId = snapshot.hasNonNull("userGroupId") ? JsonNodes.asText(snapshot.get("userGroupId")) : null;
        CacheUsageLimits limits = snapshot.hasNonNull("cacheUsageLimits")
                ? MAPPER.convertValue(snapshot.get("cacheUsageLimits"), CacheUsageLimits.class) : null;
        serverlessService.modifyServerlessCache(new ElastiCacheServerlessService.ModifyServerlessCacheRequest(
                name,
                JsonNodes.asText(snapshot.path("description"), ""),
                null,
                null,
                securityGroupIds,
                userGroupId,
                userGroupId == null ? Boolean.TRUE : null,
                limits,
                JsonNodes.asInt(snapshot.path("snapshotRetentionLimit"), 0),
                snapshot.hasNonNull("dailySnapshotTime") ? JsonNodes.asText(snapshot.get("dailySnapshotTime")) : null,
                true));
        recordFinalSnapshot(r, name,
                snapshot.hasNonNull("finalSnapshotName") ? JsonNodes.asText(snapshot.get("finalSnapshotName")) : null);
        r.getAttributes().remove(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR);
    }

    /** The final snapshot name the template gives, lowercased as the service stores it, or null for none. */
    private static String requestedFinalSnapshot(JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "FinalSnapshotName");
        if (name == null || name.isBlank()) {
            return null;
        }
        if (name.length() > SNAPSHOT_NAME_MAX_LENGTH) {
            throw new AwsException("ValidationException",
                    "FinalSnapshotName must be at most " + SNAPSHOT_NAME_MAX_LENGTH + " characters", 400);
        }
        return name.toLowerCase(Locale.ROOT);
    }

    private static String recordedFinalSnapshot(StackResource r, String physicalId) {
        return physicalId == null ? null : JsonNodes.asText(finalSnapshots(r).path(physicalId), null);
    }

    private static void recordFinalSnapshot(StackResource r, String physicalId, String name) {
        ObjectNode names = finalSnapshots(r);
        if (name == null) {
            names.remove(physicalId);
        } else {
            names.put(physicalId, name);
        }
        if (names.isEmpty()) {
            r.getAttributes().remove(FINAL_SNAPSHOTS_ATTR);
        } else {
            r.getAttributes().put(FINAL_SNAPSHOTS_ATTR, names.toString());
        }
    }

    /** An unreadable record fails the delete that needs it, so a cache is never deleted without its snapshot. */
    private static ObjectNode finalSnapshots(StackResource r) {
        String raw = r.getAttributes().get(FINAL_SNAPSHOTS_ATTR);
        if (raw == null || raw.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(raw) instanceof ObjectNode names ? names : MAPPER.createObjectNode();
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the final snapshot names of " + r.getLogicalId(), e);
        }
    }

    private static ObjectNode snapshotRequest(String cacheName, String snapshotName) {
        return MAPPER.createObjectNode().put("ServerlessCacheName", cacheName)
                .put("ServerlessCacheSnapshotName", snapshotName);
    }

    /**
     * Asks, before an update makes the new cache, for the final snapshot the cleanup after it takes of the one it
     * replaces: a role that may not should fail the update before anything is made, not in the cleanup.
     */
    private void requireDisplacedSnapshot(StackResource r, ProvisionContext ctx) {
        if (!ctx.isUpdate() || "Retain".equals(ctx.updateReplacePolicy())) {
            return;
        }
        String finalSnapshotName = recordedFinalSnapshot(r, ctx.priorPhysicalId());
        if (finalSnapshotName != null) {
            ctx.requireUpdateCall(r, CREATE_SNAPSHOT, snapshotRequest(ctx.priorPhysicalId(), finalSnapshotName));
        }
    }

    private CacheUsageLimits usageLimits(JsonNode props, ProvisionContext ctx) {
        if (!props.hasNonNull("CacheUsageLimits")) {
            return null;
        }
        JsonNode limits = ctx.engine().resolveNode(props.get("CacheUsageLimits"));
        JsonNode storage = limits.path("DataStorage");
        JsonNode ecpu = limits.path("ECPUPerSecond");
        DataStorage dataStorage = storage.isObject()
                ? new DataStorage(intOrNull(storage, "Minimum"), intOrNull(storage, "Maximum"),
                        storage.hasNonNull("Unit") ? JsonNodes.asText(storage.get("Unit")) : null)
                : null;
        EcpuPerSecond ecpuPerSecond = ecpu.isObject()
                ? new EcpuPerSecond(intOrNull(ecpu, "Minimum"), intOrNull(ecpu, "Maximum"))
                : null;
        return new CacheUsageLimits(dataStorage, ecpuPerSecond);
    }

    private static Integer intOrNull(JsonNode node, String field) {
        return node.hasNonNull(field) ? Integer.valueOf(JsonNodes.asInt(node.get(field), 0)) : null;
    }

    private static Integer optionalInt(String raw) {
        return raw == null || raw.isBlank() ? null : Integer.valueOf(raw);
    }

    private void putEndpoint(StackResource r, String prefix, Endpoint endpoint) {
        if (endpoint == null) {
            return;
        }
        r.getAttributes().put(prefix + ".Address", endpoint.address());
        r.getAttributes().put(prefix + ".Port", String.valueOf(endpoint.port()));
    }

    private static ObjectNode createOnlyRecord(JsonNode props, ProvisionContext ctx) {
        ObjectNode record = MAPPER.createObjectNode();
        if (props == null) {
            return record;
        }
        String kms = ctx.resolveOptional(props, "KmsKeyId");
        if (kms != null && !kms.isBlank()) {
            record.put("KmsKeyId", kms.trim());
        }
        String connectionType = ctx.resolveOptional(props, "ConnectionType");
        if (connectionType != null && !connectionType.isBlank()) {
            record.put("ConnectionType", connectionType.trim());
        }
        String networkType = ctx.resolveOptional(props, "NetworkType");
        if (networkType != null && !networkType.isBlank()) {
            record.put("NetworkType", networkType.trim());
        }
        List<String> subnets = ctx.resolveStringList(props, "SubnetIds");
        if (!subnets.isEmpty()) {
            ArrayNode arr = record.putArray("SubnetIds");
            subnets.stream().sorted().forEach(arr::add);
        }
        List<String> snapshots = ctx.resolveStringList(props, "SnapshotArnsToRestore");
        if (!snapshots.isEmpty()) {
            ArrayNode arr = record.putArray("SnapshotArnsToRestore");
            snapshots.forEach(arr::add);
        }
        return record;
    }

    private static boolean createOnlyPropertiesChanged(StackResource r, JsonNode props, ProvisionContext ctx) {
        String recorded = r.getAttributes().getOrDefault(CREATE_ONLY_ATTR, "{}");
        return !recorded.equals(createOnlyRecord(props, ctx).toString());
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /** An in-place update records no replacement, so clearUpdate never runs: the snapshot goes here. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (resourceType, physicalId, region) -> {
            deleteCache(physicalId, recordedFinalSnapshot(resource, physicalId));
            recordFinalSnapshot(resource, physicalId, null);
        });
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        boolean retagged = MovedTags.restore(resource, this::tagCalls);
        if (resource.getAttributes().get(CfnRollback.SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR) == null) {
            return retagged;
        }
        restoreSnapshot(resource);
        return true;
    }

    /**
     * Deletes the cache of the stack. A {@code FinalSnapshotName} has the service take that snapshot first, and one that
     * cannot be taken fails the delete and keeps the cache. The id-only form below, which undoes a create or a
     * replacement, takes none.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String physicalId = resource.getPhysicalId();
        if (physicalId == null) {
            return;
        }
        deleteCache(physicalId, recordedFinalSnapshot(resource, physicalId));
    }

    @Override
    public Map<String, JsonNode> deleteRequests(StackResource resource, String region) {
        String finalSnapshotName = recordedFinalSnapshot(resource, resource.getPhysicalId());
        return finalSnapshotName == null ? Map.of()
                : Map.of(CREATE_SNAPSHOT, snapshotRequest(resource.getPhysicalId(), finalSnapshotName));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null) {
            return;
        }
        deleteCache(physicalId, null);
    }

    private void deleteCache(String physicalId, String finalSnapshotName) {
        CfnDeletes.safeDelete("ElastiCache serverless cache", physicalId,
                () -> serverlessService.deleteServerlessCache(physicalId, finalSnapshotName),
                "ServerlessCacheNotFoundFault");
    }
}
