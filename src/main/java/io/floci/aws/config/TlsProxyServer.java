package io.floci.aws.config;

import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.dns.DnsSuffixSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsHostnameContributor;
import io.netty.util.NetUtil;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.Startup;
import io.vertx.core.AsyncResult;
import io.vertx.core.Deployable;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.event.Reception;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

/**
 * A TCP proxy server that enables HTTP and HTTPS on the same port (LocalStack parity).
 *
 * <p>When TLS is enabled, Quarkus serves HTTP on an internal port (4510) and HTTPS on
 * another internal port (4511). This proxy listens on the public Floci port (4566) and
 * inspects the first byte of each incoming connection:
 * <ul>
 *   <li>{@code 0x16} (TLS ClientHello) → proxy to HTTPS backend (port 4511)</li>
 *   <li>Anything else → proxy to HTTP backend (port 4510)</li>
 * </ul>
 *
 * <p>This achieves true dual-protocol support on a single port, matching LocalStack's
 * behavior where both {@code http://localhost:4566} and {@code https://localhost:4566}
 * work simultaneously.
 *
 * <p>The same protocol-detecting handler is also bound on the configurable
 * {@code floci.tls.https-port} (443 by default). CDK/CloudFormation custom-resource
 * {@code cfn-response} callbacks hardcode {@code https://} and ignore the ResponseURL port,
 * so they PUT to 443 regardless of Floci's configured port; binding 443 lets those callbacks
 * reach Floci. The extra binding is skipped when the port is {@code 0} or equals the public port.
 * HTTPS load balancers may register a loopback backend for declared SNI hostnames on this
 * extra port. Other TLS uses the explicitly configured fallback, or the API backend by default.
 * Connections admitted by the managed public AWS API bridge always retain the API backend.
 *
 * <p>While a load balancer HTTPS listener, or an EKS cluster's public endpoint, is served behind that extra port, a
 * ClientHello there whose SNI server name it claims goes to it instead, without terminating TLS: see
 * {@link #routeServerNames}. Floci's endpoint names, no SNI, and unclaimed names keep the Floci route above.
 *
 * <p>Both listen on the configured {@code quarkus.http.host}, not the loopback pin
 * {@link TlsConfigSource} applies to Quarkus itself, and a non-loopback host needs the same consent
 * as without TLS; see {@link NetworkExposureGuard}.
 *
 * <p>This bean is only active when {@code floci.tls.enabled=true}. When TLS is disabled,
 * Quarkus serves HTTP directly on port 4566 and this proxy is not started.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
@Startup
public class TlsProxyServer {

    private static final Logger LOG = Logger.getLogger(TlsProxyServer.class);

    /** TLS record content type for Handshake (ClientHello). */
    public static final byte TLS_HANDSHAKE = 0x16;

    private static final int HTTP_BACKEND_PORT = TlsConfigSource.HTTP_INTERNAL_PORT;
    private static final int HTTPS_BACKEND_PORT = TlsConfigSource.HTTPS_INTERNAL_PORT;
    private static final long CLIENT_HELLO_TIMEOUT_MILLIS = 5_000;
    private static final String LOOPBACK = "127.0.0.1";
    /**
     * How many event loops serve each port. Every byte to and from Floci passes the proxy, and a server handles all of
     * its connections on the one event loop it listens from, so a single server let one large image push, which fills
     * a thread, hold up every other client.
     */
    static final int EVENT_LOOPS = Math.clamp(Runtime.getRuntime().availableProcessors(), 2, 16);
    /** The most of a failure's message a warning repeats. */
    private static final int MAX_LOGGED_FAILURE = 200;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final TlsHostnameContributor.ConfigLookup configLookup;
    private final Iterable<DnsSuffixSource> suffixSources;
    private final String host;
    private final int httpBackendPort;
    private final int httpsBackendPort;
    private final PublicApiProxySources publicSources;
    private final LoadBalancerProxySources loadBalancerSources;
    private String fallbackHost;
    /** The fallback's address when it is another host's, so a connection from it is known to be the fallback's own. */
    private String fallbackSource;
    private Set<String> fallbackNames = Set.of();
    private final List<NetServer> proxyServers = new CopyOnWriteArrayList<>();
    private volatile URI localApiUri;
    private final Set<String> endpointHosts = new LinkedHashSet<>();
    private final Set<String> endpointSuffixes = new LinkedHashSet<>();
    private boolean endpointNamesConfigured;
    private Future<NetServer> awsHttpsBind;
    /**
     * Ports whose bind definitively failed. Absent means bound, or not resolved yet: callers
     * default to treating the port as the proxy's until the outcome is known, which is what stops
     * an ELBv2 listener racing the proxy for it during start-up.
     */
    // Package-private for TlsProxyServerReservedPortTest, which needs to stage a failed bind.
    final Set<Integer> failedPorts = ConcurrentHashMap.newKeySet();
    /**
     * Notified with a port the proxy has just given up on. A listener that yielded while the bind
     * was still unresolved has no other way to learn the port came free, and would otherwise stay
     * registered with nothing serving it.
     */
    private final List<IntConsumer> portReleasedHandlers = new CopyOnWriteArrayList<>();
    private final Map<Integer, SharedTlsRoute> sharedTlsRoutes = new ConcurrentHashMap<>();

    private final RepeatedWarnings<Refusal> refusals = new RepeatedWarnings<>();
    /** From here on a connection closed unserved is expected, and logged at debug only. */
    private volatile boolean shutdownBegun;

    /** What one warning in each window of a connection closed unserved is for. */
    private record Refusal(int port, String reason) {
    }

    private record SharedTlsRoute(Object owner, ToIntFunction<String> backend, ToIntFunction<String> publicAlb) {}

    /** Registers a loopback TLS backend while this proxy retains the public socket. */
    public boolean registerTlsRoute(int port, Object owner, ToIntFunction<String> backend) {
        return registerTlsRoute(port, owner, backend, ignored -> 0);
    }

    /** The ALB selector admits only an owned internet-facing alias to the isolated public ALB transport. */
    public boolean registerTlsRoute(int port, Object owner, ToIntFunction<String> backend,
                                    ToIntFunction<String> publicAlb) {
        if (port == config.port() || !reservesPort(port)) {
            return false;
        }
        sharedTlsRoutes.compute(port, (ignored, existing) -> {
            if (existing != null && existing.owner() != owner) {
                throw new IllegalStateException("Another listener owns the shared TLS route");
            }
            return new SharedTlsRoute(owner, backend, publicAlb);
        });
        if (!reservesPort(port)) {
            unregisterTlsRoute(port, owner);
            return false;
        }
        return true;
    }

    public void unregisterTlsRoute(int port, Object owner) {
        sharedTlsRoutes.computeIfPresent(port, (ignored, existing) -> existing.owner() == owner ? null : existing);
    }

    /** Registers a callback invoked when a bind fails and the port stops being reserved. */
    public void onPortReleased(IntConsumer handler) {
        portReleasedHandlers.add(handler);
        failedPorts.forEach(handler::accept);
    }
    private NetClient client;
    private final ProxyPeerAddresses peerAddresses;
    private final Map<NetSocket, ProxyConnection> connections = new ConcurrentHashMap<>();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final List<ServerNameRouting> serverNameRoutings = new CopyOnWriteArrayList<>();
    private final Map<BackendConnection, Pin> pins = new ConcurrentHashMap<>();
    private final ClientHelloDeadline clientHelloDeadline;

    /** Picks the local port that serves a TLS server name arriving on a proxy port. */
    @FunctionalInterface
    public interface ServerNameRoute {
        /**
         * The backend target, or null for none. When {@code allowAliases} is false,
         * only a load balancer's own generated DNS name can claim the connection.
         */
        ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases);

        /**
         * As above, for a connection from {@code client}, the address the proxy accepted it from. A route that limits
         * who reaches its target ({@link ServerNameTarget#REFUSED}) reads it; others answer as above.
         */
        default ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases, String client) {
            return resolve(listenPort, serverName, allowAliases);
        }
    }

    /**
     * Where a claimed connection goes: {@code host} and {@code port}, the loopback address by default. With
     * {@code proxyProtocol} the target reads the client's address from a PROXY preface before the TLS bytes.
     */
    public record ServerNameTarget(String host, int port, String routeId, boolean proxyProtocol) {
        /** A name the route claims for a client it doesn't serve: the proxy closes the connection. */
        public static final ServerNameTarget REFUSED = new ServerNameTarget(null, 0, null);

        public ServerNameTarget(int port, String routeId) {
            this(LOOPBACK, port, routeId);
        }

        public ServerNameTarget(String host, int port, String routeId) {
            this(host, port, routeId, false);
        }
    }

    /** The route a loopback connection was pinned to from its ClientHello, and the name that ClientHello claimed. */
    public record PinnedRoute(String routeId, String serverName) {
        public PinnedRoute(String routeId) {
            this(routeId, null);
        }
    }

    /** Arms the one deadline a partial ClientHello has to complete by, from its first bytes. */
    interface ClientHelloDeadline {
        long arm(Runnable expired);

        void cancel(long id);

        static ClientHelloDeadline after(Vertx vertx, long millis) {
            return new ClientHelloDeadline() {
                @Override
                public long arm(Runnable expired) {
                    return vertx.setTimer(millis, id -> expired.run());
                }

                @Override
                public void cancel(long id) {
                    vertx.cancelTimer(id);
                }
            };
        }
    }

    private record ServerNameRouting(IntPredicate claimsServerNames, ServerNameRoute route) {}

    private record BackendConnection(int port, SocketAddress peer) {}

    private record Pin(NetSocket backSocket, PinnedRoute route) {}

    /**
     * Sends ClientHellos on the AWS-HTTPS port whose SNI the route claims to the target it names. A connection
     * waits for its whole ClientHello only while {@code claimsServerNames} of some route holds for the port;
     * otherwise it is dispatched on its first bytes. Each caller (load balancers, EKS) adds its own route; the routes
     * are asked in the order they were added, and the first target wins.
     */
    public void routeServerNames(IntPredicate claimsServerNames, ServerNameRoute route) {
        if (config.tls().enabled()) {
            configureEndpointNames();
        }
        serverNameRoutings.add(new ServerNameRouting(claimsServerNames, route));
    }

    /**
     * As {@link #routeServerNames}, for a route that claims only names a resource owns outright, as an EKS cluster's
     * endpoint name: it is asked before every route that may claim a name as an alias (a load balancer's host rule),
     * whenever either was added, as DNS sends such a name only to its owner.
     */
    public void routeOwnedServerNames(IntPredicate claimsServerNames, ServerNameRoute route) {
        if (config.tls().enabled()) {
            configureEndpointNames();
        }
        serverNameRoutings.add(0, new ServerNameRouting(claimsServerNames, route));
    }

    /**
     * Whether a ClientHello reaching port 443 can be routed by its server name, as an {@code https://} URL without a
     * port reaches it: TLS is on, the AWS-HTTPS port is 443 and not Floci's public port, and the proxy has bound it.
     * False while the bind is still pending.
     */
    public boolean routesServerNamesOn443() {
        return config.tls().httpsPort() == 443 && routesServerNamesOnAwsHttpsPort(0);
    }

    /**
     * Whether the proxy's listeners accept connections to {@code address}, an IP literal: they bind it, or a wildcard
     * that covers it ({@code ::} every address, {@code 0.0.0.0} every IPv4 one). A Floci on its default loopback host
     * doesn't accept connections to its Docker bridge address, though its DNS answers there.
     */
    public boolean listensOn(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String bound = NetworkExposureGuard.unbracket(host.strip());
        String wanted = NetworkExposureGuard.unbracket(address.strip());
        try {
            InetAddress target = InetAddress.getByName(wanted);
            if (NetworkExposureGuard.isWildcard(bound)) {
                return bound.contains(":") || target instanceof Inet4Address;
            }
            return InetAddress.getByName(bound).equals(target);
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /**
     * Whether a connection Floci makes to {@code address} stays on this host and is one the proxy's listeners accept.
     * The address is the one connected to, so no wildcard ({@link NetworkExposureGuard#connectedTo}).
     * Wider than {@link #listensOn}: a listener on {@code 0.0.0.0} accepts connections to this host's IPv6 addresses
     * too, as Java binds it to both.
     */
    public boolean listensOnOwn(InetAddress address) {
        String literal = address.getHostAddress();
        return (address.isLoopbackAddress() || NetworkExposureGuard.isAddressOfThisHost(literal))
                && (NetworkExposureGuard.isWildcard(host) || listensOn(literal));
    }

    /**
     * As above, for a connection to the API's own listener: with TLS on, {@link TlsConfigSource} binds it to loopback
     * and this proxy has the public address.
     */
    public boolean apiListensOnOwn(InetAddress address) {
        return config.tls().enabled() ? LOOPBACK.equals(address.getHostAddress()) : listensOnOwn(address);
    }

    /**
     * Whether TLS to {@code host} ends at the API's own listener when it reaches the proxy's {@code port}: no load
     * balancer, cluster or fallback takes it there. For an address a client sends no server name.
     */
    public boolean servesApiOverTls(int port, String host) {
        if (port == config.port() || !reservesPort(port)) {
            return reservesPort(port);
        }
        String name = NetworkExposureGuard.isIpLiteral(NetworkExposureGuard.unbracket(host))
                ? null : normalizeHostname(host);
        SharedTlsRoute shared = sharedTlsRoutes.get(port);
        return fallbackHost == null && serverNameTarget(port, serverNameRoute(port), name, null) == null
                && (shared == null || name == null || shared.backend().applyAsInt(name) <= 0);
    }

    /** As above, waiting up to {@code timeoutMillis} for the bind's outcome when it is still pending. */
    public boolean routesServerNamesOn443(long timeoutMillis) {
        return config.tls().httpsPort() == 443 && routesServerNamesOnAwsHttpsPort(timeoutMillis);
    }

    /**
     * Whether the separate AWS-HTTPS port is bound, waiting up to {@code timeoutMillis} for a pending bind. Unlike
     * {@link #reservesPort}, a bind not resolved yet is not taken as held: an unprivileged Floci never binds port 443.
     */
    boolean routesServerNamesOnAwsHttpsPort(long timeoutMillis) {
        Future<NetServer> bind = awsHttpsBind;
        if (bind == null) {
            return false;
        }
        if (!bind.isComplete() && timeoutMillis > 0) {
            try {
                bind.toCompletionStage().toCompletableFuture().get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException e) {
                return false;
            }
        }
        return bind.succeeded();
    }

    /** Returns the route selected from the ClientHello for this loopback connection, or null. */
    public PinnedRoute pinnedRoute(int backendPort, SocketAddress peer) {
        Pin pin = pins.get(new BackendConnection(backendPort, peer));
        return pin == null ? null : pin.route();
    }

    /** In-process API calls must enter the proxy that supplies the private listener's PROXY preface. */
    public URI localApiEndpoint(URI directListener) {
        if (directListener == null || !config.tls().enabled() || directListener.getPort() != httpBackendPort) {
            return directListener;
        }
        return localApiUri;
    }

    @Inject
    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, PublicApiProxySources publicSources,
                          LoadBalancerProxySources loadBalancerSources, Instance<DnsSuffixSource> suffixSources,
                          ProxyPeerAddresses peerAddresses) {
        this(vertx, config, NetworkExposureGuard.publicHost(mpConfig), HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT,
                publicSources, loadBalancerSources, ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS),
                key -> mpConfig.getOptionalValue(key, String.class).filter(value -> !value.isBlank()),
                suffixSources, peerAddresses);
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig,
                          Instance<DnsSuffixSource> suffixSources, ProxyPeerAddresses peerAddresses) {
        this(vertx, config, mpConfig, new PublicApiProxySources(), new LoadBalancerProxySources(),
                suffixSources, peerAddresses);
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ProxyPeerAddresses peerAddresses) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort,
                ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS), peerAddresses);
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline, ProxyPeerAddresses peerAddresses) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, clientHelloDeadline,
                key -> Optional.empty(), List.of(), peerAddresses);
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline, TlsHostnameContributor.ConfigLookup configLookup,
                   Iterable<DnsSuffixSource> suffixSources, ProxyPeerAddresses peerAddresses) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, new PublicApiProxySources(),
                new LoadBalancerProxySources(), clientHelloDeadline, configLookup, suffixSources, peerAddresses);
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, PublicApiProxySources publicSources,
                          LoadBalancerProxySources loadBalancerSources, Instance<DnsSuffixSource> suffixSources) {
        this(vertx, config, NetworkExposureGuard.publicHost(mpConfig), HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT,
                publicSources, loadBalancerSources, ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS),
                key -> mpConfig.getOptionalValue(key, String.class).filter(value -> !value.isBlank()), suffixSources);
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, PublicApiProxySources publicSources,
                          LoadBalancerProxySources loadBalancerSources) {
        this(vertx, config, NetworkExposureGuard.publicHost(mpConfig), HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT,
                publicSources, loadBalancerSources, ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS),
                key -> mpConfig.getOptionalValue(key, String.class).filter(value -> !value.isBlank()), List.of());
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, Instance<DnsSuffixSource> suffixSources) {
        this(vertx, config, NetworkExposureGuard.publicHost(mpConfig), HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT,
                new PublicApiProxySources(), new LoadBalancerProxySources(),
                ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS),
                key -> mpConfig.getOptionalValue(key, String.class).filter(value -> !value.isBlank()), suffixSources);
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline, TlsHostnameContributor.ConfigLookup configLookup,
                   Iterable<DnsSuffixSource> suffixSources) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, new PublicApiProxySources(),
                new LoadBalancerProxySources(), clientHelloDeadline, configLookup, suffixSources);
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, PublicApiProxySources publicSources) {
        this(vertx, config, mpConfig, publicSources, new LoadBalancerProxySources());
    }

    /** Visible for testing: lets tests point the proxy at backends on non-default ports. */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, new PublicApiProxySources());
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   PublicApiProxySources publicSources) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, publicSources, new LoadBalancerProxySources());
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   PublicApiProxySources publicSources, LoadBalancerProxySources loadBalancerSources) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, publicSources, loadBalancerSources,
                ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS));
    }

    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig) {
        this(vertx, config, mpConfig, new PublicApiProxySources(), new LoadBalancerProxySources());
    }

    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, new PublicApiProxySources(),
                new LoadBalancerProxySources(), clientHelloDeadline);
    }

    private TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                           PublicApiProxySources publicSources, LoadBalancerProxySources loadBalancerSources,
                           ClientHelloDeadline clientHelloDeadline) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, publicSources, loadBalancerSources,
                clientHelloDeadline, key -> Optional.empty(), List.of());
    }

    private TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                           PublicApiProxySources publicSources, LoadBalancerProxySources loadBalancerSources,
                           ClientHelloDeadline clientHelloDeadline, TlsHostnameContributor.ConfigLookup configLookup,
                           Iterable<DnsSuffixSource> suffixSources) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, publicSources, loadBalancerSources,
                clientHelloDeadline, configLookup, suffixSources, new ProxyPeerAddresses());
    }

    private TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                           PublicApiProxySources publicSources, LoadBalancerProxySources loadBalancerSources,
                           ClientHelloDeadline clientHelloDeadline, TlsHostnameContributor.ConfigLookup configLookup,
                           Iterable<DnsSuffixSource> suffixSources, ProxyPeerAddresses peerAddresses) {
        this.peerAddresses = peerAddresses;
        this.configLookup = configLookup;
        this.suffixSources = suffixSources;
        this.vertx = vertx;
        this.config = config;
        this.host = host;
        this.httpBackendPort = httpBackendPort;
        this.httpsBackendPort = httpsBackendPort;
        this.publicSources = publicSources;
        this.loadBalancerSources = loadBalancerSources;
        this.clientHelloDeadline = clientHelloDeadline;
        startIfTlsEnabled();
    }

    private void startIfTlsEnabled() {
        if (!config.tls().enabled()) {
            return;
        }

        validateFallback();
        NetworkExposureGuard.requireConsent(host, config.security());

        client = vertx.createNetClient();

        for (int port : listenPorts()) {
            NetServer server = newServer(port, port);
            Future<NetServer> bind = listen(server);
            if (port != config.port()) {
                awsHttpsBind = bind;
            }
            bind.onComplete(ar -> {
                if (ar.succeeded()) {
                    failedPorts.remove(port);
                    LOG.infov("TLS proxy: listening on {0}:{1} (HTTP→{2}, HTTPS→{3})",
                            host, String.valueOf(port), String.valueOf(httpBackendPort), String.valueOf(httpsBackendPort));
                    serveOnMoreEventLoops(port, ar.result().actualPort());
                } else if (port == config.port()) {
                    LOG.errorv("TLS proxy: failed to start on public port {0}: {1}",
                            String.valueOf(port), ar.cause().getMessage());
                } else {
                    failedPorts.add(port);
                    portReleasedHandlers.forEach(h -> h.accept(port));
                    // The extra AWS-HTTPS port (443 by default) is privileged; binding it fails in
                    // unprivileged environments (e.g. CI/test). Non-fatal — HTTPS on that port is
                    // simply unavailable. Set floci.tls.https-port=0 to skip the attempt.
                    LOG.warnv("TLS proxy: could not bind AWS-HTTPS port {0} ({1}); HTTPS on {0} unavailable. "
                            + "Binding privileged ports needs elevated privileges — set floci.tls.https-port=0 to disable.",
                            String.valueOf(port), ar.cause().getMessage());
                }
            });
            if (port == config.port()) {
                try {
                    bind.toCompletionStage().toCompletableFuture().join();
                    localApiUri = connectUri(host, server.actualPort());
                } catch (RuntimeException e) {
                    stop();
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    throw new IllegalStateException(
                            "TLS proxy failed to bind public port " + port, cause);
                }
            }
        }
    }

    private synchronized void configureEndpointNames() {
        if (endpointNamesConfigured) {
            return;
        }
        endpointHosts.addAll(TlsConfigSource.defaultEndpointHostnames());
        Set<String> suffixes = new LinkedHashSet<>(EmbeddedDnsServer.emulatorSuffixes(config, suffixSources));
        suffixes.add("localhost");
        try {
            String baseHost = URI.create(config.baseUrl()).getHost();
            if (baseHost != null) {
                suffixes.add(baseHost);
            }
        } catch (IllegalArgumentException e) {
            LOG.debugv(e, "TLS proxy: cannot read the hostname from floci.base-url");
        }
        config.docker().hostOverride().map(TlsProxyServer::normalizeHost).ifPresent(endpointHosts::add);
        for (TlsHostnameContributor contributor : TlsHostnameContributor.discover()) {
            contributor.endpointHosts(configLookup).stream().map(TlsProxyServer::normalizeHost)
                    .forEach(endpointHosts::add);
        }
        suffixes.stream().map(TlsProxyServer::normalizeHost).filter(suffix -> !suffix.isEmpty())
                .forEach(endpointSuffixes::add);
        endpointHosts.addAll(endpointSuffixes);
        endpointNamesConfigured = true;
    }

    private static String normalizeHost(String host) {
        String name = host.strip().toLowerCase(Locale.ROOT);
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    public Future<Integer> boundAwsHttpsPort() {
        if (awsHttpsBind == null) {
            return Future.failedFuture("TLS proxy did not attempt a separate AWS-HTTPS bind (tls.enabled="
                    + config.tls().enabled() + ", tls.https-port=" + config.tls().httpsPort()
                    + ", public port=" + config.port() + ")");
        }
        return awsHttpsBind.map(NetServer::actualPort);
    }

    private NetServer newServer(int listenPort, int bindPort) {
        NetServer server = vertx.createNetServer(new NetServerOptions().setHost(host).setPort(bindPort));
        server.connectHandler(buildConnectHandler(listenPort));
        proxyServers.add(server);
        return server;
    }

    /** A server whose port opens after {@link #stop()} has closed the ones it knew closes again. */
    private Future<NetServer> listen(NetServer server) {
        return server.listen().onSuccess(bound -> {
            if (stopped.get()) {
                bound.close();
            }
        });
    }

    /** Vert.x shares the bound port among servers of one address and gives each new connection to the next of them. */
    private void serveOnMoreEventLoops(int listenPort, int boundPort) {
        Supplier<Deployable> server = () -> context -> stopped.get()
                ? Future.succeededFuture() : listen(newServer(listenPort, boundPort));
        vertx.deployVerticle(server, new DeploymentOptions().setInstances(EVENT_LOOPS - 1))
                .onFailure(error -> LOG.warnv("TLS proxy: port {0} is served by one thread only: {1}",
                        String.valueOf(boundPort), error.getMessage()));
    }

    private void validateFallback() {
        Set<String> names = new LinkedHashSet<>();
        for (String name : config.tls().awsHttpsFallbackHosts().orElse(List.of())) {
            String normalized = normalizeHostname(name);
            if (normalized.isEmpty() || normalized.length() > 253
                    || NetUtil.isValidIpV4Address(normalized) || NetUtil.isValidIpV6Address(normalized)
                    || !normalized.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
                        + "(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*")
                    || !names.add(normalized)) {
                throw new IllegalArgumentException("TLS fallback hosts must be distinct exact DNS hostnames");
            }
        }
        fallbackNames = Set.copyOf(names);
        int fallbackPort = config.tls().awsHttpsFallbackPort();
        if (fallbackPort == 0) {
            if (config.tls().awsHttpsFallbackProxyProtocol()) {
                throw new IllegalArgumentException("External PROXY transport requires a configured TLS fallback");
            }
            if (!fallbackNames.isEmpty()) {
                throw new IllegalArgumentException("Explicit TLS fallback hosts require a fallback destination");
            }
            return;
        }
        int awsPort = config.tls().httpsPort();
        if (fallbackPort < 1 || fallbackPort > 65535 || awsPort < 1 || awsPort > 65535
                || awsPort == config.port()) {
            throw new IllegalArgumentException("TLS fallback requires valid, distinct AWS HTTPS and fallback ports");
        }
        String selected = config.tls().awsHttpsFallbackHost().orElse("127.0.0.1");
        if (!NetUtil.isValidIpV4Address(selected)) {
            throw new IllegalArgumentException("TLS fallback must be an explicit local IPv4 address");
        }
        try {
            InetAddress address = InetAddress.getByName(selected);
            boolean reservedEmulation = Byte.toUnsignedInt(address.getAddress()[0]) >= 240
                    && !"255.255.255.255".equals(selected);
            if (!address.getHostAddress().equals(selected)
                    || (!address.isLoopbackAddress() && !address.isSiteLocalAddress() && !reservedEmulation)) {
                throw new IllegalArgumentException("TLS fallback must be a canonical local IPv4 address");
            }
            boolean local = address.isLoopbackAddress() || NetworkInterface.getByInetAddress(address) != null;
            if (local && (fallbackPort == config.port() || fallbackPort == awsPort
                    || fallbackPort == httpBackendPort || fallbackPort == httpsBackendPort)) {
                throw new IllegalArgumentException("TLS fallback cannot point to a local proxy or private API listener");
            }
            fallbackHost = selected;
            fallbackSource = local ? null : selected;
        } catch (UnknownHostException | SocketException failure) {
            throw new IllegalArgumentException("Cannot validate the TLS fallback address", failure);
        }
    }

    private static String normalizeHostname(String name) {
        if (name == null) {
            return "";
        }
        String normalized = name.toLowerCase(Locale.ROOT);
        return normalized.endsWith(".") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    private static URI connectUri(String host, int port) {
        try {
            InetAddress address = InetAddress.getByName(host);
            String connectHost = address.isAnyLocalAddress()
                    ? (address instanceof Inet6Address ? "::1" : "127.0.0.1") : host;
            return new URI("http", null, connectHost, port, "/", null, null);
        } catch (UnknownHostException | URISyntaxException error) {
            throw new IllegalArgumentException("Cannot address the bound local API listener", error);
        }
    }

    /**
     * Whether the proxy holds, or is still expected to hold, {@code port}.
     *
     * <p>False once a bind has definitively failed. That is not fatal for the AWS-HTTPS port: it is
     * privileged, so binding it fails in unprivileged environments and HTTPS there is simply
     * unavailable. Anything that yields ports to the proxy has to consult this rather than
     * configuration alone, or a port the proxy never acquired ends up served by nobody.
     */
    public boolean reservesPort(int port) {
        return config.tls().enabled() && listenPorts().contains(port) && !failedPorts.contains(port);
    }

    /**
     * The set of ports the proxy listens on: always the public Floci {@link EmulatorConfig#port()},
     * plus {@code floci.tls.https-port} (443 by default) so AWS-style HTTPS callbacks reach
     * Floci. Deduplicated (a coinciding https-port yields a single listener); a non-positive
     * https-port disables the extra binding.
     */
    Set<Integer> listenPorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(config.port());
        int awsHttpsPort = config.tls().httpsPort();
        if (awsHttpsPort > 0) {
            ports.add(awsHttpsPort);
        }
        return ports;
    }

    /**
     * Builds the connect handler that peeks the first bytes to detect TLS and pipes the connection
     * to the matching backend. On the AWS-HTTPS port, while a load balancer listener is served behind it, it
     * buffers a whole ClientHello record first so the listener can claim the connection by its SNI server name.
     */
    private Handler<NetSocket> buildConnectHandler(int listenPort) {
        return frontSocket -> {
            frontSocket.pause();
            ProxyConnection connection = new ProxyConnection(frontSocket);
            connections.put(frontSocket, connection);
            if (stopped.get()) {
                connection.close();
                return;
            }
            frontSocket.closeHandler(ignored -> connection.closeBeforeConnecting());
            frontSocket.exceptionHandler(error -> {
                LOG.debugv("TLS proxy: front socket failed: {0}", error.getMessage());
                connection.close();
            });
            int port = frontSocket.localAddress().port();
            PublicApiProxySources.Ticket ticket = port == config.tls().httpsPort()
                    ? publicSources.ticket(frontSocket.remoteAddress().hostAddress()) : null;
            LoadBalancerProxySources.Ticket listener = port == config.tls().httpsPort()
                    ? loadBalancerSources.ticket(frontSocket.remoteAddress().hostAddress()) : null;
            if (ticket != null && listener != null) {
                warnRefused(frontSocket, port, "that source address is admitted both as the public AWS API bridge and "
                        + "as a load balancer proxy", null);
                frontSocket.close();
                return;
            } else if (listener != null) {
                readLoadBalancerProxy(frontSocket, listener);
            } else if (ticket != null) {
                readPublicProxy(frontSocket, ticket);
            } else if (serverNameRoute(listenPort) != null) {
                readServerNameFirst(frontSocket, listenPort);
            } else {
                readFirst(frontSocket, new PublicApiProxySources.Addresses(
                        frontSocket.remoteAddress(), frontSocket.localAddress()));
            }
            frontSocket.resume();
        };
    }

    /**
     * Logs why a connection is closed unserved: at warning once per port and reason in each window, and at debug in
     * between, since any client can make as many of these connections as it likes. A failure's message can hold what
     * the client sent, so it is logged on one line and cut to {@link #MAX_LOGGED_FAILURE} characters.
     */
    private void warnRefused(NetSocket socket, int port, String reason, RuntimeException failure) {
        String cause = "";
        if (failure != null) {
            String message = SigV4RequestValidator.sanitizeForLog(String.valueOf(failure.getMessage()));
            cause = ": " + (message.length() > MAX_LOGGED_FAILURE
                    ? message.substring(0, MAX_LOGGED_FAILURE) + "..." : message);
        }
        RepeatedWarnings.Decision decision = refusals.record(new Refusal(port, reason));
        if (decision.warn() && !shutdownBegun) {
            LOG.warnv("TLS proxy: closing a connection from {0} to port {1}: {2}{3}{4}", socket.remoteAddress(),
                    String.valueOf(port), reason, cause, decision.more());
        } else {
            LOG.debugv("TLS proxy: closing a connection from {0} to port {1}: {2}{3}", socket.remoteAddress(),
                    String.valueOf(port), reason, cause);
        }
    }

    private void readFirst(NetSocket socket, PublicApiProxySources.Addresses addresses) {
        socket.handler(buffer -> dispatch(socket, buffer, addresses));
    }

    private void readPublicProxy(NetSocket socket, PublicApiProxySources.Ticket ticket) {
        readProxy(socket, preface -> {
            PublicApiProxySources.Addresses addresses = publicSources.decode(ticket, preface);
            return buffer -> dispatchPublicPeer(socket, buffer, addresses);
        });
    }

    private void readLoadBalancerProxy(NetSocket socket, LoadBalancerProxySources.Ticket ticket) {
        readProxy(socket, preface -> {
            LoadBalancerProxySources.Route route = loadBalancerSources.decode(ticket, preface);
            return buffer -> {
                socket.handler(null);
                socket.pause();
                boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
                if (!loadBalancerSources.current(ticket) || !route.backend().current().getAsBoolean()
                        || (!route.backend().stream() && route.backend().tls() != tls)) {
                    socket.close();
                    return;
                }
                // Destination ownership selects the listener before TLS. SNI is left intact for
                // that listener's native certificate selection, including its default certificate.
                connectBackend(socket, buffer, route.backend().port(), route.addresses());
            };
        });
    }

    private void readProxy(NetSocket socket, Function<String, Handler<Buffer>> decoder) {
        StringBuilder header = new StringBuilder();
        long timer = vertx.setTimer(5000, ignored -> socket.close());
        onConnectionClose(socket, () -> vertx.cancelTimer(timer));
        socket.handler(buffer -> {
            try {
                for (int index = 0; index < buffer.length(); index++) {
                    int value = Byte.toUnsignedInt(buffer.getByte(index));
                    if (value > 127 || header.length() == 108) {
                        throw new IllegalArgumentException("Invalid public bridge preface");
                    }
                    header.append((char) value);
                    if (value == '\n') {
                        Handler<Buffer> dispatch = decoder.apply(header.toString());
                        vertx.cancelTimer(timer);
                        if (index + 1 < buffer.length()) {
                            dispatch.handle(buffer.getBuffer(index + 1, buffer.length()));
                        } else {
                            socket.handler(dispatch);
                        }
                        return;
                    }
                }
            } catch (IllegalArgumentException failure) {
                warnRefused(socket, socket.localAddress().port(), "rejected managed proxy preface", failure);
                socket.close();
            }
        });
    }

    private void dispatchPublicPeer(NetSocket socket, Buffer buffer, PublicApiProxySources.Addresses addresses) {
        if (publicAlbTransport(addresses)) {
            dispatch(socket, buffer, addresses);
            return;
        }
        socket.handler(null);
        socket.pause();
        boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
        if (tls && !fallbackNames.isEmpty()) {
            readClientHello(socket, buffer, socket.localAddress().port(), addresses, true);
        } else {
            connectBackend(socket, buffer, tls ? httpsBackendPort : httpBackendPort, addresses);
        }
    }

    private void dispatch(NetSocket socket, Buffer buffer, PublicApiProxySources.Addresses addresses) {
        dispatch(socket, buffer, addresses, true);
    }

    private void dispatch(NetSocket socket, Buffer buffer, PublicApiProxySources.Addresses addresses,
                          boolean allowSharedTlsRoute) {
        socket.handler(null);
        socket.pause();
        boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
        int port = socket.localAddress().port();
        if (allowSharedTlsRoute && publicAlbTransport(addresses)) {
            int destinationPort = addresses.destination().port();
            if (destinationPort == 80 && !tls) {
                connectBackend(socket, buffer, httpBackendPort, addresses);
            } else if (destinationPort == 443 && tls && sharedTlsRoutes.containsKey(port)) {
                readClientHello(socket, buffer, port, addresses, false);
            } else {
                socket.close();
            }
            return;
        }
        if (tls && allowSharedTlsRoute && sharedTlsRoutes.containsKey(port)) {
            readClientHello(socket, buffer, port, addresses, false);
        } else if (tls) {
            connectTlsBackend(socket, buffer, port, 0, addresses);
        } else {
            connectBackend(socket, buffer, httpBackendPort, addresses);
        }
    }

    private void readClientHello(NetSocket socket, Buffer first, int port,
                                 PublicApiProxySources.Addresses addresses, boolean publicApi) {
        TlsClientHello hello = new TlsClientHello();
        Buffer pending = Buffer.buffer();
        long timer = vertx.setTimer(5000, ignored -> socket.close());
        onConnectionClose(socket, () -> {
            vertx.cancelTimer(timer);
            hello.close();
        });
        Handler<Buffer> read = bytes -> {
            try {
                if (bytes.length() > 131072 - pending.length()) {
                    socket.close();
                    return;
                }
                pending.appendBuffer(bytes);
                if (!hello.append(bytes)) {
                    socket.resume();
                    return;
                }
                socket.pause();
                socket.handler(null);
                vertx.cancelTimer(timer);
                SharedTlsRoute route = sharedTlsRoutes.get(port);
                boolean shared = port == config.tls().httpsPort() && port != config.port()
                        && fallbackNames.contains(normalizeHostname(hello.hostname()));
                int selected = 0;
                if (publicApi) {
                    selected = shared ? 0 : httpsBackendPort;
                } else if (route != null && hello.hostname() != null) {
                    if (publicAlbTransport(addresses)) {
                        selected = route.publicAlb().applyAsInt(hello.hostname());
                    } else if (!shared) {
                        selected = route.backend().applyAsInt(hello.hostname());
                    }
                }
                hello.close();
                connectTlsBackend(socket, pending, port, selected, addresses);
            } catch (RuntimeException failure) {
                warnRefused(socket, port, "invalid or unavailable shared TLS route", failure);
                socket.close();
            }
        };
        socket.handler(read);
        read.handle(first);
    }

    private void connectTlsBackend(NetSocket socket, Buffer buffer, int port, int nativePort,
                                   PublicApiProxySources.Addresses addresses) {
        if (nativePort > 0) {
            connectBackend(socket, buffer, nativePort, addresses);
        } else if (publicAlbTransport(addresses)) {
            socket.close();
        } else if (fallbackHost != null && port == config.tls().httpsPort() && port != config.port()) {
            if (addresses.source().hostAddress().equals(fallbackSource)) {
                // The fallback sends names here that it expects a listener to serve. One that none serves would go
                // back to it, and come here again, until the two run out of connections.
                warnRefused(socket, port, "the TLS fallback sent a server name that no listener here serves", null);
                socket.close();
                return;
            }
            connectBackend(socket, buffer, fallbackHost, config.tls().awsHttpsFallbackPort(),
                    config.tls().awsHttpsFallbackProxyProtocol(), addresses);
        } else {
            connectBackend(socket, buffer, httpsBackendPort, addresses);
        }
    }

    private static boolean publicAlbTransport(PublicApiProxySources.Addresses addresses) {
        return EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS.equals(addresses.destination().hostAddress());
    }

    private void connectBackend(NetSocket frontSocket, Buffer buffer, int backendPort,
                                PublicApiProxySources.Addresses addresses) {
        connectBackend(frontSocket, buffer, "127.0.0.1", backendPort, true, addresses);
    }

    private void connectBackend(NetSocket frontSocket, Buffer buffer, String backendHost,
                                int backendPort, boolean proxyPreface, PublicApiProxySources.Addresses addresses) {
        ProxyConnection connection = connections.get(frontSocket);
        if (connection == null) {
            frontSocket.close();
            return;
        }
        connection.connect(buffer, backendHost, backendPort, proxyPreface, addresses, null);
    }

    private void onConnectionClose(NetSocket frontSocket, Runnable action) {
        ProxyConnection connection = connections.get(frontSocket);
        if (connection == null) {
            action.run();
        } else {
            connection.onClose(action);
        }
    }

    private void pipeToBackend(NetSocket frontSocket, Buffer buffer, String backendHost, int port,
                               ServerNameTarget target) {
        ProxyConnection connection = connections.get(frontSocket);
        if (connection == null) {
            frontSocket.close();
            return;
        }
        connection.connect(buffer, backendHost, port, target.proxyProtocol(),
                new PublicApiProxySources.Addresses(frontSocket.remoteAddress(), frontSocket.localAddress()), target);
    }

    /** Clients keep connecting while Floci's HTTP server, which closes next, no longer answers. */
    void onShutdownBegun(@Observes(notifyObserver = Reception.IF_EXISTS) ShutdownDelayInitiatedEvent event) {
        shutdownBegun = true;
    }

    /**
     * The route for a connection on {@code listenPort}: the routes that claim names there, asked in turn. Null when
     * none can claim it by name.
     */
    private ServerNameRoute serverNameRoute(int listenPort) {
        if (listenPort == config.port()) {
            return null;
        }
        List<ServerNameRoute> claiming = serverNameRoutings.stream()
                .filter(routing -> routing.claimsServerNames().test(listenPort))
                .map(ServerNameRouting::route)
                .toList();
        if (claiming.isEmpty()) {
            return null;
        }
        return new ServerNameRoute() {
            @Override
            public ServerNameTarget resolve(int port, String serverName, boolean allowAliases) {
                return resolve(port, serverName, allowAliases, null);
            }

            @Override
            public ServerNameTarget resolve(int port, String serverName, boolean allowAliases, String client) {
                for (ServerNameRoute route : claiming) {
                    ServerNameTarget target = route.resolve(port, serverName, allowAliases, client);
                    if (target != null) {
                        return target;
                    }
                }
                return null;
            }
        };
    }

    private ServerNameTarget serverNameTarget(int listenPort, ServerNameRoute route, Buffer buffer, String client) {
        return serverNameTarget(listenPort, route, route == null ? null : TlsClientHello.serverName(buffer), client);
    }

    private ServerNameTarget serverNameTarget(int listenPort, ServerNameRoute route, String serverName,
                                              String client) {
        if (route == null || serverName == null || endpointHosts.contains(serverName)) {
            return null;
        }
        boolean allowAliases = endpointSuffixes.stream().noneMatch(suffix -> DomainNames.isWithin(serverName, suffix));
        try {
            return route.resolve(listenPort, serverName, allowAliases, client);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "TLS proxy: routing server name {0} failed; Floci serves it", serverName);
            return null;
        }
    }

    /** Owns both sockets and their metadata, including a backend connect completing after close or stop. */
    private final class ProxyConnection {
        private final NetSocket frontSocket;
        private final List<Runnable> closeActions = new ArrayList<>();
        private NetSocket backSocket;
        private Runnable unregister;
        private boolean connecting;
        private boolean closed;
        private int pendingPipes = 2;

        private ProxyConnection(NetSocket frontSocket) {
            this.frontSocket = frontSocket;
        }

        private synchronized void onClose(Runnable action) {
            if (closed) {
                action.run();
            } else {
                closeActions.add(action);
            }
        }

        private synchronized void connect(Buffer buffer, String backendHost, int port, boolean proxyPreface,
                                           PublicApiProxySources.Addresses addresses, ServerNameTarget target) {
            if (closed || stopped.get()) {
                return;
            }
            connecting = true;
            client.connect(port, backendHost).onComplete(ar -> {
                if (ar.succeeded()) {
                    forward(ar.result(), buffer, port, proxyPreface, addresses, target);
                } else {
                    LOG.logv(shutdownBegun ? Logger.Level.DEBUG : Logger.Level.WARN,
                            "TLS proxy: failed to connect to backend {0}:{1}: {2}",
                            backendHost, String.valueOf(port), ar.cause().getMessage());
                    close();
                }
            });
        }

        // stop() can run off the socket's event loop. Serialize it with publication and the first write.
        private synchronized void forward(NetSocket backend, Buffer buffer, int port, boolean proxyPreface,
                                           PublicApiProxySources.Addresses addresses, ServerNameTarget target) {
            if (closed || stopped.get()) {
                backend.close();
                close();
                return;
            }
            backSocket = backend;
            Runnable removePeer = peerAddresses.register(backend.localAddress(), backend.remoteAddress(),
                    addresses.source());
            if (target == null) {
                unregister = removePeer;
            } else {
                BackendConnection key = new BackendConnection(port, backend.localAddress());
                Pin pin = new Pin(backend, new PinnedRoute(target.routeId(), TlsClientHello.serverName(buffer)));
                pins.put(key, pin);
                unregister = () -> {
                    removePeer.run();
                    pins.remove(key, pin);
                };
            }

            // Publish the peer and optional route before the backend can receive any bytes.
            Buffer initial = Buffer.buffer();
            if (proxyPreface) {
                SocketAddress source = addresses.source();
                SocketAddress destination = addresses.destination();
                String family = source.hostAddress().contains(":") ? "TCP6" : "TCP4";
                initial.appendString("PROXY " + family + " " + source.hostAddress() + " "
                        + destination.hostAddress() + " " + source.port() + " " + destination.port() + "\r\n");
            }
            backend.write(initial.appendBuffer(buffer)).onFailure(this::failed);
            if (closed) {
                return;
            }
            frontSocket.pipeTo(backend).onComplete(this::pipeFinished);
            if (closed) {
                return;
            }
            backend.pipeTo(frontSocket).onComplete(this::pipeFinished);
        }

        // Once a backend is chosen, what the client sent goes there, also when the client has closed meanwhile.
        private synchronized void closeBeforeConnecting() {
            if (!connecting) {
                close();
            }
        }

        // A socket can close while its read stream is paused with buffered bytes still to deliver.
        private synchronized void pipeFinished(AsyncResult<Void> result) {
            if (closed) {
                return;
            }
            if (result.failed()) {
                failed(result.cause());
            } else if (--pendingPipes == 0) {
                close();
            }
        }

        private void failed(Throwable error) {
            LOG.debugv("TLS proxy: forwarding failed: {0}", error.getMessage());
            close();
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            for (Runnable action : closeActions) {
                try {
                    action.run();
                } catch (RuntimeException failure) {
                    LOG.debugv(failure, "TLS proxy: connection cleanup failed");
                }
            }
            closeActions.clear();
            if (unregister != null) {
                unregister.run();
            }
            connections.remove(frontSocket, this);
            frontSocket.close();
            if (backSocket != null) {
                backSocket.close();
            }
        }
    }

    @PreDestroy
    void stop() {
        stopped.set(true);
        connections.values().forEach(ProxyConnection::close);
        localApiUri = null;
        sharedTlsRoutes.clear();
        for (NetServer server : proxyServers) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
        LOG.info("TLS proxy: stopped");
    }

    private void readServerNameFirst(NetSocket frontSocket, int listenPort) {
            // Pause incoming data until we've peeked at the first bytes
            frontSocket.pause();
            Buffer buffer = Buffer.buffer();
            ServerNameRoute route = serverNameRoute(listenPort);
            AtomicBoolean dispatched = new AtomicBoolean();
            AtomicLong helloDeadline = new AtomicLong(-1);
            Runnable cancelDeadline = () -> {
                long id = helloDeadline.get();
                if (id != -1) {
                    clientHelloDeadline.cancel(id);
                }
            };
            onConnectionClose(frontSocket, () -> {
                dispatched.set(true);
                cancelDeadline.run();
            });

            Runnable dispatch = () -> {
                if (!dispatched.compareAndSet(false, true)) {
                    return;
                }
                cancelDeadline.run();
                // Remove handler and keep socket paused to prevent data loss
                // while we establish the backend connection.
                frontSocket.handler(null);
                frontSocket.pause();
                boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
                ServerNameTarget target = tls ? serverNameTarget(listenPort, route, buffer,
                        frontSocket.remoteAddress() == null ? null : frontSocket.remoteAddress().hostAddress()) : null;
                if (target == ServerNameTarget.REFUSED) {
                    // The route claims the name for a client it does not serve.
                    frontSocket.close();
                    return;
                }
                int backendPort = target == null ? (tls ? httpsBackendPort : httpBackendPort) : target.port();
                if (target == null) {
                    // The SNI decision is final: a declined emulator name cannot be claimed by a legacy wildcard.
                    dispatch(frontSocket, buffer, new PublicApiProxySources.Addresses(
                            frontSocket.remoteAddress(), frontSocket.localAddress()), false);
                } else {
                    pipeToBackend(frontSocket, buffer, target.host(), backendPort, target);
                }
            };

            frontSocket.handler(chunk -> {
                buffer.appendBuffer(chunk);
                if (route != null && TlsClientHello.needsMore(buffer)) {
                    // One deadline from the first partial chunk, never extended: a client that
                    // stalls or trickles its ClientHello is served by Floci rather than held open.
                    if (helloDeadline.get() == -1) {
                        long id = clientHelloDeadline.arm(dispatch);
                        helloDeadline.set(id);
                        if (dispatched.get()) {
                            clientHelloDeadline.cancel(id);
                        }
                    }
                    return;
                }
                dispatch.run();
            });

    }
}
