package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The {@code ReplayPolicy} of an {@code AWS::SNS::Subscription}: the stack that sets or changes it replays the
 * archive of the topic, and one that leaves it alone doesn't.
 */
@QuarkusTest
class CloudFormationSnsReplayIntegrationTest {

    private static final String FROM_2025 = """
            , "ReplayPolicy": {"PointType": "Timestamp", "StartingPoint": "2025-01-01T00:00:00.000Z"}""";
    private static final String FROM_2026 = FROM_2025.replace("2025", "2026");
    private static final String STORED_2025 =
            "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"2025-01-01T00:00:00.000Z\"}";
    private static final String RAW = ", \"RawMessageDelivery\": true";

    @Order(1)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sns-replay");

    /** Runs before the stack is deleted, which a topic with an active archive policy would refuse. */
    @Order(2)
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aStackReplaysTheArchiveWhenItSetsOrChangesTheReplayPolicy() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(template(null, false));
        String topic = output(created, "TopicArn");
        String queue = output(created, "QueueUrl");
        cleanup.register(() -> sns.setTopicAttributes(request -> request.topicArn(topic)
                .attributeName("ArchivePolicy").attributeValue("{}")));
        sns.publish(request -> request.topicArn(topic).message("archived").messageGroupId("g")
                .messageDeduplicationId(UUID.randomUUID().toString()));

        String subscription = output(stack.update(template(RAW + FROM_2025, false), "UPDATE_COMPLETE"),
                "SubscriptionArn");
        assertEquals(STORED_2025, attributes(sns, subscription).get("ReplayPolicy"));
        assertEquals("Completed", attributes(sns, subscription).get("ReplayStatus"));
        assertEquals(List.of("archived"), bodies(queue));

        stack.update(template(RAW + FROM_2025 + ", \"FilterPolicyScope\": \"MessageBody\"", false), "UPDATE_COMPLETE");
        assertEquals(List.of(), bodies(queue), "an update of something else replays nothing");

        stack.update(template(RAW + FROM_2026, false), "UPDATE_COMPLETE");
        assertEquals(List.of("archived"), bodies(queue));

        stack.update(template(RAW, false), "UPDATE_COMPLETE");
        assertNull(attributes(sns, subscription).get("ReplayPolicy"));
        assertNull(attributes(sns, subscription).get("ReplayStatus"));
        assertEquals(List.of(), bodies(queue));
    }

    @Test
    void aFailedUpdateGivesTheSubscriptionItsReplayPolicyBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(template(RAW + FROM_2025, false));
        String topic = output(created, "TopicArn");
        String subscription = output(created, "SubscriptionArn");
        cleanup.register(() -> sns.setTopicAttributes(request -> request.topicArn(topic)
                .attributeName("ArchivePolicy").attributeValue("{}")));

        stack.update(template(RAW + FROM_2026, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(STORED_2025, attributes(sns, subscription).get("ReplayPolicy"));

        stack.update(template(RAW, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(STORED_2025, attributes(sns, subscription).get("ReplayPolicy"));
    }

    @Test
    void aStackWhoseTopicStillArchivesIsNotDeleted() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(template(null, false)), "TopicArn");
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());

        cloudFormation.deleteStack(request -> request.stackName(stack.name()));

        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "DELETE_FAILED");
        assertEquals("true", attributesOfTopic(sns, topic).get("FifoTopic"));
        sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("ArchivePolicy").attributeValue("{}"));
    }

    private List<String> bodies(String queue) {
        SqsClient sqs = stack.client(SqsClient.builder());
        List<String> bodies = new ArrayList<>();
        for (Message message : sqs.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(10))
                .messages()) {
            bodies.add(message.body());
            sqs.deleteMessage(request -> request.queueUrl(queue).receiptHandle(message.receiptHandle()));
        }
        return bodies;
    }

    private static Map<String, String> attributes(SnsClient sns, String subscription) {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes();
    }

    private static Map<String, String> attributesOfTopic(SnsClient sns, String topic) {
        return sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
    }

    /** A stack with a subscription that has {@code settings}, or with none when null. */
    private static String template(String settings, boolean fail) {
        String subscription = settings == null ? "" : """
                ,
                    "Subscription": {"Type": "AWS::SNS::Subscription", "DependsOn": "QueuePolicy", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs",
                      "Endpoint": {"Fn::GetAtt": ["Queue", "Arn"]}%s}}""".formatted(settings);
        return """
                {
                  "Resources": {
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {
                      "FifoTopic": true, "ArchivePolicy": {"MessageRetentionPeriod": "7"}}},
                    "Queue": {"Type": "AWS::SQS::Queue"},
                    "QueuePolicy": {"Type": "AWS::SQS::QueuePolicy", "Properties": {
                      "Queues": [{"Ref": "Queue"}], "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                        {"Effect": "Allow", "Principal": {"Service": "sns.amazonaws.com"},
                         "Action": "sqs:SendMessage", "Resource": {"Fn::GetAtt": ["Queue", "Arn"]}}]}}}%s%s
                  },
                  "Outputs": {
                    "TopicArn": {"Value": {"Ref": "Topic"}},
                    "QueueUrl": {"Value": {"Ref": "Queue"}}%s
                  }
                }
                """.formatted(subscription, fail ? CfnStackWaits.failingResourceAfter("Subscription") : "",
                settings == null ? "" : ", \"SubscriptionArn\": {\"Value\": {\"Ref\": \"Subscription\"}}");
    }
}
