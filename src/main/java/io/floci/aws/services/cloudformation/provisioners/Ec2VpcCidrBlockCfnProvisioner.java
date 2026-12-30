package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnUpdateRules;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EC2::VPCCidrBlock}: a secondary IPv4 block of a VPC or an IPv6 block that Amazon provides.
 * Every property replaces it, and {@code Ref} is the ID of the association.
 */
@ApplicationScoped
public class Ec2VpcCidrBlockCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::EC2::VPCCidrBlock";
    /** Those of a block out of a pool. */
    private static final List<String> UNSUPPORTED = List.of("Ipv4IpamPoolId", "Ipv4NetmaskLength", "Ipv6CidrBlock",
            "Ipv6IpamPoolId", "Ipv6NetmaskLength", "Ipv6Pool");

    private final Ec2Service ec2;

    @Inject
    public Ec2VpcCidrBlockCfnProvisioner(Ec2Service ec2) {
        this.ec2 = ec2;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        CfnExceptions.refuseReadOnly(given, CfnUpdateRules.of(TYPE).readOnly());
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        for (String name : UNSUPPORTED) {
            if (given.has(name)) {
                throw new AwsException("ValidationError", TYPE + " property " + name + " is not supported by Floci",
                        400);
            }
        }
        boolean ipv6 = given.path("AmazonProvidedIpv6CidrBlock").booleanValue(false);
        if (ipv6 == given.has("CidrBlock")) {
            throw new AwsException("InvalidParameterCombination",
                    "Specify either CidrBlock or AmazonProvidedIpv6CidrBlock.", 400);
        }
        String region = ctx.region();
        String vpcId = given.path("VpcId").stringValue();
        r.getAttributes().remove("IpSource");
        r.getAttributes().remove("Ipv6AddressAttribute");
        if (ipv6) {
            VpcIpv6CidrBlockAssociation made = ec2.associateAmazonProvidedIpv6CidrBlock(region, vpcId);
            r.setPhysicalId(made.getAssociationId());
            r.getAttributes().put("IpSource", made.getIpSource());
            r.getAttributes().put("Ipv6AddressAttribute", made.getIpv6AddressAttribute());
        } else {
            r.setPhysicalId(ec2.associateVpcCidrBlock(region, vpcId, given.path("CidrBlock").stringValue())
                    .getAssociationId());
        }
        r.getAttributes().put("Id", r.getPhysicalId());
        // What the stack's own VPC answers for its blocks was read when it was made, before it had this one.
        Vpc vpc = ec2.describeVpcs(region, List.of(vpcId), Map.of()).getFirst();
        ctx.engine().attributesOf("AWS::EC2::VPC", vpcId).ifPresent(attributes -> {
            attributes.put("CidrBlockAssociations", Ec2VpcCfnProvisioner.associationIds(vpc));
            attributes.put("Ipv6CidrBlocks", Ec2VpcCfnProvisioner.ipv6Blocks(vpc));
        });
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        ec2.disassociateVpcCidrBlock(region, physicalId);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }
}
