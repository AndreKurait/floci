package io.floci.aws.services.apigatewayv2;

import io.floci.aws.testing.ApiLambdaPermissionScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PublishedFunction;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What lets the Lambda authorizer of a WebSocket API's {@code $connect} route be invoked. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketAuthorizerPermissionIntegrationTest extends ApiLambdaPermissionScenarios {

    private static final String OWNER = "000000000000";

    WebSocketAuthorizerPermissionIntegrationTest() {
        super(OWNER, 101, 1);
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1", "343434343434,us-west-2"})
    void handshakeRequiresQualifiedGrantAndRechecksAfterRevocation(String targetOwner, String targetRegion)
            throws Exception {
        grantDecides(api(targetOwner, targetRegion, null), List.of());
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1", "343434343434,eu-west-1"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String targetOwner, String targetRegion)
            throws Exception {
        roleDecides(role -> api(targetOwner, targetRegion, role));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allow-userid", "deny-userid", "allow-token", "deny-token", "allow-tag", "deny-tag"})
    void configuredRoleUsesRegisteredSessionMetadataAndRevokesIt(String scenario) throws Exception {
        sessionMetadataDecides(scenario, 1, role -> api(OWNER, REGION, role));
    }

    private Target api(String targetOwner, String targetRegion, String credentials) {
        ApiGatewayV2Client gateway = AwsTestClients.create(ApiGatewayV2Client.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(gateway::close);
        PublishedFunction function = function(targetOwner, targetRegion);
        String api = gateway.createApi(request -> request.name(function.name()).protocolType("WEBSOCKET")
                .routeSelectionExpression("$request.body.action")).apiId();
        cleanup.register(() -> gateway.deleteApi(request -> request.apiId(api)));
        String authorizer = gateway.createAuthorizer(request -> request.apiId(api).name("permission")
                .authorizerType("REQUEST").authorizerUri(function.invocationUri())
                .authorizerCredentialsArn(credentials).identitySource(List.of("$request.header.Authorization")))
                .authorizerId();
        String integration = gateway.createIntegration(request -> request.apiId(api).integrationType("MOCK")
                .requestTemplates(Map.of("application/json", "{\"statusCode\":200}"))).integrationId();
        gateway.createRoute(request -> request.apiId(api).routeKey("$connect").authorizationType("CUSTOM")
                .authorizerId(authorizer).target("integrations/" + integration));
        gateway.createStage(request -> request.apiId(api).stageName("prod").autoDeploy(true));
        answers(function, AUTHORIZER_ANSWER);
        return new Target(function, api, "authorizers/" + authorizer);
    }

    @Override
    protected void invoke(Target target, int status) throws Exception {
        assertEquals(status, WebSocketTestSupport.handshakeStatus(
                WebSocketTestSupport.buildWsUrl(baseUri, target.apiId(), "prod"), Map.of("Authorization", "identity")));
    }
}
