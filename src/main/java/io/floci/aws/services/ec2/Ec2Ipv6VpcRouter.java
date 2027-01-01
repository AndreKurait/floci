package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.services.ec2.net.HelperScripts;
import io.floci.aws.services.ec2.net.VpcIpv6Blocks;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.core.docker.ContainerExec;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The IPv6 path between VPCs for guests with IPv6 (FLOCI_SERVICES_EC2_GUEST_IPV6): one helper namespace per Floci
 * that forwards IPv6 and joins each VPC network a dual-stack guest attaches to. On each it holds the VPC router's
 * link-local {@code fe80:ec2::1}, the guests' default IPv6 gateway, and routes that VPC's IPv6 block. It carries no
 * IPv4 (its VPC addresses are flushed and it leaves the network Floci starts helpers on).
 *
 * <p>It is the one gate between VPCs, as an instance's own rules name its routes and not the other VPCs. So it drops
 * all but what it names: between public blocks that one VPC alone has, between such a block and a node of an
 * internet-facing load balancer, and within one VPC. It remembers no connection, so what is no longer named stops.
 * The host gets no IPv6 address or route and its forwarding settings are unchanged.
 */
final class Ec2Ipv6VpcRouter {

    private static final Logger LOG = Logger.getLogger(Ec2Ipv6VpcRouter.class);
    static final String SERVICE = "ec2-ipv6-router";
    static final String LABEL = "floci.ec2.ipv6-router";
    private static final String NODE_MARK = "0xf10d0";
    private static final int NODE_TABLE = 7102;
    /** How the script ends that has written the sets and could not take every withdrawn route away. */
    private static final int ROUTE_STAYS = 10;

    private final DockerClient docker;
    private final ContainerBuilder containers;
    private final ContainerLifecycleManager lifecycle;
    private final EmulatorConfig config;
    private final VpcNetworkManager networks;
    private final BridgedIpv6Filter hostFilter;
    private final Supplier<VpcIpv6Blocks> vpcBlocks;
    /** Those that write in the router: what is late there must not bring back what was withdrawn since. */
    private final HelperScripts scripts;
    /** The network each VPC block is routed to, one for each block. Changed with the route, holding this monitor. */
    private final Map<String, String> joined = new TreeMap<>();
    /** The destinations that may have a route in the router. Changed holding this monitor. */
    private final Set<String> routes = new TreeSet<>();
    /** The elements of the router's sets as last written, null when that is not certain. */
    private String permitted;
    /** The helper of the load balancer node served at each IPv6 address. */
    private final Map<String, String> served = new ConcurrentHashMap<>();
    private volatile String containerId;
    private volatile String startNetwork;
    /** How long a command has. */
    int commandSeconds = 30;

    Ec2Ipv6VpcRouter(DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                     EmulatorConfig config, VpcNetworkManager networks, Supplier<VpcIpv6Blocks> vpcBlocks) {
        this(docker, containers, lifecycle, config, networks, vpcBlocks, new BridgedIpv6Filter(docker));
    }

    Ec2Ipv6VpcRouter(DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                     EmulatorConfig config, VpcNetworkManager networks, Supplier<VpcIpv6Blocks> vpcBlocks,
                     BridgedIpv6Filter hostFilter) {
        this.docker = docker;
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.config = config;
        this.networks = networks;
        this.vpcBlocks = vpcBlocks;
        this.hostFilter = hostFilter;
        this.scripts = new HelperScripts(docker);
    }

    /** Joins {@code network} at the subnet's reserved router address and routes {@code vpcIpv6Block} there. */
    synchronized void join(String region, String subnetId, String network, String vpcIpv6Block) {
        // Asked each time, as Docker loads the module only when a network needs it.
        hostFilter.warnOnce(network);
        String block = CidrCanonicalizer.canonicalOrSelf(vpcIpv6Block);
        if (!network.equals(joined.get(block))) {
            route(region, subnetId, network, block, null);
            // The network that had the block before has lost its route with this one.
            joined.put(block, network);
            LOG.infov("IPv6 VPC router joined {0} for {1}", network, block);
        }
        permit(vpcBlocks.get());
    }

    /** A VPC got or lost an IPv6 block: forgets one that no VPC has any more, and names anew what may cross. */
    synchronized void blocksChanged() {
        if (containerId == null) {
            return;
        }
        try {
            VpcIpv6Blocks blocks = vpcBlocks.get();
            joined.keySet().retainAll(blocks.all());
            permit(blocks);
        } catch (RuntimeException failure) {
            // The next guest or change tries again. The instances' own rules follow the VPCs' blocks as well.
            LOG.warnv(failure, "Could not tell the IPv6 VPC router which blocks the VPCs have");
        }
    }

