package io.floci.aws.services.elbv2;

import io.floci.aws.config.AwsEndpointSpoofing;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LoadBalancerProxySources.Backend;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.config.TlsProxyServer.PinnedRoute;
import io.floci.aws.config.TlsProxyServer.ServerNameTarget;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.HalfClose;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RepeatedWarnings;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestTransport;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.UriPaths;
import io.floci.aws.core.common.WebSocketUpgrades;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.core.common.tls.ReloadingKeyManager;
import io.floci.aws.core.common.tls.SniKeyManager;
import io.floci.aws.services.ec2.CallerRelay;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager.CallerTarget;
import io.floci.aws.services.ec2.VpcResources;
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager.BackendProxy;
import io.floci.aws.services.elbv2.PathPatternRegexValues.Compiled;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.MutualAuthentication;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.route53.Route53Service;
import io.floci.core.lifecycle.Resettable;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.quarkus.vertx.http.runtime.ProxyConfig;
import io.quarkus.vertx.http.runtime.VertxHttpConfig;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.Http2Settings;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.StreamResetException;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.ConnectOptions;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.SSLSession;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.IntSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class ElbV2DataPlane implements Resettable, AccountPurgeable {

    private static final String EVERY_IPV4_ADDRESS = "0.0.0.0/0";
    private static final Logger LOG = Logger.getLogger(ElbV2DataPlane.class);
    private static final HostListenerAddresses.Listener LISTENER = new HostListenerAddresses.Listener(
            "ELBv2 listener port", "floci.services.elbv2.listener-bind-address",
            "FLOCI_SERVICES_ELBV2_LISTENER_BIND_ADDRESS");

    private static final List<String> HOP_BY_HOP_HEADERS = List.of(
            "connection", "keep-alive", "transfer-encoding", "upgrade", "te", "trailers", "proxy-authorization", "proxy-authenticate"
    );
    private static final String PRESERVE_HOST_HEADER_ATTRIBUTE = "routing.http.preserve_host_header.enabled";
    static final String LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE = "lambda.multi_value_headers.enabled";
    /*
     * ALB HTTP header quotas: 64 KB for the request header block, 16 KB for the request line and
     * 32 KB for the response header block. Vert.x defaults to 8 KB and 4 KB, so a browser carrying
     * several JWT cookies got 431 from the listener and an oversized target response failed to proxy.
     */
    static final int MAX_REQUEST_HEADER_SIZE = 64 * 1024;
    static final int MAX_REQUEST_LINE_LENGTH = 16 * 1024;
    static final int MAX_RESPONSE_HEADER_SIZE = 32 * 1024;
    private static final String IDLE_TIMEOUT_ATTRIBUTE = "idle_timeout.timeout_seconds";
    static final String TCP_IDLE_TIMEOUT_ATTRIBUTE = "tcp.idle_timeout.seconds";
    static final String HTTP2_ATTRIBUTE = "routing.http2.enabled";
    static final String RST_STREAM_FORWARDING_ATTRIBUTE = "routing.http2.rst_stream_error_forwarding.enabled";
    /** "You can send up to 128 requests in parallel using one HTTP/2 connection" (ALB guide, "Listeners"). */
    static final long MAX_HTTP2_REQUESTS = 128;
    /** The error code of RFC 9113 for a stream that ends because its sender can't go on. */
    private static final long HTTP2_INTERNAL_ERROR = 0x2;
    static final String DROP_INVALID_HEADERS_ATTRIBUTE = "routing.http.drop_invalid_header_fields.enabled";
    static final String TLS_VERSION_AND_CIPHER_ATTRIBUTE = "routing.http.x_amzn_tls_version_and_cipher_suite.enabled";
    /** IANA cipher suite names of the suites the listener can negotiate, with their OpenSSL names. */
    private static final Map<String, String> OPENSSL_CIPHERS = Map.ofEntries(
            Map.entry("TLS_AES_128_GCM_SHA256", "TLS_AES_128_GCM_SHA256"),
            Map.entry("TLS_AES_256_GCM_SHA384", "TLS_AES_256_GCM_SHA384"),
            Map.entry("TLS_CHACHA20_POLY1305_SHA256", "TLS_CHACHA20_POLY1305_SHA256"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "ECDHE-RSA-AES128-GCM-SHA256"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", "ECDHE-RSA-AES256-GCM-SHA384"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256", "ECDHE-ECDSA-AES128-GCM-SHA256"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384", "ECDHE-ECDSA-AES256-GCM-SHA384"),
            Map.entry("TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256", "ECDHE-RSA-CHACHA20-POLY1305"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256", "ECDHE-ECDSA-CHACHA20-POLY1305"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA", "ECDHE-RSA-AES128-SHA"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA", "ECDHE-RSA-AES256-SHA"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA", "ECDHE-ECDSA-AES128-SHA"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA", "ECDHE-ECDSA-AES256-SHA"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256", "ECDHE-RSA-AES128-SHA256"),
            Map.entry("TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384", "ECDHE-RSA-AES256-SHA384"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_128_CBC_SHA256", "ECDHE-ECDSA-AES128-SHA256"),
            Map.entry("TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA384", "ECDHE-ECDSA-AES256-SHA384"));
    private static final Pattern VALID_HEADER_NAME = Pattern.compile("[-A-Za-z0-9]+");
    private static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 60;
    private static final int MAX_LAMBDA_BODY_BYTES = 1024 * 1024;
    static final int TCP_IDLE_TIMEOUT_SECONDS = 350;
    static final int MIN_TCP_IDLE_TIMEOUT_SECONDS = 60;
    static final int MAX_TCP_IDLE_TIMEOUT_SECONDS = 6000;
    private static final long INITIAL_BIND_RETRY_MILLIS = 100;
    private static final long MAX_BIND_RETRY_MILLIS = 5000;
    private static final int DEDICATED_LOCK_STRIPES = 64;
    private static final int DEDICATED_BIND_ATTEMPTS = 8;
    private static final long DEDICATED_BIND_TIMEOUT_SECONDS = 10;
    private static final long PORT_OPEN_TIMEOUT_SECONDS = 10;

    @Inject
    Vertx vertx;

    @Inject
    ElbV2Service elbV2Service;

    @Inject
    ElbV2HealthChecker healthChecker;

    @Inject
    EmulatorConfig config;

    @Inject
    TlsProxyServer tlsProxyServer;

    @Inject
    LambdaService lambdaService;

    /** Whether a function's policy lets Elastic Load Balancing invoke it for a target group. */
    @Inject
    ServiceCallAuthorizer serviceCalls;

    @Inject
    Ec2Service ec2Service;

    /** Null in unit tests, which run without security-group enforcement. */
    @Inject
    Instance<SecurityGroupFirewallManager> securityGroupFirewall;

    @Inject
    Ec2InstancePorts instancePorts;

    @Inject
    CertificateReferenceResolver certificateResolver;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    ElbV2AccessLogs accessLogs;

    /** Signs users in for authenticate-cognito and authenticate-oidc actions; null in unit tests, which refuse them. */
    @Inject
    ElbV2Authentication authentication;

    /** What client certificates are checked against; null in unit tests, whose listeners then refuse every client. */
    @Inject
    ElbV2TrustStores trustStores;

    @Inject
    ElbV2VpcOriginRelay vpcOrigins;

    /** Where the shared listener ports listen; null in unit tests, which listen on loopback. */
    @Inject
    HostListenerAddresses listenerAddresses;

    /** The VPCs of the load balancers, for the admission of their listeners; null in unit tests. */
    @Inject
    VpcResources vpcResources;

    /** Tells the client of a connection it relays to the API; null in unit tests. */
    @Inject
    BridgeGatewayRelay bridgeGatewayRelay;

    /**
     * The servers on a port server's other addresses, by that server, each opened and closed with it: one port
     * listens on loopback and the Docker bridge, say, and every close of the port's server closes all of them.
     */
    private final Map<Object, List<Supplier<Future<Void>>>> addressSiblings =
            Collections.synchronizedMap(new IdentityHashMap<>());

    // Each client connection's conn_trace_id, kept for as long as the connection is.
    private final Map<HttpConnection, String> connTraceIds = Collections.synchronizedMap(new WeakHashMap<>());
    // Listener certificates parsed once each for access log entries, kept while a binding holds them.
    private final Map<CertificateMaterial, Optional<X509Certificate>> parsedCertificates =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<Integer, HttpServer> servers = new ConcurrentHashMap<>();
    private final Map<Integer, HttpServer> sharedTlsServers = new ConcurrentHashMap<>();
    private final Map<Integer, NetServer> tcpServers = new ConcurrentHashMap<>();
    private final Map<Integer, PortState> portStates = new ConcurrentHashMap<>();
    private final Map<String, OwnedListener> ownedListeners = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    /**
     * A listener's stream on a loopback port. {@code namedPort} is that port once a public network load balancer's
     * TLS stream listens on it, for the TLS proxy to send the names the listener serves to; 0 otherwise.
     */
    private record OwnedListener(int port, boolean secure, Runnable close, ReloadingKeyManager keyManager,
                                 AtomicInteger namedPort) {
        private OwnedListener(int port, boolean secure, Runnable close, ReloadingKeyManager keyManager) {
            this(port, secure, close, keyManager, new AtomicInteger());
        }
    }

    private final AtomicBoolean networkNamesRouted = new AtomicBoolean();
    /** Each listener's own socket, by listener ARN, while its load balancer has nodes in its VPC. */
    private final Map<String, DedicatedSocket> dedicatedSockets = new ConcurrentHashMap<>();
    /** Locks by listener, striped so they stay bounded: one listener's own socket starts once at a time. */
    private final Object[] dedicatedLocks = new Object[DEDICATED_LOCK_STRIPES];

    /**
     * A listener's own socket, which the relays of its load balancer's nodes forward to: it serves that listener
     * alone, so a request needs no Host header to find it and a TCP listener needs no port of its own on Floci's
     * address. It listens on a free port, which no client is told about.
     *
     * <p>With {@code readsPreface} each connection begins with a PROXY preface that names its client, which the socket
     * believes: only the relays that forward to its port are admitted, by the address they connect from and not the one
     * they name. Their client is served when it dialled the node's address in the VPC, which the preface tells too.
     */
    private static final class DedicatedSocket {
        private final int port;
        private final Object owner;
        private final boolean secure;
        private final boolean tcp;
        private final boolean readsPreface;
        /** Whether the socket's server offers HTTP/2 through ALPN, which a change to the load balancer's attribute ends. */
        private final boolean http2;
        private final Supplier<Future<Void>> close;
        /** The HTTPS socket's certificates, which a change to the listener's reloads; null otherwise. */
        private final ReloadingKeyManager keyManager;
        private volatile List<CertificateMaterial> certificates;

        private DedicatedSocket(int port, boolean secure, boolean tcp, boolean readsPreface, boolean http2,
                                Supplier<Future<Void>> close, ReloadingKeyManager keyManager,
                                List<CertificateMaterial> certificates, Object owner) {
            this.port = port;
            this.owner = owner;
            this.secure = secure;
            this.tcp = tcp;
            this.readsPreface = readsPreface;
            this.http2 = http2;
            this.close = close;
            this.keyManager = keyManager;
            this.certificates = certificates;
        }

        private void close() {
            close.get().onFailure(err -> LOG.warnv(err, "ELBv2 listener socket on port {0} failed to close",
                    String.valueOf(port)));
        }
    }

    private static final class PortState {
        private int depth;
        private int closing;
        private long generation;
        /** The {@link #generation} whose server listens; another while the port's server closes or starts. */
        private long openGeneration;
        private long bindRetryTimer = -1;
        private long bindRetryDelay = INITIAL_BIND_RETRY_MILLIS;
        private ReloadingKeyManager tlsKeyManager;
        /** Whether the port's server was made to offer HTTP/2 through ALPN, from the listeners it served then. */
        private boolean http2Offered;
        /** The server listens on loopback behind the TLS proxy, which holds the public port. */
        private volatile boolean behindProxy;
        /** Its loopback port once listening, which the proxy forwards claimed SNI names to; 0 otherwise. */
        private volatile int serverNamePort;
        private volatile RoutingView routing = new RoutingView(Map.of(), Map.of(), null);
        private HttpServer serverNameServer;
    }

    private <T> T onPort(int port, Function<PortState, T> operation) {
        while (true) {
            PortState state = portStates.computeIfAbsent(port, ignored -> new PortState());
            synchronized (state) {
                if (portStates.get(port) != state) {
                    continue;
                }
                state.depth++;
                try {
                    return operation.apply(state);
                } finally {
                    if (state.depth == 1) {
                        refreshRouting(port, state);
                    }
                    state.depth--;
                    retirePortState(port, state);
                    state.notifyAll();
                }
            }
        }
    }

    private <T> T onPorts(List<Integer> ports, int index, Supplier<T> operation) {
        if (index == ports.size()) {
            return operation.get();
        }
        return onPort(ports.get(index), state -> onPorts(ports, index + 1, operation));
    }

    private void onCurrentPort(int port, PortState state, Runnable operation) {
        synchronized (state) {
            if (stopping || portStates.get(port) != state) {
                return;
            }
            state.depth++;
            try {
                operation.run();
            } finally {
                if (state.depth == 1) {
                    refreshRouting(port, state);
                }
                state.depth--;
                retirePortState(port, state);
                state.notifyAll();
            }
        }
    }

    /**
     * Waits until the server of {@code port} listens, or failed to and is tried again later. Servers close and start
     * in the background, and a client may connect as soon as the listener's create is answered: before its server
     * listens the port refuses it, and the shared HTTPS port gives it to Floci's own endpoint.
     */
    void awaitPort(int port) {
        PortState state = portStates.get(port);
        if (state == null || Context.isOnEventLoopThread()) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PORT_OPEN_TIMEOUT_SECONDS);
        synchronized (state) {
            try {
                while (opening(port, state)) {
                    long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (left <= 0) {
                        LOG.warnv("ELBv2 listener port {0} is not open after {1} s", String.valueOf(port),
                                String.valueOf(PORT_OPEN_TIMEOUT_SECONDS));
                        return;
                    }
                    state.wait(left);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private boolean opening(int port, PortState state) {
        if (stopping || portStates.get(port) != state || state.bindRetryTimer != -1) {
            return false;
        }
        return state.closing > 0 ? listenersByHostAndPort.containsKey(port)
                : state.openGeneration != state.generation
                        && (servers.containsKey(port) || tcpServers.containsKey(port));
    }

    private void retirePortState(int port, PortState state) {
        if (state.depth == 0 && state.closing == 0 && !servers.containsKey(port) && !tcpServers.containsKey(port)
                && !listenersByHostAndPort.containsKey(port)) {
            cancelBindRetry(state);
            portStates.remove(port, state);
        }
    }

    private final AtomicBoolean releaseHandlerRegistered =
            new AtomicBoolean();
    private final Map<Integer, Map<String, String>> listenersByHostAndPort = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ListenerBinding> listenerBindings;
    private final Route53Service route53;
    private final ElbV2VpcNetworkManager vpcNetworks;
    private final ProxyConfig proxyConfig;
    private final Map<String, AtomicReference<List<CompiledRule>>> ruleChains = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> rrCounters = new ConcurrentHashMap<>();
    private final ElbV2LoadBalancerActivity activity = new ElbV2LoadBalancerActivity();
    private volatile boolean countActivity;
    private final Map<String, String> listenerRegions = new ConcurrentHashMap<>();
    private final ElbV2StickyCookie stickyCookie = new ElbV2StickyCookie();
    private final RepeatedWarnings<TargetConnectFailure> targetConnectFailures = new RepeatedWarnings<>();

    /** What one warning in each window of a failed target connection is for. */
    private record TargetConnectFailure(String listenerArn, String host, int port, String path) {
    }

    private final ProxyPeerAddresses peerAddresses;

    private HttpClient proxyClient;
    private HttpClient proxyH2Client;
    private NetClient tcpClient;

    @Inject
    public ElbV2DataPlane(Route53Service route53, ElbV2VpcNetworkManager vpcNetworks,
                          VertxHttpConfig httpConfig, ProxyPeerAddresses peerAddresses) {
        this(new ConcurrentHashMap<>(), route53, vpcNetworks, httpConfig.proxy(), peerAddresses);
    }

    public ElbV2DataPlane(ProxyPeerAddresses peerAddresses) {
        this(new ConcurrentHashMap<>(), null, null, null, peerAddresses);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, ProxyPeerAddresses peerAddresses) {
        this(listenerBindings, null, null, null, peerAddresses);
    }

    public ElbV2DataPlane() {
        this(new ConcurrentHashMap<>(), null, null);
    }

    public ElbV2DataPlane(Route53Service route53) {
        this(new ConcurrentHashMap<>(), route53);
    }

    public ElbV2DataPlane(Route53Service route53, ElbV2VpcNetworkManager vpcNetworks) {
        this(new ConcurrentHashMap<>(), route53, vpcNetworks);
    }

    public ElbV2DataPlane(Route53Service route53, ElbV2VpcNetworkManager vpcNetworks, VertxHttpConfig httpConfig) {
        this(new ConcurrentHashMap<>(), route53, vpcNetworks, httpConfig.proxy());
    }

    public ElbV2DataPlane(ElbV2VpcNetworkManager vpcNetworks) {
        this(new ConcurrentHashMap<>(), vpcNetworks);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings) {
        this(listenerBindings, null, null);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings,
                   ElbV2VpcNetworkManager vpcNetworks) {
        this(listenerBindings, null, vpcNetworks);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, Route53Service route53) {
        this(listenerBindings, route53, null);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, Route53Service route53,
                  ElbV2VpcNetworkManager vpcNetworks) {
        this(listenerBindings, route53, vpcNetworks, null);
    }

    private ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, Route53Service route53,
                          ElbV2VpcNetworkManager vpcNetworks, ProxyConfig proxyConfig) {
        this(listenerBindings, route53, vpcNetworks, proxyConfig, new ProxyPeerAddresses());
    }

    private ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, Route53Service route53,
                          ElbV2VpcNetworkManager vpcNetworks, ProxyConfig proxyConfig,
                          ProxyPeerAddresses peerAddresses) {
        this.peerAddresses = peerAddresses;
        this.listenerBindings = listenerBindings;
        this.route53 = route53;
        this.vpcNetworks = vpcNetworks;
        this.proxyConfig = proxyConfig;
        for (int i = 0; i < DEDICATED_LOCK_STRIPES; i++) {
            dedicatedLocks[i] = new Object();
        }
    }

    record ListenerBinding(int port, String host, String loadBalancerArn, String canonicalHostedZoneId,
                                   boolean secure, Set<String> certificateHosts, List<CertificateMaterial> certificates,
                                   boolean tcp, MutualAuthentication mutual) {
        boolean dedicatedOnly() {
            return secure && tcp;
        }
    }

    static void validateConfiguration(EmulatorConfig.ElbV2ServiceConfig config) {
        if (config.maxHealthCheckIntervalMillis() < 0) {
            throw new IllegalArgumentException(
                    "floci.services.elbv2.max-health-check-interval-millis must not be negative");
        }
        int keepAliveTimeoutSeconds = config.backendKeepAliveTimeoutSeconds();
        if (keepAliveTimeoutSeconds < 0) {
            throw new IllegalArgumentException(
                    "floci.services.elbv2.backend-keep-alive-timeout-seconds must be non-negative");
        }
    }

    @PostConstruct
    void init() {
        validateConfiguration(config.services().elbv2());
        int keepAliveTimeoutSeconds = config.services().elbv2().backendKeepAliveTimeoutSeconds();
        proxyClient = vertx.createHttpClient(new HttpClientOptions()
                .setTrustAll(true)
                .setVerifyHost(false)
                .setConnectTimeout(10_000)
                .setSslHandshakeTimeout(10)
                .setSslHandshakeTimeoutUnit(TimeUnit.SECONDS)
                .setKeepAlive(true)
                .setKeepAliveTimeout(keepAliveTimeoutSeconds)
                .setMaxHeaderSize(MAX_RESPONSE_HEADER_SIZE), new PoolOptions().setHttp1MaxSize(100));
        // A target group whose protocol version is HTTP2 or GRPC is spoken to in HTTP/2: over TLS by ALPN, in cleartext
        // by prior knowledge (no upgrade). The answers' headers have the 64 KB quota of the listeners' requests.
        proxyH2Client = vertx.createHttpClient(new HttpClientOptions()
                .setTrustAll(true)
                .setVerifyHost(false)
                .setConnectTimeout(10_000)
                .setSslHandshakeTimeout(10)
                .setSslHandshakeTimeoutUnit(TimeUnit.SECONDS)
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false)
                .setUseAlpn(true)
                .setAlpnVersions(List.of(HttpVersion.HTTP_2))
                .setInitialSettings(new Http2Settings().setMaxHeaderListSize(MAX_REQUEST_HEADER_SIZE)));
        tcpClient = vertx.createNetClient(new NetClientOptions().setConnectTimeout(5000)
                .setTcpKeepAlive(true));
    }

    @PreDestroy
    void shutdown() {
        stopping = true;
        for (String arn : Set.copyOf(ownedListeners.keySet())) {
            closeOwnedListener(arn);
        }
        for (Map.Entry<Integer, PortState> entry : portStates.entrySet()) {
            synchronized (entry.getValue()) {
                cancelBindRetry(entry.getValue());
                HttpServer serverNameServer = entry.getValue().serverNameServer;
                entry.getValue().serverNameServer = null;
                entry.getValue().serverNamePort = 0;
                if (serverNameServer != null) {
                    serverNameServer.close();
                }
                HttpServer server = servers.remove(entry.getKey());
                if (server != null) {
                    releaseSharedTlsServer(entry.getKey(), server);
                    closeWithSiblings(server);
                }
                NetServer tcpServer = tcpServers.remove(entry.getKey());
                if (tcpServer != null) {
                    closeWithSiblings(tcpServer);
                }
                entry.getValue().notifyAll();
            }
        }
        portStates.clear();
        servers.clear();
        tcpServers.clear();
        List.copyOf(dedicatedSockets.keySet()).forEach(this::closeDedicatedSocket);
        if (tcpClient != null) {
            tcpClient.close();
        }
        listenersByHostAndPort.clear();
        listenerBindings.clear();
        ruleChains.clear();
        rrCounters.clear();
        activity.drain();
        listenerRegions.clear();
        if (authentication != null) {
            authentication.clear();
        }
    }

    /**
     * A reset wipes the listeners whose own sockets these are, so they close; the next load balancer served in its
     * VPC starts its listeners' sockets again.
     */
    @Override
    public void clear() {
        List.copyOf(dedicatedSockets.keySet()).forEach(this::closeDedicatedSocket);
    }

    /** Stops serving the listeners of the account's load balancers, as deleting each one does. */
    @Override
    public void purgeAccount(String accountId) {
        Predicate<String> owned = arn -> accountId.equals(AwsArnUtils.accountOrDefault(arn, null));
        for (String arn : Stream.concat(listenerBindings.keySet().stream(), tlsListeners.keySet().stream())
                .filter(owned).distinct().toList()) {
            boolean removed;
            do {
                // Refused while another change of the listener gets in between.
                removed = removeListener(arn, null, () -> true);
            } while (!removed);
        }
        rrCounters.keySet().removeIf(owned);
        if (authentication != null) {
            authentication.removeListeners(owned);
        }
    }

    private boolean guardedNetworkFrontend(Listener listener, String region) {
        return vpcNetworks != null && vpcNetworks.frontendsEnabled() && ElbV2VpcNetworkManager.publicNetworkFrontend(
                elbV2Service.getLoadBalancer(region, listener.getLoadBalancerArn()));
    }

    boolean publishListener(Listener listener, String region, Integer previousPort,
                            BooleanSupplier requested, Supplier<List<Rule>> rules,
                            Function<Supplier<Boolean>, Boolean> admission) {
        boolean live = !config.services().elbv2().mock() && !stopping && listener.getPort() != null
                && (servesOnFlociAddress(listener.getProtocol())
                    || "TLS".equalsIgnoreCase(listener.getProtocol()) && listener.getDefaultCertificate() != null
                        && (elbV2Service.hasNetworkNodes(region, listener.getLoadBalancerArn())
                            || guardedNetworkFrontend(listener, region)));
        // A network load balancer's TLS listener that is not live on Floci's address (it has no addresses of its own
        // in the VPC) is published as a listener that is not live there, which also releases the port of the TCP
        // listener it replaces. Its frontends serve it once it has a default certificate.
        boolean tls = !live && isNetworkTlsListener(listener);
        // Certificate ownership and material resolution must precede every port gate.
        ListenerBinding prepared = live || tls && listener.getDefaultCertificate() != null
                && !config.services().elbv2().mock() && !stopping ? binding(listener, region) : null;
        String arn = listener.getListenerArn();
        // A listener Floci's address serves replaces any network TLS listener its ARN had on the frontends.
        BooleanSupplier publication = () -> requested.getAsBoolean() && dropNetworkTlsListener(arn);
        ListenerBinding expected = listenerBindings.get(arn);
        Integer runtimePort = expected == null ? previousPort : Integer.valueOf(expected.port());
        List<Integer> ports = Stream.of(previousPort, runtimePort, listener.getPort())
                .filter(Objects::nonNull).distinct().sorted().toList();
        boolean applied = admission.apply(() -> {
            // Recheck snapshots under the certificate guards, before taking any port gate.
            if (prepared != null) {
                for (CertificateMaterial material : prepared.certificates()) {
                    if (!material.equals(certificateResolver.publishedMaterial(arn, region, material.arn()))) {
                        return false;
                    }
                }
            }
            return onPorts(ports, 0, () -> {
                if (listenerBindings.get(arn) != expected) {
                    return false;
                }
                if (!live) {
                    if (!requested.getAsBoolean()) {
                        return false;
                    }
                    // The binding this listener replaces goes first: it forgets the frontend selection and closes
                    // the owned listener under this ARN, which a network TLS listener published here then takes.
                    if (expected != null) {
                        dropBinding(arn, expected);
                    }
                    return tls ? publishNetworkTlsListener(listener, region, prepared, rules)
                            : dropNetworkTlsListener(arn);
                }
                return installBinding(arn, expected, prepared, region,
                        () -> compileRules(rules.get()), publication, true);
            });
        });
        if (applied && live && !prepared.dedicatedOnly() && !stopping) {
            ensureReleaseHandlerRegistered();
            onPort(prepared.port(), state -> {
                if (!stopping && listenerBindings.containsKey(arn)) {
                    ensurePortServer(prepared.port());
                }
                return null;
            });
        }
        return applied;
    }

    boolean updateListener(Integer storedPort, BooleanSupplier publication) {
        return storedPort == null ? publication.getAsBoolean()
                : onPort(storedPort, state -> publication.getAsBoolean());
    }

    boolean removeListener(String arn, Integer storedPort, BooleanSupplier publication) {
        ListenerBinding expected = listenerBindings.get(arn);
        Integer runtimePort = expected == null ? storedPort : Integer.valueOf(expected.port());
        List<Integer> ports = Stream.of(storedPort, runtimePort).filter(Objects::nonNull).distinct().sorted().toList();
        return onPorts(ports, 0, () -> {
            if (listenerBindings.get(arn) != expected || !publication.getAsBoolean()) {
                return false;
            }
            dropNetworkTlsListener(arn);
            if (expected != null) {
                dropBinding(arn, expected);
            }
            return true;
        });
    }

    private void dropBinding(String arn, ListenerBinding expected) {
        forgetFrontendSelection(arn);
        closeOwnedListener(arn);
        ruleChains.remove(arn);
        listenerRegions.remove(arn);
        listenerBindings.remove(arn, expected);
        if (!expected.dedicatedOnly()) {
            removePortBinding(arn, expected);
        }
        closeDedicatedSocket(arn);
    }

    /**
     * Whether Floci's address serves a listener of {@code protocol}: HTTP and HTTPS through its HTTP servers, TCP
     * through its byte relay. A TLS, UDP, TCP_UDP, QUIC or GENEVE listener is registered but takes no port there,
     * so it neither conflicts with nor shares a port with another load balancer's listener. A listener without a
     * protocol is served as HTTP, as {@link #binding} reads it.
     */
    static boolean servesOnFlociAddress(String protocol) {
        return protocol == null || "HTTP".equalsIgnoreCase(protocol) || "HTTPS".equalsIgnoreCase(protocol)
                || "TCP".equalsIgnoreCase(protocol);
    }

    private boolean installBinding(String arn, ListenerBinding expected, ListenerBinding prepared,
                                   String region, Supplier<List<CompiledRule>> compiled,
                                   BooleanSupplier publication, boolean preserveRules) {
        if (stopping) {
            return publication.getAsBoolean();
        }
        if (listenerBindings.get(arn) != expected) {
            return false;
        }
        requireCompatiblePort(prepared, arn);
        boolean claimed = expected == null
                ? listenerBindings.putIfAbsent(arn, prepared) == null
                : listenerBindings.replace(arn, expected, prepared);
        if (!claimed) {
            return false;
        }
        try {
            if (!publication.getAsBoolean()) {
                restoreReservation(arn, expected, prepared);
                return false;
            }
        } catch (RuntimeException failure) {
            restoreReservation(arn, expected, prepared);
            throw failure;
        }
        if (expected != null && !expected.dedicatedOnly()) {
            removeHostBindings(arn, expected);
            if (prepared.dedicatedOnly() || expected.port() != prepared.port()) {
                removePortBinding(arn, expected);
            }
        }
        publishBinding(arn, prepared);
        if (preserveRules) {
            ruleChains.computeIfAbsent(arn, ignored -> new AtomicReference<>(compiled.get()));
        } else {
            ruleChains.put(arn, new AtomicReference<>(compiled.get()));
        }
        listenerRegions.put(arn, region);
        if (prepared.dedicatedOnly()) {
            if (vpcNetworks != null && vpcNetworks.frontendsEnabled()
                    && ElbV2VpcNetworkManager.publicNetworkFrontend(elbV2Service.getLoadBalancer(region, prepared.loadBalancerArn()))) {
                selectFrontend(arn, prepared);
                ensureOwnedListener(arn, prepared);
            } else {
                forgetFrontendSelection(arn);
                closeOwnedListener(arn);
            }
            return true;
        }
        selectFrontend(arn, prepared);
        if (prepared.tcp()) {
            closeOwnedListener(arn);
        }
        ensureOwnedListener(arn, prepared);
        if (conflictsWithServedListener(prepared.port(), prepared.tcp(), arn)) {
            LOG.warnv("ELBv2 listener {0} on port {1} is registered but serves no traffic on Floci''s address: a TCP "
                    + "listener needs a dedicated local port and another listener already serves it. It takes over "
                    + "the port once the serving listener is deleted or moved.", arn, String.valueOf(prepared.port()));
            return true;
        }
        Map<String, String> peers = listenersByHostAndPort.computeIfAbsent(
                prepared.port(), ignored -> new ConcurrentHashMap<>());
        warnOnSharedPort(prepared, peers);
        addHostBindings(arn, prepared);
        promoteParkedListeners(prepared.port());
        if (expected != null && !expected.dedicatedOnly() && expected.port() == prepared.port()
                && (expected.secure() != prepared.secure() || expected.tcp() != prepared.tcp())) {
            restartPortServer(prepared.port());
        } else {
            HttpServer server = servers.get(prepared.port());
            if (server == null) {
                ensurePortServer(prepared.port());
            } else if (prepared.tcp() && !isReservedByFloci(prepared.port())) {
                // Raw TCP can only be reached on the local port; the port's host-routed listeners stay served
                // by name through the shared endpoint.
                restartPortServer(prepared.port());
            } else if (prepared.secure()) {
                // The server's ALPN offer was made from the listeners it served when it started. A listener that joins
                // with HTTP/2 off ends the offer, and the server must not answer its clients in HTTP/2.
                PortState portState = portStates.get(prepared.port());
                boolean offered = offersHttp2(listenersByHostAndPort.getOrDefault(prepared.port(), Map.of())
                        .values().stream());
                if (portState == null || portState.http2Offered != offered) {
                    restartPortServer(prepared.port());
                } else {
                    refreshTlsOptions(prepared.port(), server);
                }
            }
        }
        return true;
    }

    private void restoreReservation(String arn, ListenerBinding expected, ListenerBinding prepared) {
        if (expected == null) {
            listenerBindings.remove(arn, prepared);
        } else {
            listenerBindings.replace(arn, prepared, expected);
        }
    }

    private void removePortBinding(String listenerArn, ListenerBinding binding) {
        Map<String, String> before = listenersByHostAndPort.get(binding.port());
        boolean served = before != null && listenerArn.equals(before.get(binding.host()));
        removeHostBindings(listenerArn, binding);
        Map<String, String> listenersByHost = listenersByHostAndPort.get(binding.port());
        if ((listenersByHost == null || listenersByHost.isEmpty()) && promoteParkedListeners(binding.port())) {
            restartPortServer(binding.port());
        } else if (listenersByHost == null || listenersByHost.isEmpty()) {
            closePortServerIfUnused(binding.port(), listenersByHost);
        } else if (binding.tcp()) {
            // A serving TCP listener owned the local port: a parked TCP listener takes it over, else the
            // port's host-routed listeners do. A parked one owned nothing, and Floci's own reserved port
            // never had a TCP server to give back.
            if (served) {
                promoteParkedListeners(binding.port());
                if (!isReservedByFloci(binding.port())) {
                    restartPortServer(binding.port());
                }
            }
        } else if (binding.secure()) {
            HttpServer server = servers.get(binding.port());
            if (server != null) {
                refreshTlsOptions(binding.port(), server);
            }
        }
    }

    public void recompileRules(String listenerArn, Supplier<List<Rule>> rules) {
        NetworkTlsListener tls = tlsListeners.get(listenerArn);
        if (tls != null) {
            tls.chain().set(compileRules(rules.get()));
            return;
        }
        while (!stopping) {
            ListenerBinding expected = listenerBindings.get(listenerArn);
            if (expected == null) {
                return;
            }
            boolean applied = onPort(expected.port(), state -> {
                if (listenerBindings.get(listenerArn) != expected) {
                    return false;
                }
                AtomicReference<List<CompiledRule>> ref = ruleChains.get(listenerArn);
                if (ref != null) {
                    ref.set(compileRules(rules.get()));
                }
                return true;
            });
            if (applied) {
                return;
            }
        }
    }

    /**
     * The port of the listener's own socket, which the relays of its load balancer's nodes forward to: started on a
     * free port on first use, and again on another when the listener changes between TCP, TLS, HTTP and HTTPS; a secure
     * socket serves the listener's current certificates. A port {@code taken} answers for, as one a relay Docker did
     * not remove still forwards to, is passed over. The socket closes when the listener goes.
     *
     * @return the port, or -1 while the listener has no binding, as in mock mode or once it is deleted
     * @throws IllegalStateException when no socket could be started
     */
    int dedicatedPort(String listenerArn, IntPredicate taken) {
        synchronized (dedicatedLocks[Math.floorMod(listenerArn.hashCode(), DEDICATED_LOCK_STRIPES)]) {
            ListenerBinding binding = listenerBindings.get(listenerArn);
            DedicatedSocket current = dedicatedSockets.get(listenerArn);
            if (binding == null || stopping) {
                closeDedicatedSocket(listenerArn);
                return -1;
            }
            if (current != null && current.secure == binding.secure() && current.tcp == binding.tcp()
                    && current.http2 == dedicatedOffersHttp2(listenerArn, binding)) {
                refreshDedicatedCertificates(current, binding);
                return current.port;
            }
            closeDedicatedSocket(listenerArn);
            DedicatedSocket started = startDedicatedSocket(listenerArn, binding, taken);
            dedicatedSockets.put(listenerArn, started);
            ListenerBinding now = listenerBindings.get(listenerArn);
            if (now == null || stopping) {
                // Removed while the socket started, before it was there for the removal to close.
                closeDedicatedSocket(listenerArn);
                return -1;
            }
            // Certificates published while it started reached the sockets there were then, not this one.
            refreshDedicatedCertificates(started, now);
            LOG.infov("ELBv2 listener {0} has its own socket on port {1}", listenerArn, String.valueOf(started.port));
            return started.port;
        }
    }

    /** Whether the listener's own socket on {@code port} expects each connection to begin with a PROXY preface. */
    boolean readsPreface(String listenerArn, int port) {
        DedicatedSocket socket = dedicatedSockets.get(listenerArn);
        return socket != null && socket.port == port && socket.readsPreface;
    }

    void closeDedicatedSocketsForLoadBalancer(String loadBalancerArn) {
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            if (loadBalancerArn.equals(entry.getValue().loadBalancerArn())) {
                closeDedicatedSocket(entry.getKey());
            }
        }
    }

    /**
     * Starts the TLS servers of a load balancer's listeners again. A server takes its ALPN offer from the attributes of
     * the load balancers it serves when it is made, so a changed routing.http2.enabled needs new servers: the one that
     * serves the listener in its VPC, and the one it shares on its port of Floci's address, which is awaited.
     */
    void restartSecureListeners(String loadBalancerArn) {
        List<Integer> restarted = new ArrayList<>();
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            String arn = entry.getKey();
            int port = entry.getValue().port();
            if (!loadBalancerArn.equals(entry.getValue().loadBalancerArn())) {
                continue;
            }
            onPort(port, state -> {
                ListenerBinding binding = listenerBindings.get(arn);
                if (stopping || binding == null || binding.port() != port || !binding.secure() || binding.tcp()) {
                    return null;
                }
                closeOwnedListener(arn);
                ensureOwnedListener(arn, binding);
                if (listenersByHostAndPort.getOrDefault(port, Map.of()).containsValue(arn)) {
                    restartPortServer(port);
                    restarted.add(port);
                }
                return null;
            });
        }
        restarted.forEach(this::awaitPort);
    }

    private boolean currentDedicatedSocket(String listenerArn, Object owner) {
        DedicatedSocket current = dedicatedSockets.get(listenerArn);
        return current != null && current.owner == owner;
    }

    private void closeDedicatedSocket(String listenerArn) {
        DedicatedSocket socket = dedicatedSockets.remove(listenerArn);
        if (socket != null) {
            socket.close();
        }
    }

    private DedicatedSocket startDedicatedSocket(String listenerArn, ListenerBinding binding, IntPredicate taken) {
        // A port passed over stays bound until a socket starts, so the next one is not given the same port again.
        List<DedicatedSocket> passedOver = new ArrayList<>();
        try {
            for (int attempt = 0; attempt < DEDICATED_BIND_ATTEMPTS; attempt++) {
                DedicatedSocket socket = listenDedicated(listenerArn, binding);
                if (!taken.test(socket.port)) {
                    return socket;
                }
                passedOver.add(socket);
            }
            throw new IllegalStateException("ELBv2 listener " + listenerArn + " found no free port for its socket");
        } finally {
            passedOver.forEach(DedicatedSocket::close);
        }
    }

    /**
     * The address the relays of load balancers served in their VPC connect to: the Docker bridge gateway natively on
     * Linux, Floci's own address on the relay's network in a container. Either is on the bridge side, admitted only
     * from Docker networks and this host, as the shared listener ports' bridge addresses are.
     */
    private String dedicatedListenerHost() {
        String host = elbV2Service == null ? null : elbV2Service.dedicatedListenerHost();
        String chosen = host == null || host.isBlank() ? "127.0.0.1" : host;
        if (listenerAddresses != null) {
            listenerAddresses.guardBridgeSide(chosen);
        }
        return chosen;
    }

    /**
     * Who connects to a listener's own socket on {@code port}: with {@code readsPreface} its load balancer's node
     * relays alone, and otherwise whoever reaches the load balancer in its VPC. Null in unit tests without VPCs.
     */
    private ConnectionAdmission dedicatedAdmission(String listenerArn, boolean readsPreface, IntSupplier port) {
        return readsPreface
                ? listenerAddresses.forContainers(container -> elbV2Service.isNodeRelay(container, port.getAsInt()))
                : loadBalancerAdmission(listenerArn, false);
    }

    /**
     * Whether {@code client} reached the node in its VPC, as the preface of the relay at {@code relay} tells it:
     * {@code dialled} is the address there of a node that forwards here. A client on the Docker network the relay
     * shares with Floci is refused, as it can send to that address through the relay's own on this network.
     */
    private boolean reachedNode(SocketAddress client, SocketAddress dialled, SocketAddress relay, int port) {
        if (elbV2Service.isNodeAddress(dialled.hostAddress(), port)
                && !listenerAddresses.onOneNetwork(client.hostAddress(), relay.hostAddress())) {
            return true;
        }
        LOG.debugv("Refused {0}, which dialled the relay {1} of a load balancer node at {2}, not in the node''s VPC",
                client, relay, dialled);
        return false;
    }

    private DedicatedSocket listenDedicated(String listenerArn, ListenerBinding binding) {
        Object owner = new Object();
        String host = dedicatedListenerHost();
        // Without anything to tell a relay from another peer, a preface would be anyone's to forge.
        boolean readsPreface = listenerAddresses != null && elbV2Service != null
                && elbV2Service.relaysNameClients(host);
        boolean secure = binding.secure();
        if (binding.tcp()) {
            NetServerOptions options = new NetServerOptions().setHost(host).setPort(0).setTcpKeepAlive(true)
                    .setUseProxyProtocol(readsPreface);
            ReloadingKeyManager keyManager = configureDedicatedTls(options, binding, listenerArn);
            NetServer server = vertx.createNetServer(options);
            Handler<NetSocket> handler = socket -> {
                socket.pause();
                HalfClose.allow(socket);
                socket.exceptionHandler(err -> socket.close());
                RoutedListener listener = routedListener(listenerArn, true, secure);
                if (listener == null || !currentDedicatedSocket(listenerArn, owner)
                        || (readsPreface && !reachedNode(socket.remoteAddress(), socket.localAddress(),
                                socket.remoteAddress(true), server.actualPort()))) {
                    socket.close();
                    return;
                }
                relayTcpConnection(socket, listener, binding);
            };
            ConnectionAdmission admission = dedicatedAdmission(listenerArn, readsPreface, server::actualPort);
            server.connectHandler(admission == null ? handler
                    : ConnectionAdmission.prefacedSockets(vertx, admission, handler));
            int port = awaitListening(server.listen().map(NetServer::actualPort), server::close);
            return new DedicatedSocket(port, secure, true, readsPreface, false, server::close, keyManager,
                    binding.certificates(), owner);
        }
        HttpServerOptions options = new HttpServerOptions()
                .setHost(host)
                .setPort(0)
                .setUseProxyProtocol(readsPreface)
                .setMaxHeaderSize(MAX_REQUEST_HEADER_SIZE)
                .setMaxInitialLineLength(MAX_REQUEST_LINE_LENGTH);
        ReloadingKeyManager keyManager = configureDedicatedTls(options, binding, listenerArn);
        if (secure) {
            offerHttp2(options, Stream.of(listenerArn));
        }
        refuseCleartextHttp2(options, secure);
        HttpServer server = vertx.createHttpServer(options);
        Handler<HttpServerRequest> handler = req -> {
            if (readsPreface && !reachedNode(req.remoteAddress(), req.localAddress(),
                    req.connection().remoteAddress(true), server.actualPort())) {
                req.connection().close();
                return;
            }
            if (refusedVersion(req, secure)) {
                return;
            }
            RoutedListener listener = routedListener(listenerArn, false, secure);
            if (listener == null || !currentDedicatedSocket(listenerArn, owner)) {
                req.response().setStatusCode(502).end("No listener");
                return;
            }
            routeNodeRequest(req, listener, readsPreface);
        };
        ConnectionAdmission admission = dedicatedAdmission(listenerArn, readsPreface, server::actualPort);
        server.requestHandler(admission == null ? handler
                : ConnectionAdmission.prefacedRequests(vertx, admission, handler));
        int port = awaitListening(server.listen().map(HttpServer::actualPort), server::close);
        return new DedicatedSocket(port, binding.secure(), false, readsPreface, options.isUseAlpn(), server::close,
                keyManager,
                binding.certificates(), owner);
    }

    private static int awaitListening(Future<Integer> listening, Supplier<Future<Void>> close) {
        try {
            return listening.toCompletionStage().toCompletableFuture()
                    .get(DEDICATED_BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close.get();
            throw new IllegalStateException("Interrupted while an ELBv2 listener socket started", e);
        } catch (ExecutionException | TimeoutException e) {
            close.get();
            throw new IllegalStateException("An ELBv2 listener socket did not start", e);
        }
    }

    /**
     * An Application Load Balancer serves HTTP/2 with HTTPS listeners only, so a plain listener takes neither an h2c
     * upgrade nor a cleartext HTTP/2 preface; its clients make their requests as HTTP/1.1.
     */
    private static void refuseCleartextHttp2(HttpServerOptions options, boolean secure) {
        if (!secure) {
            options.setHttp2ClearTextEnabled(false);
        }
    }

    private ReloadingKeyManager configureDedicatedTls(NetServerOptions options, ListenerBinding binding,
                                                      String listenerArn) {
        if (!binding.secure()) {
            return null;
        }
        ReloadingKeyManager keyManager = new ReloadingKeyManager(
                new SniKeyManager(vertx, SniKeyManager.keyStoreOf(binding.certificates())));
        options.setSsl(true).setKeyCertOptions(KeyCertOptions.wrap(keyManager));
        askForClientCertificates(options, listenerArn);
        return keyManager;
    }

    /** Has the TLS server of one listener ask its clients for a certificate while that listener wants one. */
    private void askForClientCertificates(NetServerOptions options, String listenerArn) {
        ElbV2ClientCertificates.configure(options, () -> {
            NetworkTlsListener tls = tlsListeners.get(listenerArn);
            ListenerBinding current = tls != null ? tls.binding() : listenerBindings.get(listenerArn);
            return current == null || current.mutual() == null ? ElbV2ClientCertificates.Request.NONE
                    : mutualTls().wanted(List.of(current.mutual()));
        });
    }

    private ElbV2MutualTls mutualTls() {
        return new ElbV2MutualTls(trustStores);
    }

    /** The listener as its own socket serves it: its current rules, region and certificates. */
    private RoutedListener routedListener(String listenerArn, boolean tcp, boolean secure) {
        ListenerBinding binding = listenerBindings.get(listenerArn);
        AtomicReference<List<CompiledRule>> chain = ruleChains.get(listenerArn);
        String region = listenerRegions.get(listenerArn);
        if (binding == null || chain == null || region == null
                || binding.tcp() != tcp || binding.secure() != secure) {
            return null;
        }
        return new RoutedListener(listenerArn, region, binding.canonicalHostedZoneId(), chain.get(),
                binding.certificateHosts(), !binding.secure() && !binding.tcp(), binding.mutual());
    }

    private void refreshDedicatedCertificates(DedicatedSocket socket, ListenerBinding binding) {
        if (socket.keyManager == null || !binding.secure() || binding.certificates().equals(socket.certificates)) {
            return;
        }
        try {
            socket.keyManager.reload(new SniKeyManager(vertx, SniKeyManager.keyStoreOf(binding.certificates())));
            socket.certificates = binding.certificates();
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "ELBv2 listener socket on port {0} keeps its previous certificates: {1}",
                    String.valueOf(socket.port), failure.getMessage());
        }
    }

    /**
     * Ports Floci reserves for itself, which a load balancer listener must not take.
     *
     * <p>The emulator's own port is always reserved. With TLS enabled the TLS proxy also binds
     * {@code floci.tls.https-port} (443 by default), because CDK's custom-resource
     * {@code cfn-response} callback hardcodes {@code https://} and ignores the port in the
     * ResponseURL, so it always lands on 443.
     *
     * <p>HTTPS ALBs share the proxy's socket through SNI routing to a loopback listener.
     * HTTP and TCP listeners must still yield, so they cannot replace the callback transport.
     */
    // Package-private for ElbV2ReservedPortTest.
    boolean isReservedByFloci(int port) {
        if (port == config.port()) {
            return true;
        }
        // Ask the proxy whether it actually holds the port rather than inferring it from config.
        // Binding the AWS-HTTPS port is privileged and its failure is non-fatal, so a port the
        // proxy never acquired must stay available to listeners instead of going unserved.
        return tlsProxyServer.reservesPort(port);
    }

    /** Bindings of the listeners that actually serve a port, excluding parked ones. */
    private Stream<ListenerBinding> servedBindings(int port) {
        Map<String, String> served = listenersByHostAndPort.getOrDefault(port, Map.of());
        return served.values().stream()
                .map(listenerBindings::get)
                .filter(binding -> binding != null && binding.port() == port);
    }

    /**
     * Only two TCP listeners conflict on a port. Every load balancer answers on Floci's one address, and raw
     * TCP carries no name to tell two of them apart, so one owns the local port. A listener selected by its
     * load balancer's name (Host or SNI) never conflicts with another load balancer's listener: as on AWS,
     * where each load balancer has its own addresses, one load balancer must not take another's port away.
     * Only listeners that serve the port count: a parked one must not keep a newcomer off it.
     */
    private boolean conflictsWithServedListener(int port, boolean tcp, String listenerArn) {
        Map<String, String> served = listenersByHostAndPort.getOrDefault(port, Map.of());
        for (String otherArn : served.values()) {
            ListenerBinding other = listenerBindings.get(otherArn);
            if (!otherArn.equals(listenerArn) && other != null && other.port() == port && other.tcp() && tcp) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lets parked listeners serve a port that no longer conflicts with them, in ARN order so the
     * outcome does not depend on map iteration. Returns whether any listener was promoted.
     */
    private boolean promoteParkedListeners(int port) {
        Set<String> served = Set.copyOf(listenersByHostAndPort.getOrDefault(port, Map.of()).values());
        List<String> parked = listenerBindings.entrySet().stream()
                .filter(entry -> !entry.getValue().dedicatedOnly() && entry.getValue().port() == port
                        && !served.contains(entry.getKey())
                        && ruleChains.containsKey(entry.getKey()) && listenerRegions.containsKey(entry.getKey()))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        boolean promoted = false;
        for (String parkedArn : parked) {
            ListenerBinding binding = listenerBindings.get(parkedArn);
            if (binding != null && !conflictsWithServedListener(port, binding.tcp(), parkedArn)) {
                addHostBindings(parkedArn, binding);
                ensureOwnedListener(parkedArn, binding);
                LOG.infov("ELBv2 listener {0} now serves port {1}", parkedArn, String.valueOf(port));
                promoted = true;
            }
        }
        return promoted;
    }

    /**
     * Binds any registered listener whose port the proxy has just released. Yielding a port whose
     * bind had not resolved yet is the safe default, but if that bind then fails nothing else
     * would ever retry the listener, leaving it registered with no data plane and the port free.
     */
    private void bindListenersWaitingOn(int port) {
        PortState state = portStates.get(port);
        if (state != null) {
            onCurrentPort(port, state, () -> {
                if (listenersByHostAndPort.containsKey(port)) {
                    if (sharedTlsServers.containsKey(port)) {
                        restartPortServer(port);
                    } else {
                        ensurePortServer(port);
                    }
                }
            });
        }
    }

    /**
     * Subscribes to the proxy's released ports, once, on the first listener to need it: the data
     * plane is only live once a listener exists, and this keeps the proxy out of the mock-mode
     * path entirely.
     *
     * <p>Placement is load-bearing on both sides. It runs after the listener is in
     * {@code listenersByHostAndPort}, so the replay of ports already given up finds it, and before
     * {@code servers.computeIfAbsent}, because {@code onPortReleased} replays synchronously: doing
     * this from inside the mapping function re-entered {@code computeIfAbsent} for the very key it
     * was still computing, which a {@link ConcurrentHashMap} rejects outright.
     */
    private void ensureReleaseHandlerRegistered() {
        if (releaseHandlerRegistered.compareAndSet(false, true)) {
            tlsProxyServer.onPortReleased(this::bindListenersWaitingOn);
            tlsProxyServer.routeServerNames(this::servesBehindProxy, this::serverNameTarget);
        }
    }

    private void ensurePortServer(int port) {
        PortState state = portStates.get(port);
        if (!stopping && state != null && state.closing == 0 && state.bindRetryTimer == -1
                && !servers.containsKey(port) && !tcpServers.containsKey(port)
                && listenersByHostAndPort.containsKey(port)) {
            startPortServer(port, state);
        }
    }

    /**
     * The loopback port and identity of the HTTPS listener behind the TLS proxy that claims {@code serverName}
     * on {@code port}, by the same selection as a Host header but without the sole-listener
     * fallback. Inside Floci's endpoint suffixes, only a load balancer's generated DNS name, or a
     * public Route 53 record of it that is no AWS endpoint's name, can claim the connection.
     */
    private ServerNameTarget serverNameTarget(int port, String serverName, boolean allowAliases) {
        PortState state = portStates.get(port);
        int backend = state == null ? 0 : state.serverNamePort;
        if (backend <= 0) {
            return null;
        }
        RoutedListener listener = claimingListener(state.routing, serverName, allowAliases);
        return listener == null ? null : new ServerNameTarget(backend, listener.arn());
    }

    private RoutedListener claimingListener(RoutingView routing, String serverName, boolean allowAliases) {
        if (allowAliases) {
            return resolveListener(routing, serverName, false);
        }
        String arn = routing.hosts().get(serverName);
        if (arn != null) {
            return routing.listeners().get(arn);
        }
        return AwsEndpointSpoofing.isHostedZoneName(serverName) ? resolveAlias(routing, publicAlias(serverName)) : null;
    }

    /**
     * Lets the TLS proxy send the names an internet-facing network load balancer's TLS listener serves to its stream.
     * On AWS any client reaches such a listener at the load balancer's public DNS name, not only one in its VPC. An
     * internal load balancer's names stay inside its VPC.
     */
    private void serveByName(String arn, String region, ListenerBinding binding, OwnedListener selected, int stream) {
        if (region == null || !binding.dedicatedOnly()) {
            return;
        }
        LoadBalancer balancer = elbV2Service.getLoadBalancerForListener(region, arn, binding.loadBalancerArn());
        if (balancer == null || !"internet-facing".equals(balancer.getScheme())) {
            return;
        }
        selected.namedPort().set(stream);
        if (networkNamesRouted.compareAndSet(false, true)) {
            tlsProxyServer.routeServerNames(port -> ownedListeners.values().stream()
                    .anyMatch(owned -> owned.port() == port && owned.namedPort().get() > 0), this::networkNameTarget);
        }
    }

    private ServerNameTarget networkNameTarget(int port, String serverName, boolean allowAliases) {
        RoutedListener listener = claimingListener(networkRouting(port), serverName, allowAliases);
        OwnedListener owned = listener == null ? null : ownedListeners.get(listener.arn());
        int stream = owned == null ? 0 : owned.namedPort().get();
        return stream == 0 ? null : new ServerNameTarget("127.0.0.1", stream, listener.arn(), true);
    }

    /** The TLS listeners on {@code port} that {@link #serveByName} has given a stream. */
    private RoutingView networkRouting(int port) {
        Map<String, String> hosts = new HashMap<>();
        Map<String, RoutedListener> listeners = new HashMap<>();
        ownedListeners.forEach((arn, owned) -> {
            NetworkTlsListener tls = tlsListeners.get(arn);
            RoutedListener listener = owned.port() != port || owned.namedPort().get() == 0 ? null
                    : tls == null ? routedListener(arn, true, true) : routed(arn, tls);
            ListenerBinding binding = tls == null ? listenerBindings.get(arn) : tls.binding();
            if (listener != null && binding != null) {
                hosts.put(binding.host(), arn);
                listeners.put(arn, listener);
            }
        });
        return new RoutingView(hosts, listeners, null);
    }

    /** Whether an HTTPS listener on {@code port} is listening on loopback behind the TLS proxy right now. */
    private boolean servesBehindProxy(int port) {
        PortState state = portStates.get(port);
        return state != null && state.serverNamePort > 0;
    }

    private void startPortServer(int port, PortState state) {
        boolean reserved = isReservedByFloci(port);
        boolean tcp = servedBindings(port).anyMatch(ListenerBinding::tcp);
        // A TCP listener cannot take Floci's own socket, but it must not keep another load balancer's HTTPS
        // listener from sharing it by SNI either.
        boolean sharedTls = reserved && port != config.port() && portIsSecure(port);
        if (reserved && !sharedTls) {
            // Returning null leaves `servers` untouched: computeIfAbsent skips a null mapping.
            // The emulator's own port cannot be handed over, so the two cases need different
            // advice: freeing floci.tls.https-port is only meaningful for the TLS proxy.
            String remedy = port == config.port()
                    ? "This is the emulator's own port, so it cannot be freed; give the listener a different port."
                    : "Only HTTPS listeners share it, by TLS server name; set floci.tls.https-port=0 "
                            + "(or disable TLS) to free it.";
            LOG.warnv("ELBv2 listener port {0} is reserved by Floci itself; the listener is "
                    + "registered but serves no traffic on Floci''s address. {1}", String.valueOf(port), remedy);
            return;
        }
        if (reserved && tcp) {
            LOG.warnv("ELBv2 TCP listener port {0} is reserved by Floci itself; the TCP listener is registered "
                    + "but serves no traffic. The listeners of other load balancers on the port are still served "
                    + "by name.", String.valueOf(port));
        }
        if (tcp && !reserved) {
            startTcpServer(port, state);
            return;
        }
        boolean secure = portIsSecure(port);
        List<String> hosts = sharedTls ? List.of("127.0.0.1") : listenerHosts();
        HttpServerOptions options = new HttpServerOptions()
                .setHost(hosts.getFirst())
                .setPort(sharedTls ? 0 : port)
                .setUseProxyProtocol(sharedTls)
                .setMaxHeaderSize(MAX_REQUEST_HEADER_SIZE)
                .setMaxInitialLineLength(MAX_REQUEST_LINE_LENGTH);
        if (secure) {
            state.tlsKeyManager = new ReloadingKeyManager(new SniKeyManager(vertx, tlsKeyCertOptions(port)));
            options.setSsl(true).setKeyCertOptions(KeyCertOptions.wrap(state.tlsKeyManager));
            offerHttp2(options, listenersByHostAndPort.getOrDefault(port, Map.of()).values().stream());
            state.http2Offered = options.isUseAlpn();
            ElbV2ClientCertificates.configure(options, () -> mutualTls().wanted(
                    servedBindings(port).map(ListenerBinding::mutual).filter(Objects::nonNull).toList()));
        }
        refuseCleartextHttp2(options, secure);
        HttpServer server = vertx.createHttpServer(options);
        long generation = ++state.generation;
        servers.put(port, server);
        if (sharedTls) {
            sharedTlsServers.put(port, server);
        }
        try {
            server.requestHandler(admitted(standaloneRequestHandler(port)));
            List<Sibling> siblings = createSiblings(server, hosts, host -> {
                HttpServer sibling = vertx.createHttpServer(new HttpServerOptions(options).setHost(host));
                sibling.requestHandler(admitted(standaloneRequestHandler(port)));
                return new Sibling(sibling::listen, sibling::close);
            });
            Future.join(listenAll(server.listen(), siblings))
                    .onSuccess(started -> {
                        if (sharedTls) {
                            startServerNameBackend(port, state, generation, server, options, secure);
                        } else {
                            httpPortStarted(port, state, generation, server, false, secure);
                        }
                    })
                    .onFailure(err -> onCurrentPort(port, state, () -> {
                        if (state.generation == generation && servers.remove(port, server)) {
                            scheduleBindRetry(port, state);
                            closeOwnedServer(port, state, server);
                        } else {
                            closeWithSiblings(server);
                        }
                        LOG.warnv("ELBv2 listener port failed to start on {0}: {1}",
                                String.valueOf(port), err.getMessage());
                    }));
        } catch (RuntimeException failure) {
            if (state.generation == generation && servers.remove(port, server)) {
                clearPortBindings(port);
                try {
                    closeOwnedServer(port, state, server);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    private Handler<HttpServerRequest> standaloneRequestHandler(int port) {
        Handler<HttpServerRequest> handler = request -> handleRequest(request, port);
        if (proxyConfig == null) {
            return handler;
        }
        return ElbV2ProxyHandler.create(proxyConfig, vertx, handler);
    }

    private static boolean supportsOwnedListener(ListenerBinding binding) {
        String resource = AwsArnUtils.parse(binding.loadBalancerArn()).resource();
        return resource.startsWith(ElbResourceType.APPLICATION_LOAD_BALANCER.prefix())
                || resource.startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix());
    }

    private void ensureOwnedListener(String arn, ListenerBinding binding) {
        if (stopping || vpcNetworks == null || !vpcNetworks.frontendsEnabled() || !supportsOwnedListener(binding)) {
            return;
        }
        if (binding.port() == ElbV2VpcNetworkManager.PROXY_PORT) {
            // The accepted listener continues on the existing shared server. Its whole ALB
            // uses that route while the helper's control socket occupies this port.
            closeOwnedListener(arn);
            return;
        }
        OwnedListener existing = ownedListeners.get(arn);
        if (existing != null && existing.port() == binding.port() && existing.secure() == binding.secure()) {
            if (existing.keyManager() != null) {
                existing.keyManager().reload(new SniKeyManager(vertx,
                        tlsKeyCertOptions(binding.port(), List.of(binding))));
            }
            return;
        }
        closeOwnedListener(arn);
        if (AwsArnUtils.parse(binding.loadBalancerArn()).resource().startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix())) {
            startOwnedNetworkStream(arn, binding);
            return;
        }
        HttpServerOptions options = new HttpServerOptions()
                .setHost("127.0.0.1").setPort(0).setUseProxyProtocol(true)
                .setMaxHeaderSize(MAX_REQUEST_HEADER_SIZE).setMaxInitialLineLength(MAX_REQUEST_LINE_LENGTH);
        ReloadingKeyManager keyManager = null;
        if (binding.secure()) {
            keyManager = new ReloadingKeyManager(new SniKeyManager(vertx,
                    tlsKeyCertOptions(binding.port(), List.of(binding))));
            options.setSsl(true).setKeyCertOptions(KeyCertOptions.wrap(keyManager));
            offerHttp2(options, Stream.of(arn));
            askForClientCertificates(options, arn);
        }
        refuseCleartextHttp2(options, binding.secure());
        HttpServer server = vertx.createHttpServer(options);
        OwnedListener selected = new OwnedListener(binding.port(), binding.secure(), server::close, keyManager);
        ownedListeners.put(arn, selected);
        // This path already carries the protected helper's kernel-observed client tuple.
        // Forwarded headers cannot select another listener or replace that socket identity.
        server.requestHandler(request -> handleOwnedRequest(request, arn, selected));
        server.listen().onSuccess(ignored -> frontendTask(() -> {
            vpcNetworks.publishFrontend(arn, binding.loadBalancerArn(), binding.port(), selected,
                    new Backend(server.actualPort(), binding.secure(),
                            () -> !stopping && ownedListeners.get(arn) == selected));
        }).whenComplete((completed, failure) -> {
            if (failure != null) {
                ownedListenerFailed(arn, selected, failure);
            }
        }))
                .onFailure(failure -> ownedListenerFailed(arn, selected, failure));
    }

    /**
     * A network load balancer's TLS listener: its certificates, region and compiled rules, kept apart from the
     * listeners that hold a port of Floci's own address. It never holds one, so it takes no part in port ownership.
     */
    private record NetworkTlsListener(ListenerBinding binding, String region,
                                      AtomicReference<List<CompiledRule>> chain) {}

    private static RoutedListener routed(String arn, NetworkTlsListener tls) {
        return new RoutedListener(arn, tls.region(), tls.binding().canonicalHostedZoneId(), tls.chain().get(),
                tls.binding().certificateHosts(), false, tls.binding().mutual());
    }

    /** The TLS listeners of network load balancers, by listener ARN, each served on its load balancer's frontends. */
    private final Map<String, NetworkTlsListener> tlsListeners = new ConcurrentHashMap<>();

    private static boolean isNetworkTlsListener(Listener listener) {
        return listener.getPort() != null && "TLS".equalsIgnoreCase(listener.getProtocol())
                && listener.getLoadBalancerArn() != null
                && AwsArnUtils.resourceIfArnFor(listener.getLoadBalancerArn(), "elasticloadbalancing")
                        .filter(resource -> resource.startsWith(ElbResourceType.NETWORK_LOAD_BALANCER.prefix()))
                        .isPresent();
    }

    /**
     * Serves a network load balancer's TLS listener on the load balancer's frontends, as a PrivateLink endpoint or a
     * client in the VPC reaches it: TLS ends at the listener with its certificates, and the decrypted stream goes to
     * the target as a TCP listener's does. None takes a port of Floci's own address; {@link #serveByName} has an
     * internet-facing one's names reach it there on the shared HTTPS port.
     */
    private boolean publishNetworkTlsListener(Listener listener, String region, ListenerBinding prepared,
                                              Supplier<List<Rule>> rules) {
        String arn = listener.getListenerArn();
        dropNetworkTlsListener(arn);
        if (prepared == null) {
            return true;
        }
        // Its key material is built before the listener is recorded, so a listener that cannot serve TLS leaves none.
        PemKeyCertOptions keyCert = tlsKeyCertOptions(prepared.port(), List.of(prepared));
        tlsListeners.put(arn, new NetworkTlsListener(prepared, region,
                new AtomicReference<>(compileRules(rules.get()))));
        if (vpcNetworks != null && vpcNetworks.frontendsEnabled()) {
            startOwnedNetworkTlsStream(arn, prepared, keyCert);
            selectFrontend(arn, prepared);
        }
        return true;
    }

    private boolean dropNetworkTlsListener(String arn) {
        if (tlsListeners.remove(arn) != null) {
            closeOwnedListener(arn);
        }
        return true;
    }

    private void startOwnedNetworkTlsStream(String arn, ListenerBinding binding, PemKeyCertOptions keyCert) {
        closeOwnedListener(arn);
        NetServerOptions options = new NetServerOptions().setHost("127.0.0.1").setPort(0)
                .setUseProxyProtocol(true).setTcpKeepAlive(true).setSsl(true).setKeyCertOptions(keyCert);
        askForClientCertificates(options, arn);
        NetServer server = vertx.createNetServer(options);
        OwnedListener selected = new OwnedListener(binding.port(), true, server::close, null);
        ownedListeners.put(arn, selected);
        server.connectHandler(socket -> {
            socket.pause();
            socket.exceptionHandler(err -> socket.close());
            NetworkTlsListener tls = tlsListeners.get(arn);
            if (tls == null || ownedListeners.get(arn) != selected) {
                socket.close();
                return;
            }
            RoutedListener listener = routed(arn, tls);
            RequestScopes.runAs(AwsArnUtils.parse(arn).accountId(), tls.region(),
                    () -> dispatchTcpConnection(socket, listener, binding));
        });
        server.listen().onSuccess(ready -> frontendTask(() -> {
            LOG.infov("ELBv2 NLB TLS listener {0} started on local port {1}: published as port {2} of {3}",
                    arn, String.valueOf(ready.actualPort()), String.valueOf(binding.port()), binding.loadBalancerArn());
            NetworkTlsListener tls = tlsListeners.get(arn);
            serveByName(arn, tls == null ? null : tls.region(), binding, selected, ready.actualPort());
            vpcNetworks.publishFrontend(arn, binding.loadBalancerArn(), binding.port(), selected,
                    new Backend(ready.actualPort(), true, () -> !stopping && ownedListeners.get(arn) == selected));
        })
                .whenComplete((done, failure) -> {
                    if (failure != null) {
                        ownedListenerFailed(arn, selected, failure);
                    }
                })).onFailure(failure -> ownedListenerFailed(arn, selected, failure));
    }

    private void startOwnedNetworkStream(String arn, ListenerBinding binding) {
        NetServerOptions options = new NetServerOptions().setHost("127.0.0.1").setPort(0)
                .setUseProxyProtocol(true).setTcpKeepAlive(true);
        ReloadingKeyManager keyManager = null;
        if (binding.secure()) {
            keyManager = new ReloadingKeyManager(new SniKeyManager(vertx,
                    tlsKeyCertOptions(binding.port(), List.of(binding))));
            options.setSsl(true).setKeyCertOptions(KeyCertOptions.wrap(keyManager));
            askForClientCertificates(options, arn);
        }
        NetServer server = vertx.createNetServer(options);
        OwnedListener selected = new OwnedListener(binding.port(), binding.secure(), server::close, keyManager);
        ownedListeners.put(arn, selected);
        server.connectHandler(socket -> {
            socket.pause();
            HalfClose.allow(socket);
            socket.exceptionHandler(err -> socket.close());
            // A load balancer has addresses of its own: its TCP listener serves them also while another one's holds
            // the port of Floci's address.
            RoutedListener listener = routedListener(arn, binding.tcp(), binding.secure());
            if (listener == null || ownedListeners.get(arn) != selected) {
                socket.close();
                return;
            }
            RequestScopes.runAs(AwsArnUtils.parse(arn).accountId(), listener.region(),
                    () -> dispatchTcpConnection(socket, listener, binding));
        });
        server.listen().onSuccess(ready -> frontendTask(() -> {
            serveByName(arn, listenerRegions.get(arn), binding, selected, ready.actualPort());
            vpcNetworks.publishFrontend(arn, binding.loadBalancerArn(), binding.port(), selected,
                    new Backend(ready.actualPort(), binding.secure(),
                            () -> !stopping && ownedListeners.get(arn) == selected, !binding.secure()));
        })
                .whenComplete((done, failure) -> {
                    if (failure != null) {
                        ownedListenerFailed(arn, selected, failure);
                    }
                })).onFailure(failure -> ownedListenerFailed(arn, selected, failure));
    }

    private void selectFrontend(String arn, ListenerBinding binding) {
        if (vpcNetworks != null && vpcNetworks.frontendsEnabled() && supportsOwnedListener(binding)
                && vpcNetworks.selectFrontend(arn, binding.loadBalancerArn(), binding.port())) {
            reconcileFrontends(binding.loadBalancerArn());
        }
    }

    private void forgetFrontendSelection(String arn) {
        if (vpcNetworks != null) {
            String balancer = vpcNetworks.forgetFrontend(arn);
            if (balancer != null) {
                reconcileFrontends(balancer);
            }
        }
    }

    private void reconcileFrontends(String balancer) {
        frontendTask(() -> vpcNetworks.reconcileFrontends(balancer)).whenComplete((completed, failure) -> {
            if (failure != null) {
                LOG.warnv(failure, "ELBv2 frontend selection failed for {0}", balancer);
            }
        });
    }

    /**
     * Resource owners supply their account and region; an expiring HTTP scope must not follow this work. A thread that
     * inherits nothing has the JVM's class loader, which cannot create a bean this work is the first to use.
     */
    static CompletableFuture<Void> frontendTask(Runnable operation) {
        return CompletableFuture.runAsync(() -> ApplicationLoaderThreads.runWith(ElbV2DataPlane.class, operation),
                command -> Thread.ofVirtual().name("floci-alb-frontend").inheritInheritableThreadLocals(false)
                        .start(command));
    }

    private void handleOwnedRequest(HttpServerRequest request, String arn, OwnedListener selected) {
        if (refusedVersion(request, selected.secure())) {
            return;
        }
        PortState state = portStates.get(selected.port());
        RoutedListener listener = state == null ? null : state.routing.listeners().get(arn);
        if (stopping || ownedListeners.get(arn) != selected || listener == null) {
            request.response().setStatusCode(502).end("Listener is unavailable");
            return;
        }
        handleListener(request, listener);
    }

    private void ownedListenerFailed(String arn, OwnedListener selected, Throwable failure) {
        LOG.warnv(failure, "ELBv2 owned frontend failed for listener {0}", arn);
        if (ownedListeners.remove(arn, selected)) {
            withdrawOwnedListener(arn, selected);
            if (!stopping) {
                vertx.setTimer(1000, ignored -> {
                    ListenerBinding current = listenerBindings.get(arn);
                    if (current != null && !stopping) {
                        onPort(current.port(), state -> {
                            if (listenerBindings.get(arn) == current) {
                                ensureOwnedListener(arn, current);
                            }
                            return null;
                        });
                        return;
                    }
                    // A network TLS listener has no binding on Floci's address: its stream restarts from its entry.
                    NetworkTlsListener tls = tlsListeners.get(arn);
                    if (tls != null && !stopping && vpcNetworks != null && vpcNetworks.frontendsEnabled()) {
                        onPort(tls.binding().port(), state -> {
                            if (tlsListeners.get(arn) == tls && !ownedListeners.containsKey(arn)) {
                                startOwnedNetworkTlsStream(arn, tls.binding(),
                                        tlsKeyCertOptions(tls.binding().port(), List.of(tls.binding())));
                            }
                            return null;
                        });
                    }
                });
            }
        } else {
            selected.close().run();
        }
    }

    private void closeOwnedListener(String arn) {
        OwnedListener selected = ownedListeners.remove(arn);
        if (selected != null) {
            withdrawOwnedListener(arn, selected);
        }
    }

    private void withdrawOwnedListener(String arn, OwnedListener selected) {
        selected.close().run();
        frontendTask(() -> vpcNetworks.withdrawFrontend(arn, selected)).whenComplete((completed, failure) -> {
            if (failure != null) {
                LOG.warnv(failure, "ELBv2 frontend retirement failed for listener {0}", arn);
            }
        });
    }

    /** Ordinary SNI streams carry a connection pin; protected helper streams carry a PROXY header. */
    private void startServerNameBackend(int port, PortState state, long generation, HttpServer primary,
                                       HttpServerOptions options, boolean secure) {
        synchronized (state) {
            if (stopping || portStates.get(port) != state || state.generation != generation
                    || servers.get(port) != primary) {
                primary.close();
                return;
            }
        }
        HttpServer server = vertx.createHttpServer(new HttpServerOptions(options).setUseProxyProtocol(false));
        synchronized (state) {
            if (stopping || portStates.get(port) != state || state.generation != generation
                    || servers.get(port) != primary) {
                server.close();
                return;
            }
            state.serverNameServer = server;
        }
        server.requestHandler(request -> handleRequest(request, port, true));
        server.listen().onSuccess(started -> {
            synchronized (state) {
                if (stopping || portStates.get(port) != state || state.generation != generation
                        || servers.get(port) != primary || state.serverNameServer != server) {
                    server.close();
                    return;
                }
                state.behindProxy = true;
                state.serverNamePort = started.actualPort();
                httpPortStarted(port, state, generation, primary, true, secure);
            }
        }).onFailure(failure -> {
            synchronized (state) {
                if (!stopping && portStates.get(port) == state && state.generation == generation
                        && servers.remove(port, primary)) {
                    scheduleBindRetry(port, state);
                    closeOwnedServer(port, state, primary);
                } else {
                    server.close();
                }
                LOG.warnv(failure, "ELBv2 SNI backend failed to start on port {0}", String.valueOf(port));
            }
        });
    }

    private void httpPortStarted(int port, PortState state, long generation,
                                 HttpServer server, boolean sharedTls, boolean secure) {
        synchronized (state) {
            if (stopping || portStates.get(port) != state
                    || state.generation != generation || servers.get(port) != server) {
                releaseSharedTlsServer(port, server);
                closeWithSiblings(server);
                return;
            }
            if (sharedTls && !tlsProxyServer.registerTlsRoute(port, server, host ->
                    !stopping && servers.get(port) == server
                            && resolveListener(state.routing, host, false) != null ? server.actualPort() : 0,
                    host -> !stopping && servers.get(port) == server
                            && publicAlbListener(state.routing, host) != null ? server.actualPort() : 0)) {
                restartPortServer(port);
                return;
            }
            portStarted(port, state, generation, secure ? "HTTPS" : "HTTP");
        }
    }

    private void startTcpServer(int port, PortState state) {
        List<String> hosts = listenerHosts();
        NetServerOptions options = new NetServerOptions().setHost(hosts.getFirst()).setPort(port).setTcpKeepAlive(true);
        NetServer server = vertx.createNetServer(options);
        long generation = ++state.generation;
        tcpServers.put(port, server);
        try {
            server.connectHandler(admittedSockets(socket -> handleTcpConnection(socket, state)));
            List<Sibling> siblings = createSiblings(server, hosts, host -> {
                NetServer sibling = vertx.createNetServer(new NetServerOptions(options).setHost(host));
                sibling.connectHandler(admittedSockets(socket -> handleTcpConnection(socket, state)));
                return new Sibling(sibling::listen, sibling::close);
            });
            Future.join(listenAll(server.listen(), siblings)).onSuccess(ignored -> portStarted(port, state, generation, "TCP"))
                    .onFailure(err -> onCurrentPort(port, state, () -> {
                        if (state.generation == generation && tcpServers.remove(port, server)) {
                            scheduleBindRetry(port, state);
                            closeOwnedServer(port, state, () -> closeWithSiblings(server));
                        } else {
                            closeWithSiblings(server);
                        }
                        LOG.warnv("ELBv2 TCP listener port failed to start on {0}: {1}",
                                String.valueOf(port), err.getMessage());
                    }));
        } catch (RuntimeException failure) {
            if (state.generation == generation && tcpServers.remove(port, server)) {
                clearPortBindings(port);
                try {
                    closeOwnedServer(port, state, () -> closeWithSiblings(server));
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    private void portStarted(int port, PortState state, long generation, String protocol) {
        onCurrentPort(port, state, () -> {
            if (state.generation == generation) {
                state.openGeneration = generation;
                state.bindRetryDelay = INITIAL_BIND_RETRY_MILLIS;
                LOG.infov("ELBv2 {0} listener port started on {1}", protocol, String.valueOf(port));
            }
        });
    }

    private void scheduleBindRetry(int port, PortState state) {
        if (state.bindRetryTimer != -1) {
            return;
        }
        long delay = state.bindRetryDelay;
        state.bindRetryDelay = Math.min(delay * 2, MAX_BIND_RETRY_MILLIS);
        state.bindRetryTimer = vertx.setTimer(delay, timer -> onCurrentPort(port, state, () -> {
            if (state.bindRetryTimer == timer) {
                state.bindRetryTimer = -1;
                ensurePortServer(port);
            }
        }));
    }

    private void cancelBindRetry(PortState state) {
        if (state.bindRetryTimer != -1) {
            long timer = state.bindRetryTimer;
            state.bindRetryTimer = -1;
            vertx.cancelTimer(timer);
        }
    }

    private void handleTcpConnection(NetSocket socket, PortState state) {
        socket.exceptionHandler(err -> socket.close());
        RoutedListener listener = state.routing.tcp();
        if (listener == null) {
            socket.close();
            return;
        }
        ListenerBinding binding = listenerBindings.get(listener.arn());
        admittedSockets(loadBalancerAdmission(listener.arn(), true), admitted -> {
            admitted.pause();
            HalfClose.allow(admitted);
            relayTcpConnection(admitted, listener, binding);
        }).handle(socket);
    }

    private static boolean supportsTlsTermination(TargetGroup group) {
        return ("TCP".equalsIgnoreCase(group.getProtocol()) || "TLS".equalsIgnoreCase(group.getProtocol()))
                && ("instance".equals(group.getTargetType()) || "ip".equals(group.getTargetType()));
    }

    /**
     * How a TLS listener reaches the targets of a TLS target group: over a TLS connection of its own, whose certificate
     * it does not check ("The load balancer does not validate these certificates", user guide of Network Load Balancers,
     * Target groups).
     */
    private static ClientSSLOptions targetTls() {
        return new ClientSSLOptions().setTrustAll(true).setHostnameVerificationAlgorithm("");
    }

    /** {@code target} after the header that says whose connection it gets, which stands before all else, also before TLS. */
    private static Future<NetSocket> introduced(NetSocket target, byte[] header, boolean encrypts) {
        target.write(Buffer.buffer(header));
        return encrypts ? target.upgradeToSsl(targetTls()).map(target).onFailure(failure -> target.close())
                : Future.succeededFuture(target);
    }

    /**
     * A silent close leaves the client with only an end of stream, so the cause is named here, at warning once per
     * listener, target and path in each window and at debug in between.
     */
    private void targetConnectFailed(String listenerArn, String host, int port, String path, Throwable failure) {
        RepeatedWarnings.Decision decision = targetConnectFailures.record(
                new TargetConnectFailure(listenerArn, host, port, path));
        if (!decision.warn()) {
            LOG.debugv("ELBv2 listener {0} could not connect to its target {1}:{2} ({3} path): {4}",
                    listenerArn, host, String.valueOf(port), path, failure.toString());
        } else {
            LOG.warnv("ELBv2 listener {0} could not connect to its target {1}:{2} ({3} path): {4}{5}",
                    listenerArn, host, String.valueOf(port), path, failure.toString(), decision.more());
        }
    }

    /** The start of each target's relay for callers' addresses that is under way, by the namespace it starts in. */
    private final Map<String, Future<Void>> callerRelayStarts = new ConcurrentHashMap<>();

    /**
     * A connection to the relay that opens another one to the target with its caller's address ({@link CallerRelay}). It
     * is started when nothing answers: for the first caller of a target, and after a restart of the target's namespace.
     */
    private Future<NetSocket> connectForCaller(CallerTarget target) {
        String host = target.namespace().transportAddress();
        return tcpClient.connect(CallerRelay.PORT, host).recover(refused -> startCallerRelay(target.namespace())
                .compose(started -> tcpClient.connect(CallerRelay.PORT, host)));
    }

    private Future<Void> startCallerRelay(SecurityGroupFirewallManager.Namespace namespace) {
        Future<Void> start = callerRelayStarts.computeIfAbsent(namespace.helperId(), helper -> vertx.executeBlocking(() -> {
            vpcNetworks.startCallerRelay(namespace);
            return null;
        }, false));
        return start.onComplete(done -> callerRelayStarts.remove(namespace.helperId(), start));
    }

    /** What the relay reads first, and then what the target does: {@code header}, unless that is null. */
    private static byte[] opening(SocketAddress caller, String host, int port, CallerTarget target, byte[] header) {
        byte[] line = CallerRelay.opening(caller.hostAddress(), caller.port(), host, port, target.admitsNode());
        return header == null ? line : Buffer.buffer(line).appendBytes(header).getBytes();
    }

    private void relayTcpConnection(NetSocket socket, RoutedListener listener, ListenerBinding binding) {
        RequestScopes.runAs(AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                () -> dispatchTcpConnection(socket, listener, binding));
    }

    /**
     * Relays one accepted connection of {@code listener} to a target. {@code binding} is the one the accepting socket
     * was started for, so every kind of listener that reaches here is dialled the same way: an ip target of a network
     * load balancer is reached through the load balancer's own namespace, never from Floci's process, which has no
     * route to a VPC address.
     */
    private void dispatchTcpConnection(NetSocket socket, RoutedListener listener, ListenerBinding binding) {
        if (!mutualTls().admits(listener.arn(), listener.mutual(), socket.isSsl() ? socket.sslSession() : null)) {
            socket.close();
            return;
        }
        if (listener.chain().stream().anyMatch(CompiledRule::checksRequests)) {
            socket.close();
            return;
        }
        Action action = listener.chain().stream().map(rule -> rule.action)
                .filter(candidate -> candidate != null && "forward".equals(candidate.getType()))
                .findFirst().orElse(null);
        String tgArn = action == null ? null : resolveTgArn(action);
        TargetGroup tg = tgArn == null ? null
                : asOwner(listener.arn(), () -> elbV2Service.getTargetGroup(listener.region(), tgArn));
        if (tg == null || "lambda".equals(tg.getTargetType())) {
            socket.close();
            return;
        }
        if (socket.isSsl() && !supportsTlsTermination(tg)) {
            LOG.debugv("ELBv2 TLS listener {0} cannot forward to target group {1} with protocol {2} and type {3}",
                    listener.arn(), tgArn, tg.getProtocol(), tg.getTargetType());
            socket.close();
            return;
        }
        List<TargetDescription> candidates = targetCandidates(tgArn, tg);
        if (candidates == null) {
            socket.close();
            return;
        }
        TargetDescription target = pickRoundRobin(tgArn, candidates);
        boolean nativeNode = binding != null && vpcNetworks != null && vpcNetworks.frontendsEnabled()
                && ElbV2VpcNetworkManager.nodesConnect(binding.loadBalancerArn(), tg);
        int targetPort = ElbV2HealthChecker.effectivePort(target, tg);
        Ec2InstancePorts.Endpoint endpoint = nativeNode
                ? ElbV2TargetResolver.fromNode(ec2Service, instancePorts, tg, target.getId(), targetPort)
                : ElbV2TargetResolver.resolve(ec2Service, instancePorts, securityGroupFirewall,
                        tg, target.getId(), targetPort, listener.arn(), elbV2Service.originSecurityGroups(listener.arn()));
        BackendProxy proxy;
        try {
            proxy = nativeNode ? vpcNetworks.healthProbeProxy(tg, binding.loadBalancerArn()) : BackendProxy.DIRECT;
        } catch (RuntimeException unavailable) {
            socket.close();
            return;
        }
        int port = endpoint.port();
        String host = endpoint.host();
        boolean encryptsAgain = socket.isSsl() && "TLS".equalsIgnoreCase(tg.getProtocol());
        byte[] header = ElbV2ProxyProtocol.enabled(tg)
                ? ElbV2ProxyProtocol.header(socket.remoteAddress(), socket.localAddress()) : null;
        SocketAddress caller = socket.remoteAddress();
        Optional<CallerTarget> kept = !nativeNode ? Optional.empty() : vpcNetworks.callerTarget(
                binding.loadBalancerArn(), tg, caller.hostAddress(), socket.localAddress().hostAddress(), host, port);
        if (kept.isPresent() && !kept.get().reachable()) {
            LOG.debugv("The security groups of load balancer {0} let it connect to no target at {1}:{2}",
                    binding.loadBalancerArn(), host, String.valueOf(port));
            socket.close();
            return;
        }
        NetClient upstreamClient = nativeNode ? vertx.createNetClient(new NetClientOptions()
                .setConnectTimeout(5000).setTcpKeepAlive(true).setProxyOptions(proxy.vertxProxy())) : tcpClient;
        // Only for the log: what a client sent before it left still goes to its target.
        AtomicBoolean disconnected = new AtomicBoolean();
        socket.closeHandler(ignored -> disconnected.set(true));
        Supplier<Future<NetSocket>> fromNode = () -> vertx.executeBlocking(
                        () -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .compose(address -> upstreamClient.connect(encryptsAgain && header == null
                        ? new ConnectOptions().setHost(address).setPort(port).setSsl(true).setSslOptions(targetTls())
                        : new ConnectOptions().setHost(address).setPort(port)))
                .compose(upstream -> header == null ? Future.succeededFuture(upstream)
                        : introduced(upstream, header, encryptsAgain));
        kept.map(protectedTarget -> connectForCaller(protectedTarget).transform(relay -> {
                    if (relay.succeeded()) {
                        // What fails from here on may be the answer of the target's security groups.
                        return introduced(relay.result(), opening(caller, host, port, protectedTarget, header),
                                encryptsAgain);
                    }
                    targetConnectFailed(listener.arn(), host, port, "caller's address", relay.cause());
                    // The target then sees the load balancer's address, which is better than no connection. Its groups
                    // would decide on that address, so they have to admit the caller here.
                    return protectedTarget.admitsCaller() ? fromNode.get()
                            : Future.<NetSocket>failedFuture("The target's security groups do not admit the caller");
                }))
                .orElseGet(fromNode)
                .onSuccess(upstream -> {
                    long idleTimeoutMillis = tcpIdleTimeoutMillis(listener.arn(), listener.region());
                    AtomicBoolean answered = new AtomicBoolean();
                    tunnel(socket, upstream, idleTimeoutMillis, ignored -> { }, ignored -> answered.set(true), byTarget -> {
                        // The relay cannot say that the target refused it. It just ends.
                        if (kept.isPresent() && byTarget && !answered.get()) {
                            targetConnectFailed(listener.arn(), host, port, "caller's address",
                                    new ConnectException("refused, or ended without an answer"));
                        }
                        if (nativeNode) {
                            upstreamClient.close();
                        }
                    });
                    socket.resume();
                })
                .onFailure(err -> {
                    if (disconnected.get()) {
                        LOG.debugv("ELBv2 listener {0}: the client left before its target connection to {1}:{2} was made",
                                listener.arn(), host, String.valueOf(port));
                    } else {
                        targetConnectFailed(listener.arn(), host, port, nativeNode ? "namespace proxy" : "direct", err);
                    }
                    if (nativeNode) {
                        upstreamClient.close();
                    }
                    socket.close();
                });
    }

    private void closePortServerIfUnused(int port, Map<String, String> listenersByHost) {
        if (listenersByHost != null && !listenersByHost.isEmpty()) {
            return;
        }
        if (listenersByHost != null) {
            listenersByHostAndPort.remove(port, listenersByHost);
        }
        PortState state = portStates.get(port);
        if (state != null) {
            cancelBindRetry(state);
        }
        restartPortServer(port);
    }

    private void clearPortBindings(int port) {
        listenersByHostAndPort.remove(port);
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            if (!entry.getValue().dedicatedOnly() && entry.getValue().port() == port) {
                // Retain the old binding claim until its metadata is gone. A publisher on
                // another port cannot install the same listener's new metadata in between.
                ruleChains.remove(entry.getKey());
                listenerRegions.remove(entry.getKey());
                listenerBindings.remove(entry.getKey(), entry.getValue());
                closeDedicatedSocket(entry.getKey());
            }
        }
    }

    /**
     * Warns when a second load balancer takes a port another one already serves. Real AWS gives
     * every load balancer its own address, so two listeners on port 80 are correct there and a
     * template that works in AWS is not wrong. Floci serves them all from one socket per port,
     * which leaves the collision invisible: nothing fails, and every request whose Host header
     * names neither load balancer answers 502 with perfectly healthy targets behind it.
     */
    private void warnOnSharedPort(ListenerBinding binding, Map<String, String> listenersOnPort) {
        for (String otherArn : listenersOnPort.values()) {
            ListenerBinding other = listenerBindings.get(otherArn);
            if (other == null || other.loadBalancerArn().equals(binding.loadBalancerArn())) {
                continue;
            }
            if (other.tcp() != binding.tcp()) {
                ListenerBinding tcp = other.tcp() ? other : binding;
                ListenerBinding named = other.tcp() ? binding : other;
                // No apostrophes: the message is a MessageFormat pattern, where one starts a quoted literal.
                LOG.infov("ELBv2 port {0} serves two load balancers: the TCP listener of {1} on the local port, "
                                + "and the listener of {2} by name ({3}) through the shared endpoint and, on the "
                                + "TLS proxy port, by SNI.", String.valueOf(binding.port()), tcp.loadBalancerArn(),
                        named.loadBalancerArn(), named.host());
                return;
            }
            LOG.warnv("ELBv2 port {0} now serves two load balancers, {1} and {2}. Floci runs them "
                            + "on one socket and dispatches by Host header, so a request must send {3} "
                            + "or {4}, or a hostname one of their rules declares in a host-header "
                            + "condition. Any other Host header answers 502.",
                    String.valueOf(binding.port()), other.loadBalancerArn(), binding.loadBalancerArn(),
                    other.host(), binding.host());
            return;
        }
    }

    private void publishBinding(String listenerArn, ListenerBinding binding) {
        listenerBindings.put(listenerArn, binding);
        if (!binding.secure()) {
            return;
        }
        Map<String, CertificateMaterial> current = new LinkedHashMap<>();
        for (CertificateMaterial certificate : binding.certificates()) {
            current.put(certificate.arn(), certificate);
        }
        listenerBindings.replaceAll((peerArn, peer) -> {
            if (peer.port() != binding.port() || !peer.secure()) {
                return peer;
            }
            List<CertificateMaterial> material = new ArrayList<>();
            Set<String> hosts = new LinkedHashSet<>();
            for (CertificateMaterial certificate : peer.certificates()) {
                CertificateMaterial replacement = current.getOrDefault(certificate.arn(), certificate);
                material.add(replacement);
                addCertificateHosts(hosts, replacement);
            }
            return new ListenerBinding(peer.port(), peer.host(), peer.loadBalancerArn(), peer.canonicalHostedZoneId(), true,
                    Set.copyOf(hosts), List.copyOf(material), peer.tcp(), peer.mutual());
        });
        dedicatedSockets.forEach((arn, socket) -> {
            ListenerBinding served = listenerBindings.get(arn);
            if (served != null) {
                refreshDedicatedCertificates(socket, served);
            }
        });
    }

    private ListenerBinding binding(Listener listener, String region) {
        LoadBalancer loadBalancer = elbV2Service.getLoadBalancerForListener(
                region, listener.getListenerArn(), listener.getLoadBalancerArn());
        String host = loadBalancer != null ? normalizeHost(loadBalancer.getDnsName()) : listener.getLoadBalancerArn();
        boolean tls = "TLS".equalsIgnoreCase(listener.getProtocol());
        boolean secure = tls || "HTTPS".equalsIgnoreCase(listener.getProtocol());
        Set<String> hosts = new LinkedHashSet<>();
        List<CertificateMaterial> certificates = new ArrayList<>();
        if (secure) {
            List<String> served = listener.servedCertificates();
            if (served.isEmpty()) {
                throw new IllegalStateException(listener.getProtocol() + " listener has no default certificate");
            }
            for (String certificateArn : served) {
                CertificateMaterial certificate = certificateResolver.publishedMaterial(
                        listener.getListenerArn(), region, certificateArn);
                try {
                    if (!Pem.isPair(Pem.parsePrivateKey(certificate.privateKey()),
                            Pem.parseCertificate(certificate.certificateBody()).getPublicKey())) {
                        throw new IllegalArgumentException("Certificate and private key do not match");
                    }
                } catch (Exception failure) {
                    throw new IllegalStateException("Certificate " + certificateArn + " has unusable TLS material", failure);
                }
                certificates.add(certificate);
                addCertificateHosts(hosts, certificate);
            }
        }
        return new ListenerBinding(listener.getPort(), host, listener.getLoadBalancerArn(),
                loadBalancer == null ? null : loadBalancer.getCanonicalHostedZoneId(),
                secure, Set.copyOf(hosts), List.copyOf(certificates), tls || "TCP".equalsIgnoreCase(listener.getProtocol()),
                listener.getMutualAuthentication());
    }

    public void requireCompatibleListenerProtocol(String listenerArn, int port, String protocol) {
        if (config.services().elbv2().mock() || !servesOnFlociAddress(protocol)) {
            return;
        }
        onPort(port, state -> {
            requireCompatiblePort(port, "HTTPS".equalsIgnoreCase(protocol), "TCP".equalsIgnoreCase(protocol), listenerArn);
            return null;
        });
    }

    private void requireCompatiblePort(ListenerBinding binding, String listenerArn) {
        requireCompatiblePort(binding.port(), binding.secure(), binding.tcp(), listenerArn);
    }

    private void requireCompatiblePort(int port, boolean secure, boolean tcp, String listenerArn) {
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            ListenerBinding existing = entry.getValue();
            if (!entry.getKey().equals(listenerArn) && existing.port() == port && existing.secure() != secure
                    && !existing.tcp() && !tcp) {
                throw new IncompatibleListenerProtocolException(port);
            }
        }
    }

    static final class IncompatibleListenerProtocolException extends IllegalStateException {
        IncompatibleListenerProtocolException(int port) {
            super("ELBv2 listeners sharing port " + port + " must use the same front-end protocol");
        }

        IncompatibleListenerProtocolException(String message) {
            super(message);
        }
    }

    private void addHostBindings(String listenerArn, ListenerBinding binding) {
        listenersByHostAndPort.computeIfAbsent(binding.port(), ignored -> new ConcurrentHashMap<>())
                .put(binding.host(), listenerArn);
    }

    private void removeHostBindings(String listenerArn, ListenerBinding binding) {
        Map<String, String> listenersByHost = listenersByHostAndPort.get(binding.port());
        if (listenersByHost != null) {
            listenersByHost.remove(binding.host(), listenerArn);
        }
    }

    private void refreshTlsOptions(int port, HttpServer server) {
        PortState state = portStates.get(port);
        if (state != null && servers.get(port) == server && state.tlsKeyManager != null) {
            try {
                state.tlsKeyManager.reload(new SniKeyManager(vertx, tlsKeyCertOptions(port)));
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "ELBv2 listener TLS certificates failed to refresh on {0}: {1}",
                        String.valueOf(port), failure.getMessage());
            }
        }
    }

    /** The addresses a shared listener port listens on, the first for its own server. */
    private List<String> listenerHosts() {
        if (listenerAddresses == null) {
            return List.of("127.0.0.1");
        }
        return listenerAddresses.resolve(config.services().elbv2().listenerBindAddress(), LISTENER);
    }

    /** {@code next}, for the requests the listener addresses admit: on the bridge side, from Docker networks only. */
    private Handler<HttpServerRequest> admitted(Handler<HttpServerRequest> next) {
        return admitted(listenerAddresses, next);
    }

    private Handler<HttpServerRequest> admitted(ConnectionAdmission admission, Handler<HttpServerRequest> next) {
        return admission == null ? next : ConnectionAdmission.requests(vertx, admission, next);
    }

    private Handler<NetSocket> admittedSockets(Handler<NetSocket> next) {
        return admittedSockets(listenerAddresses, next);
    }

    private Handler<NetSocket> admittedSockets(ConnectionAdmission admission, Handler<NetSocket> next) {
        return admission == null ? next : ConnectionAdmission.sockets(vertx, admission, next);
    }

    /**
     * Who reaches a listener's load balancer in its VPC: {@code internalOnly} for a listener on a port of Floci's
     * address, which any VPC reaches when the load balancer is internet-facing; otherwise for its own socket, which
     * only the load balancer's nodes in its VPC connect to. Null in unit tests, which run without VPCs.
     */
    private ConnectionAdmission loadBalancerAdmission(String listenerArn, boolean internalOnly) {
        return listenerAddresses == null ? null
                : listenerAddresses.forVpc(() -> loadBalancerVpc(listenerArn, internalOnly));
    }

    private VpcResource loadBalancerVpc(String listenerArn, boolean internalOnly) {
        ListenerBinding binding = listenerBindings.get(listenerArn);
        String region = listenerRegions.get(listenerArn);
        LoadBalancer balancer = binding == null || region == null ? null
                : elbV2Service.getLoadBalancerForListener(region, listenerArn, binding.loadBalancerArn());
        if (balancer == null) {
            return VpcResource.UNKNOWN;
        }
        if (internalOnly && "internet-facing".equals(balancer.getScheme())) {
            return null;
        }
        return vpcResources.in(AwsArnUtils.parse(listenerArn).accountId(), region, balancer.getVpcId(),
                balancer.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList());
    }

    /** {@code next}, for a request of a shared port whose client, as {@code peer} tells, reaches the load balancer. */
    private Handler<HttpServerRequest> admittedTo(RoutedListener listener,
                                                  Function<HttpServerRequest, SocketAddress> peer,
                                                  Handler<HttpServerRequest> next) {
        ConnectionAdmission admission = loadBalancerAdmission(listener.arn(), true);
        return admission == null ? next : ConnectionAdmission.requests(vertx, admission, peer, next);
    }

    /**
     * Who a request's connection comes from: the client of the TLS proxy and the bridge gateway relay in front of
     * this server, when one is. A forwarding header never changes it. Null, which is refused, when the relay tells
     * no client.
     */
    private SocketAddress transportPeer(HttpServerRequest request) {
        SocketAddress peer = acceptedPeer(request);
        return bridgeGatewayRelay == null ? peer : bridgeGatewayRelay.clientOf(peer);
    }

    /** {@link #transportPeer}, on a port the relay does not carry. */
    private SocketAddress acceptedPeer(HttpServerRequest request) {
        HttpConnection connection = request.connection();
        return peerAddresses.resolve(connection.remoteAddress(), connection.localAddress());
    }

    /**
     * {@link #transportPeer}, on a server only the TLS proxy connects to. Null, which is refused, once the proxy has
     * no record of the client: the connection's own peer is then the proxy, not a client on this host.
     */
    private SocketAddress proxiedPeer(HttpServerRequest request) {
        HttpConnection connection = request.connection();
        SocketAddress peer = peerAddresses.peerOf(connection.remoteAddress(), connection.localAddress());
        return peer == null || bridgeGatewayRelay == null ? peer : bridgeGatewayRelay.clientOf(peer);
    }

    /** {@code client}, or the container whose connection the bridge gateway relay made from there. */
    private SocketAddress behindRelay(SocketAddress client) {
        SocketAddress container = bridgeGatewayRelay == null ? null : bridgeGatewayRelay.clientOf(client);
        return container == null ? client : container;
    }

    /** The client of a request on Floci's own port: the one a trusted proxy's header names, else its connection's. */
    private SocketAddress edgeClient(HttpServerRequest request) {
        SocketAddress client = request.remoteAddress();
        return client != null && client.equals(request.connection().remoteAddress())
                ? behindRelay(acceptedPeer(request)) : client;
    }

    /** A server for one more address of a port, not yet listening, and how to start and close it. */
    private record Sibling(Supplier<Future<?>> listen, Supplier<Future<Void>> close) {
    }

    /**
     * Creates a server for each address after the first, which {@code primary} serves, recording each to close with
     * it as soon as it exists. None listens yet: a server that cannot be created leaves the ones before it never
     * opened, where one already listening would open after the failure and close again a moment later.
     */
    private List<Sibling> createSiblings(Object primary, List<String> hosts, Function<String, Sibling> create) {
        List<Sibling> siblings = new ArrayList<>();
        if (hosts.size() < 2) {
            return siblings;
        }
        List<Supplier<Future<Void>>> closers = new CopyOnWriteArrayList<>();
        addressSiblings.put(primary, closers);
        for (String host : hosts.subList(1, hosts.size())) {
            Sibling sibling = create.apply(host);
            closers.add(sibling.close());
            siblings.add(sibling);
        }
        return siblings;
    }

    /** Starts {@code siblings} after the primary's own bind, and returns every bind. */
    private static List<Future<?>> listenAll(Future<?> primaryBind, List<Sibling> siblings) {
        List<Future<?>> binds = new ArrayList<>();
        binds.add(primaryBind);
        for (Sibling sibling : siblings) {
            binds.add(sibling.listen().get());
        }
        return binds;
    }

    /** Closes {@code server} and the servers on its port's other addresses. */
    private Future<Void> closeWithSiblings(HttpServer server) {
        return Future.all(server.close(), closeSiblings(server)).mapEmpty();
    }

    private Future<Void> closeWithSiblings(NetServer server) {
        return Future.all(server.close(), closeSiblings(server)).mapEmpty();
    }

    private Future<Void> closeSiblings(Object primary) {
        List<Supplier<Future<Void>>> closers = addressSiblings.remove(primary);
        if (closers == null) {
            return Future.succeededFuture();
        }
        List<Future<Void>> closed = new ArrayList<>();
        for (Supplier<Future<Void>> closer : closers) {
            closed.add(closer.get());
        }
        return Future.all(closed).mapEmpty();
    }

    private void restartPortServer(int port) {
        PortState state = portStates.get(port);
        NetServer tcpServer = tcpServers.remove(port);
        if (tcpServer != null) {
            closeOwnedServer(port, state, () -> closeWithSiblings(tcpServer));
            return;
        }
        HttpServer server = servers.remove(port);
        if (server == null) {
            ensurePortServer(port);
            return;
        }
        closeOwnedServer(port, state, server);
    }

    private void closeOwnedServer(int port, PortState state, HttpServer server) {
        releaseSharedTlsServer(port, server);
        HttpServer serverNameServer = state.serverNameServer;
        state.serverNameServer = null;
        closeOwnedServer(port, state, () -> serverNameServer == null ? closeWithSiblings(server)
                : Future.all(closeWithSiblings(server), serverNameServer.close()).mapEmpty());
    }

    private void releaseSharedTlsServer(int port, HttpServer server) {
        if (sharedTlsServers.remove(port, server)) {
            tlsProxyServer.unregisterTlsRoute(port, server);
        }
    }

    private void closeOwnedServer(int port, PortState state, Supplier<Future<Void>> close) {
        long generation = ++state.generation;
        state.behindProxy = false;
        state.serverNamePort = 0;
        state.closing++;
        Future<Void> closed;
        try {
            closed = close.get();
        } catch (RuntimeException failure) {
            state.closing--;
            throw failure;
        }
        closed.onComplete(result -> onCurrentPort(port, state, () -> {
            if (result.failed()) {
                LOG.warnv(result.cause(), "ELBv2 server close failed on port {0}", String.valueOf(port));
            }
            state.closing--;
            if (state.generation == generation) {
                ensurePortServer(port);
            }
        }));
    }

    private PemKeyCertOptions tlsKeyCertOptions(int port) {
        return tlsKeyCertOptions(port, servedBindings(port).filter(ListenerBinding::secure).toList());
    }

    private PemKeyCertOptions tlsKeyCertOptions(int port, List<ListenerBinding> bindings) {
        Map<String, CertificateMaterial> certificates = new LinkedHashMap<>();
        for (ListenerBinding binding : bindings) {
            for (CertificateMaterial certificate : binding.certificates()) {
                certificates.putIfAbsent(certificate.arn(), certificate);
            }
        }
        if (certificates.isEmpty()) {
            throw new IllegalStateException("HTTPS listener port " + port + " has no certificate");
        }
        return SniKeyManager.keyStoreOf(certificates.values());
    }

    private boolean portIsSecure(int port) {
        // The port's host-routed listeners share one protocol (requireCompatiblePort); a TCP listener has none.
        return servedBindings(port)
                .filter(binding -> !binding.tcp())
                .findFirst()
                .map(ListenerBinding::secure)
                .orElse(false);
    }

    private static void addCertificateHosts(Set<String> hosts, CertificateMaterial certificate) {
        X509Certificate leaf = Pem.parseCertificate(certificate.certificateBody());
        try {
            Set<String> leafHosts = new LinkedHashSet<>();
            Collection<List<?>> names = leaf.getSubjectAlternativeNames();
            if (names != null) {
                for (List<?> name : names) {
                    if (Integer.valueOf(2).equals(name.get(0)) && name.get(1) instanceof String hostname) {
                        leafHosts.add(normalizeHost(hostname));
                    }
                }
            }
            if (leafHosts.isEmpty()) {
                for (Rdn name : new LdapName(leaf.getSubjectX500Principal().getName()).getRdns()) {
                    if ("CN".equalsIgnoreCase(name.getType())) {
                        leafHosts.add(normalizeHost(name.getValue().toString()));
                    }
                }
            }
            hosts.addAll(leafHosts);
        } catch (CertificateException | InvalidNameException failure) {
            throw new IllegalStateException("Unable to read certificate hostnames", failure);
        }
    }

    private record RoutedListener(String arn, String region, String canonicalHostedZoneId,
                                  List<CompiledRule> chain, Set<String> certificateHosts, boolean http,
                                  MutualAuthentication mutual) {}

    /**
     * A port's listeners: every served load balancer's host, the listeners selected by their load balancer's name
     * (Host or SNI), and the TCP listener that owns the local port, if any. A TCP listener's host maps to no
     * host-routed listener, so it is never selected by name and never answers a request meant for another load
     * balancer's listener on the same port.
     */
    private record RoutingView(Map<String, String> hosts, Map<String, RoutedListener> listeners, RoutedListener tcp) {}

    /** Publishes membership, region and compiled chain together after a coordinated write. */
    private void refreshRouting(int port, PortState state) {
        Map<String, String> served = listenersByHostAndPort.getOrDefault(port, Map.of());
        Map<String, String> hosts = new HashMap<>();
        Map<String, RoutedListener> routes = new HashMap<>();
        RoutedListener tcp = null;
        for (Map.Entry<String, String> entry : served.entrySet()) {
            String arn = entry.getValue();
            ListenerBinding binding = listenerBindings.get(arn);
            AtomicReference<List<CompiledRule>> chain = ruleChains.get(arn);
            String region = listenerRegions.get(arn);
            boolean complete = binding != null && binding.port() == port && chain != null && region != null;
            RoutedListener route = complete ? new RoutedListener(arn, region, binding.canonicalHostedZoneId(),
                    chain.get(), binding.certificateHosts(), !binding.secure() && !binding.tcp(),
                    binding.mutual()) : null;
            // A TCP listener keeps its host entry, so a request naming its load balancer is known and passed on
            // unanswered, but it is never a host-routed listener.
            hosts.put(entry.getKey(), arn);
            if (binding != null && binding.tcp()) {
                tcp = route == null ? tcp : route;
            } else if (route != null) {
                routes.put(arn, route);
            }
        }
        state.routing = new RoutingView(Map.copyOf(hosts), Map.copyOf(routes), tcp);
    }

    private void handleRequest(HttpServerRequest req, int port) {
        handleRequest(req, port, false);
    }

    /**
     * A plain listener serves HTTP/1.0 and HTTP/1.1. Any other request line, such as the HTTP/2 connection preface, is
     * answered with 505 and closed: it is neither forwarded to a target nor matched against rules. A TLS listener
     * serves HTTP/2 through ALPN, so its requests are not refused here.
     */
    private static boolean refusedVersion(HttpServerRequest request, boolean secure) {
        if (secure || request.version() == HttpVersion.HTTP_1_0 || request.version() == HttpVersion.HTTP_1_1) {
            return false;
        }
        request.response().setStatusCode(505).putHeader("Connection", "close").end()
                .onComplete(ignored -> request.connection().close());
        return true;
    }

    private void handleRequest(HttpServerRequest req, int port, boolean behindProxy) {
        if (refusedVersion(req, portIsSecure(port))) {
            return;
        }
        PortState state = portStates.get(port);
        RoutingView routing = state == null ? null : state.routing;
        RoutedListener listener = null;
        String serverName = null;
        SocketAddress client = req.remoteAddress();
        if (routing != null) {
            if (behindProxy) {
                PinnedRoute pin = tlsProxyServer.pinnedRoute(req.localAddress().port(), req.remoteAddress());
                if (pin != null) {
                    listener = routing.listeners().get(pin.routeId());
                    serverName = pin.serverName();
                    client = peerAddresses.resolve(req.remoteAddress(), req.localAddress());
                }
            } else {
                boolean publicAlb = EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS
                        .equals(req.localAddress().hostAddress());
                listener = publicAlb ? publicAlbListener(routing, RequestHost.of(req)) : resolveListener(routing, RequestHost.of(req));
            }
        }
        if (listener == null) {
            req.response().setStatusCode(502).end("No listener for host");
            return;
        }
        if (behindProxy && req.version() == HttpVersion.HTTP_2 && misdirected(routing, req, listener, serverName)) {
            // A browser reuses one HTTP/2 connection for every host that shares its address and certificate, so a
            // request can name another load balancer of the port than the one the connection's server name selected.
            req.response().setStatusCode(421).end("Misdirected Request");
            return;
        }
        RoutedListener chosen = listener;
        boolean relayed = bridgeGatewayRelay != null && bridgeGatewayRelay.relaysTo(port);
        SocketAddress from = relayed ? behindRelay(client) : client;
        Function<HttpServerRequest, SocketAddress> peer = behindProxy ? this::proxiedPeer
                : relayed ? this::transportPeer : this::acceptedPeer;
        admittedTo(chosen, peer, admitted -> {
            if (behindProxy && proxyConfig != null) {
                // Check forwarding headers against the peer accepted by the TLS proxy, while
                // retaining the listener selected by SNI for this connection.
                Handler<HttpServerRequest> handler = ElbV2ProxyHandler.create(proxyConfig, vertx,
                        forwarded -> handleListener(forwarded, forwarded.remoteAddress(), chosen));
                handler.handle(ElbV2ProxyHandler.withClientAddress(admitted, from));
                return;
            }
            handleListener(admitted, from, chosen);
        }).handle(req);
    }

    /**
     * True when an HTTP/2 request on a shared TLS port names a listener other than the connection's, as the proxy
     * resolves names (aliases and certificate names included), and either names that load balancer by its own DNS
     * name, or the connection's server name is not a load balancer's own DNS name. A client that opened the connection
     * for one load balancer's own name and then sent another load balancer's alias is served by the connection's
     * listener, as on AWS, where the client addressed that balancer itself. Floci's rule: on AWS two load balancers
     * never share an address.
     */
    private boolean misdirected(RoutingView routing, HttpServerRequest req, RoutedListener connection,
                                String serverName) {
        String authority = normalizeHost(RequestHost.of(req));
        RoutedListener named = resolveListener(routing, authority, false);
        if (named == null || named.arn().equals(connection.arn())) {
            return false;
        }
        return routing.hosts().containsKey(authority)
                || serverName == null || !routing.hosts().containsKey(normalizeHost(serverName));
    }

    private void handleListener(HttpServerRequest req, RoutedListener listener) {
        handleListener(req, req.remoteAddress(), listener);
    }

    private void handleListener(HttpServerRequest req, SocketAddress client, RoutedListener listener) {
        RequestScopes.runAs(AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                () -> dispatchListener(req, client, client, listener));
    }

    /** A request through a load balancer node's relay, which hides the client unless {@code namesClient}. */
    private void routeNodeRequest(HttpServerRequest req, RoutedListener listener, boolean namesClient) {
        SocketAddress client = req.remoteAddress();
        RequestScopes.runAs(AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                () -> dispatchListener(req, client, namesClient ? client : null, listener));
    }

    /**
     * {@code source} is the client {@code source-ip} conditions are checked against, null for one a node's relay hides
     * ({@link ElbV2LoadBalancerAddresses#relaysNameClients}), which is on IPv4, as the relay listens on that alone.
     */
    private void dispatchListener(HttpServerRequest req, SocketAddress client, SocketAddress source,
                                  RoutedListener listener) {
        if (ElbV2MutualTls.asks(listener.mutual())) {
            SSLSession tls = req.connection().sslSession();
            if (!mutualTls().admits(listener.arn(), listener.mutual(), tls)) {
                req.connection().close();
                return;
            }
            ElbV2MutualTls.describe(req.headers(), listener.mutual(), tls);
        }
        if (Boolean.parseBoolean(
                loadBalancerAttribute(listener.arn(), listener.region(), TLS_VERSION_AND_CIPHER_ATTRIBUTE))) {
            // The load balancer sets these headers itself; a client's own copies are replaced, or removed on plain HTTP.
            req.headers().remove("x-amzn-tls-version");
            req.headers().remove("x-amzn-tls-cipher-suite");
            SSLSession tls = req.connection().sslSession();
            if (tls != null) {
                req.headers().set("x-amzn-tls-version", tls.getProtocol());
                String cipher = OPENSSL_CIPHERS.get(tls.getCipherSuite());
                if (cipher != null) {
                    req.headers().set("x-amzn-tls-cipher-suite", cipher);
                }
            }
        }
        if (Boolean.parseBoolean(
                loadBalancerAttribute(listener.arn(), listener.region(), DROP_INVALID_HEADERS_ATTRIBUTE))) {
            // Before any rule sees them: a header name outside [-A-Za-z0-9]+ is removed, not routed.
            List<String> invalid = req.headers().names().stream()
                    .filter(name -> !VALID_HEADER_NAME.matcher(name).matches()).toList();
            invalid.forEach(req.headers()::remove);
        }
        ElbV2AccessLogEntry accessLog = accessLogEntry(req, listener, client);
        ListenerBinding binding = listenerBindings.get(listener.arn());
        String balancerArn = binding == null ? null : binding.loadBalancerArn();
        if (authentication != null && ElbV2Authentication.isCallback(req)) {
            // The identity provider's answer to a sign-in, taken by a listener with a rule that signs users in.
            Map<String, Action> authenticating = authenticatingActions(listener);
            if (!authenticating.isEmpty()) {
                authentication.completeSignIn(req, authenticationListener(listener), authenticating);
                return;
            }
        }
        int evaluated = 0;
        for (CompiledRule compiled : listener.chain()) {
            evaluated++;
            if (compiled.matches(req, source)) {
                recordActivity(req, balancerArn, evaluated);
                accessLog.matched(compiled.rule.isDefault(), compiled.rule.getPriority());
                if (compiled.unsupported != null) {
                    refuseUnauthenticated(req, compiled.unsupported, accessLog);
                    return;
                }
                if (compiled.authentication != null) {
                    // Run once the user is known to be signed in, which may be after this scope has ended.
                    signIn(req, listener, compiled, accessLog, () -> RequestScopes.runAs(
                            AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                            () -> executeAction(req, client, compiled, listener.region(), listener.arn(), accessLog)));
                    return;
                }
                executeAction(req, client, compiled, listener.region(), listener.arn(), accessLog);
                return;
            }
        }
        recordActivity(req, balancerArn, evaluated);
        req.response().setStatusCode(502).end("No matching rule");
    }

    /** Counts the request toward its load balancer's capacity units, and its bytes once the body ends. */
    private void recordActivity(HttpServerRequest req, String balancerArn, int ruleEvaluations) {
        if (balancerArn != null && countActivity) {
            activity.request(balancerArn, req.connection(), ruleEvaluations);
            // shortcut: a response has one body-end handler, so one a router installed earlier on the router-served
            // paths would be replaced; none exists today. Upgrade when one is added.
            req.response().bodyEndHandler(ignored ->
                    activity.bytes(balancerArn, req.bytesRead() + req.response().bytesWritten()));
        }
    }

    /**
     * Whether traffic is counted. The metrics publisher turns it on only when it will drain the counts, since nothing
     * else does and a window keeps its connections until it is drained.
     */
    void countActivity(boolean enabled) {
        countActivity = enabled;
        if (!enabled) {
            activity.drain();
        }
    }

    /** Takes the counts each load balancer's traffic added since the last call, keyed by load balancer ARN. */
    Map<String, ElbV2LoadBalancerActivity.Snapshot> drainActivity() {
        return activity.drain();
    }

    void register(@Observes Router router) {
        router.route().order(-101).handler(this::handlePublicAlbHttp);
        router.route().order(-99).handler(this::handleSharedEdge);
    }

    private void handlePublicAlbHttp(RoutingContext context) {
        HttpServerRequest request = context.request();
        if (!EmulatorConfig.VpcRoutingConfig.PUBLIC_ALB_HTTPS_ADDRESS.equals(request.localAddress().hostAddress())) {
            context.next();
            return;
        }
        RoutedListener listener = null;
        if (request.localAddress().port() == 80 && !RequestTransport.isSecure(request)
                && config.services().elbv2().enabled() && !config.services().elbv2().mock()) {
            String aliasHost = publicAliasHost(RequestHost.of(request));
            PortState state = portStates.get(80);
            if (aliasHost != null && state != null) {
                listener = publicAlbListener(state.routing, aliasHost, false);
            }
        }
        if (listener == null) {
            request.response().setStatusCode(502).end("No listener for host");
            return;
        }
        handleListener(request, listener);
    }

    /** How the requests of a VPC origin reach a listener, whose certificates name {@code certificateHosts}. */
    public record VpcOriginListener(String arn, boolean http, boolean secure, String address,
                                    Set<String> certificateHosts) {

        /** Whether one of the listener's certificates is for {@code host}. */
        public boolean certifies(String host) {
            String name = normalizeHost(host);
            return certificateHosts.stream().anyMatch(each -> DomainNames.isCertifiedBy(name, each));
        }
    }

    /**
     * The listener of a load balancer on {@code port} that a VPC origin's requests can reach: one of an Application Load
     * Balancer through {@link ElbV2VpcOriginRelay}, a TCP one of a Network Load Balancer at the address it has the port
     * of. None for a TLS listener, which has no port of Floci's address.
     */
    public Optional<VpcOriginListener> vpcOriginListener(String loadBalancerArn, int port) {
        PortState state = portStates.get(port);
        if (state == null) {
            return Optional.empty();
        }
        RoutingView routing = state.routing;
        return listenerBindings.entrySet().stream()
                .filter(entry -> entry.getValue().port() == port
                        && entry.getValue().loadBalancerArn().equals(loadBalancerArn))
                .map(entry -> {
                    String arn = entry.getKey();
                    ListenerBinding binding = entry.getValue();
                    if (!binding.tcp() && routing.listeners().containsKey(arn)) {
                        return new VpcOriginListener(arn, true, binding.secure(), null, binding.certificateHosts());
                    }
                    // Another load balancer's listener may hold the port.
                    return binding.tcp() && !binding.secure() && routing.tcp() != null
                            && routing.tcp().arn().equals(arn) && tcpServers.containsKey(port)
                            ? new VpcOriginListener(arn, false, false, listenerHosts().getFirst(), Set.of()) : null;
                })
                .filter(Objects::nonNull).findFirst();
    }

    /** Answers a request of a VPC origin by the listener it is marked for, as if it came over that one's protocol. */
    private void handleVpcOrigin(HttpServerRequest request, ElbV2VpcOriginRelay.Relayed relayed) {
        ListenerBinding binding = listenerBindings.get(relayed.listenerArn());
        PortState state = binding == null ? null : portStates.get(binding.port());
        RoutedListener listener = state == null ? null : state.routing.listeners().get(relayed.listenerArn());
        if (listener == null) {
            request.response().setStatusCode(502).end("No listener for the VPC origin");
            return;
        }
        SocketAddress own = request.remoteAddress();
        SocketAddress client = relayed.source() == null ? own
                : SocketAddress.inetSocketAddress(own.port(), relayed.source());
        handleListener(ElbV2ProxyHandler.over(request, client, binding.secure()), client, listener);
    }

    private void handleSharedEdge(RoutingContext context) {
        String mark = vpcOrigins == null ? null : context.request().getHeader(ElbV2VpcOriginRelay.HEADER);
        if (mark != null) {
            context.request().headers().remove(ElbV2VpcOriginRelay.HEADER);
            Optional<ElbV2VpcOriginRelay.Relayed> relayed = vpcOrigins.read(mark);
            if (relayed.isPresent()) {
                handleVpcOrigin(context.request(), relayed.get());
                return;
            }
        }
        if (!config.services().elbv2().enabled() || config.services().elbv2().mock()) {
            context.next();
            return;
        }
        URI authority;
        try {
            authority = URI.create("http://" + RequestHost.of(context.request()));
        } catch (IllegalArgumentException ignored) {
            // Leave malformed authorities to the ordinary HTTP validation.
            context.next();
            return;
        }
        if (authority.getHost() == null || authority.getUserInfo() != null
                || !authority.getRawPath().isEmpty() || authority.getRawQuery() != null
                || authority.getRawFragment() != null) {
            context.next();
            return;
        }
        int port = authority.getPort() != -1 ? authority.getPort() : RequestTransport.isSecure(context.request()) ? 443 : 80;
        PortState state = portStates.get(port);
        RoutingView routing = state == null ? null : state.routing;
        String host = normalizeHost(authority.getHost());
        RoutedListener listener = null;
        if (routing != null) {
            String direct = routing.hosts().get(host);
            if (direct == null && RequestHost.isEmulatorHost(host, config)) {
                context.next();
                return;
            }
            // The only lookup of this request, so it may draw among weighted records.
            listener = direct == null ? resolveAlias(routing, route53 == null ? null : route53.drawPublicAlias(host))
                    : routing.listeners().get(direct);
        }
        if (listener == null || !listener.http()) {
            context.next();
            return;
        }
        RoutedListener chosen = listener;
        SocketAddress client = edgeClient(context.request());
        admittedTo(chosen, this::transportPeer, request -> handleListener(request, client, chosen))
                .handle(context.request());
    }

    private Route53Service.PublicAlias publicAlias(String host) {
        return route53 == null ? null : route53.lookupPublicAlias(host);
    }

    private RoutedListener resolveAlias(RoutingView routing, Route53Service.PublicAlias alias) {
        if (alias == null || alias.dnsName() == null) {
            return null;
        }
        String target = normalizeHost(alias.dnsName());
        if (target.startsWith("dualstack.")) {
            target = target.substring("dualstack.".length());
        }
        String arn = routing.hosts().get(target);
        RoutedListener listener = arn == null ? null : routing.listeners().get(arn);
        if (listener == null) {
            return null;
        }
        return alias.hostedZoneId() == null
                || alias.hostedZoneId().equals(listener.canonicalHostedZoneId()) ? listener : null;
    }

    private RoutedListener publicAlbListener(RoutingView routing, String host) {
        return publicAlbListener(routing, host, true);
    }

    private RoutedListener publicAlbListener(RoutingView routing, String host, boolean secure) {
        Route53Service.PublicAlias alias = publicAlias(normalizeHost(host));
        if (alias == null || alias.hostedZoneId() == null) {
            return null;
        }
        RoutedListener listener = resolveAlias(routing, alias);
        if (listener == null) {
            return null;
        }
        ListenerBinding binding = listenerBindings.get(listener.arn());
        if (binding == null || binding.secure() != secure || binding.tcp()) {
            return null;
        }
        LoadBalancer balancer = elbV2Service.getLoadBalancerForListener(
                listener.region(), listener.arn(), binding.loadBalancerArn());
        return balancer != null && "application".equals(balancer.getType())
                && "internet-facing".equals(balancer.getScheme()) ? listener : null;
    }

    private static String publicAliasHost(String host) {
        if (host == null) {
            return null;
        }
        try {
            URI authority = URI.create("http://" + host);
            if (authority.getHost() == null || authority.getUserInfo() != null
                    || !authority.getRawPath().isEmpty() || authority.getRawQuery() != null
                    || authority.getRawFragment() != null || authority.getPort() > 65535) {
                return null;
            }
            return normalizeHost(authority.getHost());
        } catch (IllegalArgumentException ignored) {
            // Native ALB traffic cannot fall through to another service for an invalid authority.
            return null;
        }
    }

    /**
     * The access log entry of a request a listener received. It is recorded once the response is sent, or for a
     * WebSocket once the connection closes, when the listener's load balancer has access logs on; otherwise it records
     * nothing and its methods do no more than keep what they are given.
     */
    private ElbV2AccessLogEntry accessLogEntry(HttpServerRequest req, RoutedListener listener, SocketAddress client) {
        ListenerBinding binding = listenerBindings.get(listener.arn());
        LoadBalancer loadBalancer = binding == null ? null : asOwner(listener.arn(),
                () -> elbV2Service.getLoadBalancer(listener.region(), binding.loadBalancerArn()));
        Consumer<ElbV2AccessLogRecord> sink = null;
        // Only an Application Load Balancer's access logs hold HTTP requests.
        if (loadBalancer != null && "application".equals(loadBalancer.getType())
                && loadBalancer.getAttributes() != null && config.services().elbv2().accessLogsEnabled()) {
            sink = ElbV2AccessLogs.logOf(AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                            loadBalancer.getLoadBalancerArn(), loadBalancer.getAttributes())
                    .<Consumer<ElbV2AccessLogRecord>>map(log -> record -> accessLogs.record(log, record))
                    .orElse(null);
        }
        if (sink == null) {
            return new ElbV2AccessLogEntry(req, client, listener.arn(), null, 0, presented -> null, null, null);
        }
        List<CertificateMaterial> certificates = binding.certificates();
        ElbV2AccessLogEntry accessLog = new ElbV2AccessLogEntry(req, client, loadBalancer.getLoadBalancerArn(),
                nodeAddress(loadBalancer, req), binding.port(), presented -> certificateArn(certificates, presented),
                connTraceId(req), sink);
        req.response().headersEndHandler(ignored -> accessLog.responseStarted());
        req.response().endHandler(ignored -> {
            if (!accessLog.webSocket()) {
                accessLog.finish();
            }
        });
        return accessLog;
    }

    // The node that handled the request: its address in its subnet when load balancers have their own, else the
    // address the request arrived on.
    private static String nodeAddress(LoadBalancer loadBalancer, HttpServerRequest req) {
        if (loadBalancer.getAvailabilityZones() != null) {
            for (AvailabilityZone zone : loadBalancer.getAvailabilityZones()) {
                if (zone.getNodeAddress() != null) {
                    return zone.getNodeAddress();
                }
            }
        }
        return req.localAddress().hostAddress();
    }

    // The listener certificate whose leaf a handshake presented.
    private String certificateArn(List<CertificateMaterial> certificates, Certificate presented) {
        for (CertificateMaterial certificate : certificates) {
            Optional<X509Certificate> leaf = parsedCertificates.computeIfAbsent(certificate, material -> {
                try {
                    return Optional.of(Pem.parseCertificate(material.certificateBody()));
                } catch (RuntimeException e) {
                    LOG.debugv(e, "Certificate {0} does not parse", material.arn());
                    return Optional.empty();
                }
            });
            if (leaf.filter(presented::equals).isPresent()) {
                return certificate.arn();
            }
        }
        return null;
    }

    private String connTraceId(HttpServerRequest req) {
        return connTraceIds.computeIfAbsent(req.connection(),
                ignored -> String.format("TID_%016x", ThreadLocalRandom.current().nextLong()));
    }

    /** Selects the load balancer before evaluating rules against the original request Host. */
    private RoutedListener resolveListener(RoutingView routing, String hostHeader) {
        return resolveListener(routing, hostHeader, true);
    }

    private RoutedListener resolveListener(RoutingView routing, String hostHeader, boolean allowSingleListener) {
        String host = normalizeHost(hostHeader);
        String direct = routing.hosts().get(host);
        if (direct != null) {
            return routing.listeners().get(direct);
        }
        Route53Service.PublicAlias alias = publicAlias(host);
        if (alias != null) {
            return resolveAlias(routing, alias);
        }
        List<RoutedListener> declaring = routing.listeners().values().stream()
                .filter(listener -> listener.chain().stream().anyMatch(rule -> rule.declaresHost(host)))
                .toList();
        if (!declaring.isEmpty()) {
            return declaring.size() == 1 ? declaring.getFirst() : null;
        }
        List<RoutedListener> certificates = routing.listeners().values().stream()
                .filter(listener -> listener.certificateHosts().stream()
                        .anyMatch(candidate -> DomainNames.isCertifiedBy(host, candidate)))
                .toList();
        if (!certificates.isEmpty()) {
            return certificates.size() == 1 ? certificates.getFirst() : null;
        }
        return allowSingleListener && routing.hosts().size() == 1
                ? routing.listeners().get(routing.hosts().values().iterator().next()) : null;
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        int colon = normalized.lastIndexOf(':');
        int bracket = normalized.lastIndexOf(']');
        if (colon > -1 && colon > bracket) {
            normalized = normalized.substring(0, colon);
        }
        return normalized.endsWith(".") ? normalized.substring(0, normalized.length() - 1) : normalized;
    }

    /**
     * Runs {@code next}, the own action of a rule with an authenticate-oidc or authenticate-cognito action, for a
     * request of a user who is signed in, or one the rule lets through unauthenticated. Any other is answered here.
     */
    private void signIn(HttpServerRequest req, RoutedListener listener, CompiledRule compiled,
                        ElbV2AccessLogEntry accessLog, Runnable next) {
        accessLog.action(compiled.authentication.getType());
        if (authentication == null) {
            refuseUnauthenticated(req, compiled.authentication, accessLog);
            return;
        }
        authentication.admit(req, authenticationListener(listener), ruleKey(listener, compiled),
                compiled.authentication, next);
    }

    private ElbV2Authentication.ListenerRef authenticationListener(RoutedListener listener) {
        ListenerBinding binding = listenerBindings.get(listener.arn());
        return new ElbV2Authentication.ListenerRef(listener.arn(),
                binding == null ? null : binding.loadBalancerArn(), listener.http());
    }

    private Map<String, Action> authenticatingActions(RoutedListener listener) {
        Map<String, Action> actions = new LinkedHashMap<>();
        for (CompiledRule compiled : listener.chain()) {
            if (compiled.authentication != null && compiled.unsupported == null) {
                actions.put(ruleKey(listener, compiled), compiled.authentication);
            }
        }
        return actions;
    }

    private static String ruleKey(RoutedListener listener, CompiledRule compiled) {
        String arn = compiled.rule.getRuleArn();
        if (arn != null) {
            return arn;
        }
        return listener.arn() + "/" + (compiled.rule.isDefault() ? "default" : compiled.rule.getPriority());
    }

    /**
     * Where no sign-in is served, a rule with an authenticate-oidc or authenticate-cognito action answers 401: its
     * forward, redirect or fixed-response action is never run for a request nobody signed in. So does a rule with an
     * action that is not carried out here, such as jwt-validation.
     */
    private void refuseUnauthenticated(HttpServerRequest req, Action authentication, ElbV2AccessLogEntry accessLog) {
        accessLog.action(authentication.getType());
        ElbV2TraceHeader.update(req.headers());
        req.response().setStatusCode(401).putHeader("Content-Type", "text/plain").end("Unauthorized");
    }

    private void executeAction(HttpServerRequest req, SocketAddress client, CompiledRule compiled, String region,
                               String listenerArn, ElbV2AccessLogEntry accessLog) {
        Action action = compiled.action;
        if (action == null) {
            req.response().setStatusCode(502).end("No action");
            return;
        }
        accessLog.action(action.getType());
        if (accessLog.recording() && !"forward".equals(action.getType())) {
            // Answered by the load balancer itself, so only its access log entry carries the trace ID it gets.
            ElbV2TraceHeader.update(req.headers());
        }
        switch (action.getType() != null ? action.getType() : "") {
            case "forward" -> executeForward(req, client, action, compiled.transforms, region, listenerArn,
                    accessLog);
            case "redirect" -> executeRedirect(req, action, listenerArn);
            case "fixed-response" -> executeFixedResponse(req, action);
            default -> req.response().setStatusCode(502).end("Unsupported action type");
        }
    }

    private void executeForward(HttpServerRequest req, SocketAddress client, Action action,
                                ElbV2RuleTransforms transforms, String region, String listenerArn,
                                ElbV2AccessLogEntry accessLog) {
        ElbV2TraceHeader.update(req.headers());
        String tgArn = resolveTgArn(action);
        if (tgArn == null) {
            req.response().setStatusCode(502).end("No target group");
            return;
        }
        TargetGroup tg = asOwner(listenerArn, () -> elbV2Service.getTargetGroup(region, tgArn));
        if (tg == null) {
            req.response().setStatusCode(502).end("Target group not found");
            return;
        }
        accessLog.targetGroup(tgArn, "GRPC".equalsIgnoreCase(tg.getProtocolVersion()));

        ListenerBinding binding = listenerBindings.get(listenerArn);
        int listenerPort = listenerPort(req, binding);
        ElbV2ForwardedHeaders forwarded = ElbV2ForwardedHeaders.of(req, client, listenerPort,
                loadBalancerAttribute(listenerArn, region, ElbV2ForwardedHeaders.XFF_MODE_ATTRIBUTE),
                Boolean.parseBoolean(
                        loadBalancerAttribute(listenerArn, region, ElbV2ForwardedHeaders.XFF_CLIENT_PORT_ATTRIBUTE)));
        boolean preserveHost = Boolean.parseBoolean(
                loadBalancerAttribute(listenerArn, region, PRESERVE_HOST_HEADER_ATTRIBUTE));
        String authority = RequestHost.of(req);
        String hostHeader = preserveHost
                ? (req.headers().contains("Host") ? null : authority)
                : ElbV2HostHeader.normalize(req.uri(), authority, listenerPort);
        ElbV2RuleTransforms.Outcome transformed = transforms.apply(hostHeader != null ? hostHeader : authority,
                ElbV2RuleTransforms.pathAndQuery(req));
        accessLog.transformed(transformed);
        if (transformed.failed()) {
            // "If there is a pattern match but the transform fails, we return an HTTP 500 error."
            req.response().setStatusCode(500).end("Transform failed");
            return;
        }
        ElbV2TargetRequest sent = new ElbV2TargetRequest(
                transformed.host() != null ? transformed.host() : hostHeader, transformed.uri());

        if ("lambda".equals(tg.getTargetType())) {
            if (isWebSocketUpgrade(req)) {
                req.response().setStatusCode(400).end("WebSockets are not supported for Lambda targets");
                return;
            }
            List<TargetDescription> targets = List.copyOf(tg.getTargets());
            if (targets.isEmpty()) {
                req.response().setStatusCode(503).end("No Lambda targets registered");
                return;
            }
            String functionArn = targets.get(0).getId();
            boolean multiValueHeaders = Boolean.parseBoolean(
                    tg.getAttributes().get(LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE));
            invokeLambdaTarget(req, functionArn, tgArn, region, forwarded, sent, multiValueHeaders, accessLog);
            return;
        }

        List<TargetDescription> candidates = targetCandidates(tgArn, tg);
        if (candidates == null) {
            req.response().setStatusCode(503).end("No targets available");
            return;
        }
        long duration = ElbV2StickyCookie.durationSeconds(tg);
        String scope = binding != null ? binding.loadBalancerArn() + "\n" + tgArn : "";
        TargetDescription target = stickyCookie.target(req.headers().getAll("Cookie"), scope, tg, candidates, duration);
        if (target == null) {
            target = pickRoundRobin(tgArn, candidates);
        }
        List<String> cookies = duration > 0 ? stickyCookie.headers(scope, tg, target) : List.of();
        String origin = binding != null ? binding.loadBalancerArn() : listenerArn;
        boolean node = binding != null && vpcNetworks != null && vpcNetworks.frontendsEnabled()
                && ElbV2VpcNetworkManager.nodesConnect(origin, tg);
        Ec2InstancePorts.Endpoint endpoint = node ? ElbV2TargetResolver.fromNode(ec2Service, instancePorts, tg,
                target.getId(), ElbV2HealthChecker.effectivePort(target, tg))
                : ElbV2TargetResolver.resolve(ec2Service, instancePorts,
                securityGroupFirewall, tg, target.getId(), ElbV2HealthChecker.effectivePort(target, tg),
                origin, elbV2Service.originSecurityGroups(origin));
        int targetPort = endpoint.port();
        String host = endpoint.host();
        accessLog.target(host, targetPort);
        boolean secure = "HTTPS".equals(tg.getProtocol());
        BackendProxy backend;
        try {
            backend = node ? vpcNetworks.healthProbeProxy(tg, origin) : vpcNetworks == null ? BackendProxy.DIRECT
                    : vpcNetworks.proxy(binding != null ? binding.loadBalancerArn() : null);
        } catch (RuntimeException failure) {
            rejectTarget(req, host, failure);
            return;
        }
        if (isWebSocketUpgrade(req)) {
            proxyUpgrade(req, host, targetPort, secure, sent, forwarded,
                    idleTimeoutMillis(listenerArn, region), cookies, backend, accessLog);
            return;
        }
        proxyRequest(req, host, targetPort, secure, sent, forwarded, cookies, backend, accessLog, http2Target(tg),
                forwardsResets(tg));
    }

    /** Whether a listener's own HTTPS socket offers HTTP/2, which its load balancer's attribute decides. */
    private boolean dedicatedOffersHttp2(String listenerArn, ListenerBinding binding) {
        return binding.secure() && !binding.tcp() && offersHttp2(Stream.of(listenerArn));
    }

    /** Whether every listener given is served by a load balancer that has HTTP/2 on, the default. */
    private boolean offersHttp2(Stream<String> listenerArns) {
        return listenerArns.allMatch(arn -> !"false".equalsIgnoreCase(
                loadBalancerAttribute(arn, AwsArnUtils.parse(arn).region(), HTTP2_ATTRIBUTE)));
    }

    /**
     * Has a TLS server offer HTTP/2 through ALPN, with the quotas of an ALB: a request header may be as large as over
     * HTTP/1.1, for which Vert.x has a setting of its own. It offers none when a listener it serves belongs to a load
     * balancer with routing.http2.enabled set to false; a load balancer without the attribute has the default, true.
     */
    private void offerHttp2(HttpServerOptions options, Stream<String> listenerArns) {
        options.setUseAlpn(offersHttp2(listenerArns));
        options.setInitialSettings(new Http2Settings(options.getInitialSettings())
                .setMaxConcurrentStreams(MAX_HTTP2_REQUESTS).setMaxHeaderListSize(MAX_REQUEST_HEADER_SIZE));
    }

    private String loadBalancerAttribute(String listenerArn, String region, String key) {
        ListenerBinding binding = listenerBindings.get(listenerArn);
        if (binding == null) {
            return null;
        }
        LoadBalancer loadBalancer = asOwner(listenerArn,
                () -> elbV2Service.getLoadBalancer(region, binding.loadBalancerArn()));
        if (loadBalancer == null || loadBalancer.getAttributes() == null) {
            return null;
        }
        return loadBalancer.getAttributes().get(key);
    }

    /** A request on a listener port carries no credentials, so its reads run as the listener's owner. */
    private static <T> T asOwner(String listenerArn, Supplier<T> read) {
        return RequestScopes.callAs(AwsArnUtils.parse(listenerArn).accountId(), read);
    }

    private long parseTimeoutMillis(String configured, String attributeKey, long defaultSeconds) {
        long seconds = defaultSeconds;
        if (configured != null) {
            try {
                seconds = Long.parseLong(configured.trim());
            } catch (NumberFormatException e) {
                LOG.debugv("Ignoring non-numeric {0} value {1}", attributeKey, configured);
            }
        }
        return Math.max(1, seconds) * 1000L;
    }

    private long idleTimeoutMillis(String listenerArn, String region) {
        return parseTimeoutMillis(loadBalancerAttribute(listenerArn, region, IDLE_TIMEOUT_ATTRIBUTE),
                IDLE_TIMEOUT_ATTRIBUTE, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    private String listenerAttribute(String listenerArn, String region, String key) {
        Listener listener = asOwner(listenerArn, () -> elbV2Service.getListener(region, listenerArn));
        if (listener == null || listener.getAttributes() == null) {
            return null;
        }
        return listener.getAttributes().get(key);
    }

    long tcpIdleTimeoutMillis(String listenerArn, String region) {
        return RequestScopes.callAs(AwsArnUtils.parse(listenerArn).accountId(), region,
                () -> parseTimeoutMillis(listenerAttribute(listenerArn, region, TCP_IDLE_TIMEOUT_ATTRIBUTE),
                        TCP_IDLE_TIMEOUT_ATTRIBUTE, TCP_IDLE_TIMEOUT_SECONDS));
    }

    /** Healthy targets, falling back to all registered ones; null when none are registered at all. */
    private List<TargetDescription> targetCandidates(String tgArn, TargetGroup tg) {
        List<TargetDescription> all = List.copyOf(tg.getTargets());
        List<TargetDescription> healthy = all.stream()
                .filter(t -> healthChecker.isHealthy(tgArn, t, ElbV2HealthChecker.effectivePort(t, tg)))
                .toList();
        List<TargetDescription> candidates = healthy.isEmpty() ? all : healthy;
        return candidates.isEmpty() ? null : candidates;
    }

    private TargetDescription pickRoundRobin(String tgArn, List<TargetDescription> candidates) {
        int index = Math.floorMod(
                rrCounters.computeIfAbsent(tgArn, ignored -> new AtomicInteger()).getAndIncrement(),
                candidates.size());
        return candidates.get(index);
    }

    private void invokeLambdaTarget(HttpServerRequest req, String functionArn, String tgArn, String region,
                                    ElbV2ForwardedHeaders forwarded, ElbV2TargetRequest sent,
                                    boolean multiValueHeaders, ElbV2AccessLogEntry accessLog) {
        if (req.isEnded()) {
            invokeLambdaWithBody(req, functionArn, tgArn, region, forwarded, sent, Buffer.buffer(), multiValueHeaders,
                    accessLog);
            return;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        AtomicBoolean rejected = new AtomicBoolean();
        req.handler(chunk -> {
            if (rejected.get()) {
                return;
            }
            if (body.size() > MAX_LAMBDA_BODY_BYTES - chunk.length()) {
                rejected.set(true);
                accessLog.targetFailed("LambdaRequestTooLarge");
                req.response().setStatusCode(413).end();
                return;
            }
            body.writeBytes(chunk.getBytes());
        });
        req.exceptionHandler(error -> {
            if (rejected.compareAndSet(false, true)) {
                req.response().setStatusCode(502).end("Request body error");
            }
        });
        req.endHandler(ignored -> {
            if (rejected.get()) {
                return;
            }
            invokeLambdaWithBody(req, functionArn, tgArn, region, forwarded, sent,
                    Buffer.buffer(body.toByteArray()), multiValueHeaders, accessLog);
        });
    }

    private void invokeLambdaWithBody(HttpServerRequest req, String functionArn, String tgArn, String region,
                                      ElbV2ForwardedHeaders forwarded, ElbV2TargetRequest sent, Buffer body,
                                      boolean multiValueHeaders, ElbV2AccessLogEntry accessLog) {
        Map<String, Object> event = buildAlbEvent(req, forwarded, sent, body, multiValueHeaders);
        accessLog.dispatched(false);
        // Lambda invocation is synchronous and may take seconds while a cold container
        // boots and polls the Runtime API. The Runtime API itself runs on Vert.x event
        // loops, so blocking the listener's event loop here would deadlock the runtime
        // and the function would time out. Offload to a worker thread, same as WebSocket.
        // ordered=false so independent ALB requests run in parallel on the worker pool.
        vertx.<InvokeResult>executeBlocking(() -> {
            requireInvocable(functionArn, tgArn);
            byte[] payload = objectMapper.writeValueAsBytes(event);
            return lambdaService.invoke(region, functionArn, payload, InvocationType.RequestResponse);
        }, false).onSuccess(result -> {
            try {
                writeLambdaResponse(req, result, multiValueHeaders, accessLog);
            } catch (Exception e) {
                LOG.errorf(e, "Error writing Lambda response for %s", functionArn);
                accessLog.targetFailed("LambdaInvalidResponse");
                req.response().setStatusCode(502).end("Lambda invocation error");
            }
        }).onFailure(e -> {
            LOG.errorf(e, "Error invoking Lambda target %s", functionArn);
            accessLog.targetFailed(lambdaFailureReason(e));
            req.response().setStatusCode(502).end("Lambda invocation error");
        });
    }

    /**
     * Under IAM enforcement a function's policy has to let Elastic Load Balancing invoke it for the target group, when
     * it is registered and for every request.
     */
    void requireInvocable(String functionArn, String tgArn) {
        if (serviceCalls.authorize("elasticloadbalancing", "lambda:InvokeFunction", functionArn, tgArn,
                AwsArnUtils.parse(tgArn).accountId()) != Decision.ALLOW) {
            throw new AwsException("AccessDenied", "elasticloadbalancing principal does not have permission to invoke "
                    + functionArn + " from target group " + tgArn, 403);
        }
    }

    // The guide's error_reason code for an invocation that failed: one the function's policy does not allow, a missing
    // function, throttling, or else Lambda's own internal error.
    static String lambdaFailureReason(Throwable failure) {
        String code = failure instanceof AwsException aws ? aws.getErrorCode() : null;
        return switch (code == null ? "" : code) {
            case "AccessDenied" -> "LambdaAccessDenied";
            case "ResourceNotFoundException" -> "LambdaResourceNotFound";
            case "TooManyRequestsException" -> "LambdaThrottling";
            default -> "LambdaServiceException";
        };
    }

    private void writeLambdaResponse(HttpServerRequest req, InvokeResult result, boolean multiValueHeaders,
                                     ElbV2AccessLogEntry accessLog) throws IOException {
        if (result.getFunctionError() != null) {
            accessLog.targetFailed("LambdaUnhandled");
            req.response().setStatusCode(502).end("Lambda function error: " + result.getFunctionError());
            return;
        }

        if (result.getPayload() == null || result.getPayload().length == 0) {
            accessLog.targetResponded(200);
            req.response().setStatusCode(200).end();
            return;
        }
        Map<String, Object> lambdaResp = objectMapper.readValue(result.getPayload(),
                new TypeReference<Map<String, Object>>() {});

        Object responseBody = lambdaResp.get("body");
        Boolean isBase64 = (Boolean) lambdaResp.get("isBase64Encoded");
        byte[] decodedBody = null;
        String textBody = null;
        if (responseBody != null) {
            if (Boolean.TRUE.equals(isBase64)) {
                decodedBody = Base64.getDecoder().decode(String.valueOf(responseBody));
                if (decodedBody.length > MAX_LAMBDA_BODY_BYTES) {
                    accessLog.targetFailed("LambdaResponseTooLarge");
                    req.response().setStatusCode(502).end();
                    return;
                }
            } else {
                textBody = String.valueOf(responseBody);
                if (textBody.getBytes(StandardCharsets.UTF_8).length > MAX_LAMBDA_BODY_BYTES) {
                    accessLog.targetFailed("LambdaResponseTooLarge");
                    req.response().setStatusCode(502).end();
                    return;
                }
            }
        }

        int statusCode = 200;
        Object sc = lambdaResp.get("statusCode");
        if (sc != null) {
            statusCode = ((Number) sc).intValue();
        }
        accessLog.targetResponded(statusCode);
        req.response().setStatusCode(statusCode);

        lambdaResponseHeaders(lambdaResp, multiValueHeaders)
                .forEach((name, values) -> req.response().putHeader(name, values));

        if (responseBody == null) {
            req.response().end();
        } else if (decodedBody != null) {
            req.response().end(Buffer.buffer(decodedBody));
        } else {
            req.response().end(textBody);
        }
    }

    /**
     * The headers of a Lambda response, read from the one field the target group's format names:
     * {@code multiValueHeaders} with lambda.multi_value_headers.enabled, {@code headers} without it. The other field
     * is not read.
     */
    static Map<String, List<String>> lambdaResponseHeaders(Map<String, Object> lambdaResp, boolean multiValueHeaders) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!(lambdaResp.get(multiValueHeaders ? "multiValueHeaders" : "headers") instanceof Map<?, ?> declared)) {
            return headers;
        }
        for (Map.Entry<?, ?> entry : declared.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (!multiValueHeaders) {
                headers.put(name, List.of(String.valueOf(entry.getValue())));
            } else if (entry.getValue() instanceof List<?> values && !values.isEmpty()) {
                headers.put(name, values.stream().map(String::valueOf).toList());
            }
        }
        return headers;
    }

    private static Map<String, String> lastValues(Map<String, List<String>> values) {
        Map<String, String> last = new HashMap<>();
        values.forEach((name, all) -> last.put(name, all.getLast()));
        return last;
    }

    /**
     * The event of one request, in the format the target group's lambda.multi_value_headers.enabled picks: every value
     * of a name under {@code multiValueHeaders} and {@code multiValueQueryStringParameters}, or the last value the
     * client sent under {@code headers} and {@code queryStringParameters}.
     */
    Map<String, Object> buildAlbEvent(HttpServerRequest req, ElbV2ForwardedHeaders forwarded,
                                    ElbV2TargetRequest sent, Buffer body, boolean multiValueHeaders) {
        Map<String, Object> event = new HashMap<>();
        event.put("requestContext", Map.of("elb", Map.of("targetGroupArn", "")));
        event.put("httpMethod", req.method().name());
        String path = sent.path(req);
        event.put("path", path != null ? path : "/");

        Map<String, List<String>> queryParams = new HashMap<>();
        String query = sent.query(req);
        if (query != null && !query.isEmpty()) {
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq) : pair;
                String val = eq >= 0 ? pair.substring(eq + 1) : "";
                queryParams.computeIfAbsent(key, k -> new ArrayList<>()).add(val);
            }
        }

        Map<String, List<String>> headers = new HashMap<>();
        MultiMap eventHeaders = MultiMap.caseInsensitiveMultiMap().addAll(req.headers());
        forwarded.applyTo(req.headers(), eventHeaders);
        if (sent.hostHeader() != null) {
            eventHeaders.set("Host", sent.hostHeader());
        }
        eventHeaders.forEach(entry ->
                headers.computeIfAbsent(entry.getKey().toLowerCase(), k -> new ArrayList<>()).add(entry.getValue()));

        if (multiValueHeaders) {
            event.put("multiValueQueryStringParameters", queryParams.isEmpty() ? null : queryParams);
            event.put("multiValueHeaders", headers);
        } else {
            event.put("queryStringParameters", queryParams.isEmpty() ? null : lastValues(queryParams));
            event.put("headers", lastValues(headers));
        }

        boolean isBase64 = false;
        String bodyStr = null;
        if (body != null && body.length() > 0) {
            String contentType = req.getHeader("Content-Type");
            if (contentType != null && !contentType.startsWith("text/") && !contentType.contains("json")
                    && !contentType.contains("xml") && !contentType.contains("form")) {
                bodyStr = Base64.getEncoder().encodeToString(body.getBytes());
                isBase64 = true;
            } else {
                bodyStr = body.toString(StandardCharsets.UTF_8);
            }
        }
        event.put("body", bodyStr);
        event.put("isBase64Encoded", isBase64);

        return event;
    }

    private String resolveTgArn(Action action) {
        if (action.getTargetGroupArn() != null) {
            return action.getTargetGroupArn();
        }
        List<Action.TargetGroupTuple> tuples = action.getTargetGroups();
        if (tuples == null || tuples.isEmpty()) {
            return null;
        }
        double total = tuples.stream().mapToDouble(t -> t.getWeight() != null ? t.getWeight() : 1).sum();
        double roll = Math.random() * total;
        double cumulative = 0;
        for (Action.TargetGroupTuple tuple : tuples) {
            cumulative += (tuple.getWeight() != null ? tuple.getWeight() : 1);
            if (roll < cumulative) {
                return tuple.getTargetGroupArn();
            }
        }
        return tuples.get(tuples.size() - 1).getTargetGroupArn();
    }

    /** A target group whose protocol version is HTTP2 or GRPC gets its requests in HTTP/2, as ALB sends them. */
    private static boolean http2Target(TargetGroup tg) {
        return "HTTP2".equalsIgnoreCase(tg.getProtocolVersion()) || "GRPC".equalsIgnoreCase(tg.getProtocolVersion());
    }

    private void proxyRequest(HttpServerRequest req, String host, int port, boolean secure, ElbV2TargetRequest sent,
                              ElbV2ForwardedHeaders forwarded, List<String> cookies, BackendProxy backend,
                              ElbV2AccessLogEntry accessLog, boolean http2, boolean forwardResets) {
        req.pause();
        if (ElbV2TargetResolver.isIpLiteral(host)) {
            try {
                proxyRequestTo(req, ElbV2TargetResolver.resolveCheckedAddress(host), host, port,
                        secure, sent, forwarded, cookies, backend, accessLog, http2, forwardResets);
            } catch (IOException e) {
                rejectTarget(req, host, e);
            }
            return;
        }
        vertx.<String>executeBlocking(() -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .onSuccess(address -> proxyRequestTo(req, address, host, port,
                        secure, sent, forwarded, cookies, backend, accessLog, http2, forwardResets))
                .onFailure(err -> rejectTarget(req, host, err));
    }

    private void rejectTarget(HttpServerRequest req, String host, Throwable err) {
        LOG.warnv("Refusing to proxy to target {0}: {1}", host, err.getMessage());
        req.resume();
        req.response().setStatusCode(503).end("Service unavailable");
    }

    private void proxyRequestTo(HttpServerRequest req, String address, String host, int port, boolean secure,
                                ElbV2TargetRequest sent, ElbV2ForwardedHeaders forwarded, List<String> cookies,
                                BackendProxy backend, ElbV2AccessLogEntry accessLog, boolean http2,
                                boolean forwardResets) {
        RequestOptions opts = new RequestOptions()
                .setProxyOptions(backend.vertxProxy())
                .setSsl(secure)
                .setHost(address)
                .setPort(port)
                .setURI(sent.uri(req))
                .setMethod(req.method());
        (http2 ? proxyH2Client : proxyClient).request(opts)
                .onSuccess(clientReq -> {
                    req.headers().forEach(entry -> {
                        String name = entry.getKey().toLowerCase(Locale.ROOT);
                        // RFC 9113 lets an HTTP/2 request carry "te: trailers", which gRPC clients send. Any other TE is not
                        // forwarded.
                        boolean trailersAccepted = http2 && "te".equals(name)
                                && "trailers".equalsIgnoreCase(entry.getValue().trim());
                        // HTTP/2 carries the Host in the authority. A Host field next to it must agree with it, or the
                        // target resets the stream as malformed.
                        if ((trailersAccepted || !HOP_BY_HOP_HEADERS.contains(name)) && !(http2 && "host".equals(name))) {
                            clientReq.headers().add(entry.getKey(), entry.getValue());
                        }
                    });
                    forwarded.applyTo(req.headers(), clientReq.headers());
                    if (http2) {
                        useAuthority(clientReq, sent.hostHeader() != null ? sent.hostHeader() : req.headers().get("Host"));
                    } else if (sent.hostHeader() != null) {
                        clientReq.putHeader("Host", sent.hostHeader());
                    }
                    // Connection is a connection-specific field, which HTTP/2 does not allow.
                    if (!http2 && !config.services().elbv2().backendKeepAlive()) {
                        clientReq.putHeader("Connection", "close");
                    }
                    AtomicBoolean responseStarted = new AtomicBoolean();
                    AtomicBoolean requestFailed = new AtomicBoolean();
                    clientReq.response().onSuccess(resp -> {
                        if (requestFailed.get()) {
                            return;
                        }
                        if (req.response().closed()) {
                            // The client has left, so the call to the target ends with it. A pipe to a client that is gone
                            // ends the answer inside its own first write and then fails on it.
                            // Without a handler Vert.x logs the reset of the answer as an error.
                            resp.exceptionHandler(reset -> { });
                            clientReq.reset();
                            return;
                        }
                        responseStarted.set(true);
                        accessLog.targetResponded(resp.statusCode());
                        req.response().setStatusCode(resp.statusCode());
                        copyTargetResponseHeaders(resp.headers(), req.response());
                        cookies.forEach(cookie -> req.response().headers().add("Set-Cookie", cookie));
                        if (resp.getHeader("Content-Length") == null) {
                            req.response().setChunked(true);
                        }
                        // The trailers follow the body and carry gRPC's status, so the answer ends after them, and only for
                        // an HTTP/2 client: an HTTP/1.1 client keeps the answer without trailers, as before.
                        boolean trailed = req.version() == HttpVersion.HTTP_2;
                        resp.pipe().endOnComplete(false).to(req.response()).onSuccess(ignored -> {
                            if (trailed && !resp.trailers().isEmpty()) {
                                req.response().trailers().addAll(resp.trailers());
                            }
                            req.response().end();
                        });
                        resp.exceptionHandler(error -> {
                            if (req.response().headWritten()) {
                                // The response never ends, so its entry is recorded as it is cut.
                                accessLog.finish();
                                if (!forwardedReset(req, error, forwardResets)) {
                                    breakOff(req);
                                }
                            } else {
                                accessLog.targetFailed(null);
                                if (forwardedReset(req, error, forwardResets)) {
                                    accessLog.finish();
                                } else {
                                    req.response().setStatusCode(502).end("Body error");
                                }
                            }
                        });
                    }).onFailure(error -> {
                        vertx.runOnContext(ignored -> {
                            if (requestFailed.compareAndSet(false, true)) {
                                if (responseStarted.get() || req.response().headWritten()) {
                                    accessLog.finish();
                                    if (!forwardedReset(req, error, forwardResets)) {
                                        breakOff(req);
                                    }
                                } else {
                                    accessLog.targetFailed(null);
                                    if (forwardedReset(req, error, forwardResets)) {
                                        accessLog.finish();
                                    } else {
                                        req.response().setStatusCode(502).end("Bad gateway");
                                    }
                                }
                            }
                        });
                    });

                    accessLog.dispatched(false);
                    clientReq.send(req);
                    req.resume();
                })
                .onFailure(err -> backendConnectionFailed(req, err));
    }

    /**
     * Gives an HTTP/2 request the authority of the Host the load balancer sends, which the target reads as its Host. A
     * value that does not parse as an authority is not sent, and the connection's own address stands in for it.
     */
    private static void useAuthority(HttpClientRequest clientReq, String host) {
        HostAndPort authority = host == null ? null : HostAndPort.parseAuthority(host, -1);
        if (authority != null) {
            clientReq.authority(authority);
        }
    }

    /** Whether a target group asks for an HTTP/2 or GRPC target's RST_STREAM code to reach the client as it is. */
    private static boolean forwardsResets(TargetGroup tg) {
        return tg.getAttributes() != null
                && Boolean.parseBoolean(tg.getAttributes().get(RST_STREAM_FORWARDING_ATTRIBUTE));
    }

    /**
     * Resets the client's stream with the code of the target's RST_STREAM, when the target group forwards it and the
     * client speaks HTTP/2. False when the answer is to be handled as before.
     */
    private static boolean forwardedReset(HttpServerRequest req, Throwable error, boolean forwardResets) {
        if (!forwardResets || !(error instanceof StreamResetException reset)
                || req.version() != HttpVersion.HTTP_2) {
            return false;
        }
        req.response().reset(reset.getCode());
        return true;
    }

    /**
     * Cuts an answer whose head the client has, so that it does not take the rest for complete. HTTP/1.1 can only close
     * the connection. An HTTP/2 connection carries the client's other requests too, so only this one's stream is reset.
     */
    private static void breakOff(HttpServerRequest req) {
        if (req.version() == HttpVersion.HTTP_2) {
            req.response().reset(HTTP2_INTERNAL_ERROR);
        } else {
            req.connection().close();
        }
    }

    private void backendConnectionFailed(HttpServerRequest req, Throwable error) {
        req.resume();
        if (backendFailureStatus(error) == 504) {
            endGatewayTimeout(req.response());
            return;
        }
        req.response().setStatusCode(502).end("Bad gateway");
    }

    /**
     * The load balancer's own 504 page, with its headers, as an ALB serves it after a target connection times out
     * (measured in us-east-1, "invoke after revoke").
     */
    static void endGatewayTimeout(HttpServerResponse response) {
        response.setStatusCode(504);
        response.putHeader("Server", "awselb/2.0");
        response.putHeader("Content-Type", "text/html");
        response.end(GATEWAY_TIMEOUT_BODY);
    }

    static final String GATEWAY_TIMEOUT_BODY = "<html>\r\n<head><title>504 Gateway Time-out</title></head>\r\n"
            + "<body>\r\n<center><h1>504 Gateway Time-out</h1></center>\r\n</body>\r\n</html>\r\n";

    /**
     * 504 when the target connection timed out, 502 otherwise, as an ALB answers. That includes a target reached
     * through the managed namespace's SOCKS proxy, whose handshake times out when the security group silently drops
     * the connection (AWS: a 504 after its ~10 s connect timeout, measured in us-east-1).
     * A refused target connection stays a 502.
     */
    static int backendFailureStatus(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException || cause instanceof SslHandshakeTimeoutException
                    || cause instanceof SocketTimeoutException || cause instanceof TimeoutException
                    || isProxyHandshakeTimeout(cause)) {
                return 504;
            }
        }
        return 502;
    }

    /** Netty's proxy handler reports its own connect timeout as a ConnectException ending in ", timeout". */
    private static boolean isProxyHandshakeTimeout(Throwable cause) {
        String message = cause.getMessage();
        return cause instanceof ConnectException && message != null && message.endsWith(", timeout");
    }

    private static void copyTargetResponseHeaders(MultiMap headers, HttpServerResponse response) {
        for (String name : headers.names()) {
            if (!HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                response.putHeader(name, headers.getAll(name));
            }
        }
    }

    /** An ALB forwards a WebSocket handshake to an instance or ip target with its upgrade headers intact. */
    static boolean isWebSocketUpgrade(HttpServerRequest req) {
        return WebSocketUpgrades.isHandshake(req);
    }

    private void proxyUpgrade(HttpServerRequest req, String host, int port, boolean secure, ElbV2TargetRequest sent,
                              ElbV2ForwardedHeaders forwarded, long idleTimeoutMillis, List<String> cookies,
                              BackendProxy backend, ElbV2AccessLogEntry accessLog) {
        req.pause();
        if (ElbV2TargetResolver.isIpLiteral(host)) {
            try {
                proxyUpgradeTo(req, ElbV2TargetResolver.resolveCheckedAddress(host), host, port,
                        secure, sent, forwarded, idleTimeoutMillis, cookies, backend, accessLog);
            } catch (IOException e) {
                rejectTarget(req, host, e);
            }
            return;
        }
        vertx.<String>executeBlocking(() -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .onSuccess(address -> proxyUpgradeTo(req, address, host, port, secure, sent,
                        forwarded, idleTimeoutMillis, cookies, backend, accessLog))
                .onFailure(err -> rejectTarget(req, host, err));
    }

    /**
     * Sends the handshake to the target and, once it answers {@code 101 Switching Protocols},
     * relays that answer and joins the two connections into a byte tunnel. Any other answer means
     * the target refused the upgrade and is relayed as an ordinary response.
     */
    private void proxyUpgradeTo(HttpServerRequest req, String address, String host, int port, boolean secure,
                                 ElbV2TargetRequest sent, ElbV2ForwardedHeaders forwarded,
                                 long idleTimeoutMillis, List<String> cookies, BackendProxy backend, ElbV2AccessLogEntry accessLog) {
        RequestOptions opts = new RequestOptions()
                .setProxyOptions(backend.vertxProxy())
                .setSsl(secure)
                .setHost(address)
                .setPort(port)
                .setURI(sent.uri(req))
                .setMethod(req.method());
        proxyClient.request(opts)
                .onSuccess(clientReq -> {
                    req.headers().forEach(entry -> {
                        if (!HOP_BY_HOP_HEADERS.contains(entry.getKey().toLowerCase())) {
                            clientReq.headers().add(entry.getKey(), entry.getValue());
                        }
                    });
                    forwarded.applyTo(req.headers(), clientReq.headers());
                    clientReq.putHeader("Connection", "Upgrade");
                    clientReq.putHeader("Upgrade", req.getHeader("Upgrade"));
                    if (sent.hostHeader() != null) {
                        clientReq.putHeader("Host", sent.hostHeader());
                    }
                    accessLog.dispatched(true);
                    clientReq.connect()
                            .onSuccess(resp -> {
                                accessLog.targetResponded(resp.statusCode());
                                req.response().setStatusCode(resp.statusCode());
                                copyTargetResponseHeaders(resp.headers(), req.response());
                                cookies.forEach(cookie -> req.response().headers().add("Set-Cookie", cookie));
                                if (resp.statusCode() != 101) {
                                    req.resume();
                                    if (resp.getHeader("Content-Length") == null) {
                                        req.response().setChunked(true);
                                    }
                                    resp.pipeTo(req.response())
                                            .onComplete(result -> {
                                                if (result.failed()) {
                                                    LOG.warnv(result.cause(),
                                                            "Failed relaying refused WebSocket upgrade from {0}:{1}",
                                                            host, port);
                                                }
                                                WebSocketUpgrades.closeRefusedRequest(clientReq);
                                            });
                                    return;
                                }
                                req.response().putHeader("Connection", "Upgrade");
                                req.response().putHeader("Upgrade", resp.getHeader("Upgrade"));
                                NetSocket targetSocket = resp.netSocket();
                                accessLog.responseStarted();
                                req.toNetSocket()
                                        .onSuccess(clientSocket -> tunnel(clientSocket, targetSocket,
                                                idleTimeoutMillis, bytes -> accessLog.tunnelled(true, bytes),
                                                bytes -> accessLog.tunnelled(false, bytes), ignored -> accessLog.finish()))
                                        .onFailure(err -> {
                                            LOG.debugv("WebSocket upgrade to {0}:{1} lost the client: {2}",
                                                    host, String.valueOf(port), err.getMessage());
                                            targetSocket.close();
                                            accessLog.finish();
                                        });
                            })
                            .onFailure(err -> {
                                LOG.debugv("WebSocket upgrade to {0}:{1} failed: {2}",
                                        host, String.valueOf(port), err.getMessage());
                                req.resume();
                                if (req.response().headWritten()) {
                                    accessLog.finish();
                                    req.connection().close();
                                } else {
                                    accessLog.targetFailed(null);
                                    req.response().setStatusCode(502).end("Bad gateway");
                                }
                            });
                })
                .onFailure(err -> backendConnectionFailed(req, err));
    }

    /**
     * Relays bytes both ways until either side closes or no data crosses the tunnel in either
     * direction for the configured idle timeout (an ALB load balancer's
     * {@code idle_timeout.timeout_seconds} or an NLB listener's {@code tcp.idle_timeout.seconds}).
     * {@code fromClient} and {@code toClient} take the size of each buffer relayed that way, and
     * {@code closed} hears once the tunnel closes, and whether the target ended it.
     */
    private void tunnel(NetSocket client, NetSocket target, long idleTimeoutMillis, IntConsumer fromClient,
                        IntConsumer toClient, Consumer<Boolean> closed) {
        AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        AtomicLong timerId = new AtomicLong(-1);
        AtomicBoolean over = new AtomicBoolean();
        AtomicBoolean clientEnded = new AtomicBoolean();
        Consumer<Boolean> close = byTarget -> {
            if (over.compareAndSet(false, true)) {
                vertx.cancelTimer(timerId.get());
                client.close();
                target.close();
                closed.accept(byTarget);
            }
        };
        WebSocketUpgrades.relay(client, target, bytes -> {
            lastActivity.set(System.nanoTime());
            fromClient.accept(bytes);
        }, () -> {
            clientEnded.set(true);
            HalfClose.end(target);
        }, () -> close.accept(false));
        WebSocketUpgrades.relay(target, client, bytes -> {
            lastActivity.set(System.nanoTime());
            toClient.accept(bytes);
        }, () -> close.accept(!clientEnded.get()));
        scheduleIdleCheck(idleTimeoutMillis, idleTimeoutMillis, lastActivity, timerId, over, () -> close.accept(false));
    }

    private void scheduleIdleCheck(long delayMillis, long idleTimeoutMillis, AtomicLong lastActivity,
                                   AtomicLong timerId, AtomicBoolean closed, Runnable close) {
        if (closed.get()) {
            return;
        }
        timerId.set(vertx.setTimer(delayMillis, ignored -> {
            long idleMillis = (System.nanoTime() - lastActivity.get()) / 1_000_000;
            if (idleMillis >= idleTimeoutMillis) {
                close.run();
            } else {
                scheduleIdleCheck(idleTimeoutMillis - idleMillis, idleTimeoutMillis, lastActivity, timerId,
                        closed, close);
            }
        }));
    }

    private static int listenerPort(HttpServerRequest req, ListenerBinding binding) {
        return binding != null ? binding.port() : req.localAddress().port();
    }

    private void executeRedirect(HttpServerRequest req, Action action, String listenerArn) {
        String named = Objects.requireNonNullElse(RequestHost.of(req), "");
        int colon = named.lastIndexOf(':');
        boolean namesPort = colon > named.lastIndexOf(']');
        String reqHost = namesPort ? named.substring(0, colon) : named;
        // Where Floci's container publishes the listener's port as another, only the client's own port leads back.
        String reqPort = namesPort ? named.substring(colon + 1)
                : String.valueOf(listenerPort(req, listenerBindings.get(listenerArn)));
        String reqPath = req.path() != null ? req.path() : "/";
        String reqQuery = req.query();
        String reqProtocol = RequestTransport.isSecure(req) ? "HTTPS" : "HTTP";

        String protocol = action.getRedirectProtocol() != null ? action.getRedirectProtocol() : reqProtocol;
        String host = action.getRedirectHost() != null ? action.getRedirectHost() : reqHost;
        String portStr = action.getRedirectPort() != null ? action.getRedirectPort() : reqPort;
        String path = action.getRedirectPath() != null ? action.getRedirectPath() : reqPath;
        String query = action.getRedirectQuery() != null ? action.getRedirectQuery() : (reqQuery != null ? reqQuery : "");

        String pathWithoutLeadingSlash = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;

        protocol = substitute(protocol, reqHost, reqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        host = substitute(host, reqHost, reqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        portStr = substitute(portStr, reqHost, reqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        path = substitute(path, reqHost, reqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        query = substitute(query, reqHost, reqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);

        StringBuilder location = new StringBuilder(protocol.toLowerCase()).append("://").append(host);
        if (!portStr.isEmpty()) {
            location.append(":").append(portStr);
        }
        location.append(path);
        if (!query.isEmpty()) {
            location.append("?").append(query);
        }

        int statusCode = "HTTP_301".equals(action.getRedirectStatusCode()) ? 301 : 302;
        req.response()
                .setStatusCode(statusCode)
                .putHeader("Location", location.toString())
                .end();
    }

    private String substitute(String template, String host, String port, String path, String protocol, String query) {
        if (template == null) {
            return "";
        }
        String pathComponent = path != null ? path : "";
        String result = template
                .replace("#{host}", host != null ? host : "")
                .replace("#{port}", port != null ? port : "")
                .replace("#{path}", pathComponent)
                .replace("#{protocol}", protocol != null ? protocol : "HTTP");
        if (query != null && !query.isEmpty()) {
            result = result.replace("#{query}", query);
        } else {
            result = result.replace("#{query}", "");
        }
        return result;
    }

    private void executeFixedResponse(HttpServerRequest req, Action action) {
        int statusCode = 200;
        try {
            if (action.getFixedResponseStatusCode() != null) {
                statusCode = Integer.parseInt(action.getFixedResponseStatusCode());
            }
        } catch (NumberFormatException ignored) {
        }
        req.response().setStatusCode(statusCode);
        req.response().putHeader("Content-Type",
                Objects.requireNonNullElse(action.getFixedResponseContentType(), "text/plain"));
        String body = action.getFixedResponseMessageBody() != null ? action.getFixedResponseMessageBody() : "";
        req.response().end(body);
    }

    private List<CompiledRule> compileRules(List<Rule> rules) {
        return rules.stream()
                .map(CompiledRule::new)
                .collect(Collectors.toList());
    }

    private Action getRoutingAction(Rule rule) {
        List<Action> actions = rule.getActions();
        if (actions == null || actions.isEmpty()) {
            return null;
        }
        Action last = null;
        for (Action a : actions) {
            if (isRouting(a)) {
                last = a;
            }
        }
        return last;
    }

    private static boolean isRouting(Action action) {
        String type = action.getType();
        return "forward".equals(type) || "redirect".equals(type) || "fixed-response".equals(type);
    }

    private static boolean isAuthentication(Action action) {
        return "authenticate-oidc".equals(action.getType()) || "authenticate-cognito".equals(action.getType());
    }

    /**
     * The rule's first action that is not carried out here, wherever it stands: one of another type, such as
     * jwt-validation, or a second sign-in, as a request is only signed in once.
     */
    private static Action getUnsupportedAction(Rule rule) {
        List<Action> actions = rule.getActions();
        if (actions == null) {
            return null;
        }
        boolean authenticates = false;
        for (Action a : actions) {
            boolean authentication = isAuthentication(a);
            if (authentication ? authenticates : !isRouting(a)) {
                return a;
            }
            authenticates |= authentication;
        }
        return null;
    }

    /** The rule's authenticate-oidc or authenticate-cognito action, which a request has to satisfy first. */
    private Action getAuthenticationAction(Rule rule) {
        List<Action> actions = rule.getActions();
        if (actions == null) {
            return null;
        }
        for (Action a : actions) {
            if (isAuthentication(a)) {
                return a;
            }
        }
        return null;
    }

    static List<Compiled> compilePathRegexes(List<String> regexValues) {
        return compileRegexes(regexValues, "path-pattern");
    }

    static List<Compiled> compileRegexes(List<String> regexValues, String field) {
        List<Compiled> compiled = new ArrayList<>();
        for (String regex : regexValues) {
            try {
                compiled.add(PathPatternRegexValues.compile(regex, field));
            } catch (AwsException e) {
                LOG.warnv("Ignoring {0} regex value that does not compile: {1}", field, regex);
            }
        }
        return List.copyOf(compiled);
    }

    static boolean pathRegexMatches(List<Compiled> patterns, String value) {
        return value != null && patterns.stream().anyMatch(p -> p.matches(value));
    }

    /** Whether {@code text} matches {@code pattern} in any case, as host names, headers and query strings do. */
    private static boolean globMatches(String pattern, String text) {
        return globMatches(pattern, text, Pattern.CASE_INSENSITIVE);
    }

    private static boolean globMatches(String pattern, String text, int flags) {
        if (text == null) {
            return false;
        }
        StringBuilder regex = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(regex.toString(), flags).matcher(text).matches();
    }

    private class CompiledRule {
        final Rule rule;
        final Action action;
        final Action authentication;
        final Action unsupported;
        final ElbV2RuleTransforms transforms;
        final List<RuleCondition> hostConditions;
        private final Map<RuleCondition, List<Compiled>> regexes =
                Collections.synchronizedMap(new IdentityHashMap<>());

        CompiledRule(Rule rule) {
            this.rule = rule;
            this.action = getRoutingAction(rule);
            this.authentication = getAuthenticationAction(rule);
            this.unsupported = getUnsupportedAction(rule);
            this.transforms = ElbV2RuleTransforms.compile(rule.getTransforms());
            this.hostConditions = hostConditions(rule);
        }

        /** Whether the rule has an action a request has to pass before its forward, redirect or fixed-response runs. */
        boolean checksRequests() {
            return authentication != null || unsupported != null;
        }

        /**
         * The {@code host-header} conditions through which this rule declares hostnames. Collected
         * at compile time because listener selection consults them on every request, before any
         * rule is evaluated. The default rule declares nothing: it matches every Host header, so
         * counting it would make every listener claim every hostname.
         */
        private static List<RuleCondition> hostConditions(Rule rule) {
            if (rule.isDefault() || rule.getConditions() == null) {
                return List.of();
            }
            return rule.getConditions().stream()
                    .filter(condition -> "host-header".equals(condition.getField())).toList();
        }

        boolean declaresHost(String host) {
            return hostConditions.stream().anyMatch(condition -> matchesHost(condition, host));
        }

        private boolean matchesHost(RuleCondition condition, String host) {
            if (!condition.getHostHeaderRegexValues().isEmpty()) {
                return matchesRegex(condition, host);
            }
            List<String> patterns = condition.getHostHeaderValues().isEmpty()
                    ? condition.getValues()
                    : condition.getHostHeaderValues();
            return patterns.stream().anyMatch(p -> globMatches(p, host));
        }

        /**
         * ALB regex conditions: the condition holds when any expression matches the whole host name,
         * value of the header or request path (not its query string). Expressions are compiled once
         * per rule chain; one that does not compile never matches.
         */
        private boolean matchesRegex(RuleCondition condition, String value) {
            List<Compiled> patterns = regexes.computeIfAbsent(condition,
                    c -> compileRegexes(c.regexValues(), c.getField()));
            return pathRegexMatches(patterns, value);
        }

        boolean matches(HttpServerRequest req, SocketAddress source) {
            if (rule.isDefault()) {
                return true;
            }
            for (RuleCondition condition : rule.getConditions()) {
                if (!matchesCondition(condition, req, source)) {
                    return false;
                }
            }
            return true;
        }

        private boolean matchesCondition(RuleCondition condition, HttpServerRequest req, SocketAddress source) {
            return switch (condition.getField()) {
                case "host-header" -> matchesHost(condition, normalizeHost(RequestHost.of(req)));
                case "path-pattern" -> {
                    // "The rule evaluation is performed only after URI normalization occurs."
                    // (rule-condition-types.html); the target still gets the path as it was sent.
                    String path = UriPaths.normalized(req.path());
                    if (!condition.getPathPatternRegexValues().isEmpty()) {
                        yield matchesRegex(condition, path);
                    }
                    List<String> patterns = condition.getPathPatternValues().isEmpty()
                            ? condition.getValues()
                            : condition.getPathPatternValues();
                    yield patterns.stream().anyMatch(p -> globMatches(p, path, 0));
                }
                case "http-header" -> {
                    String headerName = condition.getHttpHeaderName();
                    if (headerName == null) {
                        yield false;
                    }
                    yield req.headers().getAll(headerName).stream().anyMatch(value ->
                            condition.getHttpHeaderRegexValues().isEmpty()
                                    ? condition.getHttpHeaderValues().stream().anyMatch(p -> globMatches(p, value))
                                    : matchesRegex(condition, value));
                }
                case "http-request-method" -> condition.getHttpMethodValues().contains(req.method().name());
                case "query-string" -> {
                    String queryString = req.query();
                    Map<String, String> queryParams = parseQueryString(queryString);
                    yield condition.getQueryStringValues().stream().anyMatch(pair -> {
                        String key = pair.getKey();
                        String valuePattern = pair.getValue();
                        if (key == null) {
                            return queryParams.values().stream().anyMatch(v -> globMatches(valuePattern, v));
                        }
                        String paramValue = queryParams.get(key);
                        return paramValue != null && globMatches(valuePattern, paramValue);
                    });
                }
                case "source-ip" -> condition.getSourceIpValues().stream().anyMatch(block -> source == null
                        ? CidrCanonicalizer.sameBlock(block, EVERY_IPV4_ADDRESS)
                        : CidrCanonicalizer.contains(block, source.hostAddress()));
                // A stored condition of a field Floci does not know, or of none, tells nothing about the request.
                case null, default -> false;
            };
        }

        private Map<String, String> parseQueryString(String query) {
            Map<String, String> params = new LinkedHashMap<>();
            if (query == null || query.isEmpty()) {
                return params;
            }
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq >= 0) {
                    params.put(pair.substring(0, eq), pair.substring(eq + 1));
                } else {
                    params.put(pair, "");
                }
            }
            return params;
        }
    }
}
