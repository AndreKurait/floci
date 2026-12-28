package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.Map;

/**
 * The tags whose keys only AWS gives, such as those CloudFormation gives what a stack makes: "The aws: prefix is
 * reserved for AWS use"
 * (<a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-properties-resource-tags.html">CloudFormation
 * resource tagging</a>).
 */
public final class SystemTags {

    private SystemTags() {
    }

    /** Whether {@code key} is one only AWS may give, in any letter case. */
    public static boolean isSystem(Object key) {
        return key instanceof String text && ReservedTagKeys.isReserved(text);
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
}
