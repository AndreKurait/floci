package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.EndpointRelays;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.RelayLogs;
import io.floci.aws.core.common.docker.SocatProxyPreface;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.RouteTable;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Endpoints served at their own address in a subnet, as an AWS service puts a network interface in a subnet for an
 * endpoint of a resource it runs there. A relay container joins the VPC's Docker network at an address EC2 leases
 * from the subnet, listens on the endpoint's port and forwards each connection to the Floci listener that serves the
 * endpoint, so endpoints in one VPC can share a port, each at its own address. One relay can listen on several
 * ports, as a load balancer node serves each of its listeners at its one address, or on none, holding the address for
 * ports to come.
 *
 * <p>A relay holds no state worth keeping: {@link #stopAll} removes every one when Floci stops, and a restart serves
 * each endpoint again at the address it held, which the owning service keeps with the endpoint. The relay also
 * listens on its address on Floci's own network, which no endpoint reports. The leases, and the subnet and VPC
 * dependencies they answer for EC2, are {@link VpcContainerLeases}'.
 *
 * <p>Every relay that may exist is written down in its {@link Placements}, from just before it starts until Docker
 * confirms it removed, so one Docker leaves behind is never lost: its target port stays taken
 * ({@link #targetsPort}), and a restart removes it or, when Docker still does not confirm that, leases its address
 * again ({@link #recoverAll}). A relay Docker does not confirm removed is stopped, so that it forwards nothing while
 * it stays.
 */
public final class VpcAddressRelays implements EndpointRelays {

    private static final Logger LOG = Logger.getLogger(VpcAddressRelays.class);
    private static final int LOCK_STRIPES = 64;
    /** Where a relay that names its clients keeps the script that does, and what tells the script the target. */
    private static final String PREFACE_SCRIPT = "/tmp/floci-preface.sh";
    private static final String PREFACE_TARGET = "FLOCI_RELAY_TARGET";

    private final VpcContainerLeases leases;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;
    private final String service;
    private final String image;
    /** The network the relays reach their targets on, or null for Floci's default; asked for as a relay starts. */
    private final Supplier<String> network;
    /** Labels each relay carries beside its identity, such as a backend network's member label. */
    private final Map<String, String> extraLabels;
    private final Placements placements;
    /** Programs the relays' VPC routes ({@link VpcAddressRelayRoutes#none} when they get none). */
    private final VpcAddressRelayRoutes routes;
    /** The relay serving each endpoint, by the endpoint's relay id. */
    private final Map<String, Served> served = new ConcurrentHashMap<>();
    /** The relays this Floci started, by container id, each from just before it starts until Docker has removed it. */
    private final Map<String, Placement> started = new ConcurrentHashMap<>();
    /** Locks by endpoint, striped so they stay bounded: a serve and a stop of one endpoint never interleave. */
    private final Object[] locks = new Object[LOCK_STRIPES];
    private volatile RelayLogs relayLogs;

    /**
     * @param leases           leases the relays' addresses
     * @param containerBuilder builds the relay containers
     * @param lifecycleManager starts and removes them
     * @param config           names and labels them
     * @param service          the service whose endpoints they serve, as the {@code io.floci.service} label and the
     *                         first part of a relay's name, such as {@code "rds-endpoint"}
     * @param image            an image whose entrypoint can be set to {@code socat}
     * @param network          the network the relays share with Floci, which they reach their targets on, as a
     *                         service's {@code docker-network} setting names it, or null for Floci's default
     * @param placements       where the relays that may exist are written down, to outlive a restart
     */
    public VpcAddressRelays(VpcContainerLeases leases, ContainerBuilder containerBuilder,
                            ContainerLifecycleManager lifecycleManager, EmulatorConfig config, String service,
                            String image, String network, Placements placements, VpcAddressRelayRoutes routes) {
        this(leases, containerBuilder, lifecycleManager, config, service, image, () -> network, Map.of(), placements,
                routes);
    }

    /**
     * As the other constructor, for relays whose targets are on a network that is made as it is needed, and that must
     * be labelled to join it, as a service's backend network and its members are.
     *
     * @param network     names the network the relays reach their targets on, made if missing, each time one starts
     * @param extraLabels the labels a relay carries beside its identity
     */
    public VpcAddressRelays(VpcContainerLeases leases, ContainerBuilder containerBuilder,
                            ContainerLifecycleManager lifecycleManager, EmulatorConfig config, String service,
                            String image, Supplier<String> network, Map<String, String> extraLabels,
                            Placements placements, VpcAddressRelayRoutes routes) {
        this.routes = routes;
        this.leases = leases;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
        this.service = service;
        this.image = image;
        this.network = network;
        this.extraLabels = Map.copyOf(extraLabels);
        this.placements = placements;
        for (int i = 0; i < LOCK_STRIPES; i++) {
            locks[i] = new Object();
        }
    }

    /** Makes what the relays print part of the Floci log, so a relay that cannot reach its target is named. */
    public void relayLogs(RelayLogs relayLogs) {
        this.relayLogs = relayLogs;
    }

    /**
     * A port a relay listens on at its address, and what it forwards each connection to.
     *
     * @param targetPort  the port of the target
     * @param targetHost  the target, null for the one the relay names for all its ports
     * @param namesClient whether a PROXY preface that names the client precedes each connection
     *                    ({@link SocatProxyPreface}). Only for a target that reads one, and that takes it from no one
     *                    but these relays ({@link #namesClientsTo(String, int)}): it would believe anyone else's too
     */
    @RegisterForReflection
    public record Forward(int port, int targetPort, String targetHost, boolean namesClient) {

        /** A port forwarded to the relay's own target. */
        public Forward(int port, int targetPort) {
            this(port, targetPort, null);
        }

        /** A port whose target sees the relay as its client. */
        public Forward(int port, int targetPort, String targetHost) {
            this(port, targetPort, targetHost, false);
        }

        /** Reads a port as it was written down, also one from before a relay could name its clients. */
        @JsonCreator
        static Forward read(@JsonProperty("port") int port, @JsonProperty("targetPort") int targetPort,
                            @JsonProperty("targetHost") String targetHost,
                            @JsonProperty("namesClient") Boolean namesClient) {
            return new Forward(port, targetPort, targetHost, Boolean.TRUE.equals(namesClient));
        }

        @Override
        public String toString() {
            return port + "->" + (targetHost == null ? "" : targetHost + ":") + targetPort;
        }
    }

    /**
     * One endpoint to serve: each of its {@code forwards}' ports at an address of {@code subnetId}, relayed to
     * {@code targetHost}, or the target the forward names, on the forward's target port.
     *
     * @param id       the endpoint's relay id, unique among the service's endpoints and valid in a Docker name
     * @param vpcId    the VPC the resource names beside its subnet, or null when it names none
     * @param forwards the ports, each listened on once; none holds the address with nothing listening
     * @param name     the endpoint, for the log
     */
    @RegisterForReflection
    public record Relay(String id, String accountId, String region, String vpcId, String subnetId,
                        List<Forward> forwards, String targetHost, String name) {

        public Relay {
            forwards = List.copyOf(forwards);
        }

        /** An endpoint of one port, relayed to {@code targetHost} on {@code targetPort}. */
        public Relay(String id, String accountId, String region, String vpcId, String subnetId, int port,
                     String targetHost, int targetPort, String name) {
            this(id, accountId, region, vpcId, subnetId, List.of(new Forward(port, targetPort)), targetHost, name);
        }

        /** Reads a relay as it was written down, also one written as a single {@code port} and {@code targetPort}. */
        @JsonCreator
        static Relay read(@JsonProperty("id") String id, @JsonProperty("accountId") String accountId,
                          @JsonProperty("region") String region, @JsonProperty("vpcId") String vpcId,
                          @JsonProperty("subnetId") String subnetId, @JsonProperty("forwards") List<Forward> forwards,
                          @JsonProperty("port") Integer port, @JsonProperty("targetPort") Integer targetPort,
                          @JsonProperty("targetHost") String targetHost, @JsonProperty("name") String name) {
            List<Forward> read = forwards != null ? forwards
                    : port != null && targetPort != null ? List.of(new Forward(port, targetPort)) : List.of();
            return new Relay(id, accountId, region, vpcId, subnetId, read, targetHost, name);
        }
    }

    /** A relay that may exist, and the address it was given. */
    @RegisterForReflection
    public record Placement(Relay relay, String address) {
    }

    /**
     * Where the relays that may exist are written down. The owning service keeps them in its own storage, so they
     * outlive a restart.
     */
    public interface Placements {
        void put(Placement placement);

        void remove(Placement placement);

        List<Placement> all();

        /** Placements kept in the owning service's storage, by account, so a restart finds every one. */
        static Placements stored(AccountAwareStorageBackend<Placement> store) {
            return new Placements() {
                @Override
                public void put(Placement placement) {
                    store.putForAccount(placement.relay().accountId(), placement.relay().id(), placement);
                }

                @Override
                public void remove(Placement placement) {
                    store.deleteForAccount(placement.relay().accountId(), placement.relay().id());
                }

                @Override
                public List<Placement> all() {
                    return store.scanAllAccounts();
                }
            };
        }

        /** Placements kept in memory only, gone with the process. */
        static Placements inMemory() {
            Map<String, Placement> kept = new ConcurrentHashMap<>();
            return new Placements() {
                @Override
                public void put(Placement placement) {
                    kept.put(placement.relay().id(), placement);
                }

                @Override
                public void remove(Placement placement) {
                    kept.remove(placement.relay().id(), placement);
                }

                @Override
                public List<Placement> all() {
                    return new ArrayList<>(kept.values());
                }
            };
        }
    }

    /** {@code givenAddress} is the one the resource has of its own, null for none, whether or not the subnet had it. */
    private record Served(Relay relay, String containerId, String address, String givenAddress) {

        private boolean isAt(String given) {
            return given == null || given.equals(address) || given.equals(givenAddress);
        }
    }

    /** A subnet has no address to give a relay, nor any other relay until it gets one back. */
    public static final class NoAddressException extends IllegalStateException {
        NoAddressException(String message) {
            super(message);
        }
    }

    /**
     * Serves {@code relay} and returns its address: at {@code preferredAddress}, the address the endpoint held before,
     * when the subnet still has it to give, and at the next free one otherwise. A relay already serving the same
     * endpoint the same way is kept, and one serving it another way, such as to another target port, is replaced,
     * keeping its address when it can.
     *
     * @throws NoAddressException    when the subnet has no address to give: EC2 does not know it, its VPC has no
     *                               Docker-backed network, or every address is held
     * @throws IllegalStateException when Docker does not confirm the endpoint's earlier relay removed, or does not
     *                               start this one. A relay it does not confirm removed is stopped, and stays tracked
     *                               ({@link #address}) until a later stop or serve removes it
     */
    public String serve(Relay relay, String preferredAddress) {
        return serve(relay, preferredAddress, null);
    }

    /**
     * {@link #serve(Relay, String)} at {@code givenAddress}, the one the resource was given of its own, when the subnet
     * has it to give. A relay at another address is replaced for it, once: where the VPC's network cannot give it, the
     * endpoint keeps the address it has.
     */
    public String serve(Relay relay, String preferredAddress, String givenAddress) {
        synchronized (lock(relay.id())) {
            return serveLocked(relay, preferredAddress, givenAddress);
        }
    }

    private String serveLocked(Relay relay, String preferredAddress, String givenAddress) {
        Served current = served.get(relay.id());
        if (current != null && current.relay().equals(relay) && current.isAt(givenAddress)
                && running(current.containerId())) {
            return current.address();
        }
        List<String> wanted = Stream.of(givenAddress, current != null ? current.address() : preferredAddress)
                .filter(Objects::nonNull).distinct().toList();
        stopLocked(relay.id());
        // Docker refuses a second container under the name, so one it still has, however it came to be, goes.
        lifecycleManager.removeIfExistsStrict(containerName(relay.id()));
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(containerName(relay.id()))
                .withDockerNetwork(Optional.ofNullable(network.get()))
                // The relay is on its target's network and in a VPC: it relays its ports, and routes nothing between.
                .withNetworkSysctl("net.ipv4.ip_forward", "0")
                .withHostDockerInternalOnLinux();
        command(builder, relay);
        ContainerSpec spec = builder
                .withLabels(labels(relay))
                .withLogRotation()
                .build();
        AtomicReference<String> joinedContainer = new AtomicReference<>();
        AtomicReference<String> address = new AtomicReference<>();
        try {
            String containerId = lifecycleManager.createAndStart(spec, created -> {
                VpcContainerLeases.Lease lease = leases.join(relay.accountId(), relay.region(), relay.vpcId(),
                                relay.subnetId(), created, relay.name(), wanted)
                        .orElseThrow(() -> new NoAddressException("Subnet " + relay.subnetId()
                                + " has no address to serve " + relay.name() + " at"));
                joinedContainer.set(created);
                address.set(lease.address());
                Placement placement = new Placement(relay, lease.address());
                placements.put(placement);
                started.put(created, placement);
            }).containerId();
            served.put(relay.id(), new Served(relay, containerId, address.get(), givenAddress));
            RelayLogs logs = relayLogs;
            if (logs != null) {
                logs.follow(containerId, relay.name());
            }
            LOG.infov("{0} served at {1}, relayed to {2} on ports {3}", relay.name(), address.get(),
                    relay.targetHost(), relay.forwards());
            queueRoutes(relay.id());
            return address.get();
        } catch (RuntimeException e) {
            String joined = joinedContainer.get();
            if (joined != null) {
                try {
                    lifecycleManager.removeIfExistsStrict(joined);
                    started.remove(joined);
                    leases.releaseIfGone(joined);
                    placements.remove(new Placement(relay, address.get()));
                } catch (RuntimeException removal) {
                    // Docker may run the relay all the same: it is stopped, so it forwards nothing, and tracked with
                    // its address until a later stop or serve removes it.
                    stopForwarding(joined);
                    served.put(relay.id(), new Served(relay, joined, address.get(), givenAddress));
                    e.addSuppressed(removal);
                }
            }
            throw e;
        }
    }

    /**
     * What the relay runs: socat for its one port, as the image's entrypoint, or a shell starting one socat per port
     * and ending once none is left; with no port, a process that only keeps the container, and so the address, held.
     * The shell's script names its positional parameters only, and each socat address follows it as an argument of
     * its own, so no value is ever read as shell syntax. For ports that name their clients the shell first writes down
     * the script each of their connections runs, which reads its target from the environment.
     */
    private static void command(ContainerBuilder.Builder builder, Relay relay) {
        List<Forward> forwards = relay.forwards();
        boolean namesClients = forwards.stream().anyMatch(Forward::namesClient);
        if (forwards.size() == 1 && !namesClients) {
            builder.withEntrypoint(List.of("socat"))
                    .withCmd(List.of(SocatTcpRelay.listen(forwards.getFirst().port()),
                            connect(relay, forwards.getFirst())));
        } else if (forwards.isEmpty()) {
            builder.withEntrypoint(List.of("tail")).withCmd(List.of("-f", "/dev/null"));
        } else {
            StringBuilder script = new StringBuilder();
            List<String> arguments = new ArrayList<>();
            String preface = null;
            if (namesClients) {
                script.append("printf '%s' ").append(argument(arguments,
                        SocatProxyPreface.script("\"$" + PREFACE_TARGET + "\""))).append(" > ").append(PREFACE_SCRIPT)
                        .append("; ");
                preface = argument(arguments, SocatProxyPreface.run(PREFACE_SCRIPT));
            }
            for (Forward forward : forwards) {
                String listen = argument(arguments, SocatTcpRelay.listen(forward.port()));
                String connect = argument(arguments, connect(relay, forward));
                if (forward.namesClient()) {
                    script.append(PREFACE_TARGET).append('=').append(connect).append(" socat ").append(listen)
                            .append(' ').append(preface);
                } else {
                    script.append("socat ").append(listen).append(' ').append(connect);
                }
                script.append(" & ");
            }
            List<String> cmd = new ArrayList<>(List.of(script.append("wait").toString(), "sh"));
            cmd.addAll(arguments);
            builder.withEntrypoint(List.of("sh", "-c")).withCmd(cmd);
        }
    }

    /** Adds {@code value} to the script's {@code arguments} and returns the parameter that expands to it. */
    private static String argument(List<String> arguments, String value) {
        arguments.add(value);
        return "\"${" + arguments.size() + "}\"";
    }

    private static String connect(Relay relay, Forward forward) {
        return SocatTcpRelay.connect(forward.targetHost() != null ? forward.targetHost() : relay.targetHost(),
                forward.targetPort());
    }

    /**
     * Stops serving the endpoint: its relay is removed, by the container it is and by its name, and its address is
     * given back. Nothing happens, and Docker is not asked, for an endpoint no relay serves and none is written down
     * for.
     *
     * @throws IllegalStateException when Docker does not confirm the relay removed: it is stopped, so it forwards
     *                               nothing, and still tracked, keeping its address, so the caller keeps what the
     *                               relay forwarded to, and a later stop or serve tries again
     */
    public void stop(String id) {
        if (id == null) {
            return;
        }
        synchronized (lock(id)) {
            stopLocked(id);
        }
    }

    private void stopLocked(String id) {
        Served current = served.get(id);
        List<Placement> placed = placements.all().stream().filter(placement -> placement.relay().id().equals(id))
                .toList();
        if (current == null && placed.isEmpty()) {
            return;
        }
        try {
            if (current != null) {
                lifecycleManager.removeIfExistsStrict(current.containerId());
            }
            lifecycleManager.removeIfExistsStrict(containerName(id));
        } catch (RuntimeException e) {
            if (current != null) {
                stopForwarding(current.containerId());
            }
            stopForwarding(containerName(id));
            throw new IllegalStateException("Docker did not confirm the relay of endpoint " + id + " removed", e);
        }
        if (current != null) {
            served.remove(id, current);
            started.remove(current.containerId());
            leases.releaseIfGone(current.containerId());
        }
        routes.forget(id);
        placed.forEach(placements::remove);
    }

    /**
     * Stops a relay container Docker did not confirm removed: a relay forwards only while its endpoint is served, so
     * one that stays forwards nothing until a later stop or serve removes it.
     */
    private void stopForwarding(String container) {
        if (!lifecycleManager.stop(container, 0)) {
            LOG.errorv("Docker did not confirm relay {0} stopped either", container);
        }
    }

    /**
     * Programs the VPC routes of every relay of the route table's VPC, as a route or an association of it changed, or
     * a router its routes go through did ({@link VpcRouteTableListener}).
     */
    public void routeTableUpdated(String region, RouteTable routeTable) {
        if (routeTable != null) {
            vpcChanged(routeTable.getOwnerId(), region, routeTable.getVpcId());
        }
    }

    /**
     * Programs the VPC routes of every relay of {@code vpcId}, of {@code accountId} or of any account when null, as a
     * route table or a target its routes go through changed ({@link VpcRouteTableListener}).
     */
    public void vpcChanged(String accountId, String region, String vpcId) {
        if (vpcId == null || region == null) {
            return;
        }
        for (Served current : List.copyOf(served.values())) {
            Relay relay = current.relay();
            if (vpcId.equals(vpcOf(current)) && region.equals(relay.region())
                    && (accountId == null || accountId.equals(relay.accountId()))) {
                queueRoutes(relay.id());
            }
        }
    }

    /** Queues a program of the relay's routes, which reads the relay as it is served when it runs. */
    private void queueRoutes(String id) {
        routes.queue(id, () -> {
            Served current = served.get(id);
            return current == null ? null : new VpcAddressRelayRoutes.Target(current.containerId(),
                    current.relay().accountId(), current.relay().region(), vpcOf(current),
                    current.relay().subnetId(), current.relay().targetHost(), current.relay().name());
        });
    }

    /** The VPC the relay's address is in: its lease's, or the one its resource names. */
    private String vpcOf(Served current) {
        return leases.lease(current.containerId()).map(VpcContainerLeases.Lease::vpcId)
                .orElse(current.relay().vpcId());
    }

    /**
     * Removes every relay, as Floci stops or resets: a restart serves each endpoint again at the address it held. A
     * relay Docker does not confirm removed is logged and stays tracked and written down, which the next start takes
     * up ({@link #recoverAll}).
     */
    public void stopAll() {
        ContainerTeardowns.stopContainers(List.copyOf(served.keySet()), id -> {
            try {
                stop(id);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not remove the relay of endpoint {0}", id);
            }
        }, "Could not remove every relay");
    }

    /** Removes every relay of one account, and fails when Docker does not confirm one of them removed. */
    public void stopAll(String accountId) {
        Set<String> owned = Stream.concat(served.values().stream().map(Served::relay),
                        placements.all().stream().map(Placement::relay))
                .filter(relay -> accountId.equals(relay.accountId())).map(Relay::id).collect(Collectors.toSet());
        AccountPurgeable.purgeEach(owned, this::stop);
    }

    /**
     * As Floci starts, takes up every relay an earlier Floci left. One written down is removed when Docker confirms
     * it, and otherwise stopped, so that it forwards nothing to the earlier Floci's target, and tracked with its
     * address leased again, so its subnet and VPC stay in use and nothing else is given the address, until a later
     * stop or serve removes it; its target port stays taken either way until then.
     * One of this Floci's relays Docker still has that is not written down, as a crash before its placement was
     * written leaves, holds no address and is removed, or stopped when Docker does not confirm that.
     */
    public void recoverAll() {
        Set<String> placed = new HashSet<>();
        for (Placement placement : placements.all()) {
            String id = placement.relay().id();
            placed.add(id);
            synchronized (lock(id)) {
                if (served.containsKey(id)) {
                    continue;
                }
                String name = containerName(id);
                try {
                    lifecycleManager.removeIfExistsStrict(name);
                    placements.remove(placement);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "{0} keeps the relay an earlier Floci left, at {1}, stopped until it can be removed",
                            placement.relay().name(), placement.address());
                    stopForwarding(name);
                    leases.reclaim(placement.relay().accountId(), placement.relay().region(),
                                    placement.relay().subnetId(), name, List.of(placement.address()),
                                    placement.relay().name())
                            .ifPresent(lease -> {
                                served.put(id, new Served(placement.relay(), name, lease.address(), null));
                                // Its namespace holds the routes it had then, which may have changed since.
                                routes.mayHoldRoutes(id, name);
                                queueRoutes(id);
                            });
                }
            }
        }
        for (Container survivor : ownRelays()) {
            String id = ContainerStorageHelper.labelValue(survivor.getLabels(), ContainerStorageHelper.RESOURCE_ID_LABEL);
            if (id == null || (!placed.contains(id) && !served.containsKey(id))) {
                try {
                    lifecycleManager.removeIfExistsStrict(survivor.getId());
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Relay {0} an earlier Floci left is stopped until it can be removed",
                            survivor.getId());
                    stopForwarding(survivor.getId());
                }
            }
        }
    }

    /** Stops programming the relays' routes, as Floci shuts down. */
    public void close() {
        routes.close();
    }

    /**
     * Writes down again every relay still tracked, after a reset wiped the service's storage: one Docker did not
     * confirm removed as the reset stopped it keeps its target port taken, and the next start takes it up.
     */
    public void rewritePlacements() {
        for (Served current : List.copyOf(served.values())) {
            placements.put(new Placement(current.relay(), current.address()));
        }
    }

    private List<Container> ownRelays() {
        try {
            return FlociOwnership.listWithAliases(config,
                    FlociOwnership.filter(config, Map.of(ContainerStorageHelper.SERVICE_LABEL, service)),
                    filter -> lifecycleManager.getDockerClient().listContainersCmd().withShowAll(true)
                            .withLabelFilter(filter).exec(),
                    Container::getId, Container::getLabels);
        } catch (RuntimeException e) {
            LOG.warnv("Could not list the {0} relays an earlier Floci may have left: {1}", service, e.getMessage());
            return List.of();
        }
    }

    /**
     * The Docker network a relay joins besides its VPC's: the service's own, else the global one, else Floci's own, as
     * {@link ContainerBuilder#resolveDockerNetwork} picks it. A relay reaches its target over this network.
     */
    public Optional<String> network() {
        return containerBuilder.resolveDockerNetwork(Optional.ofNullable(network.get()));
    }

    /** Whether EC2 knows the subnet, so an endpoint can have an address there ({@link VpcContainerLeases#knows}). */
    public boolean knowsSubnet(String accountId, String region, String subnetId) {
        return leases.knows(accountId, region, subnetId);
    }

    /** Whether the first relay downloads the relays' image. */
    public boolean needsImagePull() {
        return lifecycleManager.needsImagePull(image);
    }

    /** Downloads the relays' image. */
    public void pullImage() {
        lifecycleManager.pullImage(image);
    }

    /** Whether a relay that may exist forwards to {@code port}, which must then not be given to anything else. */
    public boolean targetsPort(int port) {
        return placements.all().stream().flatMap(placement -> placement.relay().forwards().stream())
                .anyMatch(forward -> forward.targetPort() == port);
    }

    /** Whether a relay this Floci started forwards to {@code port}. */
    @Override
    public boolean anyTo(int port) {
        return started.values().stream().flatMap(placement -> placement.relay().forwards().stream())
                .anyMatch(forward -> forward.targetPort() == port);
    }

    /**
     * Whether the container is a relay that this Floci started to forward to {@code port} and that names its clients
     * there: what a server on the port may believe a PROXY preface from. True from just before the relay starts, so its
     * first connection is taken, until it is removed.
     */
    @Override
    public boolean namesClientsTo(String containerId, int port) {
        Placement placement = started.get(containerId);
        return placement != null && namesClientsTo(placement.relay(), port);
    }

    /**
     * Whether one of those relays has {@code address} in its VPC. It listens on Floci's Docker network as well, where a
     * workload of any VPC may reach it, so the server refuses a client that dialled another address than this one.
     */
    public boolean namesClientsAt(String address, int port) {
        return started.values().stream().anyMatch(placement -> placement.address().equals(address)
                && namesClientsTo(placement.relay(), port));
    }

    private static boolean namesClientsTo(Relay relay, int port) {
        return relay.forwards().stream().anyMatch(forward -> forward.namesClient() && forward.targetPort() == port);
    }

    /** The address the endpoint is served at, while a relay serves it. */
    public Optional<String> address(String id) {
        Served current = id == null ? null : served.get(id);
        return Optional.ofNullable(current == null ? null : current.address());
    }

    /** The VPC address the endpoint's relay holds, with the account, Region and VPC it is in, while a relay serves it. */
    public Optional<VpcContainerLeases.Lease> lease(String id) {
        Served current = id == null ? null : served.get(id);
        return current == null ? Optional.empty() : leases.lease(current.containerId());
    }

    /** Whether a relay of the account holds an address in the subnet, as {@link VpcContainerLeases#holdsSubnet}. */
    public boolean holdsSubnet(String accountId, String region, String subnetId) {
        return leases.holdsSubnet(accountId, region, subnetId);
    }

    /** Whether a relay of the account is on the VPC's network, as {@link VpcContainerLeases#holdsVpc}. */
    public boolean holdsVpc(String accountId, String region, String vpcId) {
        return leases.holdsVpc(accountId, region, vpcId);
    }

    private Object lock(String id) {
        return locks[Math.floorMod(id.hashCode(), LOCK_STRIPES)];
    }

    String containerName(String id) {
        return ContainerStorageHelper.dockerName(config, service + "-" + id);
    }

    private Map<String, String> labels(Relay relay) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.resourceIdentityLabels(
                service, relay.id(), relay.accountId(), relay.region()));
        labels.putAll(FlociOwnership.labels(config, labels));
        labels.putAll(extraLabels);
        return labels;
    }

    private boolean running(String containerId) {
        try {
            return Boolean.TRUE.equals(lifecycleManager.getDockerClient().inspectContainerCmd(containerId).exec()
                    .getState().getRunning());
        } catch (RuntimeException e) {
            LOG.debugv("Relay container {0} could not be inspected: {1}", containerId, e.getMessage());
            return false;
        }
    }
}
