package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Host;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::EC2::Host}, a Dedicated Host whose physical ID is its ID. */
@ApplicationScoped
public class Ec2HostCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::EC2::Host";

    private final Ec2Service ec2;

    @Inject
    public Ec2HostCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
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
        // What an update leaves is not written again: it may have been changed outside the stack since.
        JsonNode written = creates ? values : ctx.written(TYPE, props, values);
        String placement = text(written, "AutoPlacement");
        String recovery = text(written, "HostRecovery");
        String maintenance = text(written, "HostMaintenance");
        if (creates) {
            List<Tag> newTags = Ec2Tags.validatedTags(tags);
            r.setPhysicalId(ec2.allocateHosts(ctx.region(), text(values, "AvailabilityZone"),
                    text(values, "InstanceType"), text(values, "InstanceFamily"), 1, placement, recovery,
                    maintenance, text(values, "OutpostArn"), text(values, "AssetId")).getFirst().getHostId());
            if (!newTags.isEmpty()) {
                ec2.createTags(ctx.region(), List.of(r.getPhysicalId()), newTags);
            }
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> ec2.modifyHost(ctx.region(), r.getPhysicalId(), placement,
                    recovery, maintenance, null, null));
        }
        r.getAttributes().put("HostId", r.getPhysicalId());
        settle(r, tags, digest);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        Host host = ec2.describeHosts(region, List.of(physicalId), Map.of()).getFirst();
        return MAPPER.createObjectNode().put("placement", host.getAutoPlacement())
                .put("recovery", host.getHostRecovery()).put("maintenance", host.getHostMaintenance());
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        ec2.modifyHost(region, physicalId, text(held, "placement"), text(held, "recovery"),
                text(held, "maintenance"), null, null);
    }

    @Override
    Map<String, String> heldTags(String id, String region) {
        return Ec2Tags.current(ec2, region, id);
    }

    @Override
    void tag(String id, Map<String, String> tags, String region) {
        ec2.createTags(region, List.of(id), Ec2Tags.validatedTags(tags));
    }

    @Override
    void untag(String id, List<String> keys, String region) {
        ec2.deleteTags(region, List.of(id), keys.stream().map(key -> new Tag(key, null)).toList());
    }

    /** A host that carries instances is not released, and the delete fails. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> ec2.releaseHost(region, physicalId),
                "InvalidHostID.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
