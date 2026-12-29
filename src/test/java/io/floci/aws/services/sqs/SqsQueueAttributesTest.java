package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** The attributes CreateQueue, SetQueueAttributes and GetQueueAttributes refuse, with the answers AWS gives. */
class SqsQueueAttributesTest {

    private static final String REGION = "us-west-2";
    private static final String NOT_SUPPORTED = " Reason: not a supported value.";

    private final InMemoryStorage<String, Queue> queues = new InMemoryStorage<>();
    private final SqsService sqs = new SqsService(queues, new InMemoryStorage<>(), new InMemoryStorage<>(), 30, 1048576,
            "http://floci.test:4566", new RegionResolver(REGION, "000000000000"));
    private final String standardUrl = sqs.createQueue("orders", null, REGION).getQueueUrl();
    private final String fifoUrl = sqs.createQueue("orders.fifo", Map.of("FifoQueue", "true"), REGION).getQueueUrl();

    @ParameterizedTest
    @ValueSource(strings = {"Colour", "visibilityTimeout", "ContentBasedDeduplication", "DeduplicationScope",
            "FifoThroughputLimit"})
    void aStandardQueueHasNoSuchAttribute(String name) {
        String refusal = "Unknown Attribute " + name + ".";

        assertRefused("InvalidAttributeName", 400, refusal, () -> set(standardUrl, Map.of(name, "true")));
        assertRefused("InvalidAttributeName", 400, refusal,
                () -> sqs.createQueue("created", Map.of(name, "true"), REGION));
        assertFalse(sqs.hasQueue("created", REGION));
    }

    @Test
    void aReadOfAnUnknownAttributeIsRefusedAndOneTheQueueDoesNotHaveIsLeftOut() {
        assertRefused("InvalidAttributeName", 400, "Unknown Attribute Colour.",
                () -> sqs.getQueueAttributes(standardUrl, List.of("QueueArn", "Colour"), REGION));

        assertEquals(Map.of(), sqs.getQueueAttributes(standardUrl, List.of("DeduplicationScope", "Policy"), REGION));
    }

    @Test
    void aWriteNamesAnAttribute() {
        assertRefused("MissingParameter", 400, "The request must contain the parameter Attribute.Name.",
                () -> set(standardUrl, Map.of()));
        assertRefused("MissingParameter", 400, "The request must contain the parameter Attribute.Name.",
                () -> set(standardUrl, null));
    }

    @Test
    void aFifoQueueShowsItsDefaultThroughput() {
        List<String> names = List.of("DeduplicationScope", "FifoThroughputLimit");

        assertEquals(Map.of("DeduplicationScope", "queue", "FifoThroughputLimit", "perQueue"),
                sqs.getQueueAttributes(fifoUrl, names, REGION));

        set(fifoUrl, Map.of("DeduplicationScope", "messageGroup", "FifoThroughputLimit", "perMessageGroupId"));
        assertEquals(Map.of("DeduplicationScope", "messageGroup", "FifoThroughputLimit", "perMessageGroupId"),
                sqs.getQueueAttributes(fifoUrl, names, REGION));
    }

    @ParameterizedTest
    @CsvSource({"DeduplicationScope, group", "FifoThroughputLimit, unlimited"})
    void aFifoQueueTakesOnlyTheValuesOfItsThroughput(String name, String value) {
        assertRefused("InvalidAttributeValue", 400, "Invalid value for the parameter " + name + "." + NOT_SUPPORTED,
                () -> set(fifoUrl, Map.of(name, value)));
    }

    @Test
    void aLimitPerGroupNeedsDeduplicationPerGroup() {
        String refusal = "Invalid value for the parameter FifoThroughputLimit. Reason: To set FifoThroughputLimit to "
                + "perMessageGroupId, the DeduplicationScope must be messageGroup.";

        assertRefused("InvalidAttributeValue", 400, refusal,
                () -> set(fifoUrl, Map.of("FifoThroughputLimit", "perMessageGroupId")));

        set(fifoUrl, Map.of("DeduplicationScope", "messageGroup"));
        set(fifoUrl, Map.of("FifoThroughputLimit", "perMessageGroupId"));
        // What the queue has counts too.
        assertRefused("InvalidAttributeValue", 400, refusal,
                () -> set(fifoUrl, Map.of("DeduplicationScope", "queue")));
        set(fifoUrl, Map.of("VisibilityTimeout", "31"));
    }

