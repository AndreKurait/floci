package io.floci.aws.services.cloudformation.model;

import io.floci.aws.core.common.JsonNodes;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;

/**
 * What a stack's template says of itself, literal strings all.
 *
 * @param source      the template text they are read from
 * @param description the template's Description, null without one
 * @param outputs     the Description of each output that has one, by the output's key
 */
@RegisterForReflection
public record StackDescriptions(String source, String description, Map<String, String> outputs) {

    /** For a stack without a template, or with one that cannot be read. */
    public static StackDescriptions none(String source) {
        return new StackDescriptions(source, null, Map.of());
    }

    public static StackDescriptions of(String source, JsonNode template) {
        Map<String, String> outputs = new HashMap<>();
        template.path("Outputs").properties().forEach(output -> {
            String description = text(output.getValue().path("Description"));
            if (description != null) {
                outputs.put(output.getKey(), description);
            }
        });
        return new StackDescriptions(source, text(template.path("Description")), Map.copyOf(outputs));
    }

    private static String text(JsonNode description) {
        return description.isValueNode() && !description.isNull() ? JsonNodes.asText(description) : null;
    }
}
