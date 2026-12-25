package io.floci.aws.core.common.dns;

import io.floci.aws.config.AwsEndpointSpoofing;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.lifecycle.Resettable;
import io.netty.util.NetUtil;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.datagram.DatagramSocketOptions;
import io.vertx.core.net.NetServer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.SequencedMap;
import java.util.SequencedSet;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Embedded UDP/TCP DNS server that is injected into every spawned container (Lambda, RDS,
 * ElastiCache) as their DNS resolver.
 *
 * Resolves *.{floci.hostname} (and any configured extra-suffixes) to Floci's own
 * Docker network IP so virtual-hosted S3 URLs (my-bucket.floci:4566) work from
 * inside Lambda containers without requiring wildcard Docker aliases.
 *
 * When floci.dns.spoof-aws-endpoints is enabled, every AWS partition suffix and all of its
 * subdomains resolve to Floci as well. With public AWS API routing enabled, known VPC
 * clients receive the managed public destination, so their native routes still govern access.
 *
 * A {@link DnsSuffixSource} adds further suffixes that resolve to Floci's IP with all of their
 * subdomains, which is how real provider endpoint names are intercepted (transparent endpoint
 * injection), so clients built with explicit real endpoints land on the emulator.
 *
 * Also answers for any name a {@link DnsRecordSource} owns, which is how a service that holds
 * a private DNS zone (Cloud Map) gets real records rather than only API responses.
 *
 * A {@link DnsForwardingRuleSource} can steer a query away from all of that before it is
 * resolved, which is how a Route 53 Resolver forwarding rule associated with the querying
 * container's VPC sends matching names to the resolvers the rule names instead, and can block
 * it, as the VPC's DNS Firewall does.
 *
 * All other queries are forwarded to the upstream resolvers read from /etc/resolv.conf
 * (Docker's embedded DNS at 127.0.0.11), falling back to the configured public resolvers
 * (floci.dns.container-fallback-servers) so public hostnames still resolve when the
 * resolv.conf resolver does not answer.
 *
 * Inside Docker it listens on Floci's own container address. When Floci runs natively it listens on
 * the {@code docker0} bridge address, port 53, for the containers it launches (when the process may
 * bind that port), and on {@code 127.0.0.1} at {@code floci.dns.host-port} for the host's own
 * resolver. Each listener answers Floci's own names with its own address; only the one for
 * containers is handed to them. The host listener answers only the names Floci holds and refuses
 * the rest instead of forwarding them: the host's resolver handles those itself, and a forwarded
 * name it routes to Floci would come straight back.
 */
@ApplicationScoped
@Startup
public class EmbeddedDnsServer implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);

    /** The listeners' admission; injected after construction, so null while the constructor opens listeners. */
    @Inject
    Instance<HostListenerAddresses> hostListenerAddresses;
    private volatile HostListenerAddresses admissionSource;
    /** The listener addresses on the bridge side; guards the resolution of {@link #admissionSource}. */
    private final Set<String> guardedAddresses = ConcurrentHashMap.newKeySet();
    /** Whether Floci's own listener addresses go on the bridge side: all but an operator's listen-address. */
    private volatile boolean guardsListeners = true;
    static final int DNS_PORT = 53;
    /** RFC 1035: "names 255 octets or less", the root's included. */
    private static final int MAX_NAME_OCTETS = 255;
    private static final int MAX_NAME_POINTERS = 16;
    static final String LOOPBACK = "127.0.0.1";
    static final String INSTANCE_METADATA_ADDRESS = "169.254.169.254";
    /** The first label of that address's private DNS name. */
    static final String INSTANCE_METADATA_NAME = "instance-data";
    /** How long startup waits for the listener containers are given, before any of them can be launched. */
    static final long CONTAINER_LISTENER_WAIT_SECONDS = 5;
    private static final String FALLBACK_UPSTREAM = "127.0.0.11";
    // EDNS0-capable resolvers (Node/c-ares, glibc) advertise UDP payloads well above the
    // legacy 512-byte limit; CDN-backed public names return larger responses. Receiving into
    // a 512-byte buffer silently truncates the datagram and corrupts the forwarded answer.
    private static final int MAX_DNS_UDP_RESPONSE = 4096;
    // Per-upstream timeout. Bounded so trying every upstream stays under a typical 5s client
    // resolver timeout even in the worst case.
    private static final int FORWARD_TIMEOUT_MS = 1500;
    // Forwards block a thread for up to FORWARD_TIMEOUT_MS per target, so they get their own
    // bounded pool: a burst of queries to a dead resolver must not take every thread of the
    // shared worker pool that planQuery and the rest of the emulator also run on.
    private static final String FORWARD_POOL_NAME = "floci-dns-forward";
    private static final int FORWARD_POOL_SIZE = 8;
    public static final String DEFAULT_SUFFIX = "localhost.floci.io";
    public static final String LOCALSTACK_SUFFIX = "localhost.localstack.cloud";
    private static final Pattern EC2_PUBLIC_DNS_NAME =
            Pattern.compile("^ec2-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})\\.(?:compute-1|((?:[a-z0-9]+-)+\\d+)\\.compute)\\.[a-z0-9.-]+$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern EC2_PRIVATE_DNS_NAME =
            Pattern.compile("^ip-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})-(\\d{1,3})\\.(?:ec2|((?:[a-z0-9]+-)+\\d+)\\.compute)\\.internal$",
                    Pattern.CASE_INSENSITIVE);
    private static final Pattern EC2_RESOURCE_DNS_NAME =
            Pattern.compile("^i-[0-9a-f]+\\.(?:ec2|(?:[a-z0-9]+-)+\\d+\\.compute)\\.internal$", Pattern.CASE_INSENSITIVE);
    private static final Pattern INSTANCE_METADATA_DNS_NAME = Pattern.compile("^" + INSTANCE_METADATA_NAME
            + "\\.(?:ec2|((?:[a-z0-9]+-)+\\d+)\\.compute)\\.internal$", Pattern.CASE_INSENSITIVE);

    // Well-known emulator wildcard DNS domains that always resolve to Floci's IP.
    // The suffix "localhost.X" covers "localhost.X" itself and "*.localhost.X"; it does
    // NOT cover "*.X" (e.g. "localhost.floci.io" does NOT resolve bare "*.floci.io").
    //   localhost.localstack.cloud → localhost.localstack.cloud, *.localhost.localstack.cloud
    //   localhost.floci.io         → localhost.floci.io, *.localhost.floci.io
    public static final List<String> BUILTIN_SUFFIXES = List.of(DEFAULT_SUFFIX, LOCALSTACK_SUFFIX);

    private volatile String serverIp;
    private int primaryListenerPort = -1;
    private final SequencedSet<String> suffixes = new LinkedHashSet<>();
    private List<String> authoritativeSuffixes = List.of();
    private volatile List<String> upstreamDnsServers = List.of();
    /** The Region whose private DNS names a client in no VPC is given. */
    private volatile String defaultRegion;
    /** Whether the listeners handed to containers forward names Floci does not own (floci.dns.forward-enabled). */
    private volatile boolean containerListenersForward = true;
    /** What was answered lately; null where a deleted name is gone at once (floci.dns.resolver-cache). */
    private volatile ResolverCache resolverCache;
    private volatile WorkerExecutor forwardPool;
    /**
     * Guards the making of {@link #forwardPool}, not this object's monitor: {@link #resolverOnLocalAddress} holds that
     * while it waits for a bind, which the event loop making the pool for the first forwarded query may have to finish.
     */
    private final Object forwardPoolLock = new Object();
    private final List<Listeners> listeners = new CopyOnWriteArrayList<>();
    /** The listeners {@link #resolverOnLocalAddress} opened, by address; guarded by this object's monitor. */
    private final SequencedMap<String, Listeners> networkResolvers = new LinkedHashMap<>();
    private final Vertx listenerVertx;
    // Held as the Iterable a CDI Instance already is, so iterating resolves the beans lazily on
    // the packet path rather than at startup, where a source's storage must not be touched yet.
    private final Iterable<DnsRecordSource> recordSources;
    private final Iterable<DnsForwardingRuleSource> forwardingRuleSources;
    private final Iterable<DnsClientVpcSource> clientVpcSources;
    private final Iterable<DnsSuffixSource> suffixSources;

    private boolean publicAwsApi;
    private List<String> publicApiHosts = List.of();
    /** The front door that serves the AWS API and the declared peers in Floci's place, if one is configured. */
    private Optional<String> publicApiFrontDoor = Optional.empty();
    private PublicApiDnsResponse publicApiDnsResponse;

    EmbeddedDnsServer(List<String> suffixes) {
        this(suffixes, List.of());
    }

    /**
     * This container's address on the network the containers it launches join, which is how they reach this server.
     * The host's own lookup takes the first of its networks by name, which after a crash can be one Floci made and
     * is still on; it answers only when that network cannot be told. Where the network is named
     * ({@code floci.docker.network}) and Floci cannot tell its address on it, nothing answers: the host's
     * lookup could advertise an interface of another network, which the containers cannot reach.
     */
    static String ownAddress(EmulatorConfig config, CurrentContainerNetworkResolver currentContainer)
            throws UnknownHostException {
        Optional<String> address = currentContainer.resolveContainerIp();
        if (address.isPresent()) {
            return address.get();
        }
        if (config.docker().network().isPresent()) {
            throw new IllegalStateException("Cannot resolve the configured services Docker network for DNS");
        }
        return InetAddress.getLocalHost().getHostAddress();
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources) {
        this(suffixes, recordSources, List.of(), List.of());
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources) {
        this.listenerVertx = null;
        this.suffixes.addAll(BUILTIN_SUFFIXES);
        this.suffixes.addAll(suffixes);
        this.recordSources = recordSources;
        this.forwardingRuleSources = forwardingRuleSources;
        this.clientVpcSources = clientVpcSources;
        this.suffixSources = List.of();
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources, boolean publicAwsApi) {
        this(suffixes, recordSources, forwardingRuleSources, clientVpcSources, publicAwsApi, List.of());
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources, boolean publicAwsApi, List<String> publicApiHosts) {
        this(suffixes, recordSources, forwardingRuleSources, clientVpcSources, publicAwsApi, publicApiHosts, null);
    }

    EmbeddedDnsServer(List<String> suffixes, Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources, boolean publicAwsApi,
                      List<String> publicApiHosts, String publicUpstream) {
        this(suffixes, recordSources, forwardingRuleSources, clientVpcSources);
        this.publicAwsApi = publicAwsApi;
        this.publicApiHosts = publicApiHosts.stream().map(EmbeddedDnsServer::publicEndpointHost).distinct().toList();
        if (publicAwsApi) {
            this.suffixes.addAll(TlsConfigSource.awsEndpointSuffixes());
            useFrontDoor(Optional.ofNullable(publicUpstream));
        }
    }

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources,
                             Instance<DnsForwardingRuleSource> forwardingRuleSources,
                             Instance<DnsClientVpcSource> clientVpcSources,
                             Instance<DnsSuffixSource> suffixSources,
                             CurrentContainerNetworkResolver networkResolver, DockerBridgeAddress dockerBridge) {
        this(config, containerDetector, vertx, recordSources, forwardingRuleSources, clientVpcSources,
                networkResolver, dockerBridge, suffixSources, DNS_PORT);
    }

    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources,
                             Instance<DnsForwardingRuleSource> forwardingRuleSources,
                             Instance<DnsClientVpcSource> clientVpcSources,
                             CurrentContainerNetworkResolver networkResolver, DockerBridgeAddress dockerBridge) {
        this(config, containerDetector, vertx, recordSources, forwardingRuleSources, clientVpcSources,
                networkResolver, dockerBridge, List.of(), DNS_PORT);
    }

    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                             Instance<DnsRecordSource> recordSources,
                             Instance<DnsForwardingRuleSource> forwardingRuleSources,
                             Instance<DnsClientVpcSource> clientVpcSources,
                             CurrentContainerNetworkResolver networkResolver) {
        this(config, containerDetector, vertx, recordSources, forwardingRuleSources, clientVpcSources,
                networkResolver, new DockerBridgeAddress(), List.of(), DNS_PORT);
    }

    EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                      Iterable<DnsRecordSource> recordSources,
                      Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                      Iterable<DnsClientVpcSource> clientVpcSources,
                      CurrentContainerNetworkResolver networkResolver, int port) {
        this(config, containerDetector, vertx, recordSources, forwardingRuleSources, clientVpcSources,
                networkResolver, null, List.of(), port);
    }

    private EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx,
                               Iterable<DnsRecordSource> recordSources,
                               Iterable<DnsForwardingRuleSource> forwardingRuleSources,
                               Iterable<DnsClientVpcSource> clientVpcSources,
                               CurrentContainerNetworkResolver networkResolver, DockerBridgeAddress dockerBridge,
                               Iterable<DnsSuffixSource> suffixSources, int port) {
        this.suffixSources = suffixSources;
        this.listenerVertx = vertx;
        this.recordSources = recordSources;
        this.forwardingRuleSources = forwardingRuleSources;
        this.clientVpcSources = clientVpcSources;
        authoritativeSuffixes = config.dns().authoritativeSuffixes().orElse(List.of()).stream()
                .map(EmbeddedDnsServer::authoritativeSuffix).distinct().toList();
        containerListenersForward = config.dns().forwardEnabled().orElse(true);
        if (config.dns().resolverCache()) {
            useResolverCache(System::nanoTime);
        }
        boolean explicit = config.dns().listenAddress().isPresent();
        // An address the operator named serves whom they chose; Floci's own listeners serve Docker networks.
        guardsListeners = !explicit;
        try {
            if (explicit) {
                prepare(config);
                startListeners(vertx, resolveServerIp(config, networkResolver), port);
                return;
            }
            if (containerDetector.isRunningInContainer()) {
                prepare(config);
                if (config.dns().hostPort().isPresent()) {
                    LOG.info("floci.dns.host-port only applies when Floci runs natively; "
                            + "publish port 53/udp and 53/tcp of the Floci container instead");
                }
                if (port == DNS_PORT) {
                    listenForContainers(vertx, ownAddress(config, networkResolver), false);
                } else {
                    startListeners(vertx, resolveServerIp(config, networkResolver), port);
                }
                return;
            }
            OptionalInt hostPort = config.dns().hostPort();
            Optional<String> bridge = config.dns().bridgeListenerEnabled() && dockerBridge != null
                    ? dockerBridge.resolve() : Optional.empty();
            if (hostPort.isEmpty() && bridge.isEmpty()) {
                return;
            }
            prepare(config);
            if (hostPort.isPresent()) {
                listenForHost(vertx, hostPort.getAsInt());
            }
            bridge.ifPresent(address -> listenForContainers(vertx, address, true));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while starting the embedded DNS listeners", e);
        } catch (Exception e) {
            if (explicit) {
                throw new IllegalStateException("Cannot start DNS at floci.dns.listen-address="
                        + config.dns().listenAddress().orElseThrow(), e);
            }
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    void useResolverCache(LongSupplier nanoTime) {
        resolverCache = new ResolverCache(nanoTime);
    }

    /**
     * The listeners stay; only the names that were asked for go. Another cache takes the place of the old one, which is
     * all that a query still under way can add to: it may have read its record before the reset removed that.
     */
    @Override
    public void clear() {
        ResolverCache cache = resolverCache;
        if (cache != null) {
            resolverCache = cache.emptied();
        }
    }

    /** A service that clears after this one still answered for its names until then. */
    @Override
    public void afterReset() {
        clear();
    }

    @Override
    public void purgeAccount(String accountId) {
        ResolverCache cache = resolverCache;
        if (cache != null) {
            cache.forget(accountId);
        }
    }

    /** After the account's networks: until those are gone, a client on them can still ask. */
    @Override
    public int purgeOrder() {
        return 5;
    }

    int listenerPort() {
        return listeners.isEmpty() ? -1 : listeners.getFirst().udp().localAddress().port();
    }

    private Listeners startListeners(Vertx vertx, String address, int port) throws Exception {
        Future<Listeners> opening = listenAll(vertx, address, port);
        try {
            return opening.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } catch (Exception failure) {
            opening.onSuccess(bound -> {
                serverIp = null;
                listeners.remove(bound);
                bound.close();
            });
            throw failure;
        }
    }

    static String resolveServerIp(EmulatorConfig config, CurrentContainerNetworkResolver networkResolver)
            throws UnknownHostException {
        Optional<String> configured = config.dns().listenAddress();
        if (configured.isPresent()) {
            InetAddress address = InetAddress.ofLiteral(configured.get());
            if (!(address instanceof Inet4Address) || address.isAnyLocalAddress() || address.isMulticastAddress()) {
                throw new IllegalArgumentException("floci.dns.listen-address must be a concrete local IPv4 address");
            }
            return address.getHostAddress();
        }
        return ownAddress(config, networkResolver);
    }

    /**
     * The suffixes Floci resolves to itself: the built-in ones, {@code floci.hostname}, the extra suffixes
     * and whatever each {@link DnsSuffixSource} contributes, in that order.
     */
    public static SequencedSet<String> emulatorSuffixes(EmulatorConfig config) {
        return emulatorSuffixes(config, List.of());
    }

    public static SequencedSet<String> emulatorSuffixes(EmulatorConfig config, Iterable<DnsSuffixSource> sources) {
        SequencedSet<String> suffixes = new LinkedHashSet<>(BUILTIN_SUFFIXES);
        config.hostname().ifPresent(suffixes::add);
        LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()).ifPresent(suffixes::addAll);
        if (config.dns().spoofAwsEndpoints()) {
            suffixes.addAll(TlsConfigSource.awsEndpointSuffixes());
        }
        for (DnsSuffixSource source : sources) {
            suffixes.addAll(source.suffixes());
        }
        return suffixes;
    }

    private void prepare(EmulatorConfig config) {
        upstreamDnsServers = composeUpstreams(readResolvConfNameservers(), config.dns().containerFallbackServers());
        defaultRegion = config.defaultRegion();

        suffixes.addAll(emulatorSuffixes(config, suffixSources));
        if (config.dns().spoofAwsEndpoints()) {
            publicAwsApi = config.network().vpcRouting().enabled()
                    && config.network().vpcRouting().publicAwsApi();
            publicApiHosts = config.network().vpcRouting().publicAwsApiHosts().orElse(List.of()).stream()
                    .map(EmbeddedDnsServer::publicEndpointHost).distinct().toList();
            useFrontDoor(publicAwsApi ? config.network().vpcRouting().publicAwsApiUpstreamHost() : Optional.empty());
        }
        if (config.dns().spoofAwsEndpoints() && shouldWarnSpoofInvisibleToTls(true,
                TlsConfigSource.tlsEnabledVisibleToTls(), TlsConfigSource.spoofAwsEndpointsVisibleToTls())) {
            LOG.warnv("floci.dns.spoof-aws-endpoints is set in application config but the TLS certificate only reads it from FLOCI_DNS_SPOOF_AWS_ENDPOINTS or -Dfloci.dns.spoof-aws-endpoints; https:// calls to {0} will fail the handshake until it is set there.", TlsConfigSource.awsEndpointSuffixes());
        }
    }

    private void useFrontDoor(Optional<String> address) {
        publicApiFrontDoor = address;
        publicApiDnsResponse = address.map(PublicApiDnsResponse::new).orElse(null);
    }

    private void listenForContainers(Vertx vertx, String address, boolean onDockerBridge) {
        Future<Listeners> bound = listenAll(vertx, address, DNS_PORT)
                .onSuccess(socket -> LOG.infov(
                        "Embedded DNS server started on {0}:53, resolving {1} → {0}", address, suffixes))
                .onFailure(error -> {
                    if (onDockerBridge) {
                        LOG.infov("Embedded DNS server could not listen on the Docker bridge at {0}:53 ({1}), so "
                                + "the containers Floci launches keep resolving through Docker. Port 53 needs root "
                                + "or CAP_NET_BIND_SERVICE, or net.ipv4.ip_unprivileged_port_start=53; "
                                + "floci.dns.bridge-listener-enabled=false turns this listener off.",
                                address, error.getMessage());
                    } else {
                        LOG.warnv("Embedded DNS server failed to bind on {0}:53: {1}", address, error.getMessage());
                    }
                });
        awaitBind(bound, address);
    }

    /**
     * Holds startup until the bind succeeds or fails: until then {@link #getServerIp()} is empty, and a container
     * launched in that window would be created without Floci's resolver and never be given it.
     */
    private static void awaitBind(Future<Listeners> bound, String address) {
        try {
            bound.toCompletionStage().toCompletableFuture().get(CONTAINER_LISTENER_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException ignored) {
            // The failure handler has already logged why the bind failed; containers keep resolving without it.
        } catch (TimeoutException e) {
            LOG.warnv("Embedded DNS server on {0}:53 did not finish binding within {1} seconds; containers "
                    + "launched before it does are not given Floci''s resolver",
                    address, String.valueOf(CONTAINER_LISTENER_WAIT_SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void listenForHost(Vertx vertx, int port) {
        if (port < 1 || port > 65535) {
            LOG.warnv("Ignoring floci.dns.host-port {0}: not a port between 1 and 65535", String.valueOf(port));
            return;
        }
        bindAll(vertx, LOOPBACK, port, false)
                .onSuccess(socket -> LOG.infov("Embedded DNS server listening for the host on {0}:{1}",
                        LOOPBACK, String.valueOf(port)))
                .onFailure(error -> LOG.warnv("Embedded DNS server failed to bind on {0}:{1}: {2}",
                        LOOPBACK, String.valueOf(port), error.getMessage()));
    }

    public Optional<String> getServerIp() {
        return Optional.ofNullable(serverIp);
    }

    /** Addresses with both transports bound on an attached workload network. */
    public synchronized List<String> networkResolverIps() {
        return List.copyOf(networkResolvers.keySet());
    }

    /** Adds a listener on Floci's own address on an internal Docker network. */
    public synchronized String resolverOnLocalAddress(String address) {
        if (serverIp == null || primaryListenerPort < 0 || listenerVertx == null) {
            throw new IllegalStateException("The embedded DNS resolver is not listening");
        }
        if (serverIp.equals(address) || networkResolvers.containsKey(address)) {
            return address;
        }
        try {
            InetAddress local = InetAddress.ofLiteral(address);
            if (!(local instanceof Inet4Address) || local.isAnyLocalAddress() || local.isMulticastAddress()
                    || NetworkInterface.getByInetAddress(local) == null) {
                throw new IllegalArgumentException("A network resolver must use an owned local IPv4 address");
            }
            Future<Listeners> opening = openListeners(listenerVertx, address, primaryListenerPort,
                    containerListenersForward);
            try {
                Listeners bound = opening.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
                listeners.add(bound);
                networkResolvers.put(address, bound);
            } catch (Exception failure) {
                opening.onSuccess(Listeners::close);
                throw failure;
            }
            return address;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while binding a network DNS resolver", failure);
        } catch (IOException | IllegalArgumentException | ExecutionException | TimeoutException failure) {
            throw new IllegalStateException("Cannot serve DNS on connected network address " + address, failure);
        }
    }

    /** Closes what {@link #resolverOnLocalAddress} opened on {@code address}, once its network is gone. */
    public synchronized void leaveLocalAddress(String address) {
        Listeners gone = networkResolvers.remove(address);
        if (gone != null) {
            listeners.remove(gone);
            gone.close().onFailure(e -> LOG.warnv("Embedded DNS server could not close its listener on {0}: {1}",
                    address, e.getMessage()));
        }
    }

    /** Starts the listener the containers Floci launches are given as their resolver. */
    Future<DatagramSocket> listen(Vertx vertx, String address, int port) {
        return bind(vertx, address, port, containerListenersForward).map(bound -> {
            serverIp = address;
            return bound;
        });
    }

    /**
     * Starts a listener that answers Floci's own names with {@code address}, without handing it to containers. One
     * that does not forward refuses every name Floci does not hold.
     */
    Future<DatagramSocket> bind(Vertx vertx, String address, int port, boolean forwardsUnknownNames) {
        guard(address);
        DatagramSocket socket = vertx.createDatagramSocket(new DatagramSocketOptions().setIpV6(false));
        // A wildcard bind can reply from a different interface, which DNS clients reject.
        return socket.listen(port, address).map(bound -> {
            bound.handler(packet -> admitQuery(address, packet.sender().host(), () -> handleQuery(vertx, bound,
                    packet.data().getBytes(), packet.sender().host(), packet.sender().port(), address,
                    forwardsUnknownNames)));
            return bound;
        }).onFailure(error -> socket.close());
    }

    /**
     * Puts a listener's address on the bridge side, where a query is answered only from a Docker network or this
     * host: Linux accepts a packet for any of its addresses on any interface, so a LAN neighbour that routes the
     * Docker bridge address through this host would otherwise have an open, forwarding resolver. An address the
     * operator named with {@code floci.dns.listen-address}, and loopback, are not on it, and
     * {@link HostListenerAddresses#guardBridgeSide} guards nothing in a container whose API listens on a wildcard, as
     * the Docker images' does, where queries through a published port must still be answered.
     */
    private void guard(String address) {
        if (!guardsListeners) {
            return;
        }
        guardedAddresses.add(address);
        HostListenerAddresses resolved = admissionSource;
        if (resolved != null) {
            resolved.guardBridgeSide(address);
        }
    }

    /** The listeners' admission, once CDI has injected it; every query outside CDI, as in tests. */
    private ConnectionAdmission admission() {
        HostListenerAddresses resolved = admissionSource;
        if (resolved != null) {
            return resolved;
        }
        Instance<HostListenerAddresses> instance = hostListenerAddresses;
        if (instance == null || !instance.isResolvable()) {
            return ConnectionAdmission.ALL;
        }
        synchronized (guardedAddresses) {
            if (admissionSource == null) {
                HostListenerAddresses addresses = instance.get();
                guardedAddresses.forEach(addresses::guardBridgeSide);
                admissionSource = addresses;
            }
            return admissionSource;
        }
    }

    /**
     * Runs {@code answer} for a UDP query {@code admission()} admits. A query only a read of Docker's networks could
     * admit is dropped, never waited on: its source is learned in the background, so a client's retry, as every DNS
     * client makes, is answered, and a flood of datagrams from new or spoofed sources costs no worker per packet.
     */
    private void admitQuery(String localAddress, String sender, Runnable answer) {
        ConnectionAdmission admission = admission();
        if (admission == ConnectionAdmission.ALL) {
            answer.run();
            return;
        }
        InetAddress local = ipLiteral(localAddress);
        InetAddress peer = ipLiteral(sender);
        if (local == null || peer == null) {
            return;
        }
        // Only a datagram's own verdict counts refusals of earlier datagrams: those sources can be forged, so a TCP
        // connection from the same address is never refused for them.
        ConnectionAdmission.Verdict verdict = admission instanceof HostListenerAddresses addresses
                ? addresses.datagramVerdict(local, peer) : admission.verdict(local, peer);
        switch (verdict) {
            case ADMIT -> answer.run();
            case REFUSE -> LOG.debugv("Dropped a DNS query to {0} from {1}, which is on no Docker network",
                    localAddress, sender);
            case READ_DOCKER -> {
                LOG.debugv("Dropped a DNS query to {0} from {1} until a read of Docker''s networks says where it is",
                        localAddress, sender);
                admissionSource.learnInBackground(peer);
            }
        }
    }

    /** Defers to {@link #admission()} at each connection, for the TCP listeners opened before CDI injects it. */
    private final ConnectionAdmission tcpAdmission = new ConnectionAdmission() {
        @Override
        public Verdict verdict(InetAddress local, InetAddress peer) {
            return admission().verdict(local, peer);
        }

        @Override
        public boolean admits(InetAddress local, InetAddress peer) {
            return admission().admits(local, peer);
        }
    };

    private static InetAddress ipLiteral(String address) {
        if (address == null || address.isBlank() || !(address.indexOf(':') >= 0 || Character.isDigit(address.charAt(0)))) {
            return null;
        }
        try {
            return InetAddress.getByName(address);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    record Listeners(DatagramSocket udp, NetServer tcp) {
        Future<Void> close() {
            return Future.join(udp.close(), tcp.close()).mapEmpty();
        }
    }

    Future<Listeners> listenAll(Vertx vertx, String address, int port) {
        return bindAll(vertx, address, port, containerListenersForward).map(bound -> {
            primaryListenerPort = bound.udp().localAddress().port();
            serverIp = address;
            return bound;
        });
    }

    Future<Listeners> bindAll(Vertx vertx, String address, int port, boolean forwardsUnknownNames) {
        return openListeners(vertx, address, port, forwardsUnknownNames).map(bound -> {
            listeners.add(bound);
            return bound;
        });
    }

    private Future<Listeners> openListeners(Vertx vertx, String address, int port, boolean forwardsUnknownNames) {
        guard(address);
        return DnsTcpListener.listen(vertx, address, port, tcpAdmission,
                        (query, sender) -> answerQuery(vertx, query, sender, address, true, forwardsUnknownNames))
                .compose(tcp -> bind(vertx, address, tcp.actualPort(), forwardsUnknownNames)
                        .map(udp -> new Listeners(udp, tcp))
                        .recover(error -> tcp.close().compose(ignored -> Future.failedFuture(error))));
    }

    /** {@link EmbeddedDnsShutdown} calls this. */
    synchronized void stop() {
        serverIp = null;
        networkResolvers.clear();
        try {
            Future.join(listeners.stream().map(Listeners::close).toList())
                    .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            listeners.clear();
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while stopping the embedded DNS listeners", failure);
        } catch (ExecutionException failure) {
            throw new CompletionException("Cannot stop the embedded DNS listeners", failure.getCause());
        } catch (TimeoutException failure) {
            throw new CompletionException("Timed out stopping the embedded DNS listeners", failure);
        } finally {
            synchronized (forwardPoolLock) {
                if (forwardPool != null) {
                    forwardPool.close();
                }
            }
        }
    }

    // ── packet handling ───────────────────────────────────────────────────────

    void handleQuery(Vertx vertx, DatagramSocket socket, byte[] data,
                             String senderHost, int senderPort, String myIp) {
        handleQuery(vertx, socket, data, senderHost, senderPort, myIp, true);
    }

    void handleQuery(Vertx vertx, DatagramSocket socket, byte[] data,
                     String senderHost, int senderPort, String myIp, boolean forwardsUnknownNames) {
        answerQuery(vertx, data, senderHost, myIp, false, forwardsUnknownNames).onSuccess(response -> {
            if (response != null) {
                socket.send(Buffer.buffer(response), senderPort, senderHost);
            }
        }).onFailure(error -> LOG.warnv("DNS query failed: {0}", error.getMessage()));
    }

    private Future<byte[]> answerQuery(Vertx vertx, byte[] data, String senderHost, String myIp, boolean tcp, boolean forwardsUnknownNames) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            short txId = buf.getShort();
            short flags = buf.getShort();
            short qdCount = buf.getShort();
            buf.getShort(); // ancount
            buf.getShort(); // nscount
            buf.getShort(); // arcount

            if ((flags & 0x8000) != 0 || qdCount < 1) {
                return Future.succeededFuture(); // not a standard query
            }

            int questionOffset = buf.position(); // always 12 for a standard query
            if (qdCount == 1 && namesOneName(data, questionOffset)) {
                return answerQuestion(vertx, data, senderHost, myIp, tcp, forwardsUnknownNames);
            }
            return vertx.<Optional<DnsAnswer>>executeBlocking(() -> answerToUnreadable(senderHost), false)
                    .compose(answer -> answer.isPresent()
                            ? Future.succeededFuture(buildQuestionlessResponse(txId, answer.get().responseCode()))
                            : answerQuestion(vertx, data, senderHost, myIp, tcp, forwardsUnknownNames));
        } catch (Exception e) {
            LOG.debugv("DNS packet error: {0}", e.getMessage());
            return Future.succeededFuture();
        }
    }

    private Future<byte[]> answerQuestion(Vertx vertx, byte[] data, String senderHost, String myIp, boolean tcp,
                                          boolean forwardsUnknownNames) {
        try {
            ByteBuffer buf = ByteBuffer.wrap(data);
            short txId = buf.getShort();
            short flags = buf.getShort();
            short qdCount = buf.getShort();
            int questionOffset = 12;
            buf.position(questionOffset);
            String qname = readName(buf, data);
            short qtype = buf.getShort();
            short qclass = buf.getShort();
            int questionEnd = buf.position();
            boolean standardQuery = qdCount == 1 && qclass == 1 && (flags & 0x7840) == 0;

            return vertx.<PlanForClient>executeBlocking(() -> {
                        ClientVpcs.Origin origin = originForClient(senderHost);
                        return new PlanForClient(planQuery(qname, senderHost, myIp, qtype, standardQuery, origin),
                                origin.vpc() != null);
                    }, false)
                    .compose(planned -> {
                        QueryPlan plan = planned.plan();
                        if (plan.answer().isEmpty()) {
                            if (plan.ruleTargets().isEmpty()) {
                                if (!forwardsUnknownNames) {
                                    return Future.succeededFuture(planned.flagged(buildPublicResponse(data, txId,
                                            questionOffset, questionEnd, DnsAnswer.refused(), tcp)));
                                }
                                Future<byte[]> forwarded = forwardAsync(vertx, data, tcp);
                                return plan.routedUpstream() ? forwarded.map(publicApiDnsResponse::rewrite) : forwarded;
                            }
                            return forwardToRuleTargets(vertx, data, plan.ruleTargets(), tcp,
                                    qname, txId, questionOffset, questionEnd);
                        }
                        DnsAnswer records = plan.answer().orElseThrow();
                        if ((records.isPublicAuthorityAnswer() || plan.reservedAuthority()) && !standardQuery) {
                            records = DnsAnswer.refused();
                        }
                        byte[] response = records.isPublicAuthorityAnswer() || plan.reservedAuthority()
                                ? buildPublicResponse(data, txId, questionOffset, questionEnd, records, tcp,
                                        plan.reservedAuthority())
                                : !records.isEmpty()
                                ? buildAResponse(data, txId, questionOffset, questionEnd, records, tcp)
                                : records.responseCode() == DnsAnswer.SERVER_FAILURE
                                ? buildServerFailureResponse(data, txId, questionOffset, questionEnd)
                                : buildEmptyResponse(data, txId, questionOffset, questionEnd,
                                        records.nameExists() ? 0 : 3);
                        return Future.succeededFuture(planned.flagged(response));
                    });
        } catch (Exception e) {
            LOG.debugv("DNS packet error: {0}", e.getMessage());
            return Future.succeededFuture();
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    /**
     * The address this server answers for a name it spoofs, as a client in {@code origin} receives it
     * (the routed public AWS API address for a VPC client when that routing is on), or empty when the
     * server does not own the name or does not know its own address. An EC2 public DNS name answers
     * with the address it carries, and a declared public peer's name with the routed address for a client that has it.
     */
    public Optional<String> emulatorAddress(String name, DnsClientVpcSource.ClientVpc origin) {
        return emulatorAddress(name, origin, null);
    }

    public Optional<String> emulatorAddress(String name, DnsClientVpcSource.ClientVpc origin, String clientAddress) {
        Optional<String> publicInstance = resolveEc2PublicDnsName(name);
        if (publicInstance.isPresent()) {
            return publicInstance;
        }
        boolean routed = routesPublicApi(origin, clientAddress) && isUsableOrigin(origin);
        if (!matchesSuffix(name)) {
            return declaredPeerAddress(name, routed);
        }
        if (routed && isAwsEndpointName(name)) {
            return Optional.of(routedApiAddresses(name, origin, clientAddress).getFirst());
        }
        return routed ? getServerIp() : declaredPeerAddress(name, false).or(this::getServerIp);
    }

    /** Whether {@code name} is one of the public peers that are served outside Floci. */
    private boolean isDeclaredPeer(String name) {
        return publicAwsApi && publicApiHosts.contains(name.toLowerCase(Locale.ROOT));
    }

    /**
     * Where a client reaches the declared public peer {@code name}: at the routed public address with a VPC's routes,
     * and without them at the front door itself. Empty for another name, and without a configured front door, where
     * the upstream resolvers know the peer.
     */
    private Optional<String> declaredPeerAddress(String name, boolean routed) {
        if (!isDeclaredPeer(name)) {
            return Optional.empty();
        }
        return routed ? Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS) : publicApiFrontDoor;
    }

    /**
     * Whether this client reaches the public AWS API through its VPC's routes. Any other client, in a VPC or not,
     * reaches it at this server's own address. A caller that does not know the client's address asks for one with
     * the routes.
     */
    private boolean routesPublicApi(DnsClientVpcSource.ClientVpc origin, String clientAddress) {
        if (!publicAwsApi || origin == null) {
            return false;
        }
        if (clientAddress != null) {
            for (DnsClientVpcSource source : clientVpcSources) {
                if (!source.hasVpcRoutes(clientAddress)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * A same-region S3 or DynamoDB name answers its Gateway endpoint destination when an endpoint for that
     * service serves the caller's subnet, a name with an Interface endpoint in the caller's VPC the addresses of
     * that endpoint's interfaces, and any other the routed public API address.
     */
    private List<String> routedApiAddresses(String name, DnsClientVpcSource.ClientVpc origin, String clientAddress) {
        List<String> publicApi = List.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS);
        if (clientAddress == null) {
            return publicApi;
        }
        String service = gatewayEndpointService(name, origin.region());
        if (service != null) {
            for (DnsClientVpcSource source : clientVpcSources) {
                try {
                    if (source.gatewayEndpointServices(clientAddress).contains(service)) {
                        return List.of("s3".equals(service) ? EmulatorConfig.VpcRoutingConfig.GATEWAY_S3_ADDRESS
                                : EmulatorConfig.VpcRoutingConfig.GATEWAY_DYNAMODB_ADDRESS);
                    }
                } catch (RuntimeException failure) {
                    LOG.debugv("Gateway endpoint lookup failed for {0}: {1}", name, failure.getMessage());
                    break;
                }
            }
        }
        // Private DNS of an Interface endpoint applies VPC-wide, as on AWS.
        for (DnsClientVpcSource source : clientVpcSources) {
            try {
                List<String> interfaces = interfaceEndpoint(name, source.interfaceEndpoints(clientAddress));
                if (!interfaces.isEmpty()) {
                    return interfaces;
                }
            } catch (RuntimeException failure) {
                LOG.debugv("Interface endpoint lookup failed for {0}: {1}", name, failure.getMessage());
                break;
            }
        }
        return publicApi;
    }

    /** The addresses of the endpoint with {@code name}, or with a {@code *.}-prefixed one above it. */
    static List<String> interfaceEndpoint(String name, Map<String, List<String>> endpoints) {
        if (name == null || endpoints.isEmpty()) {
            return List.of();
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        for (Map.Entry<String, List<String>> endpoint : endpoints.entrySet()) {
            String privateName = endpoint.getKey();
            if (privateName.startsWith("*.") ? lower.endsWith(privateName.substring(1)) : lower.equals(privateName)) {
                return endpoint.getValue();
            }
        }
        return List.of();
    }

    /**
     * {@code s3} or {@code dynamodb} for a name AWS serves through that service's Gateway endpoint in
     * {@code region}, or null. S3 Control, website and FIPS names and DynamoDB Streams are not among them.
     */
    static String gatewayEndpointService(String name, String region) {
        if (name == null || region == null) {
            return null;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        for (String suffix : TlsConfigSource.awsEndpointSuffixes()) {
            if (!lower.endsWith("." + suffix)) {
                continue;
            }
            List<String> labels = List.of(lower.substring(0, lower.length() - suffix.length() - 1).split("\\.", -1));
            int last = labels.size() - 1;
            if (labels.equals(List.of("dynamodb", region))) {
                return "dynamodb";
            }
            if (last >= 1 && region.equals(labels.get(last))) {
                String service = labels.get(last - 1);
                if ("dualstack".equals(service) && last >= 2) {
                    service = labels.get(last - 2);
                }
                if ("s3".equals(service) || "s3-accesspoint".equals(service)) {
                    return "s3";
                }
            }
            // The legacy dash-region form.
            if (("s3-" + region).equals(labels.get(last))) {
                return "s3";
            }
        }
        // The global name (s3.amazonaws.com and its buckets), which is the endpoint of the region it signs for.
        Optional<AwsPartition.GlobalEndpoint> global = AwsPartitions.forRegionOrCommercial(region).globalEndpoint("s3");
        if (global.isPresent() && region.equals(global.get().signingRegion())
                && DomainNames.isWithin(lower, global.get().hostname())) {
            return "s3";
        }
        return null;
    }

    private static boolean isAwsEndpointName(String name) {
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        return TlsConfigSource.awsEndpointSuffixes().stream().anyMatch(suffix -> DomainNames.isWithin(lower, suffix));
    }

    boolean matchesSuffix(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        return DomainNames.isWithinAnyIgnoreCase(name, suffixes);
    }

    List<String> resolveARecord(String name, String myIp) {
        return resolveARecordWithOwnership(name, myIp)
                .map(DnsAnswer::addresses).orElse(List.of());
    }

    Optional<DnsAnswer> resolveARecordWithOwnership(String name, String myIp) {
        return resolveRecordWithOwnership(name, myIp, 1);
    }

    /** Resolves an owned alias using the DNS address bound by this server. */
    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type) {
        return resolveAliasTargetInVpc(name, hostedZoneId, type, null);
    }

    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress) {
        return firstAliasTarget(name, source -> source.resolveAliasTarget(name, hostedZoneId, type, listenerAddress));
    }

    public Optional<DnsAnswer> resolveAliasTargetInVpc(String name, String hostedZoneId, int type,
                                                       DnsClientVpcSource.ClientVpc origin) {
        return firstAliasTarget(name, source -> source.resolveAliasTargetInVpc(name, hostedZoneId, type, origin));
    }

    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type, String listenerAddress,
                                                 DnsClientVpcSource.ClientVpc origin) {
        return firstAliasTarget(name, source -> source.resolveAliasTarget(name, hostedZoneId, type, listenerAddress, origin));
    }

    public Optional<DnsAnswer> resolveAliasTarget(String name, String hostedZoneId, int type,
                                                 DnsClientVpcSource.ClientVpc origin) {
        return resolveAliasTargetInVpc(name, hostedZoneId, type, origin);
    }

    /** A lookup failure or competing resource owners must never fall through to ordinary DNS. */
    private Optional<DnsAnswer> firstAliasTarget(String name, Function<DnsRecordSource, Optional<DnsAnswer>> query) {
        DnsAnswer resolved = null;
        if (recordSources != null) {
            for (DnsRecordSource source : recordSources) {
                try {
                    Optional<DnsAnswer> candidate = query.apply(source);
                    if (candidate.isPresent()) {
                        if (resolved != null) {
                            return Optional.of(DnsAnswer.refused());
                        }
                        resolved = candidate.orElseThrow();
                    }
                } catch (RuntimeException failure) {
                    LOG.debugv("DNS alias source {0} failed to resolve {1}: {2}",
                            source.getClass().getSimpleName(), name, failure.getMessage());
                    return Optional.of(DnsAnswer.refused());
                }
            }
        }
        return Optional.ofNullable(resolved);
    }

    /** A declared public front door keeps its routed transport after validating its owned alias. */
    public Optional<DnsAnswer> resolvePublicAliasTarget(String publicName, String target, String hostedZoneId,
                                                        int type, DnsClientVpcSource.ClientVpc origin) {
        return resolvePublicAliasTarget(publicName, target, hostedZoneId, type, getServerIp().orElse(null), origin);
    }

    public Optional<DnsAnswer> resolvePublicAliasTarget(String publicName, String target, String hostedZoneId,
                                                        int type, String listenerAddress,
                                                        DnsClientVpcSource.ClientVpc origin) {
        Optional<DnsAnswer> resolved = resolveAliasTarget(target, hostedZoneId, type, listenerAddress, origin);
        String normalized = publicName.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        if (!publicAwsApi || origin != null && !isUsableOrigin(origin) || type != 1
                || !publicApiHosts.contains(normalized)) {
            return resolved;
        }
        resolved = firstAliasTarget(target,
                source -> source.resolveDeclaredPublicAliasTarget(target, hostedZoneId, type, listenerAddress, origin));
        return resolved.map(answer -> {
            boolean localListener = Optional.ofNullable(listenerAddress).map(address ->
                    answer.records().equals(List.of(new DnsRecord.Address(1, address)))).orElse(false);
            boolean nativeAlb = answer.records().equals(List.of(
                    new DnsRecord.Address(1, EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS)));
            boolean ownedListener = answer.responseCode() == 0 && (localListener || nativeAlb);
            if (ownedListener && origin == null) {
                return answer.viaUpstream();
            }
            if (nativeAlb) {
                return answer;
            }
            return ownedListener ? new DnsAnswer(
                    List.of(new DnsRecord.Address(1, EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS)),
                    answer.ttlSeconds(), answer.nameExists(), answer.authority(), answer.responseCode()) : answer;
        });
    }

    /**
     * What the record sources answer for a name, ahead of spoofing and upstream DNS, as a direct
     * query from origin resolves it: stored records first, and the whole answer under an
     * authoritative suffix. Empty when no source owns the name.
     */
    public Optional<DnsAnswer> resolveOwnedName(String name, int type, DnsClientVpcSource.ClientVpc origin) {
        return resolveOwnedName(name, type, getServerIp().orElse(null), origin);
    }

    public Optional<DnsAnswer> resolveOwnedName(String name, int type, String listenerAddress,
                                                DnsClientVpcSource.ClientVpc origin) {
        return resolveOwnedName(name, type, listenerAddress, origin, null);
    }

    public Optional<DnsAnswer> resolveOwnedName(String name, int type, String listenerAddress,
                                                DnsClientVpcSource.ClientVpc origin, String clientAddress) {
        boolean authoritative = hasAuthoritativeSuffix(name);
        boolean routed = routesPublicApi(origin, clientAddress);
        boolean externalPeer = !routed && isDeclaredPeer(name);
        boolean emulatorAddress = matchesSuffix(name) && (type == 1 || type == 28) && !externalPeer && !authoritative;
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, listenerAddress, origin,
                emulatorAddress, clientAddress)
                .filter(answer -> authoritative || !lacksDeclaredPeer(name, type, answer));
        if (emulatorAddress && stored.filter(answer -> yieldsToEmulator(name, answer)).isPresent()) {
            List<String> addresses = routed && isAwsEndpointName(name)
                    ? routedApiAddresses(name, origin, clientAddress) : List.of(listenerAddress);
            return resolveEmulatorName(name, addresses, type);
        }
        if (authoritative) {
            return Optional.of(authoritativeAnswer(stored.or(() -> resolveFromRecordSources(name, type, false,
                            listenerAddress, origin, false, clientAddress))
                    .or(() -> ec2PublicAnswer(name, type))));
        }
        return stored;
    }

    /** The owned API listener remains subject to the caller's ordinary public routing. */
    public Optional<String> publicApiAddress(DnsClientVpcSource.ClientVpc origin) {
        return publicApiAddress(getServerIp().orElse(null), origin);
    }

    public Optional<String> publicApiAddress(String listenerAddress, DnsClientVpcSource.ClientVpc origin) {
        return publicAwsApi && origin != null && isUsableOrigin(origin)
                ? Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_AWS_API_ADDRESS) : Optional.ofNullable(listenerAddress);
    }

    /** A native public ALB keeps its own TLS transport when API traffic uses an external front door. */
    public Optional<String> publicAlbHttpsAddress(DnsClientVpcSource.ClientVpc origin) {
        return publicAwsApi && origin != null && isUsableOrigin(origin)
                ? Optional.of(EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS) : getServerIp();
    }

    private Optional<DnsAnswer> resolveRecordWithOwnership(String name, String myIp, int type) {
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, myIp);
        if (hasAuthoritativeSuffix(name)) {
            return Optional.of(authoritativeAnswer(stored.or(() -> resolveFromRecordSources(name, type, false, myIp))
                    .or(() -> ec2PublicAnswer(name, type))));
        }
        if (stored.isPresent()) {
            return stored;
        }
        Optional<DnsAnswer> emulatorName = resolveEmulatorName(name, List.of(myIp), type);
        return emulatorName.isPresent() ? emulatorName : resolveFromRecordSources(name, type);
    }

    /**
     * What happens to one query, decided on a worker thread because every step behind it reads
     * storage: an answer Floci owns, a set of resolvers a rule forwards the query to, or neither,
     * which leaves it to the upstream resolvers.
     */
    record QueryPlan(Optional<DnsAnswer> answer, List<DnsForwardingRule.Target> ruleTargets,
                     boolean routedUpstream, boolean reservedAuthority) {

        QueryPlan(Optional<DnsAnswer> answer, List<DnsForwardingRule.Target> ruleTargets, boolean routedUpstream) {
            this(answer, ruleTargets, routedUpstream, false);
        }

        static final QueryPlan UPSTREAM = new QueryPlan(Optional.empty(), List.of(), false);
        static final QueryPlan ROUTED_UPSTREAM = new QueryPlan(Optional.empty(), List.of(), true);

        static QueryPlan answering(DnsAnswer answer) {
            return new QueryPlan(Optional.of(answer), List.of(), false);
        }

        static QueryPlan answeringReservedAuthority(DnsAnswer answer) {
            return new QueryPlan(Optional.of(answer), List.of(), false, true);
        }

        static QueryPlan forwardingTo(List<DnsForwardingRule.Target> targets) {
            return new QueryPlan(Optional.empty(), targets, false);
        }
    }

    /** A plan, and whether the client is in a VPC, whose resolver it asks. */
    private record PlanForClient(QueryPlan plan, boolean inVpc) {

        /**
         * The response with the flags of a VPC's resolver, which looks names up for its clients and is the authority
         * for none of them: recursion available, and never authoritative.
         */
        byte[] flagged(byte[] response) {
            if (inVpc) {
                response[2] &= (byte) ~0x04;
                response[3] |= (byte) 0x80;
            }
            return response;
        }
    }

    /**
     * Deployment-owned native dependencies answer only the exact currently admitted endpoint.
     * These explicit pins are authoritative over stored records and resolver forwarding rules.
     *
     * <p>
     * Stored public authority answers take precedence over broad emulator suffix spoofing, except
     * for the address queries described below. Other names the emulator itself owns come first,
     * whatever the rules say. Route 53 Resolver does the same for the AWS-internal domains it
     * autodefines system rules for, so that a rule for a broad domain (or for "." itself) cannot
     * send the platform's own names off to a resolver that knows nothing about them.
     *
     * <p>The one exception is an AWS endpoint name that a private zone associated with the querying
     * VPC covers: on AWS that zone answers the VPC ahead of public resolution, which emulator spoofing
     * stands in for. Floci's own names and EC2 internal names are not affected.
     *
     * <p>What the querying VPC's DNS Firewall blocks gets no further than that. It is not asked about
     * the emulator's own names, which containers find Floci by; it is about AWS's endpoint names.
     *
     * <p>A forwarding rule associated with the querying VPC is then applied before Floci resolves
     * the name from a record source, because a Resolver rule takes precedence over a private
     * hosted zone that matches the same name. For a standard address query under an emulator
     * suffix, what one of Floci's own sources answers, such as an RDS endpoint served in its VPC,
     * comes before a public zone's answer, whichever order CDI lists the sources in, and a name only
     * a public zone answers is answered as the emulator's own name, whatever the zone holds there,
     * as AWS answers its own endpoint names whatever public zone an account names like them, except
     * at a name under an AWS suffix that is no AWS endpoint's, where the zone answers. The
     * zone keeps the answer to other query types, and to a packet with a shape it refuses on its
     * own: more than one question, a class other than IN, or a non-standard opcode or flag.
     *
     * <p>The reverse lookup of a private or local address goes to no upstream resolver ({@link ReverseLookups}), also in
     * a packet of an odd shape, which is refused. A rule or a zone for its range, or for a part of it, still comes first.
     *
     * <p>A name that no source holds any more is still answered for as long as the resolver of a VPC would have it
     * ({@link ResolverCache}), where that is on. What a rule forwards or the firewall blocks is not.
     */
    QueryPlan planQuery(String name, String clientAddress, String myIp, int type) {
        return planQuery(name, clientAddress, myIp, type, true);
    }

    QueryPlan planQuery(String name, String clientAddress, String myIp, int type, boolean standardQuery) {
        return planQuery(name, clientAddress, myIp, type, standardQuery, originForClient(clientAddress));
    }

    private QueryPlan planQuery(String name, String clientAddress, String myIp, int type, boolean standardQuery,
                                ClientVpcs.Origin clientOrigin) {
        if (clientOrigin.conflicting()) {
            return QueryPlan.answering(DnsAnswer.refused());
        }
        Optional<DnsAnswer> control = Optional.empty();
        for (DnsClientVpcSource source : clientVpcSources) {
            Optional<DnsAnswer> answer = source.controlDependency(name, type, clientAddress);
            if (answer.isPresent()) {
                if (control.isPresent() && !control.equals(answer)) {
                    return QueryPlan.answering(DnsAnswer.refused());
                }
                control = answer;
            }
        }
        if (control.isPresent()) {
            return QueryPlan.answering(control.orElseThrow());
        }
        DnsClientVpcSource.ClientVpc origin = clientOrigin.vpc();
        ResolverCache cache = standardQuery ? resolverCache : null;
        UnaryOperator<Optional<DnsAnswer>> orStillCached = current -> cache == null ? current
                : cache.through(origin, name, type, current);
        boolean awsEndpointName = isAwsEndpointName(name);
        Optional<DnsAnswer> blocked = awsEndpointName || !matchesSuffix(name) ? blocked(name, type, origin)
                : Optional.empty();
        if (blocked.isPresent()) {
            return QueryPlan.answering(blocked.orElseThrow());
        }
        boolean routed = routesPublicApi(origin, clientAddress);
        boolean routedApi = routed && awsEndpointName;
        boolean externalPeer = !routed && isDeclaredPeer(name);
        boolean authoritative = hasAuthoritativeSuffix(name);
        boolean emulatorAddress = standardQuery && matchesSuffix(name) && (type == 1 || type == 28)
                && !externalPeer && !authoritative;
        Optional<DnsAnswer> stored = resolveFromRecordSources(name, type, true, myIp, origin, emulatorAddress, clientAddress)
                .filter(answer -> authoritative || !lacksDeclaredPeer(name, type, answer));
        Optional<DnsAnswer> emulatorName = externalPeer || authoritative ? Optional.empty() : resolveEmulatorName(name,
                routedApi ? routedApiAddresses(name, origin, clientAddress) : List.of(myIp), type);
        if (emulatorName.isPresent() && stored.isEmpty()) {
            // Spoofing stands in for public resolution. A private zone associated with the querying
            // VPC answers ahead of public resolution on AWS, including for an AWS endpoint name (how a
            // VPC is pointed at a centralized endpoint), so it answers here too, and only for that VPC.
            // Resolver forwarding rules still do not steer an emulator-owned name, as before.
            Optional<DnsAnswer> vpcScoped = origin == null || !awsEndpointName ? Optional.empty()
                    : firstAnswer(name, source -> source.resolvePrivate(name, type, origin, clientAddress));
            return QueryPlan.answering(orStillCached.apply(vpcScoped).orElseGet(emulatorName::orElseThrow));
        }
        if (EC2_RESOURCE_DNS_NAME.matcher(name).matches()) {
            // An instance's own name, which no rule for a broader domain takes from its VPC.
            Optional<DnsAnswer> instance = resolveFromRecordSources(name, type, false, myIp, origin, false,
                    clientAddress).filter(answer -> !answer.upstream());
            if (instance.isPresent()) {
                return QueryPlan.answering(instance.orElseThrow());
            }
        }
        // A rule steers the name whatever the query asks about it, so this is deliberately not
        // gated on the record type: the raw query is relayed to the rule's resolvers as it stands.
        Optional<DnsForwardingRule> rule = matchingRule(name, origin)
                .filter(found -> !ReverseLookups.precede(found, name));
        if (rule.isPresent() && rule.orElseThrow().forwards()) {
            return QueryPlan.forwardingTo(rule.orElseThrow().targets());
        }
        if (emulatorAddress && stored.filter(answer -> yieldsToEmulator(name, answer)).isPresent()) {
            return QueryPlan.answering(emulatorName.orElseThrow());
        }
        Optional<DnsAnswer> resource = orStillCached.apply(stored.or(() -> resolveFromRecordSources(name, type, false,
                myIp, origin, false, clientAddress)));
        if (authoritative) {
            // An EC2 public DNS name is backed by the address it carries, so it still answers inside a scope.
            return QueryPlan.answeringReservedAuthority(authoritativeAnswer(resource.or(() -> ec2PublicAnswer(name, type))));
        }
        QueryPlan upstream = publicApiDnsResponse != null && routed ? QueryPlan.ROUTED_UPSTREAM
                : QueryPlan.UPSTREAM;
        // A validated alias to a peer outside a VPC leads to the peer, as its own name does.
        return resource.filter(answer -> !answer.upstream())
                .or(() -> declaredPeerAddress(name, routed).map(address -> type == 1
                        ? DnsAnswer.records(List.of(address), DnsAnswer.DEFAULT_TTL_SECONDS) : DnsAnswer.noData()))
                .or(() -> resource.isPresent() ? Optional.empty()
                        : ReverseLookups.answer(name, type, origin == null ? defaultRegion : origin.region())
                                .map(answer -> standardQuery ? answer : DnsAnswer.refused()))
                .map(QueryPlan::answering)
                .orElse(upstream);
    }

    /**
     * Whether a public zone covers a declared public peer's name but holds no record for it. The peer is served outside
     * Floci, where nobody enters its record in the zone, so the zone does not deny the name. In a zone of that very
     * name the name exists, for the SOA and NS records, and only the address is missing. A record of another type is
     * the zone's word on the name, which then has no address. Under an authoritative suffix the peer has no address
     * outside the zones either, so there the zone's answer stands, with its SOA.
     */
    private boolean lacksDeclaredPeer(String name, int type, DnsAnswer stored) {
        if (!isDeclaredPeer(name)) {
            return false;
        }
        return stored.responseCode() == 3
                || type == 1 && stored.responseCode() == 0 && stored.isEmpty() && !hasPublicRecord(name);
    }

    private boolean hasPublicRecord(String name) {
        for (DnsRecordSource source : recordSources) {
            if (source.hasPublicRecord(name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether Floci's own address answers for {@code name}, which lies under one of its suffixes, instead of what a
     * public zone answers there. AWS answers its own endpoint names whatever public zone an account names like them. The
     * names AWS services give their customers' resources in zones of their own lie under an AWS suffix too without
     * being an endpoint's: there the zone decides, also when it holds no such name. What it refuses to answer, such as
     * an alias to a target that Floci does not serve, stays Floci's.
     */
    private static boolean yieldsToEmulator(String name, DnsAnswer stored) {
        return stored.isPublicAuthorityAnswer() && (stored.responseCode() == DnsAnswer.REFUSED
                || !AwsEndpointSpoofing.isHostedZoneName(name.toLowerCase(Locale.ROOT)));
    }

    private boolean hasAuthoritativeSuffix(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        String query = normalized;
        return authoritativeSuffixes.stream().anyMatch(suffix -> DomainNames.isWithin(query, suffix));
    }

    /** An EC2 public DNS name's own address, in the exact form AwsEndpoints.ec2PublicDns gives it, or empty. */
    private Optional<DnsAnswer> ec2PublicAnswer(String name, int type) {
        return resolveEc2PublicDnsName(name).map(address -> type == 1
                ? DnsAnswer.records(List.of(address), DnsAnswer.DEFAULT_TTL_SECONDS) : DnsAnswer.noData());
    }

    private static DnsAnswer authoritativeAnswer(Optional<DnsAnswer> resource) {
        return resource.map(answer -> answer.upstream() ? DnsAnswer.refused() : answer)
                .orElseGet(DnsAnswer::nxDomain);
    }

    private static String authoritativeSuffix(String value) {
        try {
            return publicEndpointHost(value);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("floci.dns.authoritative-suffixes requires exact DNS suffixes", invalid);
        }
    }

    private static String publicEndpointHost(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Public endpoint host must be an exact DNS name");
        }
        String host = value.toLowerCase(Locale.ROOT);
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (host.length() > 253
                || !host.matches("[a-z0-9_](?:[a-z0-9_-]*[a-z0-9_])?"
                        + "(?:\\.[a-z0-9_](?:[a-z0-9_-]*[a-z0-9_])?)*")
                || NetUtil.isValidIpV4Address(host)
                || Arrays.stream(host.split("\\.")).anyMatch(label ->
                        label.length() > 63 || label.startsWith("-") || label.endsWith("-"))) {
            throw new IllegalArgumentException("Public endpoint host must be an exact DNS name");
        }
        return host;
    }

    private Optional<DnsAnswer> resolveEmulatorName(String name, List<String> addresses, int type) {
        // An instance's public DNS name answers with its own address, ahead of any spoofed AWS suffix.
        Optional<String> publicInstance = resolveEc2PublicDnsName(name);
        if (publicInstance.isPresent()) {
            return Optional.of(type == 1 ? DnsAnswer.records(List.of(publicInstance.orElseThrow()),
                    DnsAnswer.DEFAULT_TTL_SECONDS) : DnsAnswer.noData());
        }
        if (matchesSuffix(name)) {
            return Optional.of(type == 1 ? DnsAnswer.records(addresses, DnsAnswer.DEFAULT_TTL_SECONDS)
                    : DnsAnswer.noData());
        }
        return resolveEc2PrivateDnsName(name)
                .map(address -> type == 1 ? DnsAnswer.records(List.of(address), DnsAnswer.DEFAULT_TTL_SECONDS)
                        : DnsAnswer.noData());
    }

    /**
     * The rule that governs this query: the most specific one whose domain matches the name among
     * those associated with the VPC the query came from. A source that throws is skipped rather
     * than allowed to fail the query, which is how {@link #resolveFromRecordSources} treats one too.
     */
    Optional<DnsForwardingRule> matchingRule(String name, String clientAddress) {
        return matchingRule(name, originForClient(clientAddress).vpc());
    }

    private Optional<DnsForwardingRule> matchingRule(String name, DnsClientVpcSource.ClientVpc origin) {
        if (forwardingRuleSources == null || name == null || name.isBlank() || origin == null) {
            return Optional.empty();
        }
        DnsForwardingRule best = null;
        for (DnsForwardingRuleSource source : forwardingRuleSources) {
            try {
                for (DnsForwardingRule rule :
                        source.rulesFor(origin.accountId(), origin.region(), origin.vpcId())) {
                    if (rule == null || !rule.matches(name)) {
                        continue;
                    }
                    if (best == null || rule.specificity() > best.specificity()) {
                        best = rule;
                    }
                }
            } catch (Exception e) {
                LOG.debugv("DNS forwarding rule source {0} failed for {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return Optional.ofNullable(best);
    }

    /** The answer to a query the VPC's DNS Firewall blocks. One that can't tell blocks it too, with SERVFAIL. */
    private Optional<DnsAnswer> blocked(String name, int type, DnsClientVpcSource.ClientVpc origin) {
        if (forwardingRuleSources == null || name == null || origin == null) {
            return Optional.empty();
        }
        try {
            for (DnsForwardingRuleSource source : forwardingRuleSources) {
                Optional<DnsAnswer> answer = source.blocked(origin.accountId(), origin.region(), origin.vpcId(), name,
                        type & 0xFFFF);
                if (answer.isPresent()) {
                    return answer;
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnv("DNS Firewall failed for {0}, so the query fails: {1}", name, e.getMessage());
            return Optional.of(DnsAnswer.serverFailure());
        }
    }

    /**
     * The answer to a query whose question can't be read as one name, from a client in a VPC with a DNS Firewall. The
     * resolver it would be passed on to might read a name the firewall blocks. Empty for any other client.
     */
    Optional<DnsAnswer> answerToUnreadable(String clientAddress) {
        DnsClientVpcSource.ClientVpc origin = originForClient(clientAddress).vpc();
        if (forwardingRuleSources == null || origin == null) {
            return Optional.empty();
        }
        try {
            for (DnsForwardingRuleSource source : forwardingRuleSources) {
                if (source.hasFirewall(origin.accountId(), origin.region(), origin.vpcId())) {
                    return Optional.of(DnsAnswer.formatError());
                }
            }
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnv("DNS Firewall failed for an unreadable query, so it fails: {0}", e.getMessage());
            return Optional.of(DnsAnswer.serverFailure());
        }
    }

    private ClientVpcs.Origin originForClient(String clientAddress) {
        return ClientVpcs.origin(clientVpcSources, clientAddress);
    }

    /**
     * Answers from a service that owns a private DNS zone, Cloud Map being the one that does
     * today. A source that throws must not take the DNS server down with it: the query falls
     * through to the upstream resolvers, which is what happened before any source existed.
     */
    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type) {
        return resolveFromRecordSources(name, type, false, null);
    }

    private Optional<DnsAnswer> resolveFromRecordSources(
            String name, int type, boolean authoritative, String listenerAddress) {
        return resolveFromRecordSources(name, type, authoritative, listenerAddress, null, false);
    }

    /**
     * With {@code ownAnswersFirst}, every answer of a public zone comes after every answer of Floci's own sources, an
     * empty one included, as it does for a standard address query under an emulator suffix.
     */
    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type, boolean authoritative,
                                                         String listenerAddress, DnsClientVpcSource.ClientVpc origin) {
        return resolveFromRecordSources(name, type, authoritative, listenerAddress, origin, false);
    }

    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type, boolean authoritative,
                                                         String listenerAddress, DnsClientVpcSource.ClientVpc origin,
                                                         boolean ownAnswersFirst) {
        return resolveFromRecordSources(name, type, authoritative, listenerAddress, origin, ownAnswersFirst, null);
    }

    private Optional<DnsAnswer> resolveFromRecordSources(String name, int type, boolean authoritative,
                                                         String listenerAddress, DnsClientVpcSource.ClientVpc origin,
                                                         boolean ownAnswersFirst, String clientAddress) {
        return firstAnswer(name, source -> authoritative
                ? source.resolveAuthoritative(name, type, listenerAddress, origin, clientAddress)
                : source.resolve(name, type, origin, clientAddress),
                ownAnswersFirst);
    }

    private Optional<DnsAnswer> firstAnswer(String name, Function<DnsRecordSource, Optional<DnsAnswer>> query) {
        return firstAnswer(name, query, false);
    }

    private Optional<DnsAnswer> firstAnswer(String name, Function<DnsRecordSource, Optional<DnsAnswer>> query,
                                          boolean ownAnswersFirst) {
        if (recordSources == null) {
            return Optional.empty();
        }
        // Two sources can own the same zone (a Cloud Map namespace and the Route 53 zone behind it),
        // and bean order is unspecified. An empty answer (NXDOMAIN, or NODATA for a name holding only
        // other types) only speaks for that source, so it ranks after another source's records, an
        // existing name before NXDOMAIN. With ownAnswersFirst, every answer of a public zone ranks
        // after every answer of Floci's own sources instead, so an empty answer of theirs, such as
        // RDS's for a stopped instance, wins over the zone's records.
        Optional<DnsAnswer> best = Optional.empty();
        int bestPrecedence = Integer.MAX_VALUE;
        for (DnsRecordSource source : recordSources) {
            try {
                Optional<DnsAnswer> answer = query.apply(source);
                if (answer != null && answer.isPresent()) {
                    int precedence = precedence(answer.get(), ownAnswersFirst);
                    if (precedence == 0) {
                        return answer;
                    }
                    if (precedence < bestPrecedence) {
                        best = answer;
                        bestPrecedence = precedence;
                    }
                }
            } catch (Exception e) {
                LOG.debugv("DNS record source {0} failed to resolve {1}: {2}",
                        source.getClass().getSimpleName(), name, e.getMessage());
            }
        }
        return best;
    }

    /**
     * Lowest first: records, an existing name without them, NXDOMAIN; with {@code ownAnswersFirst}, a public zone's
     * answers follow all three, in the same order.
     */
    private static int precedence(DnsAnswer answer, boolean ownAnswersFirst) {
        int precedence = !answer.isEmpty() ? 0 : answer.nameExists() ? 1 : 2;
        return ownAnswersFirst && answer.isPublicAuthorityAnswer() ? precedence + 3 : precedence;
    }

    byte[] buildEmptyResponse(byte[] query, short txId, int questionOffset, int questionEnd, int responseCode) {
        return buildAnswerlessResponse(query, txId, questionOffset, questionEnd,
                (short) (0x8580 | responseCode));
    }

    /**
     * The failure answer for a query a forwarding rule claimed and no target answered. Not
     * authoritative, unlike {@link #buildEmptyResponse}: Floci is not the authority for a name a
     * rule sends elsewhere, it only failed to reach the resolver that is.
     */
    byte[] buildServerFailureResponse(byte[] query, short txId, int questionOffset, int questionEnd) {
        return buildAnswerlessResponse(query, txId, questionOffset, questionEnd, (short) 0x8182);
    }

    /** A failure without the question, which could not be read. */
    private static byte[] buildQuestionlessResponse(short txId, int responseCode) {
        return ByteBuffer.allocate(12).putShort(txId).putShort((short) (0x8180 | responseCode)).array();
    }

    private static byte[] buildAnswerlessResponse(byte[] query, short txId, int questionOffset,
                                                  int questionEnd, short flags) {
        UdpPayload payload = udpPayload(query, questionEnd);
        ByteBuffer response = ByteBuffer.allocate(12 + questionEnd - questionOffset + (payload.edns() ? 11 : 0));
        response.putShort(txId);
        response.putShort(flags);
        response.putShort((short) 1);
        response.putShort((short) 0);
        response.putShort((short) 0);
        response.putShort((short) (payload.edns() ? 1 : 0));
        response.put(query, questionOffset, questionEnd - questionOffset);
        appendOpt(response, payload);
        return response.array();
    }

    /**
     * The address in an EC2 public DNS name exactly as {@link AwsEndpoints#ec2PublicDns} forms it
     * ({@code ec2-a-b-c-d.compute-1.amazonaws.com} in us-east-1), as {@code a.b.c.d}.
     */
    Optional<String> resolveEc2PublicDnsName(String name) {
        Matcher matcher = name == null ? null : EC2_PUBLIC_DNS_NAME.matcher(name);
        if (matcher == null || !matcher.matches()) {
            return Optional.empty();
        }
        String region = matcher.group(5) == null ? "us-east-1" : matcher.group(5); // partition-literal: compute-1 is us-east-1's zone
        // Only the vendored region catalog owns these names; new regions require a catalog update.
        if (!AwsRegions.isRegionId(region)) {
            return Optional.empty();
        }
        return addressOf(EC2_PUBLIC_DNS_NAME, name)
                .filter(address -> AwsEndpoints.ec2PublicDns(address, region).equalsIgnoreCase(name));
    }

    Optional<String> resolveEc2PrivateDnsName(String name) {
        Matcher metadata = INSTANCE_METADATA_DNS_NAME.matcher(name == null ? "" : name);
        if (metadata.matches()) {
            return metadata.group(1) == null || RegionResolver.isKnownRegion(metadata.group(1))
                    ? Optional.of(INSTANCE_METADATA_ADDRESS) : Optional.empty();
        }
        return addressOf(EC2_PRIVATE_DNS_NAME, name);
    }

    private static Optional<String> addressOf(Pattern pattern, String name) {
        if (name == null || name.isEmpty()) {
            return Optional.empty();
        }
        Matcher matcher = pattern.matcher(name);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        if (matcher.group(5) != null && !RegionResolver.isKnownRegion(matcher.group(5))) {
            return Optional.empty();
        }

        StringBuilder address = new StringBuilder();
        for (int i = 1; i <= 4; i++) {
            int octet = Integer.parseInt(matcher.group(i));
            if (octet > 255) {
                return Optional.empty();
            }
            if (i > 1) {
                address.append('.');
            }
            address.append(octet);
        }
        return Optional.of(address.toString());
    }

    /**
     * Whether the name at {@code position} is whole and {@link #readName} reads all of it: plain labels up to the root,
     * at most 255 octets, and no more pointers than that follows.
     */
    static boolean namesOneName(byte[] data, int position) {
        int octets = 0;
        int pointers = 0;
        int at = position;
        while (at < data.length) {
            int length = data[at] & 0xFF;
            if (length == 0) {
                return octets < MAX_NAME_OCTETS;
            }
            if ((length & 0xC0) == 0xC0) {
                if (at + 1 >= data.length || ++pointers > MAX_NAME_POINTERS) {
                    return false;
                }
                at = (length & 0x3F) << 8 | data[at + 1] & 0xFF;
            } else if ((length & 0xC0) != 0) {
                return false;
            } else {
                octets += length + 1;
                at += length + 1;
            }
            if (octets >= MAX_NAME_OCTETS) {
                return false;
            }
        }
        return false;
    }

    static String readName(ByteBuffer buf, byte[] data) {
        return readName(buf, data, 0);
    }

    private static String readName(ByteBuffer buf, byte[] data, int depth) {
        if (depth > MAX_NAME_POINTERS) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        int safety = 0;
        while (buf.hasRemaining() && safety++ < 128) {
            int len = buf.get() & 0xFF;
            if (len == 0) {
                break;
            }
            if ((len & 0xC0) == 0xC0) {
                // compression pointer
                if (!buf.hasRemaining()) {
                    break;
                }
                int offset = ((len & 0x3F) << 8) | (buf.get() & 0xFF);
                if (offset >= data.length) {
                    break;
                }
                ByteBuffer ptr = ByteBuffer.wrap(data);
                ptr.position(offset);
                if (sb.length() > 0) {
                    sb.append('.');
                }
                sb.append(readName(ptr, data, depth + 1));
                return sb.toString();
            }
            if (buf.remaining() < len) {
                buf.position(buf.limit());
                break;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            byte[] label = new byte[len];
            buf.get(label);
            sb.append(new String(label, StandardCharsets.US_ASCII));
        }
        return sb.toString();
    }

    byte[] buildAResponse(byte[] query, short txId, int questionOffset, int questionEnd, DnsAnswer answer) {
        return buildAResponse(query, txId, questionOffset, questionEnd, answer, false);
    }

    private byte[] buildAResponse(byte[] query, short txId, int questionOffset, int questionEnd,
                                  DnsAnswer answer, boolean tcp) {
        return buildAResponse(query, txId, questionOffset, questionEnd, answer, tcp, false);
    }

    private byte[] buildAResponse(byte[] query, short txId, int questionOffset, int questionEnd,
                                  DnsAnswer answer, boolean tcp, boolean reservedAuthority) {
        List<DnsRecord> records = answer.records();
        int questionLength = questionEnd - questionOffset;
        List<byte[]> data = records.stream().map(DnsRecord::data).toList();
        UdpPayload payload = udpPayload(query, questionEnd);
        int limit = tcp ? DnsTcpListener.MAX_MESSAGE_SIZE : payload.size();
        int responseLength = 12 + questionLength + (payload.edns() ? 11 : 0);
        int answerCount = 0;
        for (byte[] recordData : data) {
            if (responseLength + 12 + recordData.length > limit) {
                break;
            }
            responseLength += 12 + recordData.length;
            answerCount++;
        }
        boolean truncated = answerCount < records.size();
        ByteBuffer resp = ByteBuffer.allocate(responseLength);

        // header
        resp.putShort(txId);
        int flags = answer.authority() == null && !reservedAuthority ? 0x8180 : 0x8400 | (query[2] & 1) << 8;
        resp.putShort((short) (flags | (truncated ? 0x0200 : 0)));
        resp.putShort((short) 1);           // qdcount
        resp.putShort((short) answerCount); // ancount
        resp.putShort((short) 0);           // nscount
        resp.putShort((short) (payload.edns() ? 1 : 0)); // arcount

        // question (copied verbatim from query)
        resp.put(query, questionOffset, questionLength);

        // Each answer carries its own type and rdata; a CNAME can answer an address query.
        for (int i = 0; i < answerCount; i++) {
            resp.putShort((short) 0xC00C); // name pointer to offset 12 (start of question name)
            resp.putShort((short) records.get(i).type());
            resp.putShort((short) 1);       // class IN
            resp.putInt(answer.ttlSeconds());
            resp.putShort((short) data.get(i).length);
            resp.put(data.get(i));
        }
        appendOpt(resp, payload);
        return resp.array();
    }

    byte[] buildPublicResponse(byte[] query, short txId, int questionOffset, int questionEnd, DnsAnswer answer) {
        return buildPublicResponse(query, txId, questionOffset, questionEnd, answer, false);
    }

    private byte[] buildPublicResponse(byte[] query, short txId, int questionOffset, int questionEnd,
                                       DnsAnswer answer, boolean tcp) {
        return buildPublicResponse(query, txId, questionOffset, questionEnd, answer, tcp, false);
    }

    private byte[] buildPublicResponse(byte[] query, short txId, int questionOffset, int questionEnd,
                                       DnsAnswer answer, boolean tcp, boolean reservedAuthority) {
        if (!answer.isEmpty()) {
            return buildAResponse(query, txId, questionOffset, questionEnd, answer, tcp, reservedAuthority);
        }
        int flags = 0x8000 | (query[2] & 0x79) << 8 | answer.responseCode();
        if (reservedAuthority && answer.responseCode() != 5) {
            flags |= 0x0400;
        }
        DnsAnswer.Authority authority = answer.authority();
        if (authority == null) {
            return buildAnswerlessResponse(query, txId, questionOffset, questionEnd, (short) flags);
        }
        byte[] owner = DnsRecord.encodeName(authority.name());
        byte[] soa = authority.soa().data();
        UdpPayload payload = udpPayload(query, questionEnd);
        int questionLength = questionEnd - questionOffset;
        int length = 12 + questionLength + (payload.edns() ? 11 : 0);
        boolean fits = length + owner.length + 10 + soa.length
                <= (tcp ? DnsTcpListener.MAX_MESSAGE_SIZE : payload.size());
        ByteBuffer response = ByteBuffer.allocate(length + (fits ? owner.length + 10 + soa.length : 0));
        response.putShort(txId).putShort((short) (flags | 0x0400 | (fits ? 0 : 0x0200)));
        response.putShort((short) 1).putShort((short) 0).putShort((short) (fits ? 1 : 0))
                .putShort((short) (payload.edns() ? 1 : 0));
        response.put(query, questionOffset, questionLength);
        if (fits) {
            response.put(owner).putShort((short) 6).putShort((short) 1).putInt(authority.ttlSeconds())
                    .putShort((short) soa.length).put(soa);
        }
        appendOpt(response, payload);
        return response.array();
    }

    private record UdpPayload(int size, boolean edns) {}

    private static UdpPayload udpPayload(byte[] query, int questionEnd) {
        UdpPayload legacy = new UdpPayload(512, false);
        ByteBuffer packet = ByteBuffer.wrap(query);
        if (query.length < 12 || packet.getShort(4) != 1
                || packet.getShort(6) != 0 || packet.getShort(8) != 0) {
            return legacy;
        }
        int additionalCount = Short.toUnsignedInt(packet.getShort(10));
        packet.position(questionEnd);
        for (int i = 0; i < additionalCount; i++) {
            readName(packet, query);
            if (packet.remaining() < 10) {
                return legacy;
            }
            int type = Short.toUnsignedInt(packet.getShort());
            int size = Short.toUnsignedInt(packet.getShort());
            int ttl = packet.getInt();
            int dataLength = Short.toUnsignedInt(packet.getShort());
            if (packet.remaining() < dataLength) {
                return legacy;
            }
            packet.position(packet.position() + dataLength);
            if (type == 41 && ((ttl >>> 16) & 0xFF) == 0) {
                return new UdpPayload(Math.max(512, Math.min(size, MAX_DNS_UDP_RESPONSE)), true);
            }
        }
        return legacy;
    }

    private static void appendOpt(ByteBuffer response, UdpPayload payload) {
        if (payload.edns()) {
            response.put((byte) 0).putShort((short) 41).putShort((short) payload.size())
                    .putInt(0).putShort((short) 0);
        }
    }

    Future<byte[]> forwardAsync(Vertx vertx, byte[] query, boolean tcp) {
        List<String> upstreams = upstreamDnsServers;
        if (upstreams.isEmpty()) {
            return Future.succeededFuture();
        }
        List<DnsForwardingRule.Target> targets = upstreams.stream()
                .map(upstream -> new DnsForwardingRule.Target(upstream, DNS_PORT)).toList();
        return submitForward(forwardPool(vertx),
                () -> tcp ? forwardToTargetsTcp(query, targets) : forwardToTargets(query, targets));
    }

    /**
     * Sends the query to the resolvers a forwarding rule names instead of to the upstreams. The
     * order is shuffled because Route 53 Resolver picks a rule's target at random and retries
     * another one when it does not answer.
     *
     * <p>A rule whose targets are all unreachable fails this query with SERVFAIL rather than
     * falling back to the upstream resolvers. The rule said where the name lives, so an upstream
     * answer for it would be the wrong answer, and resolution of every other name is untouched.
     */
    private Future<byte[]> forwardToRuleTargets(Vertx vertx, byte[] query,
                                      List<DnsForwardingRule.Target> targets, boolean tcp, String qname,
                                      short txId, int questionOffset, int questionEnd) {
        return submitForward(forwardPool(vertx), () -> tcp
                ? forwardToTargetsTcp(query, shuffled(targets)) : forwardToTargets(query, shuffled(targets)))
                .recover(e -> {
                    LOG.warnv("Resolver rule forwarding for {0} failed on every target {1}: {2}",
                            qname, targets, e.getMessage());
                    return Future.succeededFuture(
                            buildServerFailureResponse(query, txId, questionOffset, questionEnd));
                });
    }

    static byte[] forwardToTargetsTcp(byte[] query, List<DnsForwardingRule.Target> targets) throws Exception {
        Exception last = null;
        for (DnsForwardingRule.Target target : targets) {
            try (Socket socket = new Socket()) {
                long deadline = System.nanoTime() + FORWARD_TIMEOUT_MS * 1_000_000L;
                socket.connect(new InetSocketAddress(target.address(), target.port()), FORWARD_TIMEOUT_MS);
                DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                output.write(ByteBuffer.allocate(query.length + 2).putShort((short) query.length).put(query).array());
                output.flush();
                while (true) {
                    byte[] prefix = readTcpBytes(socket, 2, deadline);
                    int length = Short.toUnsignedInt(ByteBuffer.wrap(prefix).getShort());
                    byte[] response = readTcpBytes(socket, length, deadline);
                    if (isValidResponse(query, response, response.length)) {
                        return response;
                    }
                }
            } catch (Exception e) {
                last = e;
                LOG.debugv("DNS TCP forward to {0} failed: {1}", target.address(), e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no resolvers to forward to");
    }

    private static byte[] readTcpBytes(Socket socket, int length, long deadline) throws IOException {
        byte[] bytes = new byte[length];
        InputStream input = socket.getInputStream();
        int offset = 0;
        while (offset < length) {
            long remainingNs = deadline - System.nanoTime();
            if (remainingNs <= 0) {
                throw new SocketTimeoutException("DNS TCP forward timeout");
            }
            socket.setSoTimeout((int) Math.max(1, remainingNs / 1_000_000L));
            int count = input.read(bytes, offset, length - offset);
            if (count == -1) {
                throw new EOFException("DNS TCP response ended before its advertised length");
            }
            offset += count;
        }
        return bytes;
    }

    /**
     * Runs a blocking forward on the pool without Vert.x's per-context ordering, so one
     * unresponsive upstream or rule target does not hold up forwarding for every other query.
     */
    static <T> Future<T> submitForward(WorkerExecutor pool, Callable<T> task) {
        return pool.executeBlocking(task, false);
    }

    WorkerExecutor forwardPool(Vertx vertx) {
        WorkerExecutor pool = forwardPool;
        if (pool == null) {
            synchronized (forwardPoolLock) {
                pool = forwardPool;
                if (pool == null) {
                    pool = vertx.createSharedWorkerExecutor(FORWARD_POOL_NAME, FORWARD_POOL_SIZE);
                    forwardPool = pool;
                }
            }
        }
        return pool;
    }

    private static List<DnsForwardingRule.Target> shuffled(List<DnsForwardingRule.Target> targets) {
        if (targets.size() < 2) {
            return targets;
        }
        List<DnsForwardingRule.Target> order = new ArrayList<>(targets);
        Collections.shuffle(order, ThreadLocalRandom.current());
        return order;
    }

    /**
     * Forwards the query to each upstream in order and returns the first valid UDP response.
     * Throws if every upstream times out or errors, so the caller can log a single warning.
     * The {@code upstreamPort} is parameterised for tests; production always uses {@link #DNS_PORT}.
     */
    static byte[] forwardToUpstreams(byte[] query, List<String> upstreams, int upstreamPort) throws Exception {
        return forwardToTargets(query, upstreams.stream()
                .map(upstream -> new DnsForwardingRule.Target(upstream, upstreamPort)).toList());
    }

    /**
     * Forwards the query to each target in order and returns the first valid UDP response. Targets
     * carry their own port because a resolver rule may name a resolver that does not listen on 53.
     */
    static byte[] forwardToTargets(byte[] query, List<DnsForwardingRule.Target> targets) throws Exception {
        Exception last = null;
        for (DnsForwardingRule.Target target : targets) {
            try (java.net.DatagramSocket fwd = new java.net.DatagramSocket()) {
                InetAddress addr = InetAddress.getByName(target.address());
                fwd.connect(addr, target.port());
                fwd.send(new DatagramPacket(query, query.length, addr, target.port()));
                long deadline = System.nanoTime() + FORWARD_TIMEOUT_MS * 1_000_000L;
                byte[] buf = new byte[MAX_DNS_UDP_RESPONSE];
                DatagramPacket resp = new DatagramPacket(buf, buf.length);
                while (true) {
                    long remainingNs = deadline - System.nanoTime();
                    if (remainingNs <= 0) {
                        throw new SocketTimeoutException("DNS forward timeout");
                    }
                    resp.setLength(buf.length);
                    // setSoTimeout(0) means wait forever, so never let the rounding reach 0.
                    fwd.setSoTimeout((int) Math.max(1, remainingNs / 1_000_000L));
                    fwd.receive(resp);
                    if (isValidResponse(query, resp.getData(), resp.getLength())) {
                        return Arrays.copyOf(resp.getData(), resp.getLength());
                    }
                }
            } catch (Exception e) {
                last = e;
                LOG.debugv("DNS forward to {0} failed: {1}", target.address(), e.getMessage());
            }
        }
        throw last != null ? last : new IOException("no resolvers to forward to");
    }

    /**
     * Builds the ordered, de-duplicated upstream list the forwarder tries in turn: the
     * resolver(s) from {@code /etc/resolv.conf} first (or Docker's embedded resolver as a
     * baseline when none are usable), then the configured public fallbacks. The fallbacks let
     * public names resolve even when the resolv.conf resolver does not answer, mirroring the
     * {@code --dns <FlociIP> --dns 8.8.8.8} workaround.
     */
    static List<String> composeUpstreams(List<String> resolvConf, List<String> fallbacks) {
        SequencedSet<String> ordered = new LinkedHashSet<>();
        for (String server : resolvConf) {
            if (isUsableUpstream(server)) {
                ordered.add(server.trim());
            }
        }
        if (ordered.isEmpty()) {
            ordered.add(FALLBACK_UPSTREAM);
        }
        if (fallbacks != null) {
            for (String server : fallbacks) {
                if (isUsableUpstream(server)) {
                    ordered.add(server.trim());
                }
            }
        }
        return List.copyOf(ordered);
    }

    private static boolean isUsableUpstream(String server) {
        return server != null && !server.isBlank() && !server.trim().equals("127.0.0.1");
    }

    static List<String> readResolvConfNameservers() {
        List<String> servers = new ArrayList<>();
        try {
            Path path = Path.of("/etc/resolv.conf");
            if (Files.exists(path)) {
                for (String line : Files.readAllLines(path)) {
                    line = line.trim();
                    if (line.startsWith("nameserver ")) {
                        servers.add(line.substring("nameserver ".length()).trim());
                    }
                }
            }
        } catch (Exception e) {
            LOG.debugv("Could not read /etc/resolv.conf: {0}", e.getMessage());
        }
        return servers;
    }

    /**
     * True when the datagram answers this query: same transaction ID, QR bit set, the same question
     * count, and the query's question echoed back. The name is compared ignoring ASCII case, like
     * glibc and c-ares, since a resolver may echo it case-folded. Only the question is compared:
     * clients usually append an EDNS OPT record to the query, and the answer section takes its place
     * in the response.
     */
    private static boolean isValidResponse(byte[] query, byte[] response, int length) {
        int questionEnd = questionEnd(query);
        // Also stops the question comparison reading stale buffer bytes past a short datagram.
        if (questionEnd < 0 || length < questionEnd) {
            return false;
        }
        if (response[0] != query[0] || response[1] != query[1]) {
            return false;
        }
        if ((response[2] & 0x80) == 0) {
            return false;
        }
        if (response[4] != query[4] || response[5] != query[5]) {
            return false;
        }
        int nameEnd = questionEnd - 4;
        for (int i = 12; i < nameEnd; i++) {
            if (asciiLower(response[i]) != asciiLower(query[i])) {
                return false;
            }
        }
        return Arrays.equals(query, nameEnd, questionEnd, response, nameEnd, questionEnd);
    }

    /** Label length bytes are below 64, so lowering every byte of the name only touches letters. */
    private static byte asciiLower(byte b) {
        return b >= 'A' && b <= 'Z' ? (byte) (b + ('a' - 'A')) : b;
    }

    /** End offset of the query's single question (name, type, class), or -1 if it is malformed. */
    private static int questionEnd(byte[] query) {
        int pos = 12;
        while (pos < query.length && query[pos] != 0) {
            pos += 1 + (query[pos] & 0xFF);
        }
        int end = pos + 1 + 4;
        return end <= query.length ? end : -1;
    }

    static boolean shouldWarnSpoofInvisibleToTls(boolean spoofConfigured, boolean tlsEnabled,
                                                 boolean spoofVisibleToTls) {
        return spoofConfigured && tlsEnabled && !spoofVisibleToTls;
    }

    EmbeddedDnsServer(List<String> suffixes, boolean spoofAwsEndpoints) {
        this(suffixes, List.of());
        if (spoofAwsEndpoints) {
            this.suffixes.addAll(TlsConfigSource.awsEndpointSuffixes());
        }
    }

    private static boolean isUsableOrigin(DnsClientVpcSource.ClientVpc clientVpc) {
        return isPresent(clientVpc.accountId()) && isPresent(clientVpc.region())
                && isPresent(clientVpc.vpcId());
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }
}
