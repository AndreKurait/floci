package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::Serverless::Api} deployed as a stack, read back and called through API Gateway. */
@QuarkusTest
class SamRestApiIntegrationTest {

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "sam-rest-api-" + UUID.randomUUID();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void settingsFollowTheTemplate() {
        deploy("CreateStack", settingsTemplate("REGIONAL", "image~1png", 100, true), "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        assertSettings(apiId, "REGIONAL", "image/png", 100, true);
        given().get("/execute-api/" + apiId + "/live/items").then().statusCode(403);

        deploy("UpdateStack", settingsTemplate("EDGE", "image~1gif", 200, false), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("Api"));
        assertSettings(apiId, "EDGE", "image/gif", 200, false);
        given().get("/execute-api/" + apiId + "/live/items").then().statusCode(200);
    }

    private String settingsTemplate(String endpoint, String mediaType, int number, boolean disabled) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Api:
                    Type: AWS::Serverless::Api
                    Properties:
                      Name: %1$s
                      StageName: live
                      EndpointConfiguration: {Type: %2$s}
                      BinaryMediaTypes: [%3$s]
                      MinimumCompressionSize: %4$d
                      DisableExecuteApiEndpoint: %5$s
                      ApiKeySourceType: AUTHORIZER
                      Tags: {number: '%4$d'}
                      PropagateTags: true
                      DefinitionBody:
                        swagger: '2.0'
                        info: {title: api, version: '1.0'}
                        paths:
                          /items:
                            get:
                              responses: {'200': {description: ok}}
                              x-amazon-apigateway-integration:
                                type: mock
                                requestTemplates: {application/json: '{"statusCode": 200}'}
                                responses: {default: {statusCode: '200'}}
                """.formatted(stackName, endpoint, mediaType, number, disabled);
    }

    private static void assertSettings(String apiId, String endpoint, String mediaType, int number, boolean disabled) {
        JsonPath api = get("/restapis/" + apiId);
        assertEquals(List.of(endpoint), api.getList("endpointConfiguration.types"));
        assertEquals(List.of(mediaType), api.getList("binaryMediaTypes"));
        assertEquals(number, api.getInt("minimumCompressionSize"));
        assertEquals(disabled, api.getBoolean("disableExecuteApiEndpoint"));
        assertEquals("AUTHORIZER", api.getString("apiKeySource"));
        assertEquals("" + number, api.getMap("tags").get("number"));

        Map<String, String> stageTags = get("/restapis/" + apiId + "/stages/live").getMap("tags");
        assertEquals("" + number, stageTags.get("number"));
        assertFalse(stageTags.containsKey("stateMachine:createdBy"));
    }

    @Test
    void theEventsOfAFunctionAreRoutedWithTheirAuth() {
        deploy("CreateStack", eventsTemplate("/closed", "{ApiKeyRequired: true}"), "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        assertMethod(apiId, "/closed", "NONE", true);
        assertMethod(apiId, "/signed", "AWS_IAM", false);
        assertEquals("arn:aws:iam::*:user/*", method(apiId, "/signed").getString("methodIntegration.credentials"));
        for (String path : List.of("/closed", "/signed")) {
            given().get("/execute-api/" + apiId + "/live" + path).then().statusCode(403);
        }
        String policy = get("/2015-03-31/functions/" + physicalId("Fn") + "/policy").getString("Policy");
        assertTrue(policy.contains(":" + apiId + "/*/GET/closed"), policy);

        deploy("UpdateStack", eventsTemplate("/moved", "{Authorizer: AWS_IAM}"), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("Api"));
        assertMethod(apiId, "/moved", "AWS_IAM", false);
        assertNull(resourceId(apiId, "/closed"));
        policy = get("/2015-03-31/functions/" + physicalId("Fn") + "/policy").getString("Policy");
        assertFalse(policy.contains("/GET/closed"), policy);
    }

    @Test
    void theEventsOfAFunctionFollowItsAlias() {
        String template = eventsTemplate("/open", "{ApiKeyRequired: true}");
        deploy("CreateStack", template, "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        String policy = "/2015-03-31/functions/" + physicalId("Fn") + "/policy";
        assertTrue(method(apiId, "/open").getString("methodIntegration.uri")
                .endsWith(physicalId("Fn") + "/invocations"));
        assertTrue(get(policy).getString("Policy").contains(":" + apiId + "/*/GET/open"));

        deploy("UpdateStack", template.replace("Handler: index.handler",
                "Handler: index.handler\n      AutoPublishAlias: live"), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("Api"));
        String uri = method(apiId, "/open").getString("methodIntegration.uri");
        assertTrue(uri.endsWith(physicalId("Fn") + ":live/invocations"), uri);
        assertTrue(get(policy + "?Qualifier=live").getString("Policy").contains(":" + apiId + "/*/GET/open"));
        given().get(policy).then().statusCode(404);

        deploy("UpdateStack", template, "UPDATE_COMPLETE");
        assertTrue(get(policy).getString("Policy").contains(":" + apiId + "/*/GET/open"));
    }

    private static String eventsTemplate(String path, String auth) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Api: {Type: AWS::Serverless::Api, Properties: {StageName: live}}
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                      Events:
                        First: {Type: Api, Properties: {RestApiId: !Ref Api, Path: %s, Method: GET, Auth: %s}}
                        Signed: {Type: Api, Properties: {RestApiId: !Ref Api, Path: /signed, Method: GET,
                          Auth: {Authorizer: AWS_IAM}}}
                """.formatted(path, auth);
    }

