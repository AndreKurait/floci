package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** API Gateway names a missing resource in words of its own for each kind of resource. */
@QuarkusTest
class ApiGatewayV2NotFoundMessageTest {

    private static final String ACCOUNT = "000000000000";

    private String apiId;
    private String routeId;
    private String integrationId;

    @BeforeEach
    void createApi() {
        apiId = create("/v2/apis", """
                {"name":"not-found","protocolType":"WEBSOCKET","routeSelectionExpression":"$request.body.action"}
                """, "apiId");
        routeId = create("/v2/apis/" + apiId + "/routes", "{\"routeKey\":\"$default\"}", "routeId");
        integrationId = create("/v2/apis/" + apiId + "/integrations", "{\"integrationType\":\"MOCK\"}",
                "integrationId");
    }

    @AfterEach
    void deleteApi() {
        given().when().delete("/v2/apis/" + apiId).then().statusCode(204);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            /missing | Invalid API identifier specified {account}:missing
            /{api}/authorizers/missing | Invalid Authorizer identifier specified
            /{api}/routes/missing | Invalid route identifier specified
            /{api}/integrations/missing | Invalid Integration identifier specified
            /{api}/stages/missing | Invalid stage identifier specified
            /{api}/deployments/missing | Invalid Deployment identifier specified
            /{api}/models/missing | Invalid model identifier specified: missing
            /{api}/routes/{route}/routeresponses/missing | Invalid route response specified
            /{api}/integrations/{integration}/integrationresponses/missing \
            | IntegrationResponse with ID missing is not present in integration with ID {integration}
            """)
    void aReadOfAMissingResourceNamesItsKind(String path, String message) {
        given()
                .when().get("/v2/apis" + filled(path))
                .then().statusCode(404).body("message", equalTo(filled(message)));
    }

    @Test
    void aTagOperationOnAMissingApiSaysTheResourceWasNotFound() {
        String tags = "/v2/tags/arn:aws:apigateway:us-east-1::/apis/missing";

        given().contentType(ContentType.JSON).body("{\"tags\":{\"team\":\"blue\"}}")
                .when().post(tags)
                .then().statusCode(404).body("message", equalTo("Resource was not found"));
        given()
                .when().get(tags)
                .then().statusCode(404).body("message", equalTo("Resource was not found"));
    }

    private String filled(String template) {
        return template.replace("{api}", apiId).replace("{route}", routeId).replace("{integration}", integrationId)
                .replace("{account}", ACCOUNT);
    }

    private static String create(String path, String body, String id) {
        return given().contentType(ContentType.JSON).body(body)
                .when().post(path)
                .then().statusCode(201).extract().path(id);
    }
}
