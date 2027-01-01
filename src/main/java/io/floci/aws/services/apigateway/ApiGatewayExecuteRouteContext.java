package io.floci.aws.services.apigateway;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.RequestTransport;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.RequestScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * Carries routing information established by pre-matching execute-api filters to the
 * execute controller without changing the AWS-compatible request.
 */
@RequestScoped
public class ApiGatewayExecuteRouteContext {

    private final CurrentVertxRequest currentVertxRequest;
    private final ProxyPeerAddresses proxyPeers;
    private final IamService iam;
    private final RequestContext requestContext;
    private final Predicate<String> enabled;
    private boolean servicesOwn;

    public ApiGatewayExecuteRouteContext() {
        this(null, null, null, null, service -> true);
    }

    public ApiGatewayExecuteRouteContext(CurrentVertxRequest currentVertxRequest) {
        this(currentVertxRequest, null, null, null, service -> true);
    }

    @Inject
    public ApiGatewayExecuteRouteContext(CurrentVertxRequest currentVertxRequest, ProxyPeerAddresses proxyPeers,
                                         IamService iam, RequestContext requestContext,
                                         ServiceConfigAccess services) {
        this(currentVertxRequest, proxyPeers, iam, requestContext, services::isEnabled);
    }

    private ApiGatewayExecuteRouteContext(CurrentVertxRequest currentVertxRequest, ProxyPeerAddresses proxyPeers,
                                          IamService iam, RequestContext requestContext, Predicate<String> enabled) {
        this.currentVertxRequest = currentVertxRequest;
        this.proxyPeers = proxyPeers;
        this.iam = iam;
        this.requestContext = requestContext;
        this.enabled = enabled;
    }

    /** Whether the service, by its key in the catalog, is on. */
    boolean isEnabled(String service) {
        return enabled.test(service);
    }

    /**
     * Notes whether a service makes the request itself, as Step Functions' API Gateway task does
     * ({@link IamService#takeServiceRequest}). To be called before the API hands the request's headers to anyone:
     * another request with them is not the service's.
     */
    void receive() {
        servicesOwn |= iam != null
                && iam.takeServiceRequest(requestContext.getAccessKeyId(), requestContext.getSessionToken());
    }

    /**
     * The address the request was made from, as {@link RequestSourceAddress} reads it: with TLS on, the client
     * Floci's TLS proxy accepted rather than the loopback end of the proxy's own connection. Null when the request's
     * connection names none, which a policy condition on {@code aws:SourceIp} must not take for loopback; loopback
     * off a request.
     */
    String sourceIp() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? RequestSourceAddress.of(context.request(), proxyPeers) : "127.0.0.1";
    }

    /**
     * Whether the request was sent using TLS ({@link RequestTransport}), as AWS sends one a service makes itself
     * ({@link #receive}); as {@code uriInfo} names it off a request.
     */
    boolean isSecure(UriInfo uriInfo) {
        if (servicesOwn) {
            return true;
        }
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? RequestTransport.isSecure(context.request())
                : "https".equals(uriInfo.getRequestUri().getScheme());
    }

    /**
     * The connection the request arrived on, as a policy's global condition keys read it: the address {@link #sourceIp}
     * reads, whether the request was sent using TLS ({@link #isSecure}), and the keys the caller provides in the
     * headers it sent ({@link RequestConnection#headerKeys}), none off a request.
     */
    RequestConnection connection(UriInfo uriInfo) {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return new RequestConnection(sourceIp(), isSecure(uriInfo),
                context != null ? RequestConnection.headerKeys(context.request()) : Map.of());
    }

    /**
     * Keeps the path of the request, from which the route is chosen, authorizers and policies are asked and an
     * integration's address is built, or answers false for one that can name different pages ({@link ExecuteApiPath}).
     */
    boolean receivePath(String decoded, UriInfo uriInfo) {
        requestPath = ExecuteApiPath.of(decoded, uriInfo == null ? null : sentPath(uriInfo), receivedPath())
                .orElse(null);
        return requestPath != null;
    }

    ExecuteApiPath requestPath() {
        return requestPath;
    }

    /** The request's path in Floci's own form, still encoded: the one kept, or before that the one sent. */
    String encodedPath(UriInfo uriInfo) {
        return requestPath != null ? requestPath.encoded() : sentPath(uriInfo);
    }

    private String sentPath(UriInfo uriInfo) {
        return rewrittenRequestPath != null ? rewrittenRequestPath : uriInfo.getRequestUri().getRawPath();
    }

    private String receivedPath() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? context.request().path() : null;
    }

    String localIp() {
        RoutingContext context = currentVertxRequest != null ? currentVertxRequest.getCurrent() : null;
        return context != null ? context.request().connection().localAddress().hostAddress() : "127.0.0.1";
    }

    private final Instant requestTime = Instant.now();
    private final String extendedRequestId = UUID.randomUUID().toString();
    private String requestId;

    String requestId(HttpHeaders headers) {
        return requestIdFromOverride(headers != null ? headers.getHeaderString("x-amzn-RequestId") : null);
    }

    String requestIdFromOverride(String override) {
        if (requestId != null) {
            return requestId;
        }
        requestId = UUID.randomUUID().toString();
        if (override == null) {
            return requestId;
        }
        try {
            if (UUID.fromString(override).toString().equalsIgnoreCase(override)) {
                requestId = override;
            } else {
                requestId += "_REPLACED_INVALID_REQUEST_ID";
            }
        } catch (IllegalArgumentException ignored) {
            // AWS replaces invalid overrides and marks them in the request ID.
            requestId += "_REPLACED_INVALID_REQUEST_ID";
        }
        return requestId;
    }

    String extendedRequestId() {
        return extendedRequestId;
    }

    Instant requestTime() {
        return requestTime;
    }

    private String httpApiRegion;
    private boolean restApiRoute;
    private String signedRequestPath;
    private String rewrittenRequestPath;
    private ExecuteApiPath requestPath;
    private ApiGatewayService.CustomDomainRoute mappedDomain;

    void routeToMappedApi(ApiGatewayService.CustomDomainRoute domain, boolean restApi) {
        mappedDomain = domain;
        if (restApi) {
            routeToRestApi();
        } else {
            routeToHttpApi(domain.region());
        }
    }

    ApiGatewayService.CustomDomainRoute mappedDomain() {
        return mappedDomain;
    }

    void routeToHttpApi(String region) {
        this.httpApiRegion = region;
    }

    String httpApiRegion() {
        return httpApiRegion;
    }

    void routeToRestApi() {
        this.restApiRoute = true;
    }

    boolean isRestApiRoute() {
        return restApiRoute;
    }

    /**
     * Records the raw path as the client sent it, before a pre-matching filter rewrote the request
     * URI onto the internal {@code /execute-api/...} form. SigV4 covers the path the caller signed,
     * so AWS_IAM verification has to rebuild its canonical request from this value rather than from
     * the rewritten {@link UriInfo}.
     */
    void recordSignedRequestPath(String rawPath) {
        this.signedRequestPath = rawPath;
    }

    String signedRequestPath() {
        return signedRequestPath;
    }

    /** Retains the intended execute-api path before the routing workaround adds an escape layer. */
    void recordRewrittenRequestPath(String rawPath) {
        this.rewrittenRequestPath = rawPath;
    }

    String rewrittenRequestPath() {
        return rewrittenRequestPath;
    }
}
