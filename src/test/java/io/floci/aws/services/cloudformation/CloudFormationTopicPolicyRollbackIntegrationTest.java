package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.sns.SnsClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a failed update of an {@code AWS::SNS::TopicPolicy} leaves on the topics once the stack rolls back. */
@QuarkusTest
class CloudFormationTopicPolicyRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "TopicA": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-a"}},
              "TopicB": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-b"}},
              "TopicC": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-c"}},
              "Policy": {"Type": "AWS::SNS::TopicPolicy", "Properties": {
                "Topics": [%2$s],
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [{
                  "Sid": "%3$s", "Effect": "Allow", "Principal": {"AWS": "*"},
                  "Action": "sns:Publish", "Resource": "*"}]}
              }}%4$s
            }}""";

    private static final String TOPICS_A_B = "{\"Ref\": \"TopicA\"}, {\"Ref\": \"TopicB\"}";
    private static final String TOPICS_B_C = "{\"Ref\": \"TopicB\"}, {\"Ref\": \"TopicC\"}";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-topic-policy-rollback");

    @Test
    void failedUpdateRestoresThePolicyTheStackHadWrittenToEveryTopic() {
        stack.create(TEMPLATE.formatted(stack.name(), TOPICS_A_B, "Original", ""));
        SnsClient sns = stack.client(SnsClient.builder());
        assertTrue(policyOf(sns, "TopicA").contains("Original"));

        stack.update(TEMPLATE.formatted(stack.name(), TOPICS_A_B, "Attempted",
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update of a topic policy rolled back to UPDATE_ROLLBACK_FAILED, or rolled back
        // while the topics kept the statement the update wrote.
        assertPolicyResourceRestored();
        for (String topic : new String[] {"TopicA", "TopicB"}) {
            String policy = policyOf(sns, topic);
            assertTrue(policy.contains("Original"), topic + ": " + policy);
            assertFalse(policy.contains("Attempted"), topic + ": " + policy);
        }
    }

    @Test
    void failedUpdateThatMovedThePolicyToOtherTopicsPutsEveryTopicBack() {
        stack.create(TEMPLATE.formatted(stack.name(), TOPICS_A_B, "Original", ""));
        SnsClient sns = stack.client(SnsClient.builder());
        assertFalse(policyOf(sns, "TopicC").contains("Original"));

        stack.update(TEMPLATE.formatted(stack.name(), TOPICS_B_C, "Attempted",
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a rollback that only wrote the previous document back to the topics the template listed
        // before, which left the topic the update added with the attempted statement and the topic it
        // dropped with the default policy.
        assertPolicyResourceRestored();
        for (String topic : new String[] {"TopicA", "TopicB"}) {
            String policy = policyOf(sns, topic);
            assertTrue(policy.contains("Original"), topic + ": " + policy);
            assertFalse(policy.contains("Attempted"), topic + ": " + policy);
        }
        String added = policyOf(sns, "TopicC");
        assertFalse(added.contains("Attempted"), added);
        assertFalse(added.contains("Original"), added);
    }

    private String policyOf(SnsClient sns, String logicalId) {
        String topicArn = stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
        return sns.getTopicAttributes(request -> request.topicArn(topicArn)).attributes().get("Policy");
    }

    private void assertPolicyResourceRestored() {
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        StackResourceDetail resource = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Policy")).stackResourceDetail();
        // The status the policy had before the update: the provisioner undid the update itself.
        assertEquals("CREATE_COMPLETE", resource.resourceStatusAsString(), resource.resourceStatusReason());
    }
}
