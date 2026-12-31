package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.sns.model.ArchivedMessage;
import io.floci.aws.services.sns.model.Topic;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * The archives of FIFO topics and what a subscription replays of them, by the SNS developer guide's
 * <a href="https://docs.aws.amazon.com/sns/latest/dg/fifo-message-archiving-replay.html">message archiving and
 * replay</a>. Every call is made as the account that owns the topic.
 */
@ApplicationScoped
public class SnsMessageArchive {

    static final String ARCHIVE_POLICY = "ArchivePolicy";
    static final String REPLAY_POLICY = "ReplayPolicy";
    static final String REPLAY_STATUS = "ReplayStatus";
    static final String COMPLETED = "Completed";
    static final String FAILED = "Failed";
    static final String PENDING = "Pending";
    private static final String RETENTION_PERIOD = "MessageRetentionPeriod";
    /** Between the parts of a key: topic, time, count and, where the message has one, sequence number. */
    private static final String SEPARATOR = "::";
    /** "Messages can be archived for a minimum of one day to a maximum of 365 days." */
    private static final int LONGEST_RETENTION = 365;

    private final StorageBackend<String, ArchivedMessage> messages;
    private final BiFunction<String, String, Optional<String>> keyRefusal;
    private final StripedLocks deliveries = new StripedLocks(64);
    /** Tells apart the messages of one millisecond, in the order they were published. */
    private final AtomicLong sequence = new AtomicLong();

    @Inject
    public SnsMessageArchive(StorageFactory storage, SnsKeyAuthorizer keys) {
        this(storage.create("sns", "sns-message-archive.json", new TypeReference<Map<String, ArchivedMessage>>() { }),
                keys::archiveRefusal);
    }

    /** @param keyRefusal why SNS may not use a key for the messages of a topic, given the topic's ARN and the key */
    SnsMessageArchive(StorageBackend<String, ArchivedMessage> messages,
                      BiFunction<String, String, Optional<String>> keyRefusal) {
        this.messages = messages;
        this.keyRefusal = keyRefusal;
    }

    static SnsMessageArchive inMemory() {
        return new SnsMessageArchive(new InMemoryStorage<>(), (topicArn, key) -> Optional.empty());
    }

    /** Replayed messages and new ones reach a subscription one after the other. */
    <T> T inOrder(String topicArn, Supplier<T> delivery) {
        synchronized (deliveries.lockFor(topicArn)) {
            return delivery.get();
        }
    }

    /**
     * Refuses an archive policy that is not one of the guide: "The archive and replay status appears as inactive when
     * the archive policy is set to an empty JSON object."
     */
    static void requireArchivePolicy(String policy, boolean fifo) {
        JsonNode document = document(ARCHIVE_POLICY, policy);
        if (document.isEmpty()) {
            return;
        }
        if (!fifo) {
            throw invalid(ARCHIVE_POLICY, "only a FIFO topic has a message archive");
        }
        int days = days(document);
        if (days < 1 || days > LONGEST_RETENTION) {
            throw invalid(ARCHIVE_POLICY, RETENTION_PERIOD + " must be a number of days from 1 to "
                    + LONGEST_RETENTION);
        }
    }

    static boolean archives(Topic topic) {
        return archives(topic.getAttributes().get(ARCHIVE_POLICY));
    }

    static boolean archives(String policy) {
        return retention(policy).isPresent();
    }

    /** Whether a topic loses archived messages by going from one policy to the other: it keeps fewer days, or none. */
    public static boolean keepsLess(String before, String after) {
        return retention(before).filter(kept -> retention(after).orElse(Duration.ZERO).compareTo(kept) < 0)
                .isPresent();
    }

    /** Empty for a policy that archives nothing, and for one an earlier version of Floci stored without reading it. */
    private static Optional<Duration> retention(String policy) {
        try {
            int days = days(document(ARCHIVE_POLICY, policy));
            return days < 1 ? Optional.empty() : Optional.of(Duration.ofDays(days));
        } catch (AwsException unreadable) {
            return Optional.empty();
        }
    }

    private static int days(JsonNode policy) {
        return JsonNodes.asInt(policy.path(RETENTION_PERIOD), 0);
    }

    /** "the oldest timestamp at which a subscriber can start a replay", or empty for a topic without an archive. */
    static Optional<Instant> beginning(Topic topic, Instant now) {
        return retention(topic.getAttributes().get(ARCHIVE_POLICY)).map(kept -> {
            Instant oldest = now.minus(kept);
            Instant since = topic.getArchivedSince();
            return since == null || since.isBefore(oldest) ? oldest : since;
        });
    }

    /**
     * Archives a message of the topic and drops those it no longer keeps. Its sequence number goes behind the key: an
     * image from before the numbers reads no record with a member it doesn't know, and of the key only the beginning.
     */
    void add(Topic topic, ArchivedMessage message, Instant now) {
        beginning(topic, now).ifPresent(oldest -> {
            String number = message.sequenceNumber() == null ? "" : SEPARATOR + message.sequenceNumber();
            messages.put(key(message.topicArn(), message.publishedAt(), sequence.incrementAndGet()) + number,
                    message.withSequenceNumber(null));
            String firstKept = key(message.topicArn(), oldest, 0);
            keys(message.topicArn()).stream().filter(key -> key.compareTo(firstKept) < 0).forEach(messages::delete);
        });
    }

