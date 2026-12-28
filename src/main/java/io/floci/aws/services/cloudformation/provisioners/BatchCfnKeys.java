package io.floci.aws.services.cloudformation.provisioners;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Turns the PascalCase member names of a Batch template property into the camelCase ones the Batch
 * API uses, for the nested structures a provisioner passes on whole.
 *
 * <p>The members named in {@link #VERBATIM_MAPS} hold names the template author chose (log driver
 * options, Kubernetes labels, resource limits, tags), so the keys under them are left exactly as written.
 */
final class BatchCfnKeys {
    private static final Set<String> VERBATIM_MAPS = Set.of(
            "Options", "Parameters", "Tags", "CapacityTags", "Limits", "Requests", "Labels", "Annotations");

    // Members whose API name is not the template name with its first letter lowered.
    private static final Map<String, String> IRREGULAR = Map.of(
            "S3FilesVolumeConfiguration", "s3filesVolumeConfiguration");

    private BatchCfnKeys() {
    }

    /** A copy of {@code node} with every member name converted, the verbatim maps aside. */
    static JsonNode camelCased(JsonNode node) {
        if (node instanceof ObjectNode object) {
            ObjectNode out = JsonNodeFactory.instance.objectNode();
            object.properties().forEach(entry -> {
                String name = entry.getKey();
                out.set(camelCase(name), VERBATIM_MAPS.contains(name) && entry.getValue().isObject()
                        ? entry.getValue() : camelCased(entry.getValue()));
            });
            return out;
        }
        if (node instanceof ArrayNode array) {
            ArrayNode out = JsonNodeFactory.instance.arrayNode();
            array.forEach(item -> out.add(camelCased(item)));
            return out;
        }
        return node;
    }

    /**
     * The name with its leading capitals lowered: one capital, a run of them before a lower-case
     * letter ({@code EFSVolume} becomes {@code efsVolume}), or the whole name when it is all capitals.
     */
    static String camelCase(String name) {
        String irregular = IRREGULAR.get(name);
        if (irregular != null) {
            return irregular;
        }
        int capitals = 0;
        while (capitals < name.length() && Character.isUpperCase(name.charAt(capitals))) {
            capitals++;
        }
        if (capitals == 0) {
            return name;
        }
        int lowered = capitals == name.length() || capitals == 1 ? capitals : capitals - 1;
        return name.substring(0, lowered).toLowerCase(Locale.ROOT) + name.substring(lowered);
    }
}
