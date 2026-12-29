package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.exc.StreamConstraintsException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * What SNS refuses in a subscription and in the tags of a topic, with the texts AWS answers. A filter policy is read
 * by AWS's open source event-ruler (https://github.com/aws/event-ruler), so its reason and the place are that one's.
 */
final class SnsSubscriptionChecks {

    static final String FILTER_POLICY = "FilterPolicy";
    static final String RAW_MESSAGE_DELIVERY = "RawMessageDelivery";
    static final int MAX_TAG_KEY_LENGTH = 128;

    private static final int MAX_TAG_VALUE_LENGTH = 256;
    private static final int ARN_ELEMENTS = 6;
    private static final String INVALID = "Invalid parameter: ";
    private static final String IN_SUBSCRIBE = "Attributes Reason: ";
    private static final Set<String> PROTOCOLS = Set.of("http", "https", "email", "email-json", "sms", "sqs",
            "application", "lambda", "firehose");
    private static final Set<String> COMPARISONS = Set.of("=", "<", "<=", ">", ">=");
    private static final ObjectReader JSON = new ObjectMapper().reader();
    // The refusal of a comparison quotes the policy, which Jackson gives only when asked
    private static final ObjectReader QUOTING = JSON.with(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION);

    private SnsSubscriptionChecks() {
    }

    /** The protocol as SNS keeps it, whatever the letter case it is given in. */
    static String protocol(String given) {
        return given == null ? null : given.toLowerCase(Locale.ROOT);
    }

