package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.opensearch.model.Domain;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * The SigV4 fronts of the domains that have one, by domain ARN, and the ports they listen on, in
 * {@code floci.services.opensearch.fine-grained-access-control.proxy-base-port} to {@code proxy-max-port}. A domain
 * keeps its front's port, so its endpoint stays the same when its container or Floci restarts.
 */
@ApplicationScoped
public class OpenSearchSecurityFronts {

    private static final Logger LOG = Logger.getLogger(OpenSearchSecurityFronts.class);
    private static final HostListenerAddresses.Listener LISTENER =
            HostListenerAddresses.Listener.of("OpenSearch SigV4 front");

    private final Vertx vertx;
    private final IamService iamService;
    /** Reads the domains' access policies, looked up as fronts start: it is built on what uses this. */
    private final Supplier<OpenSearchDomainAccess> access;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;
    private final HostListenerAddresses listenerAddresses;
    /** Read without the lock the changes take: a front that starts under it waits for the event loop, which serves. */
    private final Map<String, OpenSearchSecurityFront> fronts = new ConcurrentHashMap<>();

    /** Knows the VPCs a domain is reached in, looked up as connections open: it is built on what uses this. */
    @Inject
    Instance<OpenSearchVpcEndpointService> vpcEndpoints;

    /** Fronts outside CDI, as in tests, listening on loopback. */
    public OpenSearchSecurityFronts(Vertx vertx, IamService iamService, OpenSearchDomainAccess access,
                                    PortAllocator portAllocator, EmulatorConfig config) {
        this(vertx, iamService, () -> access, portAllocator, config,
                HostListenerAddresses.fixed(HostListenerAddresses.LOOPBACK));
    }

    @Inject
    public OpenSearchSecurityFronts(Vertx vertx, IamService iamService, Instance<OpenSearchDomainAccess> access,
                                    PortAllocator portAllocator, EmulatorConfig config,
                                    HostListenerAddresses listenerAddresses) {
        this(vertx, iamService, access::get, portAllocator, config, listenerAddresses);
    }

    private OpenSearchSecurityFronts(Vertx vertx, IamService iamService, Supplier<OpenSearchDomainAccess> access,
                                     PortAllocator portAllocator, EmulatorConfig config,
                                     HostListenerAddresses listenerAddresses) {
        this.vertx = vertx;
        this.iamService = iamService;
        this.access = access;
        this.portAllocator = portAllocator;
        this.config = config;
        this.listenerAddresses = listenerAddresses;
    }

    /**
     * Starts the front of a domain whose node answers at its endpoint, in place of one it had, on the port the domain
     * kept or, when that one is taken or it kept none, on a new one it keeps. Throws when the front can't listen,
     * leaving no front for the domain.
     */
    public synchronized void start(Domain domain) {
        OpenSearchSecurityFront running = fronts.remove(domain.getArn());
        if (running != null) {
            // Its port stays held: the domain keeps it, and the new front listens there again.
            running.stop();
        }
        int port = running != null ? running.port() : reservePort(domain);
        OpenSearchSecurityFront front = new OpenSearchSecurityFront(vertx, iamService, access.get(), Clock.systemUTC(),
                domain.getArn(), domain.getSecurityPluginSigningKey(), domain.getEndpoint(),
                OpenSearchRequestBody.MAX_BYTES);
        try {
            String arn = domain.getArn();
            front.start(port, listenerAddresses.resolve(LISTENER),
                    listenerAddresses.forVpc(() -> vpcEndpoints.get().vpcOf(arn)));
        } catch (RuntimeException e) {
            portAllocator.release(port);
            throw e;
        }
        domain.setSecurityFrontPort(port);
        fronts.put(domain.getArn(), front);
    }

    /**
     * Stops the domain's front, if it has one, and frees its port; the domain still names the port, for its front to
     * listen on again when Floci restarts.
     */
    public synchronized void stop(Domain domain) {
        OpenSearchSecurityFront front = fronts.remove(domain.getArn());
        if (front != null) {
            front.stop();
            portAllocator.release(front.port());
        }
    }

    /** Stops every front: Floci is shutting down. */
    public synchronized void stopAll() {
        fronts.values().forEach(front -> {
            front.stop();
            portAllocator.release(front.port());
        });
        fronts.clear();
    }

    /**
     * The endpoint a client reaches the domain's front at, as {@code host:port}, once the domain keeps a port for one:
     * the same while its front starts again, so the domain's endpoint doesn't change meanwhile.
     */
    public Optional<String> endpoint(Domain domain) {
        Integer port = domain.getSecurityFrontPort();
        return port == null ? Optional.empty() : Optional.of(config.hostname().orElse("localhost") + ":" + port);
    }

    /** Answers a request that reached the domain elsewhere as its front does; false when the domain has no front now. */
    boolean serve(Domain domain, HttpServerRequest request) {
        OpenSearchSecurityFront front = fronts.get(domain.getArn());
        if (front == null) {
            return false;
        }
        front.handle(request);
        return true;
    }

    private int reservePort(Domain domain) {
        int kept = domain.getSecurityFrontPort() == null ? 0 : domain.getSecurityFrontPort();
        if (kept > 0) {
            OptionalInt free = portAllocator.allocateIfFreeForInProcessListener(kept);
            if (free.isPresent()) {
                return kept;
            }
            LOG.warnv("OpenSearch domain {0} gets a new endpoint: port {1} its front listened on is taken",
                    domain.getDomainName(), String.valueOf(kept));
        }
        EmulatorConfig.OpenSearchServiceConfig.FineGrainedAccessControlConfig fgac =
                config.services().opensearch().fineGrainedAccessControl();
        return portAllocator.allocateForInProcessListener(fgac.proxyBasePort(), fgac.proxyMaxPort());
    }
}
