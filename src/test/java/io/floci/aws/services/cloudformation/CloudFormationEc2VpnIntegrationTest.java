package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.PropagatingVgw;
import software.amazon.awssdk.services.ec2.model.TunnelOption;
import software.amazon.awssdk.services.ec2.model.VpcAttachment;
import software.amazon.awssdk.services.ec2.model.VpnConnection;
import software.amazon.awssdk.services.ec2.model.VpnGateway;
import software.amazon.awssdk.services.ec2.model.VpnStaticRoute;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Site-to-Site VPN in stacks: a VPC with a VPN gateway, as the CDK writes one, and VPN connections. */
@QuarkusTest
class CloudFormationEc2VpnIntegrationTest {

    private static final String ACCOUNT = "639485271612";
    private static final String NETWORK = """
            {"Resources": {
              "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.60.0.0/16"}},
              "One": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": {"Ref": "Vpc"}}},
              "Two": {"Type": "AWS::EC2::RouteTable", "Properties": {"VpcId": {"Ref": "Vpc"}}},
              "Gateway": {"Type": "AWS::EC2::VPNGateway", "Properties": {"Type": "ipsec.1",
                "AmazonSideAsn": 65010, "Tags": [{"Key": "Name", "Value": "%1$s"}]}},
              "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {"VpcId": {"Ref": "Vpc"},
                "VpnGatewayId": {"Ref": "Gateway"}}},
              "Propagation": {"Type": "AWS::EC2::VPNGatewayRoutePropagation", "DependsOn": ["Attachment"],
                "Properties": {"RouteTableIds": [%2$s], "VpnGatewayId": {"Ref": "Gateway"}}}%3$s},
             "Outputs": {"Vpc": {"Value": {"Ref": "Vpc"}}, "Gateway": {"Value": {"Ref": "Gateway"}},
              "GatewayId": {"Value": {"Fn::GetAtt": ["Gateway", "VPNGatewayId"]}},
              "Propagation": {"Value": {"Ref": "Propagation"}},
              "PropagationId": {"Value": {"Fn::GetAtt": ["Propagation", "Id"]}},
              "One": {"Value": {"Ref": "One"}}, "Two": {"Value": {"Ref": "Two"}}}}""";
    private static final String CONNECTION = """
            {"Resources": {
              "Here": {"Type": "AWS::EC2::CustomerGateway", "Properties": {"Type": "ipsec.1",
                "IpAddress": "198.51.100.31"}},
              "There": {"Type": "AWS::EC2::CustomerGateway", "Properties": {"Type": "ipsec.1",
                "IpAddress": "198.51.100.32"}},
              "Gateway": {"Type": "AWS::EC2::VPNGateway", "Properties": {"Type": "ipsec.1"}},
              "Link": {"Type": "AWS::EC2::VPNConnection", "Properties": {"Type": "ipsec.1", "StaticRoutesOnly": true,
                "CustomerGatewayId": {"Ref": "%1$s"}, "VpnGatewayId": {"Ref": "Gateway"},
                "Tags": [{"Key": "step", "Value": "%1$s"}],
                "VpnTunnelOptionsSpecifications": [{"PreSharedKey": "%2$s", "TunnelInsideCidr": "169.254.30.0/30",
                  "DPDTimeoutAction": "%3$s"}]}},
              "Route": {"Type": "AWS::EC2::VPNConnectionRoute", "Properties": {
                "DestinationCidrBlock": "%4$s", "VpnConnectionId": {"Ref": "Link"}}}%5$s},
             "Outputs": {"Link": {"Value": {"Ref": "Link"}}, "Route": {"Value": {"Ref": "Route"}},
              "Here": {"Value": {"Ref": "Here"}}, "There": {"Value": {"Ref": "There"}},
              "LinkId": {"Value": {"Fn::GetAtt": ["Link", "VpnConnectionId"]}}}}""";

