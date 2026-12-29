package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.awscore.client.builder.AwsSyncClientBuilder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.MessageAttributeValue;
import software.amazon.awssdk.services.sns.model.SnsException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.utils.SdkAutoCloseable;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The archive of a FIFO topic and its replay to a subscription, through the AWS SDK, by the developer guide's
 * <a href="https://docs.aws.amazon.com/sns/latest/dg/fifo-message-archiving-replay.html">message archiving and
 * replay</a>.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SnsMessageArchiveIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "867788889999";
    private static final String WEEK = "{\"MessageRetentionPeriod\":\"7\"}";
    private static final String LONG_AGO = "2026-01-01T00:00:00.000Z";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    private SnsClient sns;
    private SqsClient sqs;

    @BeforeEach
    void setUp() {
        sns = client(SnsClient.builder(), "test");
        sqs = client(SqsClient.builder(), "test");
    }

    @Test
    void aNewSubscriptionGetsTheArchivedMessagesAndThenTheNewOnes() {
        String topic = topic(Map.of("ArchivePolicy", WEEK));
        List<JsonNode> original = new ArrayList<>();
        Queue live = subscribed(topic, Map.of());
        publish(topic, "first");
        publish(topic, "second");
        sns.publishBatch(request -> request.topicArn(topic).publishBatchRequestEntries(
                entry -> entry.id("1").message("third").messageGroupId("g").messageDeduplicationId(uuid()),
                entry -> entry.id("2").message("fourth").messageGroupId("g").messageDeduplicationId(uuid())));
        original.addAll(notifications(live.url()));
        assertEquals(List.of("first", "second", "third", "fourth"), texts(original));
        original.forEach(notification -> assertFalse(notification.has("Replayed")));

        Queue late = subscribed(topic, replayFrom(topicAttributes(topic).get("BeginningArchiveTime")));
        assertEquals("Completed", subscriptionAttributes(late.subscription()).get("ReplayStatus"));
        publish(topic, "fifth");

        List<JsonNode> replayed = notifications(late.url());
        assertEquals(List.of("first", "second", "third", "fourth", "fifth"), texts(replayed));
        for (int i = 0; i < original.size(); i++) {
            assertTrue(replayed.get(i).path("Replayed").asBoolean());
            for (String kept : List.of("MessageId", "SequenceNumber", "Timestamp", "TopicArn")) {
                assertTrue(original.get(i).has(kept), kept);
                assertEquals(original.get(i).path(kept), replayed.get(i).path(kept), kept);
            }
        }
        assertFalse(replayed.getLast().has("Replayed"));
        assertEquals(List.of("fifth"), texts(notifications(live.url())), "a replay is for its subscription alone");
    }

    @Test
    void aReplayWithAnEndPausesTheSubscriptionUntilItsPolicyChanges() {
        String topic = topic(Map.of("ArchivePolicy", WEEK));
        Queue queue = subscribed(topic, Map.of("FilterPolicy", "{\"kind\":[\"wanted\"]}"));
        publish(topic, "one", "wanted");
        publish(topic, "ignored", "other");
        Instant end = Instant.parse(notifications(queue.url()).getFirst().path("Timestamp").asString()).plusMillis(1);
        await().until(() -> Instant.now().isAfter(end.plusMillis(1)));

        setReplay(queue.subscription(), policy(LONG_AGO, end.toString()));
        assertEquals("Completed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of("one"), texts(notifications(queue.url())), "the filter policy applies to a replay");
        publish(topic, "two", "wanted");
        assertEquals(List.of(), notifications(queue.url()), "a subscription is paused after the end of its replay");

        setReplay(queue.subscription(), policy(end.toString(), null));
        publish(topic, "three", "wanted");
        assertEquals(List.of("two", "three"), texts(notifications(queue.url())));

        setReplay(queue.subscription(), policy(LONG_AGO, LONG_AGO));
        publish(topic, "four", "wanted");
        setReplay(queue.subscription(), "{}");
        Map<String, String> attributes = subscriptionAttributes(queue.subscription());
        assertNull(attributes.get("ReplayPolicy"));
        assertNull(attributes.get("ReplayStatus"));
        publish(topic, "five", "wanted");
        assertEquals(List.of("five"), texts(notifications(queue.url())), "without a policy nothing is replayed");
    }

    @Test
    void anActiveArchiveKeepsItsTopicAndADeactivatedOneIsEmptied() {
        String topic = topic(Map.of());
        assertNull(topicAttributes(topic).get("BeginningArchiveTime"));
        publish(topic, "before");
        setTopic(topic, "ArchivePolicy", WEEK);
        publish(topic, "archived");
        Instant since = Instant.parse(topicAttributes(topic).get("BeginningArchiveTime"));
        assertFalse(since.isAfter(Instant.now()));

        assertRefused("InvalidState", () -> sns.deleteTopic(request -> request.topicArn(topic)));
        assertEquals(List.of("archived"),
                texts(notifications(subscribed(topic, replayFrom(LONG_AGO)).url())));

        setTopic(topic, "ArchivePolicy", "{}");
        assertNull(topicAttributes(topic).get("ArchivePolicy"));
        assertNull(topicAttributes(topic).get("BeginningArchiveTime"));
        setTopic(topic, "ArchivePolicy", WEEK);
        assertEquals(List.of(), notifications(subscribed(topic, replayFrom(LONG_AGO)).url()));

        setTopic(topic, "ArchivePolicy", "{}");
        sns.deleteTopic(request -> request.topicArn(topic));
        assertRefused("NotFound", () -> topicAttributes(topic));
    }

    @Test
    void whatIsNoArchiveOrReplayIsRefused() {
        String standard = sns.createTopic(request -> request.name("archive-" + uuid())).topicArn();
        cleanup.register(() -> sns.deleteTopic(request -> request.topicArn(standard)));
        assertRefused("InvalidParameter", () -> setTopic(standard, "ArchivePolicy", WEEK));
        assertRefused("InvalidParameter", () -> subscribed(standard, replayFrom(LONG_AGO)));
        assertRefused("InvalidParameter", () -> sns.createTopic(request -> request.name("archive-" + uuid())
                .attributes(Map.of("ArchivePolicy", WEEK))));

        String topic = topic(Map.of("ArchivePolicy", WEEK));
        assertRefused("InvalidParameter",
                () -> setTopic(topic, "ArchivePolicy", "{\"MessageRetentionPeriod\":\"366\"}"));
        assertEquals(WEEK, topicAttributes(topic).get("ArchivePolicy"));
        Queue queue = subscribed(topic, Map.of());
        assertRefused("InvalidParameter", () -> setReplay(queue.subscription(), "{\"PointType\":\"Timestamp\"}"));
        assertRefused("InvalidParameter", () -> sns.setSubscriptionAttributes(request -> request
                .subscriptionArn(queue.subscription()).attributeName("ReplayStatus").attributeValue("Completed")));
        assertNull(subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
    }

    @Test
    void aNewSubscriptionReplaysOnlyATopicThatHasAnArchive() {
        String topic = topic(Map.of("ArchivePolicy", "{}"));
        assertNull(topicAttributes(topic).get("ArchivePolicy"));
        assertRefused("InvalidParameter", () -> subscribed(topic, replayFrom(LONG_AGO)));
        assertEquals(List.of(), sns.listSubscriptionsByTopic(request -> request.topicArn(topic)).subscriptions());

        Queue queue = subscribed(topic, Map.of());
        setReplay(queue.subscription(), policy(LONG_AGO, null));
        assertEquals("Completed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of(), notifications(queue.url()));
    }

    @Test
    void aSubscriptionGetsItsReplayOnceItIsConfirmed() {
        String topic = topic(Map.of("ArchivePolicy", WEEK));
        publish(topic, "archived");
        SqsClient recipient = client(SqsClient.builder(), OTHER_ACCOUNT);
        Queue queue = queue(recipient, topic);
        Map<String, String> attributes = new HashMap<>(replayFrom(LONG_AGO));
        String subscription = subscribe(topic, queue.arn(), attributes);
        assertEquals("Pending", subscriptionAttributes(subscription).get("ReplayStatus"));

        List<JsonNode> sent = notifications(recipient, queue.url());
        assertEquals(List.of("SubscriptionConfirmation"), sent.stream().map(node -> node.path("Type").asString())
                .toList());
        String token = sent.getFirst().path("Token").asString();
        sns.confirmSubscription(request -> request.topicArn(topic).token(token));

        assertEquals(List.of("archived"), texts(notifications(recipient, queue.url())));
        assertEquals("Completed", subscriptionAttributes(subscription).get("ReplayStatus"));

        assertEquals(subscription, sns.confirmSubscription(request -> request.topicArn(topic).token(token))
                .subscriptionArn());
        assertEquals(List.of(), texts(notifications(recipient, queue.url())), "replayed once more");
    }

    @Test
    void aReplayNeedsTheKeyTheMessagesWereEncryptedWith() {
        KmsClient kms = client(KmsClient.builder(), "test");
        String key = kms.createKey(request -> request.description("archive")).keyMetadata().arn();
        String topic = topic(Map.of("ArchivePolicy", WEEK, "KmsMasterKeyId", key));
        publish(topic, "encrypted");
        setTopic(topic, "KmsMasterKeyId", "");

        Queue queue = subscribed(topic, replayFrom(LONG_AGO));
        assertEquals("Failed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of(), notifications(queue.url()));

        kms.putKeyPolicy(request -> request.keyId(key).policy("""
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"},
                {"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},"Resource":"*",
                "Action":["kms:GenerateDataKey*","kms:Decrypt"]}]}""".formatted(ACCOUNT)));
        setReplay(queue.subscription(), policy(LONG_AGO, null));
        assertEquals("Completed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of("encrypted"), texts(notifications(queue.url())));

        kms.disableKey(request -> request.keyId(key));
        setReplay(queue.subscription(), policy(LONG_AGO, null));
        assertEquals("Failed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of(), notifications(queue.url()));
    }

    @Test
    void aReplayUnderTheAwsManagedKeyNeedsNoGrant() {
        String topic = topic(Map.of("ArchivePolicy", WEEK, "KmsMasterKeyId", "alias/aws/sns"));
        publish(topic, "encrypted");

        Queue queue = subscribed(topic, replayFrom(LONG_AGO));

        assertEquals("Completed", subscriptionAttributes(queue.subscription()).get("ReplayStatus"));
        assertEquals(List.of("encrypted"), texts(notifications(queue.url())));
    }

    private record Queue(String url, String arn, String subscription) { }

    /** A FIFO topic; its archive is deactivated before it is deleted. */
    private String topic(Map<String, String> attributes) {
        Map<String, String> all = new HashMap<>(attributes);
        all.put("FifoTopic", "true");
        String topic = sns.createTopic(request -> request.name("archive-" + uuid() + ".fifo").attributes(all))
                .topicArn();
        cleanup.register(() -> sns.deleteTopic(request -> request.topicArn(topic)));
        cleanup.register(() -> setTopic(topic, "ArchivePolicy", "{}"));
        return topic;
    }

    private Queue subscribed(String topic, Map<String, String> attributes) {
        Queue queue = queue(sqs, topic);
        return new Queue(queue.url(), queue.arn(), subscribe(topic, queue.arn(), attributes));
    }

    private String subscribe(String topic, String queueArn, Map<String, String> attributes) {
        return sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(queueArn)
                .attributes(attributes).returnSubscriptionArn(true)).subscriptionArn();
    }

    /** A standard queue the topic may send to, so that it takes the same message again. */
    private Queue queue(SqsClient sqs, String topic) {
        String url = sqs.createQueue(request -> request.queueName("archive-" + uuid())).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(request -> request.queueUrl(url)));
        String arn = sqs.getQueueAttributes(request -> request.queueUrl(url)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
        sqs.setQueueAttributes(request -> request.queueUrl(url).attributes(Map.of(QueueAttributeName.POLICY, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
                "Action":"sqs:SendMessage","Resource":"%s","Condition":{"ArnLike":{"aws:SourceArn":"%s"}}}]}"""
                .formatted(arn, topic))));
        return new Queue(url, arn, null);
    }

    private void publish(String topic, String text) {
        publish(topic, text, "wanted");
    }

    private void publish(String topic, String text, String kind) {
        sns.publish(request -> request.topicArn(topic).message(text).messageGroupId("g")
                .messageDeduplicationId(uuid()).messageAttributes(Map.of("kind",
                        MessageAttributeValue.builder().dataType("String").stringValue(kind).build())));
    }

    private static Map<String, String> replayFrom(String start) {
        return Map.of("ReplayPolicy", policy(start, null));
    }

    private static String policy(String start, String end) {
        return "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"" + start + "\""
                + (end == null ? "" : ",\"EndingPoint\":\"" + end + "\"") + "}";
    }

    private void setReplay(String subscription, String policy) {
        sns.setSubscriptionAttributes(request -> request.subscriptionArn(subscription)
                .attributeName("ReplayPolicy").attributeValue(policy));
    }

    private void setTopic(String topic, String name, String value) {
        sns.setTopicAttributes(request -> request.topicArn(topic).attributeName(name).attributeValue(value));
    }

    private Map<String, String> topicAttributes(String topic) {
        return sns.getTopicAttributes(request -> request.topicArn(topic)).attributes();
    }

    private Map<String, String> subscriptionAttributes(String subscription) {
        return sns.getSubscriptionAttributes(request -> request.subscriptionArn(subscription)).attributes();
    }

    private List<JsonNode> notifications(String queue) {
        return notifications(sqs, queue);
    }

    /** What the queue holds, in the order it came, taken out of it. SNS delivers to a queue within the publish. */
    private static List<JsonNode> notifications(SqsClient sqs, String queue) {
        List<JsonNode> all = new ArrayList<>();
        List<Message> batch;
        do {
            batch = sqs.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(10)).messages();
            for (Message message : batch) {
                all.add(JacksonConfig.jsonMapper().readTree(message.body()));
                sqs.deleteMessage(request -> request.queueUrl(queue).receiptHandle(message.receiptHandle()));
            }
        } while (!batch.isEmpty());
        return all;
    }

    private static List<String> texts(List<JsonNode> notifications) {
        return notifications.stream().map(node -> node.path("Message").asString()).toList();
    }

    private static void assertRefused(String code, Runnable call) {
        assertEquals(code, assertThrows(SnsException.class, call::run).awsErrorDetails().errorCode());
    }

    private <B extends AwsClientBuilder<B, C> & AwsSyncClientBuilder<B, C>, C extends SdkAutoCloseable> C client(
            B builder, String accessKey) {
        C client = AwsTestClients.create(builder, accessKey, Region.US_EAST_1, endpoint);
        cleanup.register(client::close);
        return client;
    }

    private static String uuid() {
        return UUID.randomUUID().toString();
    }
}
