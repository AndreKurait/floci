package io.floci.aws.services.lambda.runtime;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

/**
 * Creates RuntimeApiServer instances, each on a unique port.
 */
@ApplicationScoped
public class RuntimeApiServerFactory {

    private static final Logger LOG = Logger.getLogger(RuntimeApiServerFactory.class);

    static final HostListenerAddresses.Listener LISTENER = new HostListenerAddresses.Listener("Lambda Runtime API",
            "floci.services.lambda.runtime-api-bind-host", "FLOCI_SERVICES_LAMBDA_RUNTIME_API_BIND_HOST");

    private final Vertx vertx;
    private final Supplier<List<String>> bindHosts;
    private final ConnectionAdmission admission;
    private final RuntimeApiPortAllocator portAllocator;

    /** A factory outside CDI, as in tests, whose servers listen on loopback. */
    public RuntimeApiServerFactory(Vertx vertx, RuntimeApiPortAllocator portAllocator) {
        this(vertx, portAllocator, HostListenerAddresses.LOOPBACK);
    }

    @Inject
    public RuntimeApiServerFactory(Vertx vertx, RuntimeApiPortAllocator portAllocator, EmulatorConfig config,
                                   HostListenerAddresses listenerAddresses) {
        this(vertx, portAllocator,
                () -> listenerAddresses.resolve(config.services().lambda().runtimeApiBindHost(), LISTENER),
                listenerAddresses);
    }

    RuntimeApiServerFactory(Vertx vertx, RuntimeApiPortAllocator portAllocator, String bindHost) {
        this(vertx, portAllocator, fixedHost(bindHost), ConnectionAdmission.ALL);
    }

    private RuntimeApiServerFactory(Vertx vertx, RuntimeApiPortAllocator portAllocator,
                                    Supplier<List<String>> bindHosts, ConnectionAdmission admission) {
        this.vertx = vertx;
        this.portAllocator = portAllocator;
        this.bindHosts = bindHosts;
        this.admission = admission;
    }

    private static Supplier<List<String>> fixedHost(String bindHost) {
        if (bindHost == null || bindHost.isBlank()) {
            throw new IllegalArgumentException("Runtime API bind host must not be blank");
        }
        List<String> hosts = List.of(bindHost);
        return () -> hosts;
    }

    public RuntimeApiServer create() {
        int port = portAllocator.allocate();
        try {
            // Pinned by the launcher to its environment's own addresses: until then a connection waits.
            RuntimeApiServer server = new RuntimeApiServer(vertx, port, bindHosts.get(), admission, new RuntimeApiPeers());
            server.start().get(10, TimeUnit.SECONDS);
            LOG.debugv("Created RuntimeApiServer on port {0}", String.valueOf(port));
            return server;
        } catch (InterruptedException e) {
            portAllocator.release(port);
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while starting RuntimeApiServer", e);
        } catch (ExecutionException | TimeoutException e) {
            portAllocator.release(port);
            throw new RuntimeException("Failed to start RuntimeApiServer on port " + port, e);
        }
    }

    public void release(RuntimeApiServer server) {
        portAllocator.release(server.getPort());
    }

    /**
     * Stops a server whose environment failed to launch, waiting up to five seconds. Stop it before
     * releasing its port, or the still-listening server makes a later cold start that reuses the port
     * serve this runtime too.
     */
    public static void stopBeforeRelease(RuntimeApiServer server) {
        try {
            server.stop().get(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            LOG.debugv("Runtime API server stop failed during launch cleanup: {0}", e.getMessage());
        }
    }
}
