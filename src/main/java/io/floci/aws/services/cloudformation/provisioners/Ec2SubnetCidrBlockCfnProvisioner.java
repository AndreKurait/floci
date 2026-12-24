package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions the association of an IPv6 block with a subnet, whose {@code Ref} is the association's id. Every property
 * is create-only.
 */
@ApplicationScoped
public class Ec2SubnetCidrBlockCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::SubnetCidrBlock";
    private static final String NOT_FOUND = "InvalidSubnetCidrBlockAssociationID.NotFound";

    private final Ec2Service ec2;

    @Inject
    public Ec2SubnetCidrBlockCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String subnetId = ctx.resolveOptionalWritten(props, "SubnetId");
        String block = ctx.resolveOptionalWritten(props, "Ipv6CidrBlock");
        if (subnetId == null || block == null) {
            throw new AwsException("ValidationError", TYPE + " requires SubnetId, and Floci takes no block from an IPAM "
                    + "pool, so it requires Ipv6CidrBlock too", 400);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        if (prior == null || ctx.changes(TYPE, props).requiresReplacement() || !holds(ctx.region(), subnetId, prior)) {
            ctx.requireCreate(r, props);
            r.setPhysicalId(ec2.associateSubnetCidrBlock(ctx.region(), subnetId, block).getAssociationId());
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        // A VPC has only blocks that Amazon provides, so those of its subnets are too.
        r.getAttributes().put("IpSource", "amazon");
        r.getAttributes().put("Ipv6AddressAttribute", "public");
        publishToSubnet(props, subnetId, ctx);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private boolean holds(String region, String subnetId, String associationId) {
        return ec2.subnetMetadata(region, List.of(subnetId)).stream()
                .flatMap(subnet -> subnet.getIpv6CidrBlockAssociationSet().stream())
                .anyMatch(association -> association.getAssociationId().equals(associationId));
    }

    /** As a CIDR block of a VPC does for its VPC: {@code Fn::GetAtt Ipv6CidrBlocks} of the subnet names the block. */
    private void publishToSubnet(JsonNode props, String subnetId, ProvisionContext ctx) {
        JsonNode subnet = props.path("SubnetId");
        Map<String, String> published = subnet.has("Ref")
                ? ctx.engine().attributesOf(subnet.get("Ref").asText()) : null;
        if (published != null) {
            ec2.subnetMetadata(ctx.region(), List.of(subnetId)).forEach(held ->
                    published.put("Ipv6CidrBlocks", Ec2NetworkCfnProvisioner.ipv6Blocks(held)));
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> ec2.disassociateSubnetCidrBlock(region, physicalId),
                NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
