package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.cloudformation.ApiGatewayV2StackTestSupport.stack;
import static io.floci.aws.testing.AwsTestClients.create;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The events of a SAM function reach the services that call the function, and leave them with the event. */
@QuarkusTest
class SamFunctionEventsIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String QUEUE_EVENT = """
                        Queued:
                          Type: SQS
                          Properties: {Queue: !GetAtt Queue.Arn, BatchSize: %d, ScalingConfig: {MaximumConcurrency: 3}}
            """;
    private static final String CALLING_EVENTS = """
                        Nightly: {Type: Schedule, Properties: {Schedule: rate(1 day), Enabled: false}}
                        Planned: {Type: ScheduleV2, Properties: {ScheduleExpression: rate(1 day), State: DISABLED}}
                        Matched: {Type: EventBridgeRule, Properties: {Pattern: {source: [mine]}}}
                        Published: {Type: SNS, Properties: {Topic: !Ref Topic, FilterPolicy: {kind: [a]}}}
                        Uploaded:
                          Type: S3
                          Properties:
                            Bucket: !Ref Bucket
                            Events: s3:ObjectCreated:*
                            Filter: {S3Key: {Rules: [{Name: suffix, Value: .csv}]}}
                        Logged: {Type: CloudWatchLogs, Properties: {LogGroupName: !Ref Group, FilterPattern: ERROR}}
                        Joined: {Type: Cognito, Properties: {UserPool: !Ref Pool, Trigger: PreSignUp}}
                        Sensed: {Type: IoTRule, Properties: {Sql: SELECT * FROM 'a'}}
            """;

    @Inject
    CloudFormationService cloudFormationService;

    private final String stackName = "sam-function-events-" + UUID.randomUUID();

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void theSourcesCallTheFunctionWhileItsTemplateSaysSo() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String created = template(QUEUE_EVENT.formatted(2) + CALLING_EVENTS);
            cfn.createStack(request -> request.stackName(stackName).templateBody(created)
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            assertMapping(2);
            assertCalls(true);

            String updated = template(QUEUE_EVENT.formatted(4));
            cfn.updateStack(request -> request.stackName(stackName).templateBody(updated)
                    .capabilities(Capability.CAPABILITY_AUTO_EXPAND, Capability.CAPABILITY_IAM));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertMapping(4);
            assertCalls(false);
        }
    }

    private void assertMapping(int batchSize) {
        String function = physicalId("Fn");
        try (LambdaClient lambda = create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = create(IamClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            List<EventSourceMappingConfiguration> mappings = lambda.listEventSourceMappings(
                    request -> request.functionName(function)).eventSourceMappings();
            assertEquals(1, mappings.size());
            assertEquals(batchSize, mappings.getFirst().batchSize());
            assertEquals(3, mappings.getFirst().scalingConfig().maximumConcurrency());
            assertTrue(iam.listAttachedRolePolicies(request -> request.roleName(physicalId("FnRole")))
                    .attachedPolicies().stream()
                    .anyMatch(policy -> "AWSLambdaSQSQueueExecutionRole".equals(policy.policyName())));
        }
    }

    private void assertCalls(boolean expected) {
        String function = physicalId("Fn");
        try (LambdaClient lambda = create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            if (expected) {
                String policy = lambda.getPolicy(request -> request.functionName(function)).policy();
                for (String service : List.of("events", "sns", "s3", "logs", "cognito-idp", "iot")) {
                    assertTrue(policy.contains("\"" + service + ".amazonaws.com\""), policy);
                }
            } else {
                assertThrows(ResourceNotFoundException.class,
                        () -> lambda.getPolicy(request -> request.functionName(function)));
            }
        }
        String arn = ":function:" + function;
        try (EventBridgeClient events = create(EventBridgeClient.builder(), ACCOUNT, Region.US_EAST_1);
             SnsClient sns = create(SnsClient.builder(), ACCOUNT, Region.US_EAST_1);
             S3Client s3 = create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
             CloudWatchLogsClient logs = create(CloudWatchLogsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            for (String rule : List.of("FnNightly", "FnMatched")) {
                assertEquals(expected, hasResource(rule), rule);
                if (expected) {
                    String target = events.listTargetsByRule(request -> request.rule(physicalId(rule)))
                            .targets().getFirst().arn();
                    assertTrue(target.endsWith(arn), target);
                }
            }
            assertEquals(expected, sns.listSubscriptionsByTopic(request -> request.topicArn(physicalId("Topic")))
                    .subscriptions().stream().anyMatch(subscription -> subscription.endpoint().endsWith(arn)));
            assertEquals(expected, s3.getBucketNotificationConfiguration(
                            request -> request.bucket(physicalId("Bucket"))).lambdaFunctionConfigurations().stream()
                    .anyMatch(configuration -> configuration.lambdaFunctionArn().endsWith(arn)
                            && ".csv".equals(configuration.filter().key().filterRules().getFirst().value())));
            assertEquals(expected, logs.describeSubscriptionFilters(
                            request -> request.logGroupName(physicalId("Group"))).subscriptionFilters().stream()
                    .anyMatch(filter -> filter.destinationArn().endsWith(arn)));
        }
        String trigger = given().header("X-Amz-Target", "AWSCognitoIdentityProviderService.DescribeUserPool")
                .contentType("application/x-amz-json-1.1").body("{\"UserPoolId\": \"" + physicalId("Pool") + "\"}")
                .post("/").then().statusCode(200).extract().path("UserPool.LambdaConfig.PreSignUp");
        assertEquals(expected, trigger != null && trigger.endsWith(arn), trigger);
        for (String id : List.of("FnPlanned", "FnPlannedRole", "FnSensed")) {
            assertEquals(expected, hasResource(id), id);
        }
        assertFalse(hasResource("FnQueuedPermission"));
    }

    private boolean hasResource(String logicalId) {
        return stack(cloudFormationService, stackName).getResources().containsKey(logicalId);
    }

    private String physicalId(String logicalId) {
        return stack(cloudFormationService, stackName).getResources().get(logicalId).getPhysicalId();
    }

    private static String template(String events) {
        return """
                AWSTemplateFormatVersion: '2010-09-09'
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Queue: {Type: AWS::SQS::Queue}
                  Topic: {Type: AWS::SNS::Topic}
                  Bucket: {Type: AWS::S3::Bucket}
                  Group: {Type: AWS::Logs::LogGroup}
                  Pool: {Type: AWS::Cognito::UserPool}
                  Fn:
                    Type: AWS::Serverless::Function
                    Properties:
                      Runtime: python3.12
                      Handler: index.handler
                      InlineCode: 'def handler(e, c): return {}'
                      Events:
                """ + events;
    }
}
