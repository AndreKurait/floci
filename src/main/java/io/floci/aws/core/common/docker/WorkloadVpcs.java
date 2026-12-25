package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.dns.ClientVpcs;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The VPC of the workload behind an address on a Docker network of no VPC. A container in a VPC may be on such a
 * network too, as a function in a VPC is on the one Floci's containers share, and what it dials from there comes from
 * an address that tells no VPC. The container that holds the address tells it, by the VPC networks it is on as well and
 * by its label ({@link WorkloadVpcLabel}) or the service it is of ({@link ContainerVpcSource}). So do the containers
 * that share its network, as an instance does its firewall helper's, and the services that know their workloads by
 * address ({@link ClientVpcs}). All that tell must agree.
 *
 * <p>An address passes from one container to the next, so nothing is remembered of it: each answer comes from a read
 * of the running containers that started after the question. The questions waiting share one read, and the reads start
 * {@link #READ_GAP_NANOS} apart, so a burst of connections costs a few.
 */
final class WorkloadVpcs {

    private static final Logger LOG = Logger.getLogger(WorkloadVpcs.class);
    /** The least time between the starts of two reads of the running containers. */
    static final long READ_GAP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /** The network mode of a container that shares another's network, before that one's id. */
    private static final String JOINED = "container:";

    /**
     * What is known of the workload at an address.
     *
     * @param networks the VPCs whose networks its container is on, with its address there
     * @param vpcs     every VPC it is said to be in, those of its networks among them
     * @param certain  whether something tells, all that does could be read, and it agrees
     */
    record Workload(Map<VpcNetworkOwner, InetAddress> networks, Set<VpcNetworkOwner> vpcs, boolean certain) {

        boolean inNoVpc() {
            return certain && vpcs.isEmpty();
        }

        /** The one VPC it is in; empty when it is in none, and when that is not certain. */
        Optional<VpcNetworkOwner> vpc() {
            return certain && vpcs.size() == 1 ? Optional.of(vpcs.iterator().next()) : Optional.empty();
        }
    }

    /**
     * A running container on networks of its own: its address on each, null where Docker gives none, and the
     * {@code containers} there, itself and the containers that joined its network namespace.
     */
    private record Running(Map<String, InetAddress> networks, List<Labelled> containers) {}

    /** A container, as what tells its VPC knows it. */
    private record Labelled(String id, Map<String, String> labels) {}

    private final EmulatorConfig config;
    private final Supplier<List<Container>> containers;
    private final Supplier<Optional<ClientVpcs>> clientVpcs;
    private final Iterable<ContainerVpcSource> services;
    private final DockerNetworkSubnets subnets;
    private final BooleanSupplier networkRead;
    private final SharedRead reads;
    /** The containers the last read that succeeded found running, by each address they have. */
    private volatile Map<InetAddress, List<Running>> running = Map.of();

    /**
     * {@code containers} lists the running containers; {@code clientVpcs} is empty where no service tells;
     * {@code networkRead} reads Docker's networks into {@code subnets} and tells whether it could.
     */
    WorkloadVpcs(EmulatorConfig config, Supplier<List<Container>> containers,
                 Supplier<Optional<ClientVpcs>> clientVpcs, Iterable<ContainerVpcSource> services,
                 DockerNetworkSubnets subnets, BooleanSupplier networkRead, LongSupplier clock) {
        this.config = config;
        this.containers = containers;
        this.clientVpcs = clientVpcs;
        this.services = services;
        this.subnets = subnets;
        this.networkRead = networkRead;
        this.reads = new SharedRead(this::readRunning, READ_GAP_NANOS, clock);
    }

    /**
     * The workload at {@code peer}, which is connected now; empty when Docker cannot be read, or no running container
     * holds the address. Waits for one read of the containers, or two when the first does not list the address yet, as
     * Docker lists a container a moment after it has started it. Never on an event loop.
     */
    Optional<Workload> read(InetAddress peer) {
        List<Running> holders = holders(peer);
        if (holders.isEmpty()) {
            return Optional.empty();
        }
        // A network made since Docker's networks were read is placed by another read.
        boolean placed = holders.stream().allMatch(this::placed)
                || networkRead.getAsBoolean() && holders.stream().allMatch(this::placed);
        return Optional.of(workload(peer, holders, placed));
    }

    /**
     * The ids of the running containers that hold {@code peer}, which is connected now; those that joined another's
     * network are not told. Empty, and waits, as {@link #read} is and does.
     */
    Set<String> containersAt(InetAddress peer) {
        return holders(peer).stream().map(holder -> holder.containers().getFirst().id()).collect(Collectors.toSet());
    }

    /**
     * The security groups in {@code vpc} of the workload at {@code peer}, which is connected now, as its container's
     * label or the service it is of tells them. Empty when nothing does, when what tells disagrees, and as
     * {@link #read} is, whose reads this waits for.
     */
    Optional<WorkloadGroups> groupsAt(InetAddress peer, VpcNetworkOwner vpc) {
        Set<Optional<WorkloadGroups>> said = new HashSet<>();
        for (Running holder : holders(peer)) {
            List<WorkloadGroups> own = holder.containers().stream().flatMap(container -> told(container).stream())
                    .filter(told -> vpc.equals(told.vpc()) && told.groups() != null).map(Told::groups).distinct()
                    .toList();
            said.add(own.size() == 1 ? Optional.of(own.getFirst()) : Optional.empty());
        }
        return said.size() == 1 ? said.iterator().next() : Optional.empty();
    }

    private List<Running> holders(InetAddress peer) {
        for (int attempt = 0; attempt < 2; attempt++) {
            if (!reads.fresh()) {
                return List.of();
            }
            List<Running> holders = running.getOrDefault(peer, List.of());
            if (!holders.isEmpty()) {
                return holders;
            }
        }
        return List.of();
    }

    /** Whether each network {@code container} is on is known to be a VPC's or to be no VPC's. */
    private boolean placed(Running container) {
        return container.networks().keySet().stream()
                .allMatch(name -> subnets.ownerOfNetwork(name).isPresent() || subnets.carriesNoVpc(name));
    }

    /** Two containers hold one address only on networks with address spaces of their own; both must then agree. */
    private Workload workload(InetAddress peer, List<Running> holders, boolean placed) {
        Map<VpcNetworkOwner, InetAddress> networks = new HashMap<>();
        Set<Optional<VpcNetworkOwner>> said = new HashSet<>();
        boolean told = true;
        for (Running holder : holders) {
            Set<Optional<VpcNetworkOwner>> own = new HashSet<>();
            holder.networks().forEach((name, address) -> subnets.ownerOfNetwork(name).ifPresent(vpc -> {
                networks.put(vpc, address);
                own.add(Optional.of(vpc));
            }));
            boolean onVpcNetwork = !own.isEmpty();
            for (Labelled container : holder.containers()) {
                told(container).stream().map(vpc -> Optional.ofNullable(vpc.vpc()))
                        // A VPC's network says more than that none was named.
                        .filter(vpc -> vpc.isPresent() || !onVpcNetwork).forEach(own::add);
            }
            told &= !own.isEmpty();
            said.addAll(own);
        }
        ClientVpcs.Claim claim = clientVpcs.get().map(clients -> clients.claimOf(peer.getHostAddress()))
                .orElse(ClientVpcs.Claim.NONE);
        ClientVpc claimed = claim.vpc();
        if (claimed != null) {
            said.add(Optional.of(new VpcNetworkOwner(claimed.accountId(), claimed.region(), claimed.vpcId())));
            told |= holders.size() == 1;
        }
        Set<VpcNetworkOwner> vpcs = new HashSet<>();
        said.forEach(vpc -> vpc.ifPresent(vpcs::add));
        return new Workload(networks, vpcs, placed && told && claim.certain() && said.size() == 1
                && vpcs.stream().allMatch(VpcNetworkOwner::told));
    }

    /** What the container's label tells of its workload, or else each service that knows the container. */
    private List<Told> told(Labelled container) {
        Optional<Told> label = WorkloadVpcLabel.read(config, container.labels());
        if (label.isPresent()) {
            return List.of(label.get());
        }
        List<Told> told = new ArrayList<>();
        for (ContainerVpcSource service : services) {
            try {
                service.vpcOfContainer(container.id(), container.labels()).ifPresent(told::add);
            } catch (RuntimeException e) {
                LOG.debugv("Could not tell the VPC of container {0}: {1}", container.id(), e.getMessage());
                told.add(Told.UNKNOWN);
            }
        }
        return told;
    }

    private boolean readRunning() {
        try {
            List<Container> listed = containers.get();
            Map<String, List<Labelled>> joined = new HashMap<>();
            for (Container container : listed) {
                String network = container.getHostConfig() == null ? null : container.getHostConfig().getNetworkMode();
                if (network != null && network.startsWith(JOINED)) {
                    joined.computeIfAbsent(network.substring(JOINED.length()), ignored -> new ArrayList<>())
                            .add(labelled(container));
                }
            }
            Map<InetAddress, List<Running>> byAddress = new HashMap<>();
            for (Container container : listed) {
                Map<String, ContainerNetwork> attached = container.getNetworkSettings() == null
                        || container.getNetworkSettings().getNetworks() == null ? Map.of()
                        : container.getNetworkSettings().getNetworks();
                Map<String, InetAddress> networks = new HashMap<>();
                Set<InetAddress> addresses = new HashSet<>();
                attached.forEach((name, network) -> {
                    networks.put(name, address(network.getIpAddress()).orElse(null));
                    address(network.getIpAddress()).ifPresent(addresses::add);
                    address(network.getGlobalIPv6Address()).ifPresent(addresses::add);
                });
                List<Labelled> workloads = new ArrayList<>(List.of(labelled(container)));
                workloads.addAll(joined.getOrDefault(container.getId(), List.of()));
                Running found = new Running(networks, workloads);
                addresses.forEach(address -> byAddress.computeIfAbsent(address, ignored -> new ArrayList<>())
                        .add(found));
            }
            running = byAddress;
            return true;
        } catch (RuntimeException e) {
            LOG.debugv("Could not list the running containers to tell a peer''s VPC: {0}", e.getMessage());
            return false;
        }
    }

    private static Labelled labelled(Container container) {
        return new Labelled(container.getId(), container.getLabels() == null ? Map.of() : container.getLabels());
    }

    private static Optional<InetAddress> address(String literal) {
        if (literal == null || !NetworkExposureGuard.isIpLiteral(literal)) {
            return Optional.empty();
        }
        try {
            return Optional.of(InetAddress.getByName(literal));
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
    }
}
