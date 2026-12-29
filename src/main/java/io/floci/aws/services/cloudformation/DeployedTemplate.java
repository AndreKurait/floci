package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * The template a stack's resources are deployed from once an update failed and was not undone. The template of that
 * update has it only for the resources the update got through; the next update compares every other one with what it
 * was before, or it would find nothing left to do.
 */
final class DeployedTemplate {

    /** By logical ID the properties of failed updates that were not undone, which the resource may have still. */
    private static final String LEFT = "LeftProperties";

    private final CloudFormationTemplateEngine before;
    private final CloudFormationTemplateEngine now;

    private DeployedTemplate(CloudFormationTemplateEngine before, CloudFormationTemplateEngine now) {
        this.before = before;
        this.now = now;
    }

    /**
     * The template {@code attempted} with the resources the stack has. They read no parameter, mapping or condition,
     * as the stack may get other values before an operation reads them.
     *
     * @param updated   the {@link ComparedTemplate#definitions} of the failed update
     * @param previous  those of the one before it
     * @param deployed  the resources the stack has, each with whether the failed update got through it
     * @param before    resolves what a definition reads of other resources as the failed update found it
     * @param now       resolves the same as the update left it
     */
    static ObjectNode of(JsonNode attempted, JsonNode updated, JsonNode previous, Map<String, Boolean> deployed,
                       CloudFormationTemplateEngine before, CloudFormationTemplateEngine now) {
        DeployedTemplate values = new DeployedTemplate(before, now);
        ObjectNode template = attempted instanceof ObjectNode written ? written.deepCopy()
                : JsonNodeFactory.instance.objectNode();
        ObjectNode resources = template.putObject("Resources");
        deployed.forEach((logicalId, reached) -> {
            JsonNode definition = reached ? updated.get(logicalId) : previous.get(logicalId);
            if (definition != null) {
                resources.set(logicalId, reached ? definition : values.withMoved(definition));
                dropMissingDependencies(resources.get(logicalId), deployed.keySet());
            }
        });
        return template;
    }

    /** What {@link #leave} noted in {@code template}, by logical ID. */
    static JsonNode left(JsonNode template) {
        return template.path(LEFT);
    }

    /** Notes the properties that failed updates left with a resource. */
    static void leave(ObjectNode template, String logicalId, JsonNode properties) {
        template.withObjectProperty(LEFT).set(logicalId, properties);
    }

    /** The resource has them no more. */
    static void forgetLeft(JsonNode template, String logicalId) {
        if (left(template) instanceof ObjectNode noted) {
            noted.remove(logicalId);
        }
    }

    /**
     * {@code properties} with what the ones {@code left} have beside them, so an update can tell what it has to take
     * away. Where both have a value, or a list element of the same name, it is that of {@code properties}.
     */
    static JsonNode withLeft(JsonNode properties, JsonNode left) {
        if (left.isMissingNode()) {
            return properties;
        }
        if (properties == null || properties.isMissingNode() || properties.isNull()) {
            return left;
        }
        if (properties instanceof ArrayNode list && left.isArray()) {
            ArrayNode both = list.deepCopy();
            left.forEach(element -> {
                if (!hasElement(list, element)) {
                    both.add(element);
                }
            });
            return both;
        }
        if (properties instanceof ObjectNode object && left.isObject()
                && ComparedTemplate.intrinsicName(object) == null && ComparedTemplate.intrinsicName(left) == null) {
            ObjectNode both = object.deepCopy();
            left.properties().forEach(property ->
                    both.set(property.getKey(), withLeft(object.path(property.getKey()), property.getValue())));
            return both;
        }
        return properties;
    }

    private static boolean hasElement(ArrayNode list, JsonNode element) {
        Optional<Map.Entry<String, JsonNode>> name = element.properties().stream()
                .filter(property -> Set.of("Key", "Id").contains(property.getKey())
                        || property.getKey().endsWith("Name")).findFirst();
        for (JsonNode each : list) {
            if (each.equals(element)
                    || name.isPresent() && name.get().getValue().equals(each.get(name.get().getKey()))) {
                return true;
            }
        }
        return false;
    }

    /** Drops what names a resource the stack does not have, as one whose condition is false: this template has none. */
    private static void dropMissingDependencies(JsonNode definition, Set<String> logicalIds) {
        JsonNode dependsOn = definition.get("DependsOn");
        if (dependsOn != null && definition instanceof ObjectNode kept) {
            ArrayNode present = JsonNodeFactory.instance.arrayNode();
            (dependsOn.isArray() ? dependsOn : JsonNodeFactory.instance.arrayNode().add(dependsOn)).forEach(id -> {
                if (logicalIds.contains(JsonNodes.asText(id))) {
                    present.add(id);
                }
            });
            kept.set("DependsOn", present);
        }
    }

    /**
     * The definition with the value from before the update for each function whose value the update moved: a resource
     * that reads what another one returns still has the old value while the update did not reach it.
     */
    private JsonNode withMoved(JsonNode definition) {
        return withValues(definition, function -> {
            JsonNode old = before.resolveNodeAroundDynamicReferences(function);
            return old != null && old.equals(now.resolveNodeAroundDynamicReferences(function)) ? function : old;
        });
    }

    /** The definitions by logical ID, with the value that {@code values} gives each function that it can resolve. */
    static JsonNode withValues(JsonNode definitions, CloudFormationTemplateEngine values) {
        ObjectNode resolved = JsonNodeFactory.instance.objectNode();
        definitions.properties().forEach(definition -> resolved.set(definition.getKey(),
                withValues(definition.getValue(), values::resolveNodeAroundDynamicReferences)));
        return resolved;
    }

    /** @param value gives the value of a function, or null where only its arguments are to get theirs */
    private static JsonNode withValues(JsonNode node, UnaryOperator<JsonNode> value) {
        if (ComparedTemplate.intrinsicName(node) != null) {
            try {
                JsonNode resolved = value.apply(node);
                if (resolved != null) {
                    return resolved;
                }
            } catch (RuntimeException e) {
                return node;
            }
        }
        if (node.isArray()) {
            ArrayNode array = JsonNodeFactory.instance.arrayNode();
            node.forEach(element -> array.add(withValues(element, value)));
            return array;
        }
        if (!node.isObject()) {
            return node;
        }
        ObjectNode object = JsonNodeFactory.instance.objectNode();
        node.properties().iterator().forEachRemaining(field ->
                object.set(field.getKey(), withValues(field.getValue(), value)));
        return object;
    }
}
