package io.floci.aws.services.ecs.container;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.DockerBridgeAddress;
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
import java.util.List;
import java.util.Optional;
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
     * and exceptionally when the addresses cannot be chosen or one cannot be bound, leaving none open.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        int port = config.services().ecs().taskRoleCredentials().port();
        List<String> addresses;
        try {
            addresses = bindAddresses.resolve();
        } catch (RuntimeException e) {
            LOG.warnv("ECS task-role credentials server cannot choose its addresses: {0}", e.getMessage());
            return CompletableFuture.failedFuture(e);
        }
        CompletableFuture<Void> future = new CompletableFuture<>();

        Router router = Router.router(vertx);
        router.get("/v2/credentials/:id").blockingHandler(this::handleCredentials);
        addMetadataRoutes(router);

        List<HttpServer> servers = new ArrayList<>();
        List<Future<HttpServer>> binds = new ArrayList<>();
        for (String address : addresses) {
            HttpServer server = vertx.createHttpServer();
            servers.add(server);
            binds.add(server.requestHandler(router).listen(port, address));
        }
        Future.join(binds).onComplete(result -> {
            if (result.succeeded()) {
                LOG.infov("ECS task-role credentials server listening on {0} port {1,number,#}",
                        String.join(", ", addresses), port);
                future.complete(null);
            } else {
                LOG.warnv("ECS task-role credentials server failed to start on {0} port {1,number,#}: {2}",
                        String.join(", ", addresses), port, result.cause().getMessage());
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
        httpServers = List.copyOf(servers);
        listening = future;
        return future;
    }

    /**
     * Whether the server was started: by Floci's start with ECS task-role credentials on, or by the
     * first CodeBuild build that needed it.
     */
    public synchronized boolean isRunning() {
        return !httpServers.isEmpty();
    }

    public synchronized void stop() {
        httpServers.forEach(HttpServer::close);
        httpServers = List.of();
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
        router.get(path).blockingHandler(ctx -> serveMetadata(ctx, handler), false);
    }

    private static void serveMetadata(RoutingContext ctx, Function<String, Response> handler) {
        Response response;
        String body;
        try {
            response = handler.apply(ctx.pathParam("id"));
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
        SessionCredential creds = session.get();
        ctx.response().putHeader("content-type", "application/json").end(new JsonObject()
                .put("RoleArn", creds.getRoleArn())
                .put("AccessKeyId", creds.getAccessKeyId())
                .put("SecretAccessKey", creds.getSecretAccessKey())
                .put("Token", creds.getSessionToken())
                .put("Expiration", ISO.format(creds.getExpiration())).encode());
    }
}
