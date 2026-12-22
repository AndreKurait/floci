package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The addresses a data-plane listener Floci opens in its own process binds, such as a load balancer frontend or a
 * database auth proxy: never wider than Floci's own API, yet reachable from the containers Floci starts.
 *
 * <ul>
 *   <li>A listener's own address key, when its operator set one, is the one address; outside loopback it needs
 *   {@code floci.security.allow-unsafe-network-exposure}, as the API's host does.</li>
 *   <li>With the API on a wildcard, which already took that consent, the same wildcard. The Docker images do this,
 *   where Floci's networks and whichever ports its operator published are the boundary.</li>
 *   <li>Otherwise loopback, the API's own host, the {@code docker0} bridge address, where
 *   {@code host.docker.internal} points for the containers Floci starts on Linux, Floci's own address on each Docker
 *   network it is on when it runs in a container, and the Docker host override when it is an address of this host
 *   (outside loopback, with the consent). Never every address, even where Floci only seems to run in a container
 *   (a {@code container} environment variable, host networking): which addresses those are is read, not assumed.</li>
 * </ul>
 *
 * <p>Each address is bound directly, never relayed, so a listener sees its real clients' addresses. A connection on
 * the bridge side, the {@code docker0} address or Floci's own Docker network addresses, is admitted only from a
 * Docker network or this host ({@link ConnectionAdmission}): Linux accepts a packet for any of its addresses on any
 * interface, so a LAN neighbour that routes the bridge address through this host would otherwise reach it.
 */
@ApplicationScoped
public class HostListenerAddresses implements ConnectionAdmission {

    private static final Logger LOG = Logger.getLogger(HostListenerAddresses.class);
    public static final String LOOPBACK = "127.0.0.1";
    public static final String EVERY_ADDRESS = "0.0.0.0";
    /** How long a peer found on no Docker network is refused without another read. */
    private static final long REFUSED_PEER_NANOS = TimeUnit.SECONDS.toNanos(5);
    /** The refused peers remembered at most, per path; past it, only the expired are dropped. */
    private static final int MAX_REFUSED_PEERS = 4096;
    /** How long a peer found to be an address of this host is admitted before it is checked again. */
    private static final long HOST_PEER_NANOS = TimeUnit.SECONDS.toNanos(60);
    /** The datagram peers {@link #learnInBackground} queues at most; past it, a peer is dropped unlearned. */
    static final int MAX_PENDING_PEERS = 1024;
    /** The least time between the starts of two reads of Docker's networks, for every listener together. */
    static final long READ_GAP_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    /** The connections that may wait for a read at once; past it, the rest are refused, unremembered. */
    static final int MAX_WAITING_FOR_READ = 64;

    private final EmulatorConfig config;
    private final Supplier<String> apiHost;
    private final ContainerDetector containerDetector;
    private final DockerBridgeAddress dockerBridge;
    private final Predicate<String> hostAddress;
    private final Supplier<Map<String, String>> containerAddresses;
    /** Reads every Docker network's subnets; none outside CDI unless a test sets its own. */
    private final Supplier<List<String>> dockerSubnetSource;
    /** The bridge-side addresses handed out, whose connections are admitted from Docker networks and this host. */
    private final Set<InetAddress> bridgeSide = ConcurrentHashMap.newKeySet();
    /** The Docker network subnets known: those Floci registered as it created them, and those read. */
    private final DockerNetworkSubnets dockerSubnets;
    /** Peers found to be addresses of this host, by when that is next worth checking again. */
    private final Map<String, Long> hostPeers = new ConcurrentHashMap<>();
    /** Peers of dropped datagrams waiting for {@link #learnInBackground}'s read. */
    private final Set<InetAddress> pendingPeers = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean learning = new AtomicBoolean();
    /** The connections waiting in {@link #admits} for a read of Docker's networks. */
    private final AtomicInteger waitingForRead = new AtomicInteger();
    private volatile LongSupplier nanoTime = System::nanoTime;
    /** Peers found on no Docker network, by when they are next worth a read, by {@link System#nanoTime}. */
    private final Map<InetAddress, Long> refusedPeers = new ConcurrentHashMap<>();
    /**
     * The same for datagram sources, which can be spoofed by the thousand: kept apart, so a flood of them can never
     * push out the refusals of the connections the blocking path checked.
     */
    private final Map<InetAddress, Long> refusedDatagramPeers = new ConcurrentHashMap<>();
    /** Serializes reads of Docker's networks; guards the three fields below. */
    private final Object reads = new Object();
    private boolean reading;
    private long readingSince;
    /** When the last finished read started; {@code Long.MIN_VALUE} before the first. */
    private long lastReadSince = Long.MIN_VALUE;
    private boolean lastReadSucceeded;
    /** Whether the bridge side is guarded also in a container whose API listens on a wildcard ({@link #ownGuard}). */
    private final boolean guardsEveryMode;

