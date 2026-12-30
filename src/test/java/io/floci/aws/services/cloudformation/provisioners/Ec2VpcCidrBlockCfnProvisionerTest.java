package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.testing.Ec2ServiceFixtures;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::EC2::VPCCidrBlock} over the real EC2 service. */
class Ec2VpcCidrBlockCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::EC2::VPCCidrBlock";
    private static final String PRIMARY = "10.0.0.0/16";

    private final Ec2Service ec2 = Ec2ServiceFixtures.mockModeService();
    private final Ec2VpcCidrBlockCfnProvisioner provisioner = new Ec2VpcCidrBlockCfnProvisioner(ec2);
    private final String vpc = ec2.createVpc(REGION, PRIMARY, false).getVpcId();

    @Test
    void anIpv4BlockIsTheVpcsUntilItsResourceGoes() {
        StackResource made = provisioned(ipv4("10.1.0.0/16"));

        VpcCidrBlockAssociation held = held().getCidrBlockAssociationSet().getLast();
        assertEquals("10.1.0.0/16", held.getCidrBlock());
        assertEquals(held.getAssociationId(), made.getPhysicalId());
        assertEquals(Map.of("Id", held.getAssociationId()), made.getAttributes());

        provisioner.delete(made, REGION);
        provisioner.delete(made, REGION);
        assertEquals(List.of(PRIMARY), blocks());
    }

    @Test
    void anAmazonProvidedIpv6BlockSaysWhereItIsFrom() {
        StackResource made = provisioned(ipv6());

        VpcIpv6CidrBlockAssociation held = held().getIpv6CidrBlockAssociationSet().getFirst();
        assertEquals(held.getAssociationId(), made.getPhysicalId());
        assertEquals(Map.of("Id", held.getAssociationId(), "IpSource", "amazon", "Ipv6AddressAttribute", "public"),
                made.getAttributes());

        provisioner.delete(made, REGION);
        assertEquals(List.of(), held().getIpv6CidrBlockAssociationSet());
    }

    @Test
    void anUpdateThatChangesNothingKeepsTheBlock() {
        StackResource made = provisioned(ipv4("10.1.0.0/16"));

        StackResource updated = updated(made, ipv4("10.1.0.0/16"), ipv4("10.1.0.0/16"));

        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(List.of(PRIMARY, "10.1.0.0/16"), blocks());
    }

    @Test
    void anotherBlockReplacesTheFirstWhenTheUpdateCommits() {
        StackResource made = provisioned(ipv4("10.1.0.0/16"));

        StackResource updated = updated(made, ipv4("10.1.0.0/16"), ipv4("10.2.0.0/16"));
        assertNotEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(List.of(PRIMARY, "10.1.0.0/16", "10.2.0.0/16"), blocks());

        provisioner.completeUpdate(updated);
        assertEquals(List.of(PRIMARY, "10.2.0.0/16"), blocks());
    }

    @Test
    void aRollbackTakesTheReplacementAwayAndKeepsTheFirst() {
        StackResource made = provisioned(ipv6());

        StackResource updated = updated(made, ipv6(), ipv4("10.2.0.0/16"));
        assertEquals(List.of(updated.getPhysicalId(), false, false), List.of(updated.getAttributes().get("Id"),
                updated.getAttributes().containsKey("IpSource"),
                updated.getAttributes().containsKey("Ipv6AddressAttribute")));
        provisioner.rollbackUpdate(updated);

        assertEquals(made.getPhysicalId(), updated.getPhysicalId());
        assertEquals(made.getAttributes(), updated.getAttributes());
        assertEquals(List.of(PRIMARY), blocks());
        assertEquals(made.getPhysicalId(), held().getIpv6CidrBlockAssociationSet().getFirst().getAssociationId());
    }

    /** A stack from before the type had a provisioner names no block. */
    @Test
    void aStubGetsABlockThatARollbackTakesAway() {
        StackResource stub = new StackResource();
        stub.setLogicalId("Block");
        stub.setResourceType(TYPE);
        stub.setPhysicalId("Block-0123abcd");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Block");

        StackResource updated = updated(stub, ipv4("10.1.0.0/16"), ipv4("10.1.0.0/16"));
        assertEquals(List.of(PRIMARY, "10.1.0.0/16"), blocks());
        provisioner.rollbackUpdate(updated);

        assertEquals("Block-0123abcd", updated.getPhysicalId());
        provisioner.delete(updated, REGION);
        assertEquals(List.of(PRIMARY), blocks());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "CidrBlock":"10.1.0.0/16" | InvalidRequest | \
            Model validation failed (#: required key [VpcId] not found)
            "VpcId":"vpc-0" | InvalidParameterCombination | Specify either CidrBlock or AmazonProvidedIpv6CidrBlock.
            "VpcId":"vpc-0","AmazonProvidedIpv6CidrBlock":false | InvalidParameterCombination | \
            Specify either CidrBlock or AmazonProvidedIpv6CidrBlock.
            "VpcId":"vpc-0","CidrBlock":"10.1.0.0/16","AmazonProvidedIpv6CidrBlock":true | \
            InvalidParameterCombination | Specify either CidrBlock or AmazonProvidedIpv6CidrBlock.
            "VpcId":"vpc-0","Ipv4IpamPoolId":"ipam-pool-0","Ipv4NetmaskLength":24 | ValidationError | \
            AWS::EC2::VPCCidrBlock property Ipv4IpamPoolId is not supported by Floci
            "VpcId":"vpc-0","Ipv6Pool":"mine","Ipv6CidrBlock":"2001:db8::/56" | ValidationError | \
            AWS::EC2::VPCCidrBlock property Ipv6CidrBlock is not supported by Floci
            "VpcId":"vpc-0","CidrBlock":"10.1.0.0/16" | InvalidVpcID.NotFound | The vpc ID 'vpc-0' does not exist
            """)
    void aTemplateWithoutOneBlockThatCanBeMadeIsRefused(String properties, String code, String message) {
        assertRefused(code, message, () -> provisioned("{" + properties + "}"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Id", "IpSource", "Ipv6AddressAttribute"})
    void aTemplateThatSetsAReadOnlyPropertyAssociatesNothing(String property) {
        ProvisionContexts.assertReadOnlyRefused(provisioner, TYPE, ipv4("10.1.0.0/16"), property, "\"mine\"");

        assertEquals(List.of(PRIMARY), blocks());
    }

    private Vpc held() {
        return ec2.describeVpcs(REGION, List.of(vpc), Map.of()).getFirst();
    }

    private List<String> blocks() {
        return held().getCidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::getCidrBlock).toList();
    }

    private String ipv4(String block) {
        return "{\"VpcId\":\"%s\",\"CidrBlock\":\"%s\"}".formatted(vpc, block);
    }

    private String ipv6() {
        return "{\"VpcId\":\"%s\",\"AmazonProvidedIpv6CidrBlock\":true}".formatted(vpc);
    }

    private StackResource provisioned(String properties) {
        return ProvisionContexts.provisionCreate(provisioner, TYPE, properties);
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, before, properties);
    }
}
