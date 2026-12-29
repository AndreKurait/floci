package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.ApiLambdaCallerScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.PublishedFunction;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** Who may have an HTTP API's integration invoke its function. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class HttpIntegrationPermissionIntegrationTest extends ApiLambdaCallerScenarios {

    private static final String OWNER = "000000000000";

    HttpIntegrationPermissionIntegrationTest() {
        super(OWNER, 200, 1);
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1", "343434343434,us-west-2"})
    void requestRequiresQualifiedGrantAndRechecksAfterRevocation(String targetOwner, String targetRegion)
            throws Exception {
        grantDecides(api(targetOwner, targetRegion, null, "2.0"), List.of());
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1,1.0", "343434343434,us-west-2,2.0"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String targetOwner, String targetRegion,
                                                                String payloadVersion) throws Exception {
        roleDecides(role -> api(targetOwner, targetRegion, role, payloadVersion));
    }

    @ParameterizedTest
    @CsvSource({"1.0,000000000000,000000000000,us-east-1", "2.0,565656565656,343434343434,eu-west-1"})
    void verifiedCallerPoliciesControlQualifiedLambda(String payloadVersion, String callerAccount, String targetOwner,
                                                      String targetRegion) throws Exception {
        userDecides(callerAccount, api(targetOwner, targetRegion, CALLER, payloadVersion));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "2.0"})
    void issuedSessionTokenAndSessionPolicyRemainEffective(String payloadVersion) throws Exception {
        sessionDecides(api(OWNER, REGION, CALLER, payloadVersion));
    }

    @ParameterizedTest
    @CsvSource({"allow-userid,1.0", "deny-userid,2.0", "allow-token,2.0", "deny-token,1.0",
            "allow-tag,1.0", "deny-tag,2.0"})
    void configuredRoleUsesRegisteredSessionMetadataAndRevokesIt(String scenario, String payloadVersion)
            throws Exception {
        sessionMetadataDecides(scenario, 1, role -> api(OWNER, REGION, role, payloadVersion));
    }

    @Test
    void failedFunctionCreationDoesNotDeleteExistingFunction() {
        PublishedFunction existing = api(OWNER, REGION, null, "2.0").function();
        PartitionCleanup attempted = new PartitionCleanup();
        try {
            AssertionError failure = assertThrows(AssertionError.class,
                    () -> api(OWNER, REGION, null, "2.0", existing.name(), attempted));
            assertTrue(failure.getMessage().contains("409"), failure.getMessage());
        } finally {
            attempted.afterEach(mock(ExtensionContext.class));
        }
        assertEquals(200, existing.status());
    }

    @Test
    void successfulCreationRegistersFunctionAndApiCleanup() {
        PartitionCleanup owned = new PartitionCleanup();
        Target target;
        try {
            target = api(OWNER, REGION, null, "2.0", EnforcementFixtures.uniqueName("http-owned"), owned);
        } finally {
            owned.afterEach(mock(ExtensionContext.class));
        }
        assertEquals(404, target.function().status());
        given().header("Authorization", EnforcementFixtures.auth(OWNER, REGION, "apigateway"))
                .get("/v2/apis/" + target.apiId()).then().statusCode(404);
    }

    private Target api(String targetOwner, String targetRegion, String credentials, String payloadVersion) {
        return api(targetOwner, targetRegion, credentials, payloadVersion,
                EnforcementFixtures.uniqueName("http-permission"), cleanup);
    }

    private Target api(String targetOwner, String targetRegion, String credentials, String payloadVersion,
                       String name, PartitionCleanup owned) {
        ApiGatewayV2Client gateway = AwsTestClients.create(ApiGatewayV2Client.builder(), OWNER, Region.US_EAST_1);
        owned.register(gateway::close);
        PublishedFunction function =
                PublishedFunction.create(owned, baseUri.getPort(), name, targetOwner, targetRegion);
        String api = gateway.createApi(request -> request.name(name).protocolType("HTTP")).apiId();
        owned.register(() -> gateway.deleteApi(request -> request.apiId(api)));
        String integration = gateway.createIntegration(request -> request.apiId(api).integrationType("AWS_PROXY")
                .integrationUri(function.arn()).credentialsArn(credentials).payloadFormatVersion(payloadVersion))
                .integrationId();
        for (String route : List.of("GET /items", "POST /items")) {
            gateway.createRoute(request -> request.apiId(api).routeKey(route).authorizationType("NONE")
                    .target("integrations/" + integration));
        }
        gateway.createStage(request -> request.apiId(api).stageName("prod").autoDeploy(true));
        answers(function, BACKEND_ANSWER);
        return new Target(function, api, "prod/GET/items");
    }

    @Override
    protected void invoke(Target target, int status) {
        given().header("Authorization", "identity")
                .get("/execute-api/" + target.apiId() + "/prod/items").then().statusCode(status);
    }

    /** A request that would be let through is refused first with another body, then with another query. */
    @Override
    protected void signedInvoke(Target target, SignedSession key, int status) throws Exception {
        byte[] body = "{\"request\":\"signed\"}".getBytes(StandardCharsets.UTF_8);
        String host = baseUri.getHost() + ":" + baseUri.getPort();
        String path = "/execute-api/" + target.apiId() + "/prod/items";
        Map<String, String> signed = ExecuteApiRequestSigner.signedHeaders("POST", path, Map.of("tag", "a b"), host,
                body, key.accessKeyId(), key.secretAccessKey(), REGION, Instant.now());
        if (status == allowed) {
            send(host, path, signed, key, "a b", new byte[0], 500);
            send(host, path, signed, key, "other", body, 500);
        }
        send(host, path, signed, key, "a b", body, status);
    }

    private static void send(String host, String path, Map<String, String> signed, SignedSession key, String tag,
                             byte[] body, int status) {
        RequestSpecification request = given().header("Host", host).headers(signed).queryParam("tag", tag)
                .contentType("application/json").body(body);
        if (key.sessionToken() != null) {
            request.header("X-Amz-Security-Token", key.sessionToken());
        }
        request.post(path).then().statusCode(status);
    }
}
