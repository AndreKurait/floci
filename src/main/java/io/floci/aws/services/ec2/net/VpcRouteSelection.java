package io.floci.aws.services.ec2.net;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.EgressOnlyInternetGateway;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.VpcEndpoint;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Selects a native subnet route before any local packet path is admitted. */
public final class VpcRouteSelection {
    /** The services AWS offers as Gateway endpoints, in a fixed order. */
    public static final List<String> GATEWAY_SERVICES = List.of("s3", "dynamodb");

    /** Stands for the routes to a block that AWS chooses from at random, so that none of them is certain. */
    private static final Route UNDECIDED = new Route().withState("blackhole");

    private VpcRouteSelection() {}

    /** A block that a route table names, and the one route it takes there. */
    public record Entry(Cidr4 destination, Route route) {}

    public static List<Entry> entries(String vpc, String subnet, List<RouteTable> tables,
                                     Function<String, List<String>> prefixLists) {
        return entries(subnetRoutes(vpc, subnet, tables).stream()
                .filter(route -> route.getTransitGatewayId() == null).toList(), prefixLists);
    }

    /**
     * The active route {@code subnet} takes to every address of {@code range}, one to a transit gateway included:
     * the most specific that holds all of it, unless a more specific one sends part of it elsewhere. None where the
     * subnet's routes are {@link #unreadable}. {@code prefixLists} gives null for a list that no account has.
     */
    public static Optional<Route> toAll(Cidr4 range, String vpc, String subnet, List<RouteTable> tables,
                                        Function<String, List<String>> prefixLists) {
        if (unreadable(vpc, subnet, tables, prefixLists).isPresent()) {
            return Optional.empty();
        }
        List<Entry> entries = entries(subnetRoutes(vpc, subnet, tables), prefixLists);
        Optional<Entry> whole = entries.stream().filter(entry -> entry.destination().contains(range)).findFirst();
        return whole.filter(selected -> "active".equals(selected.route().getState()) && entries.stream()
                .filter(entry -> entry.destination().overlaps(range)
                        && entry.destination().prefix() >= selected.destination().prefix())
                .allMatch(entry -> sameTarget(entry.route(), selected.route()))).map(Entry::route);
    }

    /**
     * The route to 0.0.0.0/0 when it is the subnet's only one for IPv4 beside those that stay in the VPC, and these
     * leave {@code range} alone. Any other route counts, whatever its target and state.
     */
    static Optional<Route> onlyWayOut(Cidr4 range, String vpc, String subnet, List<RouteTable> tables) {
        Route out = null;
        for (Route route : subnetRoutes(vpc, subnet, tables)) {
            String destination = route.getDestinationCidrBlock();
            if (destination == null && route.getDestinationPrefixListId() == null) {
                continue;
            }
            if (destination != null && local(route) && !cidr(destination).overlaps(range)) {
                continue;
            }
            if (out != null || !"0.0.0.0/0".equals(destination)) {
                return Optional.empty();
            }
            out = route;
        }
        return Optional.ofNullable(out);
    }

    /**
     * Why nobody knows where the routes of {@code subnet} lead, where that is so: it has more than one route table, or
     * its table has a route whose block is none, or whose prefix list no account has or has an entry that is no block.
     * {@code prefixLists} gives null for a list that no account has. Any address may be one of that route's
     * destination, so none is certain to take another route of the table.
     */
    static Optional<String> unreadable(String vpc, String subnet, List<RouteTable> tables,
                                       Function<String, List<String>> prefixLists) {
        List<RouteTable> own = associatedTables(vpc, subnet, tables);
        if (own.size() > 1) {
            return Optional.of("it has the route tables " + own.stream().map(RouteTable::getRouteTableId)
                    .collect(Collectors.joining(", ")));
        }
        return subnetRoutes(vpc, subnet, tables).stream().filter(route -> unreadable(route, prefixLists)).findFirst()
                .map(route -> "its route table has a route to " + Stream.of(route.getDestinationCidrBlock(),
                                route.getDestinationIpv6CidrBlock(), route.getDestinationPrefixListId())
                        .filter(Objects::nonNull).collect(Collectors.joining(", "))
                        + ", which is no CIDR block and no prefix list of CIDR blocks that an account has");
    }

