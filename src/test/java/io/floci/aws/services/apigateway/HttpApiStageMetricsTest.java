package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * What a request to an HTTP API stage adds to the AWS/ApiGateway metrics the stage publishes: the count, the error
 * classes, the integration's latency and the bytes moved, by the API, the stage and, where detailed metrics are on,
 * the route; and what is not counted at all.
 */
class HttpApiStageMetricsTest extends HttpExecuteFixture {

    private static final Series API = new Series(Scope.API, null, null);
    private static final Series STAGE = new Series(Scope.STAGE, null, null);

    @BeforeEach
    void setUp() {
        metrics = new ApiGatewayMetricsActivity();
        route.setRouteKey("POST /items");
        integration.setCredentialsArn(null);
        when(gateway.findMatchingRoute(REGION, "api", "POST", "/items")).thenReturn(route);
        when(gateway.stageExists(REGION, "api", "test")).thenReturn(true);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/test/items"));
        answeringWith(200, "hello");
    }

    @Test
    void aServedRequestCountsUnderTheApiAndTheStageWithTheBytesItMoved() {
        assertEquals(200, post("abcd"));

        Drained drained = onlyStage();

        assertTrue(drained.stage().http());
        assertEquals("api", drained.stage().apiId());
        assertEquals("test", drained.stage().stageName());
        assertEquals(OWNER, drained.stage().accountId());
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
        functionAnswers("{\"statusCode\":" + status + ",\"body\":\"" + body + "\"}");
    }

    private int post(String body) {
        try (Response response = controller().dispatch("POST", "api", "test", "items", headers, uri,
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
