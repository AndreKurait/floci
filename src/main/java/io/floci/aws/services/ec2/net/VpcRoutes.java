package io.floci.aws.services.ec2.net;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Route;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.RouteTableAssociation;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The routes of a VPC route table that a container on the VPC's network can be given: which table applies to a
 * subnet, and the address each route's instance, network interface, VPC peering connection or transit gateway target
 * answers at. An EKS cluster's server container and an EC2 instance get theirs from here.
 */
public final class VpcRoutes {

    private static final Logger LOG = Logger.getLogger(VpcRoutes.class);

    private VpcRoutes() {}

    /** The {@code proto} of every route Floci programs: unassigned in iproute2's {@code rt_protos}. */
    public static final int ROUTE_PROTOCOL = 252;
    private static final Cidr4 LINK_LOCAL = Cidr4.parse("169.254.0.0/16").orElseThrow();
    /** A host name, IPv4 address or container name, which may have underscores; nothing a shell reads otherwise. */
    private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._-]+");
    /**
     * The prefix of the IP-in-IP devices the script gives a namespace for its routes through a VPC peering
     * connection's or a transit gateway's router, one per router, named after its address.
     */
    public static final String TUNNEL_PREFIX = "flp";
    /** The routes {@link #logUncarried} has logged: each one once, not again for every namespace that gets it. */
    private static final Set<String> LOGGED_UNCARRIED = ConcurrentHashMap.newKeySet();
    /** How many routes {@link #LOGGED_UNCARRIED} remembers; past it, it starts over. */
    private static final int MAX_LOGGED_UNCARRIED = 1000;

    /**
     * A route to program: traffic for {@code destinationCidrBlock} goes through {@code gatewayIp}, an address of the
     * instance {@code targetInstanceId} (the route's own target, or the instance its network interface is attached to).
     * A null {@code gatewayIp} is a blackhole: the target can't take the traffic, and AWS drops it, or Floci has no way
     * to carry it there. With {@code tunnel}, {@code gatewayIp} is the address of a VPC peering connection's or a
     * transit gateway's router on the VPC's network, which the traffic reaches over IP-in-IP: Docker drops a routed
     * frame bound for another network, and would masquerade its source.
     */
    public record Entry(String destinationCidrBlock, String gatewayIp, String targetInstanceId, boolean tunnel) {

        /** A route through an instance or a network interface, or a blackhole. */
        public Entry(String destinationCidrBlock, String gatewayIp, String targetInstanceId) {
            this(destinationCidrBlock, gatewayIp, targetInstanceId, false);
        }
    }

    public static boolean isValidIpv4Cidr(String cidr) {
        return cidr != null && !cidr.contains(" ") && Cidr4.parse(cidr.trim()).isPresent();
    }

    public static boolean isValidIpv4Address(String ip) {
        return ip != null && !ip.contains(" ") && Cidr4.parse(ip.trim() + "/32").isPresent();
    }

    /**
     * The tables that apply to {@code subnetIds}: each subnet's explicitly associated table, or the VPC's main table
     * for a subnet without one. With no subnets, the main table.
     */
    public static List<RouteTable> applicableTables(String vpcId, List<String> subnetIds,
            List<RouteTable> vpcRouteTables) {
        if (vpcId == null || vpcId.isBlank() || vpcRouteTables == null || vpcRouteTables.isEmpty()) {
            return List.of();
        }
        RouteTable mainTable = vpcRouteTables.stream()
                .filter(rt -> rt.getAssociations() != null
                        && rt.getAssociations().stream().anyMatch(RouteTableAssociation::isMain))
                .findFirst()
                .orElse(null);

        if (subnetIds == null || subnetIds.isEmpty()) {
            return mainTable != null ? List.of(mainTable) : List.of();
        }

        Set<RouteTable> result = new LinkedHashSet<>();
        for (String subnetId : subnetIds) {
            RouteTable explicit = vpcRouteTables.stream()
                    .filter(rt -> rt.getAssociations() != null && rt.getAssociations().stream()
                            .anyMatch(a -> !a.isMain() && subnetId.equals(a.getSubnetId())))
                    .findFirst()
                    .orElse(null);
            if (explicit != null) {
                result.add(explicit);
            } else if (mainTable != null) {
                result.add(mainTable);
            }
        }
        return new ArrayList<>(result);
    }

    /**
     * The routes of {@code tables} whose target is an instance, a network interface, a VPC peering connection or a
     * transit gateway, each with the address its target answers at (a peering connection's or a transit gateway's, its
     * router's on the table's VPC network, while the connection is active or the gateway is attached to the VPC). An
     * unavailable transit gateway target stays as a blackhole to prevent fallback to a wider route. So does a route
     * inside the VPC's own CIDR blocks to any other target but the local one, a NAT gateway or a Gateway Load Balancer
     * endpoint above all: Floci carries no traffic to them, and without the route a packet would go straight to its
     * destination on the VPC's network, past the target. Outside those blocks such a route is left out. The
     * default route is left out, whatever its target: it is the container's way to Floci and the internet. A route
     * whose target can't be found or has no address is logged as one that can't be programmed for
     * {@code programmedFor} (for example {@code "EC2 instance i-1"}) and left out.
     *
     * @param accountId the account the targets are looked up in, or null for the caller's
     * @param region the tables' Region
     */
    public static List<Entry> resolve(String programmedFor, String accountId, String region,
            List<RouteTable> tables, Ec2Service ec2Service) {
        return resolve(programmedFor, accountId, region, tables, ec2Service, false);
    }

    /**
     * As above; with {@code blackholes}, a route whose target can't be found or has no address (an instance that is
     * gone, an interface that is detached) is returned as a blackhole, as AWS keeps it, not left out.
     */
    public static List<Entry> resolve(String programmedFor, String accountId, String region,
            List<RouteTable> tables, Ec2Service ec2Service, boolean blackholes) {
        if (tables == null || tables.isEmpty() || ec2Service == null) {
            return List.of();
        }
        Map<String, Entry> resolved = new LinkedHashMap<>();

        for (RouteTable table : tables) {
            if (table.getRoutes() == null) {
                continue;
            }
            for (Route route : table.getRoutes()) {
                String dest = route.getDestinationCidrBlock();
                if (dest == null || dest.isBlank() || "0.0.0.0/0".equals(dest) || "default".equalsIgnoreCase(dest)) {
                    continue;
                }
                if (!isValidIpv4Cidr(dest)) {
                    LOG.warnv("Cannot program route for {0}: invalid IPv4 CIDR destination {1}",
                            programmedFor, dest);
                    continue;
                }
                String gatewayIp = null;
                String targetInstanceId = null;
                if (isSet(route.getInstanceId())) {
                    Instance targetInst = accountId != null
                            ? ec2Service.findInstanceById(accountId, route.getInstanceId())
                            : ec2Service.findInstanceById(route.getInstanceId());
                    targetInstanceId = route.getInstanceId();
                    if (targetInst == null) {
                        if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target instance {2} not found",
                                dest, programmedFor, route.getInstanceId());
                        continue;
                    }
                    gatewayIp = instanceGatewayIp(targetInst);
                    if (!isSet(gatewayIp)) {
                        if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target instance {2} has no IP address",
                                dest, programmedFor, route.getInstanceId());
                        continue;
                    }
                } else if (isSet(route.getVpcPeeringConnectionId())) {
                    String router = ec2Service.vpcPeeringRouterAddress(route.getVpcPeeringConnectionId(),
                            accountId != null ? accountId : table.getOwnerId(), region, table.getVpcId())
                            .orElse(null);
                    putThroughRouter(resolved, dest, router, blackholes, () -> LOG.warnv(
                            "Cannot program route {0} for {1}: VPC peering connection {2} has no router: it is not "
                                    + "active, or its VPCs have no Docker network to join",
                            dest, programmedFor, route.getVpcPeeringConnectionId()));
                    continue;
                } else if (isSet(route.getTransitGatewayId())) {
                    // A blackhole once the gateway has no available attachment in the table's VPC, as AWS shows it.
                    String router = "blackhole".equals(route.getState()) ? null
                            : ec2Service.transitGatewayRouterAddress(route.getTransitGatewayId(),
                                    accountId != null ? accountId : table.getOwnerId(), region, table.getVpcId())
                                    .orElse(null);
                    putThroughRouter(resolved, dest, router, true, () -> LOG.warnv(
                            "Cannot program route {0} for {1}: transit gateway {2} has no router on the VPC: it has no "
                                    + "available attachment in it, neither two attachments to route between nor one "
                                    + "and a peering, or their VPCs have no Docker network to join",
                            dest, programmedFor, route.getTransitGatewayId()));
                    continue;
                } else if (isSet(route.getNetworkInterfaceId())) {
                    try {
                        NetworkInterface ni = ec2Service.describeNetworkInterfaces(accountId, region,
                                        List.of(route.getNetworkInterfaceId()), Map.<String, List<String>>of())
                                .networkInterfaces().stream().findFirst().orElse(null);
                        if (ni == null) {
                            if (blackhole(resolved, dest, null, blackholes)) {
                                continue;
                            }
                            LOG.warnv("Cannot program route {0} for {1}: target ENI {2} not found",
                                    dest, programmedFor, route.getNetworkInterfaceId());
                            continue;
                        }
                        gatewayIp = eniGatewayIp(ni, ec2Service, accountId);
                        targetInstanceId = ni.getAttachment() != null ? ni.getAttachment().getInstanceId() : null;
                        if (!isSet(gatewayIp)) {
                            if (blackhole(resolved, dest, targetInstanceId, blackholes)) {
                                continue;
                            }
                            LOG.warnv("Cannot program route {0} for {1}: target ENI {2} has no reachable IP address",
                                    dest, programmedFor, route.getNetworkInterfaceId());
                            continue;
                        }
                    } catch (AwsException e) {
                        if (blackhole(resolved, dest, null, blackholes)) {
                            continue;
                        }
                        LOG.warnv("Cannot program route {0} for {1}: target ENI {2} not found: {3}",
                                dest, programmedFor, route.getNetworkInterfaceId(), e.getMessage());
                        continue;
                    }
                } else if (!"local".equals(route.getGatewayId()) && ec2Service.isInsideVpc(
                        isSet(table.getOwnerId()) ? table.getOwnerId() : accountId, region, table.getVpcId(), dest)) {
                    blackhole(resolved, dest, null, true);
                    logUncarried(table, route);
                    continue;
                }
                if (gatewayIp != null && isValidIpv4Address(gatewayIp)) {
                    String canonicalDest = Cidr4.parse(dest).map(Cidr4::toString).orElse(dest.trim());
                    resolved.put(canonicalDest, new Entry(canonicalDest, gatewayIp, targetInstanceId));
                } else if (gatewayIp != null) {
                    LOG.warnv("Cannot program route {0} for {1}: invalid gateway IP {2}",
                            dest, programmedFor, gatewayIp);
                }
            }
        }

        return new ArrayList<>(resolved.values());
    }

    /**
     * Puts the route to {@code destination} through the router of a VPC peering connection or a transit gateway at
     * {@code router}, over its tunnel. Without a valid address (null for none): a blackhole when {@code blackholes}
     * asks for them, otherwise {@code unprogrammable} logs why the route is left out.
     */
    private static void putThroughRouter(Map<String, Entry> resolved, String destination, String router,
            boolean blackholes, Runnable unprogrammable) {
        if (router == null || !isValidIpv4Address(router)) {
            if (!blackhole(resolved, destination, null, blackholes)) {
                unprogrammable.run();
            }
            return;
        }
        String canonical = Cidr4.parse(destination).map(Cidr4::toString).orElse(destination.trim());
        resolved.put(canonical, new Entry(canonical, router, null, true));
    }

    /** Records {@code destination} as a blackhole when {@code blackholes} asks for them; whether it did. */
    private static boolean blackhole(Map<String, Entry> resolved, String destination, String targetInstanceId,
            boolean blackholes) {
        if (!blackholes) {
            return false;
        }
        String canonical = Cidr4.parse(destination).map(Cidr4::toString).orElse(destination.trim());
        resolved.put(canonical, new Entry(canonical, null, targetInstanceId));
        return true;
    }

    private static void logUncarried(RouteTable table, Route route) {
        String target = Stream.of(route.getNatGatewayId(), route.getGatewayId(), route.getLocalGatewayId(),
                        route.getCarrierGatewayId(), route.getEgressOnlyInternetGatewayId(), route.getCoreNetworkArn(),
                        route.getOdbNetworkArn())
                .filter(VpcRoutes::isSet).findFirst().orElse("no target");
        if (LOGGED_UNCARRIED.size() >= MAX_LOGGED_UNCARRIED) {
            LOGGED_UNCARRIED.clear();
        }
        if (LOGGED_UNCARRIED.add(table.getRouteTableId() + " " + route.getDestinationCidrBlock() + " " + target)) {
            LOG.warnv("The route {0} of route table {1} to {2} is a blackhole for the instances and clusters it applies "
                    + "to: it is inside the VPC''s own CIDR blocks and Floci carries no traffic to that target, so the "
                    + "traffic is dropped instead of going past it",
                    route.getDestinationCidrBlock(), table.getRouteTableId(), target);
        }
    }

    /** The address a route to {@code instance} goes through; none for an instance that is going away. */
    public static String instanceGatewayIp(Instance instance) {
        if (instance == null) {
            return null;
        }
        if (instance.getState() != null && isGoing(instance.getState().getName())) {
            return null;
        }
        if (isSet(instance.getContainerBridgeIp())) {
            return instance.getContainerBridgeIp();
        }
        if (isSet(instance.getPrivateIpAddress())) {
            return instance.getPrivateIpAddress();
        }
        return instance.getImdsSourceIp();
    }

    /** The address a route to the network interface {@code ni} goes through: its instance's, while attached. */
    public static String eniGatewayIp(NetworkInterface ni, Ec2Service ec2Service, String accountId) {
        if (ni == null) {
            return null;
        }
        // An unattached ENI has no reachable host container
        if (ni.getAttachment() == null
                || !isSet(ni.getAttachment().getInstanceId())
                || (ni.getAttachment().getStatus() != null && !"attached".equalsIgnoreCase(ni.getAttachment().getStatus()))) {
            return null;
        }
        String instanceId = ni.getAttachment().getInstanceId();
        Instance niInst = accountId != null
                ? ec2Service.findInstanceById(accountId, instanceId)
                : ec2Service.findInstanceById(instanceId);
        if (niInst == null) {
            return null;
        }
        if (niInst.getState() != null && isGoing(niInst.getState().getName())) {
            return null;
        }

        // When security-group enforcement is enabled, the target instance runs in a firewall
        // helper's network namespace and is not attached to the VPC network at the ENI's private IP.
        // In that case, or when VPC networking is disabled, the ENI's private IP is unreachable
        // on the VPC network and the instance's reachable gateway IP must be used.
        boolean vpcNetworkActive = ec2Service != null
                && ec2Service.isVpcNetworkEnabled()
                && !ec2Service.isSecurityGroupEnforcementEnabled();

        // Only the primary interface's address is assigned in Docker; a secondary one's exists in EC2's records only,
        // so a route to it goes through its instance's reachable address.
        if (vpcNetworkActive && isSet(ni.getPrivateIpAddress()) && ni.getAttachment().getDeviceIndex() == 0) {
            return ni.getPrivateIpAddress();
        }

        return instanceGatewayIp(niInst);
    }

    /**
     * Whether {@code entry} may be programmed for {@code programmedFor}: a link-local destination, where a container
     * reaches its metadata, never is, and is logged.
     */
    public static boolean notLinkLocal(String programmedFor, Entry entry) {
        Optional<Cidr4> destination = Cidr4.parse(entry.destinationCidrBlock());
        if (destination.isEmpty()) {
            return false;
        }
        if (destination.get().overlaps(LINK_LOCAL)) {
            LOG.warnv("Left out the route {0} of {1}: it is link-local, where it reaches its metadata",
                    entry.destinationCidrBlock(), programmedFor);
            return false;
        }
        return true;
    }

    /** How {@link #script} reports, on a line of its own, each route it set. */
    private static final String SET_REPORT = "set the route to ";

    /** {@code output} of a run of {@link #script} without its reports of the routes it set: what it left as is. */
    public static String unsetReports(String output) {
        return output == null ? "" : output.lines().filter(line -> !line.strip().startsWith(SET_REPORT))
                .collect(Collectors.joining("\n")).trim();
    }

    /**
     * Of {@code routes}, the ones a run of {@link #script} that succeeded reports in {@code output} (its stdout and
     * stderr) that it set: none it skipped (an invalid destination or gateway), left out (covering an address the
     * namespace reaches Floci at) or kept as the namespace's own (a route to that destination that isn't Floci's),
     * and none at all when the output couldn't be read.
     */
    public static List<Entry> setBy(List<Entry> routes, String output) {
        Set<String> set = new HashSet<>();
        if (output != null) {
            output.lines().map(String::strip).filter(line -> line.startsWith(SET_REPORT))
                    .forEach(line -> set.add(line.substring(SET_REPORT.length()).trim()));
        }
        return routes.stream()
                .filter(route -> Cidr4.parse(route.destinationCidrBlock())
                        .filter(destination -> set.contains(destination.toString())).isPresent())
                .toList();
    }

    /**
     * The {@code sh} script that brings a namespace to {@code routes}, run in that namespace.
     *
     * <p>First it resolves {@code flociHosts}, where the namespace's container reaches Floci (an instance's metadata
     * endpoint, its AWS endpoint), as the container does: the runner shares its namespace, hosts file and resolver
     * file. A name is therefore only for a container that is Floci's own, as a VPC relay's. Root in any other can write
     * those files, so its caller gives addresses ({@code SecurityGroupFirewallManager.addressesOf}), which are not looked
     * up, and a blank for a name without one. Those addresses and the namespace's default gateway are where the container's metadata and AWS
     * requests, credentials among them, go, which on AWS no route table can redirect: a route covering one of them is
     * left out and reported. A blackhole inside a network the namespace is on is set around them instead, around
     * Docker's gateway on that network and around the routers of tunnels, as the largest blocks of its destination
     * without one: left out, it would let the traffic straight onto that network. A name that doesn't resolve fails the
     * script closed: Floci's routes through a gateway are deleted, its blackholes, which only drop traffic, are kept,
     * and no route is set.
     *
     * <p>Then each of the routes left is added or replaced (a blackhole, an entry without a gateway, as
     * {@code ip route replace blackhole}), unless the namespace has a route to that destination that isn't Floci's (the
     * guest's own, or the connected route of a subnet it is on), which is kept and reported. A route that can't be set
     * is reported and the others still are; the script then exits non-zero. The routes through a gateway go first: a
     * blackhole set in blocks has none in the range of a more specific one that was set, which its blocks would
     * otherwise win over, and has all of them where that one wasn't. Floci's routes that aren't among the ones left are
     * deleted after that.
     *
     * <p>A {@link Entry#tunnel} route goes through an IP-in-IP device to its router ({@value #TUNNEL_PREFIX} and the
     * router's address in hex), from the address the namespace reaches the router at, which the device carries too:
     * the source the peer VPC sees, and the one a pod's traffic is masqueraded to. Last, the devices no route goes
     * through any more are deleted.
     */
    public static String script(List<Entry> routes, Collection<String> flociHosts) {
        return script(routes, flociHosts, List.of());
    }

    /**
     * As above; a name of {@code flociHostsIfResolvable} that doesn't resolve in the namespace is one its container
     * can't dial, so it is skipped rather than failing the script closed (as {@code host.docker.internal}, which a
     * container resolves only when Docker or its hosts file provides it).
     */
    public static String script(List<Entry> routes, Collection<String> flociHosts,
            Collection<String> flociHostsIfResolvable) {
        return script(routes, flociHosts, flociHostsIfResolvable, List.of());
    }

    /**
     * As above; the addresses {@code spared}, where Floci reaches the namespace from, are left out of blackholes
     * only: a route through a gateway that covers one is set whole, as leaving it out would lead past the gateway.
     */
    public static String script(List<Entry> routes, Collection<String> flociHosts,
            Collection<String> flociHostsIfResolvable, Collection<String> spared) {
        StringBuilder script = new StringBuilder();
        // Failing closed removes what could redirect traffic, Floci's routes through a gateway, and keeps its
        // blackholes, which only drop traffic and were checked against Floci's addresses when they were set. It sets
        // none: without Floci's addresses, a new one could cover them and cut the container off from Floci.
        String failClosed = "ip -4 route show proto " + ROUTE_PROTOCOL
                + " | while read -r type destination rest; do [ \"$type\" = blackhole ]"
                + " || ip route del \"$type\" proto " + ROUTE_PROTOCOL + "; done\nexit 3\n";
        script.append("status=0\nfloci=''\n");
        List<String> hosts = new ArrayList<>(flociHosts);
        hosts.addAll(flociHostsIfResolvable);
        for (int i = 0; i < hosts.size(); i++) {
            String host = hosts.get(i);
            if (isValidIpv4Address(host)) {
                script.append("floci=\"$floci ").append(host).append("\"\n");
                continue;
            }
            if (!isHostName(host)) {
                // Not a name this script can quote: as unresolvable.
                return script.append("echo 'an address of Floci is not a host name: none programmed, blackholes kept' >&2\n")
                        .append(failClosed).toString();
            }
            script.append("addresses=$(").append(lookup(host)).append(" | awk '{print $1}' | sort -u)\n");
            if (i < flociHosts.size()) {
                script.append("if [ -z \"$addresses\" ]; then\n")
                        .append("  echo 'could not resolve ").append(host)
                        .append(", where the namespace reaches Floci: none programmed, blackholes kept' >&2\n")
                        .append(failClosed.replaceAll("(?m)^(?=.)", "  "))
                        .append("fi\n");
            }
            script.append("floci=\"$floci $addresses\"\n");
        }
        String apart = Stream.concat(routes.stream().filter(Entry::tunnel).map(Entry::gatewayIp), spared.stream())
                .filter(VpcRoutes::isValidIpv4Address).distinct().map(address -> " " + address)
                .collect(Collectors.joining());
        script.append("floci=\"$floci $(ip -4 route show default | awk '{print $3}')\"\n")
                // Docker's gateway on each connected network, its first address: Floci on the Docker host comes from it.
                .append("apart=\"$floci").append(apart).append(" $(ip -4 route show proto kernel | awk '")
                .append("split($1, c, \"/\") == 2 && c[2] < 31 { split(c[1], p, \".\");")
                .append(" print p[1] \".\" p[2] \".\" p[3] \".\" p[4] + 1 }')\"\n")
                .append("covers() {\n")
                .append("  echo $floci | awk -v cidr=\"$1\" 'function n(a, p) { split(a, p, \".\");")
                .append(" return ((p[1] * 256 + p[2]) * 256 + p[3]) * 256 + p[4] }\n")
                .append("    { split(cidr, c, \"/\"); base = n(c[1]); size = 2 ^ (32 - c[2]);")
                .append(" for (i = 1; i <= NF; i++) { x = n($i); if (x >= base && x < base + size) found = 1 } }\n")
                .append("    END { exit !found }'\n")
                .append("}\n")
                // The largest blocks of $1 that hold none of the addresses in $apart and are not in a more specific
                // route of $routed.
                .append("around() {\n")
                .append("  echo $apart | awk -v cidr=\"$1\" -v routed=\"$routed\" 'function n(a, p) { split(a, p, \".\");")
                .append(" return ((p[1] * 256 + p[2]) * 256 + p[3]) * 256 + p[4] }\n")
                .append("    BEGIN { split(cidr, c, \"/\"); count = split(routed, r, \" \"); inner = 0;\n")
                .append("      for (i = 1; i <= count; i++) { split(r[i], d, \"/\"); if (d[2] + 0 > c[2] + 0) {")
                .append(" inner++; from[inner] = n(d[1]); to[inner] = from[inner] + 2 ^ (32 - d[2]) } } }\n")
                .append("    function put(base, prefix, size, i) { size = 2 ^ (32 - prefix);\n")
                .append("      for (i = 1; i <= inner; i++) if (base >= from[i] && base + size <= to[i]) return\n")
                .append("      for (i = 1; i <= NF; i++) if (n($i) >= base && n($i) < base + size) {\n")
                .append("        if (prefix < 32) { put(base, prefix + 1); put(base + size / 2, prefix + 1) }\n")
                .append("        return }\n")
                .append("      printf \"%d.%d.%d.%d/%d\\n\", base / 16777216, base / 65536 % 256, base / 256 % 256,")
                .append(" base % 256, prefix }\n")
                .append("    { put(n(c[1]), c[2] + 0) }'\n")
                .append("}\n")
                // Fails, setting nothing, for a destination without such an address, and for one that is not inside a
                // connected network: its blocks would be more specific than the connected routes it leaves alone whole.
                .append("blackhole_around() {\n")
                .append("  ip -4 route show match \"$1\" | grep -q 'proto kernel' || return 1\n")
                .append("  blocks=$(around \"$1\")\n")
                .append("  [ \"$blocks\" != \"$1\" ] || return 1\n")
                .append("  [ -n \"$blocks\" ] || { echo \"left out the route to $1: it covers only addresses of Floci")
                .append(" and of Docker's gateway, and more specific routes\" >&2; return 0; }\n")
                .append("  whole=yes\n")
                .append("  for block in $blocks; do\n")
                .append("    keep=\"${keep}$block ${block%/32} \"\n")
                .append("    case \"$(ip -4 route show exact \"$block\")\" in\n")
                .append("      ''|*'proto ").append(ROUTE_PROTOCOL).append("'*) ip route replace blackhole \"$block\" proto ")
                .append(ROUTE_PROTOCOL)
                .append(" || { echo \"could not route $block blackhole\" >&2; whole=''; status=1; } ;;\n")
                .append("      *) echo \"kept the route to $block that is not Floci's\" >&2; whole='' ;;\n")
                .append("    esac\n")
                .append("  done\n")
                .append("  [ -z \"$whole\" ] || echo \"").append(SET_REPORT).append("$1\"\n")
                .append("  return 0\n")
                .append("}\n")
                // The device to router $1 named $2, from the address the namespace reaches it at, set as $src: its own on
                // the network the router is on, as a blackhole of the last run may still cover the router's address.
                .append("tunnel() {\n")
                .append("  link=$(ip -4 route show match \"$1\" proto kernel")
                .append(" | sed -n 's/.* dev \\([^ ]*\\) .*src \\([0-9.]*\\).*/\\1 \\2/p' | head -n 1)\n")
                .append("  src=${link#* }\n")
                .append("  [ -n \"$src\" ] || src=$(ip -4 route get \"$1\"")
                .append(" | sed -n 's/.* src \\([0-9.]*\\).*/\\1/p')\n")
                .append("  [ -n \"$src\" ] || return 1\n")
                .append("  case \"$(ip -d link show \"$2\" 2>/dev/null)\" in\n")
                .append("    *\"remote $1 local $src \"*) ;;\n")
                // The kernel sizes the device by its route to the router, and as for an MTU of 1500 where such a
                // blackhole hides that: so by the link, less the outer IP header.
                .append("    *) mtu=\n")
                .append("      [ -z \"$link\" ] || mtu=$(ip link show dev \"${link% *}\"")
                .append(" | sed -n 's/.* mtu \\([0-9]*\\) .*/\\1/p')\n")
                .append("      ip link del \"$2\" 2>/dev/null\n")
                .append("      ip link add \"$2\" ${mtu:+mtu $((mtu - 20))} type ipip local \"$src\" remote \"$1\"")
                .append(" || return 1 ;;\n")
                .append("  esac\n")
                .append("  ip addr replace \"$src/32\" dev \"$2\" && ip link set \"$2\" up && tunnels=\"$tunnels $2 \"\n")
                .append("}\n")
                .append("keep=' '\n")
                .append("tunnels=' '\n")
                .append("routed=''\n");
        List<Entry> gatewaysFirst = Stream.concat(routes.stream().filter(route -> route.gatewayIp() != null),
                routes.stream().filter(route -> route.gatewayIp() == null)).toList();
        for (Entry route : gatewaysFirst) {
            Optional<Cidr4> destination = Cidr4.parse(route.destinationCidrBlock());
            boolean blackhole = route.gatewayIp() == null;
            if (destination.isEmpty() || (!blackhole && !isValidIpv4Address(route.gatewayIp()))) {
                continue;
            }
            String device = route.tunnel() && !blackhole ? tunnelDevice(route.gatewayIp()) : null;
            String via = blackhole ? "blackhole" : device != null ? "dev " + device : "via " + route.gatewayIp();
            String cidr = destination.get().toString();
            // iproute2 lists a host route without its /32.
            String listed = cidr.endsWith("/32") ? cidr + " " + cidr.substring(0, cidr.length() - 3) : cidr;
            script.append(blackhole ? "if blackhole_around " + cidr + "; then\n  :\nel" : "")
                    .append("if covers ").append(cidr).append("; then\n")
                    .append("  echo 'left out the route to ").append(cidr)
                    .append(": it covers an address the namespace reaches Floci at' >&2\n")
                    .append("else\n")
                    .append("  keep=\"${keep}").append(listed).append(" \"\n")
                    .append("fi\n")
                    .append("case \"$keep\" in *\" ").append(cidr).append(" \"*)\n")
                    .append("  case \"$(ip -4 route show exact ").append(cidr).append(")\" in\n")
                    .append("    ''|*'proto ").append(ROUTE_PROTOCOL).append("'*) ")
                    .append(device != null ? "tunnel " + route.gatewayIp() + " " + device + " && " : "")
                    .append(blackhole ? "ip route replace blackhole " + cidr : "ip route replace " + cidr + " " + via)
                    .append(device != null ? " src \"$src\"" : "")
                    .append(" proto ").append(ROUTE_PROTOCOL)
                    .append(" && ").append(blackhole ? "" : "routed=\"$routed " + cidr + "\" && ")
                    .append("echo '").append(SET_REPORT).append(cidr).append("'")
                    .append(" || { echo 'could not route ").append(cidr).append(" ")
                    .append(device != null ? "through the router " + route.gatewayIp() : via)
                    .append("' >&2; status=1; } ;;\n")
                    .append("    *) echo 'kept the route to ").append(cidr)
                    .append(" that is not Floci'\"'\"'s' >&2 ;;\n")
                    .append("  esac ;;\n")
                    .append("esac\n");
        }
        return script
                .append("ip -4 route show proto ").append(ROUTE_PROTOCOL)
                .append(" | while read -r type destination rest; do\n")
                .append("  [ \"$type\" = blackhole ] || { destination=$type; type=; }\n")
                .append("  case \"$keep\" in *\" $destination \"*) ;; *) ip route del $type \"$destination\" proto ")
                .append(ROUTE_PROTOCOL).append(" || echo \"could not delete $destination\" >&2 ;; esac\n")
                .append("done\n")
                .append("for device in $(ip -o link show type ipip | sed -n 's/^[0-9]*: \\(").append(TUNNEL_PREFIX)
                .append("[0-9a-f]*\\)[@:].*/\\1/p'); do\n")
                .append("  case \"$tunnels\" in *\" $device \"*) ;; *) ip link del \"$device\" ;; esac\n")
                .append("done\n")
                .append("exit $status\n")
                .toString();
    }

    /** The device the script reaches the router at {@code router} through: its address in hex. */
    public static String tunnelDevice(String router) {
        return TUNNEL_PREFIX + String.format("%08x", Cidr4.parse(router + "/32").orElseThrow().network());
    }

    /**
     * The shell command that prints the IPv4 addresses of {@code host} in an instance's network namespace. The resolver
     * file there completes a name of one label with the domain name of the VPC, and musl's resolver ends with whatever
     * that domain answers, unless it is NXDOMAIN. So such a name is looked up as it stands first.
     */
    public static String lookup(String host) {
        String completed = "getent ahostsv4 '" + host + "'";
        return host.indexOf('.') >= 0 ? completed : "{ getent ahostsv4 '" + host + ".' || " + completed + "; }";
    }

    /** Whether {@code host} is a name, or an IPv4 address, that {@link #script} can look up. */
    public static boolean isHostName(String host) {
        return host != null && HOST.matcher(host).matches();
    }

    private static boolean isGoing(String state) {
        return "terminated".equalsIgnoreCase(state) || "shutting-down".equalsIgnoreCase(state);
    }

    private static boolean isSet(String s) {
        return s != null && !s.isBlank();
    }
}
