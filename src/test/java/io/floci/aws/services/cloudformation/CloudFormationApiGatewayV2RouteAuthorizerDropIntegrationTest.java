package io.floci.aws.services.cloudformation;

import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Authorizer;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.apigatewayv2.model.GetAuthorizerResponse;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.REGION;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.authorizer;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.failingResourceAfter;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.route;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stackAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The settings of an AWS::ApiGatewayV2::Route and an AWS::ApiGatewayV2::Authorizer through a real
 * stack: a setting the template drops on update reads back through GetRoute and GetAuthorizer as it
 * does on a create without it, a setting set through the API on a member the template never declared
 * survives an unrelated update, and a changed value is applied. The members AWS requires stay.
 */
@QuarkusTest
class CloudFormationApiGatewayV2RouteAuthorizerDropIntegrationTest {

    private static final String LAMBDA_URI = "arn:aws:lambda:us-east-1:000000000000:function:auth";
    private static final String TO_FIRST = "{\"Fn::Join\":[\"/\",[\"integrations\",{\"Ref\":\"First\"}]]}";
    private static final String TO_SECOND = "{\"Fn::Join\":[\"/\",[\"integrations\",{\"Ref\":\"Second\"}]]}";
    private static final String ROUTE_SETTINGS =
            ",\"AuthorizationType\":\"CUSTOM\",\"AuthorizerId\":{\"Ref\":\"Authorizer\"},"
                    + "\"Target\":" + TO_FIRST;
    private static final String AUTHORIZER_SETTINGS =
            ",\"AuthorizerResultTtlInSeconds\":300,\"EnableSimpleResponses\":true";

    @Inject
    ApiGatewayV2Service apiGatewayV2Service;

