package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class VpcFrontendIngressTest {
    @Test
    void ipv6UsesOnlyTheListeningSocketAndItsSubnetInternetReturnRoute() {
        Route internet = route(null, "igw");
        internet.setDestinationIpv6CidrBlock("::/0");
        Route specific = route(null, "igw");
        specific.setDestinationIpv6CidrBlock("fd11:2::/64");
        specific.setState("blackhole");
        VpcFrontendIngress.Ipv6 decisions = VpcFrontendIngress.Ipv6.fromRoutes("fd22::42", "vpc",
                ipv6(internet, specific), List.of(gateway("vpc")), null);
        VpcFrontendIngress frontend = new VpcFrontendIngress("192.0.2.10", "eth0", Set.of(443), List.of(), decisions);
        StringBuilder rules = new StringBuilder();
        frontend.appendIngress(rules);
        frontend.appendReply(rules);
        String script = rules.toString();
        String socket = "ip6 daddr fd22::42 tcp dport { 443 } ip6 saddr ";
        assertTrue(script.contains(socket + "fd11:2::/64 counter drop"));
        assertTrue(script.contains(socket + "::/0 counter accept"));
        assertTrue(script.indexOf(socket + "fd11:2::/64") < script.indexOf(socket + "::/0"));
        assertTrue(script.contains("ct original ip6 daddr fd22::42 ct original proto-dst { 443 } ip6 daddr ::/0 counter accept"));
        assertTrue(script.contains("ingress iifname \"eth0\" ip6 daddr fd22::42 counter drop"));
        assertTrue(VpcFrontendIngress.Ipv6.fromRoutes("fd22::42", "vpc", ipv6(internet), List.of(gateway("other")),
                null).prefixes().containsValue(false));
    }

    @Test
    void theVpcInterfaceServesTheLoadBalancersOwnVpcWithoutAnInternetGateway() {
        VpcFrontendIngress.Ipv6 decisions = VpcFrontendIngress.Ipv6.fromRoutes("fd22::42", "vpc",
                ipv6(ipv6Route("::/0", "igw"), ipv6Route("2600:1f18:a::/56", "local")), List.of(gateway("vpc")),
                "eth1");
        StringBuilder rules = new StringBuilder();
        VpcFrontendIngress frontend = new VpcFrontendIngress("192.0.2.10", "eth0", Set.of(443), List.of(), decisions);
        frontend.appendIngress(rules);
        frontend.appendReply(rules);
        String script = rules.toString();
        String arriving = "ingress iifname \"%s\" ip6 daddr fd22::42 tcp dport { 443 } ip6 saddr %s counter %s\n";
        assertTrue(script.contains(arriving.formatted("eth0", "2600:1f18:a::/56", "drop")), script);
        assertTrue(script.contains(arriving.formatted("eth1", "2600:1f18:a::/56", "accept")), script);
        assertTrue(script.contains(arriving.formatted("eth1", "::/0", "accept")), script);
        assertTrue(script.contains("ingress iifname \"eth1\" ip6 daddr fd22::42 counter drop"), script);
        assertTrue(script.contains("egress oifname \"eth1\" meta l4proto tcp ct direction reply ct original"
                + " ip6 daddr fd22::42 ct original proto-dst { 443 } ip6 daddr ::/0 counter accept"), script);
    }

    @Test
    void theMostSpecificIpv6RouteDecidesWhetherAClientReachesANode() {
        Route internet = ipv6Route("::/0", "igw");
        assertTrue(reaches(internet));
        assertFalse(reaches());
        assertFalse(reaches(route("0.0.0.0/0", "igw")), "an IPv4 route");
        assertFalse(reaches(ipv6Route("::/0", "detached")));
        assertFalse(reaches(internet, ipv6Route("fd22::/16", "local")));
        assertTrue(reaches(internet, ipv6Route("fd23::/16", "local")));
        Route gone = ipv6Route("fd22::/16", "igw");
        gone.setState("blackhole");
        assertFalse(reaches(internet, gone));
        Route egressOnly = ipv6Route("::/0", null);
        egressOnly.setEgressOnlyInternetGatewayId("eigw");
        assertTrue(reaches(egressOnly));
    }

    private static boolean reaches(Route... routes) {
        EgressOnlyInternetGateway egressOnly = new EgressOnlyInternetGateway();
        egressOnly.setEgressOnlyInternetGatewayId("eigw");
        egressOnly.setAttachments(List.of(new InternetGatewayAttachment("vpc", "attached")));
        return VpcFrontendIngress.Ipv6.reaches("fd22::42", "vpc", ipv6(routes), List.of(gateway("vpc")),
                List.of(egressOnly));
    }

    private static Map<String, Route> ipv6(Route... routes) {
        return VpcRouteSelection.ipv6(List.of(routes), id -> List.of());
    }

    private static Route ipv6Route(String destination, String gateway) {
        Route route = route(null, gateway);
        route.setDestinationIpv6CidrBlock(destination);
        return route;
    }

    @Test
    void moreSpecificBlackholeAndLocalRoutesPrecedeTheInternetDefault() {
        Route blocked = route("192.0.2.0/24", "igw");
        blocked.setState("blackhole");
        List<VpcFrontendIngress.Decision> decisions = decisions(
                route("0.0.0.0/0", "igw"), blocked, route("10.0.0.0/16", "local"));
        VpcFrontendIngress frontend = new VpcFrontendIngress("240.0.0.2", "eth2", Set.of(443), decisions);
        assertEquals(List.of(
                new VpcFrontendIngress.Decision(VpcRouteSelection.cidr("192.0.2.0/24"), false),
                new VpcFrontendIngress.Decision(VpcRouteSelection.cidr("10.0.0.0/16"), false),
                new VpcFrontendIngress.Decision(VpcRouteSelection.cidr("0.0.0.0/0"), true)), frontend.routes());
    }

    @Test
    void aNatRouteCannotAdmitAnInternetFrontend() {
        Route nat = route("0.0.0.0/0", null);
        nat.setNatGatewayId("nat");
        assertFalse(decisions(nat).getFirst().internet());
    }

    @Test
    void anInternetGatewayMustRemainAttachedToTheFrontendVpc() {
        Route internet = route("0.0.0.0/0", "igw");
        InternetGateway gateway = gateway("other-vpc");
        List<VpcRouteSelection.Entry> entries = entries(internet);
        assertFalse(VpcFrontendIngress.decisions("vpc", entries, List.of(gateway)).getFirst().internet());
        gateway.getAttachments().getFirst().setVpcId("vpc");
        assertTrue(VpcFrontendIngress.decisions("vpc", entries, List.of(gateway)).getFirst().internet());
        gateway.getAttachments().getFirst().setState("detached");
        assertFalse(VpcFrontendIngress.decisions("vpc", entries, List.of(gateway)).getFirst().internet());
    }

    @Test
    void equalPrefixAmbiguityIsRejectedEvenUnderAMoreSpecificRoute() {
        assertEquals(List.of(new VpcFrontendIngress.Decision(VpcRouteSelection.cidr("0.0.0.0/1"), true),
                        new VpcFrontendIngress.Decision(VpcRouteSelection.cidr("0.0.0.0/0"), false)),
                decisions(route("0.0.0.0/0", "igw"), route("0.0.0.0/0", "other-igw"), route("0.0.0.0/1", "igw")));
        assertEquals(1, decisions(route("0.0.0.0/0", "igw"), route("0.0.0.0/0", "igw")).size());
    }

    @Test
    void onlyTheOwnedDestinationAndPublishedPortsGetReplyAdmission() {
        VpcFrontendIngress frontend = new VpcFrontendIngress("240.0.0.2", "eth2", Set.of(443, 80),
                decisions(route("0.0.0.0/0", "igw")));
        StringBuilder rules = new StringBuilder();
        frontend.appendIngress(rules);
        frontend.appendReply(rules);
        assertTrue(rules.toString().contains("iifname \"eth2\" ip daddr 240.0.0.2 tcp dport { 80, 443 }"));
        assertTrue(rules.toString().contains("ct direction reply ct original ip daddr 240.0.0.2"
                + " ct original proto-dst { 80, 443 } ip daddr 0.0.0.0/0 counter accept"));
        assertTrue(rules.toString().contains("ingress iifname \"eth2\" ip daddr 240.0.0.2 counter drop"));
    }

    @Test
    void withdrawingAllPortsRetainsTheTransportDenial() {
        VpcFrontendIngress frontend = new VpcFrontendIngress("240.0.0.2", "eth2", Set.of(),
                decisions(route("0.0.0.0/0", "igw")));
        StringBuilder rules = new StringBuilder();
        frontend.appendIngress(rules);
        frontend.appendReply(rules);
        assertFalse(rules.toString().contains("accept"));
        assertTrue(rules.toString().contains("ip daddr 240.0.0.2 counter drop"));
        assertTrue(rules.toString().contains("ct original ip daddr 240.0.0.2 counter drop"));
        assertFalse(rules.toString().contains("{  }"));
    }

    @Test
    void publishedPortsAreCopiedAndConfigurationCannotInjectCommands() {
        Set<Integer> ports = new HashSet<>(Set.of(443));
        VpcFrontendIngress frontend = new VpcFrontendIngress("240.0.0.2", "eth2", ports, List.of());
        ports.clear();
        assertEquals(Set.of(443), frontend.ports());
        assertThrows(IllegalArgumentException.class,
                () -> new VpcFrontendIngress("host.example.test", "eth2", Set.of(443), List.of()));
        assertThrows(IllegalArgumentException.class,
                () -> new VpcFrontendIngress("240.0.0.2", "eth2; true", Set.of(443), List.of()));
        assertThrows(IllegalArgumentException.class, () -> VpcFrontendIngress.checkedPorts(Set.of(0)));
        assertThrows(IllegalArgumentException.class, () -> VpcFrontendIngress.checkedPorts(Set.of(65536)));
    }

    private static List<VpcFrontendIngress.Decision> decisions(Route... routes) {
        return VpcFrontendIngress.decisions("vpc", entries(routes), List.of(gateway("vpc")));
    }

    private static List<VpcRouteSelection.Entry> entries(Route... routes) {
        RouteTableAssociation main = new RouteTableAssociation();
        main.setMain(true);
        RouteTable table = new RouteTable();
        table.setVpcId("vpc");
        table.setRoutes(List.of(routes));
        table.setAssociations(List.of(main));
        return VpcRouteSelection.entries("vpc", "subnet", List.of(table), id -> List.of());
    }

    private static Route route(String cidr, String gateway) {
        return new Route(cidr, gateway, "CreateRoute");
    }

    private static InternetGateway gateway(String vpc) {
        InternetGateway gateway = new InternetGateway();
        gateway.setInternetGatewayId("igw");
        gateway.getAttachments().add(new InternetGatewayAttachment(vpc, "available"));
        return gateway;
    }
}
