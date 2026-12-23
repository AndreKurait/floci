package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An {@code AWS::Serverless::HttpApi} deployed as a stack, read back and called through API Gateway. */
@QuarkusTest
class SamHttpApiIntegrationTest {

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
