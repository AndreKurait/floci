package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.POJONode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Jackson 2's lenient {@link JsonNode} accessors, for code that reads AWS input with them.
 *
 * <p>Jackson 3 throws where Jackson 2 coerced: {@code asString()} on an object or array,
 * {@code stringValue()} on a value that is not a string, and {@code intValue()}, {@code longValue()},
 * {@code doubleValue()}, {@code decimalValue()} and {@code booleanValue()} on a value of another type. Request parsing and
 * the document engines (Step Functions, CloudFormation, EventBridge, API Gateway mapping templates) were
 * written against the Jackson 2 results, so a client sending the wrong type gets the same answer as
 * before instead of an internal error.
 *
 * <p>A JSON {@code null} is where the two readers of text part. In a request it is a member left out: AWS's
 * protocols have a server drop it (Smithy's protocol tests, "Null structure values are dropped"), so
 * {@link #asText(JsonNode)} reads it as it reads a missing one. In a document that a customer writes, such as an
 * event, a state's input or a function's answer, null is a value, and {@link #documentText(JsonNode)} gives its text.
 */
public final class JsonNodes {

    private JsonNodes() {
    }

    /**
     * A request member's text: a scalar's text, {@code ""} for a JSON null as for a missing node, and for an object
     * or an array.
     */
    public static String asText(JsonNode node) {
        return asText(node, "");
    }

    /**
     * Jackson 2's {@code asText()}, for a value inside a document: a scalar's text, {@code "null"} for a JSON null,
     * {@code ""} for a missing node, an object or an array.
     */
    public static String documentText(JsonNode node) {
        if (node.isNull()) {
            return "null";
        }
        if (node instanceof POJONode pojo) {
            Object value = pojo.getPojo();
            return value == null ? "null" : value.toString();
        }
        return node.asString("");
    }

    /**
     * Jackson 2's {@code asText(String)}: {@code defaultValue} for a JSON null or a missing node,
     * the value's text otherwise.
     */
    public static String asText(JsonNode node, String defaultValue) {
        if (node.isNull() || node.isMissingNode()) {
            return defaultValue;
        }
        return documentText(node);
    }

    /**
     * {@code request} without the members that are null, its own and those of the structures in it, which is how a
     * server reads them. A null in a list stays, and so does one in a map, whose members are values: {@code maps} names
     * the members, at any depth, that are maps. Not for a request that holds a document, whose nulls are values too.
     */
    public static JsonNode dropNulls(JsonNode request, String... maps) {
        dropNulls(request, Set.of(maps), false);
        return request;
    }

    private static void dropNulls(JsonNode node, Set<String> maps, boolean map) {
        if (!(node instanceof ObjectNode object)) {
            node.forEach(item -> dropNulls(item, maps, false));
            return;
        }
        if (!map) {
            object.properties().removeIf(member -> member.getValue().isNull());
        }
        // The keys of a map are the caller's own words, so one of them names no map.
        object.properties().forEach(
                member -> dropNulls(member.getValue(), maps, !map && maps.contains(member.getKey())));
    }

    /**
     * The members of the request {@code body} as {@code mapper} reads them, without its own that are null, which is how a
     * server reads them. The nulls of a member stay: it may be a map or a document, whose nulls are values.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> members(ObjectMapper mapper, String body) {
        Map<String, Object> members = mapper.readValue(body, Map.class);
        if (members != null) {
            members.values().removeIf(Objects::isNull);
        }
        return members;
    }

    /** {@link #members(ObjectMapper, String)} of a {@code request} that is parsed already. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> members(ObjectMapper mapper, JsonNode request) {
        Map<String, Object> members = mapper.convertValue(request, Map.class);
        members.values().removeIf(Objects::isNull);
        return members;
    }

    /** The {@link #asText(JsonNode)} of each element of {@code list}, none for a scalar, a null or a missing node. */
    public static List<String> asTexts(JsonNode list) {
        List<String> texts = new ArrayList<>();
        for (JsonNode item : list) {
            texts.add(asText(item));
        }
        return texts;
    }

    /**
     * The strings {@code node} holds: its text for a string, the text of each element that is a string for an array,
     * none for anything else, a null node among them. A mutable list.
     */
    public static List<String> strings(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node == null) {
            return values;
        }
        if (node.isString()) {
            values.add(asText(node));
        } else if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isString()) {
                    values.add(asText(item));
                }
            }
        }
        return values;
    }

    /** The {@link #asText(JsonNode)} of each member of {@code object}, in its order, none for any other node. */
    public static Map<String, String> asTextMap(JsonNode object) {
        Map<String, String> texts = new LinkedHashMap<>();
        object.properties().forEach(member -> texts.put(member.getKey(), asText(member.getValue())));
        return texts;
    }

    /**
     * A copy of {@code node} without the null members of the objects in it, which is how a server of AWS's JSON
     * protocols reads a structure: "Null structure values are dropped" (Smithy's protocol tests). A null in a list stays.
     */
    public static JsonNode withoutNulls(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode kept = object.objectNode();
            object.properties().forEach(member -> {
                if (!member.getValue().isNull()) {
                    kept.set(member.getKey(), withoutNulls(member.getValue()));
                }
            });
            return kept;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode kept = array.arrayNode();
            array.forEach(item -> kept.add(withoutNulls(item)));
            return kept;
        }
        return node;
    }

    /** Puts {@code value} in {@code node} as {@code member}, or nothing when it is null. */
    public static void putIfPresent(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }

    /** Jackson 2's {@code intValue()}: a number cast to {@code int}, {@code 0} for anything else. */
    public static int intValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().intValue() : 0;
    }

    /** Jackson 2's {@code longValue()}: a number cast to {@code long}, {@code 0} for anything else. */
    public static long longValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().longValue() : 0L;
    }

    /**
     * Jackson 2's {@code canConvertToInt()}: a number within the {@code int} range, a fraction included
     * (Jackson 3 also requires no fractional part).
     */
    public static boolean canConvertToInt(JsonNode node) {
        if (!node.isNumber()) {
            return false;
        }
        if (node.isFloatingPointNumber() && !node.isBigDecimal()) {
            double value = node.doubleValue();
            return value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE;
        }
        return node.decimalValue().compareTo(BigDecimal.valueOf(Integer.MIN_VALUE)) >= 0
                && node.decimalValue().compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) <= 0;
    }

    /** As {@link #canConvertToInt(JsonNode)}, for the {@code long} range. */
    public static boolean canConvertToLong(JsonNode node) {
        if (!node.isNumber()) {
            return false;
        }
        if (node.isFloatingPointNumber() && !node.isBigDecimal()) {
            double value = node.doubleValue();
            return value >= Long.MIN_VALUE && value <= Long.MAX_VALUE;
        }
        return node.decimalValue().compareTo(BigDecimal.valueOf(Long.MIN_VALUE)) >= 0
                && node.decimalValue().compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) <= 0;
    }

    /** Jackson 2's {@code doubleValue()}: a number as a {@code double}, {@code 0.0} for anything else. */
    public static double doubleValue(JsonNode node) {
        return node.isNumber() ? node.numberValue().doubleValue() : 0.0;
    }

    /** Jackson 2's {@code decimalValue()}: a number as a {@code BigDecimal}, zero for anything else. */
    public static BigDecimal decimalValue(JsonNode node) {
        return node.isNumber() ? node.decimalValue() : BigDecimal.ZERO;
    }

    /**
     * Jackson 2's {@code asInt(int)}: a number cast to {@code int} (an out-of-range one truncated, not refused), a
     * string parsed as Jackson 2 parsed it, {@code 1}/{@code 0} for a boolean, {@code defaultValue} otherwise.
     */
    public static int asInt(JsonNode node, int defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().intValue();
        }
        if (node.isString()) {
            return parseAsInt(node.stringValue(), defaultValue);
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1 : 0;
        }
        if (node instanceof POJONode pojo && pojo.getPojo() instanceof Number number) {
            return number.intValue();
        }
        return defaultValue;
    }

    /** Jackson 2's {@code asLong(long)}: as {@link #asInt(JsonNode, int)}, for {@code long}. */
    public static long asLong(JsonNode node, long defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().longValue();
        }
        if (node.isString()) {
            return parseAsLong(node.stringValue(), defaultValue);
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1L : 0L;
        }
        if (node instanceof POJONode pojo && pojo.getPojo() instanceof Number number) {
            return number.longValue();
        }
        return defaultValue;
    }

    /** Jackson 2's {@code asDouble(double)}: as {@link #asInt(JsonNode, int)}, for {@code double}. */
    public static double asDouble(JsonNode node, double defaultValue) {
        if (node.isNumber()) {
            return node.numberValue().doubleValue();
        }
        if (node.isString()) {
            String text = node.stringValue().trim();
            if (text.isEmpty()) {
                return defaultValue;
            }
            try {
                return Double.parseDouble(text);
            } catch (NumberFormatException ignored) {
                // Text that is not a number reads as the default, as in Jackson 2.
                return defaultValue;
            }
        }
        if (node.isBoolean()) {
            return node.booleanValue() ? 1.0 : 0.0;
        }
        if (node instanceof POJONode pojo && pojo.getPojo() instanceof Number number) {
            return number.doubleValue();
        }
        return defaultValue;
    }

    /**
     * Jackson 2's {@code asBoolean(boolean)}: a boolean, the trimmed strings {@code "true"} and {@code "false"}, an
     * {@code int} or {@code long} number other than zero, {@code defaultValue} otherwise.
     */
    public static boolean asBoolean(JsonNode node, boolean defaultValue) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isString()) {
            String text = node.stringValue().trim();
            if ("true".equals(text)) {
                return true;
            }
            return "false".equals(text) ? false : defaultValue;
        }
        if (node.isInt() || node.isLong()) {
            return node.longValue() != 0;
        }
        if (node instanceof POJONode pojo && pojo.getPojo() instanceof Boolean bool) {
            return bool;
        }
        return defaultValue;
    }

    // Jackson 2's NumberInput.parseAsInt / parseAsLong: digits parse exactly, anything else through a double.
    private static int parseAsInt(String text, int defaultValue) {
        String value = text.trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (value.charAt(0) == '+') {
            value = value.substring(1);
        }
        if (!isInteger(value)) {
            try {
                return (int) Double.parseDouble(value);
            } catch (NumberFormatException ignored) {
                // Text that is not a number reads as the default, as in Jackson 2.
                return defaultValue;
            }
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            // Text that is not a number reads as the default, as in Jackson 2.
            return defaultValue;
        }
    }

    private static long parseAsLong(String text, long defaultValue) {
        String value = text.trim();
        if (value.isEmpty()) {
            return defaultValue;
        }
        if (value.charAt(0) == '+') {
            value = value.substring(1);
        }
        if (!isInteger(value)) {
            try {
                return (long) Double.parseDouble(value);
            } catch (NumberFormatException ignored) {
                // Text that is not a number reads as the default, as in Jackson 2.
                return defaultValue;
            }
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            // Text that is not a number reads as the default, as in Jackson 2.
            return defaultValue;
        }
    }

    private static boolean isInteger(String value) {
        for (int i = value.startsWith("-") ? 1 : 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }
}