    @Test
    void theAuthorizersGuardTheOperations() {
        deploy("CreateStack", authorizersTemplate("Token", 20), "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        assertMethod(apiId, "/default", "CUSTOM", false);
        assertMethod(apiId, "/pool", "COGNITO_USER_POOLS", false);
        assertEquals(List.of("read"), method(apiId, "/pool").getList("authorizationScopes"));
        assertAuthorizers(apiId, 20);
        String policy = get("/2015-03-31/functions/" + physicalId("Fn") + "/policy").getString("Policy");
        assertTrue(policy.contains(":" + apiId + "/authorizers/*"), policy);
        for (String path : List.of("/default", "/pool")) {
            given().get("/execute-api/" + apiId + "/live" + path).then().statusCode(401);
        }

        deploy("UpdateStack", authorizersTemplate("Pool", 30), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("Api"));
        assertMethod(apiId, "/default", "COGNITO_USER_POOLS", false);
        assertAuthorizers(apiId, 30);
        given().get("/execute-api/" + apiId + "/live/default").then().statusCode(401);
    }

    private static void assertAuthorizers(String apiId, int ttl) {
        JsonPath authorizers = get("/restapis/" + apiId + "/authorizers");
        assertEquals(2, authorizers.getList("item").size());
        String token = "item.find { it.name == 'Token' }.";
        assertEquals("TOKEN", authorizers.getString(token + "type"));
        assertEquals("method.request.header.X-Id", authorizers.getString(token + "identitySource"));
        assertEquals(ttl, authorizers.getInt(token + "authorizerResultTtlInSeconds"));
        assertEquals("COGNITO_USER_POOLS", authorizers.getString("item.find { it.name == 'Pool' }.type"));
    }

    private static String authorizersTemplate(String defaultAuthorizer, int ttl) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Users: {Type: AWS::Cognito::UserPool}
                  Api:
                    Type: AWS::Serverless::Api
                    Properties:
                      StageName: live
                      Auth:
                        DefaultAuthorizer: %s
                        Authorizers:
                          Token: {FunctionArn: !GetAtt Fn.Arn, Identity: {Header: X-Id, ReauthorizeEvery: %d}}
                          Pool: {UserPoolArn: !GetAtt Users.Arn, AuthorizationScopes: [read]}
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                      Events:
                        Default: {Type: Api, Properties: {RestApiId: !Ref Api, Path: /default, Method: GET}}
                        Pool: {Type: Api, Properties: {RestApiId: !Ref Api, Path: /pool, Method: GET,
                          Auth: {Authorizer: Pool}}}
                """.formatted(defaultAuthorizer, ttl);
    }

    @Test
    void theSharedApiIsAsClosedAsItsTemplateSays() {
        deploy("CreateStack", sharedApiTemplate("/keyed", "{ApiKeyRequired: true}", false), "CREATE_COMPLETE");
        String apiId = physicalId("ServerlessRestApi");
        assertMethod(apiId, "/keyed", "NONE", true);
        given().get("/execute-api/" + apiId + "/Prod/keyed").then().statusCode(403);
        assertFalse(get("/restapis/" + apiId).getBoolean("disableExecuteApiEndpoint"));

        deploy("UpdateStack", sharedApiTemplate("/signed", "{Authorizer: AWS_IAM}", true), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("ServerlessRestApi"));
        assertMethod(apiId, "/signed", "AWS_IAM", false);
        assertNull(resourceId(apiId, "/keyed"));
        assertTrue(get("/restapis/" + apiId).getBoolean("disableExecuteApiEndpoint"));
    }

    /** A stack deployed when each path and operation of the shared API was a resource of its own. */
    @Test
    void aStackWithAResourcePerPathKeepsItsApiAndStageOnUpdate() {
        deploy("CreateStack", """
                AWSTemplateFormatVersion: '2010-09-09'
                Resources:
                  ServerlessRestApi: {Type: AWS::ApiGateway::RestApi, Properties: {Name: shared}}
                  ServerlessRestApiResourceKeyed:
                    Type: AWS::ApiGateway::Resource
                    Properties: {RestApiId: !Ref ServerlessRestApi, PathPart: keyed,
                      ParentId: !GetAtt ServerlessRestApi.RootResourceId}
                  ServerlessRestApiMethodKeyedGet:
                    Type: AWS::ApiGateway::Method
                    Properties: {RestApiId: !Ref ServerlessRestApi, ResourceId: !Ref ServerlessRestApiResourceKeyed,
                      HttpMethod: GET, AuthorizationType: NONE, Integration: {Type: MOCK}}
                  ServerlessRestApiDeployment:
                    Type: AWS::ApiGateway::Deployment
                    DependsOn: [ServerlessRestApiMethodKeyedGet]
                    Properties: {RestApiId: !Ref ServerlessRestApi}
                  ServerlessRestApiProdStage:
                    Type: AWS::ApiGateway::Stage
                    Properties: {RestApiId: !Ref ServerlessRestApi, StageName: Prod,
                      DeploymentId: !Ref ServerlessRestApiDeployment}
                """, "CREATE_COMPLETE");
        String apiId = physicalId("ServerlessRestApi");

        deploy("UpdateStack", sharedApiTemplate("/keyed", "{ApiKeyRequired: true}", false), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("ServerlessRestApi"));
        assertMethod(apiId, "/keyed", "NONE", true);
        assertEquals("Prod", get("/restapis/" + apiId + "/stages/Prod").getString("stageName"));
        given().get("/execute-api/" + apiId + "/Prod/keyed").then().statusCode(403);
    }

    private static String sharedApiTemplate(String path, String auth, boolean disabled) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Globals: {Api: {Name: shared, DisableExecuteApiEndpoint: %s}}
                Resources:
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                      Events:
                        Get: {Type: Api, Properties: {Path: %s, Method: GET, Auth: %s}}
                """.formatted(disabled, path, auth);
    }