    @Inject
    CloudFormationService cloudFormationService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void routeSettingsTheTemplateDropsReadBackAsOnACreateWithoutThem() {
        String stackName = "route-drop-stack";
        stackAction("CreateStack", stackName, template(ROUTE_SETTINGS, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        Route route = route(apiGatewayV2Service, created);
        assertEquals(target(created, "First"), route.getTarget());
        assertEquals(created.getResources().get("Authorizer").getPhysicalId(), route.getAuthorizerId());

        stackAction("UpdateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Route dropped = route(apiGatewayV2Service, updated);
        assertNull(dropped.getTarget());
        assertNull(dropped.getAuthorizerId());
        assertEquals("NONE", dropped.getAuthorizationType());
        assertEquals("GET /items", dropped.getRouteKey());
        getRouteResponse(updated)
                .body("target", nullValue())
                .body("authorizerId", nullValue())
                .body("authorizationType", equalTo("NONE"))
                .body("routeKey", equalTo("GET /items"));
    }

    @Test
    void routeSettingsMadeNoValueByAConditionReadBackAsOnACreateWithoutThem() {
        String stackName = "route-novalue-stack";
        stackAction("CreateStack", stackName, template(ROUTE_SETTINGS, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);

        stackAction("UpdateStack", stackName, template(
                ",\"AuthorizationType\":\"CUSTOM\","
                        + "\"AuthorizerId\":{\"Ref\":\"AWS::NoValue\"},"
                        + "\"Target\":{\"Fn::If\":[\"Off\",{\"Ref\":\"AWS::NoValue\"}," + TO_FIRST + "]}", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Route route = route(apiGatewayV2Service, updated);
        assertNull(route.getTarget());
        assertEquals(created.getResources().get("Authorizer").getPhysicalId(), route.getAuthorizerId());
        getRouteResponse(updated).body("target", nullValue())
                .body("authorizerId", equalTo(created.getResources().get("Authorizer").getPhysicalId()));
    }

    @Test
    void routeRequestParametersFollowTheTemplate() {
        String stackName = "route-parameters-stack";
        stackAction("CreateStack", stackName, template(",\"RequestParameters\":{"
                + "\"route.request.querystring.a\":{\"Required\":true},"
                + "\"route.request.querystring.b\":{\"Required\":\"false\"}}", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        getRouteResponse(stack(cloudFormationService, stackName)).body("requestParameters", equalTo(Map.of(
                "route.request.querystring.a", Map.of("required", true),
                "route.request.querystring.b", Map.of("required", false))));

        stackAction("UpdateStack", stackName, template(",\"RequestParameters\":{"
                + "\"route.request.querystring.b\":{\"Required\":true}}", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        getRouteResponse(stack(cloudFormationService, stackName)).body("requestParameters",
                equalTo(Map.of("route.request.querystring.b", Map.of("required", true))));

        stackAction("UpdateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        getRouteResponse(stack(cloudFormationService, stackName)).body("requestParameters", nullValue());
    }

    @Test
    void authorizationScopesTheTemplateDropsReadBackEmpty() {
        String stackName = "route-scopes-drop-stack";
        stackAction("CreateStack", stackName,
                template(",\"AuthorizationType\":\"JWT\",\"AuthorizerId\":{\"Ref\":\"JwtAuthorizer\"},"
                        + "\"AuthorizationScopes\":[\"read\"]", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        assertEquals(List.of("read"), route(apiGatewayV2Service, stack(cloudFormationService, stackName))
                .getAuthorizationScopes());

        stackAction("UpdateStack", stackName,
                template(",\"AuthorizationType\":\"JWT\",\"AuthorizerId\":{\"Ref\":\"JwtAuthorizer\"}", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        List<String> scopes = route(apiGatewayV2Service, stack(cloudFormationService, stackName))
                .getAuthorizationScopes();
        assertTrue(scopes == null || scopes.isEmpty(), "expected no scopes, got " + scopes);
    }

    @Test
    void routeTargetAndAuthorizerIdSetOutsideTheStackSurviveAnUnrelatedUpdate() {
        String stackName = "route-outside-stack";
        stackAction("CreateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        String authorizerId = created.getResources().get("Authorizer").getPhysicalId();
        apiGatewayV2Service.updateRoute(REGION, created.getResources().get("HttpApi").getPhysicalId(),
                created.getResources().get("Route").getPhysicalId(),
                Map.of("target", target(created, "Second"), "authorizerId", authorizerId));

        stackAction("UpdateStack", stackName, template(",\"AuthorizationType\":\"AWS_IAM\"", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Route route = route(apiGatewayV2Service, updated);
        assertEquals("AWS_IAM", route.getAuthorizationType());
        assertEquals(target(created, "Second"), route.getTarget());
        assertEquals(authorizerId, route.getAuthorizerId());
        getRouteResponse(updated)
                .body("target", equalTo(target(created, "Second")))
                .body("authorizerId", equalTo(authorizerId));
    }

    @Test
    void aChangedRouteTargetIsApplied() {
        String stackName = "route-changed-stack";
        stackAction("CreateStack", stackName, template(",\"Target\":" + TO_FIRST, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        stackAction("UpdateStack", stackName, template(",\"Target\":" + TO_SECOND, ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        assertEquals(target(updated, "Second"), route(apiGatewayV2Service, updated).getTarget());
        getRouteResponse(updated).body("target", equalTo(target(updated, "Second")));
    }

    @Test
    void authorizerSettingsTheTemplateDropsReadBackAsOnACreateWithoutThem() {
        String stackName = "authorizer-drop-stack";
        stackAction("CreateStack", stackName, template("", AUTHORIZER_SETTINGS));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Authorizer created = authorizer(apiGatewayV2Service, stack(cloudFormationService, stackName));
        assertEquals(300, created.getAuthorizerResultTtlInSeconds());
        assertEquals(Boolean.TRUE, created.getEnableSimpleResponses());

        stackAction("UpdateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Authorizer dropped = authorizer(apiGatewayV2Service, updated);
        assertNull(dropped.getAuthorizerResultTtlInSeconds());
        assertNull(dropped.getEnableSimpleResponses());
        assertEquals("auth", dropped.getName());
        assertEquals("REQUEST", dropped.getAuthorizerType());
        assertEquals(LAMBDA_URI, dropped.getAuthorizerUri());
        assertEquals("2.0", dropped.getAuthorizerPayloadFormatVersion());
        getAuthorizerResponse(updated)
                .body("authorizerResultTtlInSeconds", nullValue())
                .body("enableSimpleResponses", nullValue())
                .body("name", equalTo("auth"))
                .body("authorizerType", equalTo("REQUEST"))
                .body("authorizerUri", equalTo(LAMBDA_URI))
                .body("authorizerPayloadFormatVersion", equalTo("2.0"));
    }

    @Test
    void authorizerSettingsMadeNoValueByAConditionReadBackAsOnACreateWithoutThem() {
        String stackName = "authorizer-novalue-stack";
        stackAction("CreateStack", stackName, template("", AUTHORIZER_SETTINGS));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        stackAction("UpdateStack", stackName, template("",
                ",\"AuthorizerResultTtlInSeconds\":{\"Fn::If\":[\"Off\",{\"Ref\":\"AWS::NoValue\"},300]},"
                        + "\"EnableSimpleResponses\":{\"Ref\":\"AWS::NoValue\"}"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Authorizer authorizer = authorizer(apiGatewayV2Service, updated);
        assertNull(authorizer.getAuthorizerResultTtlInSeconds());
        assertNull(authorizer.getEnableSimpleResponses());
        getAuthorizerResponse(updated)
                .body("authorizerResultTtlInSeconds", nullValue())
                .body("enableSimpleResponses", nullValue());
    }

    @Test
    void authorizerIdentitySourceTheTemplateDropsReadsBackEmpty() {
        String stackName = "authorizer-identity-drop-stack";
        stackAction("CreateStack", stackName,
                template("", ",\"IdentitySource\":[\"$request.header.Authorization\"]"));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        assertEquals(List.of("$request.header.Authorization"),
                authorizer(apiGatewayV2Service, stack(cloudFormationService, stackName)).getIdentitySource());

        stackAction("UpdateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        List<String> source = authorizer(apiGatewayV2Service, stack(cloudFormationService, stackName))
                .getIdentitySource();
        assertTrue(source == null || source.isEmpty(), "expected no identity source, got " + source);
    }

    @Test
    void authorizerSettingsSetOutsideTheStackSurviveAnUnrelatedUpdate() {
        String stackName = "authorizer-outside-stack";
        stackAction("CreateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        apiGatewayV2Service.updateAuthorizer(REGION, created.getResources().get("HttpApi").getPhysicalId(),
                created.getResources().get("Authorizer").getPhysicalId(),
                Map.of("authorizerResultTtlInSeconds", 120, "enableSimpleResponses", true));

        stackAction("UpdateStack", stackName,
                template("", ",\"IdentitySource\":[\"$request.header.X-Key\"]"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Authorizer authorizer = authorizer(apiGatewayV2Service, updated);
        assertEquals(List.of("$request.header.X-Key"), authorizer.getIdentitySource());
        assertEquals(120, authorizer.getAuthorizerResultTtlInSeconds());
        assertEquals(Boolean.TRUE, authorizer.getEnableSimpleResponses());
        getAuthorizerResponse(updated)
                .body("authorizerResultTtlInSeconds", equalTo(120))
                .body("enableSimpleResponses", equalTo(true));
    }

    @Test
    void changedAuthorizerSettingsAreApplied() {
        String stackName = "authorizer-changed-stack";
        stackAction("CreateStack", stackName, template("", AUTHORIZER_SETTINGS));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        stackAction("UpdateStack", stackName,
                template("", ",\"AuthorizerResultTtlInSeconds\":60,\"EnableSimpleResponses\":false"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        Stack updated = stack(cloudFormationService, stackName);
        Authorizer authorizer = authorizer(apiGatewayV2Service, updated);
        assertEquals(60, authorizer.getAuthorizerResultTtlInSeconds());
        assertEquals(Boolean.FALSE, authorizer.getEnableSimpleResponses());
        getAuthorizerResponse(updated)
                .body("authorizerResultTtlInSeconds", equalTo(60))
                .body("enableSimpleResponses", equalTo(false));
    }

    @Test
    void requestRequiredSettingsDroppedByConditionRemainWhileOptionalSettingsClear() {
        String stackName = "authorizer-required-request-stack";
        stackAction("CreateStack", stackName, template("", AUTHORIZER_SETTINGS));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String required = "\"AuthorizerUri\":\"" + LAMBDA_URI
                + "\",\"AuthorizerPayloadFormatVersion\":\"2.0\"";
        String omitted = "\"AuthorizerUri\":{\"Ref\":\"AWS::NoValue\"},"
                + "\"AuthorizerPayloadFormatVersion\":{\"Ref\":\"AWS::NoValue\"}";

        stackAction("UpdateStack", stackName, template("", "").replace(required, omitted));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        getAuthorizerResponse(stack(cloudFormationService, stackName))
                .body("authorizerType", equalTo("REQUEST"))
                .body("authorizerUri", equalTo(LAMBDA_URI))
                .body("authorizerPayloadFormatVersion", equalTo("2.0"))
                .body("authorizerResultTtlInSeconds", nullValue())
                .body("enableSimpleResponses", nullValue());
        GetAuthorizerResponse sdk = getAuthorizerWithSdk(stack(cloudFormationService, stackName));
        assertEquals(LAMBDA_URI, sdk.authorizerUri());
        assertEquals("2.0", sdk.authorizerPayloadFormatVersion());
        assertNull(sdk.authorizerResultTtlInSeconds());
    }

    @Test
    void jwtConfigurationDroppedFromStackRemainsUntilTheTypeChanges() {
        String stackName = "authorizer-required-jwt-stack";
        String required = "\"AuthorizerUri\":\"" + LAMBDA_URI
                + "\",\"AuthorizerPayloadFormatVersion\":\"2.0\"";
        String jwt = "\"JwtConfiguration\":{\"Issuer\":\"https://issuer.example\","
                + "\"Audience\":[\"aud\"]}";
        String before = template("", "").replace("\"REQUEST\"", "\"JWT\"").replace(required, jwt);
        stackAction("CreateStack", stackName, before);
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        stackAction("UpdateStack", stackName, before.replace(jwt,
                "\"JwtConfiguration\":{\"Ref\":\"AWS::NoValue\"}"));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        getAuthorizerResponse(stack(cloudFormationService, stackName))
                .body("authorizerType", equalTo("JWT"))
                .body("jwtConfiguration.issuer", equalTo("https://issuer.example"))
                .body("jwtConfiguration.audience", equalTo(List.of("aud")));
        GetAuthorizerResponse sdk = getAuthorizerWithSdk(stack(cloudFormationService, stackName));
        assertEquals("https://issuer.example", sdk.jwtConfiguration().issuer());
        assertEquals(List.of("aud"), sdk.jwtConfiguration().audience());

        stackAction("UpdateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        getAuthorizerResponse(stack(cloudFormationService, stackName))
                .body("authorizerType", equalTo("REQUEST"))
                .body("authorizerUri", equalTo(LAMBDA_URI));
    }

    private GetAuthorizerResponse getAuthorizerWithSdk(Stack stack) {
        try (ApiGatewayV2Client client = AwsTestClients.create(ApiGatewayV2Client.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder())) {
            return client.getAuthorizer(request -> request
                    .apiId(stack.getResources().get("HttpApi").getPhysicalId())
                    .authorizerId(stack.getResources().get("Authorizer").getPhysicalId()));
        }
    }

    /**
     * A stack never deletes a route by itself, only with its API; an update that keeps the API and drops a route
     * together with the authorizer it names removes both, though DeleteAuthorizer refuses while a route uses it.
     */
    @Test
    void anUpdateThatDropsARouteAndItsAuthorizerRemovesBothAndKeepsTheApi() {
        String stackName = "route-and-authorizer-drop-stack";
        stackAction("CreateStack", stackName, template(ROUTE_SETTINGS, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        String apiId = stack(cloudFormationService, stackName).getResources().get("HttpApi").getPhysicalId();
        assertEquals(1, apiGatewayV2Service.getRoutes(REGION, apiId).size());

        stackAction("UpdateStack", stackName, """
                {"Resources":{
                  "HttpApi":{"Type":"AWS::ApiGatewayV2::Api","Properties":{
                    "Name":"route-authorizer-drop-api","ProtocolType":"HTTP"}}}}
                """);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        assertEquals(apiId, stack(cloudFormationService, stackName).getResources().get("HttpApi").getPhysicalId());
        assertEquals(List.of(), apiGatewayV2Service.getRoutes(REGION, apiId));
        assertEquals(List.of(), apiGatewayV2Service.getAuthorizers(REGION, apiId));
    }

    /**
     * A stack made before the route recorded its API has no ApiId on the route or the authorizer; the update finds
     * the API in the template it came from, so the drop removes both here too.
     */
    @Test
    void anUpdateThatDropsARouteAndAnAuthorizerMadeBeforeTheApiWasRecordedRemovesBoth() {
        String stackName = "route-and-authorizer-legacy-drop-stack";
        stackAction("CreateStack", stackName, template(ROUTE_SETTINGS, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        String apiId = created.getResources().get("HttpApi").getPhysicalId();
        for (String logicalId : List.of("Route", "Authorizer", "JwtAuthorizer")) {
            created.getResources().get(logicalId).getAttributes().remove("ApiId");
        }
        cloudFormationService.updateTerminationProtection(stackName, false, REGION);
        cloudFormationService.loadPersistedState();
        assertNull(stack(cloudFormationService, stackName).getResources().get("Route").getAttributes().get("ApiId"));

        stackAction("UpdateStack", stackName, """
                {"Resources":{
                  "HttpApi":{"Type":"AWS::ApiGatewayV2::Api","Properties":{
                    "Name":"route-authorizer-drop-api","ProtocolType":"HTTP"}}}}
                """);
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");

        assertEquals(List.of(), apiGatewayV2Service.getRoutes(REGION, apiId));
        assertEquals(List.of(), apiGatewayV2Service.getAuthorizers(REGION, apiId));
    }

    /**
     * An earlier Floci stored a JWT route that names no authorizer, which CreateRoute and UpdateRoute refuse now.
     * A stack update that fails puts such a route back as it was; the rollback does not fail on it.
     */
    @Test
    void aFailedUpdatePutsBackAJwtRouteThatNamesNoAuthorizerAsItWas() {
        String stackName = "route-rollback-stack";
        stackAction("CreateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        String apiId = created.getResources().get("HttpApi").getPhysicalId();
        Route stored = route(apiGatewayV2Service, created);
        stored.setAuthorizationType("JWT");
        stored.setAuthorizerId(null);
        apiGatewayV2Service.restoreRoute(REGION, apiId, stored);

        stackAction("UpdateStack", stackName, withFailingResource(template(
                ",\"AuthorizationType\":\"CUSTOM\",\"AuthorizerId\":{\"Ref\":\"Authorizer\"}", ""),
                failingResourceAfter("Route")));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");

        Route restored = route(apiGatewayV2Service, stack(cloudFormationService, stackName));
        assertEquals("JWT", restored.getAuthorizationType());
        assertNull(restored.getAuthorizerId());
        assertEquals(stored.getRouteId(), restored.getRouteId());
    }

    /**
     * A route outside the stack that names the stack's authorizer makes DeleteStack fail on the authorizer, as
     * DeleteAuthorizer refuses it: the stack reports DELETE_FAILED with the route that uses it, and a second
     * DeleteStack ends the stack.
     */
    @Test
    void aStackDeleteFailsOnAnAuthorizerThatARouteOutsideTheStackUses() {
        String stackName = "authorizer-in-use-stack";
        stackAction("CreateStack", stackName, template("", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        Stack created = stack(cloudFormationService, stackName);
        String apiId = created.getResources().get("HttpApi").getPhysicalId();
        String authorizerId = created.getResources().get("Authorizer").getPhysicalId();
        apiGatewayV2Service.createRoute(REGION, apiId, Map.of("routeKey", "GET /outside",
                "authorizationType", "CUSTOM", "authorizerId", authorizerId));

        stackAction("DeleteStack", stackName, null);
        CfnStackWaits.awaitStatus(stackName, "DELETE_FAILED");

        StackResource failed = stack(cloudFormationService, stackName).getResources().get("Authorizer");
        assertEquals("DELETE_FAILED", failed.getStatus());
        assertEquals("Cannot delete authorizer 'auth', is referenced in route: GET /outside", failed.getStatusReason());

        stackAction("DeleteStack", stackName, null);
        CfnStackWaits.awaitStackDeleted(stackName);
    }

    private ValidatableResponse getRouteResponse(Stack stack) {
        String apiId = stack.getResources().get("HttpApi").getPhysicalId();
        String routeId = stack.getResources().get("Route").getPhysicalId();
        return given().when().get("/v2/apis/" + apiId + "/routes/" + routeId)
                .then().statusCode(200);
    }

    private ValidatableResponse getAuthorizerResponse(Stack stack) {
        String apiId = stack.getResources().get("HttpApi").getPhysicalId();
        String authorizerId = stack.getResources().get("Authorizer").getPhysicalId();
        return given().when().get("/v2/apis/" + apiId + "/authorizers/" + authorizerId)
                .then().statusCode(200);
    }

    /** {@code template} with {@code resource}, a JSON member that starts with a comma, added to its Resources. */
    private static String withFailingResource(String template, String resource) {
        int end = template.lastIndexOf("}}");
        return template.substring(0, end) + resource + template.substring(end);
    }

    /** The target of a route to the integration {@code logicalId} of the stack. */
    private static String target(Stack stack, String logicalId) {
        return "integrations/" + stack.getResources().get(logicalId).getPhysicalId();
    }

    /**
     * An HTTP API, a REQUEST authorizer, a JWT authorizer and a route, with no container involved.
     * {@code routeSettings} and {@code authorizerSettings} add properties to the route and the REQUEST
     * authorizer, as JSON fragments that start with a comma.
     */
    private static String template(String routeSettings, String authorizerSettings) {
        return """
                {"Conditions":{"Off":{"Fn::Equals":["a","a"]}},
                 "Resources":{
                  "HttpApi":{"Type":"AWS::ApiGatewayV2::Api","Properties":{
                    "Name":"route-authorizer-drop-api","ProtocolType":"HTTP"}},
                  "Authorizer":{"Type":"AWS::ApiGatewayV2::Authorizer","Properties":{
                    "ApiId":{"Ref":"HttpApi"},"Name":"auth","AuthorizerType":"REQUEST",
                    "AuthorizerUri":"%s","AuthorizerPayloadFormatVersion":"2.0"%s}},
                  "JwtAuthorizer":{"Type":"AWS::ApiGatewayV2::Authorizer","Properties":{
                    "ApiId":{"Ref":"HttpApi"},"Name":"jwt","AuthorizerType":"JWT",
                    "IdentitySource":["$request.header.Authorization"],
                    "JwtConfiguration":{"Audience":["aud"],"Issuer":"https://issuer.example"}}},
                  "First":{"Type":"AWS::ApiGatewayV2::Integration","Properties":{
                    "ApiId":{"Ref":"HttpApi"},"IntegrationType":"HTTP_PROXY","IntegrationMethod":"GET",
                    "IntegrationUri":"https://first.example","PayloadFormatVersion":"1.0"}},
                  "Second":{"Type":"AWS::ApiGatewayV2::Integration","Properties":{
                    "ApiId":{"Ref":"HttpApi"},"IntegrationType":"HTTP_PROXY","IntegrationMethod":"GET",
                    "IntegrationUri":"https://second.example","PayloadFormatVersion":"1.0"}},
                  "Route":{"Type":"AWS::ApiGatewayV2::Route","Properties":{
                    "ApiId":{"Ref":"HttpApi"},"RouteKey":"GET /items"%s}}}}
                """.formatted(LAMBDA_URI, authorizerSettings, routeSettings);
    }
}
