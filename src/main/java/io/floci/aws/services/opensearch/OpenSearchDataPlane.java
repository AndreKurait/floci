package io.floci.aws.services.opensearch;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.opensearch.model.Domain;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Serves each domain at its host in AWS's form ({@link OpenSearchDomainHost}) on Floci's own ports: a request for one
 * goes to the domain's SigV4 front, or to its node when it has none. A domain in a VPC answers the VPCs it is reached
 * in, as at its front, and of the clients Floci runs itself only those that may reach it as things stand
 * ({@link OpenSearchDomainClients}). With IAM enforcement on, the domain's access policy decides which requests get
 * that far, at the front as here ({@link OpenSearchDomainAccess}). Any other request goes on to the next route.
 */
@ApplicationScoped
public class OpenSearchDataPlane {

    private static final Logger LOG = Logger.getLogger(OpenSearchDataPlane.class);
    private static final String SERVICE = "es";
    private static final String NODE_SCHEME = "http://";
    private static final int MAX_ADMISSIONS = 1024;

    private final OpenSearchService service;
    private final OpenSearchSecurityFronts fronts;
    private final OpenSearchDomainAccess access;
    private final ServiceConfigAccess serviceConfigAccess;
    private final OpenSearchVpcEndpointService vpcEndpoints;
    private final Instance<OpenSearchDomainClients> ownClients;
    private final HostListenerAddresses listenerAddresses;
    private final ProxyPeerAddresses peerAddresses;
    private final BridgeGatewayRelay bridgeGatewayRelay;
    private final Vertx vertx;
    private final HttpClient client;
    private final Map<String, ConnectionAdmission> vpcAdmissions = new ConcurrentHashMap<>();

    @Inject
    public OpenSearchDataPlane(OpenSearchService service, OpenSearchSecurityFronts fronts,
                               OpenSearchDomainAccess access, ServiceConfigAccess serviceConfigAccess,
                               OpenSearchVpcEndpointService vpcEndpoints,
                               Instance<OpenSearchDomainClients> ownClients,
                               HostListenerAddresses listenerAddresses, ProxyPeerAddresses peerAddresses,
                               BridgeGatewayRelay bridgeGatewayRelay, Vertx vertx) {
        this.service = service;
        this.fronts = fronts;
        this.access = access;
        this.serviceConfigAccess = serviceConfigAccess;
        this.vpcEndpoints = vpcEndpoints;
        this.ownClients = ownClients;
        this.listenerAddresses = listenerAddresses;
        this.peerAddresses = peerAddresses;
        this.bridgeGatewayRelay = bridgeGatewayRelay;
        this.vertx = vertx;
        this.client = vertx.createHttpClient(new HttpClientOptions().setConnectTimeout(5_000),
                new PoolOptions().setHttp1MaxSize(256));
    }

    @PreDestroy
    void close() {
        client.close();
    }

    // Ahead of the routes the other observers add, whose paths an index's own may be.
    void register(@Observes @Priority(Interceptor.Priority.APPLICATION) Router router) {
        router.route().handler(this::handle);
    }

    void handle(RoutingContext context) {
        HttpServerRequest request = context.request();
        String host = RequestHost.of(request);
        Optional<Domain> found = host == null ? Optional.empty() : OpenSearchDomainHost.parse(host)
                .filter(named -> serviceConfigAccess.isEnabled(SERVICE)).flatMap(service::findDomainByHost);
        if (found.isEmpty()) {
            context.next();
            return;
        }
        Domain domain = found.get();
        ConnectionAdmission admission = domain.getVpcOptions() == null ? ConnectionAdmission.ALL
                : vpcAdmission(domain.getArn());
        SocketAddress peer = transportPeer(request);
        String address = peer == null ? null : peer.hostAddress();
        for (OpenSearchDomainClients clients : ownClients) {
            if (address != null && clients.holds(domain.getArn(), address)) {
                admission = ConnectionAdmission.both(admission, whileItMayReach(clients, domain, address));
                context.addEndHandler(ended -> {
                    int status = request.response().getStatusCode();
                    if (status == 401 || status == 403) {
                        clients.refused(domain, address, status);
                    }
                });
            }
        }
        ConnectionAdmission.requests(vertx, admission, this::transportPeer, admitted -> serve(domain, admitted))
                .handle(request);
    }

