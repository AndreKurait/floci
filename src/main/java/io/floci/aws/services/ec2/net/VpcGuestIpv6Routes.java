package io.floci.aws.services.ec2.net;

import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.Route;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The way of a guest's IPv6 out of its VPC and back in, by the routes of its subnet. Each end decides for itself, so
 * that two guests in different VPCs reach each other only if the routes of both lead to a gateway. The most specific
 * route decides, a blackhole too. What an instance sends stops with its route, also on a connection that stands.
 *
 * <p>{@code local} is what the VPC's local route covers, {@code internet} the part of it that an internet gateway
 * carries. {@code nodes} are the load balancers' nodes in the VPC. {@code closed} are the blocks that more than one
 * VPC has, of which the router can serve only one, and the range of the Docker network the nodes are on: from there
 * the guest reaches the nodes it was given and nothing else.
 */
record VpcGuestIpv6Routes(String device, List<String> local, List<String> internet, List<String> nodes,
                          List<String> closed, Map<String, Way> ways) {
    private static final String RULE = "add rule inet floci_vpc_routes ";

    enum Way {
        /** Either end may open a connection. */
        INTERNET,
        /** Only the guest may: "prevents the internet from initiating an IPv6 connection with your instances". */
        EGRESS_ONLY,
        NONE
    }

    VpcGuestIpv6Routes {
        device = VpcRoutingCommands.device(device);
        local = List.copyOf(local);
        internet = List.copyOf(internet);
        nodes = List.copyOf(nodes);
        closed = List.copyOf(closed);
        Map<String, Way> ordered = new LinkedHashMap<>();
        ways.entrySet().stream().sorted(Comparator.comparingInt(
                        (Map.Entry<String, Way> way) -> VpcFrontendIngress.prefixLength(way.getKey())).reversed()
                .thenComparing(Map.Entry.comparingByKey())).forEach(way -> ordered.put(way.getKey(), way.getValue()));
        ways = ordered;
    }

    static Map<String, Way> ways(String vpc, List<Route> routes, List<InternetGateway> gateways,
                                 List<EgressOnlyInternetGateway> egressOnly, Function<String, List<String>> prefixLists) {
        Map<String, Way> ways = new LinkedHashMap<>();
        // AWS takes one of two targets for the same block at random, so neither is certain.
        VpcFrontendIngress.Ipv6.byPrefix(routes, prefixLists, (block, first, second) -> new Route())
                .forEach((block, route) -> ways.put(block, VpcRouteSelection.internet(route, vpc, gateways) ? Way.INTERNET
                        : VpcRouteSelection.egressOnly(route, vpc, egressOnly) ? Way.EGRESS_ONLY : Way.NONE));
        return ways;
    }

    /** Behind the rules that accept the VPC's own blocks and the nodes within reach. */
    void appendEgress(StringBuilder rules) {
        String leaving = RULE + "egress oifname \"" + device + "\" ";
        if (!closed.isEmpty()) {
            // The VPC's own blocks and nodes come first, so this takes nothing from its local route.
            rules.append(leaving).append("ip6 daddr ").append(set(closed)).append(" counter drop\n");
        }
        rules.append(leaving).append("ip6 daddr != ").append(VpcIpv6Blocks.GLOBAL_UNICAST).append(" counter drop\n");
        ways.forEach((block, way) -> {
            rules.append(leaving).append("ip6 daddr ").append(block);
            if (way == Way.NONE || internet.isEmpty()) {
                rules.append(" counter drop\n");
            } else {
                rules.append(" ip6 saddr ").append(set(internet))
                        .append(way == Way.EGRESS_ONLY ? " ct direction original" : "").append(" counter accept\n");
            }
        });
    }

    void appendIngress(StringBuilder rules) {
        String arriving = RULE + "ingress iifname \"" + device + "\" ";
        rules.append(arriving).append("ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } counter accept\n")
                .append(arriving).append("ip6 saddr fe80::/10 counter accept\n");
        for (List<String> own : List.of(local, nodes)) {
            if (!own.isEmpty()) {
                rules.append(arriving).append("ip6 saddr ").append(set(own)).append(" counter accept\n");
            }
        }
        // What the guest opened. Without its route the guest no longer sends, but still gets what the other end sends on it.
        rules.append(arriving).append("meta nfproto ipv6 ct direction reply counter accept\n")
                .append(arriving).append("meta nfproto ipv6 ct state related counter accept\n");
        if (!closed.isEmpty()) {
            rules.append(arriving).append("ip6 saddr ").append(set(closed)).append(" counter drop\n");
        }
        rules.append(arriving).append("ip6 saddr != ").append(VpcIpv6Blocks.GLOBAL_UNICAST).append(" counter drop\n");
        ways.forEach((block, way) -> {
            rules.append(arriving).append("ip6 saddr ").append(block);
            if (way == Way.INTERNET && !internet.isEmpty()) {
                rules.append(" ip6 daddr ").append(set(internet)).append(" counter accept\n");
            } else {
                rules.append(" counter drop\n");
            }
        });
        rules.append(arriving).append("meta nfproto ipv6 counter drop\n");
    }

    private static String set(List<String> elements) {
        return "{ " + String.join(", ", elements) + " }";
    }
}
