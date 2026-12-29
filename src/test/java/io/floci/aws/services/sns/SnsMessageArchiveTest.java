package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sns.SnsMessageArchive.Replay;
import io.floci.aws.services.sns.model.ArchivedMessage;
import io.floci.aws.services.sns.model.Topic;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the archive of a FIFO topic keeps, for how long, and which of it a replay policy names. */
class SnsMessageArchiveTest {

    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:orders.fifo";
    private static final Instant START = Instant.parse("2026-03-01T10:00:00.250Z");
    private static final String TWO_DAYS = "{\"MessageRetentionPeriod\":\"2\"}";

    private final List<String> keysAsked = new ArrayList<>();
    private InMemoryStorage<String, ArchivedMessage> store;
    private SnsMessageArchive archive;
    private Topic topic;

    @BeforeEach
    void setUp() {
        store = new InMemoryStorage<>();
        archive = new SnsMessageArchive(store, (topicArn, key) -> {
            keysAsked.add(topicArn + " " + key);
            return key.startsWith("refused") ? Optional.of("SNS may not use " + key) : Optional.empty();
        });
        topic = topic(TOPIC, TWO_DAYS);
    }

    @Test
    void theMessagesAreReplayedInTheOrderTheyWerePublished() {
        add("a", START.plusMillis(5), null);
        add("b", START.plusMillis(5), null);
        add("c", START.plusSeconds(60), null);
        add("d", START.plusSeconds(120), null);

        Instant now = START.plusSeconds(180);
        assertEquals(List.of("a", "b", "c", "d"), replayed(START, null, now));
        assertEquals(List.of("c", "d"), replayed(START.plusSeconds(1), null, now));
        assertEquals(List.of("a", "b", "c"), replayed(START, START.plusSeconds(120), now));
        assertEquals(List.of("a", "b", "c", "d"), replayed(START.minus(Duration.ofDays(9)), null, now));
        assertEquals(List.of(), replayed(now, null, now));
        assertEquals(List.of(), keysAsked);
    }

    @Test
    void aMessageIsKeptForTheRetentionPeriodAlone() {
        add("a", START, null);
        add("b", START.plus(Duration.ofDays(1)), null);

        Instant later = START.plus(Duration.ofDays(2)).plusMillis(1);
        assertEquals(List.of("b"), replayed(START, null, later), "a message that is too old is not replayed");
        assertEquals(2, store.keys().size());
        add("c", later, null);

        assertEquals(2, store.keys().size(), "the next message takes the old one out of the archive");
        assertEquals(List.of("b", "c"), replayed(START, null, later));
        assertEquals(Optional.of(later.minus(Duration.ofDays(2))), SnsMessageArchive.beginning(topic, later));
    }

    /** An image from before the numbers fails on a record with a member it doesn't know, and reads the key in order. */
    @Test
    void theNumberOfAMessageIsStoredBehindTheKeyAndNotInTheRecord(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("archive.json");
        SnsMessageArchive stored = persistent(file);
        for (String text : List.of("a", "b")) {
            stored.add(topic, message(TOPIC, text, START, null).withSequenceNumber("1000" + text), START);
        }
        stored.add(topic, message(TOPIC, "c", START.plusSeconds(1), null), START);

        JsonNode records = JacksonConfig.jsonMapper().readTree(Files.readString(file));
        assertEquals(3, records.size());
        for (JsonNode record : records) {
            assertEquals(Set.of("topicArn", "messageId", "publishedAt", "message", "attributes", "messageGroupId",
                    "deduplicationId"), Set.copyOf(record.propertyNames()));
        }
        List<String> keys = List.copyOf(new TreeSet<>(records.propertyNames()));
        String first = "message::" + TOPIC + "::001772359200250::0000000000000000001";
        assertEquals(first + "::1000a", keys.getFirst());
        assertEquals("message::" + TOPIC + "::001772359201250::0000000000000000003", keys.getLast());

        for (SnsMessageArchive reader : List.of(stored, persistent(file))) {
            List<ArchivedMessage> replayed = reader.replayed(topic, new Replay(START, null), START.plusSeconds(9));
            assertEquals(List.of("a", "b", "c"), replayed.stream().map(ArchivedMessage::message).toList());
            assertEquals(Arrays.asList("1000a", "1000b", null),
                    replayed.stream().map(ArchivedMessage::sequenceNumber).toList());
        }
    }