    @Inject
    public HostListenerAddresses(EmulatorConfig config, Config mpConfig, ContainerDetector containerDetector,
                                 DockerBridgeAddress dockerBridge, CurrentContainerNetworkResolver currentContainer,
                                 Instance<ContainerLifecycleManager> lifecycleManager,
                                 TrustedNetworkDrivers trustedDrivers) {
        this(config, () -> NetworkExposureGuard.publicHost(mpConfig), containerDetector, dockerBridge,
                NetworkExposureGuard::isAddressOfThisHost, currentContainer::resolveListenerAddresses,
                () -> {
                    long started = System.nanoTime();
                    List<Network> networks = lifecycleManager.get().getDockerClient().listNetworksCmd().exec();
                    // The same read tells the VPC networks' owners, for the listeners of resources in a VPC.
                    DockerNetworkSubnets.PROCESS.registerOwners(networks, started);
                    return BridgeGatewayRelay.subnetsOf(networks, trustedDrivers.drivers());
                },
                DockerNetworkSubnets.PROCESS);
    }

    /**
     * {@code apiHost} gives the API's host; {@code hostAddress} tells whether an IP literal is assigned to one of
     * this host's interfaces. Floci's addresses on its own Docker networks are not read.
     */
    public HostListenerAddresses(EmulatorConfig config, Supplier<String> apiHost, ContainerDetector containerDetector,
                                 DockerBridgeAddress dockerBridge, Predicate<String> hostAddress) {
        this(config, apiHost, containerDetector, dockerBridge, hostAddress, Map::of);
    }

    /** {@code containerAddresses} gives Floci's address on each Docker network it is on, by network. */
    public HostListenerAddresses(EmulatorConfig config, Supplier<String> apiHost, ContainerDetector containerDetector,
                                 DockerBridgeAddress dockerBridge, Predicate<String> hostAddress,
                                 Supplier<Map<String, String>> containerAddresses) {
        this(config, apiHost, containerDetector, dockerBridge, hostAddress, containerAddresses, List::of);
    }

    /** {@code dockerSubnetSource} reads the subnets of every Docker network, in CIDR form. */
    public HostListenerAddresses(EmulatorConfig config, Supplier<String> apiHost, ContainerDetector containerDetector,
                                 DockerBridgeAddress dockerBridge, Predicate<String> hostAddress,
                                 Supplier<Map<String, String>> containerAddresses,
                                 Supplier<List<String>> dockerSubnetSource) {
        this(config, apiHost, containerDetector, dockerBridge, hostAddress, containerAddresses, dockerSubnetSource,
                new DockerNetworkSubnets());
    }

    /** {@code dockerSubnets} holds the subnets known, shared with whatever registers networks as it creates them. */
    public HostListenerAddresses(EmulatorConfig config, Supplier<String> apiHost, ContainerDetector containerDetector,
                                 DockerBridgeAddress dockerBridge, Predicate<String> hostAddress,
                                 Supplier<Map<String, String>> containerAddresses,
                                 Supplier<List<String>> dockerSubnetSource, DockerNetworkSubnets dockerSubnets) {
        this(config, apiHost, containerDetector, dockerBridge, hostAddress, containerAddresses, dockerSubnetSource,
                dockerSubnets, false);
    }

