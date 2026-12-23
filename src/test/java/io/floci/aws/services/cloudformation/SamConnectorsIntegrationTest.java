package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.PolicyEvaluationDecisionType;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.UUID;

import static io.floci.aws.testing.AwsTestClients.create;
import static io.floci.aws.testing.CfnRequests.describe;
import static io.floci.aws.testing.CfnRequests.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a SAM connector allows its source holds in IAM and on the queue, and goes with the connector. */
@QuarkusTest
class SamConnectorsIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final String stackName = "sam-connectors-" + UUID.randomUUID();

    @AfterEach
    void deleteStack() {
        CfnStackWaits.deleteStack(stackName);
    }

    @Test
    void aConnectorAllowsWhatItsPermissionsSayUntilItIsRemoved() {
        try (CloudFormationClient cfn = create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = create(IamClient.builder(), ACCOUNT, Region.US_EAST_1);
             SqsClient sqs = create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(request -> request.stackName(stackName).templateBody(template("Read, Write", """
                      TopicToQueue:
                        Type: AWS::Serverless::Connector
                        Properties: {Source: {Id: News}, Destination: {Id: Inbox}, Permissions: [Write]}
                    """)).capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
            assertEquals(PolicyEvaluationDecisionType.ALLOWED, decision(iam, "dynamodb:GetItem"));
            assertEquals(PolicyEvaluationDecisionType.ALLOWED, decision(iam, "dynamodb:PutItem"));
            assertTrue(queuePolicy(sqs).contains(output(describe(stackName, null), "Topic")), queuePolicy(sqs));

            cfn.updateStack(request -> request.stackName(stackName).templateBody(template("Read", ""))
                    .capabilities(Capability.CAPABILITY_IAM, Capability.CAPABILITY_AUTO_EXPAND));
            CfnStackWaits.awaitStatus(stackName, "UPDATE_COMPLETE");
            assertEquals(PolicyEvaluationDecisionType.ALLOWED, decision(iam, "dynamodb:GetItem"));
            assertEquals(PolicyEvaluationDecisionType.IMPLICIT_DENY, decision(iam, "dynamodb:PutItem"));
            assertNull(queuePolicy(sqs));
        }
    }

    private PolicyEvaluationDecisionType decision(IamClient iam, String action) {
        XmlPath stack = describe(stackName, null);
        return iam.simulatePrincipalPolicy(request -> request.policySourceArn(output(stack, "Role"))
                        .actionNames(action).resourceArns(output(stack, "Table")))
                .evaluationResults().getFirst().evalDecision();
    }

    private String queuePolicy(SqsClient sqs) {
        return sqs.getQueueAttributes(request -> request.queueUrl(output(describe(stackName, null), "Queue"))
                .attributeNames(QueueAttributeName.POLICY)).attributes().get(QueueAttributeName.POLICY);
    }

    private static String template(String permissions, String connector) {
        return """
                Transform: AWS::Serverless-2016-10-31
                Resources:
                  Orders: {Type: AWS::Serverless::SimpleTable}
                  News: {Type: AWS::SNS::Topic}
                  Inbox: {Type: AWS::SQS::Queue}
                  Fn:
                    Type: AWS::Serverless::Function
                    Connectors:
                      Table: {Properties: {Destination: {Id: Orders}, Permissions: [%s]}}
                    Properties:
                      Runtime: nodejs22.x
                      Handler: index.handler
                      InlineCode: "exports.handler = async () => 1;"
                %sOutputs:
                  Role: {Value: !GetAtt FnRole.Arn}
                  Table: {Value: !GetAtt Orders.Arn}
                  Topic: {Value: !Ref News}
                  Queue: {Value: !Ref Inbox}
                """.formatted(permissions, connector);
    }
}
