package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.NotFoundException;

import java.util.Map;

import static io.floci.aws.testing.SnsTopicTemplates.topic;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code FifoTopic} and {@code TopicName} of an {@code AWS::SNS::Topic} have to agree. */
@QuarkusTest
class SnsTopicTypeCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("sns-type");

    @ParameterizedTest
    @ValueSource(strings = {
            "\"TopicName\": \"%s\", \"FifoTopic\": true",
            "\"TopicName\": \"%s.fifo\"",
            "\"TopicName\": \"%s.fifo\", \"FifoTopic\": false"})
    void aTopicNameThatDoesNotMatchFifoTopicFailsTheStack(String properties) {
        stack.create(topic(properties.formatted(stack.name()), false), "ROLLBACK_COMPLETE");

        assertEquals("Invalid parameter: Topic Name", CfnStackWaits.failedResourceReason(stack.name()));
    }

    /** The topic that replaces a named one is made first, and needs another name. */
    @Test
    void aNamedTopicTurnsFifoUnderAnotherName() {
        SnsClient sns = stack.client(SnsClient.builder());
        String standard = CfnStackWaits.output(
                stack.create(topic("\"TopicName\": \"" + stack.name() + "\"", false)), "Arn");

        stack.update(topic("\"TopicName\": \"" + stack.name() + "\", \"FifoTopic\": true", false),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("Topic creation failed because the topic already exists",
                CfnStackWaits.failedResourceReason(stack.name()));
        assertNull(sns.getTopicAttributes(r -> r.topicArn(standard)).attributes().get("FifoTopic"));

        String fifo = CfnStackWaits.output(stack.update(
                topic("\"TopicName\": \"" + stack.name() + ".fifo\", \"FifoTopic\": true", false),
                "UPDATE_COMPLETE"), "Arn");

        assertEquals(standard + ".fifo", fifo);
        assertEquals("true", sns.getTopicAttributes(r -> r.topicArn(fifo)).attributes().get("FifoTopic"));
        assertThrows(NotFoundException.class, () -> sns.getTopicAttributes(r -> r.topicArn(standard)));
    }

    @Test
    void anUnnamedFifoTopicIsCreatedAndUpdatedInPlace() {
        String arn = CfnStackWaits.output(stack.create(topic("\"FifoTopic\": true", false)), "Arn");
        assertTrue(arn.endsWith(".fifo"), arn);

        String updated = CfnStackWaits.output(stack.update(
                topic("\"FifoTopic\": true, \"DisplayName\": \"orders\"", false), "UPDATE_COMPLETE"), "Arn");

        assertEquals(arn, updated);
        Map<String, String> attributes = stack.client(SnsClient.builder())
                .getTopicAttributes(r -> r.topicArn(arn)).attributes();
        assertEquals("true", attributes.get("FifoTopic"));
        assertEquals("orders", attributes.get("DisplayName"));
    }
}