    @Test
    void aRecordWithItsNumberInItIsReadAndKeepsIt(@TempDir Path directory) throws Exception {
        Path file = directory.resolve("archive.json");
        persistent(file).add(topic, message(TOPIC, "a", START, null), START);
        ObjectNode records = (ObjectNode) JacksonConfig.jsonMapper().readTree(Files.readString(file));
        ((ObjectNode) records.iterator().next()).put("sequenceNumber", "10001").put("addedLater", true);
        Files.writeString(file, records.toString());

        persistent(file).add(topic, message(TOPIC, "b", START.plusSeconds(1), null).withSequenceNumber("10002"), START);

        assertEquals(List.of("10001", "10002"), persistent(file).replayed(topic, new Replay(START, null),
                START.plusSeconds(9)).stream().map(ArchivedMessage::sequenceNumber).toList());
    }

    private static SnsMessageArchive persistent(Path file) {
        PersistentStorage<String, ArchivedMessage> store = new PersistentStorage<>(file, new TypeReference<>() { });
        store.load();
        return new SnsMessageArchive(store, (topicArn, key) -> Optional.empty());
    }

    @Test
    void aTopicsArchiveIsItsOwn() {
        Topic other = topic(TOPIC.replace("orders", "orders2"), TWO_DAYS);
        Topic plain = topic(TOPIC.replace("orders", "plain"), null);
        add("a", START, null);
        archive.add(other, message(other.getTopicArn(), "x", START, null), START);
        archive.add(plain, message(plain.getTopicArn(), "y", START, null), START);
        assertEquals(2, store.keys().size(), "a topic without an archive policy archives nothing");

        archive.clear(TOPIC);

        assertEquals(List.of(), replayed(START, null, START));
        assertEquals(1, archive.replayed(other, new Replay(START, null), START).size());
        assertEquals(List.of(), archive.replayed(plain, new Replay(START, null), START));
    }

    @Test
    void nothingIsReplayedOnceSnsMayNotUseTheKeyOfAMessage() {
        add("a", START, "allowed");
        add("b", START.plusSeconds(1), "allowed");
        assertEquals(List.of("a", "b"), replayed(START, null, START.plusSeconds(9)));
        assertEquals(List.of(TOPIC + " allowed"), keysAsked, "each key is asked for once");
        add("c", START.plusSeconds(2), "refused-key");

        AwsException refused = assertThrows(AwsException.class, () -> replayed(START, null, START.plusSeconds(9)));

        assertEquals("KMSAccessDenied", refused.getErrorCode());
        assertEquals("SNS may not use refused-key", refused.getMessage());
        assertEquals(List.of("a", "b"), replayed(START, START.plusSeconds(2), START.plusSeconds(9)));
    }

