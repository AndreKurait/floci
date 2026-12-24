package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.GatewayType;
import software.amazon.awssdk.services.ec2.model.ReplaceRouteTableAssociationResponse;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.RouteTableAssociation;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The route tables of gateways, and ReplaceRouteTableAssociation, through the AWS SDK. */
@QuarkusTest
class Ec2GatewayRouteTableIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private Ec2Client ec2;
    private String vpc;
    private String gateway;

    @BeforeEach
    void aVpcWithAnInternetGateway() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), "555566668132", Region.US_WEST_2);
        cleanup.register(ec2::close);
        vpc = vpc();
        gateway = internetGateway();
        attach(gateway);
    }

    @Test
    void aGatewayTakesOneTableOfItsVpcUntilItIsDetached() {
        String table = table(vpc);
        String association = associate(table, gateway);
        RouteTableAssociation held = associations(table).getFirst();
        assertEquals(association, held.routeTableAssociationId());
        assertEquals(gateway, held.gatewayId());
        assertNull(held.subnetId());
        assertFalse(held.main());
        assertEquals("associated", held.associationState().stateAsString());
        assertEquals(List.of(table), ec2.describeRouteTables(request -> request.filters(
                filter("association.gateway-id", gateway))).routeTables().stream().map(RouteTable::routeTableId)
                .toList());

        assertError("Resource.AlreadyAssociated", () -> associate(table(vpc), gateway));
        assertError("Resource.AlreadyAssociated", () -> associate(table, gateway));
        ec2.disassociateRouteTable(request -> request.associationId(association));
        assertEquals(List.of(), associations(table));

        associate(table, gateway);
        ec2.detachInternetGateway(request -> request.internetGatewayId(gateway).vpcId(vpc));
        assertEquals(List.of(), associations(table));
        assertError("InvalidParameterValue", () -> associate(table, gateway));
    }

    @Test
    void aGatewayHasToExistAndToBeOfTheTablesVpc() {
        String table = table(vpc);
        assertError("InvalidParameterValue", () -> associate(table(vpc()), gateway));
        assertError("InvalidParameterValue", () -> associate(table, internetGateway()));
        assertError("InvalidInternetGatewayID.NotFound", () -> associate(table, "igw-0123456789abcdef0"));
        assertError("InvalidVpnGatewayID.NotFound", () -> associate(table, "vgw-0123456789abcdef0"));
        assertError("InvalidParameterValue", () -> associate(table, "nat-0123456789abcdef0"));
        assertError("InvalidRouteTableID.NotFound", () -> associate("rtb-0123456789abcdef0", gateway));
        assertError("MissingParameter", () -> associate(table, null));
        assertError("InvalidParameterCombination", () -> ec2.associateRouteTable(request -> request
                .routeTableId(table).gatewayId(gateway).subnetId(subnet("10.98.1.0/24"))));
        assertError("DryRunOperation", () -> ec2.associateRouteTable(request -> request.routeTableId(table)
                .gatewayId(gateway).dryRun(true)));
        assertEquals(List.of(), associations(table));
    }

    @Test
    void aVirtualPrivateGatewayMovesToAnotherTable() {
        String vpn = ec2.createVpnGateway(request -> request.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
        cleanup.register(() -> ec2.deleteVpnGateway(request -> request.vpnGatewayId(vpn)));
        ec2.attachVpnGateway(request -> request.vpnGatewayId(vpn).vpcId(vpc));
        String first = table(vpc);
        String second = table(vpc);
        String association = associate(first, vpn);
        associate(first, gateway);

        assertError("DryRunOperation", () -> ec2.replaceRouteTableAssociation(request -> request
                .associationId(association).routeTableId(second).dryRun(true)));
        assertError("InvalidParameterValue", () -> replace(association, table(vpc())));
        assertError("InvalidRouteTableID.NotFound", () -> replace(association, "rtb-0123456789abcdef0"));
        assertError("InvalidAssociationID.NotFound", () -> replace("rtbassoc-0123456789abcdef0", second));
        String moved = replace(association, second);
        assertNotEquals(association, moved);
        assertEquals(List.of(gateway), associations(first).stream().map(RouteTableAssociation::gatewayId).toList());
        assertEquals(List.of(moved), associations(second).stream()
                .map(RouteTableAssociation::routeTableAssociationId).toList());
        assertEquals(vpn, associations(second).getFirst().gatewayId());
        assertError("InvalidAssociationID.NotFound", () -> replace(association, first));

        ec2.detachVpnGateway(request -> request.vpnGatewayId(vpn).vpcId(vpc));
        assertEquals(List.of(), associations(second));
        assertEquals(1, associations(first).size());
    }

    @Test
    void theTableOfAGatewayHoldsOnlyRoutesInsideTheVpc() {
        String subnet = subnet("10.98.1.0/24");
        String card = ec2.createNetworkInterface(request -> request.subnetId(subnet)).networkInterface()
                .networkInterfaceId();
        cleanup.register(() -> ec2.deleteNetworkInterface(request -> request.networkInterfaceId(card)));
        String vpn = ec2.createVpnGateway(request -> request.type(GatewayType.IPSEC_1)).vpnGateway().vpnGatewayId();
        cleanup.register(() -> ec2.deleteVpnGateway(request -> request.vpnGatewayId(vpn)));
        ec2.attachVpnGateway(request -> request.vpnGatewayId(vpn).vpcId(vpc));
        cleanup.register(() -> ec2.detachVpnGateway(request -> request.vpnGatewayId(vpn).vpcId(vpc)));

        String open = table(vpc);
        ec2.createRoute(request -> request.routeTableId(open).destinationCidrBlock("0.0.0.0/0").gatewayId(gateway));
        assertError("InvalidParameterValue", () -> associate(open, gateway));
        String propagated = table(vpc);
        ec2.enableVgwRoutePropagation(request -> request.routeTableId(propagated).gatewayId(vpn));
        assertError("InvalidParameterValue", () -> associate(propagated, gateway));

        String table = table(vpc);
        ec2.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.98.1.0/24")
                .networkInterfaceId(card));
        String association = associate(table, gateway);
        assertError("InvalidParameterValue", () -> replace(association, open));
        assertError("InvalidParameterValue", () -> replace(association, propagated));
        assertError("InvalidParameterValue", () -> ec2.createRoute(request -> request.routeTableId(table)
                .destinationCidrBlock("0.0.0.0/0").gatewayId(gateway)));
        assertError("InvalidParameterValue", () -> ec2.createRoute(request -> request.routeTableId(table)
                .destinationCidrBlock("192.0.2.0/24").networkInterfaceId(card)));
        assertError("InvalidParameterValue", () -> ec2.enableVgwRoutePropagation(request -> request
                .routeTableId(table).gatewayId(vpn)));
        ec2.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.98.2.0/24")
                .networkInterfaceId(card));
        assertEquals(3, describe(table).routes().size());
        assertEquals(List.of(association), associations(table).stream()
                .map(RouteTableAssociation::routeTableAssociationId).toList());
    }

    @Test
    void aSubnetAndTheMainAssociationMoveToAnotherTable() {
        String subnet = subnet("10.98.1.0/24");
        String first = table(vpc);
        String second = table(vpc);
        ReplaceRouteTableAssociationResponse moved = ec2.replaceRouteTableAssociation(request -> request
                .associationId(ec2.associateRouteTable(made -> made.routeTableId(first).subnetId(subnet))
                        .associationId()).routeTableId(second));
        assertEquals("associated", moved.associationState().stateAsString());
        assertEquals(List.of(), associations(first));
        assertEquals(subnet, associations(second).getFirst().subnetId());
        assertEquals(moved.newAssociationId(), associations(second).getFirst().routeTableAssociationId());

        RouteTable main = ec2.describeRouteTables(request -> request.filters(filter("vpc-id", vpc),
                filter("association.main", "true"))).routeTables().getFirst();
        String made = replace(main.associations().getFirst().routeTableAssociationId(), first);
        assertEquals(List.of(), associations(main.routeTableId()));
        assertTrue(associations(first).getFirst().main());
        assertError("InvalidParameterValue", () -> ec2.disassociateRouteTable(request ->
                request.associationId(made)));
        replace(made, main.routeTableId());
        assertTrue(associations(main.routeTableId()).getFirst().main());
    }

    private String associate(String table, String gateway) {
        return ec2.associateRouteTable(request -> request.routeTableId(table).gatewayId(gateway)).associationId();
    }

    private String replace(String association, String table) {
        return ec2.replaceRouteTableAssociation(request -> request.associationId(association).routeTableId(table))
                .newAssociationId();
    }

    private RouteTable describe(String table) {
        return ec2.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst();
    }

    private List<RouteTableAssociation> associations(String table) {
        return describe(table).associations();
    }

    private String vpc() {
        String made = ec2.createVpc(request -> request.cidrBlock("10.98.0.0/16")).vpc().vpcId();
        cleanup.register(() -> ec2.deleteVpc(request -> request.vpcId(made)));
        return made;
    }

    private String internetGateway() {
        String made = ec2.createInternetGateway().internetGateway().internetGatewayId();
        cleanup.register(() -> ec2.deleteInternetGateway(request -> request.internetGatewayId(made)));
        return made;
    }

    private void attach(String internetGateway) {
        ec2.attachInternetGateway(request -> request.internetGatewayId(internetGateway).vpcId(vpc));
        cleanup.register(() -> {
            if (!ec2.describeInternetGateways(request -> request.internetGatewayIds(internetGateway))
                    .internetGateways().getFirst().attachments().isEmpty()) {
                ec2.detachInternetGateway(request -> request.internetGatewayId(internetGateway).vpcId(vpc));
            }
        });
    }

    private String table(String ofVpc) {
        String made = ec2.createRouteTable(request -> request.vpcId(ofVpc)).routeTable().routeTableId();
        cleanup.register(() -> ec2.deleteRouteTable(request -> request.routeTableId(made)));
        return made;
    }

    private String subnet(String cidrBlock) {
        String made = ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidrBlock)).subnet().subnetId();
        cleanup.register(() -> ec2.deleteSubnet(request -> request.subnetId(made)));
        return made;
    }

    private static Filter filter(String name, String value) {
        return Filter.builder().name(name).values(value).build();
    }

    private static void assertError(String code, Runnable call) {
        assertEquals(code, assertThrows(Ec2Exception.class, call::run).awsErrorDetails().errorCode());
    }
}
