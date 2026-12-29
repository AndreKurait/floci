package io.floci.aws.services.apigateway;

import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.aws.testing.ApiLambdaCallerScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PublishedFunction;
import io.floci.aws.testing.PublishedFunction.Grant;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Who may have a REST API's integration invoke its function, by both of the paths that serve a stage. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RestLambdaPermissionIntegrationTest extends ApiLambdaCallerScenarios {

    private static final String OWNER = "121212121212";

    RestLambdaPermissionIntegrationTest() {
        super(OWNER, 200, 2);
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,121212121212,us-east-1", "AWS,121212121212,us-east-1",
            "AWS_PROXY,343434343434,us-east-1", "AWS,343434343434,us-east-1",
            "AWS_PROXY,121212121212,eu-west-1", "AWS,121212121212,eu-west-1",
            "AWS_PROXY,343434343434,eu-west-1", "AWS,343434343434,eu-west-1"})
    void storedQualifiedPolicyControlsBothRestExecutionRoutes(String type, String targetOwner, String targetRegion)
            throws Exception {
        Target target = api(type, targetOwner, targetRegion, null);
        String source = sourceArn(target, targetRegion);
        grantDecides(target, List.of(
                new Grant(LIVE, "events.amazonaws.com", source, OWNER),
                new Grant(LIVE, API_GATEWAY, source.replace("/prod/", "/other/"), OWNER),
                new Grant(LIVE, API_GATEWAY, source.replace("/POST/", "/GET/"), OWNER),
                new Grant(LIVE, API_GATEWAY, source + "other", OWNER)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS_PROXY", "AWS"})
    void anUnsignedCallerIsRefusedWhereTheCallersOwnIdentityInvokes(String type) throws Exception {
        Target target = api(type, OWNER, REGION, CALLER);
        invoke(target, 500);
        verifyInvocations(target, 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS_PROXY", "AWS"})
    void explicitPolicyDenialOverridesTheStoredGrant(String type) throws Exception {
        denialOverridesTheGrant(api(type, OWNER, REGION, null));
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,121212121212,us-east-1", "AWS,121212121212,us-east-1",
            "AWS_PROXY,343434343434,eu-west-1", "AWS,343434343434,eu-west-1"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String type, String targetOwner, String targetRegion)
            throws Exception {
        String name = EnforcementFixtures.uniqueName("rest-role-permission");
        String role = roleArn("/service-role/", name);
        Target target = api(type, targetOwner, targetRegion, role);
        invoke(target, 500);
        createRole("/service-role/", name, EnforcementFixtures.serviceTrust("events.amazonaws.com"), allows(target));
        invoke(target, 500);
        trust(name, TRUST);
        if (!OWNER.equals(targetOwner)) {
            invoke(target, 500);
            target.function().allow("role", new Grant(LIVE, role, null, null));
        }
        invoke(target, 200);
        verifyInvocations(target, 2);
        putRolePolicy(name, allows(target).replace(":live", ":other"));
        invoke(target, 500);
        putRolePolicy(name, allows(target));
        trust(name, TRUST.replace("\"Allow\"", "\"Deny\""));
        invoke(target, 500);
        verifyInvocations(target, 2);
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,121212121212,121212121212,us-east-1", "AWS,121212121212,121212121212,us-east-1",
            "AWS_PROXY,565656565656,343434343434,eu-west-1", "AWS,565656565656,343434343434,eu-west-1"})
    void verifiedCallerPoliciesControlQualifiedLambda(String type, String callerAccount, String targetOwner,
                                                      String targetRegion) throws Exception {
        userDecides(callerAccount, api(type, targetOwner, targetRegion, CALLER));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS_PROXY", "AWS"})
    void issuedSessionTokenAndSessionPolicyRemainEffective(String type) throws Exception {
        sessionDecides(api(type, OWNER, REGION, CALLER));
    }

    @Test
    void rejectedSessionRoleCreationPreservesPreexistingRole() {
        String name = "rest-existing-" + UUID.randomUUID();
        createRole("/", name, TRUST, "{\"Statement\":[]}");
        RestLambdaPermissionIntegrationTest scenario = scenario(name);
        scenario.runAndCleanUp(() -> assertThrows(AssertionError.class,
                () -> scenario.issuedSessionTokenAndSessionPolicyRemainEffective("AWS_PROXY")));
        iam(OWNER, "GetRole", "RoleName", name);
    }

    @Test
    void successfulSessionScenarioRemovesOwnedRoleAndPolicy() {
        String name = "rest-owned-" + UUID.randomUUID();
        RestLambdaPermissionIntegrationTest scenario = scenario(name);
        scenario.runAndCleanUp(() -> scenario.issuedSessionTokenAndSessionPolicyRemainEffective("AWS_PROXY"));
        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "iam"), "GetRole",
                "RoleName", name).statusCode(404);
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,121212121212,121212121212,us-east-1", "AWS,121212121212,121212121212,us-east-1",
            "AWS_PROXY,565656565656,343434343434,eu-west-1", "AWS,565656565656,343434343434,eu-west-1"})
    void rejectedCallerCreationPreservesPreexistingUser(String type, String callerAccount, String targetOwner,
                                                       String targetRegion) {
        callerName = "rest-existing-user-" + UUID.randomUUID();
        createUser(callerAccount);
        RestLambdaPermissionIntegrationTest scenario = scenario(callerName);
        scenario.runAndCleanUp(() -> assertThrows(AssertionError.class,
                () -> scenario.verifiedCallerPoliciesControlQualifiedLambda(type, callerAccount, targetOwner,
                        targetRegion)));
        iam(callerAccount, "GetUser", "UserName", callerName);
    }

    @ParameterizedTest
    @CsvSource({"AWS_PROXY,121212121212,121212121212,us-east-1", "AWS,121212121212,121212121212,us-east-1",
            "AWS_PROXY,565656565656,343434343434,eu-west-1", "AWS,565656565656,343434343434,eu-west-1"})
    void successfulCallerScenarioRemovesOwnedUserKeyAndPolicy(String type, String callerAccount, String targetOwner,
                                                              String targetRegion) {
        String name = "rest-owned-user-" + UUID.randomUUID();
        RestLambdaPermissionIntegrationTest scenario = scenario(name);
        scenario.runAndCleanUp(() -> scenario.verifiedCallerPoliciesControlQualifiedLambda(type, callerAccount,
                targetOwner, targetRegion));
        EnforcementFixtures.query(baseUri.getPort(), EnforcementFixtures.auth(callerAccount, "iam"), "GetUser",
                "UserName", name).statusCode(404);
    }

    /** This test once more, with a cleanup of its own and {@code name} for the user or role it makes. */
    private RestLambdaPermissionIntegrationTest scenario(String name) {
        RestLambdaPermissionIntegrationTest scenario = new RestLambdaPermissionIntegrationTest();
        scenario.baseUri = baseUri;
        scenario.lambda = lambda;
        scenario.callerName = name;
        return scenario;
    }

    private void runAndCleanUp(Executable run) {
        try {
            assertDoesNotThrow(run);
        } finally {
            cleanup.afterEach(mock(ExtensionContext.class));
        }
    }

    private void trust(String role, String policy) {
        iam(OWNER, "UpdateAssumeRolePolicy", "RoleName", role, "PolicyDocument", policy);
    }

    private Target api(String type, String targetOwner, String targetRegion, String credentials) {
        ApiGatewayClient gateway = AwsTestClients.create(ApiGatewayClient.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(gateway::close);
        PublishedFunction function = function(targetOwner, targetRegion);
        String api = gateway.createRestApi(request -> request.name(function.name())).id();
        cleanup.register(() -> gateway.deleteRestApi(request -> request.restApiId(api)));
        String root = gateway.getResources(request -> request.restApiId(api)).items().getFirst().id();
        gateway.putMethod(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .authorizationType("NONE"));
        gateway.putIntegration(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .type(IntegrationType.fromValue(type)).integrationHttpMethod("POST").credentials(credentials)
                .uri(function.invocationUri()));
        if ("AWS".equals(type)) {
            gateway.putMethodResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                    .statusCode("200"));
            gateway.putIntegrationResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                    .statusCode("200"));
        }
        gateway.createDeployment(request -> request.restApiId(api).stageName("prod"));
        answers(function, BACKEND_ANSWER);
        return new Target(function, api, "prod/POST/");
    }

    @Override
    protected void invoke(Target target, int status) {
        for (String path : ApiGatewayRequests.stagePaths(target.apiId(), "prod")) {
            given().header("Authorization", EnforcementFixtures.auth("565656565656", "execute-api"))
                    .contentType("application/json").body("{}").post(path).then().statusCode(status);
        }
    }

    @Override
    protected void signedInvoke(Target target, SignedSession key, int status) throws Exception {
        byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
        String host = baseUri.getHost() + ":" + baseUri.getPort();
        for (String path : ApiGatewayRequests.stagePaths(target.apiId(), "prod")) {
            Map<String, String> signed = ExecuteApiRequestSigner.signedHeaders("POST", path, Map.of(), host, body,
                    key.accessKeyId(), key.secretAccessKey(), REGION, Instant.now());
            RequestSpecification request = given().header("Host", host).headers(signed)
                    .contentType("application/json").body(body);
            if (key.sessionToken() != null) {
                request.header("X-Amz-Security-Token", key.sessionToken());
            }
            request.post(path).then().statusCode(status);
        }
    }
}
