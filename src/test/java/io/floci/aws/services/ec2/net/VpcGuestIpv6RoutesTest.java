package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.Route;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcGuestIpv6RoutesTest {
    private static final String OWN = "2600:1f18:0:a600::/56";

    @Test
    void theMostSpecificRouteComesFirstWhateverItsTarget() {
        VpcGuestIpv6Routes routes = routes(List.of(OWN), List.of(route("::/0", "igw-1", null, "active"),
                route("2600:1f18:0:b600::/56", null, "eigw-1", "active"),
                route("2600:1f18:0:b600::/64", "igw-1", null, "blackhole")));
        assertEquals(List.of("2600:1f18:0:b600::/64=NONE", "2600:1f18:0:b600::/56=EGRESS_ONLY", "::/0=INTERNET"),
                routes.ways().entrySet().stream().map(Map.Entry::toString).toList());

        String egress = egress(routes);
        inOrder(egress, "ip6 daddr != 2000::/3 counter drop", "ip6 daddr 2600:1f18:0:b600::/64 counter drop",
                "ip6 daddr 2600:1f18:0:b600::/56 ip6 saddr { " + OWN + " } ct direction original counter accept",
                "ip6 daddr ::/0 ip6 saddr { " + OWN + " } counter accept");
        String ingress = ingress(routes);
        inOrder(ingress, "ip6 saddr 2600:1f18:0:b600::/64 counter drop", "ip6 saddr 2600:1f18:0:b600::/56 counter drop",
                "ip6 saddr ::/0 ip6 daddr { " + OWN + " } counter accept", "meta nfproto ipv6 counter drop");
    }

    @Test
    void aGatewayThatIsNotTheVpcsOwnLeadsNowhere() {
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.NONE), ways(route("::/0", "igw-2", null, "active")));
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.NONE), ways(route("::/0", null, "eigw-2", "active")));
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.NONE), ways(route("::/0", null, "eigw-gone", "active")));
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.NONE), ways(route("::/0", "igw-1", null, null)));
        assertEquals(Map.of(), ways());
    }

    @Test
    void twoTargetsForTheSameBlockOpenNeither() {
        Route first = route(null, "igw-1", null, "active");
        first.setDestinationPrefixListId("pl-1");
        Route second = route(null, null, "eigw-1", "active");
        second.setDestinationPrefixListId("pl-2");
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.NONE), ways(first, second));
        assertEquals(Map.of("::/0", VpcGuestIpv6Routes.Way.EGRESS_ONLY),
                ways(first, route("::/0", null, "eigw-1", "active")), "a static route comes before a prefix list");
    }

    @Test
    void aPrivateBlockHasNoWayOutOrIn() {
        VpcGuestIpv6Routes routes = routes(List.of(), List.of(route("::/0", "igw-1", null, "active")));
        assertTrue(egress(routes).contains("ip6 daddr ::/0 counter drop"));
        assertTrue(ingress(routes).contains("ip6 saddr ::/0 counter drop"));
        assertFalse(ingress(routes).contains("ip6 saddr ::/0 ip6 daddr"));
        assertTrue(ingress(routes).contains("ip6 saddr { " + OWN + " } counter accept"), "its own VPC still reaches it");
    }

    @Test
    void aBlockThatTwoVpcsHaveIsClosedInBothDirections() {
        VpcGuestIpv6Routes routes = new VpcGuestIpv6Routes("eth1", List.of(OWN), List.of(), List.of(), List.of(OWN),
                ways(route("::/0", "igw-1", null, "active")));
        inOrder(egress(routes), "ip6 daddr { " + OWN + " } counter drop", "ip6 daddr ::/0 counter drop");
        inOrder(ingress(routes), "ip6 saddr { " + OWN + " } counter accept", "ip6 saddr { " + OWN + " } counter drop",
                "ip6 saddr ::/0 counter drop");
    }

    /** A node in another VPC answers from Docker's range, which is closed to the guest otherwise. */
    @Test
    void ofDockersRangeOnlyTheNodesGivenAreOpen() {
        VpcGuestIpv6Routes routes = new VpcGuestIpv6Routes("eth1", List.of(OWN), List.of(OWN), List.of("2001:db8:1::5/128"),
                List.of("2001:db8:1::/64"), ways(route("::/0", "igw-1", null, "active")));
        inOrder(egress(routes), "ip6 daddr { 2001:db8:1::/64 } counter drop", "ip6 daddr ::/0 ip6 saddr");
        inOrder(ingress(routes), "ip6 saddr { 2001:db8:1::5/128 } counter accept", "ct direction reply counter accept",
                "ip6 saddr { 2001:db8:1::/64 } counter drop", "ip6 saddr ::/0 ip6 daddr");
    }

    private static VpcGuestIpv6Routes routes(List<String> internet, List<Route> routes) {
        return new VpcGuestIpv6Routes("eth1", List.of(OWN), internet, List.of(), List.of(),
                ways(routes.toArray(Route[]::new)));
    }

    private static Map<String, VpcGuestIpv6Routes.Way> ways(Route... routes) {
        return VpcGuestIpv6Routes.ways("vpc-1",
                VpcRouteSelection.ipv6(List.of(routes), list -> List.of("::/0", "0.0.0.0/0")),
                List.of(internet("igw-1", "vpc-1"), internet("igw-2", "vpc-2")),
                List.of(egressOnly("eigw-1", "vpc-1"), egressOnly("eigw-2", "vpc-2")));
    }

    private static InternetGateway internet(String id, String vpc) {
        InternetGateway gateway = new InternetGateway();
        gateway.setInternetGatewayId(id);
        gateway.setAttachments(List.of(new InternetGatewayAttachment(vpc, "available")));
        return gateway;
    }

    private static EgressOnlyInternetGateway egressOnly(String id, String vpc) {
        EgressOnlyInternetGateway gateway = new EgressOnlyInternetGateway();
        gateway.setEgressOnlyInternetGatewayId(id);
        gateway.setAttachments(List.of(new InternetGatewayAttachment(vpc, "attached")));
        return gateway;
    }

    private static Route route(String block, String internet, String egressOnly, String state) {
        Route route = new Route();
        route.setDestinationIpv6CidrBlock(block);
        route.setGatewayId(internet);
        route.setEgressOnlyInternetGatewayId(egressOnly);
        route.setState(state);
        return route;
    }

    private static String egress(VpcGuestIpv6Routes routes) {
        StringBuilder rules = new StringBuilder();
        routes.appendEgress(rules);
        return rules.toString();
    }

    private static String ingress(VpcGuestIpv6Routes routes) {
        StringBuilder rules = new StringBuilder();
        routes.appendIngress(rules);
        return rules.toString();
    }

    private static void inOrder(String rules, String... parts) {
        int at = -1;
        for (String part : parts) {
            int next = rules.indexOf(part);
            assertTrue(next > at, part + " in " + rules);
            at = next;
        }
    }
}
