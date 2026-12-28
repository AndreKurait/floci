package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::Serverless::HttpApi} deployed as a stack, read back and called through API Gateway. */
@QuarkusTest
class SamHttpApiIntegrationTest {

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "sam-http-api-" + UUID.randomUUID();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void routesOfEventsAndOfTheDefinitionAskForTheirAuthorizers() {
        deploy("CreateStack", """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Api:
                    Type: AWS::Serverless::HttpApi
                    Properties:
                      Name: %s
                      Auth:
                        EnableIamAuthorizer: true
                        DefaultAuthorizer: Jwt
                        Authorizers:
                          Jwt:
                            IdentitySource: $request.header.Authorization
                            AuthorizationScopes: [read]
                            JwtConfiguration: {issuer: 'https://issuer.example.com', audience: [client]}
                          Lambda:
                            FunctionArn: !GetAtt Handler.Arn
                            AuthorizerPayloadFormatVersion: 2.0
                            EnableSimpleResponses: true
                            EnableFunctionDefaultPermissions: true
                            Identity: {Headers: [X-Token], ReauthorizeEvery: 30}
                      DefinitionBody:
                        openapi: 3.0.1
                        info: {title: api, version: '1.0'}
                        paths:
                          /documented:
                            get:
                              x-amazon-apigateway-integration:
                                {type: http_proxy, httpMethod: GET, uri: 'https://backend.example.com',
                                 payloadFormatVersion: '1.0'}
                          /signed:
                            get: {}
                  Handler:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Signed: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /signed, Method: GET,
                          Auth: {Authorizer: AWS_IAM}}}
                        SignedOutside: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /signed-too, Method: GET,
                          Auth: {Authorizer: AWS_IAM}}}
                        Custom: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /custom, Method: GET,
                          Auth: {Authorizer: Lambda}}}
                        Scoped: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /scoped, Method: GET,
                          Auth: {AuthorizationScopes: [write]}}}
                        Open: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /open, Method: GET,
                          Auth: {Authorizer: NONE}}}
                """.formatted(stackName), "CREATE_COMPLETE");

        String apiId = apiId();
        JsonPath authorizers = get("/v2/apis/" + apiId + "/authorizers");
        String lambda = "items.find { it.authorizerId == '" + routeValue(apiId, "GET /custom", "authorizerId") + "' }.";
        assertEquals("REQUEST", authorizers.getString(lambda + "authorizerType"));
        assertEquals("2.0", authorizers.getString(lambda + "authorizerPayloadFormatVersion"));
        assertEquals(30, authorizers.getInt(lambda + "authorizerResultTtlInSeconds"));
        assertEquals(List.of("$request.header.X-Token"), authorizers.getList(lambda + "identitySource"));
        assertTrue(authorizers.getBoolean(lambda + "enableSimpleResponses"));

        assertEquals("JWT", routeValue(apiId, "GET /documented", "authorizationType"));
        assertEquals(List.of("read"), routeValue(apiId, "GET /documented", "authorizationScopes"));
        assertNotNull(routeValue(apiId, "GET /documented", "authorizerId"));
        assertEquals("JWT", routeValue(apiId, "GET /scoped", "authorizationType"));
        assertEquals(List.of("write"), routeValue(apiId, "GET /scoped", "authorizationScopes"));
        assertEquals("AWS_IAM", routeValue(apiId, "GET /signed", "authorizationType"));
        assertEquals("AWS_IAM", routeValue(apiId, "GET /signed-too", "authorizationType"));
        assertNull(routeValue(apiId, "GET /signed", "authorizerId"));
        assertEquals("CUSTOM", routeValue(apiId, "GET /custom", "authorizationType"));
        assertEquals("NONE", routeValue(apiId, "GET /open", "authorizationType"));

        given().get("/execute-api/" + apiId + "/$default/documented").then().statusCode(401);
        given().get("/execute-api/" + apiId + "/$default/scoped").then().statusCode(401);
        given().get("/execute-api/" + apiId + "/$default/signed").then().statusCode(403);
        given().get("/execute-api/" + apiId + "/$default/signed-too").then().statusCode(403);
    }

    @Test
    void settingsFollowTheTemplate() {
        deploy("CreateStack", settingsTemplate("https://a.test", 900, true), "CREATE_COMPLETE");
        String apiId = apiId();
        assertSettings(apiId, "https://a.test", 900, true);

        deploy("UpdateStack", settingsTemplate("https://b.test", 1200, false), "UPDATE_COMPLETE");
        assertSettings(apiId, "https://b.test", 1200, false);
    }

