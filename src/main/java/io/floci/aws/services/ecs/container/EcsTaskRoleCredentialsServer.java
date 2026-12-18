package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.ecs.EcsTaskMetadataController;
import io.floci.aws.services.ecs.EcsTaskMetadataV3Controller;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.core.docker.ContainerDetector;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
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
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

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
 * routing, still reads it.
 */
@ApplicationScoped
public class EcsTaskRoleCredentialsServer {

    private static final Logger LOG = Logger.getLogger(EcsTaskRoleCredentialsServer.class);
    /** The first wait before Floci's Docker networks are read again after a failed read; it doubles up to the max. */
    static final long FIRST_RETRY_MILLIS = 1_000;
    private static final long MAX_RETRY_MILLIS = 30_000;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneOffset.UTC);

    private static final ObjectMapper METADATA_MAPPER = JacksonConfig.jsonMapper();

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final EcsTaskRoleCredentials credentials;
    /** Looked up when a request arrives: the metadata controllers depend on the ECS beans that start this server. */
    private final Instance<EcsTaskMetadataController> metadataV4;
    private final Instance<EcsTaskMetadataV3Controller> metadataV3;

    private final EcsTaskRoleCredentialsBindAddresses bindAddresses;

    /** One listener per address; guarded by this server's monitor. */
    private List<HttpServer> httpServers = List.of();
    /** The addresses listened on or being opened; guarded by this server's monitor. */
    private final Set<String> listeningOn = new LinkedHashSet<>();
    /** The routes every listener shares, and their port, once started; guarded by this server's monitor. */
    private Router routes;
    private int listenPort;
    /** The timer of the pending read of Floci's Docker networks, -1 when none is; guarded by this monitor. */
    private long rereadTimer = -1;
    /** The bind in progress or done, so that a start during another's bind waits on that bind. */
    private CompletableFuture<Void> listening;

    @Inject
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        Instance<EcsTaskMetadataController> metadataV4,
                                        Instance<EcsTaskMetadataV3Controller> metadataV3,
                                        EcsTaskRoleCredentialsBindAddresses bindAddresses) {
        this.vertx = vertx;
        this.config = config;
        this.credentials = credentials;
        this.metadataV4 = metadataV4;
        this.metadataV3 = metadataV3;
        this.bindAddresses = bindAddresses;
    }

    /** A server outside CDI, listening where {@link EcsTaskRoleCredentialsBindAddresses} says for this process. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials,
                                        Instance<EcsTaskMetadataController> metadataV4,
                                        Instance<EcsTaskMetadataV3Controller> metadataV3) {
        this(vertx, config, credentials, metadataV4, metadataV3,
                new EcsTaskRoleCredentialsBindAddresses(config, new ContainerDetector(), new DockerBridgeAddress()));
    }

    /** A credentials-only server, which serves no task metadata. */
    public EcsTaskRoleCredentialsServer(Vertx vertx, EmulatorConfig config, EcsTaskRoleCredentials credentials) {
        this(vertx, config, credentials, null, null);
    }

    /**
     * Listens on each address {@link EcsTaskRoleCredentialsBindAddresses} gives. Completes when every one listens,
     * and exceptionally when the addresses cannot be chosen or one cannot be bound, leaving none open. When Docker
     * cannot list Floci's networks yet, it listens on the addresses that do not depend on Docker and reads the
     * networks again after a second, then twice as long each time up to 30 seconds, until Docker answers.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        int port = config.services().ecs().taskRoleCredentials().port();
        List<String> addresses;
        boolean networksUnread = false;
        try {
            addresses = bindAddresses.resolve();
        } catch (HostListenerAddresses.NetworksUnreadable e) {
            LOG.warnv("ECS task-role credentials server cannot read Floci''s Docker networks yet, and reads them"
                    + " again: {0}", e.getMessage());
            addresses = e.addresses();
            networksUnread = true;
        } catch (RuntimeException e) {
            LOG.warnv("ECS task-role credentials server cannot choose its addresses: {0}", e.getMessage());
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();

        Router router = Router.router(vertx);
        router.get("/v2/credentials/:id").blockingHandler(this::handleCredentials);
        addMetadataRoutes(router);
        this.routes = router;
        this.listenPort = port;
        listeningOn.clear();
        listeningOn.addAll(addresses);

        List<HttpServer> servers = new ArrayList<>();
        for (int index = 0; index < addresses.size(); index++) {
            servers.add(vertx.createHttpServer());
        }
        // Recorded before any bind is asked for: Vert.x runs the handler of a bind that has already failed at once,
        // on this thread, and that handler must find this start to release it.
        httpServers = List.copyOf(servers);
        listening = future;
        List<Future<HttpServer>> binds = new ArrayList<>();
        try {
            for (int index = 0; index < addresses.size(); index++) {
                binds.add(servers.get(index)
                        .requestHandler(ConnectionAdmission.requests(vertx, bindAddresses.admission(), router))
                        .listen(port, addresses.get(index)));
            }
        } catch (RuntimeException e) {
            // A bind that cannot even be asked for must not leave this start recorded, with nothing to complete it.
            LOG.warnv("ECS task-role credentials server cannot start: {0}", e.getMessage());
            listening = null;
            httpServers = List.of();
            servers.forEach(HttpServer::close);
            return CompletableFuture.failedFuture(e);
        }
        String listed = String.join(", ", addresses);
        Future.join(binds).onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("ECS task-role credentials server listening on {0} port {1,number,#}", listed, port);
                future.complete(null);
            } else {
                LOG.warnv("ECS task-role credentials server failed to start on {0} port {1,number,#}: {2}",
                        listed, port, result.cause().getMessage());
                // A failed bind leaves nothing behind, so the next start tries every bind again.
                synchronized (this) {
                    if (listening == future) {
                        listening = null;
                        httpServers = List.of();
                    }
                }
                servers.forEach(HttpServer::close);
                future.completeExceptionally(result.cause());
            }
        });
        if (networksUnread) {
            future.thenRun(() -> readNetworksAgainLater(FIRST_RETRY_MILLIS));
        }
        return future;
    }

    /**
     * Reads Floci's Docker networks again after {@code delayMillis}, off the event loop, as Docker calls block; once,
     * however many reads failed meanwhile. A read that succeeds opens a listener on each address the server does not
     * listen on yet; one that fails again waits twice as long, up to {@link #MAX_RETRY_MILLIS}.
     */
    private synchronized void readNetworksAgainLater(long delayMillis) {
        if (rereadTimer != -1 || listening == null) {
            return;
        }
        rereadTimer = vertx.setTimer(delayMillis, id -> vertx.executeBlocking(() -> {
            synchronized (this) {
                rereadTimer = -1;
            }
            readNetworksAgain(delayMillis);
            return null;
        }, false));
    }

    private void readNetworksAgain(long delayMillis) {
        List<String> wanted;
        try {
            wanted = bindAddresses.resolve();
        } catch (HostListenerAddresses.NetworksUnreadable e) {
            LOG.debugv("ECS task-role credentials server still cannot read Floci''s Docker networks: {0}",
                    e.getMessage());
            readNetworksAgainLater(Math.min(delayMillis * 2, MAX_RETRY_MILLIS));
            return;
        } catch (RuntimeException e) {
            LOG.warnv("ECS task-role credentials server cannot choose its addresses: {0}", e.getMessage());
            return;
        }
        synchronized (this) {
            if (listening == null) {
                return;
            }
            for (String address : wanted) {
                if (listeningOn.add(address)) {
                    listenAlsoOn(address);
                }
            }
        }
    }

    /** Opens one more listener, which a failed bind removes again. Holds this server's monitor. */
    private void listenAlsoOn(String address) {
        HttpServer server = vertx.createHttpServer();
        List<HttpServer> servers = new ArrayList<>(httpServers);
        servers.add(server);
        httpServers = List.copyOf(servers);
        int port = listenPort;
        server.requestHandler(ConnectionAdmission.requests(vertx, bindAddresses.admission(), routes))
                .listen(port, address).onComplete(result -> {
                    if (result.succeeded()) {
                        LOG.infov("ECS task-role credentials server also listening on {0} port {1,number,#}",
                                address, port);
                        return;
                    }
                    LOG.warnv("ECS task-role credentials server failed to listen on {0} port {1,number,#}: {2}",
                            address, port, result.cause().getMessage());
                    synchronized (this) {
                        listeningOn.remove(address);
                        List<HttpServer> remaining = new ArrayList<>(httpServers);
                        remaining.remove(server);
                        httpServers = List.copyOf(remaining);
                    }
                    server.close();
                });
    }

    /**
     * Whether the server was started: by Floci's start with ECS task-role credentials on, or by the
     * first CodeBuild build that needed it.
     */
    public synchronized boolean isRunning() {
        return !httpServers.isEmpty();
    }

    public synchronized void stop() {
        if (rereadTimer != -1) {
            vertx.cancelTimer(rereadTimer);
            rereadTimer = -1;
        }
        httpServers.forEach(HttpServer::close);
        httpServers = List.of();
        listeningOn.clear();
        listening = null;
    }

    /**
     * The task metadata paths, answered by the same controllers as on Floci's own port. Unordered: a lookup for a
     * container whose task is still launching waits for it, and must not hold up a credentials request behind it.
     */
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
        router.get(path).blockingHandler(ctx -> serveMetadata(ctx, path, handler), false);
    }

    /**
     * Serves one metadata document. A failure is logged with the route, such as {@code /v4/:id/task}, rather than
     * the request path, which carries the task's metadata id.
     */
    private static void serveMetadata(RoutingContext ctx, String route, Function<String, Response> handler) {
        Response response;
        String body;
        try {
            response = handler.apply(ctx.pathParam("id"));
            Object entity = response.getEntity();
            body = entity == null ? "" : METADATA_MAPPER.writeValueAsString(entity);
        } catch (RuntimeException e) {
            LOG.warnv("Task metadata request on {0} failed: {1}", route, e.getMessage());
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
        SessionCredential creds = session.get();
        ctx.response().putHeader("content-type", "application/json").end(new JsonObject()
                .put("RoleArn", creds.getRoleArn())
                .put("AccessKeyId", creds.getAccessKeyId())
                .put("SecretAccessKey", creds.getSecretAccessKey())
                .put("Token", creds.getSessionToken())
                .put("Expiration", ISO.format(creds.getExpiration())).encode());
    }
}