    /** "When you deactivate a message archive policy, Amazon SNS deletes all of the archived messages." */
    void clear(String topicArn) {
        keys(topicArn).forEach(messages::delete);
    }

    private List<String> keys(String topicArn) {
        String prefix = prefix(topicArn);
        return messages.keys().stream().filter(key -> key.startsWith(prefix)).sorted().toList();
    }

    /** The topic's messages in the order they were published. */
    private List<ArchivedMessage> of(String topicArn) {
        return keys(topicArn).stream().flatMap(key -> messages.get(key).map(message -> numbered(key, message)).stream())
                .toList();
    }

    /** The message with the number behind its key; one that has none there keeps the number stored with it, if any. */
    private static ArchivedMessage numbered(String key, ArchivedMessage message) {
        int end = key(message.topicArn(), message.publishedAt(), 0).length();
        return key.length() == end ? message : message.withSequenceNumber(key.substring(end + SEPARATOR.length()));
    }

    private static String prefix(String topicArn) {
        return "message" + SEPARATOR + topicArn + SEPARATOR;
    }

    private static String key(String topicArn, Instant publishedAt, long number) {
        return prefix(topicArn) + String.format("%015d" + SEPARATOR + "%019d", publishedAt.toEpochMilli(), number);
    }

    /**
     * What a subscription replays.
     *
     * @param end when it stops, after which the subscription gets nothing, or null to go on with new messages
     */
    record Replay(Instant start, Instant end) {

        /** "This action effectively pauses the subscription." */
        boolean endedBy(Instant now) {
            return end != null && !now.isBefore(end);
        }
    }

    /** The replay a policy asks for, or empty for none. */
    static Optional<Replay> replay(String policy) {
        JsonNode document = document(REPLAY_POLICY, policy);
        if (document.isEmpty()) {
            return Optional.empty();
        }
        if (!document.hasNonNull("PointType") || !document.hasNonNull("StartingPoint")) {
            throw invalid(REPLAY_POLICY, "JSON is missing required fields");
        }
        if (!"Timestamp".equals(JsonNodes.asText(document.path("PointType"), null))) {
            throw invalid(REPLAY_POLICY, "Invalid PointType");
        }
        Instant start = point(document, "StartingPoint");
        Instant end = point(document, "EndingPoint");
        if (end != null && end.isBefore(start)) {
            throw invalid(REPLAY_POLICY, "EndingPoint is before StartingPoint");
        }
        return Optional.of(new Replay(start, end));
    }

    private static Instant point(JsonNode policy, String name) {
        String value = JsonNodes.asText(policy.path(name), null);
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException malformed) {
            throw invalid(REPLAY_POLICY, "Invalid " + name + " value");
        }
    }

    /**
     * The messages of the topic's archive from the replay's start up to its end.
     *
     * @throws AwsException when SNS may not use the key one of them was encrypted with: "If encryption is enabled on a
     *         topic, and the KMS key is disabled or deleted, or the KMS key policy is not correctly configured for
     *         Amazon SNS, Amazon SNS cannot replay messages to your subscribers."
     */
    List<ArchivedMessage> replayed(Topic topic, Replay replay, Instant now) {
        Optional<Instant> beginning = beginning(topic, now);
        if (beginning.isEmpty()) {
            return List.of();
        }
        Instant start = replay.start().isBefore(beginning.get()) ? beginning.get() : replay.start();
        List<ArchivedMessage> chosen = of(topic.getTopicArn()).stream()
                .filter(message -> !message.publishedAt().isBefore(start.truncatedTo(ChronoUnit.MILLIS)))
                .filter(message -> !replay.endedBy(message.publishedAt()))
                .toList();
        chosen.stream().map(ArchivedMessage::kmsKey).filter(key -> key != null).distinct()
                .forEach(key -> keyRefusal.apply(topic.getTopicArn(), key).ifPresent(why -> {
                    throw new AwsException("KMSAccessDenied", why, 400);
                }));
        return chosen;
    }

    private static JsonNode document(String attribute, String policy) {
        if (policy == null || policy.isBlank()) {
            return JacksonConfig.jsonMapper().createObjectNode();
        }
        try {
            JsonNode document = JacksonConfig.jsonMapper().readTree(policy);
            if (document.isObject()) {
                return document;
            }
        } catch (JacksonException malformed) {
            throw invalid(attribute, "failed to parse JSON");
        }
        throw invalid(attribute, "must be a JSON object");
    }

    private static AwsException invalid(String attribute, String reason) {
        return new AwsException("InvalidParameter", "Invalid parameter: " + attribute + ": " + reason, 400);
    }
}
