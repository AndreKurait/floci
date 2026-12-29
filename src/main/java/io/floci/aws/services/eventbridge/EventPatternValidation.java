package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What EventBridge refuses in an event pattern. The grammar is that of AWS's open source event-ruler
 * (https://github.com/aws/event-ruler), whose reasons EventBridge answers with, and so is the place each one names:
 * where the reader of the text stands when it finds the mistake.
 */
final class EventPatternValidation {

    private static final Logger LOG = Logger.getLogger(EventPatternValidation.class);

    static final String OR = "$or";

    private static final int MAX_RULE_PATTERN_LENGTH = 2048;
    private static final int MAX_COMBINATIONS = 1000;
    private static final String ONE_KEY = "Only one key allowed in match expression";
    private static final String TOO_MANY_ELEMENTS = "Too many elements in numeric expression";
    private static final String IGNORE_CASE_TEXT = "equals-ignore-case match pattern must be a string";
    private static final String AFFIX_TEXT = "prefix/suffix match pattern must be a string";
    private static final String WILDCARD_TEXT = "wildcard match pattern must be a string";
    private static final String INCOMPARABLE = "Cannot compare number : ";
    private static final int MAX_IP_ADDRESS_LENGTH = 45;
    private static final Pattern IPV4 = Pattern.compile("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+");
    private static final Pattern IPV6 = Pattern.compile("[0-9a-fA-F:]*:[0-9a-fA-F:]*");

    /** Names a branch of {@code $or} can't have, so that a field called {@code $or} with a filter stays one. */
    private static final Set<String> RESERVED_IN_OR = Set.of("exactly", "equals-ignore-case", "prefix", "suffix",
            "anything-but", "exists", "wildcard", "numeric", "cidr", "=", "<", "<=", ">", ">=", "regex",
            "not-wildcard", "not-equals-ignore-case", "date-after", "date-on-or-after", "date-before",
            "date-on-or-before", "in-date-range", "ip-address-in-range", "ip-address-not-in-range");

    // AWS's refusal quotes the pattern, which Jackson gives only when asked
    private static final ObjectReader READER = new ObjectMapper().reader()
            .with(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION);

    private final JsonParser parser;
    private final boolean orIsARelationship;

    private EventPatternValidation(JsonParser parser, boolean orIsARelationship) {
        this.parser = parser;
        this.orIsARelationship = orIsARelationship;
    }

    /** Refuses {@code pattern} as TestEventPattern, CreateArchive and UpdateArchive do. */
    static void require(String pattern) {
        read(pattern, true);
    }

    /**
     * Refuses {@code pattern} as PutRule does. A pattern the grammar with {@code $or} refuses is read once more by the
     * one before it, where {@code $or} is a field like any other: what that one takes is a rule, and what it refuses
     * is refused with its reason.
     */
    static void requireOfRule(String ruleName, String pattern) {
        if (pattern.length() > MAX_RULE_PATTERN_LENGTH) {
            throw new AwsException("InvalidEventPatternException", "Parameter EventPattern for rule " + ruleName
                    + " exceeds limit of " + MAX_RULE_PATTERN_LENGTH + ".", 400);
        }
        try {
            read(pattern, true);
        } catch (AwsException refused) {
            read(pattern, false);
        }
    }

    /** Whether the {@code $or} of an accepted pattern joins its branches, and is not the name of a field. */
    static boolean isOrRelationship(JsonNode or) {
        if (or == null || !or.isArray() || or.isEmpty()) {
            return false;
        }
        for (JsonNode branch : or) {
            if (!branch.isObject() || branch.propertyNames().stream().anyMatch(RESERVED_IN_OR::contains)) {
                return false;
            }
        }
        return true;
    }

    /** Whether an event's {@code text} is an IP address, which is what a {@code cidr} filter looks at. */
    static boolean isIpAddress(String text) {
        if (text.length() > MAX_IP_ADDRESS_LENGTH || !hasAddressForm(text)) {
            return false;
        }
        try {
            InetAddress.ofLiteral(text);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static boolean hasAddressForm(String text) {
        return IPV4.matcher(text).matches() || IPV6.matcher(text).matches();
    }

    private static void read(String pattern, boolean orIsARelationship) {
        try (JsonParser parser = READER.createParser(pattern)) {
            new EventPatternValidation(parser, orIsARelationship).readPattern();
        } catch (JacksonException e) {
            // AWS's version of the parser says field where this one says property
            throw refusalWithoutPlace(e.getOriginalMessage().replace("start property name", "start field name")
                    .replace("separate property name", "separate field name") + "\n at " + e.getLocation());
        }
    }

    private void readPattern() {
        if (parser.nextToken() != JsonToken.START_OBJECT) {
            throw refusal("Filter is not an object");
        }
        long combinations = readFields(1, false);
        if (parser.nextToken() != null) {
            throw refusal("Filter must be a single JSON object; found content after it");
        }
        if (combinations > MAX_COMBINATIONS) {
            throw refusalWithoutPlace("Or operator is producing over " + MAX_COMBINATIONS + " rule combinations");
        }
    }

    /** Reads an object's fields; gives how many rules without {@code $or} the {@code combinations} so far become. */
    private long readFields(long combinations, boolean insideOr) {
        long total = combinations;
        boolean empty = true;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            empty = false;
            String field = parser.currentName();
            if (orIsARelationship && OR.equals(field)) {
                total = readOr(total);
                continue;
            }
            if (insideOr && RESERVED_IN_OR.contains(field)) {
                throw refusal(field + " is Ruler reserved fieldName which cannot be used inside " + OR + ".");
            }
            JsonToken value = parser.nextToken();
            if (value == JsonToken.START_OBJECT) {
                total = readFields(total, insideOr);
            } else if (value == JsonToken.START_ARRAY) {
                readFilters();
            } else {
                throw refusal("\"" + field + "\" must be an object or an array");
            }
        }
        if (empty) {
            throw refusal("Empty objects are not allowed");
        }
        return total;
    }

    private long readOr(long combinations) {
        if (parser.nextToken() != JsonToken.START_ARRAY) {
            throw refusal("It must be an Array followed with " + OR + ".");
        }
        long total = 0;
        int branches = 0;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token != JsonToken.START_OBJECT) {
                throw refusal("Only JSON object is allowed in array of " + OR + " relationship.");
            }
            branches++;
            // held just over the limit, so that no nesting makes it overflow
            total = Math.min(MAX_COMBINATIONS + 1L, total + readFields(combinations, true));
        }
        if (branches < 2) {
            throw refusal("There must have at least 2 Objects in " + OR + " relationship.");
        }
        return total;
    }

    private void readFilters() {
        boolean empty = true;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            empty = false;
            if (token == JsonToken.START_OBJECT) {
                readFilter();
            } else if (token == JsonToken.START_ARRAY) {
                throw refusal("Match value must be String, number, true, false, or null");
            }
        }
        if (empty) {
            throw refusal("Empty arrays are not allowed");
        }
    }

    private void readFilter() {
        String operator = readOperator("Match expression name not found");
        switch (operator) {
            case "exactly" -> requireText("exact match pattern must be a string");
            case "prefix", "suffix" -> readAffix(operator);
            case "equals-ignore-case" -> requireText(IGNORE_CASE_TEXT);
            case "wildcard" -> {
                requireText(WILDCARD_TEXT);
                requireWildcard(parser.getString());
            }
            case "cidr" -> {
                requireText("prefix match pattern must be a string");
                requireCidr(parser.getString());
            }
            case "exists" -> {
                if (!parser.nextToken().isBoolean()) {
                    throw refusal("exists match pattern must be either true or false.");
                }
            }
            case "numeric" -> {
                if (parser.nextToken() != JsonToken.START_ARRAY) {
                    throw refusal("Value of numeric must be an array.");
                }
                readNumeric();
                requireEnd(TOO_MANY_ELEMENTS);
                return;
            }
            case "anything-but" -> {
                readAnythingBut();
                return;
            }
            default -> throw refusal("Unrecognized match type " + operator);
        }
        requireEnd(ONE_KEY);
    }

    /** A {@code prefix} or {@code suffix} takes a text, or an object with one under {@code equals-ignore-case}. */
    private void readAffix(String operator) {
        JsonToken value = parser.nextToken();
        if (value == JsonToken.VALUE_STRING) {
            return;
        }
        if (value != JsonToken.START_OBJECT) {
            throw refusal(operator + " match pattern must be a string");
        }
        String inner = readOperator(("prefix".equals(operator) ? "Prefix" : "Suffix") + " expression name not found");
        if (!"equals-ignore-case".equals(inner)) {
            throw refusal("Unsupported " + operator + " pattern: " + inner);
        }
        requireText(IGNORE_CASE_TEXT);
        requireEnd(ONE_KEY);
    }

    private void readAnythingBut() {
        JsonToken value = parser.nextToken();
        if (value != JsonToken.START_OBJECT) {
            requireListOrValue(value);
            if (value == JsonToken.START_ARRAY) {
                readExcludedValues();
            } else if (value.isNumeric()) {
                String number = parser.getString();
                if (!isComparable(number)) {
                    throw refusalWithoutPlace(INCOMPARABLE + number);
                }
            }
            requireEnd(TOO_MANY_ELEMENTS);
            return;
        }
        String operator = readOperator("Anything-But expression name not found");
        boolean affix = "prefix".equals(operator) || "suffix".equals(operator);
        boolean wildcard = orIsARelationship && "wildcard".equals(operator);
        if (!affix && !wildcard && !"equals-ignore-case".equals(operator)) {
            throw refusal("Unsupported anything-but pattern: " + operator);
        }
        value = parser.nextToken();
        String wrongType = affix ? AFFIX_TEXT : wildcard ? WILDCARD_TEXT
                : "Inside anything-but/" + (orIsARelationship ? "equals-" : "")
                        + "ignore-case list, number|start|null|boolean is not supported.";
        if (affix && !orIsARelationship) {
            if (value != JsonToken.VALUE_STRING) {
                throw refusal(wrongType);
            }
        } else {
            requireListOrValue(value);
        }
        if (value == JsonToken.START_ARRAY) {
            readExcludedTexts(affix, wildcard, wrongType);
        } else if (value != JsonToken.VALUE_STRING) {
            throw refusal(wrongType);
        } else {
            requireExcludedText(parser.getString(), affix, wildcard);
        }
        String unfinished = affix && !orIsARelationship ? ONE_KEY : TOO_MANY_ELEMENTS;
        requireEnd(unfinished);
        requireEnd(unfinished);
    }

    private void requireListOrValue(JsonToken value) {
        if (value != JsonToken.START_ARRAY && value != JsonToken.VALUE_STRING && !value.isNumeric()) {
            throw refusal("Value of anything-but must be an array or single string/number value.");
        }
    }

    private void readExcludedValues() {
        boolean numbers = false;
        boolean texts = false;
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token == JsonToken.VALUE_STRING) {
                texts = true;
            } else if (token.isNumeric()) {
                numbers = true;
                requireComparable(parser.getString());
            } else {
                throw refusalInList("Inside anything but list, start|null|boolean is not supported.");
            }
        }
        if (numbers == texts) {
            throw refusal("Inside anything but list, either all values are number or string, "
                    + "mixed type is not supported");
        }
    }

    private void readExcludedTexts(boolean affix, boolean wildcard, String wrongType) {
        Set<String> wildcards = new HashSet<>();
        for (JsonToken token = parser.nextToken(); token != JsonToken.END_ARRAY; token = parser.nextToken()) {
            if (token != JsonToken.VALUE_STRING) {
                throw refusalInList(wrongType);
            }
            String text = parser.getString();
            if (affix && text.isEmpty()) {
                throw refusalInList("Null prefix/suffix not allowed");
            }
            if (wildcard) {
                wildcards.add(text);
            }
        }
        wildcards.forEach(this::requireWildcard);
    }

    private void requireExcludedText(String text, boolean affix, boolean wildcard) {
        if (affix && text.isEmpty()) {
            throw refusal("Null prefix/suffix not allowed");
        }
        if (wildcard) {
            requireWildcard(text);
        }
    }

    private void readNumeric() {
        if (parser.nextToken() != JsonToken.VALUE_STRING) {
            throw refusal("Invalid member in numeric match: " + parser.getString());
        }
        String operator = parser.getString();
        JsonToken operand = parser.nextToken();
        if (!Set.of("=", "<", "<=", ">", ">=").contains(operator)) {
            throw refusal("Unrecognized numeric range operator: " + operator);
        }
        if (!operand.isNumeric()) {
            throw refusal("Value of " + ("=".equals(operator) ? "equals" : operator) + " must be numeric");
        }
        String bottom = parser.getString();
        JsonToken next = parser.nextToken();
        if (next == JsonToken.END_ARRAY) {
            requireComparable(bottom);
            return;
        }
        if (!operator.startsWith(">")) {
            throw refusal(TOO_MANY_ELEMENTS);
        }
        if (next != JsonToken.VALUE_STRING) {
            throw refusal("Bad value in numeric range: " + parser.getString());
        }
        String upper = parser.getString();
        if (!"<".equals(upper) && !"<=".equals(upper)) {
            throw refusal("Bad numeric range operator: " + upper);
        }
        if (!parser.nextToken().isNumeric()) {
            throw refusal("Value of " + upper + " must be numeric");
        }
        String top = parser.getString();
        if (parser.nextToken() != JsonToken.END_ARRAY) {
            throw refusal("Too many terms in numeric range expression");
        }
        requireComparable(bottom);
        requireComparable(top);
        if (new BigDecimal(bottom).compareTo(new BigDecimal(top)) >= 0) {
            throw refusal("Bottom must be less than top");
        }
    }

    private void requireComparable(String number) {
        if (!isComparable(number)) {
            throw refusal(INCOMPARABLE + number);
        }
    }

    /** Whether a double holds the number, so that its shortest decimal form is the number again. */
    private static boolean isComparable(String number) {
        try {
            BigDecimal decimal = new BigDecimal(number);
            double nearest = decimal.doubleValue();
            return !Double.isInfinite(nearest) && BigDecimal.valueOf(nearest).compareTo(decimal) == 0;
        } catch (NumberFormatException e) {
            LOG.debugv("The exponent of a number in an event pattern is out of range: {0}", e.getMessage());
            return false;
        }
    }

    /** Counts positions from the opening quote, as the reason does. */
    private void requireWildcard(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char next = i + 1 < text.length() ? text.charAt(i + 1) : '"';
            if (c == '*' && next == '*') {
                throw refusal("Consecutive wildcard characters at pos " + bytePosition(text, i));
            }
            if (c == '\\') {
                if (next != '*' && next != '\\') {
                    throw refusal("Invalid escape character at pos " + bytePosition(text, i));
                }
                i++;
            }
        }
    }

    private static int bytePosition(String text, int index) {
        return 1 + text.substring(0, index).getBytes(StandardCharsets.UTF_8).length;
    }

    private static void requireCidr(String cidr) {
        String[] parts = cidr.split("/");
        if (parts.length != 2) {
            throw refusalWithoutPlace("Malformed CIDR, one '/' required");
        }
        int mask;
        try {
            mask = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            throw refusalWithoutPlace("Malformed CIDR, mask bits must be an integer");
        }
        if (mask < 0) {
            throw refusalWithoutPlace("Malformed CIDR, mask bits must not be negative");
        }
        if (!hasAddressForm(parts[0])) {
            throw refusalWithoutPlace("Nonstandard IP address: " + parts[0]);
        }
        int width;
        try {
            width = InetAddress.ofLiteral(parts[0]).getAddress().length * Byte.SIZE;
        } catch (IllegalArgumentException e) {
            throw refusalWithoutPlace("Invalid IP address: " + parts[0]);
        }
        if (mask >= width) {
            throw refusalWithoutPlace((width == 32 ? "IPv4" : "IPv6") + " mask bits must be < " + width);
        }
    }

    private String readOperator(String missing) {
        if (parser.nextToken() != JsonToken.PROPERTY_NAME) {
            throw refusal(missing);
        }
        return parser.currentName();
    }

    private void requireText(String wrongType) {
        if (parser.nextToken() != JsonToken.VALUE_STRING) {
            throw refusal(wrongType);
        }
    }

    private void requireEnd(String more) {
        if (parser.nextToken() != JsonToken.END_OBJECT) {
            throw refusal(more);
        }
    }

    private AwsException refusal(String reason) {
        return refusalWithoutPlace(reason + place());
    }

    /** Within a list the place is named twice. */
    private AwsException refusalInList(String reason) {
        return refusal(reason + place());
    }

    private String place() {
        return "\n at " + parser.currentLocation();
    }

    private static AwsException refusalWithoutPlace(String reason) {
        return new AwsException("InvalidEventPatternException", "Event pattern is not valid. Reason: " + reason, 400);
    }
}