    @ParameterizedTest
    @CsvSource({"SqsManagedSseEnabled, yes", "KmsDataKeyReusePeriodSeconds, 59", "KmsDataKeyReusePeriodSeconds, 86401",
            "KmsDataKeyReusePeriodSeconds, soon"})
    void anEncryptionSettingOutsideItsRangeIsRefused(String name, String value) {
        assertRefused("InvalidAttributeValue", 400, "Invalid value for the parameter " + name + ".",
                () -> set(standardUrl, Map.of(name, value)));
    }

    @Test
    void theEndsOfTheRangesAreTaken() {
        set(standardUrl, Map.of("SqsManagedSseEnabled", "false", "KmsDataKeyReusePeriodSeconds", "60"));
        set(standardUrl, Map.of("SqsManagedSseEnabled", "true", "KmsDataKeyReusePeriodSeconds", "86400"));
        set(standardUrl, Map.of("Policy", policy(20, 10)));

        assertEquals("86400", attribute("KmsDataKeyReusePeriodSeconds"));
        assertEquals(policy(20, 10), attribute("Policy"));
    }

    @Test
    void aPolicyOverALimitIsRefusedAndTheQueueKeepsItsOwn() {
        String statements = "21 statements were found in the submitted policy, max allowed is 20";
        String conditions = "11 conditions were found in a statement from the submitted policy, max allowed is 10";
        set(standardUrl, Map.of("Policy", policy(1, 1)));

        assertRefused("InvalidAttributeValue", 400, "Invalid value for the parameter Policy.",
                () -> set(standardUrl, Map.of("Policy", "{}")));
        assertRefused("OverLimit", 403, statements, () -> set(standardUrl, Map.of("Policy", policy(21, 1))));
        assertRefused("OverLimit", 403, conditions, () -> set(standardUrl, Map.of("Policy", policy(1, 11))));
        assertRefused("InvalidParameterValue", 400, statements,
                () -> sqs.createQueue("created", Map.of("Policy", policy(21, 1)), REGION));
        assertRefused("InvalidParameterValue", 400, conditions,
                () -> sqs.createQueue("created", Map.of("Policy", policy(1, 11)), REGION));

        assertEquals(policy(1, 1), attribute("Policy"));
        assertFalse(sqs.hasQueue("created", REGION));
    }

    @Test
    void whatAQueueHadBeforeIsPutBackWhateverARequestMaySay() {
        // A stack puts back the policy a queue stored before the limits were checked, as deleting it would open or
        // close the queue to others.
        sqs.restoreQueueAttributes(standardUrl, Map.of("Policy", policy(21, 11)), REGION);
        sqs.restoreQueueAttributes(standardUrl, Map.of("KmsDataKeyReusePeriodSeconds", "1"), REGION);

        assertEquals(policy(21, 11), attribute("Policy"));
        assertEquals("1", attribute("KmsDataKeyReusePeriodSeconds"));
    }

    @Test
    void aDefaultTheQueueDoesNotStoreIsNotStoredByPuttingItBack() {
        Map<String, String> changed = Map.of("DeduplicationScope", "messageGroup", "FifoThroughputLimit",
                "perMessageGroupId", "VisibilityTimeout", "7", "MessageRetentionPeriod", "90");
        Map<String, String> stored = Map.copyOf(stored(fifoUrl));
        Map<String, String> before = sqs.attributesToRestore(fifoUrl, changed.keySet(), REGION);
        assertEquals("", before.get("DeduplicationScope"));
        assertEquals("30", sqs.getQueueAttributes(fifoUrl, List.of("VisibilityTimeout"), REGION).get("VisibilityTimeout"));

        set(fifoUrl, changed);
        sqs.restoreQueueAttributes(fifoUrl, before, REGION);

        assertEquals("345600",
                sqs.getQueueAttributes(fifoUrl, List.of("MessageRetentionPeriod"), REGION).get("MessageRetentionPeriod"));
        Map<String, String> now = new HashMap<>(stored(fifoUrl));
        if (!stored.containsKey("MessageRetentionPeriod")) {
            now.remove("MessageRetentionPeriod");
        }
        assertEquals(stored, now);
    }

