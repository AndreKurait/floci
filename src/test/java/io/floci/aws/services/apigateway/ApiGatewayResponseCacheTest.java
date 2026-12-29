package io.floci.aws.services.apigateway;

import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.Integration;
import io.floci.aws.services.apigateway.model.MethodConfig;
import io.floci.aws.services.apigateway.model.MethodSetting;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigateway.model.Stage;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ManualClock;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The stage response cache of the REST execute path. A backend call is a Lambda invocation here, so a
 * response served from the cache shows as an invocation that did not happen. The controller runs on a
 * clock that moves only when the test advances it, so a TTL boundary is an exact instant.
 */
class ApiGatewayResponseCacheTest extends RestExecuteFixture {

    private static final int TTL_SECONDS = 300;

    private final ManualClock time = new ManualClock(Instant.parse("2026-03-04T05:06:07.890Z"));

    @BeforeEach
    void setUp() {
        clock = time;
        direct = allowServiceCalls();
    }

    @Test
    void aSecondRequestToTheSameStageIsServedFromTheCache() {
        api("api", "root", null, "prod");

        assertEquals(200, get("api", "prod"));
        assertEquals(200, get("api", "prod"));

        verifyBackendCalls(1);
    }

    @Test
    void twoStagesOfOneApiDoNotShareACachedResponse() {
        api("api", "root", null, "prod", "blue");

        assertEquals(200, get("api", "prod"));
        assertEquals(200, get("api", "blue"));

        verifyBackendCalls(2);
    }

    @Test
    void twoApisWithTheSameCacheNamespaceDoNotShareACachedResponse() {
        api("api", "root", "reports", "prod");
        api("other", "other-root", "reports", "prod");

        assertEquals(200, get("api", "prod"));
        assertEquals(200, get("other", "prod"));

        verifyBackendCalls(2);
    }

    @Test
    void aCachedResponseIsStillServedOneMillisecondBeforeItsTtlEnds() {
        api("api", "root", null, "prod");
        assertEquals(200, get("api", "prod"));

        time.advance(Duration.ofSeconds(TTL_SECONDS).minusMillis(1));

        assertEquals(200, get("api", "prod"));
        verifyBackendCalls(1);
    }

    @Test
    void aCachedResponseIsNoLongerServedOnceItsTtlHasElapsed() {
        api("api", "root", null, "prod");
        assertEquals(200, get("api", "prod"));

        time.advance(Duration.ofSeconds(TTL_SECONDS));

        assertEquals(200, get("api", "prod"));
        verifyBackendCalls(2);
    }

    @Test
    void aResponseCachedAfterAnExpiryLivesForAFullTtlFromThatRequest() {
        api("api", "root", null, "prod");
        assertEquals(200, get("api", "prod"));
        time.advance(Duration.ofSeconds(TTL_SECONDS));
        assertEquals(200, get("api", "prod"));

        time.advance(Duration.ofSeconds(TTL_SECONDS).minusMillis(1));
        assertEquals(200, get("api", "prod"));
        verifyBackendCalls(2);

        time.advance(Duration.ofMillis(1));
        assertEquals(200, get("api", "prod"));
        verifyBackendCalls(3);
    }

    @Test
    void aCachedResponseKeepsEveryValueOfARepeatedHeader() {
        when(lambda.invokeTarget(anyString(), anyString(), any(byte[].class), any())).thenReturn(
                new InvokeResult(200, null, ("{\"statusCode\":200,\"multiValueHeaders\":{\"X-Trace\":[\"a\",\"b\"]},"
                        + "\"body\":\"ok\"}").getBytes(StandardCharsets.UTF_8), null, "request"));
        api("api", "root", null, "prod");

        List<String> fromBackend = traceHeaderOfGet("api", "prod");
        List<String> fromCache = traceHeaderOfGet("api", "prod");

        assertEquals(List.of("a", "b"), fromBackend);
        assertEquals(fromBackend, fromCache);
        verifyBackendCalls(1);
    }

    @Test
    void anHttpApiProxyEventCarriesOneReadingOfTheControllerClock() throws Exception {
        String event = controller().buildV2ProxyEvent("GET", "/orders", "GET /orders", "api", REGION, "prod",
                headers, uri, new byte[0], "request-1");

        JsonNode context = mapper.readTree(event).path("requestContext");
        assertEquals(clock.instant().toEpochMilli(), context.path("timeEpoch").asLong());
        assertEquals("04/Mar/2026:05:06:07 +0000", context.path("time").asString());
    }

    /** A REST API whose GET / proxies to a function, deployed to cache-enabled stages. */
    private void api(String apiId, String resourceId, String cacheNamespace, String... stageNames) {
        Integration integration = new Integration();
        integration.setType("AWS_PROXY");
        integration.setUri("backend:live");
        integration.setCacheNamespace(cacheNamespace);
        MethodConfig method = new MethodConfig();
        method.setAuthorizationType("NONE");
        method.setMethodIntegration(integration);
        ApiGatewayResource resource = new ApiGatewayResource();
        resource.setId(resourceId);
        resource.setPath("/");
        resource.setResourceMethods(Map.of("GET", method));
        when(gateway.resolveRestApiRegion(REGION, apiId)).thenReturn(REGION);
        when(gateway.getRestApi(REGION, apiId)).thenReturn(new RestApi());
        when(gateway.getResources(REGION, apiId)).thenReturn(List.of(resource));
        for (String stageName : stageNames) {
            MethodSetting caching = new MethodSetting();
            caching.setCachingEnabled(true);
            caching.setCacheTtlInSeconds(TTL_SECONDS);
            Stage stage = new Stage();
            stage.setStageName(stageName);
            stage.setCacheClusterEnabled(true);
            stage.getMethodSettings().put("*/*", caching);
            when(gateway.getStage(REGION, apiId, stageName)).thenReturn(stage);
            when(gateway.stageWithResponseCache(REGION, apiId, stageName)).thenReturn(
                    new ApiGatewayService.StageWithResponseCache(stage, new ConcurrentHashMap<>()));
        }
    }

    private int get(String apiId, String stageName) {
        try (Response response = controller().dispatch("GET", apiId, stageName, "", headers, uri, new byte[0])) {
            return response.getStatus();
        }
    }

    private List<String> traceHeaderOfGet(String apiId, String stageName) {
        try (Response response = controller().dispatch("GET", apiId, stageName, "", headers, uri, new byte[0])) {
            return response.getStringHeaders().get("X-Trace");
        }
    }

    private void verifyBackendCalls(int expected) {
        verify(lambda, times(expected)).invokeTarget(anyString(), anyString(), any(byte[].class), any());
    }
}