    /** Leaves {@code network}, also known as {@code name}, which is about to be removed, and its blocks with it. */
    private synchronized void leave(String network, String name) {
        if (containerId == null) {
            return;
        }
        joined.values().removeIf(held -> held.equals(network) || held.equals(name));
        try {
            docker.disconnectFromNetworkCmd().withContainerId(containerId).withNetworkId(network).withForce(true).exec();
        } catch (RuntimeException failure) {
            // It was not on it, or Docker refuses the removal and is asked again.
            LOG.debugv("The IPv6 VPC router did not leave {0}: {1}", network, failure.getMessage());
        }
        blocksChanged();
    }

    /**
     * Writes the sets that the router's rules name, and then takes the routes away that lead to no VPC and no node any
     * more, unless all is so already. What fails is done by the next call. The sets alone decide what may pass, so a
     * route that stays is no failure of the call.
     */
    private void permit(VpcIpv6Blocks blocks) {
        List<String> left = routes.stream().filter(destination -> !joined.containsKey(destination)
                && !served.containsKey(destination.replace("/128", ""))).toList();
        TreeSet<String> own = new TreeSet<>(joined.keySet());
        own.addAll(served.keySet());
        String elements = elements("vpcs", own)
                + elements("crossing", joined.keySet().stream().filter(blocks.crossing()::contains).toList())
                + elements("nodes", new TreeSet<>(served.keySet()));
        if (elements.equals(permitted) && left.isEmpty()) {
            return;
        }
        permitted = null;
        ContainerExec.Result result = inRouter(permitCommand(elements, left));
        if (result.exitCode() == ROUTE_STAYS) {
            LOG.warnv("The IPv6 VPC router could not take every withdrawn route away. Nothing passes there, and the next"
                    + " change tries again: {0}", result.summary());
        } else {
            requireDone(containerId, result);
            left.forEach(routes::remove);
        }
        permitted = elements;
    }

    private static String elements(String set, Collection<String> elements) {
        String name = "inet floci_ipv6_router " + set;
        return "flush set " + name + "\n"
                + (elements.isEmpty() ? "" : "add element " + name + " { " + String.join(", ", elements) + " }\n");
    }

    private static String[] permitCommand(String elements, List<String> withdrawn) {
        List<String> command = new ArrayList<>(List.of("sh", "-c", """
                set -eu
                printf '%s' "$1" | nft -f -
                shift
                result=0
                for destination; do
                  route=$(ip -6 route show "$destination") || route=unknown
                  [ -z "$route" ] || ip -6 route del "$destination" || result=10
                done
                exit "$result"
                """, "ipv6-router-permit", elements));
        command.addAll(withdrawn);
        return command.toArray(String[]::new);
    }

    /**
     * Routes {@code ipv6Address}, which the load balancer node in {@code helper} has on Floci's Docker network and DNS
     * gives to clients, to the node's VPC interface, the one with {@code privateAddress}. The router stays off the
     * Docker network, so nothing else there becomes reachable. False when it cannot be done, and then nothing is left.
     */
    boolean serve(String region, String subnetId, String network, String helper, String privateAddress,
               String ipv6Address) {
        hostFilter.warnOnce(network);
        String nodeLinkLocal = nodeLinkLocal(privateAddress);
        served.put(ipv6Address, helper);
        try {
            runIn(helper, nodeCommand(privateAddress, nodeLinkLocal, ipv6Address));
            synchronized (this) {
                route(region, subnetId, network, ipv6Address + "/128", nodeLinkLocal);
                permit(vpcBlocks.get());
            }
            return true;
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Guests with IPv6 reach the load balancer node at {0} over IPv4 only", ipv6Address);
            withdraw(helper);
            return false;
        }
    }

    /**
     * Takes the route to the node in {@code helper} away, and in the node what answers by the router. Called before the
     * helper goes, since Docker may then give its address to another container. A node that has that address already
     * keeps its route.
     */
    void withdraw(String helper) {
        served.forEach((ipv6Address, node) -> {
            if (!helper.equals(node)) {
                return;
            }
            try {
                synchronized (this) {
                    if (served.remove(ipv6Address, helper) && containerId != null) {
                        permit(vpcBlocks.get());
                    }
                }
                if (lifecycle.isContainerRunning(helper)) {
                    runIn(helper, nodeWithdrawal());
                }
            } catch (RuntimeException failure) {
                // The next guest or change tries again. No guest's own rules let it send there any more.
                LOG.warnv(failure, "Could not take back the IPv6 route to the load balancer node at {0}", ipv6Address);
            }
        });
    }

