package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Route;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::EC2::Route} to a block inside the VPC's own blocks takes only the targets the VPC user guide names
 * for a route more specific than the local one (a NAT gateway, a network interface or a Gateway Load Balancer endpoint),
 * on create and on update, as CreateRoute and ReplaceRoute take them.
 */
@QuarkusTest
class CloudFormationRouteInsideVpcIntegrationTest {

    private static final String ACCOUNT = "000000000423";
    private static final String DESTINATION = "10.71.2.0/24";
    private static final String MORE_SPECIFIC = "more specific than one of this VPC's CIDR blocks";
    private static final String GATEWAY_TARGET = "\"GatewayId\": {\"Ref\": \"Igw\"}";
    private static final String NAT_TARGET = "\"NatGatewayId\": {\"Ref\": \"Nat\"}";

    private static String template(String target) {
        return """
        {
          "Resources": {
            "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.71.0.0/16"}},
            "Subnet": {"Type": "AWS::EC2::Subnet",
                       "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.71.1.0/24"}},
            "Igw": {"Type": "AWS::EC2::InternetGateway"},
            "Attach": {"Type": "AWS::EC2::VPCGatewayAttachment",
                       "Properties": {"VpcId": {"Ref": "Vpc"}, "InternetGatewayId": {"Ref": "Igw"}}},
            "Nat": {"Type": "AWS::EC2::NatGateway",
                    "Properties": {"SubnetId": {"Ref": "Subnet"}, "ConnectivityType": "private"}},
            "Rt": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": {"Ref": "Vpc"}}},
            "Inside": {"Type": "AWS::EC2::Route", "DependsOn": "Attach",
                       "Properties": {"RouteTableId": {"Ref": "Rt"}, "DestinationCidrBlock": "%s", %s}}
          },
          "Outputs": {
            "Table": {"Value": {"Ref": "Rt"}},
            "Gateway": {"Value": {"Ref": "Nat"}}
          }
        }
        """.formatted(DESTINATION, target);
    }

    @Test
    void aGatewayRouteInsideTheVpcFailsTheCreate() {
        String stack = "route-inside-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            try {
                cfn.createStack(request -> request.stackName(stack).templateBody(template(GATEWAY_TARGET)));

                CfnStackWaits.awaitStatus(cfn, stack, "ROLLBACK_COMPLETE");

                assertTrue(failureReason(cfn, stack, "CREATE_FAILED", "Inside").contains(MORE_SPECIFIC),
                        failureReason(cfn, stack, "CREATE_FAILED", "Inside"));
            } finally {
                deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aNatGatewayRouteInsideTheVpcIsCreatedAndAGatewayRepointFailsTheUpdateAndKeepsIt() {
        String stack = "route-inside-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            try {
                cfn.createStack(request -> request.stackName(stack).templateBody(template(NAT_TARGET)));
                Stack created = CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE");
                String table = output(created, "Table");
                String nat = output(created, "Gateway");
                assertEquals(nat, route(ec2, table).natGatewayId());

                cfn.updateStack(request -> request.stackName(stack).templateBody(template(GATEWAY_TARGET)));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");

                assertTrue(failureReason(cfn, stack, "UPDATE_FAILED", "Inside").contains(MORE_SPECIFIC),
                        failureReason(cfn, stack, "UPDATE_FAILED", "Inside"));
                Route kept = route(ec2, table);
                assertEquals(nat, kept.natGatewayId());
                assertNull(kept.gatewayId());
            } finally {
                deleteStack(cfn, stack);
            }
        }
    }

    private static Route route(Ec2Client ec2, String table) {
        return ec2.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst().routes()
                .stream().filter(route -> DESTINATION.equals(route.destinationCidrBlock())).findFirst().orElseThrow();
    }

    private static String output(Stack stack, String key) {
        List<Output> outputs = stack.outputs();
        return outputs.stream().filter(output -> key.equals(output.outputKey())).findFirst().orElseThrow()
                .outputValue();
    }

    private static String failureReason(CloudFormationClient cfn, String stack, String status, String logicalId) {
        List<StackEvent> events = cfn.describeStackEvents(request -> request.stackName(stack)).stackEvents();
        return events.stream()
                .filter(event -> logicalId.equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason).findFirst().orElse("no " + status + " event for " + logicalId);
    }

    private static void deleteStack(CloudFormationClient cfn, String stack) {
        cfn.deleteStack(request -> request.stackName(stack));
        cfn.waiter().waitUntilStackDeleteComplete(request -> request.stackName(stack));
    }
}
