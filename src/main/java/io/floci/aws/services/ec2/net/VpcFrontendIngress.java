package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.ec2.SecurityGroupPolicy;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.Route;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Public frontend sockets use the subnet's native return route before security-group admission. */
record VpcFrontendIngress(String address, String device, Set<Integer> ports, List<Decision> routes, Ipv6 ipv6) {
    record Decision(Cidr4 destination, boolean internet) {}

    /**
     * {@code vpc} is the interface by which clients with IPv6 in a VPC arrive, null without one. Unlike the external
     * one it also serves the load balancer's own VPC, whose clients need no internet gateway.
     */
    record Ipv6(String address, Map<String, Boolean> prefixes, Vpc vpc) {
        /** The route for {@code block} when two that were read name different targets for it. */
        interface Conflict {
            Route of(String block, Route first, Route second);
        }

        record Vpc(String device, Map<String, Boolean> prefixes) {
            Vpc {
                device = VpcRoutingCommands.device(device);
                prefixes = Map.copyOf(prefixes);
            }
        }

        Ipv6(String address, Map<String, Boolean> prefixes) {
            this(address, prefixes, null);
        }

        Ipv6 {
            if (!(InetAddress.ofLiteral(address) instanceof Inet6Address)
                    || address.contains("%") || address.startsWith("[")) {
                throw new IllegalArgumentException("Expected a literal IPv6 frontend address");
            }
            prefixes = Map.copyOf(prefixes);
        }

        static Ipv6 fromRoutes(String address, String vpc, List<Route> routes, List<InternetGateway> gateways,
                               Function<String, List<String>> prefixLists) {
            return fromRoutes(address, vpc, routes, gateways, prefixLists, null);
        }

        static Ipv6 fromRoutes(String address, String vpc, List<Route> routes, List<InternetGateway> gateways,
                               Function<String, List<String>> prefixLists, String vpcDevice) {
            Map<String, Route> selected = byPrefix(routes, prefixLists);
            return new Ipv6(address, decide(selected, route -> VpcRouteSelection.internet(route, vpc, gateways)),
                    vpcDevice == null ? null : new Vpc(vpcDevice, decide(selected,
                            route -> VpcRouteSelection.local(route) || VpcRouteSelection.internet(route, vpc, gateways))));
        }

        /** Whether the most specific of the client's routes to {@code address} leads out of its VPC to the internet. */
        static boolean reaches(String address, String vpc, List<Route> routes, List<InternetGateway> gateways,
                               List<EgressOnlyInternetGateway> egressOnly, Function<String, List<String>> prefixLists) {
            return byPrefix(routes, prefixLists).entrySet().stream()
                    .filter(entry -> SecurityGroupPolicy.inCidr(address, entry.getKey()))
                    .max(Comparator.comparingInt(entry -> prefixLength(entry.getKey()))).map(Map.Entry::getValue)
                    .filter(route -> VpcRouteSelection.internet(route, vpc, gateways)
                            || VpcRouteSelection.egressOnly(route, vpc, egressOnly)).isPresent();
        }

        private static Map<String, Boolean> decide(Map<String, Route> selected, Predicate<Route> allowed) {
            return selected.entrySet().stream()
                    .collect(Collectors.toMap(Map.Entry::getKey, entry -> allowed.test(entry.getValue())));
        }

        private static Map<String, Route> byPrefix(List<Route> routes, Function<String, List<String>> prefixLists) {
            return byPrefix(routes, prefixLists, (block, first, second) -> {
                throw new IllegalStateException("Conflicting IPv6 frontend routes for " + block);
            });
        }

        static Map<String, Route> byPrefix(List<Route> routes, Function<String, List<String>> prefixLists,
                                           Conflict conflict) {
            Map<String, Route> selected = new LinkedHashMap<>();
            for (Route route : routes) {
                List<String> destinations;
                if (route.getDestinationIpv6CidrBlock() != null) {
                    destinations = List.of(route.getDestinationIpv6CidrBlock());
                } else if (route.getDestinationPrefixListId() != null) {
                    destinations = prefixLists.apply(route.getDestinationPrefixListId());
                } else {
                    continue;
                }
                for (String cidr : destinations) {
                    if (cidr.contains(":")) {
                        String canonical = CidrCanonicalizer.canonicalize(cidr).orElseThrow();
                        Route previous = selected.putIfAbsent(canonical, route);
                        if (previous != null && !VpcRouteSelection.sameTarget(previous, route)) {
                            selected.put(canonical, conflict.of(canonical, previous, route));
                        }
                    }
                }
            }
            return selected;
        }
    }