    private HostListenerAddresses(EmulatorConfig config, Supplier<String> apiHost,
                                  ContainerDetector containerDetector, DockerBridgeAddress dockerBridge,
                                  Predicate<String> hostAddress, Supplier<Map<String, String>> containerAddresses,
                                  Supplier<List<String>> dockerSubnetSource, DockerNetworkSubnets dockerSubnets,
                                  boolean guardsEveryMode) {
        this.guardsEveryMode = guardsEveryMode;
        this.dockerSubnets = dockerSubnets;
        this.dockerSubnetSource = dockerSubnetSource;
        this.config = config;
        this.apiHost = apiHost;
        this.containerDetector = containerDetector;
        this.dockerBridge = dockerBridge;
        this.hostAddress = hostAddress;
        this.containerAddresses = containerAddresses;
    }

    /**
     * A guard of its own, for a listener only containers call and whose port is published nowhere, such as the EKS
     * Pod Identity server: the same reads of Docker's networks and subnets known, but its own bridge-side addresses
     * and caches, and the bridge side guarded also in a container whose API listens on a wildcard. This bean's
     * bridge-side addresses, which every other listener's connections are checked against, are never touched, so a
     * client through a port published to another listener is still admitted there.
     */
    public HostListenerAddresses ownGuard() {
        return new HostListenerAddresses(config, apiHost, containerDetector, dockerBridge, hostAddress,
                containerAddresses, dockerSubnetSource, dockerSubnets, true);
    }

    /** For a listener built outside CDI on this host, whose API host it takes to be loopback. */
    public static HostListenerAddresses outsideCdi(EmulatorConfig config) {
        return new HostListenerAddresses(config, () -> LOOPBACK, new ContainerDetector(), new DockerBridgeAddress(),
                NetworkExposureGuard::isAddressOfThisHost);
    }

    /**
     * {@code addresses}, or a listener's own configured address when it has one, for a listener built outside CDI,
     * as in tests.
     */
    public static HostListenerAddresses fixed(String... addresses) {
        List<String> fixed = List.of(addresses);
        return new HostListenerAddresses(null, () -> LOOPBACK, null, null, address -> false, Map::of, List::of,
                new DockerNetworkSubnets()) {
            @Override
            public List<String> resolve(Optional<String> configured, Listener listener) {
                Optional<String> explicit = configured == null ? Optional.empty()
                        : configured.map(String::strip).filter(host -> !host.isEmpty());
                return explicit.map(host -> List.of(NetworkExposureGuard.unbracket(host))).orElse(fixed);
            }
        };
    }

    /**
     * The addresses to bind, without repeats.
     *
     * @param configured the listener's own address key, when it has one; blank counts as unset
     * @param listener   names the listener and its key in a refusal
     * @throws IllegalStateException when the configured address is malformed, or outside loopback without consent
     */
    public List<String> resolve(Optional<String> configured, Listener listener) {
        Optional<String> explicit = configured == null ? Optional.empty()
                : configured.map(String::strip).filter(host -> !host.isEmpty());
        if (explicit.isPresent()) {
            NetworkExposureGuard.requireListenerConsent(explicit.get(), listener.description(), listener.key(),
                    listener.env(), config.security());
            return List.of(NetworkExposureGuard.unbracket(explicit.get()));
        }
        String api = NetworkExposureGuard.unbracket(apiHost.get().strip());
        if (NetworkExposureGuard.isWildcard(api)) {
            return List.of(api);
        }
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(LOOPBACK);
        if (!"localhost".equalsIgnoreCase(api)) {
            addresses.add(api);
        }
        try {
            addresses.addAll(relayTargets(listener));
        } catch (NetworksUnreadable e) {
            // A data-plane listener opens with its resource and resolves again with the next one.
            LOG.debugv("The {0} does not listen on Floci''s Docker network addresses: {1}", listener.description(),
                    e.getMessage());
            addresses.addAll(e.addresses());
        }
        return List.copyOf(addresses);
    }

