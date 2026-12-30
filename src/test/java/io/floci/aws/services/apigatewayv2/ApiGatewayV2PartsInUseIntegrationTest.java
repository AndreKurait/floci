package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static io.restassured.http.ContentType.JSON;
import static org.hamcrest.Matchers.equalTo;

/** What a route or a stage of an HTTP API uses is not deleted before it. */
@QuarkusTest
class ApiGatewayV2PartsInUseIntegrationTest {

    private String api;

    @BeforeEach
    void createApi() {
        api = "/v2/apis/" + create("/v2/apis", Map.of("name", "in-use", "protocolType", "HTTP"), "apiId");
    }

    @AfterEach
    void deleteApi() {
        given().delete(api).then().statusCode(204);
    }

    @Test
    void anIntegrationStaysWhileARouteTargetsIt() {
        String id = create(api + "/integrations", Map.of("integrationType", "HTTP_PROXY", "integrationMethod", "GET",
                "integrationUri", "https://backend.example.com", "payloadFormatVersion", "1.0"), "integrationId");
        String route = create(api + "/routes",
                Map.of("routeKey", "GET /items", "target", "integrations/" + id), "routeId");

        refused(api + "/integrations/" + id, 409, "ConflictException", "Cannot delete Integration because it is "
                + "referenced by the following Routes with Ids: [" + route + "]");

        deleted(api + "/routes/" + route);
        deleted(api + "/integrations/" + id);
    }

    @Test
    void aDeploymentStaysWhileAStageServesIt() {
        String first = create(api + "/deployments", Map.of(), "deploymentId");
        create(api + "/stages", Map.of("stageName", "live", "deploymentId", first), "stageName");
        String inUse = "Active stages pointing to this deployment must be moved or deleted";

        refused(api + "/deployments/" + first, 400, "BadRequestException", inUse);

        String second = create(api + "/deployments", Map.of("stageName", "live"), "deploymentId");
        deleted(api + "/deployments/" + first);
        refused(api + "/deployments/" + second, 400, "BadRequestException", inUse);
        deleted(api + "/stages/live");
        deleted(api + "/deployments/" + second);
    }

    private static void refused(String part, int status, String code, String message) {
        given().delete(part).then().statusCode(status)
                .body("__type", equalTo(code))
                .body("message", equalTo(message));
        given().get(part).then().statusCode(200);
    }

    private static void deleted(String part) {
        given().delete(part).then().statusCode(204);
        given().get(part).then().statusCode(404);
    }

    private static String create(String path, Map<String, Object> request, String id) {
        return given().contentType(JSON).body(request).post(path).then().statusCode(201).extract().path(id);
    }
}
