package io.floci.aws.services.apigatewayv2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.services.apigatewayv2.ApiGatewayV2DeleteApiCascadeTest.createApi;
import static io.floci.aws.services.apigatewayv2.RouteAuthorizerIdResponseTest.createJwtAuthorizer;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * DeleteAuthorizer answers 409 while a route of the API still names the authorizer, and the
 * authorizer and the route stay as they were. Once the route stops using it, the delete goes through.
 */
@QuarkusTest
class ApiGatewayV2AuthorizerInUseTest {

    @Test
    void deleteAuthorizerIsRefusedWhileARouteUsesIt() {
        String apiId = createApi("authorizer-in-use");
        String authorizerId = createJwtAuthorizer(apiId);
        String routeId = given()
                .contentType(ContentType.JSON)
                .body(Map.of("routeKey", "GET /secured", "authorizationType", "JWT", "authorizerId", authorizerId))
                .when().post("/v2/apis/" + apiId + "/routes")
                .then().statusCode(201)
                .extract().path("routeId");

        given()
                .when().delete("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then().statusCode(409)
                .body("__type", equalTo("ConflictException"))
                .body("message", equalTo("Cannot delete authorizer 'jwt-authz', is referenced in route: GET /secured"));

        given()
                .when().get("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then().statusCode(200)
                .body("name", equalTo("jwt-authz"));
        given()
                .when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200)
                .body("authorizationType", equalTo("JWT"))
                .body("authorizerId", equalTo(authorizerId));

        given()
                .contentType(ContentType.JSON)
                .body(Map.of("authorizationType", "NONE", "authorizerId", ""))
                .when().patch("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200);

        given()
                .when().delete("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then().statusCode(204);
        given()
                .when().get("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then().statusCode(404);
    }
}