    /**
     * Where the containers Floci starts and the relays it runs connect to it, besides the API's host: loopback, where
     * Docker Desktop delivers {@code host.docker.internal}; the {@code docker0} bridge address; Floci's own address on
     * each Docker network it is on, when it runs in a container; and the Docker host override when it is an address
     * of this host. Only addresses this host holds: a container Floci only seems to run in has none of its own.
     *
     * @throws NetworksUnreadable when Docker cannot tell which networks Floci is on, carrying the other addresses
     */
    public List<String> relayTargets(Listener listener) {
        Set<String> addresses = new LinkedHashSet<>();
        addresses.add(LOOPBACK);
        List<String> bridge = new ArrayList<>();
        dockerBridge.resolve().ifPresent(bridge::add);
        IllegalStateException unreadable = null;
        if (containerDetector.isRunningInContainer()) {
            try {
                bridge.addAll(ownContainerAddresses());
            } catch (IllegalStateException e) {
                unreadable = e;
            }
        }
        for (String address : bridge) {
            guardBridgeSide(address);
        }
        addresses.addAll(bridge);
        hostOverride(listener).ifPresent(addresses::add);
        if (unreadable != null) {
            throw new NetworksUnreadable(List.copyOf(addresses), unreadable);
        }
        return List.copyOf(addresses);
    }

    /**
     * Puts {@code address}, an IP literal a listener binds, on the bridge side: from then on a connection there is
     * admitted only from a Docker network or this host. Loopback and wildcards are never on it, and nothing is in a
     * container whose API listens on a wildcard, as the Docker images' does: there the container's networks and the
     * ports its operator published are the boundary, and a query through a published port, or one Floci cannot
     * check without a Docker socket, must still be answered, as {@link #resolve} does there.
     */
    public void guardBridgeSide(String address) {
        if (address == null || NetworkExposureGuard.isLoopback(address) || NetworkExposureGuard.isWildcard(address)
                || (!guardsEveryMode && inContainerWithAWildcardApi())) {
            return;
        }
        try {
            bridgeSide.add(InetAddress.getByName(NetworkExposureGuard.unbracket(address.strip())));
        } catch (UnknownHostException e) {
            LOG.debugv("Not an IP literal: {0}", address);
        }
    }

    /**
     * {@link #guardBridgeSide} for an address another resolver gave a listener, such as the ECS task-role credentials
     * server's: only when it is on the bridge side as {@link #relayTargets} sees it, the {@code docker0} address or,
     * in a container, one of Floci's own Docker network addresses. Loopback, the API's host and the Docker host
     * override are left alone, as {@link #relayTargets} leaves them. Docker is not read again: the address came from
     * the other resolver's own read, and a second read that failed would leave it unguarded.
     */
    public void guardBridgeSideIfBridge(String address) {
        if (address == null) {
            return;
        }
        String literal = NetworkExposureGuard.unbracket(address.strip());
        boolean dockerBridgeAddress = dockerBridge != null && dockerBridge.resolve().map(literal::equals).orElse(false);
        if (dockerBridgeAddress || ownContainerAddress(literal)) {
            guardBridgeSide(literal);
        }
    }

    /**
     * Whether {@code literal}, an address another resolver gave, is one of Floci's own Docker network addresses: in a
     * container, any address other than loopback, a wildcard, the API's host and the Docker host override is, since
     * those are the only others such a resolver gives.
     */
    private boolean ownContainerAddress(String literal) {
        if (containerDetector == null || !containerDetector.isRunningInContainer()
                || NetworkExposureGuard.isLoopback(literal) || NetworkExposureGuard.isWildcard(literal)) {
            return false;
        }
        if (literal.equals(NetworkExposureGuard.unbracket(apiHost.get().strip()))) {
            return false;
        }
        return config == null || config.docker() == null || config.docker().hostOverride() == null
                || config.docker().hostOverride().map(String::strip).map(NetworkExposureGuard::unbracket)
                        .filter(literal::equals).isEmpty();
    }

    private boolean inContainerWithAWildcardApi() {
        return containerDetector != null && containerDetector.isRunningInContainer()
                && NetworkExposureGuard.isWildcard(NetworkExposureGuard.unbracket(apiHost.get().strip()));
    }

    /** The clock the caches expire by; a test sets its own. */
    void nanoTime(LongSupplier clock) {
        this.nanoTime = clock;
    }

