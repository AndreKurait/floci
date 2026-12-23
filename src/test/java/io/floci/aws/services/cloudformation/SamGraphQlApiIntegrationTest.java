package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsTestClients.create;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An {@code AWS::Serverless::GraphQLApi} deployed as a stack answers queries through its pipeline resolver. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class SamGraphQlApiIntegrationTest {

    private final String stackName = "sam-graphql-api-" + UUID.randomUUID();

    @BeforeAll
    static void requireSidecars() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.graphql-image");
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.js-runtime.image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void queriesRunTheFunctionsOfTheTemplate() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), "000000000000", Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template("one"))
                    .capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_AUTO_EXPAND));
            Stack created = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
            assertAnswer(created, "one");

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template("two"))
                    .capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_AUTO_EXPAND));
            Stack updated = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
            assertEquals(CfnStackWaits.output(created, "ApiId"), CfnStackWaits.output(updated, "ApiId"));
            assertAnswer(updated, "two");
        }
    }

    private static void assertAnswer(Stack stack, String answer) {
        given().header("x-api-key", CfnStackWaits.output(stack, "Key")).contentType("application/json")
                .body(Map.of("query", "{ ping }"))
                .when().post("/v1/apis/" + CfnStackWaits.output(stack, "ApiId") + "/graphql")
                .then().statusCode(200).body("errors", nullValue()).body("data.ping", equalTo(answer));
    }

    private static String template(String answer) {
        return """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Table:
                    Type: AWS::Serverless::SimpleTable
                  Api:
                    Type: AWS::Serverless::GraphQLApi
                    Properties:
                      SchemaInline: "type Query { ping: String }"
                      Auth: {Type: API_KEY}
                      ApiKeys: {Key: {Description: test}}
                      DataSources:
                        DynamoDb:
                          Items: {TableName: !Ref Table, TableArn: !GetAtt Table.Arn}
                      Functions:
                        answer:
                          DataSource: NONE
                          Runtime: {Name: APPSYNC_JS, Version: 1.0.0}
                          InlineCode: |
                            export function request(ctx) { return { payload: "%s" }; }
                            export function response(ctx) { return ctx.result; }
                      Resolvers:
                        Query:
                          ping: {Pipeline: [answer]}
                Outputs:
                  ApiId: {Value: !GetAtt Api.ApiId}
                  Key: {Value: !GetAtt ApiKey.ApiKey}
                """.formatted(answer);
    }
}
