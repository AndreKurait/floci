package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.RouteTableAssociation;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::EC2::GatewayRouteTableAssociation}: the route table a stack gives to a gateway of its VPC. */
@QuarkusTest
class CloudFormationGatewayRouteTableIntegrationTest {

    /** A resource made after the association that fails. */
    private static final String FAILING = """
            ,"Later":{"Type":"AWS::EC2::SubnetCidrBlock","DependsOn":"Link","Properties":{
              "SubnetId":"subnet-00000000","Ipv6CidrBlock":"2001:db8::/64"}}
            """;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-gateway-table");

    @Test
    void theAssociationMovesToAnotherTableAndBackWhereTheUpdateFails() {
        Map<String, String> made = outputs(stack.create(template("Left", "Internet", "")));
        RouteTableAssociation first = associations(made.get("Left")).getFirst();
        assertEquals(made.get("Ref"), first.routeTableAssociationId());
        assertEquals(made.get("Ref"), made.get("Id"));
        assertEquals(made.get("Internet"), first.gatewayId());

        stack.update(template("Right", "Internet", FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of(), associations(made.get("Right")));
        RouteTableAssociation back = associations(made.get("Left")).getFirst();
        assertEquals(made.get("Internet"), back.gatewayId());
        assertEquals(back.routeTableAssociationId(), physicalId());

        Map<String, String> moved = outputs(stack.update(template("Right", "Internet", ""), "UPDATE_COMPLETE"));
        assertNotEquals(made.get("Ref"), moved.get("Ref"));
        assertEquals(List.of(), associations(made.get("Left")));
        assertEquals(moved.get("Ref"), associations(made.get("Right")).getFirst().routeTableAssociationId());
        assertEquals(moved.get("Ref"), moved.get("Id"));
    }

    @Test
    void anotherGatewayIsAssociatedBesideTheFirstUntilTheUpdateIsDone() {
        Map<String, String> made = outputs(stack.create(template("Left", "Internet", "")));
        List<RouteTableAssociation> first = associations(made.get("Left"));

        stack.update(template("Left", "Private", FAILING), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(first, associations(made.get("Left")));
        assertEquals(made.get("Ref"), physicalId());

        Map<String, String> replaced = outputs(stack.update(template("Left", "Private", ""), "UPDATE_COMPLETE"));
        List<RouteTableAssociation> second = associations(made.get("Left"));
        assertEquals(List.of(made.get("Private")), second.stream().map(RouteTableAssociation::gatewayId).toList());
        assertEquals(replaced.get("Ref"), second.getFirst().routeTableAssociationId());
    }

    // Catches: the renamed one takes the gateway over, and the old one's removal takes it away again.
    @Test
    void anAssociationUnderAnotherLogicalIdIsRefusedAndStays() {
        Stack created = stack.create(template("Left", "Internet", ""));
        Map<String, String> made = outputs(created);
        List<RouteTableAssociation> first = associations(made.get("Left"));

        stack.update(template("Left", "Internet", "").replace("\"Link\"", "\"Renamed\""), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(made.get("Ref") + " already exists in stack " + created.stackId(),
                CfnStackWaits.failedResourceReason(stack.name()));
        assertEquals(first, associations(made.get("Left")));
    }

    private String physicalId() {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Link")).stackResourceDetail().physicalResourceId();
    }

    private List<RouteTableAssociation> associations(String table) {
        return stack.client(Ec2Client.builder()).describeRouteTables(request -> request.routeTableIds(table))
                .routeTables().getFirst().associations();
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static String template(String table, String gateway, String more) {
        return """
                {"Resources":{
                  "Vpc":{"Type":"AWS::EC2::VPC","Properties":{"CidrBlock":"10.25.0.0/16"}},
                  "Internet":{"Type":"AWS::EC2::InternetGateway"},
                  "Private":{"Type":"AWS::EC2::VPNGateway","Properties":{"Type":"ipsec.1"}},
                  "InternetIn":{"Type":"AWS::EC2::VPCGatewayAttachment","Properties":{
                    "VpcId":{"Ref":"Vpc"},"InternetGatewayId":{"Ref":"Internet"}}},
                  "PrivateIn":{"Type":"AWS::EC2::VPCGatewayAttachment","Properties":{
                    "VpcId":{"Ref":"Vpc"},"VpnGatewayId":{"Ref":"Private"}}},
                  "Left":{"Type":"AWS::EC2::RouteTable","Properties":{"VpcId":{"Ref":"Vpc"}}},
                  "Right":{"Type":"AWS::EC2::RouteTable","Properties":{"VpcId":{"Ref":"Vpc"}}},
                  "Link":{"Type":"AWS::EC2::GatewayRouteTableAssociation","DependsOn":["InternetIn","PrivateIn"],
                    "Properties":{"RouteTableId":{"Ref":"%s"},"GatewayId":{"Ref":"%s"}}}%s},
                 "Outputs":{
                  "Left":{"Value":{"Ref":"Left"}},"Right":{"Value":{"Ref":"Right"}},
                  "Internet":{"Value":{"Ref":"Internet"}},"Private":{"Value":{"Ref":"Private"}},
                  "Ref":{"Value":{"Ref":"Link"}},"Id":{"Value":{"Fn::GetAtt":["Link","AssociationId"]}}}}
                """.formatted(table, gateway, more);
    }
}
