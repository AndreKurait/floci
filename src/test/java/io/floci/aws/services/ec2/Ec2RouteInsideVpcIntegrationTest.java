package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.ConnectivityType;
import software.amazon.awssdk.services.ec2.model.CreateRouteRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Route;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ec2.model.VpcEndpointType;
import software.amazon.awssdk.services.ec2.model.VpcIpv6CidrBlockAssociation;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A route to a block inside one of the VPC's own blocks is more specific than the local route. The VPC user guide
 * (subnet route tables, rules and considerations) lets it target only a NAT gateway, a network interface or a
 * Gateway Load Balancer endpoint; the other targets are refused by CreateRoute and by ReplaceRoute.
 */
@QuarkusTest
class Ec2RouteInsideVpcIntegrationTest {

    private static final String ACCOUNT = "000000000422";
    private static final String VPC_BLOCK = "10.64.0.0/16";
    private static final String MORE_SPECIFIC = "more specific than one of this VPC's CIDR blocks";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private Ec2Client client;
    private String vpc;
    private String subnet;
    private String table;
    private String internetGateway;

    @BeforeEach
    void createNetwork() {
        client = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(client::close);
        vpc = client.createVpc(request -> request.cidrBlock(VPC_BLOCK)).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(vpc)));
        subnet = client.createSubnet(request -> request.vpcId(vpc).cidrBlock("10.64.200.0/24")).subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(request -> request.subnetId(subnet)));
        table = client.createRouteTable(request -> request.vpcId(vpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(table)));
        internetGateway = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(internetGateway)));
        client.attachInternetGateway(request -> request.internetGatewayId(internetGateway).vpcId(vpc));
        cleanup.register(() -> client.detachInternetGateway(request -> request.internetGatewayId(internetGateway)
                .vpcId(vpc)));
    }

    @Test
    void anInternetGatewayIsRefusedForARouteInsideTheVpc() {
        assertRefused("10.64.1.0/24", request -> request.gatewayId(internetGateway));
    }

    @Test
    void aPeeringConnectionIsRefusedForARouteInsideTheVpc() {
        String peer = client.createVpc(request -> request.cidrBlock("10.65.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(peer)));
        String peering = client.createVpcPeeringConnection(request -> request.vpcId(vpc).peerVpcId(peer))
                .vpcPeeringConnection().vpcPeeringConnectionId();
        cleanup.register(() -> client.deleteVpcPeeringConnection(request -> request.vpcPeeringConnectionId(peering)));

        assertRefused("10.64.2.0/24", request -> request.vpcPeeringConnectionId(peering));
    }

    @Test
    void aTransitGatewayIsRefusedForARouteInsideTheVpc() {
        String gateway = client.createTransitGateway(request -> {}).transitGateway().transitGatewayId();
        cleanup.register(() -> client.deleteTransitGateway(request -> request.transitGatewayId(gateway)));
        String attachment = client.createTransitGatewayVpcAttachment(request -> request.transitGatewayId(gateway)
                .vpcId(vpc).subnetIds(subnet)).transitGatewayVpcAttachment().transitGatewayAttachmentId();
        cleanup.register(() -> client.deleteTransitGatewayVpcAttachment(request -> request
                .transitGatewayAttachmentId(attachment)));

        assertRefused("10.64.3.0/24", request -> request.transitGatewayId(gateway));
        // Outside the VPC's blocks the same gateway is a target, as before.
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.99.0.0/16")
                .transitGatewayId(gateway));
        assertEquals(gateway, route("10.99.0.0/16").transitGatewayId());
    }

    @Test
    void aGatewayEndpointIsRefusedForARouteInsideTheVpc() {
        String endpoint = client.createVpcEndpoint(request -> request.vpcId(vpc)
                .serviceName("com.amazonaws.us-east-1.s3").vpcEndpointType(VpcEndpointType.GATEWAY))
                .vpcEndpoint().vpcEndpointId();
        cleanup.register(() -> client.deleteVpcEndpoints(request -> request.vpcEndpointIds(endpoint)));

        assertRefused("10.64.4.0/24", request -> request.vpcEndpointId(endpoint));
    }

    @Test
    void aNatGatewayIsAcceptedForARouteInsideTheVpc() {
        String nat = privateNatGateway();

        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.64.5.0/24")
                .natGatewayId(nat));

        assertEquals(nat, route("10.64.5.0/24").natGatewayId());
    }

    @Test
    void aNetworkInterfaceIsAcceptedForARouteInsideTheVpc() {
        String eni = networkInterface(subnet);

        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.64.6.0/24")
                .networkInterfaceId(eni));

        assertEquals(eni, route("10.64.6.0/24").networkInterfaceId());
    }

    @Test
    void aGatewayLoadBalancerEndpointIsAcceptedForARouteInsideTheVpc() {
        String endpoint = client.createVpcEndpoint(request -> request.vpcId(vpc)
                .serviceName("com.amazonaws.vpce.us-east-1.vpce-svc-0123456789abcdef0")
                .vpcEndpointType(VpcEndpointType.GATEWAY_LOAD_BALANCER).subnetIds(subnet))
                .vpcEndpoint().vpcEndpointId();
        cleanup.register(() -> client.deleteVpcEndpoints(request -> request.vpcEndpointIds(endpoint)));

        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.64.7.0/24")
                .vpcEndpointId(endpoint));

        assertEquals(endpoint, route("10.64.7.0/24").gatewayId());
    }

    @Test
    void aTargetRefusedInsideTheVpcIsStillATargetOutsideItAndForTheWholeBlock() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.66.0.0/16")
                .gatewayId(internetGateway));
        assertEquals(internetGateway, route("10.66.0.0/16").gatewayId());

        // The destination equal to the VPC's block is the local route's own: answered as before.
        Ec2Exception exists = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(table).destinationCidrBlock(VPC_BLOCK).gatewayId(internetGateway)));
        assertEquals("RouteAlreadyExists", exists.awsErrorDetails().errorCode());
    }

    @Test
    void aSecondaryBlockOfTheVpcIsHeldToTheSameRule() {
        client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.67.0.0/16"));

        assertRefused("10.67.1.0/24", request -> request.gatewayId(internetGateway));
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.67.1.0/24")
                .networkInterfaceId(networkInterface(subnet)));
    }

    @Test
    void replaceRouteHoldsTheRepointedRouteToTheSameRule() {
        String eni = networkInterface(subnet);
        String nat = privateNatGateway();
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.64.8.0/24")
                .networkInterfaceId(eni));

        Ec2Exception toGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock("10.64.8.0/24").gatewayId(internetGateway)));
        assertEquals("InvalidParameterValue", toGateway.awsErrorDetails().errorCode());
        assertTrue(toGateway.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                toGateway.awsErrorDetails().errorMessage());
        Ec2Exception toLocal = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock("10.64.8.0/24").localTarget(true)));
        assertEquals("InvalidParameterValue", toLocal.awsErrorDetails().errorCode());
        assertEquals(eni, route("10.64.8.0/24").networkInterfaceId());
        assertNull(route("10.64.8.0/24").gatewayId());

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock("10.64.8.0/24")
                .natGatewayId(nat));

        assertEquals(nat, route("10.64.8.0/24").natGatewayId());
        assertNull(route("10.64.8.0/24").networkInterfaceId());
    }

    @Test
    void theLocalRouteStillTakesTheTargetsItTookBefore() {
        String nat = privateNatGateway();

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock(VPC_BLOCK).natGatewayId(nat));
        assertEquals(nat, route(VPC_BLOCK).natGatewayId());
        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock(VPC_BLOCK).localTarget(true));
        assertEquals("local", route(VPC_BLOCK).gatewayId());
    }

    @Test
    void anIpv6RouteInsideTheVpcsBlockIsHeldToTheSameRule() {
        String ipv6Vpc = client.createVpc(request -> request.cidrBlock("10.68.0.0/16")
                .amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(ipv6Vpc)));
        String block = client.describeVpcs(request -> request.vpcIds(ipv6Vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        // The block's network address is also the network address of its first smaller block.
        String inside = block.substring(0, block.indexOf('/')) + "/64";
        String ipv6Subnet = client.createSubnet(request -> request.vpcId(ipv6Vpc).cidrBlock("10.68.1.0/24"))
                .subnet().subnetId();
        cleanup.register(() -> client.deleteSubnet(request -> request.subnetId(ipv6Subnet)));
        String ipv6Table = client.createRouteTable(request -> request.vpcId(ipv6Vpc)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(ipv6Table)));
        String eigw = client.createEgressOnlyInternetGateway(request -> request.vpcId(ipv6Vpc))
                .egressOnlyInternetGateway().egressOnlyInternetGatewayId();
        cleanup.register(() -> client.deleteEgressOnlyInternetGateway(request -> request
                .egressOnlyInternetGatewayId(eigw)));

        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(ipv6Table).destinationIpv6CidrBlock(inside).egressOnlyInternetGatewayId(eigw)));
        assertEquals("InvalidParameterValue", refused.awsErrorDetails().errorCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                refused.awsErrorDetails().errorMessage());
        // The default IPv6 route is not inside the block.
        client.createRoute(request -> request.routeTableId(ipv6Table).destinationIpv6CidrBlock("::/0")
                .egressOnlyInternetGatewayId(eigw));
        client.createRoute(request -> request.routeTableId(ipv6Table).destinationIpv6CidrBlock(inside)
                .networkInterfaceId(networkInterface(ipv6Subnet)));
    }

    @Test
    void aBlockAssociatedLaterHasALocalRouteInEveryRouteTableOfTheVpc() {
        client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.67.0.0/16"));
        createRouteTableIn(vpc);

        List<RouteTable> tables = vpcRouteTables(vpc);
        assertEquals(3, tables.size(), "the main table and the two created");
        for (RouteTable each : tables) {
            assertLocal(each, VPC_BLOCK);
            assertLocal(each, "10.67.0.0/16");
        }
    }

    @Test
    void theLocalRouteOfASecondaryBlockIsHeldToTheRulesOfTheLocalRoute() {
        client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.67.0.0/16"));
        String nat = privateNatGateway();

        Ec2Exception exists = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(table).destinationCidrBlock("10.67.0.0/16").gatewayId(internetGateway)));
        assertEquals("RouteAlreadyExists", exists.awsErrorDetails().errorCode());
        Ec2Exception delete = assertThrows(Ec2Exception.class, () -> client.deleteRoute(request -> request
                .routeTableId(table).destinationCidrBlock("10.67.0.0/16")));
        assertEquals("InvalidParameterValue", delete.awsErrorDetails().errorCode());
        assertTrue(delete.awsErrorDetails().errorMessage().contains("cannot remove local route 10.67.0.0/16"),
                delete.awsErrorDetails().errorMessage());
        Ec2Exception toGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock("10.67.0.0/16").gatewayId(internetGateway)));
        assertEquals("InvalidParameterValue", toGateway.awsErrorDetails().errorCode());
        assertTrue(toGateway.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                toGateway.awsErrorDetails().errorMessage());
        assertEquals("local", route("10.67.0.0/16").gatewayId());

        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock("10.67.0.0/16")
                .natGatewayId(nat));
        assertEquals(nat, route("10.67.0.0/16").natGatewayId());
        client.replaceRoute(request -> request.routeTableId(table).destinationCidrBlock("10.67.0.0/16")
                .localTarget(true));
        assertEquals("local", route("10.67.0.0/16").gatewayId());
    }

    @Test
    void theLocalRouteOfThePrimaryBlockIsNotRepointedAtAnInternetGateway() {
        Ec2Exception toGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(table).destinationCidrBlock(VPC_BLOCK).gatewayId(internetGateway)));

        assertEquals("InvalidParameterValue", toGateway.awsErrorDetails().errorCode());
        assertTrue(toGateway.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                toGateway.awsErrorDetails().errorMessage());
        assertEquals("local", route(VPC_BLOCK).gatewayId());
    }

    @Test
    void aBlockTakenOutOfTheVpcTakesItsLocalRouteWithIt() {
        String association = client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.67.0.0/16"))
                .cidrBlockAssociation().associationId();
        assertEquals("local", route("10.67.0.0/16").gatewayId());

        client.disassociateVpcCidrBlock(request -> request.associationId(association));

        assertTrue(table().routes().stream().noneMatch(route -> "10.67.0.0/16".equals(route.destinationCidrBlock())));
        assertEquals("local", route(VPC_BLOCK).gatewayId());
    }

    @Test
    void theIpv6BlockOfTheVpcIsHeldToTheRulesOfTheLocalRoute() {
        String ipv6Vpc = client.createVpc(request -> request.cidrBlock("10.68.0.0/16")
                .amazonProvidedIpv6CidrBlock(true)).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(ipv6Vpc)));
        String block = client.describeVpcs(request -> request.vpcIds(ipv6Vpc)).vpcs().getFirst()
                .ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock();
        String ipv6Table = createRouteTableIn(ipv6Vpc);
        String ipv6Gateway = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(ipv6Gateway)));
        client.attachInternetGateway(request -> request.internetGatewayId(ipv6Gateway).vpcId(ipv6Vpc));
        cleanup.register(() -> client.detachInternetGateway(request -> request.internetGatewayId(ipv6Gateway)
                .vpcId(ipv6Vpc)));

        for (RouteTable each : vpcRouteTables(ipv6Vpc)) {
            assertLocal(each, "10.68.0.0/16");
            assertLocal(each, block);
        }
        Ec2Exception exists = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> request
                .routeTableId(ipv6Table).destinationIpv6CidrBlock(block).gatewayId(ipv6Gateway)));
        assertEquals("RouteAlreadyExists", exists.awsErrorDetails().errorCode());
        Ec2Exception delete = assertThrows(Ec2Exception.class, () -> client.deleteRoute(request -> request
                .routeTableId(ipv6Table).destinationIpv6CidrBlock(block)));
        assertTrue(delete.awsErrorDetails().errorMessage().contains("cannot remove local route " + block),
                delete.awsErrorDetails().errorMessage());
        Ec2Exception toGateway = assertThrows(Ec2Exception.class, () -> client.replaceRoute(request -> request
                .routeTableId(ipv6Table).destinationIpv6CidrBlock(block).gatewayId(ipv6Gateway)));
        assertEquals("InvalidParameterValue", toGateway.awsErrorDetails().errorCode());
        assertTrue(toGateway.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                toGateway.awsErrorDetails().errorMessage());
    }

    @Test
    void anIpv6BlockAssociatedLaterHasALocalRouteUntilItIsDisassociated() {
        VpcIpv6CidrBlockAssociation association = client.associateVpcCidrBlock(request -> request.vpcId(vpc)
                .amazonProvidedIpv6CidrBlock(true)).ipv6CidrBlockAssociation();
        String block = association.ipv6CidrBlock();
        String eigw = client.createEgressOnlyInternetGateway(request -> request.vpcId(vpc))
                .egressOnlyInternetGateway().egressOnlyInternetGatewayId();
        cleanup.register(() -> client.deleteEgressOnlyInternetGateway(request -> request
                .egressOnlyInternetGatewayId(eigw)));
        client.createRoute(request -> request.routeTableId(table).destinationIpv6CidrBlock("::/0")
                .egressOnlyInternetGatewayId(eigw));

        assertLocal(table(), block);

        client.disassociateVpcCidrBlock(request -> request.associationId(association.associationId()));

        assertTrue(table().routes().stream().noneMatch(route -> block.equals(route.destinationIpv6CidrBlock())));
        // A route the user configured for IPv6 stays when the block goes.
        assertEquals(eigw, table().routes().stream()
                .filter(route -> "::/0".equals(route.destinationIpv6CidrBlock())).findFirst().orElseThrow()
                .egressOnlyInternetGatewayId());
    }

    @Test
    void aBlockTheSameAsOrLargerThanARouteDestinationIsNotAssociated() {
        client.createRoute(request -> request.routeTableId(table).destinationCidrBlock("10.69.0.0/24")
                .gatewayId(internetGateway));

        for (String block : List.of("10.69.0.0/24", "10.69.0.0/16")) {
            Ec2Exception refused = assertThrows(Ec2Exception.class, () -> client.associateVpcCidrBlock(request -> request
                    .vpcId(vpc).cidrBlock(block)), block);
            assertEquals("InvalidVpc.Range", refused.awsErrorDetails().errorCode(), block);
            assertEquals(400, refused.statusCode(), block);
            assertTrue(refused.awsErrorDetails().errorMessage().contains("same as or larger than the destination CIDR "
                    + "range 10.69.0.0/24 of a route in route table " + table),
                    refused.awsErrorDetails().errorMessage());
        }
        assertTrue(client.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst().cidrBlockAssociationSet()
                .stream().noneMatch(association -> association.cidrBlock().startsWith("10.69.")),
                "a refused block must not be stored");
        assertTrue(table().routes().stream().noneMatch(route -> "10.69.0.0/16".equals(route.destinationCidrBlock())));

        // A block smaller than the destination is not covered by it: the guide allows it.
        client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.69.0.0/25"));
        assertEquals("local", route("10.69.0.0/25").gatewayId());
        assertEquals(internetGateway, route("10.69.0.0/24").gatewayId());
    }

    @Test
    void aRouteInAnotherVpcDoesNotKeepABlockOutOfThisOne() {
        String other = client.createVpc(request -> request.cidrBlock("10.71.0.0/16")).vpc().vpcId();
        cleanup.register(() -> client.deleteVpc(request -> request.vpcId(other)));
        String otherTable = createRouteTableIn(other);
        String otherGateway = client.createInternetGateway(request -> {}).internetGateway().internetGatewayId();
        cleanup.register(() -> client.deleteInternetGateway(request -> request.internetGatewayId(otherGateway)));
        client.attachInternetGateway(request -> request.internetGatewayId(otherGateway).vpcId(other));
        cleanup.register(() -> client.detachInternetGateway(request -> request.internetGatewayId(otherGateway)
                .vpcId(other)));
        client.createRoute(request -> request.routeTableId(otherTable).destinationCidrBlock("10.72.0.0/16")
                .gatewayId(otherGateway));

        client.associateVpcCidrBlock(request -> request.vpcId(vpc).cidrBlock("10.72.0.0/16"));

        assertEquals("local", route("10.72.0.0/16").gatewayId());
    }

    @Test
    void aBlockTheSameAsOneOfTheVpcsOwnBlocksIsNotAssociatedAgain() {
        Ec2Exception refused = assertThrows(Ec2Exception.class, () -> client.associateVpcCidrBlock(request -> request
                .vpcId(vpc).cidrBlock(VPC_BLOCK)));

        assertEquals("InvalidVpc.Range", refused.awsErrorDetails().errorCode());
        assertEquals(1, client.describeVpcs(request -> request.vpcIds(vpc)).vpcs().getFirst()
                .cidrBlockAssociationSet().size());
    }

    private String createRouteTableIn(String vpcId) {
        String created = client.createRouteTable(request -> request.vpcId(vpcId)).routeTable().routeTableId();
        cleanup.register(() -> client.deleteRouteTable(request -> request.routeTableId(created)));
        return created;
    }

    private List<RouteTable> vpcRouteTables(String vpcId) {
        return client.describeRouteTables(request -> request.filters(filter -> filter.name("vpc-id").values(vpcId)))
                .routeTables();
    }

    private RouteTable table() {
        return client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst();
    }

    private static void assertLocal(RouteTable held, String destination) {
        Route local = held.routes().stream()
                .filter(route -> destination.equals(route.destinationCidrBlock())
                        || destination.equals(route.destinationIpv6CidrBlock()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(held.routeTableId() + " holds no route to " + destination));
        assertEquals("local", local.gatewayId(), held.routeTableId() + " " + destination);
        assertEquals("CreateRouteTable", local.originAsString(), held.routeTableId() + " " + destination);
        assertEquals("active", local.stateAsString(), held.routeTableId() + " " + destination);
    }

    private void assertRefused(String destination, Consumer<CreateRouteRequest.Builder> target) {
        Ec2Exception error = assertThrows(Ec2Exception.class, () -> client.createRoute(request -> {
            request.routeTableId(table).destinationCidrBlock(destination);
            target.accept(request);
        }));

        assertEquals("InvalidParameterValue", error.awsErrorDetails().errorCode());
        assertEquals(400, error.statusCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains(MORE_SPECIFIC),
                error.awsErrorDetails().errorMessage());
        assertTrue(client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst().routes()
                .stream().noneMatch(route -> destination.equals(route.destinationCidrBlock())),
                "a refused route must not be stored");
    }

    private String privateNatGateway() {
        String nat = client.createNatGateway(request -> request.subnetId(subnet)
                .connectivityType(ConnectivityType.PRIVATE)).natGateway().natGatewayId();
        cleanup.register(() -> client.deleteNatGateway(request -> request.natGatewayId(nat)));
        return nat;
    }

    private String networkInterface(String subnetId) {
        String eni = client.createNetworkInterface(request -> request.subnetId(subnetId))
                .networkInterface().networkInterfaceId();
        cleanup.register(() -> client.deleteNetworkInterface(request -> request.networkInterfaceId(eni)));
        return eni;
    }

    private Route route(String destination) {
        return client.describeRouteTables(request -> request.routeTableIds(table)).routeTables().getFirst().routes()
                .stream().filter(route -> destination.equals(route.destinationCidrBlock())).findFirst().orElseThrow();
    }
}
