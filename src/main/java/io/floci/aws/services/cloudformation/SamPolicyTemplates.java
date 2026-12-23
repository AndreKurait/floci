package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * The AWS SAM policy templates, each a list of statements in which a {@code Ref} to anything but a pseudo parameter
 * stands for a parameter of the template. The statements are those of the "AWS SAM policy template list" in the AWS SAM
 * Developer Guide, and SAM's own for the three templates that page leaves out: {@code KMSEncryptPolicy_v2},
 * {@code StepFunctionsCallbackPolicy} and {@code StepFunctionsExecutionPolicy_v2}.
 */
final class SamPolicyTemplates {

    private static final String RESOURCE_NAME = "cloudformation/sam-policy-templates.json";
    private static final Map<String, JsonNode> STATEMENTS = load();

    private SamPolicyTemplates() {
    }

    static boolean has(String name) {
        return STATEMENTS.containsKey(name);
    }

    /** The policy document that template {@code name} gives for the values of its parameters. */
    static ObjectNode document(String resourceId, String name, JsonNode values) {
        if (!values.isObject()) {
            throw SamTransformProcessor.invalidResource(resourceId,
                    "Must specify valid parameter values for policy template '" + name + "'");
        }
        Set<String> missing = new TreeSet<>();
        ObjectNode document = JsonNodeFactory.instance.objectNode();
        document.set("Statement", fill(STATEMENTS.get(name), values, missing));
        if (!missing.isEmpty()) {
            throw SamTransformProcessor.invalidResource(resourceId, "Following required parameters of policy template '"
                    + name + "' don't have values: " + missing);
        }
        return document;
    }

    private static JsonNode fill(JsonNode node, JsonNode values, Set<String> missing) {
        if (node.isArray()) {
            ArrayNode filled = JsonNodeFactory.instance.arrayNode();
            node.forEach(item -> filled.add(fill(item, values, missing)));
            return filled;
        }
        if (!node.isObject()) {
            return node;
        }
        String parameter = JsonNodes.asText(node.path("Ref"), "");
        if (!parameter.isEmpty() && !parameter.startsWith("AWS::")) {
            if (!values.hasNonNull(parameter)) {
                missing.add(parameter);
            }
            return values.path(parameter).deepCopy();
        }
        ObjectNode filled = JsonNodeFactory.instance.objectNode();
        node.properties().forEach(field -> filled.set(field.getKey(), fill(field.getValue(), values, missing)));
        return filled;
    }

    private static Map<String, JsonNode> load() {
        try (InputStream in = SamPolicyTemplates.class.getClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException("Resource not found on the classpath: " + RESOURCE_NAME);
            }
            return JacksonConfig.jsonMapper().readValue(in, new TypeReference<Map<String, JsonNode>>() {});
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read " + RESOURCE_NAME, e);
        }
    }
}
