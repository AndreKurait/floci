package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Network;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The subnets of the Docker networks Floci knows of, which {@link HostListenerAddresses} admits on the bridge side of
 * its listeners. Floci registers a network's subnets as it creates the network, so the first connection from a
 * container on it needs no read of Docker's networks; reads add the rest. A network removed since stays admitted, as
 * {@link BridgeGatewayRelay}'s do: its range is still Docker's to hand out, not a LAN's.
 */
public final class DockerNetworkSubnets {

    private static final Logger LOG = Logger.getLogger(DockerNetworkSubnets.class);

    /** The process's networks: what Floci's own network creation registers, and what its listeners admit. */
    public static final DockerNetworkSubnets PROCESS = new DockerNetworkSubnets();

    /** Docker's default bridge, where a container goes that names no network of its own. */
    static final String DEFAULT_BRIDGE = "bridge";

    private final Set<String> subnets = ConcurrentHashMap.newKeySet();
    /** The networks containers were placed on that were read; each is read once. */
    private final Set<String> placementsRegistered = ConcurrentHashMap.newKeySet();

    /** Adds subnets in CIDR form. */
    public void register(Collection<String> cidrs) {
        subnets.addAll(cidrs);
    }

    /**
     * Registers the subnets of the network {@code name} that Floci just created, as Docker reports them. A failed
     * read registers nothing: the first connection from the network then waits for a read of Docker's networks.
     */
    public void registerCreated(DockerClient docker, String name) {
        try {
            Network network = docker.inspectNetworkCmd().withNetworkId(name).exec();
            // Floci made it, as a bridge or with the driver its VPC networks are configured with.
            register(BridgeGatewayRelay.subnetsOfCreated(network));
        } catch (RuntimeException e) {
            LOG.debugv("Could not read the subnets of Docker network {0} Floci created: {1}", name, e.getMessage());
        }
    }

    /**
     * Registers, once, the subnets of the network {@code name} a container is being placed on, when it is a Docker
     * {@code bridge} network ({@link BridgeGatewayRelay#subnetsOf}): Docker's default bridge, or a network Floci did
     * not create, such as a compose project's. Nothing else registers those, so the first datagram from each new
     * container on one, its first DNS query among them, would otherwise be dropped until a read of Docker's networks
     * learned its source. A network read is not read again; a read that fails registers nothing, and the next container
     * placed there reads it again.
     */
    public void registerPlacement(DockerClient docker, String name) {
        if (name == null || name.isBlank() || placementsRegistered.contains(name)) {
            return;
        }
        try {
            Network network = docker.inspectNetworkCmd().withNetworkId(name).exec();
            register(BridgeGatewayRelay.subnetsOf(List.of(network)));
            placementsRegistered.add(name);
        } catch (RuntimeException e) {
            LOG.debugv("Could not read the subnets of Docker network {0}: {1}", name, e.getMessage());
        }
    }

    /** Whether {@code address}, an IP literal, lies in one of the subnets. */
    public boolean contains(String address) {
        return BridgeGatewayRelay.inAnySubnet(address, subnets);
    }
}
