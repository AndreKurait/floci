package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a failed update of an {@code AWS::SNS::Topic} or an {@code AWS::SNS::Subscription} leaves behind, read
 * back through the AWS SDK's GetTopicAttributes, ListSubscriptionsByTopic and GetSubscriptionAttributes:
 * a later resource fails the update after the topic took its new settings and subscribers, or the
 * subscription its new filter, and the rollback gives back the ones they had.
 */
@QuarkusTest
class CloudFormationSnsTopicRollbackIntegrationTest {

    @Order(1)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sns-rollback");

    /** Runs before the stack is deleted, which a topic with an active archive policy would refuse. */
    @Order(2)
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    // Catches: a topic update that swapped its inline subscriber and changed its message size and display
    // name left the new subscriber and the new settings in place, as nothing recorded them for the rollback.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousSettingsAndSubscribers() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(topicTemplate("1024", "before", "Q1", false));
        String topic = output(created, "TopicArn");
        String firstQueue = output(created, "Q1Arn");

        stack.update(topicTemplate("2048", "after", "Q2", true), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
        assertEquals("1024", attributes.get("MaximumMessageSize"));
        assertEquals("before", attributes.get("DisplayName"));
        assertEquals(List.of(firstQueue), endpoints(sns, topic));
    }

    // Catches: a topic update that only added a subscriber kept it after the rollback, as the update took
    // no record to remove it by.
    @Test
    void aSubscriberAddedByAFailedUpdateIsTakenBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriberTemplate(false, false));
        String topic = output(created, "TopicArn");

        stack.update(subscriberTemplate(true, true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), endpoints(sns, topic));
        assertEquals("1024", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("MaximumMessageSize"));
    }

    // Catches: a subscription whose filter and raw delivery were changed by an update that a later resource
    // failed kept the new ones, as the rollback did not write the previous properties back.
    @Test
    void aLaterFailureGivesTheSubscriptionItsPreviousFilterAndRawDelivery() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriptionTemplate("blue", true, false));
        String subscription = output(created, "SubscriptionArn");
        assertTrue(filterPolicy(sns, subscription).contains("blue"));

        stack.update(subscriptionTemplate("red", false, true), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription))
                .attributes();
        assertTrue(attributes.get("FilterPolicy").contains("blue"), attributes.get("FilterPolicy"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
    }

    // Catches: an ArchivePolicy the stack sets that GetTopicAttributes does not show, and a failed update that
    // leaves the policy it set in place of the one the topic had.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousArchivePolicy() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(archiveTemplate("7", false));
        String topic = output(created, "TopicArn");
        cleanup.register(() -> sns.setTopicAttributes(request -> request.topicArn(topic)
                .attributeName("ArchivePolicy").attributeValue("{}")));
        assertEquals("{\"MessageRetentionPeriod\":\"7\"}", archivePolicy(sns, topic));

        stack.update(archiveTemplate("30", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("{\"MessageRetentionPeriod\":\"7\"}", archivePolicy(sns, topic));
    }

    private static List<String> endpoints(SnsClient sns, String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .map(Subscription::endpoint).toList();
    }

    private static String filterPolicy(SnsClient sns, String subscription) {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes()
                .get("FilterPolicy");
    }

    private static String archivePolicy(SnsClient sns, String topic) {
        return sns.getTopicAttributes(request -> request.topicArn(topic)).attributes().get("ArchivePolicy");
    }

    private static String archiveTemplate(String days, boolean fail) {
        return """
                {
                  "Resources": {
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {
                      "FifoTopic": true, "ArchivePolicy": {"MessageRetentionPeriod": "%s"}}}%s
                  },
                  "Outputs": {"TopicArn": {"Value": {"Ref": "Topic"}}}
                }
                """.formatted(days, fail ? CfnStackWaits.failingResourceAfter("Topic") : "");
    }

    private static String topicTemplate(String size, String displayName, String queue, boolean fail) {
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Q2": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {
                      "MaximumMessageSize": %s, "DisplayName": "%s",
                      "Subscription": [{"Protocol": "sqs", "Endpoint": {"Fn::GetAtt": ["%s", "Arn"]}}]}}%s
                  },
                  "Outputs": {
                    "TopicArn": {"Value": {"Ref": "Topic"}},
                    "Q1Arn": {"Value": {"Fn::GetAtt": ["Q1", "Arn"]}}
                  }
                }
                """.formatted(size, displayName, queue, fail ? CfnStackWaits.failingResourceAfter("Topic") : "");
    }

    private static String subscriberTemplate(boolean subscribed, boolean fail) {
        String subscription = subscribed
                ? ", \"Subscription\": [{\"Protocol\": \"sqs\", \"Endpoint\": {\"Fn::GetAtt\": [\"Q1\", \"Arn\"]}}]"
                : "";
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic", "Properties": {"MaximumMessageSize": 1024%s}}%s
                  },
                  "Outputs": {"TopicArn": {"Value": {"Ref": "Topic"}}}
                }
                """.formatted(subscription, fail ? CfnStackWaits.failingResourceAfter("Topic") : "");
    }

    private static String subscriptionTemplate(String color, boolean rawDelivery, boolean fail) {
        String raw = rawDelivery ? ", \"RawMessageDelivery\": true" : "";
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic"},
                    "Subscription": {"Type": "AWS::SNS::Subscription", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs",
                      "Endpoint": {"Fn::GetAtt": ["Q1", "Arn"]},
                      "FilterPolicy": {"color": ["%s"]}%s}}%s
                  },
                  "Outputs": {"SubscriptionArn": {"Value": {"Ref": "Subscription"}}}
                }
                """.formatted(color, raw, fail ? CfnStackWaits.failingResourceAfter("Subscription") : "");
    }
}
