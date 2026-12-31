package io.floci.aws.services.sqs;

import io.floci.aws.services.sqs.SqsService.InvalidParameterValueException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The tags CreateQueue, TagQueue and UntagQueue refuse, in the words recorded from AWS. A caller's keys that start with
 * {@code aws:} are refused before a request gets here, so those that do are the ones AWS adds.
 *
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/8105249defdbe2bc58a38aabfe5ac240df3eb4e3/wire/sqs">
 *     the recordings of these operations</a>
 */
public final class SqsQueueTags {

    private static final String AWS_PREFIX = "aws:";
    private static final int MAX_TAGS = 50;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;

    private SqsQueueTags() {
    }

    /**
     * Refuses a key or value that is too long, and more tags than a queue can have. A tag the queue already holds with
     * that value is not checked, so one stored before these limits can be sent again. The ones AWS adds do not count.
     *
     * @param held what the queue has, empty for a new one
     */
    public static void checkAdded(String queueName, Map<String, String> held, Map<String, String> added) {
        if (added == null || added.isEmpty()) {
            return;
        }
        Set<Map.Entry<String, String>> changes = new HashSet<>(added.entrySet());
        changes.removeAll(held.entrySet());
        for (Map.Entry<String, String> tag : changes) {
            checkKeyLength(tag.getKey());
            if (tag.getValue() != null && tag.getValue().length() > MAX_VALUE_LENGTH) {
                throw new InvalidParameterValueException("Tag values must be between 0 and 256 characters in length.");
            }
        }
        Set<String> keys = new HashSet<>(held.keySet());
        keys.addAll(added.keySet());
        long count = userTags(keys);
        if (count > MAX_TAGS && count > userTags(held.keySet())) {
            throw new InvalidParameterValueException("Too many tags added for queue " + queueName + ".");
        }
    }

    /** Refuses a key no tag can have. One the queue holds can always be removed. */
    static void checkRemoved(Map<String, String> held, List<String> keys) {
        for (String key : keys) {
            if (key == null || !held.containsKey(key)) {
                checkKeyLength(key);
            }
        }
    }

    private static long userTags(Set<String> keys) {
        return keys.stream().filter(key -> !key.startsWith(AWS_PREFIX)).count();
    }

    private static void checkKeyLength(String key) {
        if (key == null || key.isEmpty() || key.length() > MAX_KEY_LENGTH) {
            throw new InvalidParameterValueException("Tag keys must be between 1 and 128 characters in length.");
        }
    }
}
