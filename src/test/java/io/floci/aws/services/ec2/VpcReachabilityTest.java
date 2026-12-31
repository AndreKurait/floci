package io.floci.aws.services.ec2;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ram.RamService;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link VpcReachability} over a real {@link Ec2Service}: workload VPC A, 10.61.0.0/16, and resource VPC B,
 * 10.62.0.0/16, each with two subnets of a route table of their own.
 */
class VpcReachabilityTest {

    private static final String ACCOUNT = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";
    private static final String PEER_REGION = "eu-west-1";

    private final VpcNetworkManager networks = mock(VpcNetworkManager.class);
    private final TransitGatewayRouters routers = mock(TransitGatewayRouters.class);
    private Ec2Service service;
    private VpcReachability reachability;
    private String vpcA;
    private String vpcB;
    private String subnetA1;
    private String subnetA2;
    private String subnetB1;
    private String subnetB2;
    private String tableA1;
    private String tableA2;
    private String tableB1;
    private String tableB2;

    @BeforeEach
    void setUp() {
        when(routers.enabled()).thenReturn(true);
        when(routers.ensure(anyString(), any())).thenReturn(true);
        service = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(ACCOUNT));
        service.setTransitGatewayRouters(routers);
        reachability = new VpcReachability(service, networks);
        vpcA = service.createVpc(REGION, "10.61.0.0/16", false).getVpcId();
        vpcB = service.createVpc(REGION, "10.62.0.0/16", false).getVpcId();
        subnetA1 = subnet(REGION, vpcA, "10.61.1.0/24");
        subnetA2 = subnet(REGION, vpcA, "10.61.2.0/24");
        subnetB1 = subnet(REGION, vpcB, "10.62.1.0/24");
        subnetB2 = subnet(REGION, vpcB, "10.62.2.0/24");
        tableA1 = table(REGION, vpcA, subnetA1);
        tableA2 = table(REGION, vpcA, subnetA2);
        tableB1 = table(REGION, vpcB, subnetB1);
        tableB2 = table(REGION, vpcB, subnetB2);
    }

    @Test
    void aPeeredVpcReachesOnlyFromAndToTheSubnetsThatRouteToEachOther() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        assertFalse(reaches("10.61.1.5", subnetB1), "no route back");

        route(tableB1, "10.61.0.0/16", pcx);

        assertTrue(reaches("10.61.1.5", subnetB1));
        assertFalse(reaches("10.61.2.5", subnetB1), "the workload's subnet has no route");
        assertFalse(reaches("10.61.1.5", subnetB2), "the resource's subnet has no route back");
        // One of the resource's subnets is enough: it has an address in each.
        assertTrue(reaches("10.61.1.5", subnetB2, subnetB1));
    }

    // Catches: a workload known by its VPC alone let through by a route only another subnet of its VPC has.
    @Test
    void whereASubnetIsNotKnownEverySubnetOfItsVpcMustRoute() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.0.0/16", pcx);
        assertFalse(reaches(null, subnetB1), "the workload's address is not known");
        assertFalse(reaches("10.61.9.5", subnetB1), "its address is in no subnet");
        assertFalse(reaches("10.61.1.5"), "the resource's subnets are not known");
        assertFalse(reaches("10.61.1.5", "subnet-gone"), "nor are they on file");

        route(tableA2, "10.62.0.0/16", pcx);
        assertTrue(reaches(null, subnetB1));
        assertTrue(reaches("10.61.9.5", subnetB1));

        route(tableB2, "10.61.0.0/16", pcx);
        assertTrue(reaches("10.61.1.5"));
        assertTrue(reaches(null));
        assertFalse(reaches("10.61.1.5", "subnet-gone"));
    }

    // With isolated address spaces a container's address on its VPC's Docker network is a transport one, which no route
    // names. Catches: a peered VPC's workloads all refused there, or let through by one subnet's route.
    @Test
    void anAddressOutsideItsVpcsRangeIsJudgedByEverySubnetOfItsVpc() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.1.0/24", pcx);
        route(tableA2, "10.62.0.0/16", pcx);
        assertFalse(reaches("172.30.0.5", subnetB1), "no route back to the second subnet");

        route(tableB1, "10.61.2.0/24", pcx);
        assertTrue(reaches("172.30.0.5", subnetB1));
    }

    // Catches: the VPC's main table taken for a subnet's that has a table of its own, the only one AWS follows.
    @Test
    void aRouteOnTheMainTableServesOnlySubnetsWithoutATableOfTheirOwn() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(mainTable(vpcB), "10.61.0.0/16", pcx);
        String unassociated = subnet(REGION, vpcB, "10.62.3.0/24");

        assertFalse(reaches("10.61.1.5", subnetB1));
        assertTrue(reaches("10.61.1.5", unassociated));
    }

    @Test
    void aConnectionThatIsNotActiveCarriesNothing() {
        String pending = service.createVpcPeeringConnection(REGION, vpcA, vpcB, null, REGION, List.of())
                .getVpcPeeringConnectionId();
        route(tableA1, "10.62.0.0/16", pending);
        route(tableB1, "10.61.0.0/16", pending);
        assertFalse(reaches("10.61.1.5", subnetB1));

        service.acceptVpcPeeringConnection(REGION, pending);
        assertTrue(reaches("10.61.1.5", subnetB1));

        service.deleteVpcPeeringConnection(REGION, pending);
        assertFalse(reaches("10.61.1.5", subnetB1));
    }

    // Catches: two peering connections crossed over a VPC between them, which AWS does not route.
    @Test
    void peeringIsNotTransitive() {
        String vpcC = service.createVpc(REGION, "10.63.0.0/16", false).getVpcId();
        String subnetC = subnet(REGION, vpcC, "10.63.1.0/24");
        String tableC = table(REGION, vpcC, subnetC);
        String aToB = peered(REGION, vpcA, REGION, vpcB);
        String bToC = peered(REGION, vpcB, REGION, vpcC);
        route(tableA1, "10.63.0.0/16", aToB);
        route(tableB1, "10.61.0.0/16", aToB);
        route(tableB1, "10.63.0.0/16", bToC);
        route(tableC, "10.61.0.0/16", bToC);

        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), place(vpcC, subnetC)));

        // Nor by one connection both name that is another pair's.
        service.deleteRoute(REGION, tableC, "10.61.0.0/16", null, null);
        String aToC = peered(REGION, vpcA, REGION, vpcC);
        route(tableC, "10.61.0.0/16", aToC);
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), place(vpcC, subnetC)));
    }

    // Catches: a more specific route that takes the resource's addresses, or the workload's, elsewhere overlooked.
    @Test
    void aMoreSpecificRouteElsewhereWins() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        String other = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.0.0/16", pcx);
        route(tableB2, "10.61.0.0/16", pcx);
        route(tableA1, "10.62.1.128/25", other);

        assertFalse(reaches("10.61.1.5", subnetB1), "half of the resource's subnet is sent another way");
        assertTrue(reaches("10.61.1.5", subnetB2));

        route(tableB2, "10.61.1.5/32", other);
        assertFalse(reaches("10.61.1.5", subnetB2));
        assertTrue(reaches("10.61.1.6", subnetB2));
    }

    @Test
    void aRouteToAPrefixListIsFollowed() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        String list = service.createManagedPrefixList(REGION, "to-b", "IPv4", 5,
                List.of(new PrefixListEntry("10.62.1.0/24", null)), List.of()).getPrefixListId();
        service.createRoute(REGION, tableA1, null, null, list, null, null, null, pcx);
        route(tableB1, "10.61.0.0/16", pcx);
        route(tableB2, "10.61.0.0/16", pcx);

        assertTrue(reaches("10.61.1.5", subnetB1));
        assertFalse(reaches("10.61.1.5", subnetB2));
    }

    @Test
    void aTableWithARouteToAPrefixListThatNoAccountHasReachesNothing() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableA2, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.0.0/16", pcx);
        service.createRoute(REGION, tableA1, null, null, "pl-0123456789abcdef0", null, null, null, pcx);

        assertFalse(reaches("10.61.1.5", subnetB1));
        assertTrue(reaches("10.61.2.5", subnetB1));
    }

    // Its containers have other addresses than the VPC declares, which no route of a peer's names.
    @Test
    void aVpcWhoseNetworkHasAnotherRangeIsNotReachedNorReaches() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.0.0/16", pcx);
        when(networks.isSubstituted(ACCOUNT, REGION, vpcB)).thenReturn(true);
        assertFalse(reaches("10.61.1.5", subnetB1));

        when(networks.isSubstituted(ACCOUNT, REGION, vpcB)).thenReturn(false);
        when(networks.isSubstituted(ACCOUNT, REGION, vpcA)).thenReturn(true);
        assertFalse(reaches("10.61.1.5", subnetB1));
    }

    @Test
    void anIpv6PeerAVpcNotOnFileAndTheVpcItselfReachNothing() {
        String pcx = peered(REGION, vpcA, REGION, vpcB);
        route(tableA1, "10.62.0.0/16", pcx);
        route(tableB1, "10.61.0.0/16", pcx);

        assertFalse(reaches("fd00::5", subnetB1));
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner("vpc-gone"), place(vpcB, subnetB1)));
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), place("vpc-gone", subnetB1)));
        assertFalse(reachability.reachesBothWays(ip("10.62.1.5"), owner(vpcB), place(vpcB, subnetB1)));
    }

    @Test
    void aVpcOfAnotherAccountAndRegionReachesOverItsPeeringConnection() {
        RequestContext context = new RequestContext();
        context.setAccountId(ACCOUNT);
        service = Ec2ServiceFixtures.mockModeService(context, mock(RamService.class));
        reachability = new VpcReachability(service, networks);
        String own = service.createVpc(REGION, "10.71.0.0/16", false).getVpcId();
        String ownSubnet = subnet(REGION, own, "10.71.1.0/24");
        String ownTable = table(REGION, own, ownSubnet);
        String stranger = "222222222222";
        context.setAccountId(stranger);
        String theirs = service.createVpc(PEER_REGION, "10.72.0.0/16", false).getVpcId();
        String theirSubnet = subnet(PEER_REGION, theirs, "10.72.1.0/24");
        String theirTable = table(PEER_REGION, theirs, theirSubnet);
        context.setAccountId(ACCOUNT);
        String pcx = service.createVpcPeeringConnection(REGION, own, theirs, stranger, PEER_REGION, List.of())
                .getVpcPeeringConnectionId();
        route(ownTable, "10.72.0.0/16", pcx);
        context.setAccountId(stranger);
        service.acceptVpcPeeringConnection(PEER_REGION, pcx);
        VpcNetworkOwner caller = new VpcNetworkOwner(stranger, PEER_REGION, theirs);
        VpcResource.Place target = place(own, ownSubnet);
        assertFalse(reachability.reachesBothWays(ip("10.72.1.5"), caller, target));

        service.createRoute(PEER_REGION, theirTable, "10.71.0.0/16", null, null, null, null, null, pcx);
        context.setAccountId("333333333333");

        assertTrue(reachability.reachesBothWays(ip("10.72.1.5"), caller, target));
        assertFalse(reachability.reachesBothWays(ip("10.72.1.5"), new VpcNetworkOwner(ACCOUNT, PEER_REGION, theirs),
                target), "the VPC is not that account's");
    }

    @Test
    void aTransitGatewayReachesWhenItCarriesBothWaysForTheWholeSubnet() throws Exception {
        String gateway = gateway(REGION);
        attach(REGION, gateway, vpcA, subnetA1);
        attach(REGION, gateway, vpcB, subnetB1);
        transitRoute(REGION, tableA1, "10.62.0.0/16", gateway);
        when(idleRouters().carriesBothWays(eq(gateway), eq(side(REGION, vpcA)), anyLong(), eq(side(REGION, vpcB)),
                anyLong())).thenReturn(true);
        assertFalse(reaches("10.61.1.5", subnetB1), "no route back");

        transitRoute(REGION, tableB1, "10.61.0.0/16", gateway);
        assertTrue(reaches("10.61.1.5", subnetB1));

        // Its tables send the end of the resource's subnet elsewhere.
        when(idleRouters().carriesBothWays(eq(gateway), any(), anyLong(), any(), eq(address("10.62.1.255"))))
                .thenReturn(false);
        assertFalse(reaches("10.61.1.5", subnetB1));
    }

    @Test
    void twoTransitGatewaysReachOverTheirPeeringAlone() throws Exception {
        String vpcC = service.createVpc(PEER_REGION, "10.63.0.0/16", false).getVpcId();
        String subnetC = subnet(PEER_REGION, vpcC, "10.63.1.0/24");
        String tableC = table(PEER_REGION, vpcC, subnetC);
        String near = gateway(REGION);
        String far = gateway(PEER_REGION);
        attach(REGION, near, vpcA, subnetA1);
        attach(PEER_REGION, far, vpcC, subnetC);
        transitRoute(REGION, tableA1, "10.63.0.0/16", near);
        transitRoute(PEER_REGION, tableC, "10.61.0.0/16", far);
        when(idleRouters().carriesBothWaysOverPeering(anyString(), any(), anyLong(), anyString(), anyString(), any(),
                anyLong())).thenReturn(true);
        VpcResource.Place target = new VpcResource.Place(new VpcNetworkOwner(ACCOUNT, PEER_REGION, vpcC),
                List.of(subnetC));
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), target), "not peered");

        String attachment = service.createTransitGatewayPeeringAttachment(REGION, near, far, ACCOUNT, PEER_REGION,
                null, List.of()).getTransitGatewayAttachmentId();
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), target), "not accepted");

        service.acceptTransitGatewayPeeringAttachment(PEER_REGION, attachment);
        assertTrue(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), target));
        verify(routers).carriesBothWaysOverPeering(near, side(REGION, vpcA), address("10.61.1.5"), attachment, far,
                side(PEER_REGION, vpcC), address("10.63.1.0"));

        when(idleRouters().carriesBothWaysOverPeering(anyString(), any(), anyLong(), anyString(), anyString(), any(),
                anyLong())).thenReturn(false);
        assertFalse(reachability.reachesBothWays(ip("10.61.1.5"), owner(vpcA), target));
    }

    // Catches: with EC2 off or mocked nothing created the manager that tells the VPC of a Docker network, and every
    // peer a listener could not place was refused.
    @Test
    void startupCreatesTheManagerThatTellsTheNetworksVpcs() {
        reachability.onStart(new StartupEvent());

        verify(networks).enabled();
    }

    /**
     * The routers to stub, once the updates queued so far have run. An update calls them on a thread of its own, and
     * Mockito would stub that call when it comes between the one to stub and its answer.
     */
    private TransitGatewayRouters idleRouters() throws Exception {
        service.awaitRouterUpdates();
        return routers;
    }

    private boolean reaches(String peer, String... subnetIds) {
        return reachability.reachesBothWays(peer == null ? null : ip(peer), owner(vpcA), place(vpcB, subnetIds));
    }

    private String subnet(String region, String vpc, String cidr) {
        return service.createSubnet(region, vpc, cidr, region + "a").getSubnetId();
    }

    private String table(String region, String vpc, String subnet) {
        String table = service.createRouteTable(region, vpc).getRouteTableId();
        service.associateRouteTable(region, table, subnet);
        return table;
    }

    private String mainTable(String vpc) {
        return service.describeRouteTables(REGION, List.of(), Map.of("vpc-id", List.of(vpc),
                "association.main", List.of("true"))).getFirst().getRouteTableId();
    }

    private String peered(String region, String vpc, String peerRegion, String peerVpc) {
        String pcx = service.createVpcPeeringConnection(region, vpc, peerVpc, null, peerRegion, List.of())
                .getVpcPeeringConnectionId();
        service.acceptVpcPeeringConnection(peerRegion, pcx);
        return pcx;
    }

    private void route(String table, String cidr, String peering) {
        service.createRoute(REGION, table, cidr, null, null, null, null, null, peering);
    }

    private void transitRoute(String region, String table, String cidr, String gateway) {
        service.createRoute(region, table, cidr, null, null, null, null, null, null, null, null, gateway);
    }

    private String gateway(String region) {
        return service.createTransitGateway(region, "hub", null, List.of()).getTransitGatewayId();
    }

    private void attach(String region, String gateway, String vpc, String subnet) {
        service.createTransitGatewayVpcAttachment(region, gateway, vpc, List.of(subnet), null, List.of());
    }

    private static VpcResource.Place place(String vpc, String... subnetIds) {
        return new VpcResource.Place(owner(vpc), Arrays.asList(subnetIds));
    }

    private static VpcNetworkOwner owner(String vpc) {
        return new VpcNetworkOwner(ACCOUNT, REGION, vpc);
    }

    private static VpcRouters.Side side(String region, String vpc) {
        return new VpcRouters.Side(ACCOUNT, region, vpc);
    }

    private static long address(String literal) {
        long value = 0;
        for (byte part : ip(literal).getAddress()) {
            value = value << 8 | part & 0xff;
        }
        return value;
    }

    private static InetAddress ip(String literal) {
        return InetAddress.ofLiteral(literal);
    }
}
