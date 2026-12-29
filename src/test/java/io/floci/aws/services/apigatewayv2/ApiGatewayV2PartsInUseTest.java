package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A route targets an integration its API has, and an integration or a deployment that is in use stays. */
class ApiGatewayV2PartsInUseTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private ApiGatewayV2Service service;
    private String apiId;
    private String integrationId;

    @BeforeEach
    void setUp() {
        service = ApiGatewayV2ServiceFixture.service(new InMemoryStorageFactory(ACCOUNT), REGION, ACCOUNT);
        apiId = createApi();
        integrationId = createIntegration(apiId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"backend", "arn:aws:lambda:us-east-1:000000000000:function:backend", "integrations/"})
    void aTargetOfAnotherFormIsRefused(String target) {
        assertTargetRefused(target, "Unexpected or malformed target in route %s. Correct format should be "
                + "integrations/<integration_id>.");
    }

    @Test
    void aTargetTheApiDoesNotHaveIsRefused() {
        String elsewhere = createIntegration(createApi());
        for (String id : List.of("abc1234", elsewhere)) {
            assertTargetRefused("integrations/" + id, "Unable to find route target of type integrations with ID " + id);
        }
    }

    private void assertTargetRefused(String target, String message) {
        assertRefused("BadRequestException", message.formatted("null"),
                () -> service.createRoute(REGION, apiId, Map.of("routeKey", "GET /items", "target", target)));
        assertEquals(List.of(), service.getRoutes(REGION, apiId));

        String routeId = createRoute(integrationId);
        assertRefused("BadRequestException", message.formatted(routeId), () -> service.updateRoute(REGION, apiId,
                routeId, Map.of("routeKey", "GET /moved", "target", target)));
        Route route = service.getRoute(REGION, apiId, routeId);
        assertEquals("integrations/" + integrationId, route.getTarget());
        assertEquals("GET /items", route.getRouteKey());
        service.deleteRoute(REGION, apiId, routeId);
    }

    @Test
    void aStoredRouteKeepsATargetTheApiDoesNotHave() {
        Route stored = service.getRoute(REGION, apiId, createRoute(integrationId));
        stored.setTarget("integrations/gone");
        service.restoreRoute(REGION, apiId, stored);

        service.updateRoute(REGION, apiId, stored.getRouteId(),
                Map.of("target", "integrations/gone", "operationName", "list"));
        Route route = service.getRoute(REGION, apiId, stored.getRouteId());
        assertEquals("integrations/gone", route.getTarget());
        assertEquals("list", route.getOperationName());

        service.updateRoute(REGION, apiId, stored.getRouteId(), Map.of("target", "integrations/" + integrationId));
        assertEquals("integrations/" + integrationId,
                service.getRoute(REGION, apiId, stored.getRouteId()).getTarget());
    }

    @Test
    void anIntegrationARouteTargetsStays() {
        String routeId = createRoute(integrationId);
        assertRefused("ConflictException", 409, "Cannot delete Integration because it is referenced by the following "
                + "Routes with Ids: [" + routeId + "]", () -> service.deleteIntegration(REGION, apiId, integrationId));
        assertEquals(integrationId, service.getIntegration(REGION, apiId, integrationId).getIntegrationId());

        service.deleteRoute(REGION, apiId, routeId);
        service.deleteIntegration(REGION, apiId, integrationId);
        assertEquals(List.of(), service.getIntegrations(REGION, apiId));
    }

    @Test
    void aDeploymentAStageServesStays() {
        String first = service.createDeployment(REGION, apiId, Map.of()).getDeploymentId();
        service.createStage(REGION, apiId, Map.of("stageName", "live", "deploymentId", first));
        assertRefused("BadRequestException", "Active stages pointing to this deployment must be moved or deleted",
                () -> service.deleteDeployment(REGION, apiId, first));
        assertEquals(first, service.getDeployment(REGION, apiId, first).getDeploymentId());

        String second = service.createDeployment(REGION, apiId, Map.of("stageName", "live")).getDeploymentId();
        service.deleteDeployment(REGION, apiId, first);
        assertEquals(1, service.getDeployments(REGION, apiId).size());
        assertEquals(second, service.getStage(REGION, apiId, "live").getDeploymentId());

        service.deleteStage(REGION, apiId, "live");
        service.deleteDeployment(REGION, apiId, second);
        assertEquals(List.of(), service.getDeployments(REGION, apiId));
    }

    @Test
    void aRouteNeedsNoTarget() {
        assertNull(service.createRoute(REGION, apiId, Map.of("routeKey", "GET /items")).getTarget());
    }

    private String createApi() {
        return service.createApi(REGION, Map.of("name", "parts", "protocolType", "HTTP")).getApiId();
    }

    private String createIntegration(String api) {
        return service.createIntegration(REGION, api, Map.of("integrationType", "HTTP_PROXY", "integrationMethod",
                "GET", "integrationUri", "https://a.example", "payloadFormatVersion", "1.0")).getIntegrationId();
    }

    private String createRoute(String integration) {
        return service.createRoute(REGION, apiId,
                Map.of("routeKey", "GET /items", "target", "integrations/" + integration)).getRouteId();
    }
}
