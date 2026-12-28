package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The tag keys CloudFormation itself is giving a resource, which a service takes although nobody else may use them: "The
 * aws: prefix is reserved for AWS use"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html">CloudFormation
 * resource tagging</a>).
 *
 * <p>A stack makes its resources through the same service methods as a request does, on the thread that is writing the
 * resource. The keys are let through on that thread and for that long, each as it is written, so neither a request nor
 * a template can give a resource a tag that would pass for CloudFormation's.
 */
public final class SystemTags {

    private static final ThreadLocal<Set<String>> GIVEN = new ThreadLocal<>();

    private SystemTags() {
    }

    /** Runs {@code write}, during which CloudFormation gives tags with {@code keys}. */
    public static void during(Set<String> keys, Runnable write) {
        during(keys, () -> {
            write.run();
            return null;
        });
    }

    /** As above, for a write that has a result. */
    public static <T> T during(Set<String> keys, Supplier<T> write) {
        Set<String> before = GIVEN.get();
        GIVEN.set(Set.copyOf(keys));
        try {
            return write.get();
        } finally {
            if (before == null) {
                GIVEN.remove();
            } else {
                GIVEN.set(before);
            }
        }
    }

    /** Whether it is CloudFormation that gives the tag with {@code key}. */
    public static boolean given(String key) {
        Set<String> given = GIVEN.get();
        return given != null && key != null && given.contains(key);
    }

    /** How many of {@code tags}, an object with the keys for members or a list with an entry for each, it gives. */
    public static int givenIn(JsonNode tags) {
        if (GIVEN.get() == null) {
            return 0;
        }
        return (int) (tags.isObject() ? tags.propertyNames().stream().filter(SystemTags::given)
                : tags.valueStream().filter(SystemTags::isGiven)).count();
    }

    private static boolean isGiven(JsonNode tag) {
        return given(JsonNodes.asText(tag.path("Key"), null)) || given(JsonNodes.asText(tag.path("key"), null));
    }

    /**
     * {@code request} without the tags CloudFormation gives, an entry with the key in a list or a member called so, and
     * without what they leave empty: with what somebody has to be allowed to give. The node itself is not changed.
     */
    public static JsonNode without(JsonNode request) {
        return GIVEN.get() == null || request == null ? request : others(request);
    }

    /** Whether the request {@code operation} with {@code body} gives tags, and only such as CloudFormation gives. */
    public static boolean only(String operation, JsonNode body) {
        return GIVEN.get() != null && operation.contains("Tag") && without(body).size() < body.size();
    }

    /**
     * How many of {@code tags} count towards what a resource may have: "Tags with this prefix don't count toward the
     * number of tags per resource", says the same page.
     */
    public static int counted(Map<?, ?> tags) {
        return counted(tags.keySet());
    }

    /** As above, of a JSON object with the keys for members or a list with an entry for each tag. */
    public static int counted(JsonNode tags) {
        return counted(tags.isObject() ? tags.propertyNames() : tags.valueStream()
                .map(tag -> JsonNodes.asText(tag.path("Key"), JsonNodes.asText(tag.path("key"), null))).toList());
    }

    /** How many of the tags with {@code keys} count. */
    public static int counted(Collection<?> keys) {
        return (int) keys.stream().filter(key -> !isSystem(key)).count();
    }

    /** Whether {@code key} is one only AWS may give, in any letter case. */
    public static boolean isSystem(Object key) {
        return key instanceof String text && ReservedTagKeys.isReserved(text);
    }

    private static JsonNode others(JsonNode node) {
        if (node instanceof ArrayNode list) {
            ArrayNode others = list.arrayNode();
            list.forEach(item -> {
                if (!isGiven(item)) {
                    others.add(others(item));
                }
            });
            return others;
        }
        if (node instanceof ObjectNode object) {
            ObjectNode others = object.objectNode();
            object.properties().forEach(member -> {
                JsonNode value = others(member.getValue());
                if (!given(member.getKey()) && (!value.isContainer() || !value.isEmpty() || member.getValue().isEmpty())) {
                    others.set(member.getKey(), value);
                }
            });
            return others;
        }
        return node;
    }
}
