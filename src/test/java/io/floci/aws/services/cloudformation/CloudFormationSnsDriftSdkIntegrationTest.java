package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDrift;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSnsDriftSdkIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-sns-drift");

    @Test
    void declaredDisplayNameReachesNativeTopicAndUpdatesResetAndRollBack() {
        stack.create(template("\"DisplayName\":\"initial <&>\",", ""));
        String topicArn = topicArn();
        assertEquals("initial <&>", displayName(topicArn));
        update(topicArn, "\"DisplayName\":\"changed\",", "", "UPDATE_COMPLETE");
        assertEquals("changed", displayName(topicArn));
        update(topicArn, "\"DisplayName\":\"\",", "", "UPDATE_COMPLETE");
        assertEquals("", displayName(topicArn));
        update(topicArn, "\"DisplayName\":\"before-drop\",", "", "UPDATE_COMPLETE");
        update(topicArn, "", "", "UPDATE_COMPLETE");
        assertEquals("", displayName(topicArn));
        update(topicArn, "\"DisplayName\":\"committed\",", "", "UPDATE_COMPLETE");
        update(topicArn, "\"DisplayName\":\"uncommitted\",", CfnStackWaits.failingResourceAfter("Topic"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("committed", displayName(topicArn));
        CfnStackWaits.deleteStack(stack.name());
        AwsSdkErrors.assertAwsError("NotFound", 404, () -> displayName(topicArn));
    }

    @Test
    void detectResourceReadsANativelyProvisionedLiteralTopicName() {
        String stackId = stack.create(template("", "")).stackId();
        StackResourceDrift drift = cfn().detectStackResourceDrift(request ->
                request.stackName(stackId).logicalResourceId("Topic")).stackResourceDrift();
        assertEquals(stackId, drift.stackId());
        assertEquals("Topic", drift.logicalResourceId());
        assertEquals(topicArn(), drift.physicalResourceId());
        assertEquals("AWS::SNS::Topic", drift.resourceType());
        assertEquals("IN_SYNC", drift.stackResourceDriftStatusAsString());
        assertEquals("{\"TopicName\":\"" + stack.name() + "-topic\"}", drift.expectedProperties());
        assertEquals(drift.expectedProperties(), drift.actualProperties());
        assertTrue(drift.propertyDifferences().isEmpty());
        assertNotNull(drift.timestamp());
    }

    @Test
    void aStackHasNoResourceDriftsBeforeItsFirstDetectionAndThatHasAnIdentifier() {
        stack.create(template("", ""));
        assertTrue(cfn().describeStackResourceDrifts(request -> request.stackName(stack.name()).maxResults(1))
                .stackResourceDrifts().isEmpty());
        String id = cfn().detectStackDrift(request -> request.stackName(stack.name())).stackDriftDetectionId();
        assertDoesNotThrow(() -> UUID.fromString(id));
    }

    @Test
    void unknownDetectionIdentifierHasTheNativeValidationEnvelope() {
        String id = UUID.randomUUID().toString();
        String message = AwsSdkErrors.assertAwsError("ValidationError", 400, () ->
                cfn().describeStackDriftDetectionStatus(request -> request.stackDriftDetectionId(id)))
                .awsErrorDetails().errorMessage();
        assertTrue(message.contains(id), message);
        assertFalse(message.contains("Unsupported"), message);
    }

    private String template(String property, String later) {
        return """
                {"Resources":{"Topic":{"Type":"AWS::SNS::Topic",
                  "Properties":{%s"TopicName":"%s-topic"}}%s}}
                """.formatted(property, stack.name(), later);
    }

    /** Updates the stack, which keeps its topic. */
    private void update(String topicArn, String property, String later, String expectedStatus) {
        stack.update(template(property, later), expectedStatus);
        assertEquals(topicArn, topicArn());
    }

    private String topicArn() {
        return stack.resources(stack.name()).get("Topic");
    }

    private String displayName(String topicArn) {
        return stack.client(SnsClient.builder()).getTopicAttributes(request -> request.topicArn(topicArn))
                .attributes().get("DisplayName");
    }

    private CloudFormationClient cfn() {
        return stack.client(CloudFormationClient.builder());
    }
}