    @Test
    void theArchiveBeginsWithItsPolicyUntilThatIsOlderThanTheRetention() {
        assertEquals(Optional.of(START), SnsMessageArchive.beginning(topic, START.plusSeconds(5)));
        topic.setArchivedSince(null);
        assertEquals(Optional.of(START.minus(Duration.ofDays(2))), SnsMessageArchive.beginning(topic, START));
        topic.getAttributes().put("ArchivePolicy", "{}");
        assertEquals(Optional.empty(), SnsMessageArchive.beginning(topic, START));
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "\"1\"", "365", "\"365\""})
    void aFifoTopicTakesARetentionOfOneTo365Days(String days) {
        String policy = "{\"MessageRetentionPeriod\":" + days + "}";
        assertDoesNotThrow(() -> SnsMessageArchive.requireArchivePolicy(policy, true));
        assertTrue(SnsMessageArchive.archives(policy));
        assertInvalid("ArchivePolicy", () -> SnsMessageArchive.requireArchivePolicy(policy, false));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"MessageRetentionPeriod\":0}", "{\"MessageRetentionPeriod\":\"366\"}",
            "{\"MessageRetentionPeriod\":\"long\"}", "{\"Retention\":7}", "[]", "7", "{"})
    void anotherArchivePolicyIsRefused(String policy) {
        assertInvalid("ArchivePolicy", () -> SnsMessageArchive.requireArchivePolicy(policy, true));
    }

    @Test
    void anEmptyPolicyArchivesAndReplaysNothing() {
        for (String policy : new String[] {null, "", "{}"}) {
            assertDoesNotThrow(() -> SnsMessageArchive.requireArchivePolicy(policy, false));
            assertFalse(SnsMessageArchive.archives(policy));
            assertEquals(Optional.empty(), SnsMessageArchive.replay(policy));
        }
    }

    @Test
    void aReplayPolicyNamesAStartAndMayNameAnEnd() {
        Replay open = SnsMessageArchive.replay(
                "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"2026-03-01T10:00:00.250Z\"}").orElseThrow();
        assertEquals(new Replay(START, null), open);
        assertFalse(open.endedBy(START.plus(Duration.ofDays(400))));

        Replay ended = SnsMessageArchive.replay("{\"PointType\":\"Timestamp\",\"StartingPoint\":"
                + "\"2026-03-01T10:00:00.250Z\",\"EndingPoint\":\"2026-03-01T10:01:00.250Z\"}").orElseThrow();
        assertFalse(ended.endedBy(START.plusMillis(59_999)));
        assertTrue(ended.endedBy(START.plusSeconds(60)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "{\"StartingPoint\":\"2026-03-01T10:00:00Z\"}",
            "{\"PointType\":\"Sequence\",\"StartingPoint\":\"2026-03-01T10:00:00Z\"}",
            "{\"PointType\":\"Timestamp\"}",
            "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"yesterday\"}",
            "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"2026-03-01T10:00:00Z\",\"EndingPoint\":\"\"}",
            "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"2026-03-02T00:00:00Z\","
                    + "\"EndingPoint\":\"2026-03-01T00:00:00Z\"}",
            "[]"})
    void anotherReplayPolicyIsRefused(String policy) {
        assertInvalid("ReplayPolicy", () -> SnsMessageArchive.replay(policy));
    }

    /** The texts are those AWS answers. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
            "{\"PointType\":\"Sequence\",\"StartingPoint\":\"2026-03-01T10:00:00Z\"} | Invalid PointType",
            "{\"PointType\":\"Timestamp\",\"StartingPoint\":\"yesterday\"} | Invalid StartingPoint value",
            "{\"PointType\":\"Timestamp\"} | JSON is missing required fields",
            "{\"StartingPoint\":\"2026-03-01T10:00:00Z\"} | JSON is missing required fields"})
    void aRefusedReplayPolicyIsToldWhatIsWrong(String policy, String reason) {
        AwsException refused = assertThrows(AwsException.class, () -> SnsMessageArchive.replay(policy));
        assertEquals("Invalid parameter: ReplayPolicy: " + reason, refused.getMessage());

        AwsException inSubscribe = assertThrows(AwsException.class,
                () -> SnsSubscriptionChecks.inSubscribe(() -> SnsMessageArchive.replay(policy)));
        assertEquals("Invalid parameter: Attributes Reason: ReplayPolicy: " + reason, inSubscribe.getMessage());
        assertEquals("InvalidParameter", inSubscribe.getErrorCode());
    }

    private static void assertInvalid(String attribute, Runnable call) {
        AwsException refused = assertThrows(AwsException.class, call::run);
        assertEquals("InvalidParameter", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith("Invalid parameter: " + attribute + ": "), refused.getMessage());
    }

    private List<String> replayed(Instant start, Instant end, Instant now) {
        return archive.replayed(topic, new Replay(start, end), now).stream().map(ArchivedMessage::message).toList();
    }

    private void add(String text, Instant publishedAt, String key) {
        archive.add(topic, message(TOPIC, text, publishedAt, key), publishedAt);
    }

    private static ArchivedMessage message(String topicArn, String text, Instant publishedAt, String key) {
        return new ArchivedMessage(topicArn, "id-" + text, publishedAt, text, null, null, Map.of(), "group", text, key,
                null);
    }

    private static Topic topic(String arn, String archivePolicy) {
        Topic topic = new Topic(arn.substring(arn.lastIndexOf(':') + 1), arn);
        topic.getAttributes().put("FifoTopic", "true");
        if (archivePolicy != null) {
            topic.getAttributes().put("ArchivePolicy", archivePolicy);
            topic.setArchivedSince(START);
        }
        return topic;
    }
}
