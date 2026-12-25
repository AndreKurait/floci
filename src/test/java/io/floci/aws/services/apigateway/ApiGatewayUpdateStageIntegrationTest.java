package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class ApiGatewayUpdateStageIntegrationTest {
    @Test
    void testUpdateStageDescription() {
        String apiId = given()
                .contentType("application/json")
                .body("{\"name\":\"stage-update\"}")
                .when()
                .post("/restapis")
                .then()
                .statusCode(201)
                .extract()
                .path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String deploymentId = given().contentType("application/json")
                .body("{\"description\":\"v1\"}")
                .when()
                .post("/restapis/" + apiId + "/deployments")
                .then()
                .statusCode(201)
                .extract()
                .path("id");
        given().contentType("application/json")
                .body("{\"stageName\":\"dev\",\"deploymentId\":\"" + deploymentId + "\",\"description\":\"before\"}")
                .when()
                .post("/restapis/" + apiId + "/stages")
                .then()
                .statusCode(201);
        String patchBody = "{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/description\",\"value\":\"updated\"}]}";
        given().contentType("application/json").body(patchBody)
                .when()
                .patch("/restapis/" + apiId + "/stages/dev")
                .then()
                .statusCode(200)
                .body("description", equalTo("updated"));
        given().when().get("/restapis/" + apiId + "/stages/dev")
                .then()
                .statusCode(200)
                .body("description", equalTo("updated"));
    }
    @Test
    void theFormatOfAStagesAccessLogsIsRemovedOnItsOwn() {
        String apiId = given().contentType("application/json").body("{\"name\":\"stage-logs\"}")
                .post("/restapis").then().statusCode(201).extract().path("id");
        String deploymentId = given().contentType("application/json").body("{}")
                .post("/restapis/" + apiId + "/deployments").then().statusCode(201).extract().path("id");
        given().contentType("application/json")
                .body("{\"stageName\":\"dev\",\"deploymentId\":\"" + deploymentId + "\"}")
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        String logs = "arn:aws:logs:us-east-1:000000000000:log-group:stage-logs";

        given().contentType("application/json").body("""
                {"patchOperations":[{"op":"add","path":"/accessLogSettings/destinationArn","value":"%s"},
                 {"op":"add","path":"/accessLogSettings/format","value":"$context.requestId"}]}""".formatted(logs))
                .patch("/restapis/" + apiId + "/stages/dev").then().statusCode(200)
                .body("accessLogSettings.format", equalTo("$context.requestId"));
        given().contentType("application/json")
                .body("{\"patchOperations\":[{\"op\":\"remove\",\"path\":\"/accessLogSettings/format\"}]}")
                .patch("/restapis/" + apiId + "/stages/dev").then().statusCode(200)
                .body("accessLogSettings.destinationArn", equalTo(logs))
                .body("accessLogSettings.format", nullValue());
    }
}
