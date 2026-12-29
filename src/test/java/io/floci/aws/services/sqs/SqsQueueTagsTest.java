package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The tags CreateQueue, TagQueue and UntagQueue refuse, with the answers AWS gives. */
class SqsQueueTagsTest {

    private static final String REGION = "us-west-2";
    private static final String KEY_LENGTH = "Tag keys must be between 1 and 128 characters in length.";
    private static final String VALUE_LENGTH = "Tag values must be between 0 and 256 characters in length.";

    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>();
    private final SqsService sqs = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
            "http://floci.test:4566", new RegionResolver(REGION, "000000000000"));

    @Test
    void aQueueHasFiftyTagsAtMost() {
        String url = sqs.createQueue("orders", null, tags(0, 50), REGION).getQueueUrl();

        assertRefused("InvalidParameterValue", 400, "Too many tags added for queue orders.",
                () -> sqs.tagQueue(url, Map.of("k50", "v"), REGION));
        assertRefused("InvalidParameterValue", 400, "Too many tags added for queue other.",
                () -> sqs.createQueue("other", null, tags(0, 51), REGION));

        assertEquals(tags(0, 50), sqs.listQueueTags(url, REGION));
        assertFalse(sqs.hasQueue("other", REGION));
        sqs.tagQueue(url, Map.of("k0", "changed"), REGION);
        assertEquals("changed", sqs.listQueueTags(url, REGION).get("k0"));
    }

    @Test
    void theTagsAwsAddsDoNotCount() {
        Map<String, String> given = tags(0, 49);
        given.put("aws:cloudformation:stack-name", "stack");
        given.put("aws:cloudformation:stack-id", "id");
        String url = sqs.createQueue("orders", null, given, REGION).getQueueUrl();

        sqs.tagQueue(url, Map.of("k49", "v"), REGION);

        assertEquals(52, sqs.listQueueTags(url, REGION).size());
    }

    @Test
    void aQueueStoredWithMoreTagsTakesNewValuesAndLosesTags() {
        String url = sqs.createQueue("orders", null, REGION).getQueueUrl();
        queues.scan(key -> true).getFirst().setTags(tags(0, 60));

        sqs.tagQueue(url, Map.of("k5", "changed"), REGION);
        sqs.untagQueue(url, List.of("k6"), REGION);

        assertEquals(59, sqs.listQueueTags(url, REGION).size());
        assertEquals("changed", sqs.listQueueTags(url, REGION).get("k5"));
        assertRefused("InvalidParameterValue", 400, "Too many tags added for queue orders.",
                () -> sqs.tagQueue(url, Map.of("k60", "v"), REGION));
    }

    @Test
    void aRollbackPutsBackTagsAQueueIsNoLongerGiven() {
        String url = sqs.createQueue("orders", null, REGION).getQueueUrl();
        Map<String, String> stored = tags(0, 60);
        stored.put("k".repeat(129), "v".repeat(257));

        sqs.restoreQueueTags(url, stored, REGION);
        assertEquals(stored, sqs.listQueueTags(url, REGION));

        sqs.untagQueue(url, List.of("k".repeat(129)), REGION);
        assertEquals(tags(0, 60), sqs.listQueueTags(url, REGION));
    }

    @Test
    void keysAndValuesHaveALength() {
        String url = sqs.createQueue("orders", null, REGION).getQueueUrl();
        Map<String, String> longest = Map.of("k".repeat(128), "v".repeat(256));

        for (String key : List.of("", "k".repeat(129))) {
            assertRefused("InvalidParameterValue", 400, KEY_LENGTH, () -> sqs.tagQueue(url, Map.of(key, "v"), REGION));
            assertRefused("InvalidParameterValue", 400, KEY_LENGTH, () -> sqs.untagQueue(url, List.of(key), REGION));
            assertRefused("InvalidParameterValue", 400, KEY_LENGTH,
                    () -> sqs.createQueue("other", null, Map.of(key, "v"), REGION));
        }
        assertRefused("InvalidParameterValue", 400, VALUE_LENGTH,
                () -> sqs.tagQueue(url, Map.of("k", "v".repeat(257)), REGION));

        assertEquals(Map.of(), sqs.listQueueTags(url, REGION));
        sqs.tagQueue(url, longest, REGION);
        assertEquals(longest, sqs.listQueueTags(url, REGION));
    }

    private static Map<String, String> tags(int from, int to) {
        return IntStream.range(from, to).boxed()
                .collect(Collectors.toMap(index -> "k" + index, index -> "v", (one, other) -> one, HashMap::new));
    }
}