    VpcFrontendIngress(String address, String device, Set<Integer> ports, List<Decision> routes) {
        this(address, device, ports, routes, null);
    }

    VpcFrontendIngress {
        address = VpcRouteSelection.ipv4(address);
        device = VpcRoutingCommands.device(device);
        ports = checkedPorts(ports);
        routes = routes.stream().sorted(Comparator.comparingInt(
                (Decision route) -> route.destination().prefix()).reversed()).toList();
    }

    static Set<Integer> checkedPorts(Set<Integer> ports) {
        Set<Integer> checked = Set.copyOf(ports);
        if (checked.stream().anyMatch(port -> port < 1 || port > 65535)) {
            throw new IllegalArgumentException("Public frontend listeners require valid TCP ports");
        }
        return checked;
    }

    static List<Decision> decisions(String vpc, List<VpcRouteSelection.Entry> entries,
                                    List<InternetGateway> gateways) {
        return entries.stream().map(VpcRouteSelection.Entry::destination).distinct().map(destination -> {
            // Reject conflicting targets even if another prefix shadows this prefix's first IP.
            List<VpcRouteSelection.Entry> samePrefix = entries.stream()
                    .filter(entry -> entry.destination().equals(destination)).toList();
            Route selected = VpcRouteSelection.to(destination.addressAt(0).orElseThrow(), samePrefix).orElseThrow();
            return new Decision(destination, VpcRouteSelection.internet(selected, vpc, gateways));
        }).toList();
    }

    void appendIngress(StringBuilder rules) {
        if (ipv6 != null) {
            appendIpv6(rules, false);
        }
        append(rules, "ingress", "iifname \"" + device + "\" ip daddr " + address
                + " tcp dport " + portSet() + " ", "ip saddr ");
        rules.append("add rule inet floci_vpc_routes ingress iifname \"").append(device)
                .append("\" ip daddr ").append(address).append(" counter drop\n");
    }

    void appendReply(StringBuilder rules) {
        if (ipv6 != null) {
            appendIpv6(rules, true);
        }
        append(rules, "egress", "oifname \"" + device + "\" meta l4proto tcp ct direction reply"
                + " ct original ip daddr " + address + " ct original proto-dst " + portSet() + " ", "ip daddr ");
        rules.append("add rule inet floci_vpc_routes egress oifname \"").append(device)
                .append("\" ct direction reply ct original ip daddr ").append(address).append(" counter drop\n");
    }

    private void appendIpv6(StringBuilder rules, boolean reply) {
        appendIpv6(rules, reply, device, ipv6.prefixes());
        if (ipv6.vpc() != null) {
            appendIpv6(rules, reply, ipv6.vpc().device(), ipv6.vpc().prefixes());
        }
    }

    private void appendIpv6(StringBuilder rules, boolean reply, String device, Map<String, Boolean> prefixes) {
        String rule = "add rule inet floci_vpc_routes " + (reply ? "egress oifname" : "ingress iifname")
                + " \"" + device + "\" ";
        rules.append(rule).append("ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } accept\n");
        String destination = rule + (reply ? "meta l4proto tcp ct direction reply ct original " : "")
                + "ip6 daddr " + ipv6.address();
        if (!ports.isEmpty()) {
            String tuple = destination + (reply ? " ct original proto-dst " : " tcp dport ") + portSet()
                    + (reply ? " ip6 daddr " : " ip6 saddr ");
            prefixes.keySet().stream().sorted(Comparator.comparingInt(VpcFrontendIngress::prefixLength).reversed()
                    .thenComparing(Comparator.naturalOrder())).forEach(prefix ->
                    rules.append(tuple).append(prefix).append(prefixes.get(prefix)
                            ? " counter accept\n" : " counter drop\n"));
        }
        rules.append(destination).append(" counter drop\n");
    }

    static int prefixLength(String prefix) {
        return Integer.parseInt(prefix.substring(prefix.lastIndexOf('/') + 1));
    }

    private void append(StringBuilder rules, String chain, String socket, String peer) {
        if (ports.isEmpty()) {
            return;
        }
        for (Decision route : routes) {
            rules.append("add rule inet floci_vpc_routes ").append(chain).append(' ').append(socket)
                    .append(peer).append(route.destination())
                    .append(route.internet() ? " counter accept\n" : " counter drop\n");
        }
    }

    private String portSet() {
        return ports.stream().sorted().map(String::valueOf).collect(Collectors.joining(", ", "{ ", " }"));
    }
}
