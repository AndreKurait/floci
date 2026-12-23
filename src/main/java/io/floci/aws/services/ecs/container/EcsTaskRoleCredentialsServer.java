package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.NetworksUnreadable;
import io.floci.aws.core.common.docker.RetryTimer;
import io.floci.aws.services.ecs.EcsTaskMetadataController;
import io.floci.aws.services.ecs.EcsTaskMetadataV2;
import io.floci.aws.services.ecs.EcsTaskMetadataV3Controller;
import io.floci.aws.services.iam.model.SessionCredential;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Serves the AWS container-credentials wire contract that
 * {@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI} points at: {@code GET /v2/credentials/<id>}
 * returning {@code RoleArn}/{@code AccessKeyId}/{@code SecretAccessKey}/{@code Token}/
 * {@code Expiration}.
 *
 * <p>Bound to a normal Floci-host port, not to 169.254.170.2: the AWS SDK hardcodes that address
 * (it is not configurable, unlike EC2's {@code AWS_EC2_METADATA_SERVICE_ENDPOINT}), and nothing in
 * Floci's own process can bind an address it does not otherwise own on a task's Docker network.
 * {@link EcsCredentialsProxy} is what actually holds 169.254.170.2, one small proxy container per
 * ECS network, forwarding here over {@code host.docker.internal}. It listens only where those proxies
 * forward to, which {@link EcsTaskRoleCredentialsBindAddresses} chooses: it has no authentication of its
 * own, so natively it never listens on every address of the host.
 *
 * <p>It serves a CodeBuild build its project's service role the same way, and a build's need starts
 * it whether or not ECS task-role credentials are enabled.
 *
 * <p>It also serves the task metadata endpoint's {@code /v3} and {@code /v4} paths, which AWS serves on
 * the same address. A task that reaches 169.254.170.2 is pointed here for its metadata, as on AWS, so
 * a task whose route table has no path to Floci's own API, such as one in an isolated subnet under VPC
 * routing, still reads it. On the Docker bridge side it answers only a source on a Docker network or this
 * host ({@link HostListenerAddresses}).
 *
 * <p>Version 2 of the endpoint tells the task by the address of the client, which behind a proxy only the proxy knows.
 * So the proxies connect to a second port, where a PROXY preface names their client. It serves the same as the first,
 * and version 2 as well, to a connection that comes from one of the proxies: another could name any client.
 *
 * <p>Tasks on an EC2 instance that mount the instance's Docker socket get their answers from here as well
 * ({@link EcsInstanceDockerView}).
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsServer {

    private static final Logger LOG = Logger.getLogger(EcsTaskRoleCredentialsServer.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);
    private static final ObjectMapper METADATA_MAPPER = JacksonConfig.jsonMapper();

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final EcsTaskRoleCredentials credentials;
    /** Looked up when a request arrives: the metadata controllers depend on the ECS beans that start this server. */
    private final Instance<EcsTaskMetadataController> metadataV4;
    private final Instance<EcsTaskMetadataV3Controller> metadataV3;
    /** Which connections every listener serves: on the bridge side, those from a Docker network or this host. */
    private final ConnectionAdmission admission;
    /** The listeners, on the addresses {@link EcsTaskRoleCredentialsBindAddresses} gives and following them. */
    private final NetworkListeners listeners;
    /** The proxies' listeners on the same addresses, whose connections begin with a PROXY preface. */
    private final NetworkListeners proxied;
    /** Tells the containers that connect; null outside CDI. */
    private final HostListenerAddresses hostListeners;

    /** Answers on the Docker sockets of EC2 instances; null outside CDI. */
    @Inject
    EcsInstanceDockerView dockerView;

    /** Version 2 of the task metadata, looked up as the other versions are; null outside CDI. */
    @Inject
    Instance<EcsTaskMetadataV2> metadataV2;

    /** The proxies, which say whom they connect for; null outside CDI, where no second port is opened. */
    @Inject
    EcsCredentialsProxy proxy;

    /** The start in progress or done, so that a start during another's waits on it; guarded by this monitor. */
    private CompletableFuture<Void> listening;

    @Inject
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        Instance<EcsTaskMetadataController> metadataV4,
                                        Instance<EcsTaskMetadataV3Controller> metadataV3,
                                        EcsTaskRoleCredentialsBindAddresses bindAddresses,
                                        HostListenerAddresses hostListeners) {
        this(vertx, config, credentials, metadataV4, metadataV3, bindAddresses, hostListeners, null);
    }

    /** A server outside CDI, listening where {@link EcsTaskRoleCredentialsBindAddresses} says for this host. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        Instance<EcsTaskMetadataController> metadataV4,
                                        Instance<EcsTaskMetadataV3Controller> metadataV3) {
        this(vertx, config, credentials, metadataV4, metadataV3,
                EcsTaskRoleCredentialsBindAddresses.forThisHost(config), null, null);
    }

    /** A credentials-only server on {@code bindAddresses} that admits every connection and serves no task metadata. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        EcsTaskRoleCredentialsBindAddresses bindAddresses) {
        this(vertx, config, credentials, bindAddresses, null);
    }

    /** A credentials-only server outside CDI, which serves no task metadata. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials) {
        this(vertx, config, credentials, null, null, EcsTaskRoleCredentialsBindAddresses.forThisHost(config), null,
                null);
    }

    /** {@code retryTimer} schedules the retries of a failed read of Floci's networks; null means Vert.x timers. */
    EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                 EcsTaskRoleCredentialsBindAddresses bindAddresses, RetryTimer retryTimer) {
        this(vertx, config, credentials, null, null, bindAddresses, null, retryTimer);
    }

    /**
     * {@code hostListeners}, when set, puts the bridge-side addresses the server is given on the bridge side and
     * admits connections there; null admits every connection, as for a server outside CDI.
     */
    EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                 Instance<EcsTaskMetadataController> metadataV4,
                                 Instance<EcsTaskMetadataV3Controller> metadataV3,
                                 EcsTaskRoleCredentialsBindAddresses bindAddresses,
                                 HostListenerAddresses hostListeners, RetryTimer retryTimer) {
        this.vertx = vertx;
        this.config = config;
        this.credentials = credentials;
        this.metadataV4 = metadataV4;
        this.metadataV3 = metadataV3;
        this.hostListeners = hostListeners;
        this.admission = hostListeners == null ? ConnectionAdmission.ALL : hostListeners;
        Supplier<List<String>> addresses = guarded(config, hostListeners, bindAddresses::resolve);
        this.listeners = new NetworkListeners(vertx, "ECS task-role credentials server", addresses,
                bindAddresses::membershipSource, retryTimer);
        this.proxied = new NetworkListeners(vertx, "ECS task-role credentials server for its proxies", addresses,
                bindAddresses::membershipSource, retryTimer,
                () -> vertx.createHttpServer(new HttpServerOptions().setUseProxyProtocol(true)));
    }

    /**
     * {@code addresses}, each put on the bridge side when it is the {@code docker0} address or one of Floci's own
     * Docker network addresses, also those an unreadable read still gives. A configured host is the operator's
     * choice, and is left alone.
     */
    private static Supplier<List<String>> guarded(EmulatorConfig config, HostListenerAddresses hostListeners,
                                                  Supplier<List<String>> addresses) {
        if (hostListeners == null) {
            return addresses;
        }
        return () -> {
            boolean configured = config.services().ecs().taskRoleCredentials().host()
                    .map(String::strip).filter(host -> !host.isEmpty()).isPresent();
            try {
                List<String> resolved = addresses.get();
                if (!configured) {
                    resolved.forEach(hostListeners::guardBridgeSideIfBridge);
                }
                return resolved;
            } catch (NetworksUnreadable e) {
                e.addresses().forEach(hostListeners::guardBridgeSideIfBridge);
                throw e;
            }
        };
    }

    /**
     * Listens on each address {@link EcsTaskRoleCredentialsBindAddresses} gives, and follows Floci's Docker networks
     * where those addresses do ({@link NetworkListeners}). Completes when every listener listens, also when Docker
     * cannot list Floci's networks yet, which are then read again until it can. Completes exceptionally when the
     * addresses cannot be chosen or one cannot be bound, once every listener is closed, so the next start binds them
     * all again; a start until then waits on the failing one. The proxies' port alone fails no start: its listeners log
     * what they cannot open and try again, and a proxy that does not reach them connects to the first port.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        // Set before the listeners start: a bind that has already failed completes on this thread.
        listening = future;
        EmulatorConfig.EcsTaskRoleCredentialsConfig settings = config.services().ecs().taskRoleCredentials();
        CompletableFuture<Void> second = CompletableFuture.completedFuture(null);
        if (proxy != null) {
            Router router = router(ConnectionAdmission.prefacedRouting(vertx, admission));
            router.get(proxy.probePath()).handler(ctx -> ctx.response().setStatusCode(204).end());
            addVersion2Routes(router);
            second = proxied.start(router, settings.proxiedPort()).exceptionally(failure -> null);
        }
        listeners.start(router(ConnectionAdmission.routing(vertx, admission)), settings.port())
                .thenCombine(second, (opened, alsoOpened) -> opened).whenComplete((ok, failure) -> {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            if (cause == null || cause instanceof NetworksUnreadable) {
                future.complete(null);
                return;
            }
            LOG.warnv("ECS task-role credentials server failed to start: {0}", cause.getMessage());
            // A start meanwhile waits on this one, so it cannot open listeners this cleanup would close.
            CompletableFuture.allOf(listeners.stop(), proxied.stop()).whenComplete((closed, ignored) -> {
                synchronized (this) {
                    if (listening == future) {
                        listening = null;
                    }
                }
                future.completeExceptionally(cause);
            });
        });
        return future;
    }

    /** What both ports serve, to the requests {@code admitted} lets through. */
    private Router router(Handler<RoutingContext> admitted) {
        Router router = Router.router(vertx);
        // First: the routes after it see only the requests a bridge-side listener admits.
        router.route().handler(admitted);
        router.get("/v2/credentials/:id").blockingHandler(this::handleCredentials);
        addMetadataRoutes(router);
        if (dockerView != null) {
            router.route(EcsInstanceDockerView.PATH + ":id/*").blockingHandler(dockerView::handle, false);
        }
        return router;
    }

    /**
     * Whether the server was started: by Floci's start with ECS task-role credentials on, or by the
     * first CodeBuild build that needed it.
     */
    public synchronized boolean isRunning() {
        return listening != null;
    }

    /** The addresses the server listens on or is opening a listener on. */
    Set<String> listenAddresses() {
        return listeners.addresses();
    }

    public synchronized void stop() {
        listening = null;
        listeners.stop();
        proxied.stop();
    }

    private void addMetadataRoutes(Router router) {
        if (metadataV4 != null && metadataV4.isResolvable()) {
            metadataRoute(router, "/v4/:id", id -> metadataV4.get().container(id));
            metadataRoute(router, "/v4/:id/task", id -> metadataV4.get().task(id));
            metadataRoute(router, "/v4/:id/taskWithTags", id -> metadataV4.get().taskWithTags(id));
            metadataRoute(router, "/v4/:id/stats", id -> metadataV4.get().containerStats(id));
            metadataRoute(router, "/v4/:id/task/stats", id -> metadataV4.get().taskStats(id));
        }
        if (metadataV3 != null && metadataV3.isResolvable()) {
            metadataRoute(router, "/v3/:id", id -> metadataV3.get().container(id));
            metadataRoute(router, "/v3/:id/task", id -> metadataV3.get().task(id));
            metadataRoute(router, "/v3/:id/taskWithTags", id -> metadataV3.get().taskWithTags(id));
            metadataRoute(router, "/v3/:id/stats", id -> metadataV3.get().containerStats(id));
            metadataRoute(router, "/v3/:id/task/stats", id -> metadataV3.get().taskStats(id));
        }
    }

    private static void metadataRoute(Router router, String path, Function<String, Response> handler) {
        router.get(path).blockingHandler(ctx -> serveMetadata(ctx, () -> handler.apply(ctx.pathParam("id"))), false);
    }

    /**
     * Version 2, for the client a proxy names. Any other connection is closed unanswered. {@code taskWithTags} has the
     * path of AWS's guide and the one of the ECS agent's source.
     */
    private void addVersion2Routes(Router router) {
        Handler<RoutingContext> fromAProxy = ConnectionAdmission.prefacedRouting(vertx,
                hostListeners.forContainers(proxy::isProxy));
        version2Route(router, fromAProxy, "/v2/metadata", (client, id) -> metadataV2.get().task(client));
        for (String path : List.of("/v2/metadata/taskWithTags", "/v2/metadataWithTags")) {
            version2Route(router, fromAProxy, path, (client, id) -> metadataV2.get().taskWithTags(client));
        }
        version2Route(router, fromAProxy, "/v2/metadata/:id",
                (client, id) -> metadataV2.get().container(client, id));
        version2Route(router, fromAProxy, "/v2/stats", (client, id) -> metadataV2.get().taskStats(client));
        version2Route(router, fromAProxy, "/v2/stats/:id",
                (client, id) -> metadataV2.get().containerStats(client, id));
    }

    private static void version2Route(Router router, Handler<RoutingContext> admitted, String path,
                                      BiFunction<String, String, Response> document) {
        router.get(path).handler(admitted).blockingHandler(ctx -> serveMetadata(ctx,
                () -> document.apply(ctx.request().remoteAddress().hostAddress(), ctx.pathParam("id"))), false);
    }

    private static void serveMetadata(RoutingContext ctx, Supplier<Response> document) {
        Response response;
        String body;
        try {
            response = document.get();
            Object entity = response.getEntity();
            body = entity == null ? "" : METADATA_MAPPER.writeValueAsString(entity);
        } catch (RuntimeException e) {
            LOG.warnv("Task metadata request {0} failed: {1}", ctx.normalizedPath(), e.getMessage());
            ctx.response().setStatusCode(500).end();
            return;
        }
        ctx.response().setStatusCode(response.getStatus())
                .putHeader("content-type", "application/json; charset=utf-8").end(body);
    }

    private void handleCredentials(RoutingContext ctx) {
        String path = "/v2/credentials/" + ctx.pathParam("id");
        Optional<SessionCredential> session = credentials.resolveByPath(path, Instant.now());
        if (session.isEmpty()) {
            ctx.response().setStatusCode(404).end();
            return;
        }
        ctx.response().putHeader("content-type", "application/json").end(asJson(session.get()));
    }

    /** The session as the container credentials provider of the AWS SDKs reads it. */
    static String asJson(SessionCredential session) {
        return new JsonObject()
                .put("RoleArn", session.getRoleArn())
                .put("AccessKeyId", session.getAccessKeyId())
                .put("SecretAccessKey", session.getSecretAccessKey())
                .put("Token", session.getSessionToken())
                .put("Expiration", ISO.format(session.getExpiration())).encode();
    }
}