    /** Refuses a Subscribe request that names no protocol, which AWS does before it looks for the topic. */
    static void requireProtocol(String protocol) {
        if (protocol == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("protocol"));
        }
    }

    /** Refuses a subscription that is to be made with the {@code given} protocol. */
    static void require(String given, String endpoint, Map<String, String> attributes) {
        String protocol = protocol(given);
        if (!PROTOCOLS.contains(protocol)) {
            throw invalid("Amazon SNS does not support this protocol string: " + given);
        }
        if ("sqs".equals(protocol) && endpoint == null) {
            throw invalid("Endpoint");
        }
        if ("lambda".equals(protocol) && endpoint != null && !AwsArnUtils.isArn(endpoint)) {
            throw invalid("Lambda endpoint ARN");
        }
        if (attributes != null) {
            attributes.forEach((name, value) -> requireAttribute(protocol, name, value, IN_SUBSCRIBE));
        }
    }

    /** Refuses a value that SetSubscriptionAttributes gives an attribute of a subscription of {@code protocol}. */
    static void requireAttribute(String protocol, String name, String value) {
        requireAttribute(protocol, name, value, "");
    }

    private static void requireAttribute(String protocol, String name, String value, String place) {
        if (value == null || value.isEmpty()) {
            return;
        }
        if (RAW_MESSAGE_DELIVERY.equals(name)) {
            requireRawMessageDelivery(protocol, value, place);
        } else if (FILTER_POLICY.equals(name)) {
            requireJson(value, place);
            requireNumbers(value, place);
        }
    }

    private static void requireRawMessageDelivery(String protocol, String value, String place) {
        boolean raw = "true".equalsIgnoreCase(value);
        if (!raw && !"false".equalsIgnoreCase(value)) {
            throw invalid(place + "RawMessageDelivery: Invalid value [" + value + "]. Must be true or false.");
        }
        if (raw && "lambda".equals(protocol)) {
            throw invalid(place + "Delivery protocol [lambda] does not support raw message delivery.");
        }
    }

    private static void requireJson(String policy, String place) {
        try (JsonParser parser = JSON.createParser(policy)) {
            if (parser.nextToken() != null) {
                parser.skipChildren();
            }
        } catch (StreamConstraintsException e) {
            // Deeper or longer than this parser reads is no mistake of the text.
            return;
        } catch (JacksonException e) {
            // The message of the parser SNS has, which names the place where this one's leaves it out.
            throw invalid(place + "FilterPolicy: failed to parse JSON. " + e.getOriginalMessage()
                    + "\n at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: "
                    + e.getLocation().getLineNr() + ", column: " + e.getLocation().getColumnNr() + "]");
        }
    }

    /** Refuses a {@code numeric} condition that compares with something that is no number. */
    private static void requireNumbers(String policy, String place) {
        try (JsonParser parser = QUOTING.createParser(policy)) {
            Deque<JsonToken> open = new ArrayDeque<>();
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                    open.push(token);
                } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                    open.pop();
                    if (open.isEmpty()) {
                        return;
                    }
                } else if (token == JsonToken.PROPERTY_NAME && "numeric".equals(parser.currentName())
                        && isCondition(open)) {
                    requireNumbers(parser, place);
                }
            }
        } catch (StreamConstraintsException e) {
            return;
        }
    }

    /** Whether the innermost of the {@code open} objects and lists is an object in a list, as a condition is. */
    private static boolean isCondition(Deque<JsonToken> open) {
        return open.size() > 1 && open.stream().skip(1).findFirst().orElseThrow() == JsonToken.START_ARRAY;
    }

    private static void requireNumbers(JsonParser parser, String place) {
        if (parser.nextToken() != JsonToken.START_ARRAY) {
            parser.skipChildren();
            return;
        }
        String comparison = null;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (comparison != null && token.isScalarValue() && !token.isNumeric()) {
                throw invalid(place + "FilterPolicy: Value of " + ("=".equals(comparison) ? "equals" : comparison)
                        + " must be numeric\n at " + parser.currentLocation());
            }
            comparison = comparison == null && token == JsonToken.VALUE_STRING
                    && COMPARISONS.contains(parser.getString()) ? parser.getString() : null;
            parser.skipChildren();
        }
    }

    /** A tag as a request gives it. */
    record GivenTag(String key, String value) {
    }

    /**
     * The tags TagResource and CreateTopic are given, by key, once no key and no value has a length that no tag can
     * have.
     */
    static Map<String, String> tags(List<GivenTag> given) {
        List<String> violations = new ArrayList<>();
        Map<String, String> tags = new HashMap<>();
        for (int i = 0; i < given.size(); i++) {
            GivenTag tag = given.get(i);
            String path = "tags." + (i + 1) + ".member.";
            violations.add(SmithyValidationErrors.lengthOutOfRange(path + "key", tag.key(), 1, MAX_TAG_KEY_LENGTH));
            if (tag.value() != null) {
                violations.add(SmithyValidationErrors.lengthOutOfRange(path + "value", tag.value(), 0,
                        MAX_TAG_VALUE_LENGTH));
            }
            tags.put(tag.key(), tag.value());
        }
        violations.removeIf(Objects::isNull);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        return tags;
    }

    /** Refuses the keys UntagResource is given when one has a length no tag's key can have. */
    static void requireTagKeys(List<String> keys) {
        String violation = SmithyValidationErrors.memberLengthOutOfRange("tagKeys", keys, 1, MAX_TAG_KEY_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.validationError(violation);
        }
    }

    /** Refuses the ARN of a topic where the request names a subscription, whose ARN has one element more. */
    static void requireSubscriptionId(String arn) {
        if (AwsArnUtils.isArn(arn) && !AwsArnUtils.parse(arn).resource().contains(":")) {
            throw invalid("SubscriptionId");
        }
    }

    /** Refuses a value of {@code member} that has not the elements of an ARN. */
    static void requireArn(String member, String arn) {
        if (arn == null) {
            throw invalid(member + " Reason: no value for required parameter");
        }
        long elements = 1 + arn.chars().filter(character -> character == ':').count();
        if (elements < ARN_ELEMENTS) {
            throw invalid(member + " Reason: An ARN must have at least 6 elements, not " + elements);
        }
    }

    /** Runs the {@code check} of an attribute for Subscribe, whose refusal says that the attribute is the reason. */
    static void inSubscribe(Runnable check) {
        try {
            check.run();
        } catch (AwsException refused) {
            if (!refused.getMessage().startsWith(INVALID)) {
                throw refused;
            }
            throw new AwsException(refused.getErrorCode(), INVALID + IN_SUBSCRIBE
                    + refused.getMessage().substring(INVALID.length()), refused.getHttpStatus());
        }
    }

    private static AwsException invalid(String reason) {
        return new AwsException("InvalidParameter", INVALID + reason, 400);
    }
}
