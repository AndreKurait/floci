package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The limits of a queue's tags, with the answers AWS was recorded giving (wire/sqs of its evaluation suite). */
public final class SqsQueueTags {

    private static final String AWS_PREFIX = "aws:";
    private static final int MAX_TAGS = 50;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;

    private SqsQueueTags() {
    }

    /** Refuses a TagQueue without tags. */
    static void checkAny(Map<String, String> tags) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Tags.", 400);
        }
    }

    /**
     * Refuses tags that are too long, and those that give the queue more than it may have. The ones AWS adds do not
     * count, nor does it keep a queue from a new value for a tag it has when it was given too many before.
     *
     * @param held what the queue has, empty for one that is created
     */
    public static void checkAdded(String queueName, Map<String, String> held, Map<String, String> added) {
        if (added == null || added.isEmpty()) {
            return;
        }
        checkKeys(added.keySet());
        for (String value : added.values()) {
            if (value != null && value.length() > MAX_VALUE_LENGTH) {
                throw invalid("Tag values must be between 0 and " + MAX_VALUE_LENGTH + " characters in length.");
            }
        }
        Set<String> after = new HashSet<>(held.keySet());
        after.addAll(added.keySet());
        long count = userTags(after);
        if (count > MAX_TAGS && count > userTags(held.keySet())) {
            throw invalid("Too many tags added for queue " + queueName + ".");
        }
    }

    /** Refuses keys no tag can have. One the queue got before keys had a limit can be taken away. */
    static void checkRemoved(Map<String, String> held, List<String> keys) {
        if (keys != null) {
            checkKeys(keys.stream().filter(key -> key == null || !held.containsKey(key)).toList());
        }
    }

    private static void checkKeys(Iterable<String> keys) {
        for (String key : keys) {
            if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
                throw invalid("Tag keys must be between 1 and " + MAX_KEY_LENGTH + " characters in length.");
            }
        }
    }

    private static long userTags(Set<String> keys) {
        return keys.stream().filter(key -> !key.startsWith(AWS_PREFIX)).count();
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
