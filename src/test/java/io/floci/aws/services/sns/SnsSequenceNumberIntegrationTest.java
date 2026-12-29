package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.PublishBatchResultEntry;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code SequenceNumber} of a FIFO topic's messages: the SNS API reference answers it for "FIFO
 * (first-in-first-out) topics" only, and the developer guide passes it "to the subscribed Amazon SQS queues as part of
 * the message body".
 */
@QuarkusTest
class SnsSequenceNumberIntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
    private final SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1);

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aFifoTopicNumbersItsMessagesInTheirOrderAndPassesTheNumberOn() {
        String topic = topic(".fifo", Map.of("FifoTopic", "true", "ContentBasedDeduplication", "true"));
        String queue = subscribedQueue(topic);

        List<String> numbers = new ArrayList<>();
        numbers.add(sns.publish(request -> request.topicArn(topic).message("one").messageGroupId("g"))
                .sequenceNumber());
        sns.publishBatch(request -> request.topicArn(topic).publishBatchRequestEntries(
                        entry -> entry.id("1").message("two").messageGroupId("g"),
                        entry -> entry.id("2").message("three").messageGroupId("g")))
                .successful().stream().map(PublishBatchResultEntry::sequenceNumber).forEach(numbers::add);

        numbers.forEach(number -> assertTrue(number.matches("\\d{20}"), number));
        assertEquals(numbers, List.copyOf(new TreeSet<>(numbers)));
        assertEquals(numbers, received(queue, "SequenceNumber"));
        given().contentType("application/x-amz-json-1.0").header("X-Amz-Target", "SNS_20100331.Publish")
                .body(Map.of("TopicArn", topic, "Message", "four", "MessageGroupId", "g"))
                .when().post("/").then().statusCode(200).body("SequenceNumber", matchesPattern("\\d{20}"));
        given().contentType("application/x-amz-json-1.0").header("X-Amz-Target", "SNS_20100331.PublishBatch")
                .body(Map.of("TopicArn", topic, "PublishBatchRequestEntries",
                        List.of(Map.of("Id", "1", "Message", "five", "MessageGroupId", "g"))))
                .when().post("/").then().statusCode(200)
                .body("Successful[0].SequenceNumber", matchesPattern("\\d{20}"));
    }

    @Test
    void aStandardTopicsMessagesHaveNone() {
        String topic = topic("", Map.of());
        String queue = subscribedQueue(topic);

        assertNull(sns.publish(request -> request.topicArn(topic).message("one")).sequenceNumber());
        assertNull(sns.publishBatch(request -> request.topicArn(topic).publishBatchRequestEntries(
                entry -> entry.id("1").message("two"))).successful().getFirst().sequenceNumber());

        assertEquals(List.of("absent", "absent"), received(queue, "SequenceNumber"));
        given().contentType("application/x-amz-json-1.0").header("X-Amz-Target", "SNS_20100331.Publish")
                .body(Map.of("TopicArn", topic, "Message", "three"))
                .when().post("/").then().statusCode(200).body("SequenceNumber", nullValue());
    }

    private String topic(String suffix, Map<String, String> attributes) {
        String topic = sns.createTopic(request -> request.name("numbers-" + UUID.randomUUID() + suffix)
                .attributes(attributes)).topicArn();
        cleanup.register(() -> sns.deleteTopic(request -> request.topicArn(topic)));
        return topic;
    }

    private String subscribedQueue(String topic) {
        String url = sqs.createQueue(request -> request.queueName("numbers-" + UUID.randomUUID())).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(request -> request.queueUrl(url)));
        String arn = sqs.getQueueAttributes(request -> request.queueUrl(url)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(arn));
        return url;
    }

    /** The member {@code name} of each notification the queue holds, in the order of the messages. */
    private List<String> received(String queue, String name) {
        return sqs.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(10)).messages().stream()
                .map(message -> JacksonConfig.jsonMapper().readTree(message.body()).path(name).asString("absent"))
                .toList();
    }
}
