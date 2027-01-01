package io.floci.aws.services.cloudformation;

import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SnsTopicTemplates;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks that rollback restores the settings and subscribers of an {@code AWS::SNS::Topic} or
 * {@code AWS::SNS::Subscription} after a failed CloudFormation update. {@code GetTopicAttributes} and
 * {@code ListSubscriptionsByTopic} read back the topic state. {@code GetSubscriptionAttributes} reads back
 * subscription settings when a later resource fails or SNS rejects one of the requested attributes.
 * For an update paused with {@code DisableRollback}, the tests start rollback with {@code RollbackStack}.
 */
@QuarkusTest
class CloudFormationSnsTopicRollbackIntegrationTest {

    /** A policy SNS refuses, as a subscription can have it from before Floci checked it. */
    private static final String UNCHECKED_POLICY = "{\"size\":[{\"greater-than\":5}]}";

    @Order(1)
    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sns-rollback");

    @Inject
    SnsService snsService;

    /** Runs before the stack is deleted, which a topic with an active archive policy would refuse. */
    @Order(2)
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    // Catches: a topic update that swapped its inline subscriber and changed its message size and display
    // name left the new subscriber and the new settings in place, as nothing recorded them for the rollback.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousSettingsAndSubscribers() {
        SnsClient sns = stack.client(SnsClient.builder());
        String before = "\"MaximumMessageSize\": 1024, \"DisplayName\": \"before\", " + subscriber("+15555550100");
        String topic = output(stack.create(SnsTopicTemplates.topic(before, false)), "Arn");

        String after = "\"MaximumMessageSize\": 2048, \"DisplayName\": \"after\", " + subscriber("+15555550101");
        stack.update(SnsTopicTemplates.topic(after, true), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
        assertEquals("1024", attributes.get("MaximumMessageSize"));
        assertEquals("before", attributes.get("DisplayName"));
        assertEquals(List.of("+15555550100"), endpoints(sns, topic));
    }

