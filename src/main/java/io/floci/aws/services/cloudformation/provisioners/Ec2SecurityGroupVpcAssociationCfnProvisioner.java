package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.SecurityGroupVpcAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the association of a security group with another VPC, whose {@code Ref} is {@code sg-id|vpc-id}. Both
 * properties are create-only.
 */
@ApplicationScoped
public class Ec2SecurityGroupVpcAssociationCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::SecurityGroupVpcAssociation";

    private final Ec2Service ec2;

    @Inject
    public Ec2SecurityGroupVpcAssociationCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String groupId = ctx.resolveOptionalWritten(props, "GroupId");
        String vpcId = ctx.resolveOptionalWritten(props, "VpcId");
        if (groupId == null || vpcId == null) {
            throw new AwsException("ValidationError", TYPE + " requires GroupId and VpcId", 400);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String id = groupId + "|" + vpcId;
        if (!ctx.isUpdate() || !id.equals(ctx.priorPhysicalId()) || !exists(ctx.region(), groupId, vpcId)) {
            ctx.requireCreate(r, props);
            ec2.associateSecurityGroupVpc(ctx.region(), groupId, vpcId, false);
            r.setPhysicalId(id);
        }
        r.getAttributes().put("State", SecurityGroupVpcAssociation.STATE);
        // Only the account's own VPCs can be associated.
        r.getAttributes().put("VpcOwnerId", ctx.accountId());
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private boolean exists(String region, String groupId, String vpcId) {
        return !ec2.describeSecurityGroupVpcAssociations(region, List.of(Map.entry("group-id", List.of(groupId)),
                Map.entry("vpc-id", List.of(vpcId))), null, null).items().isEmpty();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] ids = physicalId.split("\\|", 2);
        CfnDeletes.safeDelete(resourceType, physicalId, () -> ec2.disassociateSecurityGroupVpc(region, ids[0], ids[1],
                false), "InvalidGroup.NotFound", "InvalidAssociationID.NotFound");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
