package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * What a value given to a property that has an action of its own ({@link CfnHandlerRequests#writing}) asks of its
 * handler, as far as the value tells. Which requests a handler makes for a change is not published, so where the value
 * leaves open whether something is given or taken away, either will do.
 */
public final class CfnPropertyValues {

    private static final Set<String> OFF = Set.of("false", "disabled", "suspended", "inactive", "off", "none");
    private static final Set<String> ON = Set.of("true", "enabled", "active", "on");
    /** What the members are or end with that an entry of a list is known by. */
    private static final List<String> NAMING = List.of("name", "arn", "id", "key", "region");

    private CfnPropertyValues() {
    }

    /**
     * Whether a create with {@code value} has something to set: a list, or a structure that is more than switches, as
     * text too. A resource may have a switch or a plain value as it is made.
     */
    static boolean sets(JsonNode value) {
        JsonNode read = read(value);
        return read.isArray() && !read.isEmpty() || read.isObject() && !off(read)
                && read.valueStream().anyMatch(each -> !isSwitch(each));
    }

    /**
     * What changing a property from {@code prior} to {@code current} does, either null where it has no value.
     *
     * @return {@link Grant#DROP} where it takes something away, and {@link Grant#TAKE} where it may do so, or give
     *         something instead
     */
    public static List<Grant> change(JsonNode prior, JsonNode current) {
        if (prior != null && (says(prior, ON) && current != null && says(current, OFF)
                || prior.isArray() && !prior.isEmpty() && current == null)) {
            return List.of(Grant.DROP);
        }
        if (current == null || off(current)) {
            return List.of(Grant.TAKE);
        }
        if (prior == null) {
            return List.of(Grant.GIVE);
        }
        if (prior.isArray() && current.isArray()) {
            return entries(prior.valueStream().toList(), current.valueStream().toList());
        }
        boolean lessOnly = prior.isObject() && current.isObject() && current.properties().stream()
                .allMatch(member -> member.getValue().equals(prior.get(member.getKey())));
        return List.of(lessOnly ? Grant.TAKE : Grant.GIVE);
    }

    /**
     * An entry that is in both lists under another value is given again, and not dropped. Where nothing tells whether
     * it is the same one, only what gives it is known to be needed.
     */
    private static List<Grant> entries(List<JsonNode> before, List<JsonNode> after) {
        List<JsonNode> lost = before.stream().filter(entry -> !after.contains(entry)).toList();
        List<JsonNode> added = after.stream().filter(entry -> !before.contains(entry)).toList();
        if (lost.isEmpty()) {
            return List.of(Grant.GIVE);
        }
        if (added.isEmpty()) {
            return List.of(Grant.DROP);
        }
        boolean dropped = lost.stream().anyMatch(entry -> added.stream().noneMatch(other -> mayBe(entry, other)));
        return dropped ? List.of(Grant.GIVE, Grant.DROP) : List.of(Grant.GIVE);
    }

    /** Whether two entries may be one with another value, by the member that names them or, without one, any name. */
    private static boolean mayBe(JsonNode entry, JsonNode other) {
        if (!entry.isObject()) {
            return false;
        }
        Map<String, JsonNode> names = names(entry);
        return names.isEmpty() || names.entrySet().stream()
                .anyMatch(name -> name.getValue().equals(other.get(name.getKey())));
    }

    private static Map<String, JsonNode> names(JsonNode entry) {
        Map<String, JsonNode> names = entry.properties().stream().filter(member -> member.getValue().isString()
                        && NAMING.stream().anyMatch(member.getKey().toLowerCase(Locale.ROOT)::endsWith))
                .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
        Map<String, JsonNode> own = new LinkedHashMap<>(names);
        own.keySet().removeIf(name -> !NAMING.contains(name.toLowerCase(Locale.ROOT)));
        return own.isEmpty() ? names : own;
    }

    /** Whether the value switches the property off, one with members by one of them where none is on. */
    private static boolean off(JsonNode value) {
        return value.isObject() ? value.valueStream().anyMatch(each -> says(each, OFF))
                && value.valueStream().noneMatch(each -> says(each, ON)) : says(value, OFF);
    }

    private static boolean isSwitch(JsonNode value) {
        return says(value, OFF) || says(value, ON);
    }

    private static boolean says(JsonNode value, Set<String> words) {
        return value.isValueNode() && words.contains(value.asString("").toLowerCase(Locale.ROOT));
    }

    /** A structure given as text, as a policy may be, is what it says. */
    private static JsonNode read(JsonNode value) {
        String text = value.isString() ? value.stringValue().strip() : "";
        if (!text.startsWith("{") && !text.startsWith("[")) {
            return value;
        }
        try {
            return JacksonConfig.jsonMapper().readTree(text);
        } catch (JacksonException e) {
            return value;
        }
    }
}
