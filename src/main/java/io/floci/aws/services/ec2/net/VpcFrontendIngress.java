package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.CidrCanonicalizer;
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
import java.util.stream.Collectors;

/** Public frontend sockets use the subnet's native return route before security-group admission. */
record VpcFrontendIngress(String address, String device, Set<Integer> ports, List<Decision> routes, Ipv6 ipv6) {
    record Decision(Cidr4 destination, boolean internet) {}

    record Ipv6(String address, Map<String, Boolean> prefixes) {
        Ipv6 {
            if (!(InetAddress.ofLiteral(address) instanceof Inet6Address)
                    || address.contains("%") || address.startsWith("[")) {
                throw new IllegalArgumentException("Expected a literal IPv6 frontend address");
            }
            prefixes = Map.copyOf(prefixes);
        }

        static Ipv6 fromRoutes(String address, String vpc, List<Route> routes, List<InternetGateway> gateways,
                               Function<String, List<String>> prefixLists) {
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
                            throw new IllegalStateException("Conflicting IPv6 frontend routes for " + canonical);
                        }
                    }
                }
            }
            return new Ipv6(address, selected.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                    entry -> VpcRouteSelection.internet(entry.getValue(), vpc, gateways))));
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
        String rule = "add rule inet floci_vpc_routes " + (reply ? "egress oifname" : "ingress iifname")
                + " \"" + device + "\" ";
        rules.append(rule).append("ip6 hoplimit 255 icmpv6 type { nd-neighbor-solicit, nd-neighbor-advert } accept\n");
        String destination = rule + (reply ? "meta l4proto tcp ct direction reply ct original " : "")
                + "ip6 daddr " + ipv6.address();
        if (!ports.isEmpty()) {
            String tuple = destination + (reply ? " ct original proto-dst " : " tcp dport ") + portSet()
                    + (reply ? " ip6 daddr " : " ip6 saddr ");
            ipv6.prefixes().keySet().stream().sorted(Comparator.comparingInt((String prefix) ->
                    Integer.parseInt(prefix.substring(prefix.lastIndexOf('/') + 1))).reversed()
                    .thenComparing(Comparator.naturalOrder())).forEach(prefix ->
                    rules.append(tuple).append(prefix).append(ipv6.prefixes().get(prefix)
                            ? " counter accept\n" : " counter drop\n"));
        }
        rules.append(destination).append(" counter drop\n");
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