    private static boolean unreadable(Route route, Function<String, List<String>> prefixLists) {
        String ipv4 = route.getDestinationCidrBlock();
        String ipv6 = route.getDestinationIpv6CidrBlock();
        if (ipv4 != null || ipv6 != null) {
            return ipv4 != null && !isBlock(ipv4, false) || ipv6 != null && !isBlock(ipv6, true);
        }
        if (route.getDestinationPrefixListId() == null) {
            return false;
        }
        List<String> blocks = prefixLists.apply(route.getDestinationPrefixListId());
        return blocks == null
                || !blocks.stream().allMatch(block -> block != null && isBlock(block, block.contains(":")));
    }

    private static boolean isBlock(String value, boolean ipv6) {
        return ipv6 ? value.contains(":") && CidrCanonicalizer.canonicalize(value).isPresent()
                : Cidr4.parse(value).isPresent();
    }

    private static List<Entry> entries(List<Route> routes, Function<String, List<String>> prefixLists) {
        return byBlock(routes, Route::getDestinationCidrBlock, block -> !block.contains(":"), VpcRouteSelection::cidr,
                prefixLists).entrySet().stream().map(each -> new Entry(each.getKey(), each.getValue()))
                .sorted(Comparator.comparingInt((Entry entry) -> entry.destination().prefix()).reversed()).toList();
    }

    /** The IPv6 blocks that {@code routes} name, in canonical form, and the one route taken to each. */
    static Map<String, Route> ipv6(List<Route> routes, Function<String, List<String>> prefixLists) {
        return byBlock(routes, Route::getDestinationIpv6CidrBlock, block -> block.contains(":"),
                block -> CidrCanonicalizer.canonicalize(block).orElseThrow(), prefixLists);
    }

    private static <T> Map<T, Route> byBlock(List<Route> routes, Function<Route, String> named,
                                             Predicate<String> family, Function<String, T> block,
                                             Function<String, List<String>> prefixLists) {
        Map<T, List<Route>> all = new LinkedHashMap<>();
        for (Route route : routes) {
            List<String> blocks = List.of();
            if (named.apply(route) != null) {
                blocks = List.of(named.apply(route));
            } else if (route.getDestinationPrefixListId() != null) {
                blocks = prefixLists.apply(route.getDestinationPrefixListId());
            }
            blocks.stream().filter(family).forEach(each ->
                    all.computeIfAbsent(block.apply(each), ignored -> new ArrayList<>()).add(route));
        }
        Map<T, Route> taken = new LinkedHashMap<>();
        all.forEach((each, candidates) -> taken.put(each, first(candidates)));
        return taken;
    }

    /**
     * Of the routes to one block, the one AWS takes: a static one before one by a prefix list, and that before a
     * propagated one. Between two prefix lists with different targets it chooses at random, so the block leads nowhere.
     *
     * @see <a href="https://docs.aws.amazon.com/vpc/latest/userguide/route-tables-priority.html">How route priority
     *      works</a>
     */
    private static Route first(List<Route> candidates) {
        int order = candidates.stream().mapToInt(VpcRouteSelection::order).min().orElseThrow();
        List<Route> equal = candidates.stream().filter(route -> order(route) == order).toList();
        Route first = equal.getFirst();
        return equal.stream().allMatch(route -> sameTarget(route, first)) ? first : UNDECIDED;
    }

    private static int order(Route route) {
        if ("EnableVgwRoutePropagation".equals(route.getOrigin())) {
            return 2;
        }
        return route.getDestinationPrefixListId() == null ? 0 : 1;
    }

    /** Whether {@code route} leads nowhere because the table leads its block to more than one target. */
    static boolean undecided(Route route) {
        return route == UNDECIDED;
    }

    static List<Route> subnetRoutes(String vpc, String subnet, List<RouteTable> tables) {
        return effectiveTable(vpc, subnet, tables).map(RouteTable::getRoutes).orElse(List.of());
    }

