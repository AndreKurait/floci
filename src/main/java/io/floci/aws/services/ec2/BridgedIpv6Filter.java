package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Whether this host sends IPv6 between the containers of one Docker network through its ip6tables rules, as the kernel
 * module br_netfilter does by default. Docker 27 and later set those rules to drop what none accepts, and accept IPv6
 * only on networks that Docker gave IPv6 itself. A VPC's network is IPv4-only to Docker, so the IPv6 between its guests
 * is lost there unless a rule of the host accepts it. Docker 28.2 and later also drop, in the raw table and so before
 * such a rule, what reaches the address of a container on another network, as a load balancer's node has it. The rules
 * cannot be read without rights on the host's network.
 *
 * <p>The setting is one of the network namespace that holds the bridges, and every namespace has its own. So it is
 * read only where the network's bridge is among this process' interfaces. A Floci in a container with a network of its
 * own, or with a Docker on another machine, cannot tell.
 */
final class BridgedIpv6Filter {

    private static final Logger LOG = Logger.getLogger(BridgedIpv6Filter.class);
    private static final String EVERY_BRIDGE = "proc/sys/net/bridge/bridge-nf-call-ip6tables";
    private static final String INTERFACES = "proc/net/dev";

    private final DockerClient docker;
    private final Path root;
    private final AtomicBoolean warned = new AtomicBoolean();

    BridgedIpv6Filter(DockerClient docker) {
        this(docker, Path.of("/"));
    }

    /** {@code root} holds the host's proc and sys. */
    BridgedIpv6Filter(DockerClient docker, Path root) {
        this.docker = docker;
        this.root = root;
    }

    /** Logs, once, that the host filters the IPv6 on {@code network} and what its owner can do. */
    void warnOnce(String network) {
        if (warned.get()) {
            return;
        }
        filteredBridge(network).filter(bridge -> warned.compareAndSet(false, true)).ifPresent(bridge -> LOG.warnv(
                "IPv6 between EC2 instances, and from them to dual-stack load balancers, may get no answer. The kernel"
                        + " module br_netfilter of this host applies its ip6tables rules to IPv6 on Docker bridges."
                        + " Docker sets them to drop what no rule accepts, version 27 at each start and later ones when"
                        + " they turn IPv6 forwarding on, and adds no rule for the network of a VPC. From version 28.2"
                        + " on it also drops, before the chain DOCKER-USER, what instances send to a load balancer."
                        + " Unless the host is a Kubernetes node, its owner can end the filtering on every bridge, also"
                        + " of its other networks, with \"sysctl net.bridge.bridge-nf-call-ip6tables=0\". For IPv6"
                        + " between instances alone it is enough to accept it on the bridge of each VPC network, here"
                        + " with \"ip6tables -I DOCKER-USER -i {0} -o {0} -j ACCEPT\".",
                bridge.startsWith(VpcNetworkManager.BRIDGE_PREFIX) ? VpcNetworkManager.BRIDGE_PREFIX + "+" : bridge));
    }

    /** The bridge of {@code network} if the host filters IPv6 on it. Empty if it does not, or if this cannot tell. */
    Optional<String> filteredBridge(String network) {
        try {
            Path everyBridge = root.resolve(EVERY_BRIDGE);
            if (!Files.exists(everyBridge)) {
                return Optional.empty();
            }
            String bridge = VpcNetworkManager.bridgeOf(docker.inspectNetworkCmd().withNetworkId(network).exec());
            boolean here = Files.readAllLines(root.resolve(INTERFACES)).stream()
                    .anyMatch(line -> line.strip().startsWith(bridge + ":"));
            return here && (isOn(everyBridge) || isOn(root.resolve("sys/class/net/" + bridge
                    + "/bridge/nf_call_ip6tables"))) ? Optional.of(bridge) : Optional.empty();
        } catch (IOException | RuntimeException failure) {
            LOG.debugv(failure, "Cannot tell whether the host filters IPv6 on the Docker network {0}", network);
            return Optional.empty();
        }
    }

    private static boolean isOn(Path setting) throws IOException {
        return !Files.readString(setting).strip().equals("0");
    }
}
