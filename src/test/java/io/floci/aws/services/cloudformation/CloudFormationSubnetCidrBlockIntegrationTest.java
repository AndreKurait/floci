package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SubnetIpv6CidrBlockAssociation;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::EC2::SubnetCidrBlock}: the block a stack gives to one of its subnets. */
@QuarkusTest
class CloudFormationSubnetCidrBlockIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-subnet-cidr");

    @Test
    void aBlockMovesToAnotherSubnetAndStaysWhereTheUpdateFails() {
        Map<String, String> made = outputs(stack.create(template("First", 0)));
        SubnetIpv6CidrBlockAssociation first = blocks(made.get("First")).getFirst();
        assertEquals(made.get("Ref"), first.associationId());
        assertEquals(made.get("Ref"), made.get("Id"));
        assertEquals("amazon public", made.get("Source"));
        assertEquals("associated", first.ipv6CidrBlockState().stateAsString());
        assertTrue(first.ipv6CidrBlock().endsWith("/64"), first.ipv6CidrBlock());

        // The new block is associated while the subnet still has the old one.
        stack.update(template("First", 1), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(first), blocks(made.get("First")));

        Map<String, String> moved = outputs(stack.update(template("Second", 1), "UPDATE_COMPLETE"));
        assertNotEquals(made.get("Ref"), moved.get("Ref"));
        assertEquals(List.of(), blocks(made.get("First")));
        SubnetIpv6CidrBlockAssociation second = blocks(made.get("Second")).getFirst();
        assertEquals(moved.get("Ref"), second.associationId());
        assertNotEquals(first.ipv6CidrBlock(), second.ipv6CidrBlock());
    }

    private List<SubnetIpv6CidrBlockAssociation> blocks(String subnet) {
        return stack.client(Ec2Client.builder()).describeSubnets(request -> request.subnetIds(subnet)).subnets()
                .getFirst().ipv6CidrBlockAssociationSet();
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String subnet, int block) {
        return """
                {"Resources":{
                  "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.23.0.0/16"}},
                  "Ipv6":{"Type":"AWS::EC2::VPCCidrBlock","Properties":{
                    "VpcId":{"Ref":"Vpc"},"AmazonProvidedIpv6CidrBlock":true}},
                  "First":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.23.1.0/24"}},
                  "Second":{"Type":"AWS::EC2::Subnet","Properties":{
                    "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.23.2.0/24"}},
                  "Block":{"Type":"AWS::EC2::SubnetCidrBlock","DependsOn":"Ipv6","Properties":{
                    "SubnetId":{"Ref":"%s"},"Ipv6CidrBlock":{"Fn::Select":[%d,{"Fn::Cidr":[
                      {"Fn::Select":[0,{"Fn::GetAtt":["Vpc","Ipv6CidrBlocks"]}]},4,"64"]}]}}}},
                 "Outputs":{
                  "First":{"Value":{"Ref":"First"}},"Second":{"Value":{"Ref":"Second"}},
                  "Ref":{"Value":{"Ref":"Block"}},"Id":{"Value":{"Fn::GetAtt":["Block","Id"]}},
                  "Source":{"Value":{"Fn::Sub":"${Block.IpSource} ${Block.Ipv6AddressAttribute}"}}}}
                """.formatted(subnet, block);
    }
}
