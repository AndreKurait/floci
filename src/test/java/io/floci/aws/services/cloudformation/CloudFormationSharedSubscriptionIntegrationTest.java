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
 * that names it. A resource that gets another logical ID is such a pair while the stack is updated.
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

    /** The ARN of each subscription of the topic, by the endpoint it delivers to. */
    private Map<String, String> subscriptions(String topic) {
        return sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions().stream()
                .collect(Collectors.toMap(Subscription::endpoint, Subscription::subscriptionArn));
    }

    /** A topic and two queues, with a subscription for each entry of {@code queues}: its logical ID and its queue. */
    private static String template(Map<String, String> queues, boolean fail) {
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
                    "Topic": {"Type": "AWS::SNS::Topic"}%s%s
                  },
                  "Outputs": {
                    "Topic": {"Value": {"Ref": "Topic"}},
                    "Q1": {"Value": {"Fn::GetAtt": ["Q1", "Arn"]}}
                  }
                }
                """.formatted(subscriptions,
                fail ? CfnStackWaits.failingResourceAfter(queues.keySet().iterator().next()) : "");
    }
}
