package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.WebSocketTestSupport;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An API Gateway integration calls CloudWatch Logs as the role its credentials name, so that role is the IAM principal
 * needing AWS KMS permissions on the customer managed key of the log group it reads.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchLogsApiGatewayCallerIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TARGET = "Logs_20140328.";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anIntegrationsRoleNeedsKmsDecryptOnTheLogGroupsKey() {
        String key = json("kms", "TrentService.CreateKey", Map.of("Policy", document(
                Map.of("Effect", "Allow", "Principal", Map.of("AWS", "arn:aws:iam::" + ACCOUNT + ":root"),
                        "Action", "kms:*", "Resource", "*"),
                Map.of("Effect", "Allow", "Principal", Map.of("Service", "logs." + REGION + ".amazonaws.com"),
                        "Action", List.of("kms:Decrypt", "kms:GenerateDataKey*"), "Resource", "*"))))
                .statusCode(200).extract().path("KeyMetadata.Arn");
        String group = "/api/" + UUID.randomUUID();
        json("logs", TARGET + "CreateLogGroup", Map.of("logGroupName", group, "kmsKeyId", key)).statusCode(200);
        cleanup.register(() -> json("logs", TARGET + "DeleteLogGroup", Map.of("logGroupName", group)).statusCode(200));
        Map<String, Object> stream = Map.of("logGroupName", group, "logStreamName", "s");
        json("logs", TARGET + "CreateLogStream", stream).statusCode(200);
        json("logs", TARGET + "PutLogEvents", Map.of("logGroupName", group, "logStreamName", "s", "logEvents",
                List.of(Map.of("timestamp", Instant.now().toEpochMilli(), "message", "event")))).statusCode(200);
        Map<String, Object> read = allow("logs:GetLogEvents", "*");

        String refusing = role(read);
        Response refused = call(restApi(refusing), stream);
        assertEquals(400, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("assumed-role/" + refusing.substring(refusing.lastIndexOf('/') + 1)
                + " is not authorized to perform: kms:Decrypt on resource: " + key), refused.asString());

        Response answered = call(restApi(role(read, allow("kms:Decrypt", key))), stream);
        assertEquals(200, answered.statusCode(), answered.asString());
        assertEquals("event", answered.jsonPath().getString("events[0].message"));
    }

    private static Map<String, Object> allow(String action, String resource) {
        return Map.of("Effect", "Allow", "Action", action, "Resource", resource);
    }

    @SafeVarargs
    private static String document(Map<String, Object>... statements) {
        return JacksonConfig.jsonMapper().writeValueAsString(Map.of("Version", "2012-10-17",
                "Statement", List.of(statements)));
    }

    @SafeVarargs
    private String role(Map<String, Object>... statements) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, "apigateway.amazonaws.com",
                document(statements));
    }

    private static ValidatableResponse json(String scope, String target, Map<String, Object> body) {
        return given().header("Authorization", auth(ACCOUNT, scope)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/").then();
    }

    /** A REST API whose {@code POST /call} passes its body to GetLogEvents and a refusal through as 400. */
    private String restApi(String role) {
        String api = create("/restapis", Map.of("name", "logs-api"), "id");
        cleanup.register(() -> management().delete("/restapis/" + api));
        String root = management().get("/restapis/" + api + "/resources").then().statusCode(200)
                .extract().path("item[0].id");
        String resource = create("/restapis/" + api + "/resources/" + root, Map.of("pathPart", "call"), "id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        put(method, Map.of("authorizationType", "NONE"));
        put(method + "/integration", Map.of("type", "AWS", "httpMethod", "POST", "credentials", role,
                "uri", "arn:aws:apigateway:" + REGION + ":logs:action/GetLogEvents"));
        for (String status : List.of("200", "400")) {
            put(method + "/responses/" + status, Map.of());
            put(method + "/integration/responses/" + status,
                    Map.of("selectionPattern", "200".equals(status) ? "" : status));
        }
        String deployment = create("/restapis/" + api + "/deployments", Map.of(), "id");
        create("/restapis/" + api + "/stages", Map.of("stageName", "dev", "deploymentId", deployment), "stageName");
        return api;
    }

    private Response call(String api, Map<String, Object> body) {
        return given().port(baseUri.getPort()).contentType("application/json").body(body)
                .post("/restapis/" + api + "/dev/_user_request_/call");
    }

    private RequestSpecification management() {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, "apigateway").port(baseUri.getPort());
    }

    private String create(String path, Map<String, Object> body, String idMember) {
        return management().contentType(ContentType.JSON).body(new HashMap<>(body)).post(path)
                .then().statusCode(201).extract().path(idMember);
    }

    private void put(String path, Map<String, Object> body) {
        management().contentType(ContentType.JSON).body(new HashMap<>(body)).put(path).then().statusCode(201);
    }
}
