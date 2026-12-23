package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Network;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * The subnets of the Docker networks Floci knows of, which {@link HostListenerAddresses} admits on the bridge side of
 * its listeners. Floci registers a network's subnets as it creates the network, so the first connection from a
 * container on it needs no read of Docker's networks; reads add the rest. A network removed since stays admitted, as
 * {@link BridgeGatewayRelay}'s do: its range is still Docker's to hand out, not a LAN's.
 *
 * <p>The subnets of a VPC's Docker network also carry their VPC ({@link VpcNetworkOwner}), for the listeners of
 * resources in a VPC ({@link HostListenerAddresses#forVpc}). Unlike the subnets, an owner goes with its network: a range
 * Docker hands out again to another VPC's network must never stay the first VPC's. Docker gives no two of its networks
 * overlapping subnets, so when those of two VPCs' networks do overlap, one network is gone and its removal has not been
 * recorded yet: an address both hold is placed in neither VPC ({@link #ownersOf}), whichever subnet is the smaller.
 */
public final class DockerNetworkSubnets {

    private static final Logger LOG = Logger.getLogger(DockerNetworkSubnets.class);

    /** The process's networks: what Floci's own network creation registers, and what its listeners admit. */
    public static final DockerNetworkSubnets PROCESS = new DockerNetworkSubnets();

    /** Docker's default bridge, where a container goes that names no network of its own. */
    static final String DEFAULT_BRIDGE = "bridge";

    /** How long what a read found to carry no VPC stands: a VPC's network may take the range of one removed since. */
    static final long NO_VPC_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Set<String> subnets = ConcurrentHashMap.newKeySet();
    /** The subnets of every network at the last read, whatever its driver: they tell a network, and admit no one. */
    private volatile Set<String> listedSubnets = Set.of();
    /** The networks containers were placed on that were read; each is read once. */
    private final Set<String> placementsRegistered = ConcurrentHashMap.newKeySet();
    /** The VPC each subnet of a VPC's network belongs to, by the subnet and the network's name. */
    private final Map<OwnedSubnet, Owned> owners = new ConcurrentHashMap<>();
    /** Tells which VPC a network Docker lists carries; null until the VPC networks' manager sets its own. */
    private volatile Function<Network, Optional<VpcNetworkOwner>> ownerReader;
    /** What the last read that told owners found; null before the first. */
    private volatile Listed lastListed;
    /** When an owner was registered, against when a read of Docker's networks started; a test sets its own. */
    private volatile LongSupplier ownerClock = System::nanoTime;

    private record OwnedSubnet(String cidr, String network) {}

    private record Owned(VpcNetworkOwner owner, long registeredAt) {}

    /**
     * What a read of Docker's networks that started at {@code readAt} found: the {@code names} and {@code subnets} of
     * those of no VPC, and the {@code gateways} of every one.
     */
    private record Listed(Set<String> names, Set<String> subnets, Set<String> gateways, long readAt) {}

    /** Adds subnets in CIDR form. */
    public void register(Collection<String> cidrs) {
        subnets.addAll(cidrs);
    }

    /**
     * Registers the subnets of the network {@code name} that Floci just created, as Docker reports them, and returns
     * them. A failed read registers nothing: the first connection from the network then waits for a read of Docker's
     * networks.
     */
    public List<String> registerCreated(DockerClient docker, String name) {
        try {
            Network network = docker.inspectNetworkCmd().withNetworkId(name).exec();
            // Floci made it, as a bridge or with the driver its VPC networks are configured with.
            List<String> created = BridgeGatewayRelay.subnetsOfCreated(network);
            register(created);
            return created;
        } catch (RuntimeException e) {
            LOG.debugv("Could not read the subnets of Docker network {0} Floci created: {1}", name, e.getMessage());
            return List.of();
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

    /**
     * Records that the subnets {@code cidrs} of the network {@code network} are {@code owner}'s VPC's, in place of what
     * that network held before. Adds nothing to the subnets admitted: {@link #register} does that.
     */
    public void registerOwned(String network, VpcNetworkOwner owner, Collection<String> cidrs) {
        if (network == null || owner == null || cidrs == null) {
            return;
        }
        Set<String> held = new HashSet<>();
        for (String cidr : cidrs) {
            if (cidr != null && cidr.contains("/")) {
                held.add(cidr.strip());
            }
        }
        owners.keySet().removeIf(subnet -> subnet.network().equals(network) && !held.contains(subnet.cidr()));
        long now = ownerClock.getAsLong();
        for (String cidr : held) {
            owners.put(new OwnedSubnet(cidr, network), new Owned(owner, now));
        }
    }

    /** Forgets the VPC of each subnet of the network {@code network}, as it is removed; other networks keep theirs. */
    public void unregisterOwned(String network) {
        if (network != null) {
            owners.keySet().removeIf(subnet -> subnet.network().equals(network));
        }
    }

    /** Sets what tells, from a network Docker lists, the VPC it carries, for {@link #registerOwners}. */
    public void ownerReader(Function<Network, Optional<VpcNetworkOwner>> reader) {
        this.ownerReader = reader;
    }

    /**
     * Whether a read of Docker's networks tells their owners. Until it does, a subnet without an owner may still be a
     * VPC's, so nothing places an address on no VPC's network.
     */
    boolean tellsOwners() {
        return ownerReader != null;
    }

    /**
     * Whether {@code address}, an IP literal, is in a subnet that a read of the last {@link #NO_VPC_NANOS} found on a
     * network that carries no VPC. The subnets {@link #contains} knows do not say: a VPC's may have been read or
     * registered before its owner was told.
     */
    boolean onNetworkOfNoVpc(String address) {
        return recentlyListed().filter(found -> BridgeGatewayRelay.inAnySubnet(address, found.subnets())).isPresent();
    }

    /**
     * Whether {@code address}, an IP literal, is the gateway of a network such a read found: Docker's side of it, which
     * Docker dials Floci from for a client of a published port, and no container's.
     */
    boolean gateway(String address) {
        return recentlyListed().filter(found -> found.gateways().contains(address)).isPresent();
    }

    /** Whether a read of the last {@link #NO_VPC_NANOS} told the networks' owners. */
    boolean readRecently() {
        return recentlyListed().isPresent();
    }

    /** Whether such a read found the network named {@code network} to carry no VPC. */
    boolean carriesNoVpc(String network) {
        return recentlyListed().filter(found -> found.names().contains(network)).isPresent();
    }

    private Optional<Listed> recentlyListed() {
        Listed found = lastListed;
        return found != null && ownerClock.getAsLong() - found.readAt() < NO_VPC_NANOS ? Optional.of(found)
                : Optional.empty();
    }

    /** The VPC the network named {@code network} carries; empty for a network of no VPC, or one not known. */
    Optional<VpcNetworkOwner> ownerOfNetwork(String network) {
        return owners.entrySet().stream().filter(entry -> entry.getKey().network().equals(network))
                .map(entry -> entry.getValue().owner()).findFirst();
    }

    /**
     * Records the VPC of each of {@code networks}, every network Docker listed in a read that started at
     * {@code readStartedAt} on {@link System#nanoTime}, that {@link #ownerReader} tells. A network it no longer lists is
     * gone, whichever way it went, so its owners go too, unless they were registered after the read started: a network
     * made meanwhile is not in the list yet. What Floci recorded as it made or adopted a network stands: it knows a
     * range Docker does not report, and the account an older label leaves out. The subnets of all of them are kept for
     * {@link #holdsBoth}, also while nothing tells a VPC.
     */
    public void registerOwners(List<Network> networks, long readStartedAt) {
        if (networks == null) {
            return;
        }
        Set<String> all = new HashSet<>();
        networks.forEach(network -> all.addAll(BridgeGatewayRelay.subnetsOfCreated(network)));
        listedSubnets = all;
        Function<Network, Optional<VpcNetworkOwner>> reader = ownerReader;
        if (reader == null) {
            return;
        }
        Set<String> listed = new HashSet<>();
        Set<String> ofNone = new HashSet<>();
        Set<String> noVpc = new HashSet<>();
        Set<String> gateways = new HashSet<>();
        for (Network network : networks) {
            if (network == null || network.getName() == null) {
                continue;
            }
            listed.add(network.getName());
            Set<String> held = new HashSet<>(BridgeGatewayRelay.subnetsOfCreated(network));
            VpcNetworkOwner owner = null;
            for (Map.Entry<OwnedSubnet, Owned> entry : owners.entrySet()) {
                if (entry.getKey().network().equals(network.getName())
                        && !VpcNetworkOwner.UNKNOWN.equals(entry.getValue().owner())) {
                    owner = entry.getValue().owner();
                    held.add(entry.getKey().cidr());
                }
            }
            if (owner == null) {
                owner = readOwner(reader, network);
            }
            String gateway = BridgeGatewayRelay.gatewayOf(network);
            if (gateway != null) {
                gateways.add(gateway);
            }
            if (owner == null) {
                ofNone.add(network.getName());
                noVpc.addAll(held);
            } else {
                registerOwned(network.getName(), owner, held);
            }
        }
        lastListed = new Listed(ofNone, noVpc, gateways, readStartedAt);
        owners.entrySet().removeIf(entry -> !listed.contains(entry.getKey().network())
                && entry.getValue().registeredAt() - readStartedAt < 0);
    }

    /** The VPC {@code network} carries: null for none, {@link VpcNetworkOwner#UNKNOWN} when that cannot be told. */
    private static VpcNetworkOwner readOwner(Function<Network, Optional<VpcNetworkOwner>> reader, Network network) {
        try {
            return reader.apply(network).orElse(null);
        } catch (RuntimeException e) {
            LOG.debugv("Could not tell the VPC of Docker network {0}: {1}", network.getName(), e.getMessage());
            return VpcNetworkOwner.UNKNOWN;
        }
    }

    /**
     * The VPC whose network holds {@code address}, an IP literal. Empty when no VPC's network holds it, and when two
     * VPCs' networks do, which {@link #ownersOf} tells apart.
     */
    public Optional<VpcNetworkOwner> ownerOf(String address) {
        Set<VpcNetworkOwner> holders = ownersOf(address);
        return holders.size() == 1 ? Optional.of(holders.iterator().next()) : Optional.empty();
    }

    /**
     * Every VPC whose network holds {@code address}, an IP literal: none when it is on no VPC's network, and more than
     * one while the removal of a network whose range another VPC's took over is not recorded yet.
     */
    Set<VpcNetworkOwner> ownersOf(String address) {
        Set<VpcNetworkOwner> holders = new HashSet<>();
        owners.forEach((subnet, owned) -> {
            if (BridgeGatewayRelay.inSubnet(address, subnet.cidr())) {
                holders.add(owned.owner());
            }
        });
        return holders;
    }

    /** The clock owners are registered by; a test sets its own. */
    void ownerClock(LongSupplier clock) {
        this.ownerClock = clock;
    }

    /**
     * Whether one Docker network's subnet holds both {@code address} and {@code other}, IP literals. Every network at
     * the last read counts here, also one with a driver whose subnets {@link #contains} leaves out, as an overlay's.
     */
    boolean holdsBoth(String address, String other) {
        return Stream.concat(subnets.stream(), listedSubnets.stream()).anyMatch(subnet ->
                BridgeGatewayRelay.inSubnet(address, subnet) && BridgeGatewayRelay.inSubnet(other, subnet));
    }

    /** Whether {@code address}, an IP literal, lies in one of the subnets. */
    public boolean contains(String address) {
        return BridgeGatewayRelay.inAnySubnet(address, subnets);
    }
}