    @Test
    void aSecondCreateNamesTheAttributeThatDiffers() {
        assertRefused("QueueAlreadyExists", 400,
                "A queue already exists with the same name and a different value for attribute VisibilityTimeout",
                () -> sqs.createQueue("orders", Map.of("VisibilityTimeout", "31"), REGION));
        assertEquals(standardUrl, sqs.createQueue("orders", Map.of("VisibilityTimeout", "30"), REGION).getQueueUrl());
    }

    @Test
    void aSecondCreateWithOtherTagsIsRefusedAndOneWithoutTagsIsNot() {
        Map<String, String> tags = Map.of("team", "blue");
        String url = sqs.createQueue("tagged", null, tags, REGION).getQueueUrl();

        assertRefused("QueueAlreadyExists", 400,
                "A queue already exists with the same name and a different value for tags ",
                () -> sqs.createQueue("tagged", null, Map.of("team", "red"), REGION));

        assertEquals(url, sqs.createQueue("tagged", null, tags, REGION).getQueueUrl());
        assertEquals(url, sqs.createQueue("tagged", null, REGION).getQueueUrl());
        assertEquals(tags, sqs.listQueueTags(url, REGION));
    }

    @Test
    void aSecondCreateWithTheSamePolicyWrittenAnotherWayIsTaken() {
        String stored = """
                {"Version":"2012-10-17","Id":"one","Statement":[{"Sid":"a","Effect":"Allow",
                 "Principal":{"AWS":["111122223333"]},"Action":["sqs:SendMessage","sqs:ReceiveMessage"],
                 "Resource":"*"}]}""";
        String same = """
                {"Version":"2012-10-17","Statement":{"Effect":"Allow",
                 "Principal":{"AWS":"arn:aws:iam::111122223333:root"},
                 "Action":["sqs:ReceiveMessage","sqs:SendMessage"],"Resource":["*"]}}""";
        String url = sqs.createQueue("shared", Map.of("Policy", stored), REGION).getQueueUrl();

        assertEquals(url, sqs.createQueue("shared", Map.of("Policy", same), REGION).getQueueUrl());
        for (String other : List.of(same.replace("Allow", "Deny"), same.replace("111122223333", "444455556666"),
                same.replace("\"sqs:SendMessage\"", "\"sqs:DeleteMessage\""))) {
            assertRefused("QueueAlreadyExists", 400,
                    "A queue already exists with the same name and a different value for attribute Policy",
                    () -> sqs.createQueue("shared", Map.of("Policy", other), REGION));
        }
        assertEquals(stored, sqs.getQueueAttributes(url, List.of("Policy"), REGION).get("Policy"));
    }

    private static String policy(int statements, int conditions) {
        String keys = IntStream.range(0, conditions).mapToObj(key -> "\"aws:RequestTag/k" + key + "\":\"v\"")
                .collect(Collectors.joining(","));
        return IntStream.range(0, statements)
                .mapToObj(number -> "{\"Sid\":\"s" + number + "\",\"Effect\":\"Allow\",\"Principal\":\"*\","
                        + "\"Action\":\"sqs:SendMessage\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{"
                        + keys + "}}}")
                .collect(Collectors.joining(",", "{\"Version\":\"2012-10-17\",\"Statement\":[", "]}"));
    }

    private String attribute(String name) {
        return sqs.getQueueAttributes(standardUrl, List.of(name), REGION).get(name);
    }

    private void set(String queueUrl, Map<String, String> attributes) {
        sqs.setQueueAttributes(queueUrl, attributes == null ? null : new HashMap<>(attributes), REGION);
    }

    private Map<String, String> stored(String queueUrl) {
        return queues.scan(key -> key.endsWith("::" + SqsService.extractQueuePath(queueUrl))).getFirst()
                .getAttributes();
    }
}
