package io.floci.aws.services.apigatewayv2;

import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.ApiLambdaPermissionScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PublishedFunction;
import io.floci.aws.testing.PublishedFunction.Grant;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

/**
 * What lets an HTTP API's Lambda authorizer be invoked. The authorizer's function is the backend, too, which it may
 * always be here, so a request that is let through invokes it twice.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class HttpAuthorizerPermissionIntegrationTest extends ApiLambdaPermissionScenarios {

    private static final String OWNER = "000000000000";

    HttpAuthorizerPermissionIntegrationTest() {
        super(OWNER, 200, 2);
    }

    @ParameterizedTest
    @CsvSource({"000000000000,us-east-1", "343434343434,us-west-2"})
    void requestRequiresQualifiedGrantAndRechecksAfterRevocation(String targetOwner, String targetRegion)
            throws Exception {
        grantDecides(api(targetOwner, targetRegion, null, "2.0"), List.of());
    }

    @ParameterizedTest
    @CsvSource({"1.0,000000000000,us-east-1", "2.0,000000000000,us-east-1",
            "1.0,343434343434,eu-west-1", "2.0,343434343434,eu-west-1"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String version, String targetOwner,
                                                                String targetRegion) throws Exception {
        roleDecides(role -> api(targetOwner, targetRegion, role, version));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allow-userid", "deny-userid", "allow-token", "deny-token", "allow-tag", "deny-tag"})
    void configuredRoleUsesRegisteredSessionMetadataAndRevokesIt(String scenario) throws Exception {
        sessionMetadataDecides(scenario, 1,
                role -> api(OWNER, REGION, role, scenario.contains("tag") ? "1.0" : "2.0"));
    }

    private Target api(String targetOwner, String targetRegion, String credentials, String version) {
        ApiGatewayV2Client gateway = AwsTestClients.create(ApiGatewayV2Client.builder(), OWNER, Region.US_EAST_1);
        cleanup.register(gateway::close);
        PublishedFunction function = function(targetOwner, targetRegion);
        String api = gateway.createApi(request -> request.name(function.name()).protocolType("HTTP")).apiId();
        cleanup.register(() -> gateway.deleteApi(request -> request.apiId(api)));
        String authorizer = gateway.createAuthorizer(request -> request.apiId(api).name("permission")
                .authorizerType("REQUEST").authorizerUri(function.invocationUri())
                .authorizerCredentialsArn(credentials).authorizerPayloadFormatVersion(version)
                .identitySource(List.of("$request.header.Authorization"))).authorizerId();
        String integration = gateway.createIntegration(request -> request.apiId(api).integrationType("AWS_PROXY")
                .integrationUri(function.arn()).payloadFormatVersion("2.0")).integrationId();
        gateway.createRoute(request -> request.apiId(api).routeKey("GET /items").authorizationType("CUSTOM")
                .authorizerId(authorizer).target("integrations/" + integration));
        gateway.createStage(request -> request.apiId(api).stageName("prod").autoDeploy(true));
        function.allow("backend-integration", new Grant(LIVE, API_GATEWAY,
                sourceArn(new Target(function, api, "prod/GET/items"), targetRegion), OWNER));
        doAnswer(invocation -> {
            String event = new String((byte[]) invocation.getArgument(2), StandardCharsets.UTF_8);
            String payload = event.contains("\"type\":\"REQUEST\"") ? AUTHORIZER_ANSWER : BACKEND_ANSWER;
            return new InvokeResult(200, null, payload.getBytes(StandardCharsets.UTF_8), null, "permission-test");
        }).when(lambda).invokeTarget(eq(REGION), eq(function.arn()), any(byte[].class),
                eq(InvocationType.RequestResponse));
        return new Target(function, api, "authorizers/" + authorizer);
    }

    @Override
    protected void invoke(Target target, int status) {
        given().header("Authorization", "identity")
                .get("/execute-api/" + target.apiId() + "/prod/items").then().statusCode(status);
    }
}
