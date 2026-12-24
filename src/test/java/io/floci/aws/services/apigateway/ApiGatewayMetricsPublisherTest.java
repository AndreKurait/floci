package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketMetric;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketStage;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.Answers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The AWS/ApiGateway metrics as the API Gateway developer guide lists them for a REST API stage: Count, Latency,
 * IntegrationLatency, 4XXError, 5XXError and the cache counts under {@code ApiName}, {@code ApiName, Stage} and, for a
 * method with detailed metrics, {@code ApiName, Method, Resource, Stage}, found by the query an alarm on them runs; and
 * for an HTTP API stage 4xx, 5xx, Count, Latency, IntegrationLatency and DataProcessed under {@code ApiId},
 * {@code ApiId, Stage} and, for a route with detailed metrics, {@code ApiId, Method, Resource, Stage}; and for a
 * WebSocket API stage ConnectCount, MessageCount, ClientError, IntegrationError, ExecutionError and IntegrationLatency
 * under {@code ApiId} and {@code ApiId, Stage}.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApiGatewayMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111111111111";
    private static final String NAMESPACE = "AWS/ApiGateway";

    private ApiGatewayMetricsActivity activity;
    private CloudWatchMetricsService cloudWatch;
    private ApiGatewayMetricsPublisher publisher;

    @BeforeEach
    void setUp() {
        RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
        activity = new ApiGatewayMetricsActivity();
        cloudWatch = new CloudWatchMetricsService(new InMemoryStorageFactory(ACCOUNT), resolver);
        publisher = new ApiGatewayMetricsPublisher(activity, cloudWatch,
                mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS));
    }

    @Test
    void aStageWithRequestsPublishesEachMetricUnderTheApiAndTheStage() {
        request("shop", "prod", 200, null, null);
        request("shop", "prod", 500, null, null);
        request("shop", "prod", 404, null, null);
        Instant tick = tick();

        publisher.publish(tick);

        for (List<Dimension> dimensions : List.of(api("shop"), apiStage("shop", "prod"))) {
            assertSamples(datapoint("Count", dimensions, tick), 3, 3, "Count");
            assertSamples(datapoint("4XXError", dimensions, tick), 3, 1, "Count");
            assertSamples(datapoint("5XXError", dimensions, tick), 3, 1, "Count");
            Datapoint latency = datapoint("Latency", dimensions, tick);
            assertNotNull(latency);
            assertAll(
                    () -> assertEquals(3, latency.sampleCount(), "SampleCount"),
                    () -> assertEquals("Milliseconds", latency.unit(), "Unit"),
                    () -> assertTrue(latency.minimum() <= latency.maximum(), "Minimum <= Maximum"),
                    () -> assertTrue(latency.extendedStatistics().get("p50") <= latency.maximum(), "percentile"));
        }
    }

    @Test
    void aRequestThatRanAnIntegrationPublishesItsLatencyInMilliseconds() {
        activity.begin();
        activity.stage(ACCOUNT, REGION, "abc123", "shop", "prod");
        activity.integrationStarted();
        activity.integrationFinished();
        activity.finish(200);
        request("shop", "prod", 403, null, null);
        Instant tick = tick();

        publisher.publish(tick);

        Datapoint integration = datapoint("IntegrationLatency", apiStage("shop", "prod"), tick);
        assertNotNull(integration);
        assertAll(
                () -> assertEquals(1, integration.sampleCount(), "only the request that ran an integration"),
                () -> assertEquals("Milliseconds", integration.unit(), "Unit"));
        assertSamples(datapoint("Count", apiStage("shop", "prod"), tick), 2, 2, "Count");
    }

    @Test
    void aMethodWithDetailedMetricsPublishesUnderItsMethodAndResource() {
        request("shop", "prod", 200, "GET", "/orders");
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> method = List.of(new Dimension("ApiName", "shop"), new Dimension("Method", "GET"),
                new Dimension("Resource", "/orders"), new Dimension("Stage", "prod"));
        assertSamples(datapoint("Count", method, tick), 1, 1, "Count");
        assertSamples(datapoint("Count", apiStage("shop", "prod"), tick), 1, 1, "Count");
    }

    @Test
    void cacheCountsPublishUnderTheStage() {
        activity.begin();
        activity.stage(ACCOUNT, REGION, "abc123", "shop", "prod");
        activity.cache(true);
        activity.finish(200);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("CacheHitCount", apiStage("shop", "prod"), tick), 1, 1, "Count");
        assertNull(datapoint("CacheMissCount", apiStage("shop", "prod"), tick));
    }

    @Test
    void anAlarmQueryOnTheStageSeesTheMetric() {
        request("shop", "prod", 502, null, null);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics(NAMESPACE, "5XXError", apiStage("shop", "prod"),
                minute.minusSeconds(60), minute.plusSeconds(120), 60, List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void theApiNameDimensionDropsCharactersOutsideAsciiAndFallsBackToTheId() {
        request("caf\u00e9 shop", "prod", 200, null, null);
        request("\u5546\u5e97", "dev", 200, null, null);
        Instant tick = tick();

        publisher.publish(tick);

        assertSamples(datapoint("Count", apiStage("caf shop", "prod"), tick), 1, 1, "Count");
        assertSamples(datapoint("Count", apiStage("abc123", "dev"), tick), 1, 1, "Count");
    }

    @Test
    void aStageWithNoRequestPublishesNothing() {
        request("shop", "prod", 200, null, null);
        Instant first = tick();
        publisher.publish(first);
        Instant second = first.plusSeconds(60);

        publisher.publish(second);

        assertNull(datapoint("Count", apiStage("shop", "prod"), second));
    }

    @Test
    void anHttpApiStagePublishesItsMetricsUnderTheApiIdAndTheStage() {
        httpRequest("prod", 200, null, 100);
        httpRequest("prod", 404, null, 20);
        httpRequest("prod", 503, null, 5);
        Instant tick = tick();

        publisher.publish(tick);

        for (List<Dimension> dimensions : List.of(apiId(), apiIdStage("prod"))) {
            assertSamples(datapoint("Count", dimensions, tick), 3, 3, "Count");
            assertSamples(datapoint("4xx", dimensions, tick), 3, 1, "Count");
            assertSamples(datapoint("5xx", dimensions, tick), 3, 1, "Count");
            assertSamples(datapoint("DataProcessed", dimensions, tick), 3, 125, "Bytes");
            Datapoint latency = datapoint("Latency", dimensions, tick);
            assertNotNull(latency);
            assertEquals("Milliseconds", latency.unit());
        }
    }

    @Test
    void anHttpApiStagePublishesNoneOfTheRestNames() {
        httpRequest("prod", 500, null, 1);
        Instant tick = tick();

        publisher.publish(tick);

        assertNull(datapoint("4XXError", apiIdStage("prod"), tick));
        assertNull(datapoint("5XXError", apiIdStage("prod"), tick));
        assertNull(datapoint("Count", apiStage("shop", "prod"), tick));
    }

    @Test
    void aRestStageDoesNotPublishDataProcessed() {
        request("shop", "prod", 200, null, null);
        Instant tick = tick();

        publisher.publish(tick);

        assertNull(datapoint("DataProcessed", apiStage("shop", "prod"), tick));
    }

    @Test
    void anHttpRouteWithDetailedMetricsPublishesUnderItsMethodAndResource() {
        httpRequest("prod", 200, "GET /orders/{id}", 10);
        Instant tick = tick();

        publisher.publish(tick);

        List<Dimension> route = List.of(new Dimension("ApiId", "abc123"), new Dimension("Method", "GET"),
                new Dimension("Resource", "/orders/{id}"), new Dimension("Stage", "prod"));
        assertSamples(datapoint("Count", route, tick), 1, 1, "Count");
        assertSamples(datapoint("Count", apiIdStage("prod"), tick), 1, 1, "Count");
    }

    @Test
    void anHttpApiIntegrationPublishesItsLatency() {
        activity.begin();
        activity.httpStage(ACCOUNT, REGION, "abc123", "prod");
        activity.integrationStarted();
        activity.integrationFinished();
        activity.finish(200);
        Instant tick = tick();

        publisher.publish(tick);

        Datapoint integration = datapoint("IntegrationLatency", apiIdStage("prod"), tick);
        assertNotNull(integration);
        assertEquals("Milliseconds", integration.unit());
    }

    @Test
    void anAlarmQueryOnTheHttpApiStageSeesTheMetric() {
        httpRequest("prod", 500, null, 1);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics(NAMESPACE, "5xx", apiIdStage("prod"),
                minute.minusSeconds(60), minute.plusSeconds(120), 60, List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    @Test
    void aWebSocketStagePublishesItsEventsUnderTheApiIdAndTheStage() {
        webSocketEvent(WebSocketMetric.CONNECT_COUNT);
        webSocketEvent(WebSocketMetric.MESSAGE_COUNT);
        webSocketEvent(WebSocketMetric.MESSAGE_COUNT);
        webSocketEvent(WebSocketMetric.CLIENT_ERROR);
        webSocketEvent(WebSocketMetric.INTEGRATION_ERROR);
        webSocketEvent(WebSocketMetric.EXECUTION_ERROR);
        Instant tick = tick();

        publisher.publish(tick);

        for (List<Dimension> dimensions : List.of(apiId(), apiIdStage("prod"))) {
            assertSamples(datapoint("ConnectCount", dimensions, tick), 1, 1, "Count");
            assertSamples(datapoint("MessageCount", dimensions, tick), 2, 2, "Count");
            assertSamples(datapoint("ClientError", dimensions, tick), 1, 1, "Count");
            assertSamples(datapoint("IntegrationError", dimensions, tick), 1, 1, "Count");
            assertSamples(datapoint("ExecutionError", dimensions, tick), 1, 1, "Count");
        }
    }

    @Test
    void aWebSocketIntegrationPublishesItsLatencyInMilliseconds() {
        WebSocketStage stage = new WebSocketStage(ACCOUNT, REGION, "abc123", "prod");
        activity.webSocketIntegrationFinished(stage, activity.webSocketIntegrationStarted());
        Instant tick = tick();

        publisher.publish(tick);

        Datapoint integration = datapoint("IntegrationLatency", apiIdStage("prod"), tick);
        assertNotNull(integration);
        assertAll(
                () -> assertEquals(1, integration.sampleCount(), "SampleCount"),
                () -> assertEquals("Milliseconds", integration.unit(), "Unit"));
    }

    @Test
    void aWebSocketStagePublishesNeitherTheRestNorTheHttpNames() {
        webSocketEvent(WebSocketMetric.MESSAGE_COUNT);
        Instant tick = tick();

        publisher.publish(tick);

        assertNull(datapoint("Count", apiIdStage("prod"), tick));
        assertNull(datapoint("4xx", apiIdStage("prod"), tick));
        assertNull(datapoint("4XXError", apiIdStage("prod"), tick));
        assertNull(datapoint("MessageCount", apiStage("abc123", "prod"), tick));
    }

    @Test
    void anAlarmQueryOnTheWebSocketStageSeesTheMetric() {
        webSocketEvent(WebSocketMetric.EXECUTION_ERROR);
        Instant tick = tick();
        publisher.publish(tick);
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);

        List<Datapoint> points = cloudWatch.getMetricStatistics(NAMESPACE, "ExecutionError", apiIdStage("prod"),
                minute.minusSeconds(60), minute.plusSeconds(120), 60, List.of("Sum"), null, REGION);

        assertEquals(1, points.size());
        assertEquals(1, points.getFirst().sum());
    }

    private void webSocketEvent(WebSocketMetric metric) {
        activity.webSocketEvent(new WebSocketStage(ACCOUNT, REGION, "abc123", "prod"), metric);
    }

    private void httpRequest(String stageName, int status, String routeKey, long bytes) {
        activity.begin();
        activity.httpStage(ACCOUNT, REGION, "abc123", stageName);
        if (routeKey != null) {
            String[] parts = routeKey.split("\\s+", 2);
            activity.method(parts[0], parts[1]);
        }
        activity.finish(status, () -> bytes);
    }

    private static List<Dimension> apiId() {
        return List.of(new Dimension("ApiId", "abc123"));
    }

    private static List<Dimension> apiIdStage(String stageName) {
        return List.of(new Dimension("ApiId", "abc123"), new Dimension("Stage", stageName));
    }

    private void request(String apiName, String stageName, int status, String httpMethod, String resource) {
        activity.begin();
        activity.stage(ACCOUNT, REGION, "abc123", apiName, stageName);
        if (httpMethod != null) {
            activity.method(httpMethod, resource);
        }
        activity.finish(status);
    }

    private static List<Dimension> api(String apiName) {
        return List.of(new Dimension("ApiName", apiName));
    }

    private static List<Dimension> apiStage(String apiName, String stageName) {
        return List.of(new Dimension("ApiName", apiName), new Dimension("Stage", stageName));
    }

    private static Instant tick() {
        return Instant.now().truncatedTo(ChronoUnit.MINUTES).plusSeconds(1);
    }

    /** The datapoint a tick at {@code tick} published, under the minute that had just ended. */
    private Datapoint datapoint(String metricName, List<Dimension> dimensions, Instant tick) {
        Instant minute = tick.minusSeconds(30).truncatedTo(ChronoUnit.MINUTES);
        List<Datapoint> points = cloudWatch.getMetricStatistics(NAMESPACE, metricName, dimensions, minute,
                minute.plusSeconds(60), 60, List.of("Sum", "p50"), null, REGION);
        assertTrue(points.size() <= 1, metricName + " has " + points.size() + " datapoints");
        return points.isEmpty() ? null : points.getFirst();
    }

    private static void assertSamples(Datapoint point, double sampleCount, double sum, String unit) {
        assertNotNull(point);
        assertAll(
                () -> assertEquals(sampleCount, point.sampleCount(), "SampleCount"),
                () -> assertEquals(sum, point.sum(), "Sum"),
                () -> assertEquals(unit, point.unit(), "Unit"));
    }
}
