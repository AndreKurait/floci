package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.GrpcContentType;
import io.floci.aws.core.common.GrpcMessages;
import io.floci.aws.core.common.HttpProbes;
import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.concurrent.KeyedWorkQueue;
import io.floci.aws.core.common.concurrent.SocketDeadline;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.elbv2.ElbV2VpcNetworkManager.BackendProxy;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.Startup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

@Startup
@ApplicationScoped
public class ElbV2HealthChecker implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(ElbV2HealthChecker.class);
    private static final int MAX_CONCURRENT_PROBES = 32;

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final Ec2Service ec2Service;
    private final Ec2InstancePorts instancePorts;
    private final ElbV2VpcNetworkManager vpcNetworks;
    private final long maxHealthCheckIntervalMillis;
    private final LongSupplier nanoTime;
    private final DeadlineWaits probeDeadline;
    // ALB encrypts target connections without validating target certificates.
    private final SSLSocketFactory backendTls = HttpProbes.anyCertificate().getSocketFactory();
    private final Set<ProbeIdentity> activeProbes = new HashSet<>();

    // tgArn → (targetKey → TargetState)
    private final Map<String, Map<String, TargetState>> states = new ConcurrentHashMap<>();
    private final Map<String, Monitoring> timers = new ConcurrentHashMap<>();
    private final Semaphore probeSlots = new Semaphore(MAX_CONCURRENT_PROBES);
    private final KeyedWorkQueue<ProbeWork> probes = new KeyedWorkQueue<>(
            "elb-health-probe", MAX_CONCURRENT_PROBES, 4096, this::runProbe);

    /** Null in unit tests, which run without security-group enforcement. */
    @Inject
    Instance<SecurityGroupFirewallManager> securityGroupFirewall;

    /** Null in unit tests; only consulted under security-group enforcement. */
    @Inject
    Instance<ElbV2Service> elbV2Service;

    private Set<String> originGroups(String origin) {
        return elbV2Service == null || !elbV2Service.isResolvable() ? Set.of()
                : elbV2Service.get().originSecurityGroups(origin);
    }

    public ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service) {
        this(vertx, config, ec2Service, new Ec2InstancePorts(), null, System::nanoTime, DeadlineWaits.SYSTEM);
    }

    public ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service,
                             Ec2InstancePorts instancePorts) {
        this(vertx, config, ec2Service, instancePorts, null);
    }

    public ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service,
                             ElbV2VpcNetworkManager vpcNetworks) {
        this(vertx, config, ec2Service, new Ec2InstancePorts(), vpcNetworks);
    }

    @Inject
    public ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service,
                             Ec2InstancePorts instancePorts, ElbV2VpcNetworkManager vpcNetworks) {
        this(vertx, config, ec2Service, instancePorts, vpcNetworks, System::nanoTime, DeadlineWaits.SYSTEM);
    }

    ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service, LongSupplier nanoTime) {
        this(vertx, config, ec2Service, new Ec2InstancePorts(), null, nanoTime, DeadlineWaits.SYSTEM);
    }

    /** The probe cadence and each probe's timeout are both counted on {@code waits}. */
    ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service, DeadlineWaits waits) {
        this(vertx, config, ec2Service, new Ec2InstancePorts(), null, waits::nanoTime, waits);
    }

    private ElbV2HealthChecker(Vertx vertx, EmulatorConfig config, Ec2Service ec2Service,
                              Ec2InstancePorts instancePorts, ElbV2VpcNetworkManager vpcNetworks,
                              LongSupplier nanoTime, DeadlineWaits probeDeadline) {
        this.vertx = vertx;
        this.config = config;
        this.ec2Service = ec2Service;
        this.instancePorts = instancePorts;
        this.vpcNetworks = vpcNetworks;
        this.nanoTime = nanoTime;
        this.probeDeadline = probeDeadline;
        maxHealthCheckIntervalMillis = config.services().elbv2().maxHealthCheckIntervalMillis();
        if (maxHealthCheckIntervalMillis < 0) {
            throw new IllegalArgumentException(
                    "floci.services.elbv2.max-health-check-interval-millis must not be negative");
        }
    }

    public static int effectivePort(TargetDescription target, TargetGroup tg) {
        if (target.getPort() != null) {
            return target.getPort();
        }
        if (tg.getPort() != null) {
            return tg.getPort();
        }
        return 80;
    }

    /**
     * Whether {@code a} and {@code b} are the same registration in {@code tg}: the same Id on the same
     * effective port, which is how RegisterTargets and DeregisterTargets tell registrations apart.
     */
    public static boolean sameTarget(TargetDescription a, TargetDescription b, TargetGroup tg) {
        return Objects.equals(a.getId(), b.getId()) && effectivePort(a, tg) == effectivePort(b, tg);
    }

    public synchronized void startMonitoring(TargetGroup tg) {
        if (config.services().elbv2().mock() || "lambda".equals(tg.getTargetType())) {
            return;
        }
        String tgArn = tg.getTargetGroupArn();
        long intervalMs = effectiveIntervalMillis(tg);
        Map<String, TargetState> targets = states.computeIfAbsent(tgArn, k -> new ConcurrentHashMap<>());
        ProbeSettings settings = ProbeSettings.of(tg);
        Monitoring previous = timers.get(tgArn);
        if (previous != null && previous.intervalMillis() == intervalMs
                && previous.settings().equals(settings) && previous.group() == tg) {
            return;
        }
        long timerId;
        if (previous != null && previous.intervalMillis() == intervalMs) {
            timerId = previous.timerId();
        } else {
            timerId = vertx.setPeriodic(intervalMs, id -> probeAll(tgArn, id));
            if (previous != null) {
                vertx.cancelTimer(previous.timerId());
            }
            targets.values().forEach(state -> state.hasProbeDeadline = false);
        }
        timers.put(tgArn, new Monitoring(timerId, intervalMs, tg, settings));
    }

    private long effectiveIntervalMillis(TargetGroup group) {
        long interval = groupIntervalSeconds(group) * 1000L;
        if (interval <= 0) {
            throw new IllegalArgumentException("The target group health-check interval must be positive");
        }
        return maxHealthCheckIntervalMillis > 0 ? Math.min(interval, maxHealthCheckIntervalMillis) : interval;
    }

    private static int groupIntervalSeconds(TargetGroup group) {
        return group.getHealthCheckIntervalSeconds() != null ? group.getHealthCheckIntervalSeconds() : 30;
    }

    public synchronized void stopMonitoring(String tgArn) {
        Monitoring monitoring = timers.remove(tgArn);
        if (monitoring != null) {
            vertx.cancelTimer(monitoring.timerId());
        }
        states.remove(tgArn);
    }

    public synchronized void clear() {
        timers.values().forEach(monitoring -> vertx.cancelTimer(monitoring.timerId()));
        timers.clear();
        states.clear();
    }

    /** Ends the health checks of the account's target groups and forgets what they found. */
    @Override
    public synchronized void purgeAccount(String accountId) {
        Stream.concat(timers.keySet().stream(), states.keySet().stream())
                .filter(group -> accountId.equals(AwsArnUtils.accountOrDefault(group, null))).distinct().toList()
                .forEach(this::stopMonitoring);
    }

    @PreDestroy
    void shutdown() {
        clear();
        probes.close();
    }

    public synchronized void addTargets(String tgArn, List<TargetDescription> targets, TargetGroup tg) {
        if (config.services().elbv2().mock()) {
            return;
        }
        Map<String, TargetState> tgStates = states.computeIfAbsent(tgArn, k -> new ConcurrentHashMap<>());
        Map<String, TargetState> registered = new HashMap<>();
        for (TargetDescription target : targets) {
            String key = stateKey(target.getId(), effectivePort(target, tg));
            TargetState state = new TargetState();
            if (tgStates.putIfAbsent(key, state) == null) {
                registered.put(key, state);
            }
        }
        if (!registered.isEmpty() && Boolean.TRUE.equals(tg.getHealthCheckEnabled())) {
            vertx.setTimer(1, ignored -> probeTargets(tgArn, tg, registered, true));
        }
    }

    public synchronized void removeTargets(String tgArn, List<TargetDescription> targets, TargetGroup tg) {
        Map<String, TargetState> tgStates = states.get(tgArn);
        if (tgStates == null) {
            return;
        }
        for (TargetDescription t : targets) {
            int port = effectivePort(t, tg);
            tgStates.remove(stateKey(t.getId(), port));
        }
    }

    public String getState(String tgArn, String targetId, int port) {
        return getHealth(tgArn, targetId, port).state();
    }

    public TargetHealthStatus getHealth(String tgArn, String targetId, int port) {
        Map<String, TargetState> tgStates = states.get(tgArn);
        if (tgStates == null) {
            return TargetHealthStatus.registrationInProgress();
        }
        TargetState s = tgStates.get(stateKey(targetId, port));
        if (s == null) {
            return TargetHealthStatus.registrationInProgress();
        }
        return s.health;
    }

    public boolean isHealthy(String tgArn, TargetDescription target, int port) {
        return "healthy".equals(getState(tgArn, target.getId(), port));
    }

    /**
     * Whether the target has failed its checks for as long as its group asks before a target is unhealthy: at least
     * {@code UnhealthyThresholdCount} probes in a row, over {@code UnhealthyThresholdCount} times the group's own
     * {@code HealthCheckIntervalSeconds}. {@code max-health-check-interval-millis} speeds the probes up, and with them
     * the state {@link #getHealth} reports once a target has been healthy, so one that fails reads {@code unhealthy}
     * before it would on AWS.
     */
    public synchronized boolean failedForGroupInterval(String tgArn, TargetGroup group, String targetId, int port) {
        Map<String, TargetState> targets = states.get(tgArn);
        TargetState state = targets == null ? null : targets.get(stateKey(targetId, port));
        return state != null && failedForGroupInterval(state, group);
    }

    private boolean failedForGroupInterval(TargetState state, TargetGroup group) {
        int threshold = ProbeSettings.of(group).unhealthyThreshold();
        return state.consecutiveFailures >= threshold
                && nanoTime.getAsLong() - state.failingSinceNanos
                        >= TimeUnit.SECONDS.toNanos((long) threshold * groupIntervalSeconds(group));
    }

    /** Probe queue counters; a probe is counted as completed only after its result was published or dropped. */
    KeyedWorkQueue.Snapshot probeSnapshot() {
        return probes.snapshot();
    }

    private synchronized void probeAll(String tgArn, long timerId) {
        Monitoring monitoring = timers.get(tgArn);
        Map<String, TargetState> targets = states.get(tgArn);
        if (monitoring != null && monitoring.timerId() == timerId && targets != null) {
            probeTargets(tgArn, monitoring.group(), targets, true);
        }
    }

    synchronized void probeAll(String tgArn, TargetGroup group) {
        Map<String, TargetState> targets = states.get(tgArn);
        if (targets != null) {
            probeTargets(tgArn, group, targets, false);
        }
    }

    private synchronized void probeTargets(String tgArn, TargetGroup tg, Map<String, TargetState> selected,
                                           boolean respectInterval) {
        Map<String, TargetState> targets = states.get(tgArn);
        if (targets == null || !Boolean.TRUE.equals(tg.getHealthCheckEnabled())) {
            return;
        }
        for (Map.Entry<String, TargetState> entry : selected.entrySet()) {
            String key = entry.getKey();
            TargetState state = entry.getValue();
            if (targets.get(key) != state || state.inFlight || state.workerRunning
                    || activeProbes.contains(new ProbeIdentity(tgArn, key))) {
                continue;
            }
            if (respectInterval && state.hasProbeDeadline && nanoTime.getAsLong() - state.nextProbeNanos < 0) {
                continue;
            }
            // Split at the last colon so IPv6 literals remain intact.
            int separator = key.lastIndexOf(':');
            if (separator < 0) {
                continue;
            }
            String targetId = key.substring(0, separator);
            int port = Integer.parseInt(key.substring(separator + 1));
            state.inFlight = true;
            ProbeWork work = new ProbeWork(tgArn, key, targetId, port, tg, state,
                    timers.get(tgArn), ProbeSettings.of(tg));
            if (!probes.submit(work)) {
                state.inFlight = false;
            }
        }
    }

    private boolean current(ProbeWork work) {
        Map<String, TargetState> targets = states.get(work.groupArn());
        return targets != null && targets.get(work.key()) == work.state()
                && timers.get(work.groupArn()) == work.monitoring()
                && work.settings().equals(ProbeSettings.of(work.group()));
    }

    private void runProbe(ProbeWork work) {
        TargetState state = work.state();
        ProbeIdentity identity = new ProbeIdentity(work.groupArn(), work.key());
        try {
            synchronized (this) {
                if (!current(work) || activeProbes.contains(identity)) {
                    return;
                }
                long interval = TimeUnit.MILLISECONDS.toNanos(work.monitoring() != null
                        ? work.monitoring().intervalMillis() : effectiveIntervalMillis(work.group()));
                if (!probeSlots.tryAcquire()) {
                    return;
                }
                activeProbes.add(identity);
                state.workerRunning = true;
                long now = nanoTime.getAsLong();
                // Retain the cadence across worker jitter instead of delaying every following timer tick.
                state.nextProbeNanos = state.hasProbeDeadline
                        ? state.nextProbeNanos + Math.max(1, (now - state.nextProbeNanos) / interval + 1) * interval
                        : now + interval;
                state.hasProbeDeadline = true;
            }
            int statusCode = 0;
            Exception failure = null;
            try {
                statusCode = SocketDeadline.call(work.settings().timeout(), () -> {
                    String origin = ElbV2TargetResolver.healthCheckOrigin(work.group());
                    int probePort = healthCheckPort(work.group(), work.port());
                    Set<String> groups = originGroups(origin);
                    boolean nativeNlb = vpcNetworks != null && vpcNetworks.enabled()
                            && ElbV2VpcNetworkManager.nodesConnect(origin, work.group());
                    BackendProxy proxy = vpcNetworks == null ? BackendProxy.DIRECT : nativeNlb
                            ? vpcNetworks.healthProbeProxy(work.group(), origin) : vpcNetworks.proxy(work.group());
                    Ec2InstancePorts.Endpoint endpoint = nativeNlb
                            ? ElbV2TargetResolver.fromNode(ec2Service, instancePorts, work.group(), work.targetId(),
                                    probePort)
                            : ElbV2TargetResolver.resolve(ec2Service, instancePorts, securityGroupFirewall,
                                    work.group(), work.targetId(), probePort, origin, groups);
                    if (!"TCP".equals(work.settings().protocol()) && ElbV2ProtocolVersions.sendsHttp2(work.group())) {
                        return probeHttp2Once(endpoint.host(), endpoint.port(), work.settings().path(),
                                work.settings().protocol(), proxy, ElbV2ProtocolVersions.servesGrpc(work.group()));
                    }
                    return probeOnce(endpoint.host(), endpoint.port(),
                            work.settings().path(), work.settings().timeout(), work.settings().protocol(),
                            proxy.javaProxy(), ElbV2ProxyProtocol.enabled(work.group()));
                }, () -> {
                    synchronized (this) {
                        state.workerRunning = false;
                        activeProbes.remove(identity);
                        probeSlots.release();
                        Map<String, TargetState> targets = states.get(work.groupArn());
                        TargetState replacement = targets != null ? targets.get(work.key()) : null;
                        Monitoring monitoring = timers.get(work.groupArn());
                        if (replacement != null && replacement != state && monitoring != null) {
                            probeTargets(work.groupArn(), monitoring.group(),
                                    Map.of(work.key(), replacement), true);
                        }
                    }
                }, probeDeadline);
            } catch (IOException | RuntimeException error) {
                failure = error;
            }
            synchronized (this) {
                if (!current(work)) {
                    return;
                }
                applyResult(state, work.group(), work.settings(), statusCode, failure);
            }
        } finally {
            synchronized (this) {
                state.inFlight = false;
            }
        }
    }

    private void applyResult(TargetState state, TargetGroup group, ProbeSettings settings, int statusCode,
                             Exception failure) {
        if (failure == null && ("TCP".equals(settings.protocol())
                || matchesStatusCode(statusCode, settings.matcher()))) {
            state.consecutiveFailures = 0;
            state.consecutiveSuccesses++;
            boolean initialApplicationTarget = "initial".equals(state.health.state())
                    && ("HTTP".equals(settings.targetProtocol()) || "HTTPS".equals(settings.targetProtocol())
                    || "lambda".equals(settings.targetType()));
            if (initialApplicationTarget || state.consecutiveSuccesses >= settings.healthyThreshold()) {
                state.health = new TargetHealthStatus("healthy", null, null);
            } else if ("initial".equals(state.health.state())) {
                state.health = new TargetHealthStatus("initial", "Elb.InitialHealthChecking",
                        "Initial health checks in progress");
            }
        } else {
            state.consecutiveSuccesses = 0;
            if (state.consecutiveFailures++ == 0) {
                state.failingSinceNanos = nanoTime.getAsLong();
            }
            // A starting target that fails probes which come more often than its group asks is not unhealthy yet: at
            // the group's own pace it may well pass before, and from unhealthy it would have to pass several in a row.
            boolean mayStillBeStarting = "initial".equals(state.health.state())
                    && effectiveIntervalMillis(group) < groupIntervalSeconds(group) * 1000L
                    && !failedForGroupInterval(state, group);
            if (state.consecutiveFailures >= settings.unhealthyThreshold() && !mayStillBeStarting) {
                if (failure == null) {
                    state.health = new TargetHealthStatus("unhealthy", "Target.ResponseCodeMismatch",
                            "Health checks failed with these codes: [" + statusCode + "]");
                } else if (isTimeout(failure)) {
                    state.health = new TargetHealthStatus("unhealthy", "Target.Timeout", "Request timed out");
                } else {
                    state.health = new TargetHealthStatus("unhealthy", "Target.FailedHealthChecks", "Health checks failed");
                }
            }
        }
    }

    private record Monitoring(long timerId, long intervalMillis, TargetGroup group, ProbeSettings settings) {}

    private record ProbeIdentity(String groupArn, String targetKey) {}

    private record ProbeWork(String groupArn, String key, String targetId, int port, TargetGroup group,
                             TargetState state, Monitoring monitoring, ProbeSettings settings) {}

    private record ProbeSettings(String path, String matcher, String port, String protocol, boolean enabled,
                                 int timeout, int healthyThreshold, int unhealthyThreshold,
                                 String targetProtocol, String targetType) {
        static ProbeSettings of(TargetGroup group) {
            return new ProbeSettings(group.getHealthCheckPath() != null ? group.getHealthCheckPath() : "/",
                    ElbV2ProtocolVersions.servesGrpc(group) ? ElbV2Service.effectiveGrpcMatcher(group)
                            : group.getMatcher() != null ? group.getMatcher() : "200", group.getHealthCheckPort(),
                    group.getHealthCheckProtocol(), Boolean.TRUE.equals(group.getHealthCheckEnabled()),
                    group.getHealthCheckTimeoutSeconds() != null ? group.getHealthCheckTimeoutSeconds() : 5,
                    group.getHealthyThresholdCount() != null ? group.getHealthyThresholdCount() : 5,
                    group.getUnhealthyThresholdCount() != null ? group.getUnhealthyThresholdCount() : 2,
                    group.getProtocol(), group.getTargetType());
        }
    }

    private int probeOnce(String host, int port, String path, int timeoutSeconds, String protocol,
                          Proxy proxy, boolean proxyProtocol) throws IOException {
        if ("TCP".equals(protocol) || proxyProtocol) {
            try (Socket socket = new Socket(proxy)) {
                socket.connect(new InetSocketAddress(ElbV2TargetResolver.resolveCheckedAddress(host), port),
                        timeoutSeconds * 1000);
                if (proxyProtocol) {
                    socket.getOutputStream().write(ElbV2ProxyProtocol.healthCheck());
                }
                return "TCP".equals(protocol) ? 200 : statusOf(socket, host, port, path, timeoutSeconds, protocol);
            }
        }
        String scheme = "HTTPS".equals(protocol) ? "https" : "http";
        URL url = new URL(scheme, ElbV2TargetResolver.resolveCheckedAddress(host), port, path);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection(proxy);
        if (conn instanceof HttpsURLConnection https) {
            https.setSSLSocketFactory(backendTls);
            https.setHostnameVerifier((hostname, session) -> true);
        }
        conn.setConnectTimeout(timeoutSeconds * 1000);
        conn.setReadTimeout(timeoutSeconds * 1000);
        conn.setRequestMethod("GET");
        conn.setInstanceFollowRedirects(false);
        try {
            conn.connect();
            return conn.getResponseCode();
        } finally {
            conn.disconnect();
        }
    }

    /** The status of a GET on an open connection. The JDK's client opens its own and lets nothing stand before its request. */
    private int statusOf(Socket socket, String host, int port, String path, int timeoutSeconds, String protocol)
            throws IOException {
        socket.setSoTimeout(timeoutSeconds * 1000);
        Socket exchange = "HTTPS".equals(protocol) ? backendTls.createSocket(socket, host, port, true) : socket;
        exchange.getOutputStream().write(("GET " + path + " HTTP/1.1\r\nHost: " + host + ":" + port
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        String status = new BufferedReader(new InputStreamReader(exchange.getInputStream(), StandardCharsets.US_ASCII))
                .readLine();
        if (status == null || !status.matches("HTTP/1\\.[01] \\d{3}( .*)?")) {
            throw new IOException("The target answered without an HTTP status: " + status);
        }
        return Integer.parseInt(status.substring(9, 12));
    }

    /**
     * The status of a GET over HTTP/2, or, for a gRPC target, the gRPC status of a call with an empty message. The
     * caller's deadline interrupts the wait, which closes the connection.
     */
    private int probeHttp2Once(String host, int port, String path, String protocol, BackendProxy proxy, boolean grpc)
            throws Exception {
        RequestOptions target = new RequestOptions()
                .setProxyOptions(proxy.vertxProxy())
                .setSsl("HTTPS".equals(protocol))
                .setHost(ElbV2TargetResolver.resolveCheckedAddress(host))
                .setPort(port)
                .setURI(path)
                .setMethod(grpc ? HttpMethod.POST : HttpMethod.GET);
        HttpClient client = vertx.createHttpClient(ElbV2Http2Targets.clientOptions());
        try {
            return client.request(target)
                    .compose(request -> grpc ? callGrpc(request) : request.send().map(HttpClientResponse::statusCode))
                    .toCompletionStage().toCompletableFuture().get();
        } finally {
            client.close();
        }
    }

    private static Future<Integer> callGrpc(HttpClientRequest request) {
        return request.putHeader("Content-Type", GrpcContentType.VALUE)
                .putHeader("TE", "trailers")
                .send(GrpcMessages.empty())
                .compose(response -> response.end().map(ignored -> grpcStatus(response)));
    }

    /** The call's status, in the trailers or, when the target ended the call at once, in the headers. */
    private static int grpcStatus(HttpClientResponse response) {
        String status = response.getTrailer("grpc-status");
        if (status == null) {
            status = response.getHeader("grpc-status");
        }
        if (status == null) {
            throw new IllegalStateException("The target answered HTTP " + response.statusCode() + " and no gRPC status");
        }
        return Integer.parseInt(status.trim());
    }

    /**
     * AWS probes {@code HealthCheckPort} when it is a number and the target's own port when it is
     * {@code traffic-port} or unset. Health state stays keyed by the traffic port either way.
     * A stored value that is not a valid port, which the API accepted before it validated the
     * field, keeps probing the traffic port as before.
     */
    static int healthCheckPort(TargetGroup tg, int trafficPort) {
        String configured = tg.getHealthCheckPort();
        if (configured == null || configured.isBlank() || "traffic-port".equals(configured)) {
            return trafficPort;
        }
        Integer port = parsePort(configured);
        if (port == null) {
            LOG.debugv("Target group {0} has invalid HealthCheckPort {1}; probing traffic port {2}",
                    tg.getTargetGroupArn(), configured, trafficPort);
            return trafficPort;
        }
        return port;
    }

    /** Returns the port number {@code value} names, or null when it is not a port from 1 to 65535. */
    static Integer parsePort(String value) {
        try {
            int port = Integer.parseInt(value.trim());
            return port >= 1 && port <= 65535 ? port : null;
        } catch (NumberFormatException ignored) {
            // Not a number: the caller treats it the same as an out-of-range port.
            return null;
        }
    }

    /** Whether {@code matcher}, a list of codes and ranges such as {@code 200,300-302}, holds {@code code}. */
    static boolean matchesStatusCode(int code, String matcher) {
        return Arrays.stream(matcher.split(",")).anyMatch(entry -> {
            String[] range = entry.split("-", 2);
            try {
                int low = Integer.parseInt(range[0].trim());
                int high = range.length == 1 ? low : Integer.parseInt(range[1].trim());
                return code >= low && code <= high;
            } catch (NumberFormatException e) {
                LOG.debugv("Health check matcher {0} holds {1}, which is neither a code nor a range", matcher, entry);
                return false;
            }
        });
    }

    private static boolean isTimeout(Throwable err) {
        Throwable current = err;
        while (current != null) {
            if (current instanceof SocketTimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String stateKey(String targetId, int port) {
        return targetId + ":" + port;
    }

    public record TargetHealthStatus(String state, String reason, String description) {
        private static TargetHealthStatus registrationInProgress() {
            return new TargetHealthStatus(
                    "initial",
                    "Elb.RegistrationInProgress",
                    "Target registration is in progress");
        }
    }

    private static class TargetState {
        boolean inFlight;
        boolean workerRunning;
        boolean hasProbeDeadline;
        long nextProbeNanos;
        volatile TargetHealthStatus health = TargetHealthStatus.registrationInProgress();
        int consecutiveSuccesses;
        int consecutiveFailures;
        long failingSinceNanos;
    }
}
