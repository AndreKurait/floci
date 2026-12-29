package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheKeyAccess;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** ElastiCache's manual snapshots of a replication group, of which only the tags change without a new one. */
@ApplicationScoped
public class ElastiCacheSnapshotCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::ElastiCache::Snapshot";

    private final ElastiCacheService elastiCache;
    private final ElastiCacheKeyAccess keyAccess;
    private final CfnOperationCaller operationCaller;

    @Inject
    public ElastiCacheSnapshotCfnProvisioner(ElastiCacheService elastiCache, ElastiCacheKeyAccess keyAccess,
                                             CfnOperationCaller operationCaller) {
        this.elastiCache = elastiCache;
        this.keyAccess = keyAccess;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String name = named(values, "SnapshotName", ElastiCacheResourceType.SNAPSHOT, ctx);
        if (creates) {
            keyAccess.require("CreateSnapshot", operationCaller.caller(ctx.region()), text(values, "KmsKeyId"),
                    ElastiCacheResourceType.SNAPSHOT, name, ctx.region());
            create(TYPE, name, "SnapshotAlreadyExistsFault", () -> r.setPhysicalId(elastiCache.createSnapshot(name,
                    named(values, "ReplicationGroupId", ElastiCacheResourceType.REPLICATION_GROUP, ctx),
                    named(values, "CacheClusterId", ElastiCacheResourceType.CLUSTER, ctx), tags).getArn()));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> { });
        }
        ElastiCacheSnapshot snapshot = elastiCache.getSnapshot(name);
        r.getAttributes().put("Arn", snapshot.getArn());
        r.getAttributes().put("SnapshotStatus", snapshot.getSnapshotStatus());
        r.getAttributes().put("SnapshotSource", snapshot.getSnapshotSource());
        r.getAttributes().put("CacheNodeType", Objects.toString(snapshot.getCacheNodeType(), ""));
        r.getAttributes().put("Engine", Objects.toString(snapshot.getEngine(), ""));
        r.getAttributes().put("EngineVersion", Objects.toString(snapshot.getEngineVersion(), ""));
        r.getAttributes().put("ReplicationGroupDescription",
                Objects.toString(snapshot.getReplicationGroupDescription(), ""));
        settle(r, tags, digest);
    }

    private String named(JsonNode values, String property, ElastiCacheResourceType type, ProvisionContext ctx) {
        return StoredNames.elastiCache(elastiCache, type, text(values, property), ctx.engine());
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return null;
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        // The tags are all that an update changes.
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return elastiCache.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        elastiCache.addTagsToResource(arn, tags, region);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        elastiCache.removeTagsFromResource(arn, keys, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String resource = AwsArnUtils.parse(physicalId).resource();
        CfnDeletes.safeDelete(resourceType, physicalId,
                () -> elastiCache.deleteSnapshot(resource.substring(resource.indexOf(':') + 1)),
                "SnapshotNotFoundFault");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