    /**
     * Admits a connection at once unless it arrived on the bridge side; there, a peer on loopback, on a Docker network
     * known, or found in the last minute to be an address of this host. A peer a connection was refused for in the
     * last few seconds is refused again. Any other peer, such as the first container on a network a task launch just
     * made, waits for a read of Docker's networks: no other peer's refusal holds it back, and nor does a datagram's,
     * whose source anyone can forge.
     */
    @Override
    public Verdict verdict(InetAddress local, InetAddress peer) {
        if (!bridgeSide.contains(local) || peer.isLoopbackAddress()) {
            return Verdict.ADMIT;
        }
        String literal = peer.getHostAddress();
        long now = nanoTime.getAsLong();
        if (dockerSubnets.contains(literal) || unexpired(hostPeers.get(literal), now)) {
            return Verdict.ADMIT;
        }
        if (unexpired(refusedPeers.get(peer), now)) {
            return Verdict.REFUSE;
        }
        return Verdict.READ_DOCKER;
    }

    /**
     * {@link #verdict} for a datagram, which also refuses a source a datagram was refused for in the last few seconds,
     * so a flood from one source costs one read. Only the datagram path consults those refusals.
     */
    public Verdict datagramVerdict(InetAddress local, InetAddress peer) {
        Verdict verdict = verdict(local, peer);
        if (verdict == Verdict.READ_DOCKER && unexpired(refusedDatagramPeers.get(peer), nanoTime.getAsLong())) {
            return Verdict.REFUSE;
        }
        return verdict;
    }

    private static boolean unexpired(Long until, long now) {
        return until != null && until - now > 0;
    }

    /**
     * {@link #verdict}, waiting for a read of Docker's networks that starts after this call when that is what it
     * takes. Reads are single-flight for every listener and path together and start at least
     * {@link #READ_GAP_NANOS} apart: the callers waiting share the next read's result rather than each starting one,
     * so a flood of new peers costs at most about four reads a second, and at most {@link #MAX_WAITING_FOR_READ} wait
     * at once, the rest refused unremembered. A peer still on no Docker network is admitted when it is an address of
     * this host, and otherwise refused; the refusal is remembered for the next few seconds only when the read
     * succeeded, so a passing Docker failure does not lock a container out.
     */
    @Override
    public boolean admits(InetAddress local, InetAddress peer) {
        Verdict verdict = verdict(local, peer);
        if (verdict != Verdict.READ_DOCKER) {
            return verdict == Verdict.ADMIT;
        }
        if (waitingForRead.incrementAndGet() > MAX_WAITING_FOR_READ) {
            waitingForRead.decrementAndGet();
            LOG.debugv("Refused {0}: {1} connections already wait for a read of Docker''s networks",
                    peer.getHostAddress(), String.valueOf(MAX_WAITING_FOR_READ));
            return false;
        }
        try {
            return settle(peer, readDockerSubnetsSince(nanoTime.getAsLong()), refusedPeers);
        } finally {
            waitingForRead.decrementAndGet();
        }
    }

    /**
     * For a datagram its listener drops rather than wait for a read: learns in the background whether {@code peer}
     * is admitted, so its next datagram gets the answer at once. The peers queued meanwhile share one read, which
     * keeps the gap every read keeps, and a queue that is full drops the peer, so a flood of new, even spoofed,
     * sources costs at most about four reads a second and never a worker per packet.
     */
    public void learnInBackground(InetAddress peer) {
        if (pendingPeers.size() < MAX_PENDING_PEERS) {
            pendingPeers.add(peer);
        }
        // Even when the queue is full: a learner that stopped, as an interrupted one does, leaves its queue full,
        // and only a new learner drains it.
        if (learning.compareAndSet(false, true)) {
            Thread.ofVirtual().name("floci-bridge-admission").start(this::learnPending);
        }
    }

    /**
     * Settles the queued peers, one read per batch. Interrupted, it settles the batch it read for and stops, keeping
     * the interrupt: the peers still queued wait for the learner the next datagram starts, rather than being drained
     * by a loop whose reads an interrupt cuts short.
     */
    private void learnPending() {
        boolean interrupted = false;
        try {
            while (!pendingPeers.isEmpty()) {
                List<InetAddress> batch = new ArrayList<>(pendingPeers);
                pendingPeers.removeAll(batch);
                boolean read = readDockerSubnetsSince(nanoTime.getAsLong());
                for (InetAddress peer : batch) {
                    settle(peer, read, refusedDatagramPeers);
                }
                if (Thread.currentThread().isInterrupted()) {
                    interrupted = true;
                    return;
                }
            }
        } finally {
            learning.set(false);
            if (!interrupted && !pendingPeers.isEmpty() && learning.compareAndSet(false, true)) {
                Thread.ofVirtual().name("floci-bridge-admission").start(this::learnPending);
            }
        }
    }

