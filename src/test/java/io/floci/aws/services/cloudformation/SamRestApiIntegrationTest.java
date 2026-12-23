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
