package io.floci.aws.services.eks;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.NetworkListeners;
import io.floci.aws.core.common.docker.NetworksUnreadable;
import io.floci.aws.core.common.docker.RetryTimer;
import io.quarkus.runtime.ShutdownEvent;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What each EKS node's {@code 169.254.170.23:80} is forwarded to: the EKS Pod Identity credentials, and nothing else.
 * On EKS the Pod Identity agent answers there with a pod's role credentials, so a pod reaching the address must not
 * reach Floci's API through it, as it did when the forward targeted the API's port.
 *
 * <ul>
 *   <li>{@code GET /v1/credentials} answers as {@link EksPodIdentityCredentialsController} does, with the same
 *   statuses and bodies, off the event loop: the exchange checks an RSA signature and stores the session.</li>
 *   <li>Any other method there is refused with 405, and any other path with an empty 404.</li>
 *   <li>It listens where {@link EksPodIdentityBindAddresses} says, never on a wildcard nor the API's host as such, and on a
 *   bridge-side address admits only a Docker network or this host, through a guard of its own
 *   ({@link HostListenerAddresses#ownGuard}), whatever the API's host is.</li>
 * </ul>
 */
@ApplicationScoped
public class EksPodIdentityServer {

    private static final Logger LOG = Logger.getLogger(EksPodIdentityServer.class);
    static final String CREDENTIALS_PATH = "/v1/credentials";
    static final String PORT_KEY = "floci.services.eks.pod-identity-port";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Vertx vertx;
    private final EmulatorConfig config;
    /** Exchanges a pod's token, the {@code Authorization} header as sent, for its credentials. */
    private final Function<String, Response> exchange;
    /** Which connections every listener serves: on the bridge side, those from a Docker network or this host. */
    private final ConnectionAdmission admission;
    private final NetworkListeners listeners;

    /** The start in progress or done, so that a start during another's waits on it; guarded by this monitor. */
    private CompletableFuture<Void> listening;

    @Inject
    public EksPodIdentityServer(Vertx vertx, EmulatorConfig config,
                                Instance<EksPodIdentityCredentialsController> credentials,
                                EksPodIdentityBindAddresses bindAddresses, HostListenerAddresses hostListeners) {
        this(vertx, config, header -> credentials.get().getCredentials(header), bindAddresses,
                hostListeners.ownGuard(), null);
    }

    /**
     * {@code guard}, when set, puts the bridge-side addresses the server is given on its own bridge side and admits
     * connections there; null admits every connection, as for a server outside CDI. {@code retryTimer} schedules the
     * retries of a failed read of Floci's networks; null means Vert.x timers.
     */
    EksPodIdentityServer(Vertx vertx, EmulatorConfig config, Function<String, Response> exchange,
                         EksPodIdentityBindAddresses bindAddresses, HostListenerAddresses guard,
                         RetryTimer retryTimer) {
        this.vertx = vertx;
        this.config = config;
        this.exchange = exchange;
        this.admission = guard == null ? ConnectionAdmission.ALL : guard;
        this.listeners = new NetworkListeners(vertx, "EKS Pod Identity server",
                guarded(bindAddresses, guard), bindAddresses::membershipSource, retryTimer);
    }

    /**
     * The addresses {@code bindAddresses} gives, each put on {@code guard}'s bridge side when it is the
     * {@code docker0} address or one of Floci's own Docker network addresses, also those an unreadable read still
     * gives. A configured host is the operator's choice, and is left alone.
     */
    private static Supplier<List<String>> guarded(EksPodIdentityBindAddresses bindAddresses,
                                                  HostListenerAddresses guard) {
        if (guard == null) {
            return bindAddresses::resolve;
        }
        return () -> {
            try {
                List<String> resolved = bindAddresses.resolve();
                if (!bindAddresses.configured()) {
                    resolved.forEach(guard::guardBridgeSideIfBridge);
                }
                return resolved;
            } catch (NetworksUnreadable e) {
                e.addresses().forEach(guard::guardBridgeSideIfBridge);
                throw e;
            }
        };
    }

    /**
     * Listens on each address {@link EksPodIdentityBindAddresses} gives, and follows Floci's Docker networks. Completes
     * when every listener listens, also when Docker cannot list Floci's networks yet, which are then read again until
     * it can. Completes exceptionally when an address cannot be bound, such as a port another process holds, once
     * every listener is closed: a forward then targets nothing rather than Floci's API.
     */
    public synchronized CompletableFuture<Void> start() {
        if (listening != null) {
            return listening;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        // Set before the listeners start: a bind that has already failed completes on this thread.
        listening = future;
        int port = config.services().eks().podIdentityPort();
        listeners.start(router(), port).whenComplete((ok, failure) -> {
            Throwable cause = failure instanceof CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            if (cause == null || cause instanceof NetworksUnreadable) {
                future.complete(null);
                return;
            }
            LOG.warnv("EKS Pod Identity server cannot listen on port {0,number,#} ({1}): {2}. Nodes get no Pod"
                    + " Identity forward until it can.", port, PORT_KEY, cause.getMessage());
            // A start meanwhile waits on this one, so it cannot open listeners this cleanup would close.
            listeners.stop().whenComplete((closed, ignored) -> {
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

    /** The routes: the admission first, so the routes after it see only the requests a bridge-side listener admits. */
    Router router() {
        Router router = Router.router(vertx);
        router.route().handler(ConnectionAdmission.routing(vertx, admission));
        router.get(CREDENTIALS_PATH).blockingHandler(this::credentials, false);
        router.route(CREDENTIALS_PATH).handler(ctx -> ctx.response().setStatusCode(405)
                .putHeader("allow", HttpMethod.GET.name()).end());
        router.route().last().handler(ctx -> ctx.response().setStatusCode(404).end());
        return router;
    }

    /** The port the server listens on, for the nodes' forwards. */
    public int port() {
        return config.services().eks().podIdentityPort();
    }

    /** Which connections the server's listeners serve. */
    ConnectionAdmission admission() {
        return admission;
    }

    /** The addresses the server listens on or is opening a listener on. */
    Set<String> listenAddresses() {
        return listeners.addresses();
    }

    public synchronized void stop() {
        listening = null;
        listeners.stop();
    }

    void onStop(@Observes ShutdownEvent ignored) {
        stop();
    }

    private void credentials(RoutingContext ctx) {
        Response response;
        String body;
        try {
            // As for a request to the API without credentials: the default account, which the exchange replaces with
            // the cluster's own wherever it reads or writes.
            response = RequestScopes.callAs(config.defaultAccountId(),
                    () -> exchange.apply(ctx.request().getHeader("Authorization")));
            Object entity = response.getEntity();
            body = entity == null ? "" : entity instanceof String text ? text : MAPPER.writeValueAsString(entity);
        } catch (RuntimeException e) {
            LOG.warnv("EKS Pod Identity credentials request failed: {0}", e.getMessage());
            ctx.response().setStatusCode(500).end();
            return;
        }
        MediaType type = response.getMediaType();
        if (type != null) {
            ctx.response().putHeader("content-type", type.toString());
        }
        ctx.response().setStatusCode(response.getStatus()).end(body);
    }
}
