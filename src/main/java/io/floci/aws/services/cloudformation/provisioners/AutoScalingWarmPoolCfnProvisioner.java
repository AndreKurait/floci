package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.model.WarmPoolConfiguration;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/** Provisions {@code AWS::AutoScaling::WarmPool}, whose {@code Ref} is the name of its group. */
@ApplicationScoped
public class AutoScalingWarmPoolCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::AutoScaling::WarmPool";
    private static final String SNAPSHOT_ATTR = "__FlociAutoScalingWarmPoolUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AutoScalingService autoScaling;

    @Inject
    public AutoScalingWarmPoolCfnProvisioner(AutoScalingService autoScaling) {
        this.autoScaling = autoScaling;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return true;
    }

    /** {@code PutWarmPool} replaces the whole pool, so a setting the template drops goes back to its default. */
    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String group = ctx.resolveOptional(props, "AutoScalingGroupName");
        Integer prepared = ctx.resolveOptionalInt(props, "MaxGroupPreparedCapacity");
        Integer minimum = ctx.resolveOptionalInt(props, "MinSize");
        String state = ctx.resolveOptional(props, "PoolState");
        JsonNode reuse = ctx.engine().resolveNodeOmittingNoValue(props.path("InstanceReusePolicy"));
        String region = ctx.region();
        WarmPoolConfiguration held = autoScaling.describeWarmPool(region, group);
        if (!update && held != null) {
            throw CfnExceptions.alreadyExists(TYPE, group);
        }
        if (held != null) {
            r.getAttributes().put(SNAPSHOT_ATTR, MAPPER.createObjectNode().put("region", region)
                    .put("prepared", held.getMaxGroupPreparedCapacity()).put("minimum", held.getMinSize())
                    .put("state", held.getPoolState()).put("reuse", held.isReuseOnScaleIn()).toString());
        }
        autoScaling.putWarmPool(region, group, prepared, minimum, state,
                JsonNodes.asBoolean(reuse.path("ReuseOnScaleIn"), false));
        r.setPhysicalId(group);
        SettledValues.record(r, digest);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("warm pool", physicalId, () -> autoScaling.deleteWarmPool(region, physicalId, true),
                "ValidationError");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode before = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (before != null) {
            autoScaling.putWarmPool(CfnRollback.snapshotText(before, "region"), resource.getPhysicalId(),
                    JsonNodes.asInt(before.path("prepared"), -1),
                    JsonNodes.asInt(before.path("minimum"), 0), CfnRollback.snapshotText(before, "state"),
                    JsonNodes.asBoolean(before.path("reuse"), false));
            resource.getAttributes().remove(SNAPSHOT_ATTR);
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
