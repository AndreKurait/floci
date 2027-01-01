package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elasticache.ElastiCacheResourceType;
import io.floci.aws.services.elasticache.ElastiCacheService;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ElastiCache::ParameterGroup}, which always has a generated name. A parameter an update drops
 * goes back to the family's default; one set outside the stack stays.
 */
@ApplicationScoped
public class ElastiCacheParameterGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::ElastiCache::ParameterGroup";
    private static final String SNAPSHOT_ATTR = "__FlociElastiCacheParameterGroupUpdateSnapshot";
    private static final String TAG_KEYS_ATTR = "__FlociElastiCacheParameterGroupTagKeys";
    private static final int NAME_MAX = 255;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final ElastiCacheService elastiCache;

    @Inject
    public ElastiCacheParameterGroupCfnProvisioner(ElastiCacheService elastiCache) {
        this.elastiCache = elastiCache;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        // A stack name may hold two hyphens in a row, a parameter group's name may not.
        ProvisionContext.NamedChange name = ctx.changes(TYPE, props, null, r.getLogicalId(), NAME_MAX, true,
                generated -> generated.replaceAll("-{2,}", "-"), stub);
        boolean update = ctx.isUpdate() && !stub && !name.replaces();
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String family = ctx.resolveOptional(props, "CacheParameterGroupFamily");
        String description = ctx.resolveOptional(props, "Description");
        if (family == null || family.isBlank() || description == null || description.isBlank()) {
            throw new AwsException("ValidationException",
                    "CacheParameterGroupFamily and Description are required", 400);
        }
        // A stack that has another value already is asked for a map of strings once the value changes.
        if (!ctx.takesFormerValues()
                && (!ctx.isUpdate() || ctx.changes(TYPE, props).written().contains("Properties"))) {
            ctx.resolveStringMap(props, "Properties", TYPE);
        }
        Map<String, String> parameters = parameters(props, ctx.engine());
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (update) {
            update(r, props, description, parameters, tags, ctx);
        } else {
            elastiCache.createCacheParameterGroup(name.name(), family, description, tags);
            r.setPhysicalId(name.name());
            r.getAttributes().put("CacheParameterGroupName", name.name());
            elastiCache.modifyCacheParameterGroup(name.name(), parameters);
            Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        }
        SettledValues.record(r, digest);
    }

    private static Map<String, String> parameters(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, String> parameters = new LinkedHashMap<>();
        JsonNode declared = props == null ? null : engine.resolveNodeOmittingNoValue(props.get("Properties"));
        if (declared != null) {
            declared.properties().forEach(entry -> parameters.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return parameters;
    }

    private void update(StackResource r, JsonNode props, String wantedDescription, Map<String, String> wanted,
                        Map<String, String> tags, ProvisionContext ctx) {
        String region = ctx.region();
        String name = ctx.priorPhysicalId();
        String arn = AwsArnUtils.Arn.of("elasticache", region, ctx.accountId(),
                ElastiCacheResourceType.PARAMETER_GROUP.resource(name)).toString();
        CacheParameterGroup held = elastiCache.requireParameterGroup(name);
        // A parameter may have been changed outside the stack since, which takes a right this update was not asked for.
        boolean leavesParameters = ctx.leaves(TYPE, props, "Properties");
        Map<String, String> parameters = leavesParameters ? Map.of() : wanted;
        boolean leavesDescription = ctx.leaves(TYPE, props, "Description");
        String description = leavesDescription ? null : wantedDescription;
        Set<String> dropped = new HashSet<>();
        if (!leavesParameters) {
            dropped.addAll(parameters(ctx.priorProperties(), ctx.priorEngine()).keySet());
            dropped.removeAll(parameters.keySet());
        }
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        boolean leavesTags = ctx.leavesTags(r);

        ObjectNode snapshot = MAPPER.createObjectNode().put("arn", arn).put("region", region);
        if (!leavesDescription) {
            snapshot.put("description", held.getDescription());
        }
        ObjectNode before = snapshot.putObject("parameters");
        parameters.keySet().forEach(key -> before.put(key, held.getParameters().get(key)));
        dropped.forEach(key -> before.put(key, held.getParameters().get(key)));
        if (!leavesTags) {
            CfnRollback.putTagSnapshot(snapshot, Ec2Tags.touched(owned, tags), held.getTags());
            owned.forEach(snapshot.putArray("ownedTagKeys")::add);
        }
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> undo(r), () -> {
            elastiCache.updateCacheParameterGroup(name, description, parameters, dropped);
            if (!leavesTags) {
                retag(name, arn, region, MovedTags.dropped(owned, tags), ctx.givenTags(r, tags));
                Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
            }
        });
    }

    private void undo(StackResource r) {
        JsonNode before = CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR);
        if (before == null) {
            return;
        }
        Map<String, String> parameters = new LinkedHashMap<>();
        Set<String> unset = new HashSet<>();
        before.path("parameters").properties().forEach(entry -> {
            if (entry.getValue().isNull()) {
                unset.add(entry.getKey());
            } else {
                parameters.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
            }
        });
        elastiCache.updateCacheParameterGroup(r.getPhysicalId(), CfnRollback.snapshotText(before, "description"),
                parameters, unset);
        if (before.has("ownedTagKeys")) {
            retag(r.getPhysicalId(), CfnRollback.snapshotText(before, "arn"),
                    CfnRollback.snapshotText(before, "region"), CfnRollback.snapshotTagKeys(before),
                    CfnRollback.snapshotTags(before));
            r.getAttributes().put(TAG_KEYS_ATTR, before.path("ownedTagKeys").toString());
        }
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void retag(String name, String arn, String region, Collection<String> managed, Map<String, String> tags) {
        CfnRollback.reconcileTags(elastiCache.requireParameterGroup(name).getTags(), managed, tags,
                (List<String> keys) -> elastiCache.removeTagsFromResource(arn, keys, region),
                changed -> elastiCache.addTagsToResource(arn, changed, region));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("cache parameter group", physicalId,
                () -> elastiCache.deleteCacheParameterGroup(physicalId), "CacheParameterGroupNotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            undo(resource);
        }
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
