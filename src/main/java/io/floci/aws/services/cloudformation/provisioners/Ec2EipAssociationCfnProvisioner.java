package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::EIPAssociation}. Every property is create-only, and associating an address again ends
 * the association it had, so a replacement takes the address over at once and a rollback associates it anew.
 */
@ApplicationScoped
public class Ec2EipAssociationCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::EIPAssociation";
    private static final String SNAPSHOT_ATTR = "__FlociEc2EipAssociationUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    public Ec2EipAssociationCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean replaces = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (replaces && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        String region = ctx.region();
        String allocationId = allocationId(props, ctx);
        Address prior = replaces ? associated(ctx.priorPhysicalId(), region) : null;
        String before = prior == null ? null : MAPPER.createObjectNode().put("region", region)
                .put("allocationId", prior.getAllocationId()).put("instanceId", prior.getInstanceId())
                .put("networkInterfaceId", prior.getInstanceId() == null ? prior.getNetworkInterfaceId() : null)
                .put("privateIpAddress", prior.getPrivateIpAddress()).toString();
        publish(r, ec2.associateAddress(region, allocationId, ctx.resolveOptional(props, "InstanceId"),
                ctx.resolveOptional(props, "NetworkInterfaceId"), ctx.resolveOptional(props, "PrivateIpAddress")));
        if (before != null && associated(ctx.priorPhysicalId(), region) == null) {
            r.getAttributes().put(SNAPSHOT_ATTR, before);
        }
    }

    /** The allocation the template names, by its id or by the public address in {@code EIP}. */
    private String allocationId(JsonNode props, ProvisionContext ctx) {
        String allocationId = ctx.resolveOptional(props, "AllocationId");
        String publicIp = ctx.resolveOptional(props, "EIP");
        if (allocationId != null) {
            return allocationId;
        }
        if (publicIp == null) {
            throw new AwsException("ValidationError", TYPE + " requires AllocationId.", 400);
        }
        // An address that is associated can report another public address than the one it was allocated with.
        return ec2.describeAddresses(ctx.region(), List.of(), Map.of()).stream()
                .filter(address -> publicIp.equals(address.getPublicIp())
                        || publicIp.equals(address.getAllocatedPublicIp()))
                .map(Address::getAllocationId).findFirst()
                .orElseThrow(() -> new AwsException("InvalidAddress.NotFound",
                        "Address '" + publicIp + "' not found.", 400));
    }

    private Address associated(String associationId, String region) {
        return ec2.describeAddresses(region, List.of(), Map.of("association-id", List.of(associationId))).stream()
                .findFirst().orElse(null);
    }

    private static void publish(StackResource r, Address address) {
        r.setPhysicalId(address.getAssociationId());
        r.getAttributes().put("Id", address.getAssociationId());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2.disassociateAddress(region, physicalId);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        JsonNode before = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (before != null) {
            publish(resource, ec2.associateAddress(CfnRollback.snapshotText(before, "region"),
                    CfnRollback.snapshotText(before, "allocationId"), CfnRollback.snapshotText(before, "instanceId"),
                    CfnRollback.snapshotText(before, "networkInterfaceId"),
                    CfnRollback.snapshotText(before, "privateIpAddress")));
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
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
