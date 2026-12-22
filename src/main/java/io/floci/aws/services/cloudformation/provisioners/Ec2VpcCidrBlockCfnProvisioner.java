package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::EC2::VPCCidrBlock}, which adds a secondary IPv4 block ({@code CidrBlock}) or an
 * Amazon-provided IPv6 block ({@code AmazonProvidedIpv6CidrBlock}) to a VPC. Every property is create-only.
 * {@code Ref} is the association id. Pools of an IP address manager are not supported and are refused.
 *
 * <p>{@code Fn::GetAtt Ipv6CidrBlocks} and {@code CidrBlockAssociations} of the VPC resource name the blocks the
 * VPC holds when they are read, so the association refreshes what the VPC resource publishes: the subnets a
 * template places in the new IPv6 range read it from there.
 */
@ApplicationScoped
public class Ec2VpcCidrBlockCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::EC2::VPCCidrBlock";

    private final Ec2Service ec2;

    public Ec2VpcCidrBlockCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String vpcId = ctx.resolveOptional(props, "VpcId");
        if (vpcId == null || vpcId.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires VpcId", 400);
        }
        for (String unsupported : List.of("Ipv4IpamPoolId", "Ipv4NetmaskLength", "Ipv6IpamPoolId",
                "Ipv6NetmaskLength", "Ipv6CidrBlock", "Ipv6CidrBlockNetworkBorderGroup", "Ipv6Pool")) {
            if (props.hasNonNull(unsupported)) {
                throw new AwsException("ValidationError", TYPE + " " + unsupported + " is not supported by Floci", 400);
            }
        }
        String cidr = ctx.resolveOptionalWritten(props, "CidrBlock");
        boolean amazonIpv6 = Boolean.parseBoolean(ctx.resolveOptionalWritten(props, "AmazonProvidedIpv6CidrBlock"));
        if ((cidr == null) == !amazonIpv6) {
            throw new AwsException("ValidationError",
                    TYPE + " needs exactly one of CidrBlock and AmazonProvidedIpv6CidrBlock", 400);
        }
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        String prior = ctx.isUpdate() ? ctx.priorPhysicalId() : null;
        // A change to any property is a replacement (all are create-only), so the prior association is kept only
        // when the change set shows none and the VPC still holds it.
        String id = prior != null && !ctx.changes(TYPE, props).requiresReplacement()
                && holds(ctx.region(), vpcId, prior) ? prior : null;
        if (id == null) {
            id = amazonIpv6 ? ec2.associateAmazonProvidedIpv6CidrBlock(ctx.region(), vpcId).getAssociationId()
                    : ec2.associateVpcCidrBlock(ctx.region(), vpcId, cidr).getAssociationId();
        }
        r.setPhysicalId(id);
        // Fn::GetAtt Id is the association's id, which is also the Ref (the schema's read-only Id, part of its primary
        // identifier with VpcId).
        r.getAttributes().put("Id", id);
        // Fn::GetAtt IpSource and Ipv6AddressAttribute describe IPv6 space ("amazon" and "public" for an Amazon-provided
        // block); the public reference defines neither for a secondary IPv4 block, so none is published for it.
        if (amazonIpv6) {
            r.getAttributes().put("IpSource", "amazon");
            r.getAttributes().put("Ipv6AddressAttribute", "public");
        }
        publishToVpc(props, vpcId, ctx);
        ReplacementCleanup.record(r, ctx, attributesBefore);
    }

    private boolean holds(String region, String vpcId, String associationId) {
        Vpc vpc = ec2.describeVpcs(region, List.of(vpcId), Map.of()).stream().findFirst().orElse(null);
        if (vpc == null) {
            return false;
        }
        return vpc.getCidrBlockAssociationSet().stream().anyMatch(a -> a.getAssociationId().equals(associationId))
                || vpc.getIpv6CidrBlockAssociationSet().stream().anyMatch(a -> a.getAssociationId().equals(associationId));
    }

    /**
     * Refreshes the blocks the VPC resource's {@code Fn::GetAtt} reports, now that this association changed them.
     * Only a {@code VpcId} written as {@code Ref} to an in-stack VPC is refreshed: a VPC outside the stack publishes
     * nothing here, and a {@code Fn::GetAtt} to an in-stack VPC is not followed.
     */
    private void publishToVpc(JsonNode props, String vpcId, ProvisionContext ctx) {
        JsonNode vpcRef = props.path("VpcId");
        if (!vpcRef.has("Ref")) {
            return;
        }
        Map<String, String> published = ctx.engine().attributesOf(vpcRef.get("Ref").asText());
        Vpc vpc = ec2.describeVpcs(ctx.region(), List.of(vpcId), Map.of()).stream().findFirst().orElse(null);
        if (published == null || vpc == null) {
            return;
        }
        published.put("CidrBlockAssociations", vpc.getCidrBlockAssociationSet().stream()
                .map(VpcCidrBlockAssociation::getAssociationId).collect(Collectors.joining(",")));
        published.put("Ipv6CidrBlocks", vpc.getIpv6CidrBlockAssociationSet().stream()
                .map(VpcIpv6CidrBlockAssociation::getIpv6CidrBlock).collect(Collectors.joining(",")));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("VPC CIDR block association", physicalId,
                () -> ec2.disassociateVpcCidrBlock(region, physicalId), "InvalidVpcCidrBlockAssociationID.NotFound");
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
