package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.EgressOnlyInternetGateway;
import software.amazon.awssdk.services.ec2.model.Subnet;

import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The IPv6 VPC a CDK {@code Vpc} with IPv6 produces: a VPC CIDR block, IPv6 subnets and an egress-only gateway. */
@QuarkusTest
class CloudFormationIpv6VpcIntegrationTest {
    private static final String ACCOUNT = "867530900006";

    @Test
    void ipv6VpcWithEgressOnlyGatewayIsProvisionedAndDeleted() {
        String stack = "cfn-ipv6-vpc-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_WEST_2);
                Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_WEST_2)) {
            CfnStackWaits.createStack(cfn, stack, template("one"), "CREATE_COMPLETE");
            Map<String, String> out = CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE").outputs().stream()
                    .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
            String eigw = out.get("EigwRef");
            try {
                assertEquals(eigw, out.get("EigwId"));
                assertTrue(eigw.startsWith("eigw-"), eigw);
                EgressOnlyInternetGateway described = ec2.describeEgressOnlyInternetGateways(request ->
                        request.egressOnlyInternetGatewayIds(eigw)).egressOnlyInternetGateways().get(0);
                assertEquals(out.get("VpcId"), described.attachments().get(0).vpcId());
                assertEquals("one", described.tags().stream().filter(tag -> tag.key().equals("marker"))
                        .findFirst().orElseThrow().value());

                assertTrue(out.get("VpcIpv6").contains("/56"), "the VPC reports the associated block: " + out.get("VpcIpv6"));
                Subnet subnet = ec2.describeSubnets(request -> request.subnetIds(out.get("SubnetId"))).subnets().get(0);
                assertEquals(1, subnet.ipv6CidrBlockAssociationSet().size(), subnet.toString());
                assertTrue(subnet.ipv6CidrBlockAssociationSet().get(0).ipv6CidrBlock().endsWith("/64"));
                assertTrue(subnet.assignIpv6AddressOnCreation());

                CfnStackWaits.updateStack(cfn, stack, template("two"), "UPDATE_COMPLETE");
                assertEquals("two", ec2.describeEgressOnlyInternetGateways(request ->
                        request.egressOnlyInternetGatewayIds(eigw)).egressOnlyInternetGateways().get(0).tags().stream()
                        .filter(tag -> tag.key().equals("marker")).findFirst().orElseThrow().value(),
                        "a tag change updates the gateway in place");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertFalse(ec2.describeEgressOnlyInternetGateways().egressOnlyInternetGateways().stream()
                    .anyMatch(gateway -> gateway.egressOnlyInternetGatewayId().equals(eigw)));
        }
    }

    private static String template(String marker) {
        return """
                {
                  "Resources":{
                    "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.20.0.0/16"}},
                    "Ipv6":{"Type":"AWS::EC2::VPCCidrBlock","Properties":{
                      "VpcId":{"Ref":"Vpc"},"AmazonProvidedIpv6CidrBlock":true}},
                    "Subnet":{"Type":"AWS::EC2::Subnet","DependsOn":"Ipv6","Properties":{
                      "VpcId":{"Ref":"Vpc"},"CidrBlock":"10.20.1.0/24","AssignIpv6AddressOnCreation":true,
                      "Ipv6CidrBlock":{"Fn::Select":[0,{"Fn::Cidr":[
                        {"Fn::Select":[0,{"Fn::GetAtt":["Vpc","Ipv6CidrBlocks"]}]},4,"64"]}]}}},
                    "Eigw":{"Type":"AWS::EC2::EgressOnlyInternetGateway","Properties":{
                      "VpcId":{"Ref":"Vpc"},"Tags":[{"Key":"marker","Value":"%s"}]}},
                    "Table":{"Type":"AWS::EC2::RouteTable","Properties":{"VpcId":{"Ref":"Vpc"}}},
                    "Egress":{"Type":"AWS::EC2::Route","Properties":{"RouteTableId":{"Ref":"Table"},
                      "DestinationIpv6CidrBlock":"::/0","EgressOnlyInternetGatewayId":{"Ref":"Eigw"}}}
                  },
                  "Outputs":{
                    "VpcId":{"Value":{"Ref":"Vpc"}},
                    "VpcIpv6":{"Value":{"Fn::GetAtt":["Vpc","Ipv6CidrBlocks"]}},
                    "SubnetId":{"Value":{"Ref":"Subnet"}},
                    "EigwRef":{"Value":{"Ref":"Eigw"}},
                    "EigwId":{"Value":{"Fn::GetAtt":["Eigw","Id"]}}
                  }
                }
                """.formatted(marker);
    }
}
