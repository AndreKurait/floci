package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2PlacementGroupService;
import io.floci.aws.services.ec2.model.Ec2PlacementGroup;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;

import java.util.Set;
import java.util.function.UnaryOperator;

/** Provisions {@code AWS::EC2::PlacementGroup}, which every change replaces, {@code Tags} included. */
@ApplicationScoped
public class Ec2PlacementGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::PlacementGroup";
    private static final int NAME_MAX = 255;

    private final Ec2PlacementGroupService groups;

    public Ec2PlacementGroupCfnProvisioner(Ec2PlacementGroupService groups) {
        this.groups = groups;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        ProvisionContext.NamedChange name = ctx.changes(TYPE, props, ctx.resolveOptional(props, "GroupName"),
                r.getLogicalId(), NAME_MAX, false, UnaryOperator.identity(), stub);
        if (ctx.isUpdate() && !stub && !name.replaces()) {
            return;
        }
        // CreatePlacementGroup wants both spelled out; the type requires neither.
        String strategy = ctx.resolveOrDefault(props, "Strategy", "cluster");
        String spreadLevel = ctx.resolveOrDefault(props, "SpreadLevel", "spread".equals(strategy) ? "rack" : null);
        Ec2PlacementGroup made = groups.create(ctx.region(), name.name(), strategy,
                ctx.resolveOptionalInt(props, "PartitionCount"), spreadLevel, ctx.resolveTags(props, "Tags"), false);
        r.setPhysicalId(made.groupName());
        r.getAttributes().put("GroupName", made.groupName());
        r.getAttributes().put("GroupId", made.groupId());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("placement group", physicalId, () -> groups.delete(region, physicalId, false),
                "InvalidPlacementGroup.Unknown");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
