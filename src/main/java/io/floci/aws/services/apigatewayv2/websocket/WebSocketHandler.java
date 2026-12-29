package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.RequestTransport;
import io.floci.aws.core.common.WebSocketUpgrades;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.apigateway.ApiGatewayExecuteApiHostFilter;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketMetric;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketStage;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.ExecuteApiResourcePolicy;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer;
import io.floci.aws.services.apigateway.ExecuteApiSigV4Authorizer.CallerIdentity;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.net.HostAndPort;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Cookie;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Vert.x-based WebSocket handler for API Gateway v2 WebSocket APIs.
 *
 * Registers a route on the Quarkus HTTP server via {@code @Observes Router} to handle
 * WebSocket upgrade requests at {@code /ws/{apiId}/{stageName}}.
 *
 * This handler validates the API and stage, generates a unique connectionId,
 * and delegates to the $connect/$disconnect/message lifecycle (implemented in Tasks 3-5).
 */
@ApplicationScoped
public class WebSocketHandler {

    private static final Logger LOG = Logger.getLogger(WebSocketHandler.class);
    private static final String VERIFIED_CALLER = WebSocketHandler.class.getName() + ".caller";
    private static final String CALLER_IDENTITY_REQUIRED = WebSocketHandler.class.getName() + ".callerRequired";
    /** The key selection expression that reads the API key a Lambda authorizer returned. */
    private static final String KEY_FROM_AUTHORIZER = "$context.authorizer.usageIdentifierKey";

