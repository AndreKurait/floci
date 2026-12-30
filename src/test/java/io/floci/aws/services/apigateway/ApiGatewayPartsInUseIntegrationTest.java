package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static io.restassured.http.ContentType.JSON;
import static org.hamcrest.Matchers.equalTo;

/** What a method or a stage of a REST API uses is not deleted before it. */
@QuarkusTest
class ApiGatewayPartsInUseIntegrationTest {

    private String api;
    private String orders;

    @BeforeEach
    void createApi() {
        api = "/restapis/" + create("/restapis", Map.of("name", "in-use"));
        String root = given().get(api + "/resources").then().statusCode(200).extract().path("item[0].id");
        orders = create(api + "/resources/" + root, Map.of("pathPart", "orders"));
    }

    @AfterEach
    void deleteApi() {
        given().delete(api).then().statusCode(202);
    }

    @Test
    void anAuthorizerStaysWhileAMethodAsksIt() {
        String authorizer = create(api + "/authorizers", Map.of("name", "tokens", "type", "TOKEN",
                "identitySource", "method.request.header.Authorization",
                "authorizerUri", "arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/"
                        + "arn:aws:lambda:us-east-1:000000000000:function:auth/invocations"));
        putMethod(Map.of("authorizationType", "CUSTOM", "authorizerId", authorizer));

        staysUntilTheMethodIsGone(api + "/authorizers/" + authorizer, 409, "ConflictException",
                "Cannot delete authorizer 'tokens', is referenced in method: POST//orders");
    }

    @Test
    void aRequestValidatorStaysWhileAMethodUsesIt() {
        String validator = create(api + "/requestvalidators", Map.of("name", "body", "validateRequestBody", true));
        putMethod(Map.of("authorizationType", "NONE", "requestValidatorId", validator));

        staysUntilTheMethodIsGone(api + "/requestvalidators/" + validator, 409, "ConflictException",
                "Cannot delete Request Validator 'body' referenced in method: POST//orders");
    }

    @Test
    void aModelStaysWhileAMethodNamesIt() {
        create(api + "/models", Map.of("name", "Order", "contentType", "application/json", "schema", "{}"));
        putMethod(Map.of("authorizationType", "NONE", "requestModels", Map.of("application/json", "Order")));

        staysUntilTheMethodIsGone(api + "/models/Order", 409, "ConflictException",
                "Cannot delete model 'Order', is referenced in method request: /orders/POST");
    }

    @Test
    void aVpcLinkStaysWhileAnIntegrationUsesIt() {
        String link = create("/vpclinks", Map.of("name", "in-use", "targetArns", List.of(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/link/0123456789abcdef")));
        putMethod(Map.of("authorizationType", "NONE"));
        given().contentType(JSON).body(Map.of("type", "HTTP_PROXY", "httpMethod", "POST",
                        "uri", "http://orders.example.com/", "connectionType", "VPC_LINK", "connectionId", link))
                .put(method() + "/integration").then().statusCode(201);

        staysUntilTheMethodIsGone("/vpclinks/" + link, 400, "BadRequestException", "Cannot delete vpc link. Vpc link '"
                + link + "', is referenced in [" + api.substring("/restapis/".length()) + ":POST:" + orders
                + "] in format of [RESTApiId:Method:Resource].");
    }

    @Test
    void aDeploymentStaysWhileAStageServesIt() {
        putMethod(Map.of("authorizationType", "NONE"));
        given().contentType(JSON).body(Map.of("type", "MOCK")).put(method() + "/integration").then().statusCode(201);
        String deployment = create(api + "/deployments", Map.of("stageName", "dev"));

        refused(api + "/deployments/" + deployment, 400, "BadRequestException",
                "Active stages pointing to this deployment must be moved or deleted");

        given().delete(api + "/stages/dev").then().statusCode(202);
        given().delete(api + "/deployments/" + deployment).then().statusCode(202);
        given().get(api + "/deployments/" + deployment).then().statusCode(404);
    }

    private void staysUntilTheMethodIsGone(String part, int status, String code, String message) {
        refused(part, status, code, message);
        given().delete(method()).then().statusCode(202);
        given().delete(part).then().statusCode(202);
        given().get(part).then().statusCode(404);
    }

    private static void refused(String part, int status, String code, String message) {
        given().delete(part).then().statusCode(status)
                .body("__type", equalTo(code))
                .body("message", equalTo(message));
        given().get(part).then().statusCode(200);
    }

    private void putMethod(Map<String, Object> request) {
        given().contentType(JSON).body(request).put(method()).then().statusCode(201);
    }

    private String method() {
        return api + "/resources/" + orders + "/methods/POST";
    }

    private static String create(String path, Map<String, Object> request) {
        return given().contentType(JSON).body(request).post(path).then().extract().path("id");
    }
}
