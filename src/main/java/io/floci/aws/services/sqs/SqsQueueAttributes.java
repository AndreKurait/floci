package io.floci.aws.services.sqs;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.XmlBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The queue attributes a request may name, their values, and the limits of a queue's policy. Every refusal is one AWS
 * was recorded giving (wire/sqs of its evaluation suite). An empty value resets an attribute and is not checked.
 */
final class SqsQueueAttributes {

    private static final String CONTENT_BASED_DEDUPLICATION = "ContentBasedDeduplication";
    private static final String DEDUPLICATION_SCOPE = "DeduplicationScope";
    private static final String FIFO_THROUGHPUT_LIMIT = "FifoThroughputLimit";
    private static final String KMS_REUSE_PERIOD = "KmsDataKeyReusePeriodSeconds";
    private static final String MANAGED_SSE = "SqsManagedSseEnabled";
    private static final String MESSAGE_GROUP = "messageGroup";
    private static final String PER_MESSAGE_GROUP_ID = "perMessageGroupId";

    private static final Set<String> FIFO_ONLY =
            Set.of(CONTENT_BASED_DEDUPLICATION, DEDUPLICATION_SCOPE, FIFO_THROUGHPUT_LIMIT);
    private static final Set<String> SETTINGS = Set.of("DelaySeconds", "FifoQueue", KMS_REUSE_PERIOD, "KmsMasterKeyId",
            "MaximumMessageSize", "MessageRetentionPeriod", "Policy", "ReceiveMessageWaitTimeSeconds",
            "RedriveAllowPolicy", "RedrivePolicy", MANAGED_SSE, "VisibilityTimeout");
    /** What only a read can name at AWS. What it answers to a write of one is not recorded, so a write is let through. */
    private static final Set<String> READ_ONLY = Set.of("ApproximateNumberOfMessages",
            "ApproximateNumberOfMessagesDelayed", "ApproximateNumberOfMessagesNotVisible", "CreatedTimestamp",
            "LastModifiedTimestamp", "QueueArn");

    private static final int MIN_REUSE_PERIOD_SECONDS = 60;
    private static final int MAX_REUSE_PERIOD_SECONDS = 86_400;
    private static final int MAX_POLICY_STATEMENTS = 20;
    private static final int MAX_STATEMENT_CONDITIONS = 10;

    private SqsQueueAttributes() {
    }

    /** Refuses a SetQueueAttributes that names no attribute. */
    static void checkAny(Map<String, String> attributes) {
        if (attributes == null || attributes.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter Attribute.Name.", 400);
        }
    }

    /** Refuses the names a queue of the type does not have: an unknown one, and a FIFO queue's on a standard queue. */
    static void checkNames(Map<String, String> attributes, boolean fifo) {
        if (attributes == null) {
            return;
        }
        for (String name : attributes.keySet()) {
            if (FIFO_ONLY.contains(name) ? !fifo : !SETTINGS.contains(name) && !READ_ONLY.contains(name)) {
                throw unknown(name);
            }
        }
    }

    /** Refuses an unknown name in a GetQueueAttributes. One the queue has no value for is left out of the answer. */
    static void checkRequested(List<String> names) {
        if (names == null) {
            return;
        }
        for (String name : names) {
            if (!"All".equals(name) && !FIFO_ONLY.contains(name) && !SETTINGS.contains(name)
                    && !READ_ONLY.contains(name)) {
                throw unknown(name);
            }
        }
    }

    /**
     * Refuses the values AWS refuses for a FIFO queue's throughput, for the encryption with a key of SQS's own and for
     * the time a data key is used.
     *
     * @param stored what the queue has, empty for one that is created, null where the caller compares the two itself
     */
    static void checkValues(Map<String, String> attributes, Map<String, String> stored) {
        if (attributes == null) {
            return;
        }
        checkOneOf(attributes, DEDUPLICATION_SCOPE, Set.of(MESSAGE_GROUP, "queue"), " Reason: not a supported value.");
        checkOneOf(attributes, FIFO_THROUGHPUT_LIMIT, Set.of("perQueue", PER_MESSAGE_GROUP_ID),
                " Reason: not a supported value.");
        if (stored != null
                && (attributes.containsKey(DEDUPLICATION_SCOPE) || attributes.containsKey(FIFO_THROUGHPUT_LIMIT))
                && PER_MESSAGE_GROUP_ID.equals(after(attributes, stored, FIFO_THROUGHPUT_LIMIT))
                && !MESSAGE_GROUP.equals(after(attributes, stored, DEDUPLICATION_SCOPE))) {
            throw invalid(FIFO_THROUGHPUT_LIMIT, " Reason: To set FifoThroughputLimit to perMessageGroupId, the "
                    + "DeduplicationScope must be messageGroup.");
        }
        String managed = attributes.get(MANAGED_SSE);
        if (isSet(managed) && !"true".equalsIgnoreCase(managed) && !"false".equalsIgnoreCase(managed)) {
            throw invalid(MANAGED_SSE, "");
        }
        String reuse = attributes.get(KMS_REUSE_PERIOD);
        if (isSet(reuse) && !isReusePeriod(reuse)) {
            throw invalid(KMS_REUSE_PERIOD, "");
        }
    }