    private final ApiGatewayV2Service apiGatewayV2Service;
    private final ApiGatewayService apiGatewayService;
    private final WebSocketConnectionManager connectionManager;
    private final RouteSelectionEvaluator routeSelectionEvaluator;
    private final WebSocketProxyEventBuilder proxyEventBuilder;
    private final WebSocketIntegrationInvoker integrationInvoker;
    private final WebSocketAuthorizerService authorizerService;
    private final RegionResolver regionResolver;
    private final String baseHostname;
    private final ObjectMapper objectMapper;
    private final ExecuteApiSigV4Authorizer sigV4Authorizer;
    private final EmulatorConfig config;
    private final Vertx vertx;
    private final Clock clock;
    private final ProxyPeerAddresses proxyPeers;
    private final ExecuteApiResourcePolicy resourcePolicy;
    /** Counts the events of a WebSocket stage into its CloudWatch metrics; null where a test has none. */
    private final ApiGatewayMetricsActivity metrics;

    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver,
                            EmulatorConfig config,
                            ObjectMapper objectMapper,
                            Vertx vertx) {
        this(apiGatewayV2Service, null, connectionManager, routeSelectionEvaluator, proxyEventBuilder,
                integrationInvoker, authorizerService, regionResolver, config, objectMapper, vertx,
                null, null, Clock.systemUTC());
    }

    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver, EmulatorConfig config,
                            ObjectMapper objectMapper, Vertx vertx,
                            ExecuteApiSigV4Authorizer sigV4Authorizer,
                            ExecuteApiResourcePolicy resourcePolicy, Clock clock) {
        this(apiGatewayV2Service, null, connectionManager, routeSelectionEvaluator, proxyEventBuilder,
                integrationInvoker, authorizerService, regionResolver, config, objectMapper, vertx,
                sigV4Authorizer, resourcePolicy, clock);
    }

    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            ApiGatewayService apiGatewayService,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver,
                            EmulatorConfig config,
                            ObjectMapper objectMapper,
                            Vertx vertx, ExecuteApiSigV4Authorizer sigV4Authorizer,
                            ExecuteApiResourcePolicy resourcePolicy,
                            Clock clock) {
        this(apiGatewayV2Service, apiGatewayService, connectionManager, routeSelectionEvaluator,
                proxyEventBuilder, integrationInvoker, authorizerService, regionResolver, config,
                objectMapper, vertx, sigV4Authorizer, resourcePolicy, clock, new ProxyPeerAddresses());
    }

    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            ApiGatewayService apiGatewayService,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver,
                            EmulatorConfig config,
                            ObjectMapper objectMapper,
                            Vertx vertx, ExecuteApiSigV4Authorizer sigV4Authorizer) {
        this(apiGatewayV2Service, apiGatewayService, connectionManager, routeSelectionEvaluator,
                proxyEventBuilder, integrationInvoker, authorizerService, regionResolver, config,
                objectMapper, vertx, sigV4Authorizer, null, Clock.systemUTC());
    }

    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            ApiGatewayService apiGatewayService,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver,
                            EmulatorConfig config,
                            ObjectMapper objectMapper,
                            Vertx vertx, ExecuteApiSigV4Authorizer sigV4Authorizer,
                            ExecuteApiResourcePolicy resourcePolicy,
                            Clock clock, ProxyPeerAddresses proxyPeers) {
        this(apiGatewayV2Service, apiGatewayService, connectionManager, routeSelectionEvaluator, proxyEventBuilder,
                integrationInvoker, authorizerService, regionResolver, config, objectMapper, vertx, sigV4Authorizer,
                resourcePolicy, clock, proxyPeers, null);
    }

    @Inject
    public WebSocketHandler(ApiGatewayV2Service apiGatewayV2Service,
                            ApiGatewayService apiGatewayService,
                            WebSocketConnectionManager connectionManager,
                            RouteSelectionEvaluator routeSelectionEvaluator,
                            WebSocketProxyEventBuilder proxyEventBuilder,
                            WebSocketIntegrationInvoker integrationInvoker,
                            WebSocketAuthorizerService authorizerService,
                            RegionResolver regionResolver,
                            EmulatorConfig config,
                            ObjectMapper objectMapper,
                            Vertx vertx, ExecuteApiSigV4Authorizer sigV4Authorizer,
                            ExecuteApiResourcePolicy resourcePolicy,
                            Clock clock, ProxyPeerAddresses proxyPeers, ApiGatewayMetricsActivity metrics) {
        this.metrics = metrics;
        this.apiGatewayV2Service = apiGatewayV2Service;
        this.apiGatewayService = apiGatewayService;
        this.connectionManager = connectionManager;
        this.routeSelectionEvaluator = routeSelectionEvaluator;
        this.proxyEventBuilder = proxyEventBuilder;
        this.integrationInvoker = integrationInvoker;
        this.authorizerService = authorizerService;
        this.regionResolver = regionResolver;
        this.baseHostname = config.hostname().orElse("localhost");
        this.objectMapper = objectMapper;
        this.vertx = vertx;
        this.sigV4Authorizer = sigV4Authorizer;
        this.resourcePolicy = resourcePolicy;
        this.config = config;
        this.clock = clock;
        this.proxyPeers = proxyPeers;
    }

    /**
     * Register the WebSocket route handler on the Vert.x Router.
     * This runs before JAX-RS routing and intercepts WebSocket upgrade requests. With API Gateway V2 disabled none is
     * registered, so no WebSocket API takes a connection.
     */
    void init(@Observes Router router) {
        if (!config.services().apigatewayv2().enabled()) {
            return;
        }
        // Custom domain form: ws://{domain}:4566/{apiMappingKey}, for a domain mapped to a WebSocket API stage.
        // It goes first, so that a mapping key such as "ws" is not read as the path form below.
        router.route().handler(this::handleCustomDomainWebSocketUpgrade);
        // Path form: ws://localhost:4566/ws/{apiId}/{stage}
        router.route("/ws/*").handler(this::handleWebSocketUpgrade);
        // AWS-style subdomain host form: ws://{apiId}.execute-api.{region}.localhost:4566/{stage}
        // The connect URL is a single stage segment; a host+Upgrade check inside the handler
        // keeps this route transparent to every other request (issue #1871).
        router.route("/:stage").handler(this::handleSubdomainWebSocketUpgrade);
        LOG.debug("Registered WebSocket handler on custom domains, /ws/* and execute-api subdomain hosts");
    }

    /**
     * Handle a WebSocket upgrade addressed to an API Gateway custom domain,
     * {@code ws://{domain}:4566/{apiMappingKey}}, as AWS serves {@code wss://{domain}/{apiMappingKey}}: the
     * domain's API mapping for the path names the WebSocket API and stage. The domain is matched by its name or
     * its regional hostname, as {@link io.floci.aws.services.apigateway.ApiGatewayCustomDomainFilter} matches it.
     * Any request that is not a WebSocket upgrade to a path mapped to a WebSocket API passes through untouched, so
     * that filter routes it as before.
     */
    private void handleCustomDomainWebSocketUpgrade(RoutingContext ctx) {
        String host = WebSocketUpgrades.isHandshake(ctx.request()) ? RequestHost.of(ctx.request()) : null;
        if (host == null || apiGatewayService == null) {
            ctx.next();
            return;
        }
        ApiGatewayService.CustomDomainRoute domain;
        BasePathMapping mapping;
        boolean webSocketDomain;
        try {
            domain = apiGatewayService.findDomainByHost(host);
            mapping = domain != null ? apiGatewayService.resolveBasePathMapping(domain, ctx.request().path()) : null;
            webSocketDomain = domain != null && mapping == null && apiGatewayService.domainMappings(domain).stream()
                    .anyMatch(candidate -> mapsWebSocketApi(domain, candidate));
        } catch (AwsException e) {
            LOG.debugv("Could not resolve custom domain {0} for a WebSocket upgrade: {1}", host, e.getMessage());
            ctx.next();
            return;
        }
        if (webSocketDomain) {
            // A domain's mappings are all WebSocket or none are, so no other API serves the path: AWS refuses it.
            LOG.debugv("WebSocket upgrade rejected: no API mapping of {0} covers {1}", host, ctx.request().path());
            refuseUnknown(ctx);
            return;
        }
        if (mapping == null || mapping.getStage() == null || mapping.getStage().isEmpty()
                || !mapsWebSocketApi(domain, mapping)) {
            ctx.next();
            return;
        }
        processUpgrade(ctx, mapping.getRestApiId(), mapping.getStage(), domain.region(), domain.domainName());
    }

    /**
     * Whether an API mapping names a WebSocket API. A mapping stored without its API type is
     * read from the API it names in the domain's account, as the custom domain filter reads it.
     */
    private boolean mapsWebSocketApi(ApiGatewayService.CustomDomainRoute domain, BasePathMapping mapping) {
        if (mapping.getApiType() != null) {
            return "WEBSOCKET".equals(mapping.getApiType());
        }
        String apiId = mapping.getRestApiId();
        return apiId != null && RequestScopes.callAs(domain.accountId(), domain.region(),
                () -> apiGatewayV2Service.hasApi(domain.region(), apiId)
                        && "WEBSOCKET".equals(apiGatewayV2Service.getApi(domain.region(), apiId).getProtocolType()));
    }

    /**
     * Handle a WebSocket upgrade addressed with the AWS-style execute-api subdomain host,
     * {@code ws://{apiId}.execute-api.{region}.localhost:4566/{stage}} (also the regionless
     * built-in suffixes, e.g. {@code …execute-api.localhost.floci.io}). The apiId comes from the
     * host and the stage from the single path segment. The region is taken from the host when it
     * carries one, else the default; a cross-region apiId lookup then resolves an API created
     * outside that region (issue #1871). Host parsing is shared with
     * {@link ApiGatewayExecuteApiHostFilter} so the
     * filter and this handler agree on the host grammar. Any request that is not a WebSocket
     * upgrade on an execute-api host is passed through untouched so JAX-RS (and that filter, which
     * routes {@code @connections}) handle it.
     */
    private void handleSubdomainWebSocketUpgrade(RoutingContext ctx) {
        String host = resolveRequestHost(ctx);
        String apiId = ApiGatewayExecuteApiHostFilter.extractApiId(host, baseHostname);
        if (apiId == null) {
            ctx.next();
            return;
        }

        String upgrade = ctx.request().getHeader("Upgrade");
        if (upgrade == null || !"websocket".equalsIgnoreCase(upgrade)) {
            // Non-WebSocket traffic on the execute-api host (e.g. @connections) — defer to JAX-RS.
            ctx.next();
            return;
        }

        String stageName = ctx.pathParam("stage");
        if (stageName == null || stageName.isEmpty()) {
            refuseUnknown(ctx);
            return;
        }

        String hostRegion = regionResolver.resolveRegionFromHost(host);
        String preferredRegion = hostRegion != null ? hostRegion : regionResolver.getDefaultRegion();
        // Cross-region apiId scan: resolves an API created outside the preferred region, and is
        // the fallback for the regionless built-in suffixes that carry no region label.
        String region = apiGatewayV2Service.resolveApiRegion(preferredRegion, apiId);

        processUpgrade(ctx, apiId, stageName, region, null);
    }

    /**
     * Resolve the request authority: the {@code Host} header (HTTP/1.1), falling back to the
     * URI authority ({@code :authority}) for HTTP/2.
     */
    private static String resolveRequestHost(RoutingContext ctx) {
        String host = ctx.request().getHeader("Host");
        if (host != null) {
            return host;
        }
        HostAndPort authority = ctx.request().authority();
        return authority != null ? authority.host() : null;
    }

    /**
     * Handle a WebSocket upgrade request.
     * Parses apiId and stageName from the path, validates the API and stage,
     * generates a unique connectionId, and proceeds with the $connect lifecycle.
     */
    private void handleWebSocketUpgrade(RoutingContext ctx) {
        String path = ctx.request().path();

        // Strip the /ws/ prefix and parse apiId/stageName
        String pathAfterPrefix = path.substring("/ws/".length());
        String[] segments = pathAfterPrefix.split("/", 2);

        if (segments.length < 2 || segments[0].isEmpty() || segments[1].isEmpty()) {
            refuseUnknown(ctx);
            return;
        }

        String apiId = segments[0];
        // stageName may contain additional path segments — take only the first segment
        String stageName = segments[1].contains("/") ? segments[1].split("/")[0] : segments[1];

        // Resolve region from the request Authorization header or presigned credential, or the execute-api host.
        String region = resolveRegionFromVertxRequest(ctx);
        processUpgrade(ctx, apiId, stageName, region, null);
    }

    /**
     * Validate the API and stage, run the $connect lifecycle, and complete the upgrade.
     * Shared by the custom domain route, the path form ({@code /ws/{apiId}/{stage}}) and the
     * AWS-style execute-api subdomain host route.
     */
    private void processUpgrade(RoutingContext ctx, String apiId, String stageName, String region,
                                String domainName) {
        // Validate the API exists and is a WEBSOCKET protocol API
        Api api;
        try {
            api = apiGatewayV2Service.getApi(region, apiId);
        } catch (AwsException e) {
            LOG.debugv("WebSocket upgrade rejected: API {0} not found in region {1}", apiId, region);
            refuseUnknown(ctx);
            return;
        }

        if (!"WEBSOCKET".equals(api.getProtocolType())) {
            LOG.debugv("WebSocket upgrade rejected: API {0} is not WEBSOCKET protocol (is {1})",
                    apiId, api.getProtocolType());
            refuseUnknown(ctx);
            return;
        }

        // Generate a unique connectionId (AWS format: base64-encoded random bytes, ~10-14 chars)
        String connectionId = WebSocketProxyEventBuilder.newId();

        // A client reaching the default execute-api endpoint of an API that disabled it "will receive a 403 Forbidden
        // status code"; a connection through a custom domain mapped to the API is not a call to that endpoint.
        if (domainName == null && api.isDisableExecuteApiEndpoint()) {
            LOG.debugv("WebSocket upgrade rejected: API {0} disabled its default execute-api endpoint", apiId);
            refuseConnection(ctx, 403, connectionId);
            return;
        }

        // Validate the stage exists
        Stage stage;
        try {
            stage = apiGatewayV2Service.getStage(region, apiId, stageName);
        } catch (AwsException e) {
            LOG.debugv("WebSocket upgrade rejected: stage {0} not found on API {1}", stageName, apiId);
            refuseUnknown(ctx);
            return;
        }

        // Read on the event loop: the request the client asks to upgrade, as its signature is checked.
        ExecuteApiSigV4Authorizer.Request signedRequest = ExecuteApiSigV4Authorizer.Request.of(ctx.request());
        String method = ctx.request().method().name();

        long connectedAt = clock.millis();

        // Extract source IP and user agent from the upgrade request
        String sourceIp = sourceIp(ctx.request());
        String userAgent = ctx.request().getHeader("User-Agent");
        RequestConnection upgrade = new RequestConnection(sourceIp, RequestTransport.isSecure(ctx.request()),
                RequestConnection.headerKeys(ctx.request()));
        // The connection's record, which its authorizer completes and every event of it reads
        ConnectionInfo connection = new ConnectionInfo(connectionId, apiId, stageName, region,
                connectedAt, connectedAt, sourceIp, userAgent);
        connection.setDomainName(domainName);
        if (metrics != null) {
            connection.accountId(accountOf(apiId));
        }

        // Load stage variables (default to empty map if null)
        Map<String, String> stageVariables = stage.getStageVariables() != null
                ? stage.getStageVariables() : Collections.emptyMap();

        // Look up the $connect route
        Route connectRoute = apiGatewayV2Service.findRouteByKey(region, apiId, "$connect");

        if (connectRoute != null && "AWS_IAM".equalsIgnoreCase(connectRoute.getAuthorizationType())) {
            // Checked off the event loop: the check asks IAM, which may block.
            String accountId = regionResolver.getAccountId();
            vertx.<ConnectCheck>executeBlocking(() -> RequestScopes.callAs(accountId, region,
                    () -> iamCheck(method, signedRequest, accountId, connectRoute, connection, upgrade)))
                    .onSuccess(check -> {
                        if (check.refusal() != null) {
                            LOG.debugv("WebSocket upgrade refused by AWS_IAM on API {0}: {1}", apiId,
                                    check.refusal());
                            count(connection, WebSocketMetric.CLIENT_ERROR);
                            refuse(ctx, 403, errorBody(iamMessage(check.verified()), connectionId));
                            return;
                        }
                        keepCaller(ctx, check.verified(), connectRoute);
                        connect(ctx, connectRoute, connection, upgrade, stageVariables);
                    }).onFailure(e -> {
                        LOG.warnv(e, "AWS_IAM check of a WebSocket upgrade failed for API {0}", apiId);
                        refuseConnection(ctx, 500, connection.getConnectionId());
                    });
            return;
        }
        // A route that asks for no caller still keeps one whose signature holds, for the integrations it runs.
        keepCaller(ctx, verify(region, method, signedRequest), connectRoute);
        connect(ctx, connectRoute, connection, upgrade, stageVariables);
    }

    /** The caller a {@code $connect} route's IAM check verified, and why the check refused it, null when it did not. */
    private record ConnectCheck(ExecuteApiSigV4Authorizer.Result verified, String refusal) {
    }

    /** Refuses an upgrade that names no stage of a WebSocket API, so there is no connection to name. */
    private static void refuseUnknown(RoutingContext ctx) {
        refuse(ctx, 403, ApiGatewayExecuteApiHostFilter.FORBIDDEN_BODY);
    }

    /**
     * Refuses a connection that has its id: AWS says why in {@code message}, with the ids of the connection and the
     * request beside it.
     */
    private static void refuseConnection(RoutingContext ctx, int status, String connectionId) {
        String message = switch (status) {
            case 401 -> "Unauthorized";
            case 403 -> "Forbidden";
            default -> "Internal server error";
        };
        refuse(ctx, status, errorBody(message, connectionId));
    }

    private static void refuse(RoutingContext ctx, int status, String body) {
        HttpServerResponse response = ctx.response();
        response.setStatusCode(status);
        response.putHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON);
        response.end(body);
    }

    private static String errorBody(String message, String connectionId) {
        return String.format("{\"message\":\"%s\",\"connectionId\":\"%s\",\"requestId\":\"%s\"}",
                message, connectionId, UUID.randomUUID());
    }

    /**
     * What AWS tells a client the IAM check of a {@code $connect} route refuses. For a signature that does not match
     * AWS goes on with the canonical request and the string to sign, which Floci leaves out as it does for a REST API.
     */
    private static String iamMessage(ExecuteApiSigV4Authorizer.Result verified) {
        return switch (verified.failure()) {
            case MISSING -> "Missing Authentication Token";
            case MISMATCH -> "The request signature we calculated does not match the signature you provided. Check your"
                    + " AWS Secret Access Key and signing method. Consult the service documentation for details.";
            case null, default -> "Forbidden";
        };
    }

    /** The signature of an upgrade request to an API of {@code region}, checked as a REST or HTTP API request's is. */
    private ExecuteApiSigV4Authorizer.Result verify(String region, String method,
                                                    ExecuteApiSigV4Authorizer.Request request) {
        return sigV4Authorizer == null
                ? new ExecuteApiSigV4Authorizer.Result(ExecuteApiSigV4Authorizer.Failure.MISSING, null, null)
                : sigV4Authorizer.authorize(region, method, request, new byte[0]);
    }

    /**
     * Keeps the caller the upgrade verified on the request, for the record {@link #completeUpgrade} registers, and
     * whether the connection's integrations need one: when a caller was verified, or when the route asks for one with
     * IAM enforcement on.
     */
    private void keepCaller(RoutingContext ctx, ExecuteApiSigV4Authorizer.Result verified, Route connectRoute) {
        if (verified.authorized()) {
            ctx.put(VERIFIED_CALLER, verified.identity());
        }
        boolean callerRequired = verified.identity() != null || connectRoute != null
                && "AWS_IAM".equalsIgnoreCase(connectRoute.getAuthorizationType())
                && config.services().iam().enforcementEnabled();
        ctx.put(CALLER_IDENTITY_REQUIRED, callerRequired);
    }

    /**
     * Whether the client asking to connect is refused by a {@code $connect} route under IAM authorization, and the
     * caller it verified: "When you use IAM authorization, you must sign requests with Signature Version 4 (SigV4)", so
     * the upgrade request's signature is verified, as a REST or HTTP API's is, whether IAM enforcement is on or not;
     * with it on, the signing caller's own policies must then allow the route ({@link ExecuteApiResourcePolicy}), with
     * the upgrade's own address and TLS state. A handler built without that check refuses every such client while
     * IAM enforcement is on.
     */
    private ConnectCheck iamCheck(String method, ExecuteApiSigV4Authorizer.Request request, String accountId,
                                  Route connectRoute, ConnectionInfo connection, RequestConnection upgrade) {
        String region = connection.getRegion();
        ExecuteApiSigV4Authorizer.Result signed = verify(region, method, request);
        if (!signed.authorized()) {
            return new ConnectCheck(signed, signed.failure() + ": " + signed.detail());
        }
        if (resourcePolicy == null) {
            return new ConnectCheck(signed, config.services().iam().enforcementEnabled()
                    ? "no IAM check is configured for the route" : null);
        }
        return new ConnectCheck(signed, resourcePolicy.webSocketRouteRefusal(regionResolver.partitionForRegion(region),
                region, accountId, connection.getApiId(), connection.getStageName(), connectRoute.getRouteKey(),
                AccountResolver.SIGV4_SCHEME + " Credential=" + signed.credential(), upgrade));
    }

    /**
     * Run the {@code $connect} route, if the API has one, through its Lambda REQUEST authorizer where it names one,
     * then its integration where it has one, and complete the upgrade. The authorizer runs whether or not the route has
     * an integration: a route without one is still authorized as it says.
     */
    void connect(RoutingContext ctx, Route connectRoute, ConnectionInfo connection,
                 RequestConnection upgrade, Map<String, String> stageVariables) {
        String apiId = connection.getApiId();
        if (connectRoute != null) {
            if (!ApiGatewayV2Service.routeAuthorizationTypeAllowed("WEBSOCKET", connectRoute.getAuthorizationType())) {
                // A WebSocket route has no other authorization type: one stored as another is refused, not served.
                LOG.warnv("$connect route of WebSocket API {0} names authorization type {1}, which a WebSocket route "
                        + "does not have; refusing the connection", apiId, connectRoute.getAuthorizationType());
                refuseConnection(ctx, 500, connection.getConnectionId());
                return;
            }
            if ("CUSTOM".equals(connectRoute.getAuthorizationType())
                    && (connectRoute.getAuthorizerId() == null || connectRoute.getAuthorizerId().isEmpty())) {
                // A route under CUSTOM authorization connects only on its authorizer's decision, and it names none.
                LOG.warnv("$connect route of WebSocket API {0} uses CUSTOM authorization and names no authorizer; "
                        + "refusing the connection", apiId);
                refuseConnection(ctx, 500, connection.getConnectionId());
                return;
            }
            // Check if the $connect route has a Lambda REQUEST authorizer configured
            if ("CUSTOM".equals(connectRoute.getAuthorizationType())
                    && connectRoute.getAuthorizerId() != null
                    && !connectRoute.getAuthorizerId().isEmpty()) {

                // Build headers and query params from the upgrade request (needed for both authorizer and integration)
                Map<String, List<String>> headers = extractHeaders(ctx);
                Map<String, List<String>> queryParams = extractQueryParams(ctx);

                // Invoke the authorizer on a worker thread (blocking Lambda call)
                final Map<String, String> finalStageVariables = stageVariables;

                vertx.<WebSocketAuthorizerService.AuthorizerResult>executeBlocking(() -> {
                    return authorizerService.invokeAndEvaluate(connection, connectRoute.getAuthorizerId(),
                            headers, queryParams, upgrade, finalStageVariables);
                }).onSuccess(authResult -> {
                    if (!authResult.allowed()) {
                        if (authResult.statusCode() / 100 == 4) {
                            count(connection, WebSocketMetric.CLIENT_ERROR);
                        }
                        refuseConnection(ctx, authResult.statusCode(), connection.getConnectionId());
                        return;
                    }
                    if (lacksRequiredApiKey(ctx, connectRoute, connection, authResult.usageIdentifierKey())) {
                        count(connection, WebSocketMetric.CLIENT_ERROR);
                        refuseConnection(ctx, 403, connection.getConnectionId());
                        return;
                    }
                    // Authorizer allowed — the connection keeps what it returned for every later event
                    connection.setAuthorizer(authResult.authorizer());
                    if (connectRoute.getTarget() == null) {
                        completeUpgrade(ctx, connection);
                        return;
                    }
                    proceedWithConnectIntegration(ctx, connectRoute, connection, finalStageVariables,
                            headers, queryParams, authResult.integrationLatency());
                }).onFailure(e -> {
                    LOG.warnv(e, "Lambda authorizer invocation failed for API {0}: {1}",
                            apiId, e.getMessage());
                    refuseConnection(ctx, 500, connection.getConnectionId());
                });
            } else if (lacksRequiredApiKey(ctx, connectRoute, connection, null)) {
                count(connection, WebSocketMetric.CLIENT_ERROR);
                refuseConnection(ctx, 403, connection.getConnectionId());
            } else if (connectRoute.getTarget() == null) {
                // No authorizer and no integration
                completeUpgrade(ctx, connection);
            } else {
                // No authorizer configured — proceed directly with $connect integration
                Map<String, List<String>> headers = extractHeaders(ctx);
                Map<String, List<String>> queryParams = extractQueryParams(ctx);
                proceedWithConnectIntegration(ctx, connectRoute, connection, stageVariables,
                        headers, queryParams, 0);
            }
        } else {
            // No $connect route — complete the upgrade directly
            completeUpgrade(ctx, connection);
        }
    }

    /**
     * Whether the {@code $connect} route requires an API key and the client gave none that a usage plan of the stage
     * holds. The key is read as the API's key selection expression says, whose only two values AWS supports are the
     * {@code x-api-key} header and the key a Lambda authorizer returned, checked once the client is authorized as a
     * REST API's is.
     */
    private boolean lacksRequiredApiKey(RoutingContext ctx, Route connectRoute, ConnectionInfo connection,
                                        String usageIdentifierKey) {
        if (!connectRoute.isApiKeyRequired()) {
            return false;
        }
        String region = connection.getRegion();
        String apiId = connection.getApiId();
        String key = KEY_FROM_AUTHORIZER.equals(apiGatewayV2Service.getApi(region, apiId).getApiKeySelectionExpression())
                ? usageIdentifierKey : ctx.request().getHeader("x-api-key");
        return apiGatewayService == null
                || apiGatewayService.resolveApiKey(region, apiId, connection.getStageName(), key).isEmpty();
    }

    /**
     * The address the upgrade request was made from, as {@link RequestSourceAddress} reads it: with TLS on, the
     * client Floci's TLS proxy accepted rather than the loopback end of the proxy's own connection. Loopback when the
     * connection names none, so the authorizer's {@code aws:SourceIp} and the connection's identity keep the address
     * they had.
     */
    private String sourceIp(HttpServerRequest request) {
        String address = RequestSourceAddress.of(request, proxyPeers);
        return address != null ? address : "127.0.0.1";
    }

    /**
     * Proceed with the $connect integration invocation after authorizer check. {@code authorizerLatency} is how long
     * the connection's authorizer took, 0 without one.
     */
    private void proceedWithConnectIntegration(RoutingContext ctx, Route connectRoute, ConnectionInfo connection,
                                               Map<String, String> stageVariables,
                                               Map<String, List<String>> headers,
                                               Map<String, List<String>> queryParams,
                                               long authorizerLatency) {
        String region = connection.getRegion();
        String apiId = connection.getApiId();
        String stageName = connection.getStageName();
        String connectionId = connection.getConnectionId();
        // Resolve the $connect integration
        String integrationId = parseIntegrationId(connectRoute.getTarget());
        Integration integration;
        try {
            integration = apiGatewayV2Service.getIntegration(region, apiId, integrationId);
        } catch (AwsException e) {
            LOG.warnv("$connect integration {0} not found for API {1}", integrationId, apiId);
            count(connection, WebSocketMetric.EXECUTION_ERROR);
            refuseConnection(ctx, 500, connectionId);
            return;
        }

        // Build the CONNECT proxy event with what the authorizer returned
        String eventJson = proxyEventBuilder.buildConnectEvent(
                connection, headers, queryParams, stageVariables, authorizerLatency);

        // Execute the blocking Lambda invocation on a worker thread
        final Integration finalIntegration = integration;
        final Map<String, String> finalStageVariables = stageVariables;
        count(connection, WebSocketMetric.CONNECT_COUNT);
        vertx.<WebSocketIntegrationInvoker.IntegrationResult>executeBlocking(() -> {
            return timed(connection, finalIntegration, () -> invokeRouteIntegration(region, apiId, stageName,
                    "$connect", finalIntegration, eventJson, finalStageVariables, ctx.get(VERIFIED_CALLER),
                    !Boolean.FALSE.equals(ctx.get(CALLER_IDENTITY_REQUIRED))));
        }).onSuccess(result -> {
            countAnswer(connection, result);
            // Check for function error (Lambda invocation error)
            if (result.functionError() != null) {
                logFunctionError("$connect", connectionId, result.functionError());
                refuseConnection(ctx, 500, connectionId);
                return;
            }
            // Check the response status code
            if (result.statusCode() >= 200 && result.statusCode() <= 299) {
                // 2xx — complete the WebSocket upgrade with response headers from Lambda
                completeUpgradeWithHeaders(ctx, connection, result.headers());
            } else if (result.statusCode() >= 300 && result.statusCode() <= 599) {
                // The client gets the refusal as the backend gave it: its status code and its body
                LOG.debugv("$connect route refused the upgrade with status {0} for API {1}", result.statusCode(),
                        apiId);
                ctx.response().setStatusCode(result.statusCode());
                ctx.response().end(result.body() == null ? "" : result.body());
            } else {
                LOG.debugv("$connect route returned status {0}, rejecting upgrade with 502 for API {1}",
                        result.statusCode(), apiId);
                refuseConnection(ctx, 502, connectionId);
            }
        }).onFailure(e -> {
            LOG.warnv(e, "$connect integration invocation failed for API {0}: {1}", apiId, e.getMessage());
            count(connection, WebSocketMetric.EXECUTION_ERROR);
            refuseConnection(ctx, 500, connectionId);
        });
    }

    /** Maximum WebSocket frame payload size in bytes (128 KB, matching AWS limit). */
    private static final int MAX_FRAME_PAYLOAD_BYTES = 128 * 1024;

    /** Idle timeout in milliseconds (10 minutes, matching AWS default). */
    private static final long IDLE_TIMEOUT_MS = 10 * 60 * 1000L;

    /** Maximum connection duration in milliseconds (2 hours, matching AWS limit). */
    private static final long MAX_CONNECTION_DURATION_MS = 2 * 60 * 60 * 1000L;

    /**
     * Complete the WebSocket upgrade, register the connection, and attach message/close handlers.
     *
     * <p>The connection is registered before {@code toWebSocket()} writes the 101, as AWS holds the upgrade until
     * {@code $connect} completes: a client that has read the 101 finds its connection through {@code @connections}.
     */
    void completeUpgrade(RoutingContext ctx, ConnectionInfo connection) {
        String connectionId = connection.getConnectionId();
        String apiId = connection.getApiId();
        String stageName = connection.getStageName();
        String region = connection.getRegion();
        long connectedAt = connection.getConnectedAt();
        connection.callerIdentity(ctx.get(VERIFIED_CALLER));
        connection.callerIdentityRequired(!Boolean.FALSE.equals(ctx.get(CALLER_IDENTITY_REQUIRED)));
        // Registered with what its authorizer returned, for every later event
        connectionManager.register(connectionId, connection);
        Future<ServerWebSocket> upgrade;
        try {
            upgrade = ctx.request().toWebSocket();
        } catch (RuntimeException e) {
            connectionManager.unregister(connectionId);
            throw e;
        }
        upgrade.onSuccess(ws -> {
            // Attach text message handler
            ws.textMessageHandler(msg -> {
                // Enforce payload size limit (AWS: 128 KB for WebSocket frames)
                if (msg.length() > MAX_FRAME_PAYLOAD_BYTES) {
                    LOG.debugv("Message exceeds 128 KB limit on connection {0} ({1} bytes)",
                            connectionId, msg.length());
                    safeWriteTextMessage(ws, "{\"message\":\"Message too long\",\"connectionId\":\""
                            + connectionId + "\"}", connectionId);
                    return;
                }
                onMessage(ws, connection, msg, false);
            });

            // Attach binary message handler (AWS supports binary frames with isBase64Encoded=true)
            ws.binaryMessageHandler(buffer -> {
                byte[] data = buffer.getBytes();
                // Enforce payload size limit
                if (data.length > MAX_FRAME_PAYLOAD_BYTES) {
                    LOG.debugv("Binary message exceeds 128 KB limit on connection {0} ({1} bytes)",
                            connectionId, data.length);
                    safeWriteTextMessage(ws, "{\"message\":\"Message too long\",\"connectionId\":\""
                            + connectionId + "\"}", connectionId);
                    return;
                }
                onBinaryMessage(ws, connection, data);
            });

            // Attach close handler
            ws.closeHandler(v -> onClose(ws, connection));

            // With its handlers in place, the socket is published and the posts and closes waiting for it go ahead
            if (!connectionManager.attachSocket(connectionId, ws)) {
                // Removed while the upgrade was completing (a reset): close it without a $disconnect
                ws.closeHandler(null);
                ws.close();
                return;
            }
            LOG.debugv("WebSocket connection {0} established for API {1}/{2}",
                    connectionId, apiId, stageName);

            // Schedule idle timeout check
            scheduleIdleTimeout(connectionId, connectedAt);
        }).onFailure(err -> {
            connectionManager.unregister(connectionId);
            LOG.warnv("WebSocket upgrade failed for connection {0}: {1}",
                    connectionId, err.getMessage());
        });
    }

    /**
     * Complete the WebSocket upgrade with custom response headers from the $connect Lambda.
     * AWS allows the $connect Lambda to return headers that are included in the upgrade response.
     */
    private void completeUpgradeWithHeaders(RoutingContext ctx, ConnectionInfo connection,
                                            Map<String, List<String>> responseHeaders) {
        // Add custom headers to the upgrade response before completing the WebSocket handshake
        if (responseHeaders != null && !responseHeaders.isEmpty()) {
            Set<String> excluded = WebSocketIntegrationInvoker.excludedUpgradeResponseHeaders(responseHeaders);
            for (Map.Entry<String, List<String>> header : responseHeaders.entrySet()) {
                if (excluded.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                List<String> values = header.getValue();
                if (values == null) {
                    continue;
                }
                for (String value : values) {
                    ctx.response().headers().add(header.getKey(), value);
                }
            }
        }
        completeUpgrade(ctx, connection);
    }

    /**
     * Schedule periodic idle timeout and max duration checks for a connection.
     * AWS enforces a 10-minute idle timeout and 2-hour maximum connection duration.
     */
    private void scheduleIdleTimeout(String connectionId, long connectedAt) {
        // Check every 60 seconds
        vertx.setPeriodic(60_000L, timerId -> {
            ConnectionInfo info = connectionManager.getConnectionInfo(connectionId);
            if (info == null) {
                // Connection already closed — cancel the timer
                vertx.cancelTimer(timerId);
                return;
            }

            long now = clock.millis();

            // Check max connection duration (2 hours)
            if (now - connectedAt > MAX_CONNECTION_DURATION_MS) {
                LOG.debugv("Connection {0} exceeded max duration (2h), closing", connectionId);
                vertx.cancelTimer(timerId);
                connectionManager.closeConnection(connectionId);
                return;
            }

            // Check idle timeout (10 minutes since last activity)
            if (now - info.getLastActiveAt() > IDLE_TIMEOUT_MS) {
                LOG.debugv("Connection {0} idle timeout (10m), closing", connectionId);
                vertx.cancelTimer(timerId);
                connectionManager.closeConnection(connectionId);
            }
        });
    }

    /**
     * Handle an incoming WebSocket binary message.
     * Encodes the binary data as base64 and routes it like a text message with isBase64Encoded=true.
     */
    private void onBinaryMessage(ServerWebSocket ws, ConnectionInfo connection, byte[] data) {
        String connectionId = connection.getConnectionId();
        LOG.debugv("Received binary message on connection {0}: {1} bytes", connectionId, data.length);

        // Update lastActiveAt timestamp
        connectionManager.updateLastActiveAt(connectionId);

        // Base64-encode the binary data for the proxy event body
        String base64Body = Base64.getEncoder().encodeToString(data);

        // Route using the base64 body (route selection won't match JSON fields in binary messages,
        // so it will fall through to $default)
        onMessage(ws, connection, base64Body, true);
    }

    /**
     * Handle an incoming WebSocket text message.
     * Routes the message to the appropriate integration based on the API's routeSelectionExpression.
     *
     * @param isBinary if true, the body is base64-encoded binary data and isBase64Encoded should be set in the event
     */
    private void onMessage(ServerWebSocket ws, ConnectionInfo connection, String message, boolean isBinary) {
        String connectionId = connection.getConnectionId();
        String apiId = connection.getApiId();
        String stageName = connection.getStageName();
        String region = connection.getRegion();
        LOG.debugv("Received message on connection {0}: {1}", connectionId, message);

        // Update lastActiveAt timestamp (Requirement 9.1)
        connectionManager.updateLastActiveAt(connectionId);
        count(connection, WebSocketMetric.MESSAGE_COUNT);

        // Load the API to get routeSelectionExpression
        Api api;
        try {
            api = apiGatewayV2Service.getApi(region, apiId);
        } catch (AwsException e) {
            LOG.warnv("Failed to load API {0} for message routing: {1}", apiId, e.getMessage());
            return;
        }

        String routeSelectionExpression = api.getRouteSelectionExpression();

        // Evaluate routeSelectionExpression against the message
        String routeKey = routeSelectionEvaluator.evaluate(routeSelectionExpression, message);

        // Look up matching route
        Route route = null;
        if (routeKey != null) {
            route = apiGatewayV2Service.findRouteByKey(region, apiId, routeKey);
        }

        // Fall back to $default if no match
        if (route == null) {
            route = apiGatewayV2Service.findRouteByKey(region, apiId, "$default");
        }

        // If no route found (no match and no $default)
        if (route == null) {
            count(connection, WebSocketMetric.CLIENT_ERROR);
            // No route key: the message is not JSON or lacks the field the selection expression reads
            String error = routeKey == null ? "Could not route message" : "No route found";
            safeWriteTextMessage(ws, errorBody(error, connectionId), connectionId);
            return;
        }

        // Determine the effective route key for the proxy event
        String effectiveRouteKey = routeKey != null ? routeKey : "$default";

        // Resolve integration
        if (route.getTarget() == null) {
            LOG.debugv("Route {0} has no target integration", route.getRouteKey());
            return;
        }

        String integrationId = parseIntegrationId(route.getTarget());
        Integration integration;
        try {
            integration = apiGatewayV2Service.getIntegration(region, apiId, integrationId);
        } catch (AwsException e) {
            LOG.warnv("Integration {0} not found for route {1}: {2}",
                    integrationId, route.getRouteKey(), e.getMessage());
            count(connection, WebSocketMetric.EXECUTION_ERROR);
            sendIntegrationError(ws, connectionId);
            return;
        }

        // Load stage variables
        Map<String, String> stageVariables = Collections.emptyMap();
        try {
            Stage stage = apiGatewayV2Service.getStage(region, apiId, stageName);
            if (stage.getStageVariables() != null) {
                stageVariables = stage.getStageVariables();
            }
        } catch (AwsException e) {
            LOG.debugv("Failed to load stage {0} for stage variables: {1}", stageName, e.getMessage());
        }

        // The caller the upgrade verified is read from the manager's record, so a connection the manager no longer
        // holds, as after a reset, carries none and is refused where one is required
        ConnectionInfo connectionInfo = connectionManager.getConnectionInfo(connectionId);

        // Build MESSAGE proxy event
        String eventJson = proxyEventBuilder.buildMessageEvent(
                connection, effectiveRouteKey, message, isBinary, stageVariables);

        // Invoke integration on a worker thread to avoid blocking the event loop
        final Integration finalIntegration = integration;
        final Map<String, String> finalStageVariables = stageVariables;
        final Route finalRoute = route;
        final String finalConnectionId = connectionId;
        boolean twoWay = answersClient(region, apiId, route);
        vertx.executeBlocking(() -> {
            return timed(connection, finalIntegration, () -> invokeRouteIntegration(region, apiId, stageName,
                    finalRoute.getRouteKey(), finalIntegration, eventJson, finalStageVariables,
                    connectionInfo == null ? null : connectionInfo.callerIdentity(),
                    connectionInfo == null || connectionInfo.callerIdentityRequired()));
        }).onSuccess(result -> {
            countAnswer(connection, result);
            if (result.functionError() != null) {
                logFunctionError(finalRoute.getRouteKey(), finalConnectionId, result.functionError());
            }
            if (result.functionError() != null
                    && (result.body() == null || !twoWay)) {
                sendIntegrationError(ws, finalConnectionId);
                return;
            }
            // Route response handling uses the stored route response.
            if (twoWay && result.body() != null) {
                count(connection, WebSocketMetric.MESSAGE_COUNT);
                try {
                    JsonNode responseJson = objectMapper.readTree(result.body());
                    if (responseJson.has("body")) {
                        String responseBody = JsonNodes.documentText(responseJson.get("body"));
                        safeWriteTextMessage(ws, responseBody, finalConnectionId);
                    } else {
                        // If no "body" field, send the entire body as-is
                        safeWriteTextMessage(ws, result.body(), finalConnectionId);
                    }
                } catch (Exception e) {
                    // If parsing fails, send the raw body
                    LOG.debugv("Failed to parse integration response as JSON, sending raw body: {0}",
                            e.getMessage());
                    safeWriteTextMessage(ws, result.body(), finalConnectionId);
                }
            }
        }).onFailure(e -> {
            warnIntegrationFailed(finalRoute.getRouteKey(), finalConnectionId, e);
            count(connection, WebSocketMetric.EXECUTION_ERROR);
            sendIntegrationError(ws, finalConnectionId);
        });
    }

    private WebSocketIntegrationInvoker.IntegrationResult invokeRouteIntegration(String region, String apiId,
            String stageName, String routeKey, Integration integration, String eventJson,
            Map<String, String> stageVariables, CallerIdentity caller, boolean callerRequired) {
        if (callerRequired || caller != null) {
            return integrationInvoker.invoke(region, apiId, stageName, routeKey, integration, eventJson,
                    stageVariables, Collections.emptyMap(), Collections.emptyMap(), caller);
        }
        return integrationInvoker.invoke(region, apiId, stageName, routeKey, integration, eventJson,
                stageVariables, Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * Runs an integration call, recording how long it took to answer as the stage's {@code IntegrationLatency}, which
     * AWS suppresses for a mock integration.
     */
    private WebSocketIntegrationInvoker.IntegrationResult timed(ConnectionInfo connection, Integration integration,
            Supplier<WebSocketIntegrationInvoker.IntegrationResult> call) {
        if (metrics == null || connection.accountId() == null || "MOCK".equals(integration.getIntegrationType())) {
            return call.get();
        }
        long startedAt = metrics.webSocketIntegrationStarted();
        WebSocketIntegrationInvoker.IntegrationResult result = call.get();
        metrics.webSocketIntegrationFinished(metricsStage(connection), startedAt);
        return result;
    }

    /** Counts one occurrence of {@code metric} for the stage the connection is to, where its metrics are kept. */
    private void count(ConnectionInfo connection, WebSocketMetric metric) {
        if (metrics != null && connection.accountId() != null) {
            metrics.webSocketEvent(metricsStage(connection), metric);
        }
    }

    /** What an integration answered: an {@code IntegrationError} where it reported a function error or a 4XX or 5XX. */
    private void countAnswer(ConnectionInfo connection, WebSocketIntegrationInvoker.IntegrationResult result) {
        if (result.functionError() != null || result.statusCode() >= 400) {
            count(connection, WebSocketMetric.INTEGRATION_ERROR);
        }
    }

    private static WebSocketStage metricsStage(ConnectionInfo connection) {
        return new WebSocketStage(connection.accountId(), connection.getRegion(), connection.getApiId(),
                connection.getStageName());
    }

    /** The account that owns the API, which its events are counted under; the request's own where none holds it. */
    private String accountOf(String apiId) {
        try {
            return apiGatewayV2Service.findApiOwner(apiId).map(ApiGatewayV2Service.ApiOwner::accountId)
                    .orElseGet(regionResolver::getAccountId);
        } catch (AwsException e) {
            LOG.debugv("Could not tell which account owns API {0} for its metrics: {1}", apiId, e.getMessage());
            return regionResolver.getAccountId();
        }
    }

    private void sendIntegrationError(ServerWebSocket ws, String connectionId) {
        safeWriteTextMessage(ws, errorBody("Internal server error", connectionId), connectionId);
    }

    /**
     * Whether a message route sends the integration's reply back to the client. AWS sends it when the route has a
     * route response, with or without a {@code routeResponseSelectionExpression}. Floci also sends it for a route
     * that has only the expression, as it always has, where AWS sends nothing.
     */
    private boolean answersClient(String region, String apiId, Route route) {
        return route.getRouteResponseSelectionExpression() != null
                || !apiGatewayV2Service.getRouteResponses(region, apiId, route.getRouteId()).isEmpty();
    }

    /**
     * Handle WebSocket connection close.
     * Invokes the $disconnect route's Lambda integration (if configured) and then
     * unregisters the connection from the ConnectionManager.
     * Errors during $disconnect invocation are logged but never propagated.
     *
     * AWS behavior: $disconnect is NOT invoked when the close was initiated by the server
     * via the @connections DELETE API. Only client-initiated disconnections trigger $disconnect.
     */
    private void onClose(ServerWebSocket ws, ConnectionInfo connection) {
        String connectionId = connection.getConnectionId();
        String apiId = connection.getApiId();
        String stageName = connection.getStageName();
        String region = connection.getRegion();
        LOG.debugv("WebSocket connection {0} closed", connectionId);

        // Check if this close was initiated by the server via @connections DELETE API.
        // In AWS, server-initiated disconnections do NOT invoke the $disconnect Lambda.
        if (connectionManager.isServerInitiatedClose(connectionId)) {
            LOG.debugv("Skipping $disconnect for server-initiated close on connection {0}", connectionId);
            connectionManager.unregister(connectionId);
            return;
        }

        // The caller the upgrade verified is read from the manager's record, so a connection the manager no longer
        // holds, as after a reset, carries none and is refused where one is required
        ConnectionInfo connectionInfo = connectionManager.getConnectionInfo(connectionId);

        // Unregister the connection IMMEDIATELY so it is gone from the maps right away
        connectionManager.unregister(connectionId);

        // Look up the $disconnect route
        Route disconnectRoute = apiGatewayV2Service.findRouteByKey(region, apiId, "$disconnect");

        if (disconnectRoute != null && disconnectRoute.getTarget() != null) {
            // Load stage variables
            Map<String, String> stageVariables = Collections.emptyMap();
            try {
                Stage stage = apiGatewayV2Service.getStage(region, apiId, stageName);
                if (stage.getStageVariables() != null) {
                    stageVariables = stage.getStageVariables();
                }
            } catch (AwsException e) {
                LOG.debugv("Failed to load stage {0} for $disconnect stage variables: {1}",
                        stageName, e.getMessage());
            }

            // Resolve integration and invoke on a worker thread
            String integrationId = parseIntegrationId(disconnectRoute.getTarget());
            Integration integration;
            try {
                integration = apiGatewayV2Service.getIntegration(region, apiId, integrationId);
            } catch (AwsException e) {
                LOG.warnv("$disconnect integration {0} not found for connection {1}: {2}",
                        integrationId, connectionId, e.getMessage());
                count(connection, WebSocketMetric.EXECUTION_ERROR);
                return;
            }

            // Build DISCONNECT proxy event
            String eventJson = proxyEventBuilder.buildDisconnectEvent(connection, stageVariables);

            // Execute the blocking Lambda invocation on a worker thread
            final Integration finalIntegration = integration;
            final Map<String, String> finalStageVariables = stageVariables;
            vertx.<WebSocketIntegrationInvoker.IntegrationResult>executeBlocking(() -> {
                return timed(connection, finalIntegration, () -> invokeRouteIntegration(region, apiId, stageName,
                        "$disconnect", finalIntegration, eventJson, finalStageVariables,
                        connectionInfo == null ? null : connectionInfo.callerIdentity(),
                        connectionInfo == null || connectionInfo.callerIdentityRequired()));
            }).onComplete(ar -> {
                // $disconnect errors must never prevent cleanup: log and continue
                if (ar.failed()) {
                    LOG.warnv(ar.cause(), "Error invoking $disconnect route for connection {0}: {1}",
                            connectionId, ar.cause().getMessage());
                    count(connection, WebSocketMetric.EXECUTION_ERROR);
                } else {
                    countAnswer(connection, ar.result());
                    if (ar.result().functionError() != null) {
                        logFunctionError("$disconnect", connectionId, ar.result().functionError());
                    }
                }
            });
        }
    }

    /** Logs an integration that failed, once, naming the route and connection it served. */
    private static void warnIntegrationFailed(String routeKey, String connectionId, Throwable failure) {
        LOG.warnv(failure, "Integration invocation failed for route {0} on connection {1}: {2}", routeKey,
                connectionId, failure.getMessage());
    }

    private static void logFunctionError(String routeKey, String connectionId, String error) {
        LOG.debugv("Integration returned function error for route {0} on connection {1}: {2}", routeKey,
                connectionId, error);
    }

    /**
     * Safely write a text message to a WebSocket, catching any exceptions that may occur
     * if the connection is in a closing or closed state.
     */
    private void safeWriteTextMessage(ServerWebSocket ws, String message, String connectionId) {
        try {
            ws.writeTextMessage(message);
        } catch (Exception e) {
            LOG.debugv("Failed to write message to connection {0}: {1}", connectionId, e.getMessage());
        }
    }

    /**
     * Parse the integrationId from a route target string.
     * Target format: "integrations/{integrationId}"
     */
    private String parseIntegrationId(String target) {
        if (target == null) {
            return null;
        }
        if (target.startsWith("integrations/")) {
            return target.substring("integrations/".length());
        }
        return target;
    }

    /**
     * Extract headers from the Vert.x routing context as a multi-value map.
     */
    private Map<String, List<String>> extractHeaders(RoutingContext ctx) {
        Map<String, List<String>> headers = new HashMap<>();
        ctx.request().headers().forEach(entry ->
                headers.computeIfAbsent(entry.getKey(), k -> new ArrayList<>())
                        .add(entry.getValue()));
        return headers;
    }

    /**
     * Extract query parameters from the Vert.x routing context as a multi-value map.
     */
    private Map<String, List<String>> extractQueryParams(RoutingContext ctx) {
        Map<String, List<String>> params = new HashMap<>();
        ctx.queryParams().forEach(entry ->
                params.computeIfAbsent(entry.getKey(), k -> new ArrayList<>())
                        .add(entry.getValue()));
        return params;
    }

    /**
     * Resolve the AWS region from the Vert.x request: the Authorization header's credential, else a presigned
     * query's {@code X-Amz-Credential}, else an execute-api subdomain host, else the default region.
     */
    private String resolveRegionFromVertxRequest(RoutingContext ctx) {
        String authHeader = ctx.request().getHeader("Authorization");
        if (authHeader != null && !authHeader.isEmpty()) {
            // Use a simple JAX-RS HttpHeaders adapter to delegate to RegionResolver
            HttpHeaders headers = new SimpleHttpHeaders(authHeader);
            return regionResolver.resolveRegion(headers);
        }
        // A presigned handshake names its Region in the credential of its query, as a signed
        // request names it in its Authorization header.
        String presigned = SigV4Canonicalization.queryParameters(ctx.request().query()).get("X-Amz-Credential");
        if (presigned != null && !presigned.isEmpty()) {
            return regionResolver.resolveRegionFromPresignedCredential(presigned);
        }
        // Otherwise fall back to the region embedded in an execute-api subdomain host, else the
        // configured default.
        String region = regionResolver.resolveRegionFromHost(resolveRequestHost(ctx));
        return region != null ? region : regionResolver.getDefaultRegion();
    }

    /**
     * Minimal HttpHeaders implementation that provides only the Authorization header.
     * Used to bridge Vert.x request headers to the RegionResolver API.
     */
    private static class SimpleHttpHeaders implements HttpHeaders {
        private final String authorizationHeader;

        SimpleHttpHeaders(String authorizationHeader) {
            this.authorizationHeader = authorizationHeader;
        }

        @Override
        public String getHeaderString(String name) {
            if ("Authorization".equalsIgnoreCase(name)) {
                return authorizationHeader;
            }
            return null;
        }

        @Override
        public List<String> getRequestHeader(String name) {
            if ("Authorization".equalsIgnoreCase(name) && authorizationHeader != null) {
                return List.of(authorizationHeader);
            }
            return Collections.emptyList();
        }

        /** Jakarta REST 4: whether any value of {@code name}, split on {@code valueSeparatorRegex} and trimmed, matches. */
        @Override
        public boolean containsHeaderString(String name, String valueSeparatorRegex, Predicate<String> valuePredicate) {
            for (String value : getRequestHeader(name)) {
                for (String part : value.split(valueSeparatorRegex)) {
                    if (valuePredicate.test(part.trim())) {
                        return true;
                    }
                }
            }
            return false;
        }

        @Override
        public MultivaluedMap<String, String> getRequestHeaders() {
            return new MultivaluedHashMap<>();
        }

        @Override
        public List<MediaType> getAcceptableMediaTypes() {
            return Collections.emptyList();
        }

        @Override
        public List<Locale> getAcceptableLanguages() {
            return Collections.emptyList();
        }

        @Override
        public MediaType getMediaType() {
            return null;
        }

        @Override
        public Locale getLanguage() {
            return null;
        }

        @Override
        public Map<String, Cookie> getCookies() {
            return Collections.emptyMap();
        }

        @Override
        public Date getDate() {
            return null;
        }

        @Override
        public int getLength() {
            return -1;
        }
    }
}
