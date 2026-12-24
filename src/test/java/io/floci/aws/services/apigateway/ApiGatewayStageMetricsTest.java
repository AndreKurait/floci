package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Drained;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Scope;
import io.floci.aws.services.apigateway.ApiGatewayMetricsActivity.Series;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ManualClock;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static io.floci.aws.testing.AllowingAuthorizers.allowing;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What a request through a REST stage leaves in the activity that feeds its AWS/ApiGateway metrics: one sample of
 * Count, Latency and the error classes under the API and the stage, the integration's latency when one ran, the
 * cache's hits and misses, and a series per method where the stage has detailed metrics on.
 */
class ApiGatewayStageMetricsTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "111122223333";
    private static final Series API = new Series(Scope.API, null, null);
    private static final Series STAGE = new Series(Scope.STAGE, null, null);
    private static final Series ROOT_GET = new Series(Scope.METHOD, "GET", "/");

    private ApiGatewayService gateway;
    private LambdaService lambda;
    private ApiGatewayMetricsActivity activity;
    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uri;

    @BeforeEach
    void setUp() {
        gateway = mock(ApiGatewayService.class);
        lambda = mock(LambdaService.class);
        backend(200);
        ServiceCallAuthorizer direct = mock(ServiceCallAuthorizer.class);
        when(direct.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        CallerCallAuthorizer callers = mock(CallerCallAuthorizer.class);
        when(callers.authorizeAnonymousResource(anyString(), anyString(), any(), anyBoolean()))
                .thenReturn(IamPolicyEvaluator.Decision.ALLOW);
        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());
        uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/execute-api/api/prod/"));
        activity = new ApiGatewayMetricsActivity();
        controller = new ApiGatewayExecuteController(gateway, null, null, lambda,
                new RegionResolver(REGION, OWNER), JacksonConfig.jsonMapper(), null, null, null, null, null,
                new ApiGatewayExecuteRouteContext(), null, new RequestContext(), null, null, null, direct,
                mock(ServiceRoleCallAuthorizer.class), callers, null, new HttpProxyInvoker(),
                new ManualClock(Instant.parse("2026-03-04T05:06:07.890Z")),
                allowing(ApiGatewayIntegrationAuthorizer.class), mock(ExecuteApiResourcePolicy.class), null,
                activity);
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

        assertEquals("shop", activity.drain().getFirst().stage().apiName());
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
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, ("{\"statusCode\":" + status + ",\"body\":\"x\"}")
                        .getBytes(StandardCharsets.UTF_8), null, "request"));
    }

    /** A REST API named shop whose GET / proxies to a function, deployed to the stage prod. */
    private void api(boolean cached, boolean detailedMetrics) {
        Integration integration = new Integration();
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        MethodConfig method = new MethodConfig();
        method.setAuthorizationType("NONE");
        method.setMethodIntegration(integration);
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId("root");
        resource.setPath("/");
        resource.setResourceMethods(Map.of("GET", method));
        RestApi restApi = new RestApi();
        restApi.setName("shop");
        when(gateway.resolveRestApiRegion(REGION, "api")).thenReturn(REGION);
        when(gateway.getRestApi(REGION, "api")).thenReturn(restApi);
        when(gateway.getResources(REGION, "api")).thenReturn(List.of(resource));
        Stage stage = new Stage();
        stage.setStageName("prod");
        if (cached || detailedMetrics) {
            MethodSetting setting = new MethodSetting();
            setting.setCachingEnabled(cached);
            setting.setCacheTtlInSeconds(300);
            setting.setMetricsEnabled(detailedMetrics);
            stage.getMethodSettings().put("*/*", setting);
        }
        stage.setCacheClusterEnabled(cached);
        when(gateway.stageWithResponseCache(REGION, "api", "prod")).thenReturn(
                new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
        when(gateway.getStage(REGION, "api", "prod")).thenReturn(stage);
    }

    private int get(String proxy) {
        try (Response response = controller.dispatch("GET", "api", "prod", proxy, headers, uri, new byte[0])) {
            return response.getStatus();
        }
    }

    private Map<Series, Map<String, MetricSamples>> onlyStage() {
        List<Drained> drained = activity.drain();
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
