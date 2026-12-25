package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.failingResourceAfter;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stackAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

/**
 * The settings of the AWS::ApiGatewayV2 resources a real stack creates, updates and rolls back, as
 * the API Gateway v2 API reads them back.
 */
@QuarkusTest
class CloudFormationApiGatewayV2SettingsIntegrationTest {

    private static final String LOG_GROUP = "arn:aws:logs:us-east-1:000000000000:log-group:access";

    @Inject
    CloudFormationService cloudFormationService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void apiSettingsFollowTheTemplateAndComeBackAfterAFailedUpdate() {
        String stackName = "v2-api-settings-stack";
        String settings = """
                ,"Version":"%s","IpAddressType":"dualstack","DisableExecuteApiEndpoint":%s,"Target":"%s",
                "RouteKey":"%s","BasePath":"prepend","Body":{"openapi":"3.0.1","info":{"title":"t","version":"1"},
                  "servers":[{"url":"https://a.example/v1"}],"paths":{"/%s":{"get":{}}}}
                """;
        String first = settings.formatted("1", "true", "https://a.example", "GET /quick", "body");
        String second = settings.formatted("2", "false", "https://b.example", "GET /changed", "other");
        stackAction("CreateStack", stackName, apiTemplate(first, ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        Stack created = stack(cloudFormationService, stackName);
        assertApi(created, "1", true, "https://a.example", "GET /quick", "GET /v1/body");

        stackAction("UpdateStack", stackName, apiTemplate(second, failingResourceAfter("Api")));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertApi(created, "1", true, "https://a.example", "GET /quick", "GET /v1/body");

        stackAction("UpdateStack", stackName, apiTemplate(second, ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        assertApi(created, "2", false, "https://b.example", "GET /changed", "GET /v1/other");
    }

    private void assertApi(Stack stack, String version, boolean endpointDisabled, String target, String... routeKeys) {
        get(stack, "")
                .body("version", equalTo(version))
                .body("ipAddressType", equalTo("dualstack"))
                .body("disableExecuteApiEndpoint", equalTo(endpointDisabled));
        get(stack, "/routes")
                .body("items.routeKey", containsInAnyOrder(routeKeys))
                .body("items.findAll { it.apiGatewayManaged }.routeKey", contains(routeKeys[0]));
        get(stack, "/integrations")
                .body("items.integrationUri", contains(target))
                .body("items[0].apiGatewayManaged", equalTo(true));
        get(stack, "/stages/$default").body("apiGatewayManaged", equalTo(true));
    }

    @Test
    void childSettingsFollowTheTemplateAndComeBackAfterAFailedUpdate() {
        String stackName = "v2-child-settings-stack";
        stackAction("CreateStack", stackName, childTemplate("first", ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        Stack created = stack(cloudFormationService, stackName);
        assertChildren(created, "first");

        stackAction("UpdateStack", stackName, childTemplate("second",
                failingResourceAfter("Integration", "Authorizer", "Deployment")));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertChildren(created, "first");

        stackAction("UpdateStack", stackName, childTemplate("second", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        assertChildren(created, "second");
    }

    private void assertChildren(Stack stack, String value) {
        get(stack, "/integrations/" + stack.getResources().get("Integration").getPhysicalId())
                .body("tlsConfig.serverNameToVerify", equalTo(value + ".example"));
        get(stack, "/authorizers/" + stack.getResources().get("Authorizer").getPhysicalId())
                .body("identityValidationExpression", equalTo(value));
        String deploymentId = stack.getResources().get("Deployment").getPhysicalId();
        get(stack, "/deployments/" + deploymentId).body("description", equalTo(value));
        for (String stage : List.of("first", "second")) {
            // An update gives the second stage the deployment and leaves the first with it.
            boolean deployed = "first".equals(stage) || stage.equals(value);
            get(stack, "/stages/" + stage).body("deploymentId", deployed ? equalTo(deploymentId) : nullValue());
        }
    }

    private static String childTemplate(String value, String extraResources) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Name":"child-api","ProtocolType":"HTTP"}},
                  "Integration":{"Type":"AWS::ApiGatewayV2::Integration","Properties":{"ApiId":{"Ref":"Api"},
                    "IntegrationType":"HTTP_PROXY","IntegrationMethod":"GET","PayloadFormatVersion":"1.0",
                    "IntegrationUri":"https://a.example","TlsConfig":{"ServerNameToVerify":"%s.example"}}},
                  "Authorizer":{"Type":"AWS::ApiGatewayV2::Authorizer","Properties":{"ApiId":{"Ref":"Api"},
                    "Name":"tokens","AuthorizerType":"JWT","IdentitySource":["$request.header.Authorization"],
                    "JwtConfiguration":{"Issuer":"https://a.example","Audience":["a"]},
                    "IdentityValidationExpression":"%s"}},
                  "First":{"Type":"AWS::ApiGatewayV2::Stage","Properties":{"ApiId":{"Ref":"Api"},"StageName":"first"}},
                  "Second":{"Type":"AWS::ApiGatewayV2::Stage",
                    "Properties":{"ApiId":{"Ref":"Api"},"StageName":"second"}},
                  "Deployment":{"Type":"AWS::ApiGatewayV2::Deployment","DependsOn":["First","Second"],
                    "Properties":{"ApiId":{"Ref":"Api"},"StageName":"%s","Description":"%s"}}%s}}
                """.formatted(value, value, value, value, extraResources);
    }

    /** An HTTP API; {@code settings} adds properties, starting with a comma. */
    private static String apiTemplate(String settings, String extraResources) {
        return """
                {"Resources":{"Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Name":"settings-api",
                  "ProtocolType":"HTTP"%s}}%s}}
                """.formatted(settings, extraResources);
    }

    @Test
    void stageSettingsFollowTheTemplateAndComeBackAfterAFailedUpdate() {
        String stackName = "v2-stage-settings-stack";
        String settings = """
                ,"Description":"%s","ClientCertificateId":"cert-1","DeploymentId":{"Ref":"Deployment"},
                "AccessLogSettings":{"DestinationArn":"%s","Format":"$context.requestId"},
                "DefaultRouteSettings":{"DetailedMetricsEnabled":true,"ThrottlingBurstLimit":%d,
                  "ThrottlingRateLimit":12.5},
                "RouteSettings":{"$connect":{"LoggingLevel":"INFO","DataTraceEnabled":"false"}},
                "Tags":{"team":"%s"}
                """;
        stackAction("CreateStack", stackName, stageTemplate(settings.formatted("first", LOG_GROUP, 10, "one"), ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        Stack created = stack(cloudFormationService, stackName);
        assertFirstStage(created);

        stackAction("UpdateStack", stackName, stageTemplate(settings.formatted("second", LOG_GROUP, 20, "two"),
                failingResourceAfter("Stage")));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertFirstStage(created);

        stackAction("UpdateStack", stackName, stageTemplate(
                ",\"DefaultRouteSettings\":{\"ThrottlingBurstLimit\":20},\"Tags\":{\"owner\":\"two\"}", ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        get(created, "/stages/prod")
                .body("defaultRouteSettings", equalTo(Map.of("throttlingBurstLimit", 20)))
                .body("tags.findAll { !it.key.startsWith('aws:') }", equalTo(Map.of("owner", "two")))
                .body("accessLogSettings.destinationArn", equalTo(LOG_GROUP));
    }

    @Test
    void routeSettingsFollowTheTemplateAndComeBackAfterAFailedUpdate() {
        String stackName = "v2-route-settings-stack";
        String settings = """
                ,"ApiKeyRequired":%s,"OperationName":"%s","ModelSelectionExpression":"$request.body.kind",
                "RouteResponseSelectionExpression":"$default","RequestModels":{"$default":"Order"},
                "RequestParameters":{"route.request.querystring.token":{"Required":true}}
                """;
        stackAction("CreateStack", stackName, routeTemplate(settings.formatted("true", "first"), ""));
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");

        Stack created = stack(cloudFormationService, stackName);
        assertRoute(created, true, "first");

        stackAction("UpdateStack", stackName, routeTemplate(settings.formatted("false", "second"),
                failingResourceAfter("Route")));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertRoute(created, true, "first");

        stackAction("UpdateStack", stackName, routeTemplate(settings.formatted("false", "second"), ""));
        CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
        assertRoute(created, false, "second");
    }

    private void assertRoute(Stack stack, boolean apiKeyRequired, String operationName) {
        get(stack, "/routes/" + stack.getResources().get("Route").getPhysicalId())
                .body("apiKeyRequired", equalTo(apiKeyRequired))
                .body("operationName", equalTo(operationName))
                .body("modelSelectionExpression", equalTo("$request.body.kind"))
                .body("routeResponseSelectionExpression", equalTo("$default"))
                .body("requestModels", equalTo(Map.of("$default", "Order")))
                .body("requestParameters",
                        equalTo(Map.of("route.request.querystring.token", Map.of("required", true))));
    }

    /** A WebSocket API with a $connect route; {@code settings} adds route properties, starting with a comma. */
    private static String routeTemplate(String settings, String extraResources) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Name":"route-settings-api",
                    "ProtocolType":"WEBSOCKET","RouteSelectionExpression":"$request.body.action"}},
                  "Route":{"Type":"AWS::ApiGatewayV2::Route","Properties":{
                    "ApiId":{"Ref":"Api"},"RouteKey":"$connect"%s}}%s}}
                """.formatted(settings, extraResources);
    }

    private void assertFirstStage(Stack stack) {
        get(stack, "/stages/prod")
                .body("description", equalTo("first"))
                .body("clientCertificateId", equalTo("cert-1"))
                .body("deploymentId", equalTo(stack.getResources().get("Deployment").getPhysicalId()))
                .body("accessLogSettings.destinationArn", equalTo(LOG_GROUP))
                .body("accessLogSettings.format", equalTo("$context.requestId"))
                .body("defaultRouteSettings.detailedMetricsEnabled", equalTo(true))
                .body("defaultRouteSettings.throttlingBurstLimit", equalTo(10))
                .body("defaultRouteSettings.throttlingRateLimit", equalTo(12.5f))
                .body("defaultRouteSettings.loggingLevel", nullValue())
                .body("routeSettings.'$connect'.loggingLevel", equalTo("INFO"))
                .body("routeSettings.'$connect'.dataTraceEnabled", equalTo(false))
                .body("tags.findAll { !it.key.startsWith('aws:') }", equalTo(Map.of("team", "one")));
    }

    private static ValidatableResponse get(Stack stack, String path) {
        return given().when().get("/v2/apis/" + stack.getResources().get("Api").getPhysicalId() + path)
                .then().statusCode(200);
    }

    /** A WebSocket API with a deployment and a stage; {@code settings} adds stage properties, starting with a comma. */
    private static String stageTemplate(String settings, String extraResources) {
        return """
                {"Resources":{
                  "Api":{"Type":"AWS::ApiGatewayV2::Api","Properties":{"Name":"stage-settings-api",
                    "ProtocolType":"WEBSOCKET","RouteSelectionExpression":"$request.body.action"}},
                  "Deployment":{"Type":"AWS::ApiGatewayV2::Deployment","Properties":{"ApiId":{"Ref":"Api"}}},
                  "Stage":{"Type":"AWS::ApiGatewayV2::Stage","Properties":{
                    "ApiId":{"Ref":"Api"},"StageName":"prod"%s}}%s}}
                """.formatted(settings, extraResources);
    }
}
