package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Vpc;
import software.amazon.awssdk.services.ec2.model.VpcCidrBlockAssociation;
import software.amazon.awssdk.services.ec2.model.VpcIpv6CidrBlockAssociation;

import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The blocks a stack adds to its VPC, one with a subnet, as EC2 and the VPC's own attributes report them. */
@QuarkusTest
class Ec2VpcCidrBlockCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-vpc-block");
    private Ec2Client ec2;

    @BeforeEach
    void setUp() {
        ec2 = stack.client(Ec2Client.builder());
    }

    @Test
    void theVpcHasTheBlocksOfItsStack() {
        Stack created = stack.create(template("10.1", ""));
        String id = output(created, "Vpc");
        Vpc vpc = vpc(id);
        assertEquals(List.of("10.0.0.0/16", "10.1.0.0/16"), ipv4(vpc));
        assertEquals(output(created, "Associations"), String.join(",", vpc.cidrBlockAssociationSet().stream()
                .map(VpcCidrBlockAssociation::associationId).toList()));
        assertEquals(List.of(vpc.cidrBlockAssociationSet().getLast().associationId(), output(created, "Second")),
                List.of(output(created, "Second"), output(created, "SecondId")));
        VpcIpv6CidrBlockAssociation ipv6 = vpc.ipv6CidrBlockAssociationSet().getFirst();
        assertEquals(List.of(ipv6.associationId(), ipv6.associationId(), ipv6.ipSourceAsString(),
                        ipv6.ipv6AddressAttributeAsString(), ipv6.ipv6CidrBlock()),
                List.of(output(created, "Sixth"), output(created, "SixthId"), output(created, "Source"),
                        output(created, "Attribute"), output(created, "Ipv6Blocks")));

        stack.update(template("10.2", CfnStackWaits.failingResourceAfter("Subnet")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(vpc, vpc(id));
        assertEquals(List.of("10.1.1.0/24"), subnets(id));

        Stack updated = stack.update(template("10.2", ""), "UPDATE_COMPLETE");
        assertNotEquals(output(created, "Second"), output(updated, "Second"));
        assertEquals(List.of("10.0.0.0/16", "10.2.0.0/16"), ipv4(vpc(id)));
        assertEquals(List.of(ipv6), vpc(id).ipv6CidrBlockAssociationSet());
        assertEquals(List.of("10.2.1.0/24"), subnets(id));

        CfnStackWaits.deleteStack(stack.name());
        AwsSdkErrors.assertAwsError("InvalidVpcID.NotFound", 400, () -> vpc(id));
    }

    private Vpc vpc(String id) {
        return ec2.describeVpcs(request -> request.vpcIds(id)).vpcs().getFirst();
    }

    private List<String> subnets(String id) {
        return ec2.describeSubnets(request -> request.filters(filter -> filter.name("vpc-id").values(id))).subnets()
                .stream().map(Subnet::cidrBlock).toList();
    }

    private static List<String> ipv4(Vpc vpc) {
        return vpc.cidrBlockAssociationSet().stream().map(VpcCidrBlockAssociation::cidrBlock).toList();
    }

    private static String template(String second, String more) {
        return """
                {"Resources": {
                   "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                   "Second": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "CidrBlock": "%1$s.0.0/16"}},
                   "Subnet": {"Type": "AWS::EC2::Subnet", "DependsOn": "Second", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "CidrBlock": "%1$s.1.0/24"}},
                   "Sixth": {"Type": "AWS::EC2::VPCCidrBlock", "Properties": {
                     "VpcId": {"Ref": "Vpc"}, "AmazonProvidedIpv6CidrBlock": true}}%2$s},
                 "Outputs": {
                   "Vpc": {"Value": {"Ref": "Vpc"}},
                   "Associations": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Vpc", "CidrBlockAssociations"]}]}},
                   "Ipv6Blocks": {"Value": {"Fn::Join": [",", {"Fn::GetAtt": ["Vpc", "Ipv6CidrBlocks"]}]}},
                   "Second": {"Value": {"Ref": "Second"}},
                   "SecondId": {"Value": {"Fn::GetAtt": ["Second", "Id"]}},
                   "Sixth": {"Value": {"Ref": "Sixth"}},
                   "SixthId": {"Value": {"Fn::GetAtt": ["Sixth", "Id"]}},
                   "Source": {"Value": {"Fn::GetAtt": ["Sixth", "IpSource"]}},
                   "Attribute": {"Value": {"Fn::GetAtt": ["Sixth", "Ipv6AddressAttribute"]}}}}"""
                .formatted(second, more);
    }
}
