package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.testing.ManualClock;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * What a request through a REST stage leaves in the activity that feeds its AWS/ApiGateway metrics: one sample of
 * Count, Latency and the error classes under the API and the stage, the integration's latency when one ran, the
 * cache's hits and misses, and a series per method where the stage has detailed metrics on.
 */
class ApiGatewayStageMetricsTest extends RestExecuteFixture {

    private static final Series API = new Series(Scope.API, null, null);
    private static final Series STAGE = new Series(Scope.STAGE, null, null);
    private static final Series ROOT_GET = new Series(Scope.METHOD, "GET", "/");

    @BeforeEach
    void setUp() {
        metrics = new ApiGatewayMetricsActivity();
        clock = new ManualClock(Instant.parse("2026-03-04T05:06:07.890Z"));
        direct = allowServiceCalls();
        restApi.setName("shop");
        stage.setStageName("prod");
        resource.setResourceMethods(Map.of("GET", method));
        backend(200);
    }

    @Test
    void aRequestCountsUnderTheApiAndTheStageWithTheLatencyOfItsIntegration() {
        api(false, false);

        assertEquals(200, get(""));

        Map<Series, Map<String, MetricSamples>> series = onlyStage();
        assertEquals(2, series.size());
        for (Series key : List.of(API, STAGE)) {
            Map<String, MetricSamples> samples = series.get(key);
            assertSamples(samples.get("Count"), 1, 1);
            assertSamples(samples.get("4XXError"), 1, 0);
            assertSamples(samples.get("5XXError"), 1, 0);
            assertSamples(samples.get("Latency"), 1, -1);
            assertSamples(samples.get("IntegrationLatency"), 1, -1);
            assertFalse(samples.containsKey("CacheHitCount"));
        }
    }

    @Test
    void theApiIsNamedByItsName() {
        api(false, false);

        get("");

        assertEquals("shop", metrics.drain().getFirst().stage().apiName());
    }

    @Test
    void aBackendThatAnswersWithAServerErrorCountsAs5XX() {
        api(false, false);
        backend(503);

        assertEquals(503, get(""));

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);
        assertSamples(samples.get("5XXError"), 1, 1);
        assertSamples(samples.get("4XXError"), 1, 0);
    }

    @Test
    void aRequestToAPathNoResourceMatchesCountsAs4XXAndRanNoIntegration() {
        api(false, false);

        int status = get("missing");

        assertEquals(403, status);
        Map<String, MetricSamples> samples = onlyStage().get(STAGE);
        assertSamples(samples.get("Count"), 1, 1);
        assertSamples(samples.get("4XXError"), 1, 1);
        assertFalse(samples.containsKey("IntegrationLatency"));
    }

    @Test
    void aSecondRequestAnsweredByTheCacheCountsAsAHitAndRunsNoIntegration() {
        api(true, false);

        assertEquals(200, get(""));
        assertEquals(200, get(""));

        Map<String, MetricSamples> samples = onlyStage().get(STAGE);
        assertSamples(samples.get("Count"), 2, 2);
        assertSamples(samples.get("CacheMissCount"), 1, 1);
        assertSamples(samples.get("CacheHitCount"), 1, 1);
        assertEquals(1, samples.get("IntegrationLatency").count(), "the cached answer ran no integration");
    }

    @Test
    void aStageWithDetailedMetricsAlsoCountsUnderTheMethodAndResource() {
        api(false, true);

        assertEquals(200, get(""));

        Map<Series, Map<String, MetricSamples>> series = onlyStage();
        assertEquals(3, series.size());
        assertSamples(series.get(ROOT_GET).get("Count"), 1, 1);
        assertSamples(series.get(ROOT_GET).get("IntegrationLatency"), 1, -1);
    }

    @Test
    void aStageWithoutDetailedMetricsHasNoMethodSeries() {
        api(false, false);

        get("");

        assertTrue(onlyStage().keySet().stream().noneMatch(key -> key.scope() == Scope.METHOD));
    }

    private void backend(int status) {
        functionAnswers("{\"statusCode\":" + status + ",\"body\":\"x\"}");
    }

    /** Has the stage {@code prod} cache its responses and publish each method's own metrics. */
    private void api(boolean cached, boolean detailedMetrics) {
        MethodSetting setting = new MethodSetting();
        setting.setCachingEnabled(cached);
        setting.setCacheTtlInSeconds(300);
        setting.setMetricsEnabled(detailedMetrics);
        if (cached || detailedMetrics) {
            stage.getMethodSettings().put("*/*", setting);
        }
        stage.setCacheClusterEnabled(cached);
    }

    private int get(String proxy) {
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/" + proxy));
        try (Response response = controller().dispatch("GET", "api", "prod", proxy, headers, uri, new byte[0])) {
            return response.getStatus();
        }
    }

    private Map<Series, Map<String, MetricSamples>> onlyStage() {
        List<Drained> drained = metrics.drain();
        assertEquals(1, drained.size());
        assertEquals("api", drained.getFirst().stage().apiId());
        assertEquals("prod", drained.getFirst().stage().stageName());
        return drained.getFirst().series();
    }

    /** {@code sum} below zero asserts only that there is a sample of the count: a latency is never exact. */
    private static void assertSamples(MetricSamples samples, long count, double sum) {
        assertNotNull(samples);
        assertEquals(count, samples.count(), "count");
        if (sum >= 0) {
            assertEquals(sum, samples.sum(), 0.001, "sum");
        }
    }
}
