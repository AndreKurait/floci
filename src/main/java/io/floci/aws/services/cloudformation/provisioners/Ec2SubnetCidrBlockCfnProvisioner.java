package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2IpamService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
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
    private final Ec2IpamService ipams;

    @Inject
    public Ec2SubnetCidrBlockCfnProvisioner(Ec2Service ec2, Ec2IpamService ipams) {
        this.ec2 = ec2;
        this.ipams = ipams;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String subnetId = ctx.resolveOptionalWritten(props, "SubnetId");
        Ec2IpamService.WantedBlock block = new Ec2IpamService.WantedBlock(
                ctx.resolveOptionalWritten(props, "Ipv6CidrBlock"), ctx.resolveOptionalWritten(props, "Ipv6IpamPoolId"),
                ctx.resolveOptionalInt(props, "Ipv6NetmaskLength"));
        if (subnetId == null || block.cidr() == null && !block.ofPool()) {
            throw new AwsException("ValidationError", TYPE + " requires SubnetId, and Ipv6CidrBlock or Ipv6IpamPoolId",
                    400);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        VpcIpv6CidrBlockAssociation association = prior == null ? null : held(ctx.region(), subnetId, prior);
        if (association == null || ctx.changes(TYPE, props).requiresReplacement()
                && (block.ofPool() || !CidrCanonicalizer.sameBlock(association.getIpv6CidrBlock(), block.cidr()))) {
            ctx.requireCreate(r, props);
            association = block.ofPool() ? ipams.associateSubnetCidrBlock(ctx.region(), subnetId, block)
                    : ec2.associateSubnetCidrBlock(ctx.region(), subnetId, block.cidr());
            r.setPhysicalId(association.getAssociationId());
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        r.getAttributes().put("IpSource", association.getIpSource());
        r.getAttributes().put("Ipv6AddressAttribute", association.getIpv6AddressAttribute());
        publishToSubnet(props, subnetId, ctx);
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private VpcIpv6CidrBlockAssociation held(String region, String subnetId, String associationId) {
        return ec2.subnetMetadata(region, List.of(subnetId)).stream()
                .flatMap(subnet -> subnet.getIpv6CidrBlockAssociationSet().stream())
                .filter(association -> association.getAssociationId().equals(associationId)).findFirst().orElse(null);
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
