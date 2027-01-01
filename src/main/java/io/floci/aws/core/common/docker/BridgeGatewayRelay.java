package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lets containers reach a Floci that runs directly on a Linux host and listens only on loopback.
 *
 * <p>Containers Floci starts (Lambda, ECS, CodeBuild, ...) call back through
 * {@code host.docker.internal}, which on Linux maps to the Docker bridge gateway
 * ({@code host-gateway}, normally {@code 172.17.0.1}). Docker Desktop forwards that address to the
 * host's loopback; native Linux Docker does not, so a Floci bound to {@code 127.0.0.1} refuses
 * those connections. This relay listens on the bridge gateway address, which belongs to the host
 * but is not routed from the LAN, and pipes each connection to the same port on the loopback address
 * Floci listens on. It carries raw TCP, so plain HTTP and the TLS proxy both pass through.
 *
 * <p>It starts only on a Linux host (not inside a container, where containers reach Floci by its
 * own address), only while the public listener is on loopback (a wider bind already covers the
 * gateway), and only when Docker answers.
 *
 * <p>Linux accepts packets for any of its own addresses on any interface, so a LAN neighbour that
 * routes the gateway address through this host could reach the listener. Each connection is
 * therefore relayed only when its source lies in one of Docker's network subnets; anything else
 * is closed, as the loopback bind would have refused it.
 *
 * <p>It connects to Floci from {@value #ADDRESS}, so that a container's connection never passes for one of
 * this host's, which comes from {@code 127.0.0.1}. {@link #clientOf} tells the container.
 */
@ApplicationScoped
public class BridgeGatewayRelay {

    private static final Logger LOG = Logger.getLogger(BridgeGatewayRelay.class);

    /**
     * The address the relay connects to Floci from. Linux holds all of 127.0.0.0/8, and picks 127.0.0.1 for whoever
     * names no address, whichever of them it connects to.
     */
    static final String ADDRESS = "127.0.45.66";

    static final String DEFAULT_BRIDGE = "bridge";
    /** Docker's bridge driver, whose networks' ranges live behind this host. */
    static final String BRIDGE_DRIVER = "bridge";
    /** Tells Floci's own networks from others, by their owner label or the one an older Floci gave them. */
    private static final AwsNetworkOwnership OWNERSHIP = new AwsNetworkOwnership();
    private static final long SUBNET_REFRESH_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(5);

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final Config mpConfig;
    private final ContainerDetector containerDetector;
    private final ContainerLifecycleManager lifecycleManager;
    private final TrustedNetworkDrivers trustedDrivers;

    /** A server relaying on {@code port} of {@code gateway}, {@code open} once it is bound. */
    private record GatewayServer(String gateway, int port, NetServer server, AtomicBoolean open) {}

    private final List<GatewayServer> servers = new CopyOnWriteArrayList<>();
    /** Made by the first listener; guarded by this object's monitor. */
    private NetClient client;
    /** Where the relay's connections come from and the ports they go to; null until the first listener. */
    private volatile Outgoing outgoing;

    private record Outgoing(InetAddress from, Set<Integer> ports) {
    }

    private volatile boolean stopped;
    private final Set<String> dockerSubnets = ConcurrentHashMap.newKeySet();
    private volatile long admissionRefreshedAt;
    /** Each gateway relayed on besides the default bridge's ({@link #relayOn}), with its API port's bind. */
    private final Map<String, CompletableFuture<Void>> extraGateways = new HashMap<>();

    /** The client of each connection this relay has to the API, by that connection's own address. */
    private final Map<Endpoint, SocketAddress> clients = new ConcurrentHashMap<>();

    private record Endpoint(String host, int port) {
        private static Endpoint of(SocketAddress address) {
            return new Endpoint(address.hostAddress(), address.port());
        }
    }

    @Inject
    public BridgeGatewayRelay(Vertx vertx, EmulatorConfig config, Config mpConfig,
                              ContainerDetector containerDetector, ContainerLifecycleManager lifecycleManager,
                              TrustedNetworkDrivers trustedDrivers) {
        this.vertx = vertx;
        this.config = config;
        this.mpConfig = mpConfig;
        this.containerDetector = containerDetector;
        this.lifecycleManager = lifecycleManager;
        this.trustedDrivers = trustedDrivers;
    }

    void onStart(@Observes StartupEvent ignored) {
        if (!shouldRun()) {
            return;
        }
        // Inspecting the network is a Docker call; keep it off the startup path.
        Thread.ofVirtual().name("floci-bridge-gateway-relay").start(this::start);
    }

    private boolean shouldRun() {
        return shouldRun(System.getProperty("os.name", ""), containerDetector.isRunningInContainer(),
                NetworkExposureGuard.publicHost(mpConfig));
    }

    static boolean shouldRun(String osName, boolean inContainer, String publicHost) {
        return osName.toLowerCase(Locale.ROOT).contains("linux")
                && !inContainer
                && NetworkExposureGuard.isLoopback(publicHost);
    }

    /**
     * The ports containers call Floci on, the same ones {@code ContainerReachableEndpoint}
     * advertises: with TLS, the proxy's public port plus its AWS-HTTPS port; without it, the HTTP
     * server's port, which can differ from {@code floci.port}.
     */
    static List<Integer> relayPorts(boolean tlsEnabled, int flociPort, int httpPort, int awsHttpsPort) {
        if (!tlsEnabled) {
            return List.of(httpPort);
        }
        if (awsHttpsPort > 0 && awsHttpsPort != flociPort) {
            return List.of(flociPort, awsHttpsPort);
        }
        return List.of(flociPort);
    }

    private List<Integer> relayPorts() {
        return relayPorts(config.tls().enabled(), config.port(),
                mpConfig.getValue("quarkus.http.port", Integer.class), config.tls().httpsPort());
    }

    void start() {
        String gateway;
        try {
            Network bridge = lifecycleManager.getDockerClient().inspectNetworkCmd()
                    .withNetworkId(DEFAULT_BRIDGE).exec();
            gateway = gatewayOf(bridge);
            refreshSubnets();
        } catch (RuntimeException e) {
            LOG.debugv("Bridge gateway relay not started: Docker is not reachable ({0})", e.getMessage());
            return;
        }
        if (gateway == null) {
            LOG.warn("Bridge gateway relay not started: the default bridge network has no IPv4 gateway;"
                    + " containers may not reach Floci on loopback");
            return;
        }
        List<Integer> ports = relayPorts();
        int primary = ports.getFirst();
        listen(gateway, primary).onFailure(e -> {
            if (!stopped) {
                LOG.warnv("Could not listen on the Docker bridge gateway {0}:{1} ({2}); containers will not"
                                + " reach Floci on loopback. Set QUARKUS_HTTP_HOST to an address they can reach"
                                + " (with FLOCI_SECURITY_ALLOW_UNSAFE_NETWORK_EXPOSURE=true) instead.",
                        gateway, String.valueOf(primary), e.getMessage());
            }
        });
        listenOnOtherPorts(gateway, ports);
    }

    /**
     * Relays on {@code gateway} too, exactly that address, with the same ports and admission: the gateway of a network
     * whose containers have no route to the default bridge's, as the EC2 control network's. Whether or not the relay
     * has started on the default bridge, and once per gateway: a call after a failed bind tries again. The network's
     * {@code subnets} are admitted from the start, so its containers' first connections wait for no read of Docker.
     *
     * @return completes when Floci's API answers there: once its port is open, or already with an API that listens on
     *     every address. Fails with why it does not, which is left to the caller to report: the port cannot be opened,
     *     or the API is on one address outside loopback, which this relay does not serve
     */
    public CompletableFuture<Void> relayOn(String gateway, Collection<String> subnets) {
        String apiHost = NetworkExposureGuard.publicHost(mpConfig);
        if (NetworkExposureGuard.isWildcard(apiHost)) {
            return CompletableFuture.completedFuture(null);
        }
        if (!shouldRun()) {
            return CompletableFuture.failedFuture(new IllegalStateException("it relays only to an API on loopback, by"
                    + " Floci running natively on Linux, and quarkus.http.host (QUARKUS_HTTP_HOST) puts the API on "
                    + apiHost + " alone"));
        }
        dockerSubnets.addAll(subnets);
        synchronized (extraGateways) {
            CompletableFuture<Void> known = extraGateways.get(gateway);
            if (known != null && !known.isCompletedExceptionally()) {
                return known;
            }
            List<Integer> ports = relayPorts();
            CompletableFuture<Void> opening = listen(gateway, ports.getFirst())
                    .onSuccess(open -> listenOnOtherPorts(gateway, ports)).toCompletionStage().toCompletableFuture();
            extraGateways.put(gateway, opening);
            return opening;
        }
    }

    /** Stops relaying on {@code gateway}, one {@link #relayOn} was given, once its network is gone. */
    public void leave(String gateway) {
        synchronized (extraGateways) {
            if (extraGateways.remove(gateway) == null) {
                return;
            }
        }
        for (GatewayServer listening : servers) {
            // A bind still under way sees that it is no longer listed, and closes.
            if (listening.gateway().equals(gateway) && servers.remove(listening)) {
                listening.server().close();
            }
        }
    }

    private void listenOnOtherPorts(String gateway, List<Integer> ports) {
        for (int port : ports.subList(1, ports.size())) {
            // The AWS-HTTPS port (443 by default) is privileged, like the TLS proxy's own bind.
            listen(gateway, port).onFailure(e -> LOG.debugv("Bridge gateway relay: could not listen on {0}:{1} ({2})",
                    gateway, String.valueOf(port), e.getMessage()));
        }
    }

    private Future<Void> listen(String gateway, int port) {
        String target = NetworkExposureGuard.publicHost(mpConfig);
        NetClient netClient = client();
        if (netClient == null) {
            return Future.failedFuture("Floci is stopping");
        }
        NetServer netServer = vertx.createNetServer();
        netServer.connectHandler(front -> admit(front, netClient, target, port));
        GatewayServer listening = new GatewayServer(gateway, port, netServer, new AtomicBoolean());
        servers.add(listening);
        return netServer.listen(port, gateway).onComplete(ar -> {
            if (ar.failed()) {
                servers.remove(listening);
            } else if (stopped || !servers.contains(listening)) {
                netServer.close();
            } else {
                listening.open().set(true);
                LOG.infov("Containers reach Floci through {0}:{1}, relayed to {2}:{1}", gateway,
                        String.valueOf(port), target);
            }
        }).mapEmpty();
    }

    /** The client connections are relayed with, or null once Floci stops. */
    private synchronized NetClient client() {
        if (client == null && !stopped) {
            InetAddress from = addressFor(NetworkExposureGuard.publicHost(mpConfig));
            client = vertx.createNetClient(new NetClientOptions().setLocalAddress(from.getHostAddress()));
            outgoing = new Outgoing(from, Set.copyOf(relayPorts()));
        }
        return stopped ? null : client;
    }

    /** The relay's address towards {@code target}: IPv6 has the one loopback address, which is this host's too. */
    private static InetAddress addressFor(String target) {
        try {
            InetAddress api = InetAddress.getByName(target);
            return api instanceof Inet6Address ? api : InetAddress.getByName(ADDRESS);
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Floci's address " + target + " does not resolve", e);
        }
    }

    /**
     * Relays a connection from a Docker network and closes any other. A source outside the known
     * subnets triggers one refresh, at most every few seconds, since a network created after
     * startup (a compose project, a Floci-managed network) is not known yet.
     */
    private void admit(NetSocket front, NetClient netClient, String target, int port) {
        String source = front.remoteAddress().hostAddress();
        if (inAnySubnet(source, dockerSubnets)) {
            relay(front, netClient, target, port);
            return;
        }
        front.pause();
        vertx.<Boolean>executeBlocking(() -> {
            // Startup population must not delay admitting a network created by a task's launch.
            if (admissionRefreshedAt == 0
                    || System.nanoTime() - admissionRefreshedAt > SUBNET_REFRESH_INTERVAL_NANOS) {
                admissionRefreshedAt = System.nanoTime();
                refreshSubnets();
            }
            return inAnySubnet(source, dockerSubnets);
        }, false).onComplete(ar -> {
            if (ar.succeeded() && ar.result()) {
                relay(front, netClient, target, port);
            } else {
                LOG.debugv("Bridge gateway relay: refused {0}, which is not on a Docker network", source);
                front.close();
            }
        });
    }

    private void refreshSubnets() {
        try {
            dockerSubnets.addAll(subnetsOf(lifecycleManager.getDockerClient().listNetworksCmd().exec(),
                    trustedDrivers.drivers()));
        } catch (RuntimeException e) {
            LOG.debugv("Bridge gateway relay: could not list Docker networks ({0})", e.getMessage());
        }
    }

    /** Every IPv4 and IPv6 subnet of the given networks that are bridge networks, in CIDR form. */
    public static List<String> subnetsOf(List<Network> networks) {
        return subnetsOf(networks, Set.of());
    }

    /**
     * Every IPv4 and IPv6 subnet, in CIDR form, of the given networks that are Docker bridge networks, or Floci's own
     * networks ({@link AwsNetworkOwnership}: the owner label, or the label an older Floci gave its VPC networks) made
     * with one of the {@code alsoTrusted} drivers, such as the driver Floci's VPC networks are made with, or naming no
     * driver. A bridge network's range lives behind this host. A macvlan or ipvlan network shares a LAN's range, an
     * overlay one spans hosts, and host and null have none of their own: admitting those ranges would admit the LAN,
     * so a user's own network of the VPC driver, a macvlan LAN say, is not trusted for sharing Floci's driver.
     */
    public static List<String> subnetsOf(List<Network> networks, Collection<String> alsoTrusted) {
        List<String> subnets = new ArrayList<>();
        for (Network network : networks) {
            if (network != null && isTrusted(network, alsoTrusted)) {
                subnets.addAll(subnetsOfCreated(network));
            }
        }
        return subnets;
    }

    /** Every IPv4 and IPv6 subnet of {@code network}, whatever its driver: for a network Floci itself created. */
    public static List<String> subnetsOfCreated(Network network) {
        List<String> subnets = new ArrayList<>();
        if (network == null || network.getIpam() == null || network.getIpam().getConfig() == null) {
            return subnets;
        }
        for (Network.Ipam.Config ipam : network.getIpam().getConfig()) {
            String subnet = ipam.getSubnet();
            if (subnet != null && subnet.contains("/")) {
                subnets.add(subnet);
            }
        }
        return subnets;
    }

    private static boolean isTrusted(Network network, Collection<String> alsoTrusted) {
        String driver = network.getDriver();
        if (driver != null && BRIDGE_DRIVER.equalsIgnoreCase(driver)) {
            return true;
        }
        boolean named = driver != null && !driver.isBlank();
        return (!named || alsoTrusted.contains(driver)) && OWNERSHIP.madeByEmulator(network.getLabels());
    }

    /** Whether {@code address}, an IP literal, lies in one of {@code subnets}, as this relay admits a source. */
    public static boolean inAnySubnet(String address, Collection<String> subnets) {
        for (String subnet : subnets) {
            if (inSubnet(address, subnet)) {
                return true;
            }
        }
        return false;
    }

    /** Whether {@code address}, an IP literal, lies in {@code cidr}; an IPv4-mapped IPv6 source counts as IPv4. */
    static boolean inSubnet(String address, String cidr) {
        int slash = cidr.indexOf('/');
        try {
            byte[] host = literal(address);
            byte[] network = literal(cidr.substring(0, slash));
            int prefix = Integer.parseInt(cidr.substring(slash + 1));
            if (host == null || network == null || host.length != network.length
                    || prefix < 0 || prefix > host.length * 8) {
                return false;
            }
            for (int bit = 0; bit < prefix; bit++) {
                int mask = 0x80 >>> (bit % 8);
                if ((host[bit / 8] & mask) != (network[bit / 8] & mask)) {
                    return false;
                }
            }
            return true;
        } catch (NumberFormatException e) {
            LOG.debugv("Bridge gateway relay: ignoring malformed subnet {0}", cidr);
            return false;
        }
    }

    private static byte[] literal(String ip) {
        // Only IP literals reach here (a socket's peer, a subnet Docker reports), so no lookup runs.
        if (ip == null || ip.isBlank() || !(ip.contains(":") || Character.isDigit(ip.charAt(0)))) {
            return null;
        }
        try {
            return InetAddress.getByName(ip).getAddress();
        } catch (UnknownHostException e) {
            LOG.debugv("Bridge gateway relay: not an IP literal: {0}", ip);
            return null;
        }
    }

    /** Whether the relay listens on {@code port} of {@code address}: a connection made there ends at Floci. */
    public boolean listensOn(InetAddress address, int port) {
        return servers.stream().anyMatch(listening -> listening.port() == port && listening.open().get()
                && isAt(address, listening.gateway()));
    }

    /** Whether the relay carries connections to {@code port} of Floci's. */
    public boolean relaysTo(int port) {
        Outgoing current = outgoing;
        return current != null && current.ports().contains(port);
    }

    /**
     * Who a connection to a port the relay carries ({@link #relaysTo}), accepted from {@code peer}, comes from: the
     * relay's client when the relay made it, otherwise {@code peer}. Null when {@code peer} is the relay's address and
     * nothing tells the client: a request may be handled after its connection closed, and with that its record. With
     * the API on {@code ::1}, the relay's address is this host's as well, whose own connections are then unknown too.
     * Callers pass the connection's actual address, never one read from a header.
     */
    public SocketAddress clientOf(SocketAddress peer) {
        if (peer == null || peer.hostAddress() == null) {
            return peer;
        }
        SocketAddress client = clients.get(Endpoint.of(peer));
        if (client != null) {
            return client;
        }
        Outgoing current = outgoing;
        return current != null && isAt(current.from(), peer.hostAddress()) ? null : peer;
    }

    /** Whether {@code peer} is at the address the relay connects from, which does not tell whose connection it is. */
    static boolean isRelay(InetAddress peer) {
        return ADDRESS.equals(peer.getHostAddress());
    }

    private static boolean isAt(InetAddress address, String host) {
        return Arrays.equals(address.getAddress(), literal(host));
    }

    private void relay(NetSocket front, NetClient netClient, String target, int port) {
        front.pause();
        netClient.connect(port, target).onComplete(ar -> {
            if (ar.failed()) {
                LOG.debugv("Bridge gateway relay: could not reach {0}:{1}: {2}", target, String.valueOf(port),
                        ar.cause().getMessage());
                front.close();
                return;
            }
            NetSocket back = ar.result();
            Endpoint own = Endpoint.of(back.localAddress());
            // Known before Floci can receive a byte. Another connection holds the address only when it goes to
            // another port of Floci's: this one is dropped, as its client could not be told from the other's.
            if (clients.putIfAbsent(own, front.remoteAddress()) != null) {
                back.close();
                front.close();
                return;
            }
            back.closeHandler(closed -> clients.remove(own));
            front.pipeTo(back).onFailure(err ->
                    LOG.debugv("Bridge gateway relay: pipe to Floci failed: {0}", err.getMessage()));
            back.pipeTo(front).onFailure(err ->
                    LOG.debugv("Bridge gateway relay: pipe to container failed: {0}", err.getMessage()));
        });
    }

    /** The default bridge's IPv4 gateway, or {@code null} when it has none. */
    public static String gatewayOf(Network bridge) {
        if (bridge == null || bridge.getIpam() == null || bridge.getIpam().getConfig() == null) {
            return null;
        }
        List<Network.Ipam.Config> configs = bridge.getIpam().getConfig();
        for (Network.Ipam.Config ipam : configs) {
            String gateway = ipam.getGateway();
            if (gateway != null && !gateway.isBlank() && !gateway.contains(":")) {
                return gateway;
            }
        }
        return null;
    }

    synchronized void onStop(@Observes ShutdownEvent ignored) {
        // A startup still inspecting the network or binding checks this flag and closes what it opens.
        stopped = true;
        for (GatewayServer listening : servers) {
            listening.server().close();
        }
        if (client != null) {
            client.close();
        }
    }
}
