package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Api;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a request to an HTTP API stage adds to the AWS/ApiGateway metrics the stage publishes: the count, the error
 * classes, the integration's latency and the bytes moved, by the API, the stage and, where detailed metrics are on,
 * the route; and what is not counted at all.
 */
class HttpApiStageMetricsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Series API = new Series(Scope.API, null, null);
    private static final Series STAGE = new Series(Scope.STAGE, null, null);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Api api = new Api();
    private final Route route = new Route();
    private final Integration integration = new Integration();
    private ApiGatewayV2Service gateway;
    private LambdaService lambda;
    private ApiGatewayMetricsActivity metrics;
    private HttpHeaders headers;
    private UriInfo uri;
    private ApiGatewayExecuteController controller;

    @BeforeEach
    void setUp() {
        gateway = mock(ApiGatewayV2Service.class);
        lambda = mock(LambdaService.class);
        metrics = new ApiGatewayMetricsActivity();
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        CurrentVertxRequest currentVertxRequest = mock(CurrentVertxRequest.class);
        RoutingContext routingContext = mock(RoutingContext.class);
        HttpServerRequest request = mock(HttpServerRequest.class);
        HttpConnection connection = mock(HttpConnection.class);
        SocketAddress remoteAddress = mock(SocketAddress.class);
        when(currentVertxRequest.getCurrent()).thenReturn(routingContext);
        when(routingContext.request()).thenReturn(request);
        when(request.connection()).thenReturn(connection);
        when(connection.remoteAddress()).thenReturn(remoteAddress);
        when(remoteAddress.hostAddress()).thenReturn("127.0.0.1");
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/test/items"));

        route.setRouteKey("POST /items");
        route.setAuthorizationType("NONE");
        route.setTarget("integrations/backend");
        integration.setIntegrationType("AWS_PROXY");
        integration.setIntegrationUri("backend:live");
        integration.setPayloadFormatVersion("2.0");
        when(gateway.getApi(REGION, "api")).thenReturn(api);
        when(gateway.findMatchingRoute(REGION, "api", "POST", "/items")).thenReturn(route);
        when(gateway.getIntegration(REGION, "api", "backend")).thenReturn(integration);
        when(gateway.stageExists(REGION, "api", "test")).thenReturn(true);
        answeringWith(200, "hello");

        ApiGatewayExecuteRouteContext routeContext = new ApiGatewayExecuteRouteContext(currentVertxRequest);
        routeContext.routeToHttpApi(REGION);
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        controller = new ApiGatewayExecuteController(null, null, gateway, lambda,
                new RegionResolver(REGION, ACCOUNT), mapper, null, null, null, null, null,
                routeContext, null, requestContext, null, null,
                new AuthorizerPolicyEvaluator(new IamPolicyEvaluator(mapper)),
                mock(ServiceCallAuthorizer.class), mock(ServiceRoleCallAuthorizer.class), null, null,
                new HttpProxyInvoker(), Clock.systemUTC(), allowing(ApiGatewayIntegrationAuthorizer.class),
                mock(ExecuteApiResourcePolicy.class), null, metrics);
    }

    @Test
    void aServedRequestCountsUnderTheApiAndTheStageWithTheBytesItMoved() {
        assertEquals(200, post("abcd"));

        Drained drained = onlyStage();

        assertTrue(drained.stage().http());
        assertEquals("api", drained.stage().apiId());
        assertEquals("test", drained.stage().stageName());
        assertEquals(ACCOUNT, drained.stage().accountId());
        assertEquals(Set.of(API, STAGE), drained.series().keySet());
        for (Series key : List.of(API, STAGE)) {
            Map<String, MetricSamples> samples = drained.series().get(key);
            assertSamples(samples.get("Count"), 1, 1);
            assertSamples(samples.get("4xx"), 1, 0);
            assertSamples(samples.get("5xx"), 1, 0);
            assertSamples(samples.get("DataProcessed"), 1, 9);
            assertNotNull(samples.get("Latency"));
            assertNotNull(samples.get("IntegrationLatency"), "the Lambda call is the integration");
            assertFalse(samples.containsKey("4XXError"));
        }
    }

    @Test
    void aBackendFailureCountsAs5xx() {
        answeringWith(503, "down");

        assertEquals(503, post("abcd"));

        Map<String, MetricSamples> samples = onlyStage().series().get(STAGE);
        assertSamples(samples.get("5xx"), 1, 1);
        assertSamples(samples.get("4xx"), 1, 0);
    }

    @Test
    void aBackendRefusalCountsAs4xx() {
        answeringWith(429, "slow down");

        assertEquals(429, post("abcd"));

        Map<String, MetricSamples> samples = onlyStage().series().get(STAGE);
        assertSamples(samples.get("4xx"), 1, 1);
        assertSamples(samples.get("5xx"), 1, 0);
    }

    @Test
    void aRequestNoRouteMatchesCountsAs4xxWithNoIntegrationLatency() {
        when(gateway.findMatchingRoute(REGION, "api", "POST", "/items")).thenReturn(null);

        assertEquals(404, post("abcd"));

        Map<String, MetricSamples> samples = onlyStage().series().get(STAGE);
        assertSamples(samples.get("Count"), 1, 1);
        assertSamples(samples.get("4xx"), 1, 1);
        assertFalse(samples.containsKey("IntegrationLatency"));
        assertTrue(samples.get("DataProcessed").sum() >= 4, "at least the request body");
    }

    @Test
    void aRouteWithDetailedMetricsHasItsOwnSeriesUnderItsVerbAndPath() {
        when(gateway.detailedMetricsEnabled(REGION, "api", "test", "POST /items")).thenReturn(true);

        assertEquals(200, post("abcd"));

        Map<Series, Map<String, MetricSamples>> series = onlyStage().series();
        assertEquals(Set.of(API, STAGE, new Series(Scope.METHOD, "POST", "/items")), series.keySet());
        assertSamples(series.get(new Series(Scope.METHOD, "POST", "/items")).get("Count"), 1, 1);
    }

    @Test
    void theDefaultRouteWithDetailedMetricsIsNamedDefaultForBoth() {
        route.setRouteKey("$default");
        when(gateway.detailedMetricsEnabled(REGION, "api", "test", "$default")).thenReturn(true);

        assertEquals(200, post("abcd"));

        assertTrue(onlyStage().series().containsKey(new Series(Scope.METHOD, "$default", "$default")));
    }

    @Test
    void aRouteWithoutDetailedMetricsHasNoSeriesOfItsOwn() {
        assertEquals(200, post("abcd"));

        assertEquals(Set.of(API, STAGE), onlyStage().series().keySet());
    }

    @Test
    void aStageThatDoesNotExistCountsNothing() {
        when(gateway.stageExists(REGION, "api", "test")).thenReturn(false);

        post("abcd");

        assertTrue(metrics.drain().isEmpty());
    }

    @Test
    void anApiWithItsEndpointDisabledCountsNothing() {
        api.setDisableExecuteApiEndpoint(true);

        assertEquals(403, post("abcd"));

        assertTrue(metrics.drain().isEmpty());
    }

    @Test
    void anApiThatDoesNotExistCountsNothing() {
        when(gateway.getApi(REGION, "api")).thenThrow(new AwsException("NotFoundException", "gone", 404));
        when(gateway.findMatchingRoute(REGION, "api", "POST", "/items")).thenReturn(null);

        assertEquals(404, post("abcd"));

        assertTrue(metrics.drain().isEmpty());
    }

    private void answeringWith(int status, String body) {
        String payload = "{\"statusCode\":" + status + ",\"body\":\"" + body + "\"}";
        when(lambda.invokeTarget(eq(REGION), anyString(), any(byte[].class), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "request"));
    }

    private int post(String body) {
        try (Response response = controller.dispatch("POST", "api", "test", "items", headers, uri,
                body.getBytes(StandardCharsets.UTF_8))) {
            return response.getStatus();
        }
    }

    private Drained onlyStage() {
        List<Drained> drained = metrics.drain();
        assertEquals(1, drained.size());
        return drained.getFirst();
    }

    private static void assertSamples(MetricSamples samples, long count, double sum) {
        assertNotNull(samples);
        assertEquals(count, samples.count(), "count");
        assertEquals(sum, samples.sum(), 0.001, "sum");
    }
}
