package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.SubnetIpv6CidrBlockAssociation;
import software.amazon.awssdk.services.ec2.model.Vpc;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * EC2 writes an IPv6 block with {@code ::} and {@code Fn::Cidr} writes the same block without it. A stack that has the
 * one and is updated with the other has the same block: it keeps what it made with it, and its export.
 */
@QuarkusTest
class CloudFormationIpv6BlockTextIntegrationTest {

    private static final String FAR = "2001:db8:0:1::/64";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ipv6-text");

    @RegisterExtension
    final CfnTestStack importer = new CfnTestStack("cfn-ipv6-text-importer");

    private Ec2Client ec2;
    private Vpc vpc;

    @BeforeEach
    void createVpc() {
        ec2 = stack.client(Ec2Client.builder());
        vpc = ec2.createVpc(request -> request.cidrBlock("10.94.0.0/16").amazonProvidedIpv6CidrBlock(true)).vpc();
    }

    @AfterEach
    void deleteVpc() {
        importer.delete();
        stack.delete();
        ec2.deleteVpc(request -> request.vpcId(vpc.vpcId()));
    }

    @Test
    void theSameBlocksInTheTextOfFnCidrChangeNothing() {
        String vpcBlock = vpc.ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String own = vpcBlock.substring(0, vpcBlock.indexOf('/')) + "/64";
        Map<String, String> made = outputs(stack.create(template("\"" + own + "\"", "\"" + FAR + "\"")));
        importer.create("""
                {"Resources": {"Reader": {"Type": "AWS::SSM::Parameter", "Properties": {
                  "Type": "String", "Value": {"Fn::ImportValue": "%s-far"}}}}}
                """.formatted(stack.name()));

        Map<String, String> updated = outputs(stack.update(
                template(blockOf(vpcBlock, 0), blockOf("2001:db8::/48", 1)), "UPDATE_COMPLETE"));

        assertEquals(made, updated);
        assertEquals(FAR, updated.get("Far"));
        assertEquals(List.of(made.get("Block")), ec2.describeSubnets(request -> request.subnetIds(made.get("Subnet")))
                .subnets().getFirst().ipv6CidrBlockAssociationSet().stream()
                .map(SubnetIpv6CidrBlockAssociation::associationId).toList());
        assertEquals(List.of(FAR), ec2.describeRouteTables(request -> request.routeTableIds(made.get("Table")))
                .routeTables().getFirst().routes().stream().filter(route -> route.egressOnlyInternetGatewayId() != null)
                .map(Route::destinationIpv6CidrBlock).filter(Objects::nonNull).toList());
        assertEquals(List.of(FAR), ec2.searchTransitGatewayRoutes(request -> request
                        .transitGatewayRouteTableId(made.get("FarTable"))
                        .filters(filter -> filter.name("type").values("static"))).routes().stream()
                .map(route -> route.destinationCidrBlock()).toList());
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String blockOf(String source, int index) {
        return "{\"Fn::Select\": [%d, {\"Fn::Cidr\": [\"%s\", 2, 64]}]}".formatted(index, source);
    }

    private String template(String own, String far) {
        return """
                {"Resources": {
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {
                    "VpcId": "%1$s", "CidrBlock": "10.94.1.0/24"}},
                  "Block": {"Type": "AWS::EC2::SubnetCidrBlock", "Properties": {
                    "SubnetId": {"Ref": "Subnet"}, "Ipv6CidrBlock": %2$s}},
                  "Gateway": {"Type": "AWS::EC2::EgressOnlyInternetGateway", "Properties": {"VpcId": "%1$s"}},
                  "Table": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": "%1$s"}},
                  "Route": {"Type": "AWS::EC2::Route", "Properties": {"RouteTableId": {"Ref": "Table"},
                    "DestinationIpv6CidrBlock": %3$s, "EgressOnlyInternetGatewayId": {"Ref": "Gateway"}}},
                  "Transit": {"Type": "AWS::EC2::TransitGateway"},
                  "FarTable": {"Type": "AWS::EC2::TransitGatewayRouteTable", "Properties": {
                    "TransitGatewayId": {"Ref": "Transit"}}},
                  "FarRoute": {"Type": "AWS::EC2::TransitGatewayRoute", "Properties": {
                    "TransitGatewayRouteTableId": {"Ref": "FarTable"}, "DestinationCidrBlock": %3$s,
                    "Blackhole": true}}
                }, "Outputs": {
                  "Subnet": {"Value": {"Ref": "Subnet"}},
                  "Block": {"Value": {"Ref": "Block"}},
                  "Table": {"Value": {"Ref": "Table"}},
                  "Route": {"Value": {"Ref": "Route"}},
                  "FarTable": {"Value": {"Ref": "FarTable"}},
                  "FarRoute": {"Value": {"Ref": "FarRoute"}},
                  "Far": {"Value": %3$s, "Export": {"Name": {"Fn::Sub": "${AWS::StackName}-far"}}}
                }}
                """.formatted(vpc.vpcId(), own, far);
    }
}
