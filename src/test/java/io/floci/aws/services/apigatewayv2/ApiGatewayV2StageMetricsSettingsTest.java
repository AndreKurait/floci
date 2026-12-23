package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the metrics of an HTTP API ask of a stage: whether it exists, and whether a route has detailed metrics on, by
 * the route's own setting or else the stage's default.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ApiGatewayV2StageMetricsSettingsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private ApiGatewayV2Service service;
    private String apiId;

    @BeforeEach
    void setUp() {
        service = ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);
        apiId = service.createApi(REGION, Map.of("name", "metrics-api", "protocolType", "HTTP")).getApiId();
    }

    @Test
    void aStageThatWasCreatedExists() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod"));

        assertTrue(service.stageExists(REGION, apiId, "prod"));
    }

    @Test
    void aStageThatWasNeverCreatedDoesNotExist() {
        assertFalse(service.stageExists(REGION, apiId, "prod"));
        assertFalse(service.stageExists(REGION, "other", "prod"));
    }

    @Test
    void aStageWithNoSettingsHasNoDetailedMetrics() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod"));

        assertFalse(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
    }

    @Test
    void theDefaultOfTheStageAppliesToEveryRoute() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod",
                "defaultRouteSettings", Map.of("detailedMetricsEnabled", true)));

        assertTrue(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
        assertTrue(service.detailedMetricsEnabled(REGION, apiId, "prod", "$default"));
    }

    @Test
    void aRouteSettingBeatsTheDefaultOfTheStage() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod",
                "defaultRouteSettings", Map.of("detailedMetricsEnabled", true),
                "routeSettings", Map.of("GET /orders", Map.of("detailedMetricsEnabled", false))));

        assertFalse(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
        assertTrue(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /items"));
    }

    @Test
    void aRouteWithItsOwnSettingAloneHasDetailedMetricsOnlyWhereItSaysSo() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod",
                "routeSettings", Map.of("GET /orders", Map.of("detailedMetricsEnabled", true))));

        assertTrue(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
        assertFalse(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /items"));
    }

    @Test
    void aRouteSettingThatNamesNoDetailedMetricsLeavesTheDefaultInForce() {
        service.createStage(REGION, apiId, Map.of("stageName", "prod",
                "defaultRouteSettings", Map.of("detailedMetricsEnabled", true),
                "routeSettings", Map.of("GET /orders", Map.of("throttlingBurstLimit", 10))));

        assertTrue(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
    }

    @Test
    void aStageThatWasNeverCreatedHasNoDetailedMetrics() {
        assertFalse(service.detailedMetricsEnabled(REGION, apiId, "prod", "GET /orders"));
    }
}
