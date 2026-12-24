package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketMetric;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.WebSocketStage;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiGatewayMetricsActivityTest {

    private static final long MILLI = 1_000_000L;
    private static final Series API = new Series(Scope.API, null, null);
    private static final Series STAGE = new Series(Scope.STAGE, null, null);
    private static final Series ORDERS = new Series(Scope.METHOD, "GET", "/orders");

    private AtomicLong nanos;
    private ApiGatewayMetricsActivity activity;

    @BeforeEach
    void setUp() {
        nanos = new AtomicLong(1_000 * MILLI);
        activity = new ApiGatewayMetricsActivity(nanos::get);
    }

    @Test
    void aRequestCountsAsOneSampleOfEveryMetricItHasUnderTheApiAndTheStage() {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.integrationStarted();
        nanos.addAndGet(30 * MILLI);
        activity.integrationFinished();
        nanos.addAndGet(10 * MILLI);
        activity.finish(200);

        Map<Series, Map<String, MetricSamples>> series = onlyStage();

        assertEquals(Set.of(API, STAGE), series.keySet());
        for (Series key : List.of(API, STAGE)) {
            Map<String, MetricSamples> samples = series.get(key);
            assertSamples(samples.get("Count"), 1, 1);
            assertSamples(samples.get("4XXError"), 1, 0);
            assertSamples(samples.get("5XXError"), 1, 0);
            assertSamples(samples.get("Latency"), 1, 40);
            assertSamples(samples.get("IntegrationLatency"), 1, 30);
            assertFalse(samples.containsKey("CacheHitCount"));
            assertFalse(samples.containsKey("CacheMissCount"));
        }
    }

    @Test
    void anErrorStatusCountsInItsClassAndNotTheOther() {
        request(404, 5);
        request(502, 5);
        request(200, 5);

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);

        assertSamples(samples.get("Count"), 3, 3);
        assertSamples(samples.get("4XXError"), 3, 1);
        assertSamples(samples.get("5XXError"), 3, 1);
    }

    @Test
    void theSamplesOfSeveralRequestsKeepTheirMinimumAndMaximum() {
        request(200, 10);
        request(200, 50);
        request(200, 30);

        MetricDatum latency = onlyStage().get(STAGE).get("Latency").datum("Latency", "Milliseconds", List.of(), 0);

        assertEquals(3, latency.getSampleCount());
        assertEquals(90, latency.getSum(), 0.001);
        assertEquals(10, latency.getMinimum(), 0.001);
        assertEquals(50, latency.getMaximum(), 0.001);
    }

    @Test
    void aRequestWithoutAnIntegrationHasNoIntegrationLatency() {
        request(403, 5);

        assertFalse(onlyStage().get(STAGE).containsKey("IntegrationLatency"));
    }

    @Test
    void aMethodWithDetailedMetricsHasItsOwnSeriesAsWell() {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.method("GET", "/orders");
        nanos.addAndGet(5 * MILLI);
        activity.finish(500);

        Map<Series, Map<String, MetricSamples>> series = onlyStage();

        assertEquals(3, series.size());
        assertSamples(series.get(ORDERS).get("Count"), 1, 1);
        assertSamples(series.get(ORDERS).get("5XXError"), 1, 1);
        assertSamples(series.get(ORDERS).get("Latency"), 1, 5);
    }

    @Test
    void aMethodWithoutDetailedMetricsHasNoSeriesOfItsOwn() {
        request(200, 5);

        assertNull(onlyStage().get(ORDERS));
    }

    @Test
    void cacheAnswersCountAsHitsAndMissesOnlyForRequestsThatConsultedTheCache() {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.cache(true);
        activity.finish(200);
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.cache(false);
        activity.finish(200);
        request(200, 1);

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);

        assertSamples(samples.get("CacheHitCount"), 1, 1);
        assertSamples(samples.get("CacheMissCount"), 1, 1);
        assertSamples(samples.get("Count"), 3, 3);
    }

    @Test
    void aRequestThatNeverReachedAStageCountsNowhere() {
        activity.begin();
        nanos.addAndGet(5 * MILLI);
        activity.finish(404);

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void finishingWithoutBeginningCountsNothing() {
        activity.finish(200);

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void aFinishedRequestDoesNotLeakIntoTheNextOneOnTheSameThread() {
        request(500, 5);
        activity.begin();
        activity.finish(200);

        assertEquals(1, activity.drain().size());
        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void eachStageHasItsOwnSamples() {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.finish(200);
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "dev");
        activity.finish(200);

        List<Drained> drained = activity.drain();

        assertEquals(2, drained.size());
        for (Drained stage : drained) {
            assertSamples(stage.series().get(STAGE).get("Count"), 1, 1);
        }
    }

    @Test
    void drainingStartsTheNextTickEmpty() {
        request(200, 5);

        assertEquals(1, activity.drain().size());
        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void anHttpStageCountsUnderTheNamesAnHttpApiUses() {
        activity.begin();
        activity.httpStage("111111111111", "eu-west-1", "abc123", "prod");
        activity.integrationStarted();
        nanos.addAndGet(30 * MILLI);
        activity.integrationFinished();
        nanos.addAndGet(10 * MILLI);
        activity.finish(503, () -> 250);

        Map<Series, Map<String, MetricSamples>> series = onlyStage();

        assertEquals(Set.of(API, STAGE), series.keySet());
        for (Series key : List.of(API, STAGE)) {
            Map<String, MetricSamples> samples = series.get(key);
            assertSamples(samples.get("Count"), 1, 1);
            assertSamples(samples.get("4xx"), 1, 0);
            assertSamples(samples.get("5xx"), 1, 1);
            assertSamples(samples.get("Latency"), 1, 40);
            assertSamples(samples.get("IntegrationLatency"), 1, 30);
            assertSamples(samples.get("DataProcessed"), 1, 250);
            assertFalse(samples.containsKey("4XXError"));
            assertFalse(samples.containsKey("5XXError"));
            assertFalse(samples.containsKey("CacheHitCount"));
        }
    }

    @Test
    void anHttpClientErrorCountsAs4xxAndNotAs5xx() {
        activity.begin();
        activity.httpStage("111111111111", "eu-west-1", "abc123", "prod");
        activity.finish(404, () -> 0);

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);

        assertSamples(samples.get("4xx"), 1, 1);
        assertSamples(samples.get("5xx"), 1, 0);
        assertSamples(samples.get("DataProcessed"), 1, 0);
        assertFalse(samples.containsKey("IntegrationLatency"));
    }

    @Test
    void anHttpRouteWithDetailedMetricsHasItsOwnSeriesAsWell() {
        activity.begin();
        activity.httpStage("111111111111", "eu-west-1", "abc123", "prod");
        activity.method("GET", "/orders");
        activity.finish(200, () -> 64);

        Map<Series, Map<String, MetricSamples>> series = onlyStage();

        assertEquals(3, series.size());
        assertSamples(series.get(ORDERS).get("Count"), 1, 1);
        assertSamples(series.get(ORDERS).get("DataProcessed"), 1, 64);
    }

    @Test
    void theBytesOfARestStageAreNeverAsked() {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        activity.finish(200, () -> {
            throw new AssertionError("a REST stage publishes no DataProcessed");
        });

        assertFalse(onlyStage().get(STAGE).containsKey("DataProcessed"));
    }

    @Test
    void theBytesOfARequestThatNeverReachedAStageAreNeverAsked() {
        activity.begin();
        activity.finish(404, () -> {
            throw new AssertionError("a request that counts nowhere moves no counted bytes");
        });

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void anHttpAndARestStageOfTheSameIdsKeepSeparateSamples() {
        activity.begin();
        activity.httpStage("111111111111", "eu-west-1", "abc123", "prod");
        activity.finish(200, () -> 1);
        request(200, 5);

        assertEquals(2, activity.drain().size());
    }

    @Test
    void aWebSocketEventCountsOnceUnderTheApiAndTheStage() {
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.CONNECT_COUNT);
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.MESSAGE_COUNT);
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.MESSAGE_COUNT);
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.CLIENT_ERROR);
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.INTEGRATION_ERROR);
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.EXECUTION_ERROR);

        List<Drained> drained = activity.drain();

        assertEquals(1, drained.size());
        assertTrue(drained.getFirst().stage().webSocket());
        assertFalse(drained.getFirst().stage().http());
        assertEquals("abc123", drained.getFirst().stage().apiId());
        assertEquals("prod", drained.getFirst().stage().stageName());
        assertEquals(Set.of(API, STAGE), drained.getFirst().series().keySet());
        for (Series key : List.of(API, STAGE)) {
            Map<String, MetricSamples> samples = drained.getFirst().series().get(key);
            assertEquals(Set.of("ConnectCount", "MessageCount", "ClientError", "IntegrationError", "ExecutionError"),
                    samples.keySet());
            assertSamples(samples.get("ConnectCount"), 1, 1);
            assertSamples(samples.get("MessageCount"), 2, 2);
            assertSamples(samples.get("ClientError"), 1, 1);
            assertSamples(samples.get("IntegrationError"), 1, 1);
            assertSamples(samples.get("ExecutionError"), 1, 1);
        }
    }

    @Test
    void aWebSocketIntegrationCallRecordsItsLatencyInMilliseconds() {
        long startedAt = activity.webSocketIntegrationStarted();
        nanos.addAndGet(30 * MILLI);
        activity.webSocketIntegrationFinished(webSocketStage(), startedAt);

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);

        assertEquals(Set.of("IntegrationLatency"), samples.keySet());
        assertSamples(samples.get("IntegrationLatency"), 1, 30);
    }

    @Test
    void aWebSocketStageAndAnHttpStageOfTheSameIdsKeepSeparateSamples() {
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.MESSAGE_COUNT);
        activity.begin();
        activity.httpStage("111111111111", "eu-west-1", "abc123", "prod");
        activity.finish(200, () -> 1);

        assertEquals(2, activity.drain().size());
    }

    @Test
    void aWebSocketEventDoesNotLeakIntoTheNextTick() {
        activity.webSocketEvent(webSocketStage(), WebSocketMetric.CONNECT_COUNT);

        assertEquals(1, activity.drain().size());
        assertTrue(activity.drain().isEmpty());
    }

    private static WebSocketStage webSocketStage() {
        return new WebSocketStage("111111111111", "eu-west-1", "abc123", "prod");
    }

    private void request(int status, long latencyMillis) {
        activity.begin();
        activity.stage("111111111111", "eu-west-1", "abc123", "shop", "prod");
        nanos.addAndGet(latencyMillis * MILLI);
        activity.finish(status);
    }

    private Map<Series, Map<String, MetricSamples>> onlyStage() {
        List<Drained> drained = activity.drain();
        assertEquals(1, drained.size());
        assertEquals("abc123", drained.getFirst().stage().apiId());
        assertEquals("prod", drained.getFirst().stage().stageName());
        return drained.getFirst().series();
    }

    private static void assertSamples(MetricSamples samples, long count, double sum) {
        assertNotNull(samples);
        assertEquals(count, samples.count(), "count");
        assertEquals(sum, samples.sum(), 0.001, "sum");
    }
}
