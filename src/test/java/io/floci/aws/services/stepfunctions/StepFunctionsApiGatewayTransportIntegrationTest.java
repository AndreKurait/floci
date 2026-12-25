package io.floci.aws.services.stepfunctions;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.StepFunctionsTestClient.STATES_TRUST;
import static io.floci.aws.testing.StepFunctionsTestClient.allow;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An API Gateway task's request is one sent over TLS: "All data that passes between Step Functions and integrated
 * services is encrypted using Transport Layer Security (TLS)." It reaches Floci's own listener over plain HTTP, and
 * the API hands its headers on, so a request that carries them on has the transport it arrives over. The APIs have
 * no authorization of their own; the resource policy alone decides, by {@code aws:SecureTransport}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsApiGatewayTransportIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private StepFunctionsTestClient states;

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void client() {
        states = new StepFunctionsTestClient(baseUri.getPort(), cleanup);
    }

    @ParameterizedTest
    @CsvSource({"true,SUCCEEDED,", "false,FAILED,ApiGateway.403"})
    void aTasksRequestIsOneSentOverTls(String tls, String status, String error) throws Exception {
        assertResult(apiForTransport(tls), status, error);
    }

    /** The first API has no policy, so nothing asks how the task's request was sent before its integration has it. */
    @ParameterizedTest
    @CsvSource({"true,FAILED,ApiGateway.403", "false,SUCCEEDED,"})
    void aRequestAnIntegrationMakesWithTheTasksHeadersIsNot(String tls, String status, String error) throws Exception {
        String receiver = "/restapis/" + apiForTransport(tls) + "/gamma/_user_request_/invoke";
        assertResult(api(Map.of(), Map.of("type", "http_proxy", "httpMethod", "POST",
                "uri", "http://localhost:" + baseUri.getPort() + receiver,
                "requestParameters", Map.of("integration.request.header.Authorization",
                        "method.request.header.Authorization"))), status, error);
    }

    private void assertResult(String api, String status, String error) throws Exception {
        String machine = states.machine(ACCOUNT, "api-transport-", Map.of("Type", "Task",
                "Resource", "arn:aws:states:::apigateway:invoke", "End", true,
                "Parameters", Map.of("ApiEndpoint", api + ".execute-api.us-east-1.amazonaws.com", "Stage", "gamma",
                        "Path", "invoke", "Method", "POST", "AuthType", "IAM_ROLE", "RequestBody", Map.of("a", 1))),
                states.role(ACCOUNT, "api-transport-", STATES_TRUST, allow("*", "execute-api:Invoke")));

        Response result = states.terminal(ACCOUNT, states.start(ACCOUNT, machine, "{}"), 10);

        assertEquals(status, result.jsonPath().getString("status"), result.asString());
        assertEquals(error, result.jsonPath().getString("error"), result.asString());
    }

    /** An API that answers a request whose {@code aws:SecureTransport} is {@code tls}, and refuses another. */
    private String apiForTransport(String tls) {
        return api(Map.of("x-amazon-apigateway-policy", Map.of("Version", "2012-10-17", "Statement", List.of(Map.of(
                        "Effect", "Allow", "Principal", "*", "Action", "execute-api:Invoke", "Resource", "*",
                        "Condition", Map.of("Bool", Map.of("aws:SecureTransport", tls)))))),
                Map.of("type", "mock", "requestTemplates", Map.of("application/json", "{\"statusCode\":200}"),
                        "responses", Map.of("default", Map.of("statusCode", "200"))));
    }

    /** A REST API whose {@code POST /invoke} has {@code integration}, deployed to the stage {@code gamma}. */
    private String api(Map<String, Object> extensions, Map<String, Object> integration) {
        Map<String, Object> definition = new HashMap<>(extensions);
        definition.put("openapi", "3.0.1");
        definition.put("info", Map.of("title", "api-transport", "version", "1"));
        definition.put("paths", Map.of("/invoke", Map.of("post", Map.of(
                "parameters", List.of(Map.of("name", "Authorization", "in", "header",
                        "schema", Map.of("type", "string"))),
                "responses", Map.of("200", Map.of("description", "ok")),
                "x-amazon-apigateway-integration", integration))));
        String api = management().body(definition).post("/restapis?mode=import")
                .then().statusCode(201).extract().path("id");
        cleanup.register(() -> management().delete("/restapis/" + api).then().statusCode(202));
        management().body(Map.of("stageName", "gamma")).post("/restapis/" + api + "/deployments")
                .then().statusCode(201);
        return api;
    }

    private RequestSpecification management() {
        return given().port(baseUri.getPort()).header("Authorization", EnforcementFixtures.auth(ACCOUNT, "apigateway"))
                .contentType(ContentType.JSON);
    }
}
