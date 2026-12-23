package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What an instance or a cluster is given for a route to a target Floci carries no traffic to: inside the VPC's own
 * blocks a blackhole, as the traffic would otherwise go straight to its destination, and outside them nothing.
 */
class Ec2UncarriedRouteInsideVpcTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000423";
    private static final String INSIDE = "10.70.2.0/24";
    private static final String ADDED_BLOCK = "10.71.0.0/16";
    private static final String IN_ADDED_BLOCK = "10.71.3.0/24";

    private final List<String> told = new ArrayList<>();
    private Ec2Service service;
    private String vpcId;
    private String subnetId;
    private String tableId;

    @BeforeEach
    void createVpc() {
        service = new Ec2Service(config(), mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                new InMemoryStorageFactory(ACCOUNT));
        vpcId = service.createVpc(REGION, "10.70.0.0/16", false).getVpcId();
        subnetId = service.createSubnet(REGION, vpcId, "10.70.1.0/24", "us-east-1a").getSubnetId();
        tableId = service.createRouteTable(REGION, vpcId).getRouteTableId();
    }

    @Test
    void aRouteToANatGatewayInsideTheVpcIsABlackholeLoggedOnce() {
        String nat = natGateway();
        route(INSIDE, null, nat);
        List<VpcRoutes.Entry> blackhole = List.of(new VpcRoutes.Entry(INSIDE, null, null));

        List<String> logged = LogCapture.formattedFromThisThread(VpcRoutes.class, () -> {
            assertEquals(blackhole, resolved("EC2 instance i-1", true));
            assertEquals(blackhole, resolved("EC2 instance i-2", true));
            assertEquals(blackhole, resolved("EKS cluster c-1", false));
        });

        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.getFirst().startsWith("The route " + INSIDE + " of route table " + tableId + " to " + nat
                + " is a blackhole"), logged.getFirst());
    }

    @Test
    void aRouteToAGatewayLoadBalancerEndpointInsideTheVpcIsABlackholeAlsoOnceTheEndpointIsGone() {
        String endpoint = service.createVpcEndpoint(REGION, vpcId,
                "com.amazonaws.vpce.us-east-1.vpce-svc-0123456789abcdef0", "GatewayLoadBalancer", List.of(),
                List.of(subnetId), List.of(), false, null, List.of()).getVpcEndpointId();
        service.createRoute(REGION, tableId, INSIDE, null, null, null, null, null, null, null, null, null,
                Map.of("VpcEndpointId", endpoint));

        assertEquals(List.of(new VpcRoutes.Entry(INSIDE, null, null)), resolved("EC2 instance i-1", true));

        service.deleteVpcEndpoints(REGION, List.of(endpoint));

        assertEquals(List.of(new VpcRoutes.Entry(INSIDE, null, null)), resolved("EC2 instance i-1", true));
    }

    @Test
    void theLocalRouteAndRoutesOutsideTheVpcAreLeftOut() {
        String nat = natGateway();
        route("0.0.0.0/0", null, nat);
        route("198.51.100.0/24", null, nat);
        route("10.0.0.0/8", null, nat);

        assertEquals(List.of(), resolved("EC2 instance i-1", true));
    }

    /** The VPC's further blocks count, from when they are associated, and what reads the routes is told each time. */
    @Test
    void aRouteInsideABlockAssociatedLaterIsABlackholeUntilTheBlockIsReleased() {
        String association = service.associateVpcCidrBlock(REGION, vpcId, ADDED_BLOCK).getAssociationId();
        route(IN_ADDED_BLOCK, null, natGateway());
        assertEquals(List.of(new VpcRoutes.Entry(IN_ADDED_BLOCK, null, null)), resolved("EC2 instance i-1", true));
        service.addRouteTableListener((region, table) -> told.add(table.getRouteTableId()));

        service.disassociateVpcCidrBlock(REGION, association);

        assertEquals(1, told.size(), told.toString());
        assertEquals(List.of(), resolved("EC2 instance i-1", true));
    }

    /** The block's local route is added to, and removed from, every route table of the VPC: told once for the VPC. */
    @Test
    void aBlockTellsWhatReadsTheRoutesOnceWhenItIsAssociatedAndOnceWhenItIsReleased() {
        service.addRouteTableListener((region, table) -> told.add(table.getVpcId()));

        String association = service.associateVpcCidrBlock(REGION, vpcId, ADDED_BLOCK).getAssociationId();

        assertEquals(List.of(vpcId), told);

        service.disassociateVpcCidrBlock(REGION, association);

        assertEquals(List.of(vpcId, vpcId), told);
    }

    /** The table's owner is asked for the VPC, whichever account the routes are read for. */
    @Test
    void theVpcIsTheTableOwners() {
        route(INSIDE, null, natGateway());

        assertEquals(List.of(new VpcRoutes.Entry(INSIDE, null, null)), VpcRoutes.resolve("EC2 instance i-1",
                "000000000424", REGION, tables(), service, true));
    }

    private String natGateway() {
        return service.createNatGateway(REGION, subnetId, null, "private", List.of()).getNatGatewayId();
    }

    private void route(String destination, String gatewayId, String natGatewayId) {
        service.createRoute(REGION, tableId, destination, null, null, gatewayId, natGatewayId, null, null);
    }

    private List<VpcRoutes.Entry> resolved(String programmedFor, boolean blackholes) {
        return VpcRoutes.resolve(programmedFor, ACCOUNT, REGION, tables(), service, blackholes);
    }

    private List<RouteTable> tables() {
        return service.describeRouteTables(REGION, List.of(tableId), Map.of());
    }

    private static EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        return config;
    }
}
