package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.DescribeExecutionResponse;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.ResourceNotFoundException;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.testing.AwsTestClients.create;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The events of a SAM state machine start its alias with the roles SAM generates, and leave with the template. */
@QuarkusTest
class SamStateMachineIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SOURCE = "sam.state-machine." + UUID.randomUUID();

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "sam-state-machine-" + UUID.randomUUID();

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void theEventsStartTheAliasWhileTheTemplateSaysSo() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             SfnClient sfn = create(SfnClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = create(IamClient.builder(), ACCOUNT, Region.US_EAST_1);
             EventBridgeClient events = create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template(settings()))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            String machine = physicalId("Orders");
            String alias = physicalId("OrdersAliaslive");
            String version = physicalId("OrdersVersion");
            assertEquals(machine + ":live", alias);
            assertEquals(version, sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias))
                    .routingConfiguration().getFirst().stateMachineVersionArn());

            DescribeStateMachineResponse described = sfn.describeStateMachine(
                    request -> request.stateMachineArn(machine));
            String role = physicalId("OrdersRole");
            assertTrue(described.roleArn().endsWith(":role/team/" + role), described.roleArn());
            assertEquals(List.of("OrdersRolePolicy0"),
                    iam.listRolePolicies(request -> request.roleName(role)).policyNames());

            String execution = given().contentType("application/json").body("{\"note\":\"it's here\"}")
                    .post("/execute-api/" + physicalId("ServerlessRestApi") + "/Prod/orders")
                    .then().statusCode(200).extract().jsonPath().getString("executionArn");
            DescribeExecutionResponse started = sfn.describeExecution(request -> request.executionArn(execution));
            assertEquals(alias, started.stateMachineAliasArn());
            assertEquals("{\"note\":\"it's here\"}", started.input());

            events.putEvents(request -> request.entries(
                    entry -> entry.source(SOURCE).detailType("order").detail("{\"id\":7}")));
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertTrue(
                    sfn.listExecutions(request -> request.stateMachineArn(alias)).executions().stream()
                            .map(found -> sfn.describeExecution(
                                    request -> request.executionArn(found.executionArn())).input())
                            .anyMatch("{\"id\":7}"::equals)));

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template(""))
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(machine, physicalId("Orders"));
            assertEquals(List.of(), iam.listRolePolicies(
                    request -> request.roleName(physicalId("OrdersRole"))).policyNames());
            assertThrows(ResourceNotFoundException.class,
                    () -> sfn.describeStateMachineAlias(request -> request.stateMachineAliasArn(alias)));
            assertTrue(sfn.listStateMachineVersions(request -> request.stateMachineArn(machine)).stateMachineVersions()
                    .stream().anyMatch(kept -> version.equals(kept.stateMachineVersionArn())));
            for (String resource : List.of("ServerlessRestApi", "OrdersPlacedRole", "OrdersMatched")) {
                assertFalse(stack(cloudFormationService, stackName).getResources().containsKey(resource), resource);
            }
        }
    }

    private String physicalId(String logicalId) {
        return stack(cloudFormationService, stackName).getResources().get(logicalId).getPhysicalId();
    }

    private static String settings() {
        return """
                      RolePath: /team/
                      Policies: {SQSPollerPolicy: {QueueName: orders}}
                      AutoPublishAlias: live
                      UseAliasAsEventTarget: true
                      Events:
                        Placed:
                          Type: Api
                          Properties: {Path: /orders, Method: post, UnescapeMappingTemplate: true}
                        Matched:
                          Type: EventBridgeRule
                          Properties: {Pattern: {source: [%s]}, InputPath: $.detail}
                """.formatted(SOURCE);
    }

    private static String template(String settings) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Orders:
                    Type: AWS::Serverless::StateMachine
                    Properties:
                      Definition:
                        StartAt: Done
                        States: {Done: {Type: Pass, End: true}}
                """ + settings;
    }
}