    private String settingsTemplate(String origin, int number, boolean disabled) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Api:
                    Type: AWS::Serverless::HttpApi
                    Properties:
                      Name: %1$s
                      StageName: live
                      StageVariables: {number: '%3$d'}
                      DefaultRouteSettings: {ThrottlingBurstLimit: %3$d}
                      RouteSettings: {GET /items: {ThrottlingRateLimit: 5}}
                      CorsConfiguration: {AllowOrigins: ['%2$s'], AllowMethods: [GET], MaxAge: %3$d}
                      DisableExecuteApiEndpoint: %4$s
                      Tags: {number: '%3$d'}
                      DefinitionBody:
                        openapi: 3.0.1
                        info: {title: api, version: '1.0'}
                        paths: {/documented: {get: {}}}
                  Handler:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Documented: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /documented, Method: GET,
                          TimeoutInMillis: %3$d, PayloadFormatVersion: 1.0}}
                        Item: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /items, Method: GET,
                          TimeoutInMillis: %3$d, PayloadFormatVersion: 1.0,
                          RouteSettings: {ThrottlingBurstLimit: %3$d}}}
                        Rest: {Type: HttpApi, Properties: {ApiId: !Ref Api}}
                Outputs:
                  Stage: {Value: !Ref Api.Stage}
                """.formatted(stackName, origin, number, disabled);
    }

    private void assertSettings(String apiId, String origin, int number, boolean disabled) {
        JsonPath api = get("/v2/apis/" + apiId);
        assertEquals(List.of(origin), api.getList("corsConfiguration.allowOrigins"));
        assertEquals(number, api.getInt("corsConfiguration.maxAge"));
        assertEquals(disabled, api.getBoolean("disableExecuteApiEndpoint"));
        Map<String, String> tags = Map.of("number", "" + number, "httpapi:createdBy", "SAM");
        assertEquals(tags, StackTags.besideOwn(stackName, "Api", api.getMap("tags")));

        JsonPath stage = get("/v2/apis/" + apiId + "/stages/live");
        assertEquals(Map.of("number", "" + number), stage.getMap("stageVariables"));
        assertEquals(number, stage.getInt("defaultRouteSettings.throttlingBurstLimit"));
        assertEquals(number, stage.getInt("routeSettings.'GET /items'.throttlingBurstLimit"));
        assertEquals(5.0, stage.getDouble("routeSettings.'GET /items'.throttlingRateLimit"));
        assertEquals(tags, StackTags.besideOwn(stackName, "ApiApiDefaultStage", stage.getMap("tags")));

        for (String routeKey : List.of("GET /documented", "GET /items")) {
            JsonPath integration = get("/v2/apis/" + apiId + "/" + routeValue(apiId, routeKey, "target"));
            assertEquals(number, integration.getInt("timeoutInMillis"), routeKey);
            assertEquals("1.0", integration.getString("payloadFormatVersion"), routeKey);
        }
        assertNotNull(routeValue(apiId, "$default", "target"));
    }

    @Test
    void aConditionalFunctionBringsAndTakesItsRoutes() {
        String template = """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Conditions:
                  Extra: !Equals [%2$s, extra]
                Resources:
                  Api:
                    Type: AWS::Serverless::HttpApi
                    Properties:
                      Name: %1$s
                      DefinitionBody:
                        openapi: 3.0.1
                        info: {title: api, version: '1.0'}
                        paths: {/documented: {get: {}}}
                  Handler:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Item: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /items, Method: GET}}
                  Extras:
                    Type: AWS::Serverless::Function
                    Condition: Extra
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Documented: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /documented, Method: GET}}
                        Extra: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /extra, Method: GET,
                          RouteSettings: {ThrottlingBurstLimit: 7}}}
                """;
        deploy("CreateStack", template.formatted(stackName, "none"), "CREATE_COMPLETE");
        String apiId = apiId();
        assertEquals(Set.of("GET /items", "GET /documented"), routeKeys(apiId));
        assertNull(routeValue(apiId, "GET /documented", "target"));

        deploy("UpdateStack", template.formatted(stackName, "extra"), "UPDATE_COMPLETE");
        assertEquals(Set.of("GET /items", "GET /documented", "GET /extra"), routeKeys(apiId));
        assertNotNull(routeValue(apiId, "GET /documented", "target"));
        assertEquals(7, get("/v2/apis/" + apiId + "/stages/$default")
                .getInt("routeSettings.'GET /extra'.throttlingBurstLimit"));

        deploy("UpdateStack", template.formatted(stackName, "none"), "UPDATE_COMPLETE");
        assertEquals(Set.of("GET /items", "GET /documented"), routeKeys(apiId));
    }

    @Test
    void functionsShareAnApiWhenTheirEventsNameNone() {
        deploy("CreateStack", """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Globals:
                  Function: {Runtime: python3.12, Handler: index.handler}
                  HttpApi: {StageVariables: {from: globals}, Auth: {EnableIamAuthorizer: true}}
                Resources:
                  Items:
                    Type: AWS::Serverless::Function
                    Properties:
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        List: {Type: HttpApi, Properties: {Path: /items, Method: GET}}
                        Add: {Type: HttpApi, Properties: {Path: /items, Method: POST, Auth: {Authorizer: AWS_IAM}}}
                  Rest:
                    Type: AWS::Serverless::Function
                    Properties:
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Rest: {Type: HttpApi}
                Outputs:
                  Url: {Value: !Sub 'https://${ServerlessHttpApi}.execute-api.${AWS::Region}.${AWS::URLSuffix}/'}
                """, "CREATE_COMPLETE");

        String apiId = apiId();
        assertEquals(Set.of("GET /items", "POST /items", "$default"), routeKeys(apiId));
        assertEquals("NONE", routeValue(apiId, "GET /items", "authorizationType"));
        assertEquals("AWS_IAM", routeValue(apiId, "POST /items", "authorizationType"));
        assertEquals(Map.of("from", "globals"), get("/v2/apis/" + apiId + "/stages/$default").getMap("stageVariables"));
        given().post("/execute-api/" + apiId + "/$default/items").then().statusCode(403);
    }

    @Test
    void aDomainRoutesToTheApiAndHasItsRecords() {
        String zone = UUID.randomUUID().toString().substring(0, 8) + ".example.com";
        String domain = "api." + zone;
        deploy("CreateStack", """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Zone: {Type: AWS::Route53::HostedZone, Properties: {Name: %3$s}}
                  Certificate:
                    Type: AWS::CertificateManager::Certificate
                    Properties: {DomainName: %2$s, ValidationMethod: DNS}
                  Api:
                    Type: AWS::Serverless::HttpApi
                    Properties:
                      Name: %1$s
                      Auth:
                        DefaultAuthorizer: Jwt
                        Authorizers:
                          Jwt:
                            IdentitySource: $request.header.Authorization
                            JwtConfiguration: {issuer: 'https://issuer.example.com', audience: [client]}
                      Domain:
                        DomainName: %2$s
                        CertificateArn: !Ref Certificate
                        BasePath: [/, orders/v1]
                        Route53: {HostedZoneId: !Ref Zone, IpV6: true}
                  Handler:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e,c): return {}'
                      Events:
                        Item: {Type: HttpApi, Properties: {ApiId: !Ref Api, Path: /items, Method: GET}}
                Outputs:
                  Domain: {Value: !Ref Api.DomainName}
                """.formatted(stackName, domain, zone), "CREATE_COMPLETE");

        String apiId = apiId();
        String regionalName = get("/v2/domainnames/" + domain)
                .getString("domainNameConfigurations[0].apiGatewayDomainName");
        JsonPath mappings = get("/v2/domainnames/" + domain + "/apimappings");
        assertEquals(Set.of("", "orders/v1"), Set.copyOf(mappings.getList("items.apiMappingKey")));
        assertEquals(Set.of(apiId), Set.copyOf(mappings.getList("items.apiId")));
        for (String path : List.of("/items", "/orders/v1/items")) {
            given().header("Host", domain).get(path).then().statusCode(401);
        }

        String zoneId = stack(cloudFormationService, stackName).getResources().get("Zone").getPhysicalId();
        String records = given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20261002/us-east-1/route53/aws4_request")
                .get("/2013-04-01/hostedzone/" + zoneId + "/rrset").then().statusCode(200).extract().asString();
        assertTrue(records.contains("<Type>AAAA</Type>"), records);
        assertEquals(3, records.split("<DNSName>" + regionalName, -1).length, records);
    }

    private static Set<String> routeKeys(String apiId) {
        return Set.copyOf(get("/v2/apis/" + apiId + "/routes?maxResults=500").getList("items.routeKey"));
    }

    private void deploy(String action, String template, String status) {
        given().contentType("application/x-www-form-urlencoded")
                .formParam("Action", action).formParam("StackName", stackName)
                .formParam("Capabilities.member.1", "CAPABILITY_IAM")
                .formParam("Capabilities.member.2", "CAPABILITY_AUTO_EXPAND")
                .formParam("TemplateBody", template)
                .post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stackName, status);
    }

    private String apiId() {
        String apiId = get("/v2/apis?maxResults=500").getString("items.find { it.name == '" + stackName + "' }.apiId");
        assertNotNull(apiId);
        return apiId;
    }

    private static <T> T routeValue(String apiId, String routeKey, String field) {
        return get("/v2/apis/" + apiId + "/routes?maxResults=500")
                .get("items.find { it.routeKey == '" + routeKey + "' }." + field);
    }

    private static JsonPath get(String path) {
        return given().urlEncodingEnabled(false).get(path).then().statusCode(200).extract().jsonPath();
    }
}