    /**
     * Refuses a policy document that holds nothing, more than 20 statements, or a statement with more than 10
     * conditions. AWS names the limits of a new queue's policy as an invalid parameter, those of a queue's as an
     * exceeded limit.
     */
    static void checkPolicy(JsonNode policy, boolean creating) {
        if (policy.isEmpty()) {
            throw invalid("Policy", "");
        }
        JsonNode statements = policy.path("Statement");
        if (!statements.isArray()) {
            checkConditions(statements, creating);
            return;
        }
        if (statements.size() > MAX_POLICY_STATEMENTS) {
            throw overLimit(statements.size() + " statements were found in the submitted policy, max allowed is "
                    + MAX_POLICY_STATEMENTS, creating);
        }
        for (JsonNode statement : statements) {
            checkConditions(statement, creating);
        }
    }

    private static void checkConditions(JsonNode statement, boolean creating) {
        int conditions = 0;
        for (JsonNode keys : statement.path("Condition")) {
            conditions += keys.size();
        }
        if (conditions > MAX_STATEMENT_CONDITIONS) {
            throw overLimit(conditions + " conditions were found in a statement from the submitted policy, max allowed "
                    + "is " + MAX_STATEMENT_CONDITIONS, creating);
        }
    }

    /**
     * Whether two policies say the same to CreateQueue, which takes the name of an existing queue again when its
     * attributes are the same: the statements' {@code Sid} and the document's {@code Id} do not count, nor does the
     * order of a list, a list of one against its member, or an account's number against its root ARN.
     */
    static boolean samePolicy(String one, String other) {
        try {
            return one.equals(other) || canonical(null, JacksonConfig.jsonMapper().readTree(one))
                    .equals(canonical(null, JacksonConfig.jsonMapper().readTree(other)));
        } catch (JacksonException ignored) {
            return false;
        }
    }

    private static Object canonical(String member, JsonNode value) {
        if (value.isObject()) {
            Map<String, Object> members = new TreeMap<>();
            for (Map.Entry<String, JsonNode> entry : value.properties()) {
                if (!"Sid".equals(entry.getKey()) && !"Id".equals(entry.getKey())) {
                    members.put(entry.getKey(), canonical(entry.getKey(), entry.getValue()));
                }
            }
            return members;
        }
        if (value.isArray()) {
            List<Object> items = new ArrayList<>();
            for (JsonNode item : value) {
                Object canonical = canonical(member, item);
                if (!items.contains(canonical)) {
                    items.add(canonical);
                }
            }
            if (items.size() == 1) {
                return items.getFirst();
            }
            items.sort((left, right) -> left.toString().compareTo(right.toString()));
            return items;
        }
        String text = JsonNodes.asText(value);
        return "AWS".equals(member) && AwsArnShapes.isAccountRoot(text) ? AwsArnUtils.parse(text).accountId() : text;
    }

    private static void checkOneOf(Map<String, String> attributes, String name, Set<String> values, String reason) {
        String value = attributes.get(name);
        if (isSet(value) && !values.contains(value)) {
            throw invalid(name, reason);
        }
    }

    /** The attribute's value once {@code attributes} are written. */
    private static String after(Map<String, String> attributes, Map<String, String> stored, String name) {
        return attributes.containsKey(name) ? attributes.get(name) : stored.get(name);
    }

    private static boolean isReusePeriod(String value) {
        try {
            int seconds = Integer.parseInt(value);
            return seconds >= MIN_REUSE_PERIOD_SECONDS && seconds <= MAX_REUSE_PERIOD_SECONDS;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean isSet(String value) {
        return value != null && !value.isEmpty();
    }

    private static AwsException unknown(String name) {
        return new AwsException("InvalidAttributeName", "Unknown Attribute " + XmlBuilder.cleaned(name) + ".", 400);
    }

    private static AwsException invalid(String name, String reason) {
        return new AwsException("InvalidAttributeValue",
                "Invalid value for the parameter " + name + "." + reason, 400);
    }

    private static AwsException overLimit(String message, boolean creating) {
        return creating ? new AwsException("InvalidParameterValue", message, 400)
                : new AwsException("OverLimit", message, 403);
    }
}
