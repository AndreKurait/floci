package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRouteScenarios;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** What the {@code $connect} route of a WebSocket API with {@code AWS_IAM} asks of whoever signed the handshake. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class WebSocketRouteIamIntegrationTest extends SignedRouteScenarios {

    WebSocketRouteIamIntegrationTest() {
        super(101);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void signedCallerNeedsConnectPermissionEvenWithoutIntegration(boolean integrated) throws Exception {
        Route route = api(integrated, "AWS_IAM");
        invoke(route, null, 403);
        grantDecides(route, route.arn().replace("/prod/", "/other/"),
                route.arn().replace("/$connect", "/GET/$connect"), route.arn().replace("/$connect", "/$default"),
                route.arn().replace("us-east-1", "us-west-2"));
    }

    @Test
    void noneRouteStillAcceptsUnsignedConnection() throws Exception {
        invoke(api(false, "NONE"), null, 101);
    }

    @Test
    void issuedRoleSessionsRetainPolicyTokenAndRevocationChecks() throws Exception {
        sessionDecides(api(true, "AWS_IAM"));
    }

    @Test
    void signedConnectionUsesPeerAddressAndTransportRatherThanForwardedHeaders() throws Exception {
        connectionDecides(api(true, "AWS_IAM"));
    }

    @Test
    void issuedSessionEvaluatesConnectionTransportConditions() throws Exception {
        sessionConditionDecides(api(false, "AWS_IAM"), PLAIN_LOOPBACK, "\"Allow\"", "\"Deny\"");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rejectedRoleCreationPreservesPreexistingRole(boolean transport) throws Exception {
        WebSocketRouteIamIntegrationTest scenario = new WebSocketRouteIamIntegrationTest();
        keepsTheRoleThatIsThere(scenario, () -> scenario.runRoleScenario(transport));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulRoleScenarioRemovesOwnedRoleAndPolicy(boolean transport) throws Exception {
        WebSocketRouteIamIntegrationTest scenario = new WebSocketRouteIamIntegrationTest();
        removesItsOwnRole(scenario, () -> scenario.runRoleScenario(transport));
    }

    private void runRoleScenario(boolean transport) throws Exception {
        if (transport) {
            issuedSessionEvaluatesConnectionTransportConditions();
        } else {
            issuedRoleSessionsRetainPolicyTokenAndRevocationChecks();
        }
    }

    private Route api(boolean integrated, String authorization) {
        ApiGatewayV2Client api = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1);
        cleanup.register(api::close);
        String id = api.createApi(request -> request.name("ws-route-iam-" + UUID.randomUUID())
                .protocolType("WEBSOCKET").routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> api.deleteApi(request -> request.apiId(id)));
        String target = integrated ? "integrations/" + api.createIntegration(request -> request.apiId(id)
                .integrationType("MOCK").requestTemplates(Map.of("application/json", "{\"statusCode\":200}")))
                .integrationId() : null;
        api.createRoute(request -> request.apiId(id).routeKey("$connect").authorizationType(authorization)
                .target(target));
        api.createStage(request -> request.apiId(id).stageName("prod").autoDeploy(true));
        return new Route(id, "arn:aws:execute-api:us-east-1:" + OWNER + ":" + id + "/prod/$connect", null);
    }

    /** The handshake has forwarded headers in every case; {@code key} is null for an unsigned one. */
    @Override
    protected int status(Route route, SignedSession key, Map<String, String> headers) throws Exception {
        Map<String, String> sent = new HashMap<>(FORWARDED);
        sent.putAll(headers);
        if (key != null) {
            sent.putAll(signedHeaders("/ws/" + route.apiId() + "/prod", Map.of("tag", "a b"), key));
        }
        return WebSocketTestSupport.handshakeStatus(
                WebSocketTestSupport.buildWsUrl(endpoint, route.apiId(), "prod") + "?tag=a%20b", sent);
    }
}