    private final String stack = "vpn-" + UUID.randomUUID().toString().substring(0, 8);
    private CloudFormationClient cfn;
    private Ec2Client ec2;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        cfn.close();
        ec2.close();
    }

    @Test
    void aVpcHasAVpnGatewayThatPropagatesToTheTablesTheTemplateNames() {
        String one = "{\"Ref\": \"One\"}";
        String two = "{\"Ref\": \"Two\"}";
        String id;
        try {
            Stack created = CfnStackWaits.createStack(cfn, stack, NETWORK.formatted("first", one, ""),
                    "CREATE_COMPLETE");
            id = output(created, "Gateway");
            assertEquals(id, output(created, "GatewayId"));
            assertEquals(id, output(created, "Propagation"));
            assertEquals(id, output(created, "PropagationId"));
            VpnGateway gateway = gateway(id);
            assertEquals(65010L, gateway.amazonSideAsn());
            assertEquals("first", gateway.tags().stream().filter(tag -> "Name".equals(tag.key())).findFirst()
                    .orElseThrow().value());
            assertEquals(List.of(output(created, "Vpc")),
                    gateway.vpcAttachments().stream().map(VpcAttachment::vpcId).toList());
            assertPropagation(created, id, true, false);

            CfnStackWaits.updateStack(cfn, stack, NETWORK.formatted("second", two, failingResourceAfter("Propagation")),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertPropagation(created, id, true, false);
            assertEquals(gateway, gateway(id));

            CfnStackWaits.updateStack(cfn, stack, NETWORK.formatted("second", one + ", " + two, ""),
                    "UPDATE_COMPLETE");
            assertPropagation(created, id, true, true);
            CfnStackWaits.updateStack(cfn, stack, NETWORK.formatted("second", two, ""), "UPDATE_COMPLETE");
            assertPropagation(created, id, false, true);
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
        assertEquals("deleted", gateway(id).stateAsString());
    }

    @Test
    void aConnectionChangesInPlaceAndAFailedUpdatePutsItsKeysBack() {
        String id;
        try {
            Stack created = CfnStackWaits.createStack(cfn, stack,
                    CONNECTION.formatted("Here", "first.key_1", "none", "10.70.0.0/16", ""), "CREATE_COMPLETE");
            id = output(created, "Link");
            assertEquals(id, output(created, "LinkId"));
            assertEquals("10.70.0.0/16|" + id, output(created, "Route"));
            VpnConnection before = connection(id);
            assertEquals(List.of("first.key_1", "169.254.30.0/30", "none"), options(before));
            assertEquals(List.of("10.70.0.0/16"), routes(before));

            CfnStackWaits.updateStack(cfn, stack, CONNECTION.formatted("There", "second.key_2", "restart",
                    "10.80.0.0/16", failingResourceAfter("Route")), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, connection(id));

            Stack updated = CfnStackWaits.updateStack(cfn, stack,
                    CONNECTION.formatted("There", "second.key_2", "restart", "10.80.0.0/16", ""), "UPDATE_COMPLETE");
            VpnConnection after = connection(id);
            assertEquals(id, output(updated, "Link"));
            assertEquals(output(updated, "There"), after.customerGatewayId());
            assertEquals(List.of("second.key_2", "169.254.30.0/30", "restart"), options(after));
            assertEquals(before.options().tunnelOptions().getLast(), after.options().tunnelOptions().getLast());
            assertEquals(List.of("10.80.0.0/16"), routes(after));
            assertEquals("There", after.tags().stream().filter(tag -> "step".equals(tag.key())).findFirst()
                    .orElseThrow().value());

            Stack replaced = CfnStackWaits.updateStack(cfn, stack, CONNECTION.formatted("There", "second.key_2",
                    "restart", "10.80.0.0/16", "").replace("\"StaticRoutesOnly\": true",
                    "\"StaticRoutesOnly\": true, \"RemoteIpv4NetworkCidr\": \"10.60.0.0/16\"")
                    .replace("169.254.30.0", "169.254.40.0"), "UPDATE_COMPLETE");
            assertNotEquals(id, output(replaced, "Link"));
            assertEquals("deleted", connection(id).stateAsString());
            id = output(replaced, "Link");
            assertEquals(List.of("10.80.0.0/16"), routes(connection(id)));
        } finally {
            CfnStackWaits.deleteStack(cfn, stack);
        }
        assertEquals("deleted", connection(id).stateAsString());
    }

    private void assertPropagation(Stack made, String gateway, boolean one, boolean two) {
        PropagatingVgw propagating = PropagatingVgw.builder().gatewayId(gateway).build();
        assertEquals(one ? List.of(propagating) : List.of(), propagating(output(made, "One")));
        assertEquals(two ? List.of(propagating) : List.of(), propagating(output(made, "Two")));
    }

    private List<PropagatingVgw> propagating(String table) {
        return ec2.describeRouteTables(r -> r.routeTableIds(table)).routeTables().getFirst().propagatingVgws();
    }

    private VpnGateway gateway(String id) {
        return ec2.describeVpnGateways(r -> r.vpnGatewayIds(id)).vpnGateways().getFirst();
    }

    private VpnConnection connection(String id) {
        return ec2.describeVpnConnections(r -> r.vpnConnectionIds(id)).vpnConnections().getFirst();
    }

    private static List<String> options(VpnConnection connection) {
        TunnelOption tunnel = connection.options().tunnelOptions().getFirst();
        return List.of(tunnel.preSharedKey(), tunnel.tunnelInsideCidr(), tunnel.dpdTimeoutAction());
    }

    private static List<String> routes(VpnConnection connection) {
        return connection.routes().stream().map(VpnStaticRoute::destinationCidrBlock).toList();
    }
}
