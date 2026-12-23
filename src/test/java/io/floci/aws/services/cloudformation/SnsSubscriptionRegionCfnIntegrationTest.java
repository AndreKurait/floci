package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.List;

import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.CFN_AUTH;
import static io.floci.aws.services.cloudformation.CloudFormationLambdaMissingS3CodeIntegrationTest.createStack;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack subscribes its queue to a topic of another Region, which {@code Region} names: the topic's messages reach
 * the queue, and deleting the stack removes the subscription there.
 */
@QuarkusTest
class SnsSubscriptionRegionCfnIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void aSubscriptionIsMadeAndRemovedInTheRegionOfItsTopic() {
        String stack = "sns-region-" + Long.toString(System.nanoTime(), 36);
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), ACCOUNT, Region.US_WEST_2);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String topic = sns.createTopic(request -> request.name(stack)).topicArn();

            createStack(stack, """
                    {"Resources": {
                      "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s"}},
                      "Allow": {"Type": "AWS::SQS::QueuePolicy", "Properties": {"Queues": [{"Ref": "Queue"}],
                        "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                          "Principal": {"Service": "sns.amazonaws.com"}, "Action": "sqs:SendMessage",
                          "Resource": {"Fn::GetAtt": ["Queue", "Arn"]},
                          "Condition": {"ArnEquals": {"aws:SourceArn": "%2$s"}}}]}}},
                      "Subscription": {"Type": "AWS::SNS::Subscription", "DependsOn": "Allow", "Properties": {
                        "TopicArn": "%2$s", "Region": "us-west-2", "Protocol": "sqs", "RawMessageDelivery": true,
                        "Endpoint": {"Fn::GetAtt": ["Queue", "Arn"]}}}
                    }}
                    """.formatted(stack, topic));
            CfnStackWaits.awaitStatus(stack, "CREATE_COMPLETE", CFN_AUTH);

            List<Subscription> subscriptions = sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions();
            assertEquals(1, subscriptions.size());
            sns.publish(request -> request.topicArn(topic).message("hello"));
            String queueUrl = sqs.getQueueUrl(request -> request.queueName(stack)).queueUrl();
            assertEquals(List.of("hello"), sqs.receiveMessage(request -> request.queueUrl(queueUrl).waitTimeSeconds(5))
                    .messages().stream().map(Message::body).toList());

            given().contentType("application/x-www-form-urlencoded").header("Authorization", CFN_AUTH)
                    .formParam("Action", "DeleteStack").formParam("StackName", stack)
                    .when().post("/").then().statusCode(200);
            CfnStackWaits.awaitStackDeleted(stack);
            assertEquals(List.of(), sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions());
            sns.deleteTopic(request -> request.topicArn(topic));
        }
    }
}