    /**
     * Whether {@code peer} is admitted after a read, {@code read} telling whether it succeeded, remembering a refusal
     * in {@code refused}.
     */
    private boolean settle(InetAddress peer, boolean read, Map<InetAddress, Long> refused) {
        String literal = peer.getHostAddress();
        if (dockerSubnets.contains(literal)) {
            refusedPeers.remove(peer);
            refusedDatagramPeers.remove(peer);
            return true;
        }
        if (hostAddress.test(literal)) {
            hostPeers.put(literal, nanoTime.getAsLong() + HOST_PEER_NANOS);
            return true;
        }
        if (read) {
            rememberRefused(peer, refused);
        }
        return false;
    }

    /**
     * Remembers a refusal for the next few seconds. A full map only ever drops expired refusals; when none has
     * expired, the new one is not remembered, and the peer is simply checked again next time.
     */
    private void rememberRefused(InetAddress peer, Map<InetAddress, Long> refused) {
        long now = nanoTime.getAsLong();
        if (refused.size() >= MAX_REFUSED_PEERS) {
            refused.values().removeIf(until -> until - now <= 0);
            if (refused.size() >= MAX_REFUSED_PEERS) {
                return;
            }
        }
        refused.put(peer, now + REFUSED_PEER_NANOS);
    }

