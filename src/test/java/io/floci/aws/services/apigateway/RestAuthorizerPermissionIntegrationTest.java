package io.floci.aws.services.apigateway;

import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.aws.testing.ApiLambdaPermissionScenarios;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PublishedFunction;
import io.floci.aws.testing.PublishedFunction.Grant;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/** What lets a REST API's Lambda authorizer be invoked, by both of the paths that serve a stage. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RestAuthorizerPermissionIntegrationTest extends ApiLambdaPermissionScenarios {

    private static final String OWNER = "121212121212";

    private ApiGatewayClient gateway;
    private String authorizerId;

    RestAuthorizerPermissionIntegrationTest() {
        super(OWNER, 200, 2);
    }

    @ParameterizedTest
    @CsvSource({"TOKEN,121212121212,us-east-1", "REQUEST,121212121212,us-east-1",
            "TOKEN,343434343434,us-east-1", "REQUEST,343434343434,us-east-1",
            "TOKEN,121212121212,eu-west-1", "REQUEST,121212121212,eu-west-1",
            "TOKEN,343434343434,eu-west-1", "REQUEST,343434343434,eu-west-1"})
    void storedQualifiedPolicyControlsAuthorizerInvocation(String type, String targetOwner, String targetRegion)
            throws Exception {
        Target target = api(type, targetOwner, targetRegion, null);
        String source = sourceArn(target, targetRegion);
        grantDecides(target, List.of(
                new Grant(LIVE, "events.amazonaws.com", source, OWNER),
                new Grant(LIVE, API_GATEWAY, source.replace("/authorizers/", "/other/"), OWNER),
                new Grant(LIVE, API_GATEWAY, source.replace(target.apiId(), "different-api"), OWNER),
                new Grant(LIVE, API_GATEWAY, source + "other", OWNER)));
    }

    @ParameterizedTest
    @CsvSource({"TOKEN,121212121212,us-east-1", "REQUEST,121212121212,us-east-1",
            "TOKEN,343434343434,eu-west-1", "REQUEST,343434343434,eu-west-1"})
    void configuredRoleRequiresTrustIdentityAndQualifiedResource(String type, String targetOwner, String targetRegion)
            throws Exception {
        roleDecides(role -> api(type, targetOwner, targetRegion, role));
    }

    @ParameterizedTest
    @ValueSource(strings = {"allow-userid", "deny-userid", "allow-token", "deny-token", "allow-tag", "deny-tag"})
    void configuredRoleUsesRegisteredSessionMetadataAndRevokesIt(String scenario) throws Exception {
        sessionMetadataDecides(scenario, 2,
                role -> api(scenario.contains("tag") ? "REQUEST" : "TOKEN", OWNER, REGION, role));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TOKEN", "REQUEST"})
    void cachedRoleAuthorizationRechecksCurrentTagsAfterFlush(String type) throws Exception {
        String name = EnforcementFixtures.uniqueName("rest-cache-session");
        String role = roleArn("/team/", name);
        Target target = api(type, OWNER, REGION, role);
        cacheResults(target);
        createRole("/team/", name, TRUST, IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        putRolePolicy(name, """
                {"Statement":{"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"%s",
                "Condition":{"StringEquals":{"aws:PrincipalTag/purpose":"authorizer"}}}}"""
                .formatted(target.function().arn()));
        tagRole(name, "authorizer");
        invoke(target, 200);
        verifyInvocations(target, 1);
        tagRole(name, "revoked");
        invoke(target, 200);
        verifyInvocations(target, 1);
        flushResults(target);
        invoke(target, 500);
        verifyInvocations(target, 1);
        tagRole(name, "authorizer");
        invoke(target, 200);
        verifyInvocations(target, 2);
        verifyClosedSessions(role, 4);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TOKEN", "REQUEST"})
    void explicitPolicyDenialOverridesTheStoredGrant(String type) throws Exception {
        denialOverridesTheGrant(api(type, OWNER, REGION, null));
    }

    @Test
    void cachedPolicyNeedsNoInvocationUntilStageCacheIsFlushed() {
        Target target = api("TOKEN", OWNER, REGION, null);
        cacheResults(target);
        Grant grant = new Grant(LIVE, API_GATEWAY, sourceArn(target, REGION), OWNER);
        target.function().allow("invoke", grant);
        invoke(target, 200);
        verifyInvocations(target, 1);
        target.function().revoke("invoke", grant);
        invoke(target, 200);
        verifyInvocations(target, 1);
        flushResults(target);
        invoke(target, 500);
        verifyInvocations(target, 1);
    }

    @Test
    void denialUsesTheAuthorizerConfigurationGatewayResponse() {
        Target target = api("TOKEN", OWNER, REGION, null);
        gateway.putGatewayResponse(request -> request.restApiId(target.apiId())
                .responseType("AUTHORIZER_CONFIGURATION_ERROR").statusCode("502"));
        invoke(target, 502);
        verifyInvocations(target, 0);
    }

    @Test
    void missingIdentityStillPrecedesLambdaPermissionCheck() {
        Target target = api("TOKEN", OWNER, REGION, null);
        given().post("/execute-api/" + target.apiId() + "/prod/").then().statusCode(401);
        verifyInvocations(target, 0);
    }

    private void cacheResults(Target target) {
        gateway.updateAuthorizer(request -> request.restApiId(target.apiId()).authorizerId(authorizerId)
                .patchOperations(patch -> patch.op("replace").path("/authorizerResultTtlInSeconds").value("300")));
    }

    private void flushResults(Target target) {
        gateway.flushStageAuthorizersCache(request -> request.restApiId(target.apiId()).stageName("prod"));
    }

    private Target api(String type, String targetOwner, String targetRegion, String credentials) {
        gateway = AwsTestClients.create(ApiGatewayClient.builder(), OWNER, Region.US_EAST_1,
                Apache5HttpClient.builder());
        cleanup.register(gateway::close);
        PublishedFunction function = function(targetOwner, targetRegion);
        String api = gateway.createRestApi(request -> request.name(function.name())).id();
        cleanup.register(() -> gateway.deleteRestApi(request -> request.restApiId(api)));
        String root = gateway.getResources(request -> request.restApiId(api)).items().getFirst().id();
        authorizerId = gateway.createAuthorizer(request -> request.restApiId(api).name("permission-authorizer")
                .type(type).authorizerUri(function.invocationUri()).authorizerCredentials(credentials)
                .identitySource("method.request.header.Authorization").authorizerResultTtlInSeconds(0)).id();
        gateway.putMethod(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .authorizationType("CUSTOM").authorizerId(authorizerId));
        gateway.putIntegration(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .type(IntegrationType.MOCK).requestTemplates(Map.of("application/json", "{\"statusCode\":200}")));
        gateway.putMethodResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .statusCode("200"));
        gateway.putIntegrationResponse(request -> request.restApiId(api).resourceId(root).httpMethod("POST")
                .statusCode("200"));
        gateway.createDeployment(request -> request.restApiId(api).stageName("prod"));
        answers(function, AUTHORIZER_ANSWER);
        return new Target(function, api, "authorizers/" + authorizerId);
    }

    @Override
    protected void invoke(Target target, int status) {
        for (String path : ApiGatewayRequests.stagePaths(target.apiId(), "prod")) {
            given().header("Authorization", EnforcementFixtures.auth("565656565656", "execute-api"))
                    .contentType("application/json").body("{}").post(path).then().statusCode(status);
        }
    }
}
