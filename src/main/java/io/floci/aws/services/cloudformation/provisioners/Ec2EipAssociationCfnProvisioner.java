package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Address;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::EIPAssociation}. Every property is create-only, and associating an address again ends
 * the association it had, so a replacement moves the address at once and a rollback associates it anew.
 */
@ApplicationScoped
public class Ec2EipAssociationCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::EC2::EIPAssociation";
    private static final String SNAPSHOT = "__FlociEipAssociationUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Ec2Service ec2;

    @Inject
    public Ec2EipAssociationCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        boolean exists = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (exists && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        String region = ctx.region();
        Address former = exists ? associatedAs(region, ctx.priorPhysicalId()) : null;
        // An instance is named by its ID alone: AssociateAddress takes no interface beside it.
        String snapshot = former == null ? null : MAPPER.createObjectNode().put("region", region)
                .put("allocationId", former.getAllocationId()).put("instanceId", former.getInstanceId())
                .put("networkInterfaceId", former.getInstanceId() == null ? former.getNetworkInterfaceId() : null)
                .put("privateIpAddress", former.getPrivateIpAddress()).toString();
        publish(r, ec2.associateAddress(region, allocationId(region, given),
                given.path("InstanceId").stringValue(null), given.path("NetworkInterfaceId").stringValue(null),
                given.path("PrivateIpAddress").stringValue(null)));
        if (snapshot != null && associatedAs(region, ctx.priorPhysicalId()) == null) {
            r.getAttributes().put(SNAPSHOT, snapshot);
        }
    }

    /** The allocation the template names, by its ID or by the public address in {@code EIP}. */
    private String allocationId(String region, JsonNode given) {
        String publicIp = given.path("EIP").stringValue(null);
        if (given.hasNonNull("AllocationId")) {
            return given.path("AllocationId").stringValue();
        }
        if (publicIp == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter AllocationId", 400);
        }
        // An address that is associated can report another public address than the one it was allocated with.
        return ec2.describeAddresses(region, List.of(), Map.of()).stream()
                .filter(address -> publicIp.equals(address.getPublicIp())
                        || publicIp.equals(address.getAllocatedPublicIp()))
                .map(Address::getAllocationId).findFirst()
                .orElseThrow(() -> new AwsException("InvalidAddress.NotFound",
                        "Address '" + publicIp + "' not found.", 400));
    }

    private Address associatedAs(String region, String associationId) {
        return ec2.describeAddresses(region, List.of(), Map.of("association-id", List.of(associationId))).stream()
                .findFirst().orElse(null);
    }

    private static void publish(StackResource r, Address address) {
        r.setPhysicalId(address.getAssociationId());
        r.getAttributes().put("Id", address.getAssociationId());
    }

    /** One that is gone already, as after a replacement, is no error to EC2. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2.disassociateAddress(region, physicalId);
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    /** The same address in the same place, under the ID of a new association. */
    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        publish(resource, ec2.associateAddress(CfnRollback.snapshotText(snapshot, "region"),
                CfnRollback.snapshotText(snapshot, "allocationId"), CfnRollback.snapshotText(snapshot, "instanceId"),
                CfnRollback.snapshotText(snapshot, "networkInterfaceId"),
                CfnRollback.snapshotText(snapshot, "privateIpAddress")));
    }
}