    /**
     * Returns once a read of Docker's networks that started at or after {@code since} has finished: whether that
     * read succeeded, false when waiting for it was interrupted. At most one read is in flight, a caller waiting joins
     * the next one, and a read starts no sooner than {@link #READ_GAP_NANOS} after the one before it started.
     */
    private boolean readDockerSubnetsSince(long since) {
        synchronized (reads) {
            while (true) {
                if (lastReadSince != Long.MIN_VALUE && lastReadSince - since >= 0) {
                    return lastReadSucceeded;
                }
                long gap = lastReadSince == Long.MIN_VALUE ? 0
                        : lastReadSince + READ_GAP_NANOS - nanoTime.getAsLong();
                if (!reading && gap <= 0) {
                    break;
                }
                try {
                    if (reading) {
                        reads.wait();
                    } else {
                        reads.wait(Math.max(1, TimeUnit.NANOSECONDS.toMillis(gap)));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            reading = true;
            readingSince = nanoTime.getAsLong();
        }
        boolean succeeded = false;
        try {
            dockerSubnets.register(dockerSubnetSource.get());
            succeeded = true;
        } catch (RuntimeException e) {
            LOG.debugv("Could not list Docker networks to admit a bridge-side connection: {0}", e.getMessage());
        } finally {
            synchronized (reads) {
                reading = false;
                lastReadSince = readingSince;
                lastReadSucceeded = succeeded;
                reads.notifyAll();
            }
        }
        return succeeded;
    }

    /**
     * Floci's addresses on its Docker networks that this host holds.
     *
     * @throws IllegalStateException when Docker cannot say which networks Floci is on
     */
    private List<String> ownContainerAddresses() {
        Map<String, String> byNetwork;
        try {
            byNetwork = containerAddresses.get();
        } catch (IllegalStateException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
        List<String> held = new ArrayList<>();
        for (String address : byNetwork.values()) {
            String literal = address == null ? "" : address.strip();
            if (NetworkExposureGuard.isIpLiteral(literal) && !NetworkExposureGuard.isWildcard(literal)
                    && hostAddress.test(literal)) {
                held.add(literal);
            }
        }
        return held;
    }

    /**
     * This admission, for a listener only the workloads of the VPC {@code owner} gives reach on AWS, such as an internal
     * load balancer's or a database's in its VPC: a peer on another VPC's network is refused as well, whatever address
     * of Floci it dialled, a wildcard's included ({@link VpcListenerAudience}). {@code owner} is asked on each
     * connection, and gives null while the resource is in no VPC or reachable from the internet, and
     * {@link VpcNetworkOwner#UNKNOWN} while it is in one that cannot be told, which no peer on a VPC's network reaches.
     */
    public ConnectionAdmission forVpc(Supplier<VpcNetworkOwner> owner) {
        return forVpc(owner, RoutedVpcs.NONE);
    }

    /** {@link #forVpc(Supplier)}, also admitting a peer on a VPC network {@code routed} says reaches the owner's. */
    public ConnectionAdmission forVpc(Supplier<VpcNetworkOwner> owner, RoutedVpcs routed) {
        return ConnectionAdmission.both(this, new VpcListenerAudience(this, owner, routed));
    }

    /** The subnets known, with their VPCs. */
    DockerNetworkSubnets subnets() {
        return dockerSubnets;
    }

    /** The clock the caches expire by. */
    long now() {
        return nanoTime.getAsLong();
    }

    /** Whether {@code literal} was found to be an address of this host in the last minute; never blocks. */
    boolean knownHost(String literal) {
        return unexpired(hostPeers.get(literal), nanoTime.getAsLong());
    }

    /** Whether {@code literal} is an address of this host, remembered for a minute when it is; may block. */
    boolean admittedAsHost(String literal) {
        if (knownHost(literal)) {
            return true;
        }
        if (hostAddress.test(literal)) {
            hostPeers.put(literal, nanoTime.getAsLong() + HOST_PEER_NANOS);
            return true;
        }
        return false;
    }

    /**
     * Waits for a read of Docker's networks that starts after this call, sharing it with every other caller as
     * {@link #admits} does, and within the same cap on waiting callers: whether it succeeded and told the networks'
     * VPCs. What tells them must be set before the read, since one that starts without it registers no owner.
     */
    boolean readNetworkOwners() {
        boolean tellsOwners = dockerSubnets.tellsOwners();
        if (waitingForRead.incrementAndGet() > MAX_WAITING_FOR_READ) {
            waitingForRead.decrementAndGet();
            return false;
        }
        try {
            return readDockerSubnetsSince(nanoTime.getAsLong()) && tellsOwners;
        } finally {
            waitingForRead.decrementAndGet();
        }
    }

    /** {@link #resolve} for a listener without an address key of its own. */
    public List<String> resolve(Listener listener) {
        return resolve(Optional.empty(), listener);
    }

    /** {@link #resolve}, as addresses a socket binds. Literals are parsed without a lookup; a name is resolved. */
    public List<InetAddress> resolveInet(Optional<String> configured, Listener listener) {
        List<InetAddress> addresses = new ArrayList<>();
        for (String address : resolve(configured, listener)) {
            try {
                addresses.add(InetAddress.getByName(address));
            } catch (UnknownHostException e) {
                throw new UncheckedIOException("Cannot resolve the " + listener.description() + " address "
                        + address, e);
            }
        }
        return List.copyOf(addresses);
    }

    /**
     * The Docker host override when containers connect to it at an address of this host. One that is not an IP
     * address, a wildcard or not this host's is reached through another address, and one outside loopback needs
     * consent.
     */
    private Optional<String> hostOverride(Listener listener) {
        Optional<String> override = config.docker().hostOverride().map(String::strip)
                .filter(NetworkExposureGuard::isIpLiteral)
                .filter(address -> !NetworkExposureGuard.isWildcard(address));
        if (override.isEmpty() || NetworkExposureGuard.isLoopback(override.get())) {
            return override;
        }
        String address = override.get();
        if (!hostAddress.test(address)) {
            return Optional.empty();
        }
        if (!config.security().allowUnsafeNetworkExposure()) {
            LOG.warnv("The {0} does not listen on the Docker host override {1}: it is not a loopback address."
                    + " Set floci.security.allow-unsafe-network-exposure (FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE)"
                    + " to true to allow it.", listener.description(), address);
            return Optional.empty();
        }
        return override;
    }

    /**
     * A listener, for its messages: what it is, and its address key and environment variable, null when it has none.
     */
    public record Listener(String description, String key, String env) {

        public static Listener of(String description) {
            return new Listener(description, null, null);
        }
    }
}