    /** The one admission of a domain in a VPC, which knows the connections it let in and the clients it refused. */
    private ConnectionAdmission vpcAdmission(String domainArn) {
        if (vpcAdmissions.size() >= MAX_ADMISSIONS) {
            // Domains that are gone leave theirs behind; one made again asks anew.
            vpcAdmissions.clear();
        }
        return vpcAdmissions.computeIfAbsent(domainArn,
                arn -> listenerAddresses.forVpc(() -> vpcEndpoints.vpcOf(arn)));
    }

    /** Admits a request of a client Floci runs only while {@code clients} says it may reach {@code domain}. */
    private static ConnectionAdmission whileItMayReach(OpenSearchDomainClients clients, Domain domain,
                                                       String address) {
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress client) {
                // Asked off the event loop, where a read may block.
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress client) {
                return clients.mayReach(domain, address);
            }
        };
    }

    /**
     * Who a request's connection comes from: the client of the TLS proxy and the bridge gateway relay in front of
     * Floci's port, when one is. A forwarding header never changes it. Null, which is refused, when the relay tells no
     * client.
     */
    private SocketAddress transportPeer(HttpServerRequest request) {
        HttpConnection connection = request.connection();
        return bridgeGatewayRelay.clientOf(
                peerAddresses.resolve(connection.remoteAddress(), connection.localAddress()));
    }

    private void serve(Domain domain, HttpServerRequest request) {
        if (Boolean.TRUE.equals(domain.getSecurityPluginEnabled()) && OpenSearchSecurityPlugin.hasFront(domain)) {
            if (!fronts.serve(domain, request)) {
                unavailable(request);
            }
            return;
        }
        if (!access.decides()) {
            if (hasNode(domain, request)) {
                OpenSearchRequestBody.read(request, OpenSearchRequestBody.MAX_BYTES,
                        body -> relay(domain, request, body));
            }
            return;
        }
        OpenSearchRequestBody.read(request, OpenSearchRequestBody.MAX_BYTES, body -> {
            OpenSearchDomainAccess.Call call = access.call(request, body);
            vertx.executeBlocking(() -> access.refusal(domain.getArn(), call,
                            access.signer(call, AwsArnUtils.parse(domain.getArn()).region())), false)
                    .onSuccess(refusal -> {
                        if (refusal.isPresent()) {
                            OpenSearchDomainAccess.refuse(request, refusal.get());
                        } else if (hasNode(domain, request)) {
                            relay(domain, request, body);
                        }
                    })
                    .onFailure(e -> {
                        LOG.warnv(e, "Whether OpenSearch domain {0} takes a request could not be decided",
                                domain.getDomainName());
                        request.response().setStatusCode(500).end();
                    });
        });
    }

    private void relay(Domain domain, HttpServerRequest request, Buffer body) {
        URI backend = URI.create(domain.getEndpoint());
        HttpRelay.forward(client, request, access.nodeUri(request.uri()), body, backend.getHost(), backend.getPort(),
                HttpRelay.endToEnd(request.headers()));
    }

    /** Whether the domain has a node that could answer; {@code request} is answered when it has none. */
    private static boolean hasNode(Domain domain, HttpServerRequest request) {
        if (domain.getEndpoint() != null && domain.getEndpoint().startsWith(NODE_SCHEME)) {
            return true;
        }
        unavailable(request);
        return false;
    }

    /** A domain that is still starting, or is only simulated, has no node that could answer. */
    private static void unavailable(HttpServerRequest request) {
        request.response().setStatusCode(503).end("Service unavailable");
    }
}