    // Catches: a topic update that only added a subscriber kept it after the rollback, as the update took
    // no record to remove it by.
    @Test
    void aSubscriberAddedByAFailedUpdateIsTakenBack() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"MaximumMessageSize\": 1024", false)), "Arn");

        stack.update(SnsTopicTemplates.topic("\"MaximumMessageSize\": 1024, " + subscriber("+15555550100"), true),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(List.of(), endpoints(sns, topic));
        assertEquals("1024", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("MaximumMessageSize"));
    }

    // Catches: a subscription whose filter an update changed, that lost its raw delivery and got a filter scope,
    // kept all of that when a later resource failed, as the previous properties were not written back.
    @Test
    void aLaterFailureGivesTheSubscriptionItsPreviousSettings() {
        SnsClient sns = stack.client(SnsClient.builder());
        Stack created = stack.create(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"blue\"]}, \"RawMessageDelivery\": true", false));
        String subscription = output(created, "SubscriptionArn");

        stack.update(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"red\"]}, \"FilterPolicyScope\": \"MessageBody\"", true),
                "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> attributes = subscriptionAttributes(sns, subscription);
        assertTrue(attributes.get("FilterPolicy").contains("blue"), attributes.get("FilterPolicy"));
        assertEquals("MessageAttributes", attributes.get("FilterPolicyScope"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
    }

    // Catches: a refused redrive policy leaves the new filter or raw delivery setting in place.
    // Rollback must restore both settings and leave the subscription without a redrive policy.
    @Test
    void crossAccountDeadLetterQueueRollsBackSubscriptionAttributes() {
        SnsClient sns = stack.client(SnsClient.builder());
        String subscription = output(stack.create(subscriptionTemplate(
                "\"FilterPolicy\": {\"color\": [\"blue\"]}, \"RawMessageDelivery\": true", false)), "SubscriptionArn");
        String originalFilter = subscriptionAttributes(sns, subscription).getOrDefault("FilterPolicy", "");
        assertTrue(originalFilter.contains("\"blue\""), originalFilter);

        stack.update(subscriptionTemplate("\"FilterPolicy\": {\"color\": [\"red\"]}, \"RedrivePolicy\": "
                + "{\"deadLetterTargetArn\": \"arn:aws:sqs:us-east-1:999988887777:dlq\"}", false),
                "UPDATE_ROLLBACK_COMPLETE");

        String failure = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(failure.contains("dead-letter queue of another account"), failure);

        Map<String, String> attributes = subscriptionAttributes(sns, subscription);
        assertEquals(originalFilter, attributes.get("FilterPolicy"));
        assertEquals("true", attributes.get("RawMessageDelivery"));
        assertEquals("", attributes.getOrDefault("RedrivePolicy", ""));
    }

    // Catches: a stack that names such a policy could not change any other setting of the subscription.
    @Test
    void anUpdateThatKeepsAFilterPolicyFromBeforeTheCheckChangesTheRest() {
        SnsClient sns = stack.client(SnsClient.builder());
        String subscription = createWithUncheckedPolicy();

        stack.update(subscriptionTemplate(
                "\"FilterPolicy\": " + UNCHECKED_POLICY + ", \"RawMessageDelivery\": true", false), "UPDATE_COMPLETE");

        Map<String, String> attributes = subscriptionAttributes(sns, subscription);
        assertEquals("true", attributes.get("RawMessageDelivery"));
        assertEquals(UNCHECKED_POLICY, attributes.get("FilterPolicy"));
    }

    // Catches: an update that repaired such a policy ended in UPDATE_ROLLBACK_FAILED when a later resource failed.
    @Test
    void aLaterFailureGivesBackAFilterPolicyFromBeforeTheCheck() {
        SnsClient sns = stack.client(SnsClient.builder());
        String subscription = createWithUncheckedPolicy();

        stack.update(subscriptionTemplate("\"FilterPolicy\": {\"size\": [{\"numeric\": [\">\", 5]}]}", true),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(UNCHECKED_POLICY, subscriptionAttributes(sns, subscription).get("FilterPolicy"));
    }

    /** A stack whose template and whose subscription have the policy. */
    private String createWithUncheckedPolicy() {
        String subscription = output(stack.create(subscriptionTemplate(
                "\"FilterPolicy\": {\"size\": [5]}", false)), "SubscriptionArn");
        snsService.restoreSubscriptionAttribute(subscription, "FilterPolicy", UNCHECKED_POLICY, "us-east-1");
        stack.update(subscriptionTemplate("\"FilterPolicy\": " + UNCHECKED_POLICY, false), "UPDATE_COMPLETE");
        return subscription;
    }

    // Catches: an update that only changed the display name ended in UPDATE_ROLLBACK_FAILED when a later
    // resource failed, as nothing recorded the name before it.
    @Test
    void aLaterFailureGivesTheTopicItsPreviousDisplayName() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"DisplayName\": \"before\"", false)), "Arn");

        stack.update(SnsTopicTemplates.topic("\"DisplayName\": \"after\"", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("before", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("DisplayName"));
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

    // Catches: a RollbackStack that gives a topic two paused updates changed the settings of the first of them. What
    // the second one replaced is from between the two, so the rollback takes the properties of the stable template.
    @Test
    void rollbackStackGivesATopicTwoPausedUpdatesChangedItsStableSettings() {
        SnsClient sns = stack.client(SnsClient.builder());
        String topic = output(stack.create(SnsTopicTemplates.topic("\"DisplayName\": \"stable\"", false)), "Arn");
        pauseUpdate(SnsTopicTemplates.topic("\"DisplayName\": \"first\"", true));
        pauseUpdate(SnsTopicTemplates.topic("\"DisplayName\": \"second\"", true));

        rollbackStack();

        assertEquals("stable", sns.getTopicAttributes(request -> request.topicArn(topic)).attributes()
                .get("DisplayName"));
    }

    // Catches: RollbackStack left the filter policy that only the paused update had added, and its scope, and
    // reported UPDATE_ROLLBACK_COMPLETE.
    @ParameterizedTest
    @CsvSource({"'', MessageAttributes, MessageBody",
            "', \"FilterPolicyScope\": \"MessageBody\"', MessageBody, MessageAttributes"})
    void rollbackStackTakesBackTheFilterOnlyThePausedUpdateAdded(String declaredScope, String stableScope,
                                                                 String pausedScope) {
        SnsClient sns = stack.client(SnsClient.builder());
        String subscription = output(stack.create(subscriptionTemplate(
                "\"RawMessageDelivery\": true" + declaredScope, false)), "SubscriptionArn");
        pauseUpdate(subscriptionTemplate("\"FilterPolicy\": {\"color\": [\"red\"]}, \"FilterPolicyScope\": \"%s\""
                .formatted(pausedScope), true));

        rollbackStack();

        assertEquals("", subscriptionAttributes(sns, subscription).getOrDefault("FilterPolicy", ""));
        assertEquals("true", subscriptionAttributes(sns, subscription).get("RawMessageDelivery"));
        // SNS reports a scope only beside a filter policy.
        sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                .attributeName("FilterPolicy").attributeValue("{\"color\": [\"blue\"]}"));
        assertEquals(stableScope, subscriptionAttributes(sns, subscription).get("FilterPolicyScope"));
    }

    private void pauseUpdate(String template) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.updateStack(request -> request.stackName(stack.name()).templateBody(template)
                .disableRollback(true));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_FAILED");
    }

    private void rollbackStack() {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        cloudFormation.rollbackStack(request -> request.stackName(stack.name()));
        CfnStackWaits.awaitStatus(cloudFormation, stack.name(), "UPDATE_ROLLBACK_COMPLETE");
    }

    private static Map<String, String> subscriptionAttributes(SnsClient sns, String subscription) {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes();
    }

    private static List<String> endpoints(SnsClient sns, String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .map(Subscription::endpoint).toList();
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

    private static String subscriber(String number) {
        return "\"Subscription\": [{\"Protocol\": \"sms\", \"Endpoint\": \"%s\"}]".formatted(number);
    }

    private static String subscriptionTemplate(String settings, boolean fail) {
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic"},
                    "Subscription": {"Type": "AWS::SNS::Subscription", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs",
                      "Endpoint": {"Fn::GetAtt": ["Q1", "Arn"]},
                      %s}}%s
                  },
                  "Outputs": {"SubscriptionArn": {"Value": {"Ref": "Subscription"}}}
                }
                """.formatted(settings, fail ? CfnStackWaits.failingResourceAfter("Subscription") : "");
    }
}