    @Test
    void corsGatewayResponsesAndModelsAnswerWithoutTheFunction() {
        deploy("CreateStack", answersTemplate("https://a.test", 418), "CREATE_COMPLETE");
        String apiId = physicalId("Api");
        assertAnswers(apiId, "https://a.test", 418);

        deploy("UpdateStack", answersTemplate("https://b.test", 451), "UPDATE_COMPLETE");
        assertEquals(apiId, physicalId("Api"));
        assertAnswers(apiId, "https://b.test", 451);
    }

    private static void assertAnswers(String apiId, String origin, int status) {
        String url = "/execute-api/" + apiId + "/live/users";
        given().header("Origin", origin).options(url).then().statusCode(200)
                .header("Access-Control-Allow-Origin", origin).header("Access-Control-Allow-Methods", "OPTIONS,POST");
        given().contentType("application/json").body("{}").post(url).then().statusCode(status)
                .header("X-Reason", "body");
    }

    private static String answersTemplate(String origin, int status) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Api:
                    Type: AWS::Serverless::Api
                    Properties:
                      StageName: live
                      Cors: "'%s'"
                      GatewayResponses:
                        BAD_REQUEST_BODY: {StatusCode: %d, ResponseParameters: {Headers: {X-Reason: "'body'"}}}
                      Models:
                        User: {type: object, required: [name], properties: {name: {type: string}}}
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                      Events:
                        Add: {Type: Api, Properties: {RestApiId: !Ref Api, Path: /users, Method: POST,
                          RequestModel: {Model: User, Required: true, ValidateBody: true}}}
                """.formatted(origin, status);
    }

    @Test
    void theKeyOfAUsagePlanOpensTheApis() {
        deploy("CreateStack", planTemplate("SHARED", "SHARED", 1000), "CREATE_COMPLETE");
        String first = physicalId("First");
        String key = get("/apikeys/" + physicalId("ServerlessApiKey") + "?includeValue=true").getString("value");
        String plan = physicalId("ServerlessUsagePlan");
        assertEquals(1000, get("/usageplans/" + plan).getInt("quota.limit"));
        assertCall(first, null, 403);
        assertCall(first, "not-" + key, 403);
        assertCall(first, key, 200);
        assertCall(physicalId("Second"), key, 200);

        deploy("UpdateStack", planTemplate("SHARED", "NONE", 2000), "UPDATE_COMPLETE");
        assertEquals(plan, physicalId("ServerlessUsagePlan"));
        assertEquals(2000, get("/usageplans/" + plan).getInt("quota.limit"));
        assertCall(first, key, 200);
        assertCall(physicalId("Second"), key, 403);

        deploy("UpdateStack", planTemplate("PER_API", "NONE", 2000), "UPDATE_COMPLETE");
        given().get("/usageplans/" + plan).then().statusCode(404);
        assertCall(first, key, 403);
        assertCall(first, get("/apikeys/" + physicalId("FirstApiKey") + "?includeValue=true").getString("value"), 200);
    }

    private static void assertCall(String apiId, String key, int status) {
        given().headers(key == null ? Map.of() : Map.of("x-api-key", key))
                .get("/execute-api/" + apiId + "/live/items").then().statusCode(status);
    }

    private static String planTemplate(String first, String second, int quota) {
        String api = """
                  %s:
                    Type: AWS::Serverless::Api
                    Properties:
                      StageName: live
                      Auth: {ApiKeyRequired: true, UsagePlan: {CreateUsagePlan: %s%s}}
                      DefinitionBody:
                        swagger: '2.0'
                        info: {title: api, version: '1.0'}
                        paths:
                          /items:
                            get:
                              responses: {'200': {description: ok}}
                              x-amazon-apigateway-integration:
                                type: mock
                                requestTemplates: {application/json: '{"statusCode": 200}'}
                                responses: {default: {statusCode: '200'}}
                """;
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                """ + api.formatted("First", first, ", Quota: {Limit: " + quota + ", Period: DAY}")
                + api.formatted("Second", second, "");
    }

    @Test
    void aDomainRoutesToTheApiAndHasItsRecords() {
        String zone = UUID.randomUUID().toString().substring(0, 8) + ".example.com";
        String domain = "api." + zone;
        deploy("CreateStack", domainTemplate(zone, "[orders-v1, b]"), "CREATE_COMPLETE");
        String regionalName = get("/domainnames/" + domain).getString("regionalDomainName");
        for (String path : List.of("/ordersv1/items", "/b/items")) {
            given().header("Host", domain).get(path).then().statusCode(200);
        }
        String records = given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20261002/us-east-1/route53/aws4_request")
                .get("/2013-04-01/hostedzone/" + physicalId("Zone") + "/rrset")
                .then().statusCode(200).extract().asString();
        assertTrue(records.contains("<DNSName>" + regionalName), records);

        deploy("UpdateStack", domainTemplate(zone, "[c]"), "UPDATE_COMPLETE");
        assertEquals(regionalName, get("/domainnames/" + domain).getString("regionalDomainName"));
        assertEquals(List.of("c"), get("/domainnames/" + domain + "/basepathmappings").getList("item.basePath"));
        given().header("Host", domain).get("/c/items").then().statusCode(200);
    }

    private static String domainTemplate(String zone, String basePaths) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Zone: {Type: AWS::Route53::HostedZone, Properties: {Name: %1$s}}
                  Certificate:
                    Type: AWS::CertificateManager::Certificate
                    Properties: {DomainName: api.%1$s, ValidationMethod: DNS}
                  Api:
                    Type: AWS::Serverless::Api
                    Properties:
                      StageName: live
                      Domain:
                        DomainName: api.%1$s
                        CertificateArn: !Ref Certificate
                        BasePath: %2$s
                        Route53: {HostedZoneId: !Ref Zone}
                      DefinitionBody:
                        swagger: '2.0'
                        info: {title: api, version: '1.0'}
                        paths:
                          /items:
                            get:
                              responses: {'200': {description: ok}}
                              x-amazon-apigateway-integration:
                                type: mock
                                requestTemplates: {application/json: '{"statusCode": 200}'}
                                responses: {default: {statusCode: '200'}}
                """.formatted(zone, basePaths);
    }

    private static void assertMethod(String apiId, String path, String authorizationType, boolean apiKeyRequired) {
        JsonPath method = method(apiId, path);
        assertEquals(authorizationType, method.getString("authorizationType"));
        assertEquals(apiKeyRequired, method.getBoolean("apiKeyRequired"));
    }

    private static JsonPath method(String apiId, String path) {
        return get("/restapis/" + apiId + "/resources/" + resourceId(apiId, path) + "/methods/GET");
    }

    private static String resourceId(String apiId, String path) {
        return get("/restapis/" + apiId + "/resources").getString("item.find { it.path == '" + path + "' }.id");
    }

    @Test
    void anApiWhoseConditionIsFalseIsLeftOut() {
        deploy("CreateStack", """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Conditions: {Never: !Equals [a, b]}
                Resources:
                  Topic: {Type: AWS::SNS::Topic}
                  Api: {Type: AWS::Serverless::Api, Condition: Never, Properties: {StageName: live}}
                """, "CREATE_COMPLETE");

        assertEquals(List.of("Topic"),
                List.copyOf(stack(cloudFormationService, stackName).getResources().keySet()));
    }

    private String physicalId(String logicalId) {
        return stack(cloudFormationService, stackName).getResources().get(logicalId).getPhysicalId();
    }

    private void deploy(String action, String template, String status) {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("StackName", stackName).formParam("TemplateBody", template)
                .formParam("Capabilities.member.1", "CAPABILITY_AUTO_EXPAND")
                .formParam("Capabilities.member.2", "CAPABILITY_IAM")
                .post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, status);
    }

    private static JsonPath get(String path) {
        return given().get(path).then().statusCode(200).extract().jsonPath();
    }
}