    /** The one table whose routes the subnet takes, none where it has two. */
    private static Optional<RouteTable> effectiveTable(String vpc, String subnet, List<RouteTable> tables) {
        List<RouteTable> own = associatedTables(vpc, subnet, tables);
        return own.size() == 1 ? Optional.of(own.getFirst()) : Optional.empty();
    }

    private static List<RouteTable> associatedTables(String vpc, String subnet, List<RouteTable> tables) {
        List<RouteTable> owned = tables.stream().filter(table -> vpc.equals(table.getVpcId())).toList();
        List<RouteTable> explicit = owned.stream().filter(table -> table.getAssociations().stream()
                .anyMatch(association -> !association.isMain() && subnet.equals(association.getSubnetId())
                        && "associated".equals(association.getAssociationState()))).toList();
        return explicit.isEmpty()
                ? owned.stream().filter(table -> table.getAssociations().stream()
                        .anyMatch(association -> association.isMain()
                                && "associated".equals(association.getAssociationState()))).toList()
                : explicit;
    }

    /**
     * The Gateway endpoint services (s3, dynamodb) this subnet reaches: an available Gateway endpoint in its
     * VPC for {@code com.amazonaws.<region>.<service>} lists the subnet's effective route table, the explicit
     * association or else the VPC's main table. The caller supplies only one account's endpoints.
     */
    public static Set<String> gatewayServices(String region, String vpc, String subnet, List<RouteTable> tables,
                                              List<VpcEndpoint> endpoints) {
        String table = effectiveTable(vpc, subnet, tables).map(RouteTable::getRouteTableId).orElse(null);
        Set<String> services = new TreeSet<>();
        for (VpcEndpoint endpoint : table == null ? List.<VpcEndpoint>of() : endpoints) {
            if ("Gateway".equalsIgnoreCase(endpoint.getVpcEndpointType()) && "available".equals(endpoint.getState())
                    && vpc.equals(endpoint.getVpcId()) && endpoint.getRouteTableIds() != null
                    && endpoint.getRouteTableIds().contains(table)) {
                GATEWAY_SERVICES.stream().filter(service ->
                                ("com.amazonaws." + region + "." + service).equals(endpoint.getServiceName()))
                        .forEach(services::add);
            }
        }
        return Set.copyOf(services);
    }

    /**
     * The Interface endpoints in this VPC that are {@link VpcEndpoint#accepted accepted}, have private DNS enabled and
     * connect to an AWS service in {@code region}, by private DNS name (lower case, possibly {@code *.}-prefixed): the
     * name their DnsEntries list with the private hosted zone. Endpoint services ({@code vpce-svc-*}) have none.
     */
    public static Map<String, VpcEndpoint> interfaceEndpoints(String region, String vpc, List<VpcEndpoint> endpoints) {
        Map<String, VpcEndpoint> named = new TreeMap<>();
        for (VpcEndpoint endpoint : endpoints) {
            String name = "Interface".equalsIgnoreCase(endpoint.getVpcEndpointType())
                    && endpoint.accepted() && endpoint.isPrivateDnsEnabled()
                    && vpc.equals(endpoint.getVpcId()) && region.equals(endpoint.getRegion())
                    && endpoint.getServiceName() != null && endpoint.getServiceName().contains("." + region + ".")
                    ? Ec2Service.endpointPrivateDnsName(endpoint) : null;
            if (name != null && !endpoint.getInterfaceAddresses().isEmpty()) {
                named.put(name.toLowerCase(Locale.ROOT), endpoint);
            }
        }
        return named;
    }

    /** The addresses of the endpoint's interfaces, one in each of its subnets, in a fixed order. */
    public static List<String> addresses(VpcEndpoint endpoint) {
        return endpoint.getInterfaceAddresses().values().stream().sorted().toList();
    }

    /** The routed destination a VPC client's DNS answers for a Gateway endpoint service's names. */
    public static String gatewayAddress(String service) {
        return switch (service) {
            case "s3" -> EmulatorConfig.VpcRoutingConfig.GATEWAY_S3_ADDRESS;
            case "dynamodb" -> EmulatorConfig.VpcRoutingConfig.GATEWAY_DYNAMODB_ADDRESS;
            default -> throw new IllegalArgumentException("Not a Gateway endpoint service: " + service);
        };
    }

