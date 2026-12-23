package io.floci.aws.services.opensearch;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.core.common.docker.HostListenerAddresses;
import io.floci.aws.services.opensearch.model.Domain;
import io.vertx.core.Vertx;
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
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;

import java.net.URI;
import java.util.Optional;

/**
 * Serves each domain at its host in AWS's form ({@link OpenSearchDomainHost}) on Floci's own ports: a request for one
 * goes to the domain's SigV4 front, or to its node when it has none. A domain in a VPC answers the VPCs it is reached
 * in, as at its front. Any other request goes on to the next route.
 */
@ApplicationScoped
public class OpenSearchDataPlane {

    private static final String SERVICE = "es";
    private static final String NODE_SCHEME = "http://";

    private final OpenSearchService service;
    private final OpenSearchSecurityFronts fronts;
    private final ServiceConfigAccess serviceConfigAccess;
    private final OpenSearchVpcEndpointService vpcEndpoints;
    private final HostListenerAddresses listenerAddresses;
    private final ProxyPeerAddresses peerAddresses;
    private final BridgeGatewayRelay bridgeGatewayRelay;
    private final Vertx vertx;
    private final HttpClient client;

    @Inject
    public OpenSearchDataPlane(OpenSearchService service, OpenSearchSecurityFronts fronts,
                               ServiceConfigAccess serviceConfigAccess, OpenSearchVpcEndpointService vpcEndpoints,
                               HostListenerAddresses listenerAddresses, ProxyPeerAddresses peerAddresses,
                               BridgeGatewayRelay bridgeGatewayRelay, Vertx vertx) {
        this.service = service;
        this.fronts = fronts;
        this.serviceConfigAccess = serviceConfigAccess;
        this.vpcEndpoints = vpcEndpoints;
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
        if (domain.getVpcOptions() == null) {
            serve(domain, request);
            return;
        }
        ConnectionAdmission.requests(vertx, listenerAddresses.forVpc(() -> vpcEndpoints.vpcOf(domain.getArn())),
                this::transportPeer, admitted -> serve(domain, admitted)).handle(request);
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
        String node = domain.getEndpoint();
        if (node == null || !node.startsWith(NODE_SCHEME)) {
            unavailable(request);
            return;
        }
        URI backend = URI.create(node);
        request.body()
                .onSuccess(body -> HttpRelay.forward(client, request, body, backend.getHost(), backend.getPort(),
                        HttpRelay.endToEnd(request.headers())))
                .onFailure(e -> request.response().reset());
        // The server holds a request's body back until something asks for it, which reading it whole doesn't count as.
        request.resume();
    }

    /** A domain that is still starting, or is only simulated, has no node that could answer. */
    private static void unavailable(HttpServerRequest request) {
        request.response().setStatusCode(503).end("Service unavailable");
    }
}
