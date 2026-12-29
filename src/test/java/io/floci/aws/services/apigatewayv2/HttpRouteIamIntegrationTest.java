package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRouteScenarios;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/** What a route of an HTTP API with {@code AWS_IAM} asks of whoever signed the request. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class HttpRouteIamIntegrationTest extends SignedRouteScenarios {

    @InjectSpy
    IamService iamService;

    HttpRouteIamIntegrationTest() {
        super(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET /items", "ANY /{proxy+}", "$default"})
    void signedCallerNeedsExactRoutePermissionBeforeHttpBackend(String routeKey) throws Exception {
        Route route = api(routeKey);
        String otherStage = route.arn().replace("/prod/", "/other/");
        if ("$default".equals(routeKey)) {
            grantDecides(route, otherStage, route.arn().replace("/$default", "/GET/items"));
        } else {
            grantDecides(route, otherStage, route.arn().replace("/GET/", "/POST/"),
                    route.arn().replace("/items", "/other"));
        }
    }

    @Test
    void issuedRoleSessionsRetainPolicyTokenAndRevocationChecks() throws Exception {
        sessionDecides(api("GET /items"));
    }

    @Test
    void verifiedLocalRootRetainsAccess() throws Exception {
        Route route = api("GET /items");
        invoke(route, new SignedSession("test", "test", null), 200);
        assertReached(route, 1);
    }

    @Test
    void signedCallerTransportConditionsUseConnectionInsteadOfForwardedHeaders() throws Exception {
        connectionDecides(api("GET /items"));
    }

    @Test
    void signedCallerTransportDenyStopsHttpBackend() throws Exception {
        Route route = api("GET /items");
        try (SignedIamUsers.User user = user(allowsAndDenies(route.arn(),
                "\"Bool\":{\"aws:SecureTransport\":\"false\"}"))) {
            assertEquals(403, status(route, key(user), Map.of("X-Forwarded-Proto", "https")));
            assertReached(route, 0);
        }
    }

    @Test
    void issuedSessionEvaluatesTransportConditionsAlongsideRolePolicy() throws Exception {
        sessionConditionDecides(api("GET /items"), "\"IpAddress\":{\"aws:SourceIp\":\"127.0.0.0/8\"}",
                "127.0.0.0/8", "192.0.2.0/24");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedRoleCreationPreservesPreexistingRole(boolean transport) throws Exception {
        HttpRouteIamIntegrationTest scenario = new HttpRouteIamIntegrationTest();
        keepsTheRoleThatIsThere(scenario, () -> scenario.runRoleScenario(transport));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulRoleScenarioRemovesOwnedRoleAndPolicy(boolean transport) throws Exception {
        HttpRouteIamIntegrationTest scenario = new HttpRouteIamIntegrationTest();
        removesItsOwnRole(scenario, () -> scenario.runRoleScenario(transport));
    }

    private void runRoleScenario(boolean transport) throws Exception {
        if (transport) {
            issuedSessionEvaluatesTransportConditionsAlongsideRolePolicy();
        } else {
            issuedRoleSessionsRetainPolicyTokenAndRevocationChecks();
        }
    }

    @Test
    void rejectedRolePolicyDoesNotDeleteExistingPolicy() throws Exception {
        createRole(roleName, "/", NOTHING, cleanup);
        putRolePolicy(roleName, allows("*"), cleanup);
        String path = "GetRolePolicyResponse.GetRolePolicyResult.PolicyDocument";
        String before = rolePolicy().statusCode(200).extract().xmlPath().getString(path);
        PartitionCleanup attempted = new PartitionCleanup();
        doThrow(new AwsException("ServiceFailure", "simulated policy write failure", 500))
                .when(iamService).putRolePolicy(roleName, "invoke", "failed-write");
        try {
            AssertionError failure = assertThrows(AssertionError.class,
                    () -> putRolePolicy(roleName, "failed-write", attempted));
            assertTrue(failure.getMessage().contains("500"), failure.getMessage());
        } finally {
            doCallRealMethod().when(iamService).putRolePolicy(roleName, "invoke", "failed-write");
            attempted.afterEach(mock(ExtensionContext.class));
        }
        assertEquals(before, rolePolicy().statusCode(200).extract().xmlPath().getString(path));
    }

    @Test
    void successfulRolePolicyRegistersCleanup() throws Exception {
        createRole(roleName, "/", NOTHING, cleanup);
        PartitionCleanup owned = new PartitionCleanup();
        try {
            putRolePolicy(roleName, allows("*"), owned);
        } finally {
            owned.afterEach(mock(ExtensionContext.class));
        }
        rolePolicy().statusCode(404);
        iam("GetRole", Map.of("RoleName", roleName));
    }

    private ValidatableResponse rolePolicy() throws Exception {
        return SignedIamUsers.iam(endpoint, "GetRolePolicy", Map.of("RoleName", roleName, "PolicyName", "invoke"))
                .then();
    }

    private Route api(String routeKey) throws Exception {
        AtomicInteger hits = new AtomicInteger();
        String backend = backend(hits);
        ApiGatewayV2Client api = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(api::close);
        String id = api.createApi(request -> request.name("http-route-iam-" + UUID.randomUUID())
                .protocolType("HTTP")).apiId();
        cleanup.register(() -> api.deleteApi(request -> request.apiId(id)));
        String integration = api.createIntegration(request -> request.apiId(id).integrationType("HTTP_PROXY")
                .integrationMethod("ANY").integrationUri(backend)).integrationId();
        api.createRoute(request -> request.apiId(id).routeKey(routeKey).authorizationType("AWS_IAM")
                .target("integrations/" + integration));
        api.createStage(request -> request.apiId(id).stageName("prod").autoDeploy(true));
        String resource = "$default".equals(routeKey) ? "$default" : "GET/items";
        return new Route(id, "arn:aws:execute-api:us-east-1:" + OWNER + ":" + id + "/prod/" + resource, hits);
    }

    @Override
    protected int status(Route route, SignedSession key, Map<String, String> headers) throws Exception {
        return get("/execute-api/" + route.apiId() + "/prod/items", key, headers);
    }
}
