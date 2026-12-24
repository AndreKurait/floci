package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;

import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Two {@code AWS::SNS::Subscription} resources of a stack with the same topic, protocol and endpoint are one
 * subscription: Subscribe answers the second with the ARN of the first. The stack removes it with the last resource
 * that names it. A resource that gets another logical ID is such a pair while the stack is updated, and so is a
 * resource and an entry of the topic's own {@code Subscription} list.
 */
@QuarkusTest
class CloudFormationSharedSubscriptionIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-shared-subscription");

    private SnsClient sns;

    @BeforeEach
    void connect() {
        sns = stack.client(SnsClient.builder());
    }

    // Catches: a subscription whose resource got another logical ID was unsubscribed by the delete of the old
    // resource, in a stack that reported UPDATE_COMPLETE with the new resource naming it.
    @Test
    void aSubscriptionKeepsItsArnWhenItsResourceGetsAnotherLogicalId() {
        String topic = output(stack.create(template(Map.of("Before", "Q1"), false)), "Topic");
        Map<String, String> before = subscriptions(topic);

        stack.update(template(Map.of("After", "Q1"), false), "UPDATE_COMPLETE");

        assertEquals(1, before.size());
        assertEquals(before, subscriptions(topic));

        stack.update(template(Map.of(), false), "UPDATE_COMPLETE");

        assertEquals(Map.of(), subscriptions(topic));
    }

    // Catches: the rollback of that update deleted the new resource, and with it the subscription of the old one,
    // which the stack still has.
    @Test
    void aFailedUpdateThatGivesTheResourceAnotherLogicalIdKeepsTheSubscription() {
        String topic = output(stack.create(template(Map.of("Before", "Q1"), false)), "Topic");
        Map<String, String> before = subscriptions(topic);

        stack.update(template(Map.of("After", "Q1"), true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(1, before.size());
        assertEquals(before, subscriptions(topic));
    }

    // Catches: a resource that moved to another endpoint removed its old subscription once the update was
    // complete, though a new resource of the stack had taken that endpoint.
    @Test
    void aSubscriptionThatOneResourceLeavesForAnotherStays() {
        Stack created = stack.create(template(Map.of("First", "Q1"), false));
        String topic = output(created, "Topic");
        String subscription = subscriptions(topic).get(output(created, "Q1"));

        stack.update(template(Map.of("First", "Q2", "Second", "Q1"), false), "UPDATE_COMPLETE");

        Map<String, String> after = subscriptions(topic);
        assertEquals(2, after.size());
        assertEquals(subscription, after.get(output(created, "Q1")));
    }

    // Catches: a subscription moved from its own resource into the topic's Subscription list was unsubscribed when
    // the update deleted the resource, after the topic had taken the subscription over: the stack reported
    // UPDATE_COMPLETE with the topic naming a subscription that no longer existed.
    @Test
    void aSubscriptionMovedIntoTheTopicsListKeepsItsArnAndLeavesWithItsEntry() {
        String topic = output(stack.create(template(Map.of("Moved", "Q1"), null, false)), "Topic");
        Map<String, String> before = subscriptions(topic);

        stack.update(template(Map.of(), "Q1", false), "UPDATE_COMPLETE");

        assertEquals(1, before.size());
        assertEquals(before, subscriptions(topic));

        stack.update(template(Map.of(), null, false), "UPDATE_COMPLETE");

        assertEquals(Map.of(), subscriptions(topic));
    }

    // Catches: the rollback of that update left the topic naming a subscription that the restored resource made,
    // so deleting the resource afterwards left it behind.
    @Test
    void aFailedUpdateThatMovesASubscriptionIntoTheTopicsListGivesItBackToItsResource() {
        String topic = output(stack.create(template(Map.of("Moved", "Q1"), null, false)), "Topic");
        Map<String, String> before = subscriptions(topic);

        stack.update(template(Map.of(), "Q1", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, subscriptions(topic));

        stack.update(template(Map.of(), null, false), "UPDATE_COMPLETE");

        assertEquals(Map.of(), subscriptions(topic));
    }

    // Catches: deleting the resource that named a subscription the topic's list names too removed the subscription
    // of the topic's entry.
    @Test
    void aSubscriptionTheTopicsListNamesStaysWhenTheResourceThatNamedItToo() {
        String topic = output(stack.create(template(Map.of("Twin", "Q1"), "Q1", false)), "Topic");
        Map<String, String> before = subscriptions(topic);

        stack.update(template(Map.of(), "Q1", false), "UPDATE_COMPLETE");

        assertEquals(1, before.size());
        assertEquals(before, subscriptions(topic));

        stack.update(template(Map.of(), null, false), "UPDATE_COMPLETE");

        assertEquals(Map.of(), subscriptions(topic));
    }

    /** The ARN of each subscription of the topic, by the endpoint it delivers to. */
    private Map<String, String> subscriptions(String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .collect(Collectors.toMap(Subscription::endpoint, Subscription::subscriptionArn));
    }

    private static String template(Map<String, String> queues, boolean fail) {
        return template(queues, null, fail);
    }

    /**
     * A topic and two queues, with a subscription for each entry of {@code queues}: its logical ID and its queue. The
     * topic's own {@code Subscription} list names {@code listed}, a queue, when it is not null.
     */
    private static String template(Map<String, String> queues, String listed, boolean fail) {
        String topicProperties = listed == null ? "" : """
                , "Properties": {"Subscription": [
                      {"Protocol": "sqs", "Endpoint": {"Fn::GetAtt": ["%s", "Arn"]}}]}""".formatted(listed);
        String subscriptions = new TreeMap<>(queues).entrySet().stream().map(entry -> """
                ,
                    "%s": {"Type": "AWS::SNS::Subscription", "Properties": {
                      "TopicArn": {"Ref": "Topic"}, "Protocol": "sqs", "Endpoint": {"Fn::GetAtt": ["%s", "Arn"]}}}"""
                .formatted(entry.getKey(), entry.getValue())).collect(Collectors.joining());
        return """
                {
                  "Resources": {
                    "Q1": {"Type": "AWS::SQS::Queue"},
                    "Q2": {"Type": "AWS::SQS::Queue"},
                    "Topic": {"Type": "AWS::SNS::Topic"%s}%s%s
                  },
                  "Outputs": {
                    "Topic": {"Value": {"Ref": "Topic"}},
                    "Q1": {"Value": {"Fn::GetAtt": ["Q1", "Arn"]}}
                  }
                }
                """.formatted(topicProperties, subscriptions,
                fail ? CfnStackWaits.failingResourceAfter(queues.isEmpty() ? "Topic"
                        : queues.keySet().iterator().next()) : "");
    }
}
