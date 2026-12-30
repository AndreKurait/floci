package io.floci.aws.services.apigateway;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.ApiGatewayRequests.createRestApi;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertAll;

@QuarkusTest
class ApiGatewayUpdateStageIntegrationTest {
    @Test
    void testUpdateStageDescription() {
        String apiId = createRestApi("stage-update");
        try {
            String stagePath = createDevStage(apiId);
            given().contentType("application/json").body("""
                    {"patchOperations":[{"op":"replace","path":"/description","value":"updated"}]}
                    """).patch(stagePath).then().statusCode(200)
                    .body("description", equalTo("updated"));
            given().get(stagePath).then().statusCode(200).body("description", equalTo("updated"));
        } finally {
            given().delete("/restapis/" + apiId).then().statusCode(202);
        }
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

    @ParameterizedTest
    @ValueSource(strings = {"/nope", "/*/*/caching/unknown", "/GET/metrics/enabled", "/metrics/enabled",
            "/canarySettings/stageVariableOverrides/name/extra"})
    void unknownSettingPathRejectsTheEntirePatch(String path) {
        String apiId = createRestApi("stage-invalid-path");
        try {
            String stagePath = createDevStage(apiId);
            Response response = given().contentType("application/json")
                    .body("""
                            {"patchOperations":[
                                {"op":"replace","path":"/description","value":"changed"},
                                {"op":"replace","path":"/*/*/metrics/enabled","value":"true"},
                                {"op":"replace","path":"%s","value":"1"}
                            ]}
                            """.formatted(path)).patch(stagePath);
            Response stage = given().get(stagePath);
            assertAll(
                    () -> response.then().statusCode(400).body("__type", equalTo("BadRequestException"))
                            .body("message", equalTo(invalidPathMessage(path))),
                    () -> stage.then().statusCode(200)
                            .body("description", equalTo("before"))
                            .body("methodSettings.'*/*'", nullValue()));
        } finally {
            given().delete("/restapis/" + apiId).then().statusCode(202);
        }
    }

    @Test
    void documentedCanaryPathsDoNotBlockOtherwiseSupportedUpdates() {
        String apiId = createRestApi("stage-canary-paths");
        try {
            String stagePath = createDevStage(apiId);
            given().contentType("application/json").body("""
                    {"patchOperations":[
                        {"op":"replace","path":"/canarySettings/percentTraffic","value":"25.0"},
                        {"op":"replace","path":"/canarySettings/stageVariableOverrides/newVar","value":"newVal"},
                        {"op":"replace","path":"/canarySettings/stageVariableOverrides/var2","value":"val4"},
                        {"op":"replace","path":"/description","value":"updated"}
                    ]}
                    """).patch(stagePath).then().statusCode(200)
                    .body("description", equalTo("updated"));
            given().get(stagePath).then().statusCode(200).body("description", equalTo("updated"));
        } finally {
            given().delete("/restapis/" + apiId).then().statusCode(202);
        }
    }

    private static String createDevStage(String apiId) {
        String deploymentId = given().contentType("application/json").body("{}")
                .post("/restapis/" + apiId + "/deployments").then().statusCode(201).extract().path("id");
        given().contentType("application/json")
                .body("{\"stageName\":\"dev\",\"deploymentId\":\"" + deploymentId
                        + "\",\"description\":\"before\"}")
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        return "/restapis/" + apiId + "/stages/dev";
    }

    // AWS's error, including its unusual missing delimiters, captured in
    // https://github.com/hashicorp/terraform-provider-aws/issues/15855.
    private static String invalidPathMessage(String path) {
        return "Invalid method setting path: " + path + ". Must be one of: [/deploymentId, /description, "
                + "/cacheClusterEnabled, /cacheClusterSize, /clientCertificateId, /accessLogSettings, "
                + "/accessLogSettings/destinationArn, /accessLogSettings/format, "
                + "/{resourcePath}/{httpMethod}/metrics/enabled, /{resourcePath}/{httpMethod}/logging/dataTrace, "
                + "/{resourcePath}/{httpMethod}/logging/loglevel, /{resourcePath}/{httpMethod}/throttling/burstLimit"
                + "/{resourcePath}/{httpMethod}/throttling/rateLimit"
                + "/{resourcePath}/{httpMethod}/caching/ttlInSeconds, /{resourcePath}/{httpMethod}/caching/enabled, "
                + "/{resourcePath}/{httpMethod}/caching/dataEncrypted, "
                + "/{resourcePath}/{httpMethod}/caching/requireAuthorizationForCacheControl, "
                + "/{resourcePath}/{httpMethod}/caching/unauthorizedCacheControlHeaderStrategy, "
                + "/*/*/metrics/enabled, /*/*/logging/dataTrace, /*/*/logging/loglevel, /*/*/throttling/burstLimit "
                + "/*/*/throttling/rateLimit /*/*/caching/ttlInSeconds, /*/*/caching/enabled, /*/*/caching/dataEncrypted, "
                + "/*/*/caching/requireAuthorizationForCacheControl, /*/*/caching/unauthorizedCacheControlHeaderStrategy, "
                + "/variables/{variable_name}, /tracingEnabled]";
    }
}