    private void runIn(String container, String... command) {
        requireDone(container, ContainerExec.run(docker, container, command, commandSeconds));
    }

    private void runInRouter(String... command) {
        requireDone(containerId, inRouter(command));
    }

    /** Runs it once no earlier command writes in the router any more. The script finds its arguments as elsewhere. */
    private ContainerExec.Result inRouter(String... command) {
        return scripts.run(containerId, command[2], commandSeconds, Arrays.copyOfRange(command, 4, command.length));
    }

    private static void requireDone(String container, ContainerExec.Result result) {
        result.throwIfTimedOut(container);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("IPv6 routing command failed: " + result.summary());
        }
    }

    /** Routes {@code destination} on {@code network}, {@code via} a neighbor there or directly when that is null. */
    private void route(String region, String subnetId, String network, String destination, String via) {
        // Docker's IPAM holds no VPC range in an isolated address space: there the router takes a transport address.
        boolean isolated = networks.isolatesAddressSpaces();
        String address = isolated ? null : networks.ipv6RouterAddress(region, subnetId)
                .orElseThrow(() -> new IllegalStateException("No IPv6 router address for subnet " + subnetId));
        String id = ensureStarted();
        try {
            ContainerNetwork endpoint = VpcNetworkManager.ipv6Endpoint();
            if (!isolated) {
                endpoint.withIpamConfig(new ContainerNetwork.Ipam().withIpv4Address(address));
            }
            docker.connectToNetworkCmd().withContainerId(id).withNetworkId(network).withContainerNetwork(endpoint)
                    .exec();
        } catch (RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            if (!message.contains("already exists")) {
                throw e;
            }
        }
        String macAddress = endpointMacAddress(id, network);
        routes.add(destination);
        try {
            runInRouter(joinCommand(macAddress, destination, via));
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Cannot route " + destination + " on " + network + ": "
                    + failure.getMessage(), failure);
        }
        String leave = startNetwork;
        if (leave != null) {
            // Now that it holds a VPC network, drop the one it was started on: it never talks to Floci.
            docker.disconnectFromNetworkCmd().withContainerId(id).withNetworkId(leave).withForce(true).exec();
            startNetwork = null;
        }
    }

    /**
     * Removes the router when its Floci stops, as the NAT namespaces and the AWS API bridge are retired: it serves
     * only this deployment, and a later Floci starts its own under its own identity.
     */
    synchronized void retire() {
        String id = containerId;
        if (id == null) {
            return;
        }
        lifecycle.stopAndRemove(id, null, 0);
        scripts.removed(id);
        containerId = null;
        startNetwork = null;
        joined.clear();
        served.clear();
        routes.clear();
        permitted = null;
        networks.setIpv6RouterLeaves(null);
    }

    private String ensureStarted() {
        String id = containerId;
        if (id != null) {
            return id;
        }
        String image = config.services().ec2().metadataHelperImage();
        LocallyBuiltHelperImage.ensureBuilt(docker, containers, image, Ec2MetadataNamespace.DEFAULT_IMAGE,
                "/docker/network-helper.Dockerfile");
        String name = ContainerStorageHelper.resourceName(config, SERVICE, null, "deployment");
        // A Floci that was killed could not retire its router.
        ContainerStorageHelper.removeStaleExactNameStrict(config, lifecycle, name, true);
        ContainerSpec spec = containers.newContainer(image)
                .withName(name)
                .withDockerNetwork(Optional.empty())
                .withCapAdd("NET_ADMIN")
                .withNetworkSysctl("net.ipv6.conf.all.disable_ipv6", "0")
                .withNetworkSysctl("net.ipv6.conf.default.disable_ipv6", "0")
                .withNetworkSysctl("net.ipv6.conf.all.forwarding", "1")
                .withNetworkSysctl("net.ipv6.conf.default.ndisc_notify", "1")
                .withNetworkSysctl("net.ipv4.ip_forward", "0")
                .withIdleProcess()
                .withLabels(Map.of(LABEL, "true",
                        ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                        ContainerStorageHelper.SERVICE_LABEL, SERVICE))
                .build();
        id = lifecycle.createAndStart(spec).containerId();
        try {
            // Written before it joins any VPC's network, while it may still have a default route on the one it starts on.
            // A sender must be where the route back to it leads: the groups at the other end judge by its address.
            // An address that nobody has gets no answer, as on the internet, not one that says so.
            // No guest is told to leave the router out: it would keep that way for seconds after the block has moved.
            requireDone(id, scripts.close(id, """
                    set -eu
                    nft -f - <<'FLOCI_RULES'
                    add table inet floci_ipv6_router
                    add set inet floci_ipv6_router vpcs { type ipv6_addr; flags interval; auto-merge; }
                    add set inet floci_ipv6_router crossing { type ipv6_addr; flags interval; }
                    add set inet floci_ipv6_router nodes { type ipv6_addr; }
                    add chain inet floci_ipv6_router forward { type filter hook forward priority filter; policy drop; }
                    flush chain inet floci_ipv6_router forward
                    add rule inet floci_ipv6_router forward fib saddr . iif oif missing counter drop
                    add rule inet floci_ipv6_router forward ip6 saddr @vpcs ip6 daddr @vpcs fib daddr . iif oif exists counter accept
                    add rule inet floci_ipv6_router forward ip6 saddr @crossing ip6 daddr @crossing counter accept
                    add rule inet floci_ipv6_router forward ip6 saddr @crossing ip6 daddr @nodes counter accept
                    add rule inet floci_ipv6_router forward ip6 saddr @nodes ip6 daddr @crossing counter accept
                    add rule inet floci_ipv6_router forward counter drop
                    add chain inet floci_ipv6_router output { type filter hook output priority filter; }
                    flush chain inet floci_ipv6_router output
                    add rule inet floci_ipv6_router output icmpv6 type nd-redirect counter drop
                    FLOCI_RULES
                    ip -6 route replace blackhole default
                    """, commandSeconds));
        } catch (RuntimeException failure) {
            lifecycle.stopAndRemove(id, null, 0);
            scripts.removed(id);
            throw failure;
        }
        startNetwork = networkToLeave(spec.networkMode()).orElse(null);
        containerId = id;
        networks.setIpv6RouterLeaves(this::leave);
        return id;
    }

    private String endpointMacAddress(String id, String network) {
        Map<String, ContainerNetwork> attached = docker.inspectContainerCmd(id).exec()
                .getNetworkSettings().getNetworks();
        ContainerNetwork endpoint = attached == null ? null : attached.get(network);
        if (endpoint == null || endpoint.getMacAddress() == null || endpoint.getMacAddress().isBlank()) {
            throw new IllegalStateException("The IPv6 VPC router has no endpoint MAC address on " + network);
        }
        return endpoint.getMacAddress();
    }

    /** The network a started helper sits on that the router leaves once joined: any but none, host or shared. */
    static Optional<String> networkToLeave(String networkMode) {
        if (networkMode == null || networkMode.isBlank() || networkMode.equals("none") || networkMode.equals("host")
                || networkMode.startsWith("container:")) {
            return Optional.empty();
        }
        return Optional.of(networkMode);
    }

    /**
     * On the interface with {@code macAddress}: drop its IPv4 (no IPv4 between VPCs), hold the VPC router's link-local
     * {@code fe80:ec2::1} and route the VPC's IPv6 block on it. The MAC survives the IPv4 flush, so a retry
     * or a second IPv6 block can configure the same interface. Setting the MAC that the interface has makes the kernel
     * announce the gateway, as {@code ndisc_notify} is on: a guest that knows the MAC of a router before this one would
     * send there until it asks again, which it does only after 15 to 50 seconds.
     */
    static String[] joinCommand(String macAddress, String vpcIpv6Block) {
        return joinCommand(macAddress, vpcIpv6Block, null);
    }

    /** As above, for a {@code destination} behind the neighbor {@code via}, unless that is null. */
    static String[] joinCommand(String macAddress, String destination, String via) {
        String script = String.join("\n",
                "set -eu",
                "dev=$(ip -o link show | awk -v a=\"$1\" '{for (i = 1; i < NF; i++)"
                        + " if ($i == \"link/ether\" && tolower($(i+1)) == tolower(a))"
                        + " {sub(/@.*/, \"\", $2); sub(/:$/, \"\", $2); print $2}}' | head -n1)",
                "[ -n \"$dev\" ] || { echo \"no interface has MAC $1\" >&2; exit 3; }",
                "[ \"$(sysctl -n \"net.ipv6.conf.$dev.disable_ipv6\")\" = 0 ]"
                        + " || { echo \"IPv6 is not enabled on attached interface $dev\" >&2; exit 4; }",
                "ip -4 addr flush dev \"$dev\"",
                "ip -6 addr replace fe80:ec2::1/64 dev \"$dev\" nodad",
                "ip -6 route replace \"$2\"" + (via == null ? "" : " via \"$3\"") + " dev \"$dev\"",
                "ip link set dev \"$dev\" address \"$1\"");
        return via == null ? new String[] {"sh", "-c", script, "ipv6-router", macAddress, destination}
                : new String[] {"sh", "-c", script, "ipv6-router", macAddress, destination, via};
    }

    /** The link-local address of a node's VPC interface, made of its IPv4 address there and so its own in the VPC. */
    static String nodeLinkLocal(String privateAddress) {
        byte[] address = InetAddress.ofLiteral(privateAddress).getAddress();
        return "fe80:ec2::1:%02x%02x:%02x%02x".formatted(address[0], address[1], address[2], address[3]);
    }

    /**
     * On the node's interface with {@code privateAddress}: hold {@code linkLocal} for the router to send to, and answer
     * by the router what came from it. The node's other routes lead to Docker's gateway, so what arrives for
     * {@code ipv6Address} gets a mark, the kernel gives that to the connection ({@link CallerRelay#ACCEPT_MARK}), and a
     * rule routes by it. Clients on the Docker network are answered there as before, and none of their addresses is
     * taken from a VPC. The node forwards no IPv6.
     */
    static String[] nodeCommand(String privateAddress, String linkLocal, String ipv6Address) {
        String script = String.join("\n",
                "set -eu",
                "dev=$(ip -o -4 addr show | awk -v a=\"$1\" '{split($4, p, \"/\"); sub(/@.*/, \"\", $2);"
                        + " if (p[1] == a) print $2}' | head -n1)",
                "[ -n \"$dev\" ] || { echo \"no interface holds $1\" >&2; exit 3; }",
                "[ \"$(sysctl -n \"net.ipv6.conf.$dev.disable_ipv6\")\" = 0 ]"
                        + " || { echo \"IPv6 is not enabled on attached interface $dev\" >&2; exit 4; }",
                "docker=$(ip -o -6 addr show | awk -v a=\"$3\" '{split($4, p, \"/\"); if (p[1] == a) print $4}' | head -n1)",
                "[ -n \"$docker\" ] || { echo \"no interface holds $3\" >&2; exit 5; }",
                "ip -6 addr replace \"$2/64\" dev \"$dev\" nodad",
                "ip -6 route replace default via fe80:ec2::1 dev \"$dev\" table " + NODE_TABLE,
                "ip -6 rule show | grep -q 'fwmark " + NODE_MARK + " '"
                        + " || ip -6 rule add fwmark " + NODE_MARK + " lookup " + NODE_TABLE + " pref " + NODE_TABLE,
                "nft -f - <<FLOCI_RULES",
                "add table inet floci_ipv6_frontend",
                "add chain inet floci_ipv6_frontend arriving { type filter hook prerouting priority mangle; }",
                "flush chain inet floci_ipv6_frontend arriving",
                "add rule inet floci_ipv6_frontend arriving iifname \"$dev\" ip6 saddr $docker counter drop",
                "add rule inet floci_ipv6_frontend arriving iifname \"$dev\" ip6 daddr $3 meta mark set " + NODE_MARK,
                "add chain inet floci_ipv6_frontend passing { type filter hook forward priority filter; }",
                "flush chain inet floci_ipv6_frontend passing",
                "add rule inet floci_ipv6_frontend passing meta nfproto ipv6 counter drop",
                "FLOCI_RULES");
        return new String[] {"sh", "-c", script, "ipv6-frontend", privateAddress, linkLocal, ipv6Address};
    }

    /** Leaves nothing of {@link #nodeCommand} but the ban on forwarding. */
    static String[] nodeWithdrawal() {
        String script = String.join("\n",
                "set -eu",
                "nft add table inet floci_ipv6_frontend",
                "nft add chain inet floci_ipv6_frontend arriving",
                "nft flush chain inet floci_ipv6_frontend arriving",
                "ip -6 rule del fwmark " + NODE_MARK + " lookup " + NODE_TABLE + " 2>/dev/null || true",
                "ip -6 route flush table " + NODE_TABLE + " 2>/dev/null || true",
                "ip -o -6 addr show | awk '$4 ~ /^fe80:ec2::1:/ {print $2, $4}' | while read -r dev address; do",
                "  ip -6 addr del \"$address\" dev \"$dev\"",
                "done");
        return new String[] {"sh", "-c", script, "ipv6-frontend-withdraw"};
    }
}