    /** The route to {@code address}, the most specific that holds it; {@code entries} come in that order. */
    public static Optional<Route> to(String address, List<Entry> entries) {
        long destination = cidr(ipv4(address) + "/32").network();
        return entries.stream().filter(entry -> entry.destination().containsAddress(destination)).findFirst()
                .map(Entry::route);
    }

    public static boolean local(Route route) {
        return usable(route) && "local".equals(route.getGatewayId());
    }

    public static boolean internet(Route route, String vpc, List<InternetGateway> gateways) {
        return usable(route) && route.getGatewayId() != null
                && gateways.stream().anyMatch(gateway -> route.getGatewayId().equals(gateway.getInternetGatewayId())
                        && gateway.getAttachments().stream().anyMatch(attachment -> vpc.equals(attachment.getVpcId())
                                && "available".equals(attachment.getState())));
    }

    /** An egress-only internet gateway, which carries IPv6 that the VPC itself opens. */
    static boolean egressOnly(Route route, String vpc, List<EgressOnlyInternetGateway> gateways) {
        return usable(route) && route.getEgressOnlyInternetGatewayId() != null
                && gateways.stream().anyMatch(gateway ->
                        route.getEgressOnlyInternetGatewayId().equals(gateway.getEgressOnlyInternetGatewayId())
                                && gateway.getAttachments().stream()
                                        .anyMatch(attachment -> vpc.equals(attachment.getVpcId())));
    }

    public static Optional<NatGateway> nat(Route route, String vpc, List<NatGateway> gateways) {
        if (!usable(route) || route.getNatGatewayId() == null) {
            return Optional.empty();
        }
        return gateways.stream().filter(gateway -> route.getNatGatewayId().equals(gateway.getNatGatewayId())
                && vpc.equals(gateway.getVpcId()) && "available".equals(gateway.getState())
                && "public".equals(gateway.getConnectivityType()) && !gateway.regional()
                && gateway.getNatGatewayAddresses().size() == 1
                && gateway.getNatGatewayAddresses().getFirst().getPublicIp() != null).findFirst();
    }

    private static boolean usable(Route route) {
        if (route == null || !"active".equals(route.getState())) {
            return false;
        }
        int targets = 0;
        for (String target : new String[]{route.getGatewayId(), route.getNatGatewayId(), route.getInstanceId(),
                route.getNetworkInterfaceId(), route.getVpcPeeringConnectionId(),
                route.getEgressOnlyInternetGatewayId()}) {
            if (target != null && !target.isBlank()) {
                targets++;
            }
        }
        return targets == 1;
    }

    public static boolean sameTarget(Route first, Route second) {
        return target(first).equals(target(second));
    }

    private static List<String> target(Route route) {
        return List.of(String.valueOf(route.getState()), String.valueOf(route.getGatewayId()),
                String.valueOf(route.getNatGatewayId()), String.valueOf(route.getInstanceId()),
                String.valueOf(route.getNetworkInterfaceId()), String.valueOf(route.getVpcPeeringConnectionId()),
                String.valueOf(route.getEgressOnlyInternetGatewayId()), String.valueOf(route.getTransitGatewayId()),
                String.valueOf(route.getCarrierGatewayId()), String.valueOf(route.getLocalGatewayId()),
                String.valueOf(route.getCoreNetworkArn()), String.valueOf(route.getOdbNetworkArn()));
    }

    public static Cidr4 cidr(String value) {
        return Cidr4.parse(value).orElseThrow(() -> new IllegalArgumentException("Expected IPv4 CIDR: " + value));
    }

    public static String ipv4(String value) {
        if (value == null || !value.matches("[0-9]+(?:\\.[0-9]+){3}")) {
            throw new IllegalArgumentException("Expected literal IPv4 address");
        }
        Cidr4 parsed = cidr(value + "/32");
        if (!parsed.addressAt(0).orElseThrow().equals(value)) {
            throw new IllegalArgumentException("Expected canonical IPv4 address");
        }
        return value;
    }
}
