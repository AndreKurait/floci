package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.InternetGatewayAttachment;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NatGatewayAddress;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VpcRouteSelectionTest {
    @Test
    void explicitSubnetAssociationReplacesMainUntilDisassociated() {
        Route mainRoute = route("0.0.0.0/0", "igw-main");
        Route explicitRoute = route("0.0.0.0/0", "igw-explicit");
        RouteTable main = table("vpc-own", null, mainRoute);
        RouteTable explicit = table("vpc-own", "subnet-own", explicitRoute);
        RouteTable foreign = table("vpc-other", "subnet-own", route("198.51.100.7/32", "igw-foreign"));
        List<RouteTable> tables = List.of(main, foreign, explicit);
        assertSame(explicitRoute, selected(tables));
        explicit.getAssociations().getFirst().setAssociationState("disassociated");
        assertSame(mainRoute, selected(tables));
        assertTrue(VpcRouteSelection.entries("vpc-missing", "subnet-own", tables, ignored -> List.of()).isEmpty());
    }

    /** Neither table's routes are certain to be the subnet's, nor are the main table's. */
    @Test
    void aSubnetWithTwoTablesHasNoRouteUntilOneIsTakenAway() {
        Route everywhere = route("0.0.0.0/0", "igw-main");
        RouteTable first = table("vpc-own", "subnet-own", everywhere);
        first.setRouteTableId("rtb-1");
        RouteTable second = table("vpc-own", "subnet-own", everywhere);
        second.setRouteTableId("rtb-2");
        VpcEndpoint s3 = new VpcEndpoint();
        s3.setVpcEndpointType("Gateway");
        s3.setState("available");
        s3.setVpcId("vpc-own");
        s3.setServiceName("com.amazonaws.us-east-1.s3");
        s3.setRouteTableIds(List.of("rtb-1", "rtb-2"));
        List<RouteTable> tables = new ArrayList<>(List.of(table("vpc-own", null, everywhere), first, second));
        Function<String, List<String>> none = id -> null;
        Cidr4 range = VpcRouteSelection.cidr("192.0.2.0/24");

        assertEquals("it has the route tables rtb-1, rtb-2",
                VpcRouteSelection.unreadable("vpc-own", "subnet-own", tables, none).orElseThrow());
        assertEquals(List.of(), VpcRouteSelection.subnetRoutes("vpc-own", "subnet-own", tables));
        assertTrue(VpcRouteSelection.toAll(range, "vpc-own", "subnet-own", tables, none).isEmpty());
        assertTrue(VpcRouteSelection.onlyWayOut(range, "vpc-own", "subnet-own", tables).isEmpty());
        assertEquals(Set.of(), VpcRouteSelection.gatewayServices("us-east-1", "vpc-own", "subnet-own", tables,
                List.of(s3)));
        assertTrue(VpcRouteSelection.unreadable("vpc-own", "subnet-other", tables, none).isEmpty());

        tables.remove(second);
        assertTrue(VpcRouteSelection.unreadable("vpc-own", "subnet-own", tables, none).isEmpty());
        assertSame(everywhere, selected(tables));
        assertEquals(Set.of("s3"), VpcRouteSelection.gatewayServices("us-east-1", "vpc-own", "subnet-own", tables,
                List.of(s3)));
    }

    @Test
    void aMoreSpecificBlackholeDoesNotFallThroughToTheDefaultRoute() {
        Route internet = route("0.0.0.0/0", "igw-main");
        Route blocked = route("198.51.100.0/24", "igw-deleted");
        blocked.setState("blackhole");
        assertSame(blocked, selected(List.of(table("vpc-own", null, internet, blocked))));
        assertFalse(VpcRouteSelection.internet(blocked, "vpc-own", List.of(gateway("igw-deleted", "vpc-own"))));
    }

    // Catches: an active, less specific route taken where part of the range is dropped or sent to another target.
    @Test
    void aRouteToAWholeRangeIsTheMostSpecificThatHoldsItUnlessPartOfItGoesElsewhere() {
        Route internet = route("0.0.0.0/0", "igw-main");
        Route transit = transitRoute("active");
        transit.setDestinationCidrBlock("10.62.0.0/16");
        Route part = route("10.62.1.128/25", "igw-main");
        RouteTable table = table("vpc-own", null, internet, transit, part);

        assertSame(transit, toAll(table, "10.62.2.0/24"));
        assertSame(transit, toAll(table, "10.62.1.0/25"));
        assertSame(part, toAll(table, "10.62.1.200/32"));
        assertSame(internet, toAll(table, "10.63.0.0/16"));
        assertNull(toAll(table, "10.62.1.0/24"), "half of it goes to the internet gateway");
        assertNull(toAll(table, "10.62.0.0/15"), "half of it goes to the transit gateway");

        Route same = transitRoute("active");
        same.setDestinationCidrBlock("10.62.1.128/25");
        assertSame(transit, toAll(table("vpc-own", null, transit, same), "10.62.1.0/24"));

        transit.setState("blackhole");
        assertNull(toAll(table, "10.62.2.0/24"));
    }

    private static Route toAll(RouteTable table, String range) {
        return VpcRouteSelection.toAll(VpcRouteSelection.cidr(range), "vpc-own", "subnet-own", List.of(table),
                ignored -> List.of()).orElse(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "blackhole"})
    void metadataOnlyTransitGatewayRoutesDoNotShadowInternetRoutes(String state) {
        Route internet = route("0.0.0.0/0", "igw-main");
        Route transit = transitRoute(state);
        RouteTable table = table("vpc-own", null, internet, transit);

        Route selected = selected(List.of(table));

        assertSame(internet, selected);
        assertTrue(VpcRouteSelection.internet(selected, "vpc-own", List.of(gateway("igw-main", "vpc-own"))));
        assertTrue(table.getRoutes().contains(transit));
        assertEquals("tgw-metadata", transit.getTransitGatewayId());
        assertEquals(state, transit.getState());
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "blackhole"})
    void metadataOnlyTransitGatewayRoutesDoNotShadowNatRoutes(String state) {
        Route internet = natRoute();
        Route transit = transitRoute(state);
        RouteTable table = table("vpc-own", null, internet, transit);
        NatGateway gateway = nat();

        Route selected = selected(List.of(table));

        assertSame(internet, selected);
        assertSame(gateway, VpcRouteSelection.nat(selected, "vpc-own", List.of(gateway)).orElseThrow());
        assertTrue(table.getRoutes().contains(transit));
    }

    @Test
    void metadataOnlyTransitGatewayPrefixListsDoNotTriggerNativeLookups() {
        Route internet = route("0.0.0.0/0", "igw-main");
        Route transit = transitRoute("active");
        transit.setDestinationCidrBlock(null);
        transit.setDestinationPrefixListId("pl-metadata");
        RouteTable table = table("vpc-own", null, internet, transit);
        AtomicInteger lookups = new AtomicInteger();

        List<VpcRouteSelection.Entry> entries = VpcRouteSelection.entries(
                "vpc-own", "subnet-own", List.of(table), prefix -> {
                    lookups.incrementAndGet();
                    return List.of("198.51.100.7/32");
                });

        assertEquals(0, lookups.get());
        assertSame(internet, VpcRouteSelection.to("198.51.100.7", entries).orElseThrow());
        assertTrue(table.getRoutes().contains(transit));
    }

    @Test
    void ambiguousAssociationsAndEqualPrefixTargetsFailClosed() {
        RouteTable first = table("vpc-own", null, route("0.0.0.0/0", "igw-one"));
        RouteTable second = table("vpc-own", null, route("0.0.0.0/0", "igw-two"));
        assertTrue(VpcRouteSelection.unreadable("vpc-own", "subnet-own", List.of(first, second), id -> null)
                .isPresent());
        assertEquals(List.of(), VpcRouteSelection.entries("vpc-own", "subnet-own", List.of(first, second), id -> null));
        first.getRoutes().addAll(second.getRoutes());
        Route none = selected(List.of(first));
        assertTrue(VpcRouteSelection.undecided(none));
        assertFalse(VpcRouteSelection.internet(none, "vpc-own",
                List.of(gateway("igw-one", "vpc-own"), gateway("igw-two", "vpc-own"))));
        assertNull(toAll(first, "198.51.100.0/24"));
    }

    // Catches: an order by the place in the table, or one that only one of the two families follows.
    @Test
    void aStaticRouteComesBeforeOneByAPrefixListAndThatBeforeAPropagatedOne() {
        Route propagated = both("vgw", "EnableVgwRoutePropagation");
        Route listed = listed("pl-1", "igw-listed");
        Route fixed = both("igw-static", "CreateRoute");
        for (List<Route> order : List.of(List.of(propagated, listed, fixed), List.of(fixed, listed, propagated))) {
            assertEquals(List.of(fixed, fixed), chosen(order));
        }
        for (List<Route> order : List.of(List.of(propagated, listed), List.of(listed, propagated))) {
            assertEquals(List.of(listed, listed), chosen(order));
        }
        fixed.setState("blackhole");
        assertEquals(List.of(fixed, fixed), chosen(List.of(listed, fixed)), "a blackhole keeps its place");
    }

    @Test
    void twoPrefixListsWithDifferentTargetsCloseTheirBlockUnlessAStaticRouteNamesIt() {
        Route first = listed("pl-1", "igw-one");
        Route second = listed("pl-2", "igw-two");
        Route same = listed("pl-3", "igw-one");
        chosen(List.of(first, second, same)).forEach(route -> assertTrue(VpcRouteSelection.undecided(route)));
        assertEquals(List.of(first, first), chosen(List.of(first, same)));
        Route fixed = both("igw-static", "CreateRoute");
        assertEquals(List.of(fixed, fixed), chosen(List.of(first, second, fixed)));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"office,-,-", "10.0.0.0/33,-,-", "2001:db8::/32,-,-", "-,2001:db8::/129,-",
            "-,10.0.0.0/8,-", "10.0.0.0/8,2001:db8::1,-", "-,-,pl-gone", "-,-,pl-bad4", "-,-,pl-bad6", "-,-,pl-none"})
    void aTableWithARouteThatLeadsNobodyKnowsWhereLeadsNothingToAll(String ipv4, String ipv6, String prefixList) {
        Map<String, List<String>> held = Map.of("pl-empty", List.of(),
                "pl-both", List.of("10.0.0.0/8", "2001:db8::/32"),
                "pl-bad4", List.of("10.0.0.0/8", "10.0.0.0"), "pl-bad6", List.of("2001:db8::/32", "2001:db8::/129"),
                "pl-none", Arrays.asList("10.0.0.0/8", null));
        List<Route> known = List.of(route("0.0.0.0/0", "igw-main"), both("igw-main", "CreateRoute"),
                listed("pl-empty", "igw-main"), listed("pl-both", "igw-main"), new Route());
        assertTrue(unreadable(known, held).isEmpty());
        Route lost = route(ipv4, null);
        lost.setDestinationIpv6CidrBlock(ipv6);
        lost.setDestinationPrefixListId(prefixList);
        lost.setTransitGatewayId("tgw-any");
        List<Route> routes = Stream.concat(known.stream(), Stream.of(lost)).toList();

        assertEquals("its route table has a route to " + Stream.of(ipv4, ipv6, prefixList).filter(Objects::nonNull)
                .collect(Collectors.joining(", ")) + ", which is no CIDR block and no prefix list of CIDR blocks that"
                + " an account has", unreadable(routes, held).orElseThrow());
        Cidr4 range = VpcRouteSelection.cidr("192.0.2.0/24");
        assertTrue(VpcRouteSelection.toAll(range, "vpc-own", "subnet-own",
                List.of(table("vpc-own", null, known.toArray(Route[]::new))), held::get).isPresent());
        assertTrue(VpcRouteSelection.toAll(range, "vpc-own", "subnet-own",
                List.of(table("vpc-own", null, routes.toArray(Route[]::new))), held::get).isEmpty());
    }

    /** The other members of a route have the last word on where it leads, as if the empty one were not there. */
    @Test
    void anEmptyDestinationOfAStoredRouteIsNone() {
        List<Route> stored = List.of(stored("", "", "pl-both"), stored(" ", null, "pl-both"),
                stored("10.0.0.0/8", "", ""), stored("", "2001:db8::/32", ""), stored("", "", ""));

        assertTrue(unreadable(stored, Map.of("pl-both", List.of("10.0.0.0/8", "2001:db8::/32"))).isEmpty());
        assertEquals(Arrays.asList(null, null, "10.0.0.0/8", null, null),
                stored.stream().map(Route::getDestinationCidrBlock).toList());
        assertEquals(Arrays.asList(null, null, null, "2001:db8::/32", null),
                stored.stream().map(Route::getDestinationIpv6CidrBlock).toList());
        assertEquals(Arrays.asList("pl-both", "pl-both", null, null, null),
                stored.stream().map(Route::getDestinationPrefixListId).toList());
    }

    private static Route stored(String ipv4, String ipv6, String prefixList) {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        return mapper.convertValue(mapper.createObjectNode().put("destinationCidrBlock", ipv4)
                .put("destinationIpv6CidrBlock", ipv6).put("destinationPrefixListId", prefixList), Route.class);
    }

    private Optional<String> unreadable(List<Route> routes, Map<String, List<String>> prefixLists) {
        return VpcRouteSelection.unreadable("vpc-own", "subnet-own",
                List.of(table("vpc-own", null, routes.toArray(Route[]::new))), prefixLists::get);
    }

    /** The routes taken to 198.51.100.0/24 and to 2001:db8::/32, the blocks of each route and of each prefix list. */
    private List<Route> chosen(List<Route> routes) {
        Function<String, List<String>> prefixLists = id -> List.of("198.51.100.0/24", "2001:DB8:0::/32");
        List<VpcRouteSelection.Entry> entries = VpcRouteSelection.entries("vpc-own", "subnet-own",
                List.of(table("vpc-own", null, routes.toArray(Route[]::new))), prefixLists);
        Map<String, Route> ipv6 = VpcRouteSelection.ipv6(routes, prefixLists);
        assertEquals(List.of("198.51.100.0/24"),
                entries.stream().map(entry -> entry.destination().toString()).toList());
        assertEquals(Set.of("2001:db8::/32"), ipv6.keySet());
        return List.of(entries.getFirst().route(), ipv6.get("2001:db8::/32"));
    }

    private Route both(String target, String origin) {
        Route route = new Route("198.51.100.0/24", target, origin);
        route.setDestinationIpv6CidrBlock("2001:db8::/32");
        return route;
    }

    private Route listed(String prefixList, String target) {
        Route route = route(null, target);
        route.setDestinationPrefixListId(prefixList);
        return route;
    }

    @Test
    void prefixListDestinationsParticipateInLongestPrefixSelection() {
        Route prefix = new Route();
        prefix.setDestinationPrefixListId("pl-local");
        prefix.setGatewayId("vpce-service");
        RouteTable table = table("vpc-own", null, route("0.0.0.0/0", "igw-main"), prefix);
        List<VpcRouteSelection.Entry> entries = VpcRouteSelection.entries("vpc-own", "subnet-own", List.of(table),
                id -> {
                    assertEquals("pl-local", id);
                    return List.of("198.51.100.0/24", "2001:db8::/32");
                });
        assertSame(prefix, VpcRouteSelection.to("198.51.100.7", entries).orElseThrow());
        assertEquals("igw-main", VpcRouteSelection.to("192.0.2.1", entries).orElseThrow().getGatewayId());
    }

    @Test
    void internetRoutingRequiresAnAttachmentToTheSameVpc() {
        Route route = route("0.0.0.0/0", "igw-main");
        assertFalse(VpcRouteSelection.internet(route, "vpc-own", List.of(gateway("igw-main", "vpc-other"))));
        InternetGateway gateway = gateway("igw-main", "vpc-own");
        assertTrue(VpcRouteSelection.internet(route, "vpc-own", List.of(gateway)));
        gateway.getAttachments().getFirst().setState("detached");
        assertFalse(VpcRouteSelection.internet(route, "vpc-own", List.of(gateway)));
        route.setNatGatewayId("nat-ambiguous");
        assertFalse(VpcRouteSelection.internet(route, "vpc-own", List.of(gateway("igw-main", "vpc-own"))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pending", "failed", "deleting", "deleted"})
    void unavailableNatGatewaysDoNotAdmitRoutes(String state) {
        NatGateway gateway = nat();
        gateway.setState(state);
        assertTrue(VpcRouteSelection.nat(natRoute(), "vpc-own", List.of(gateway)).isEmpty());
    }

    @Test
    void natRequiresTheOwningVpcAndAnActualPublicAddress() {
        NatGateway gateway = nat();
        assertSame(gateway, VpcRouteSelection.nat(natRoute(), "vpc-own", List.of(gateway)).orElseThrow());
        assertTrue(VpcRouteSelection.nat(natRoute(), "vpc-other", List.of(gateway)).isEmpty());
        gateway.setConnectivityType("private");
        assertTrue(VpcRouteSelection.nat(natRoute(), "vpc-own", List.of(gateway)).isEmpty());
        gateway.setConnectivityType("public");
        gateway.getNatGatewayAddresses().getFirst().setPublicIp(null);
        assertTrue(VpcRouteSelection.nat(natRoute(), "vpc-own", List.of(gateway)).isEmpty());
    }

    private Route selected(List<RouteTable> tables) {
        return VpcRouteSelection.to("198.51.100.7",
                VpcRouteSelection.entries("vpc-own", "subnet-own", tables, ignored -> List.of())).orElseThrow();
    }

    private RouteTable table(String vpc, String subnet, Route... routes) {
        RouteTable table = new RouteTable();
        table.setVpcId(vpc);
        table.setRoutes(new ArrayList<>(List.of(routes)));
        RouteTableAssociation association = new RouteTableAssociation();
        association.setMain(subnet == null);
        association.setSubnetId(subnet);
        table.getAssociations().add(association);
        return table;
    }

    private Route route(String destination, String target) {
        return new Route(destination, target, "CreateRoute");
    }

    private Route natRoute() {
        Route route = route("0.0.0.0/0", null);
        route.setNatGatewayId("nat-own");
        return route;
    }

    private Route transitRoute(String state) {
        Route route = route("198.51.100.7/32", null);
        route.setTransitGatewayId("tgw-metadata");
        route.setState(state);
        return route;
    }

    private NatGateway nat() {
        NatGateway gateway = new NatGateway();
        gateway.setNatGatewayId("nat-own");
        gateway.setVpcId("vpc-own");
        NatGatewayAddress address = new NatGatewayAddress();
        address.setPrivateIp("10.20.1.10");
        address.setPublicIp("203.0.113.1");
        gateway.getNatGatewayAddresses().add(address);
        return gateway;
    }

    private InternetGateway gateway(String id, String vpc) {
        InternetGateway gateway = new InternetGateway();
        gateway.setInternetGatewayId(id);
        gateway.getAttachments().add(new InternetGatewayAttachment(vpc, "available"));
        return gateway;
    }
}
