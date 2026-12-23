package io.floci.aws.services.iam;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;

/**
 * Reads the entries of a {@code Deny} that the policy grammar has no place for: a number, such as an account ID without
 * its quotes, and a list inside a list. A policy evaluator passes over such an entry, which in an {@code Allow} grants
 * nothing, but in a {@code Deny} would let in the caller it names. No service should store one, yet not all refuse it.
 */
public final class DenyStatements {

    private DenyStatements() {
    }

    /** The statement, or list of statements, with these entries of each {@code Deny} as strings of one flat list. */
    public static JsonNode readable(JsonNode statements) {
        if (statements.isArray()) {
            ArrayNode read = JsonNodeFactory.instance.arrayNode();
            statements.forEach(statement -> read.add(readable(statement)));
            return read;
        }
        if (!statements.isObject() || !"Deny".equalsIgnoreCase(JsonNodes.asText(statements.path("Effect")))) {
            return statements;
        }
        ObjectNode read = JsonNodeFactory.instance.objectNode();
        statements.properties().forEach(element -> {
            JsonNode value = element.getValue();
            read.set(element.getKey(), switch (element.getKey()) {
                case "Principal", "Action", "Resource" -> strings(value);
                // One more name here denies less, so only where there is none, which would deny nobody.
                case "NotPrincipal", "NotAction", "NotResource" -> namesAny(value) ? value : strings(value);
                case "Condition" -> condition(value);
                default -> value;
            });
        });
        return read;
    }

    private static JsonNode condition(JsonNode operators) {
        if (!operators.isObject()) {
            return operators;
        }
        ObjectNode read = JsonNodeFactory.instance.objectNode();
        // One more value for a negated operator denies less.
        operators.properties().forEach(operator -> read.set(operator.getKey(),
                operator.getKey().toLowerCase(Locale.ROOT).contains("not") ? operator.getValue()
                        : strings(operator.getValue())));
        return read;
    }

    /** The strings of an element, or of each member of one that is an object. */
    private static JsonNode strings(JsonNode node) {
        if (node.isNumber()) {
            return JsonNodeFactory.instance.stringNode(JsonNodes.asText(node));
        }
        if (node.isObject()) {
            ObjectNode read = JsonNodeFactory.instance.objectNode();
            node.properties().forEach(member -> read.set(member.getKey(), strings(member.getValue())));
            return read;
        }
        if (node.isArray()) {
            ArrayNode read = JsonNodeFactory.instance.arrayNode();
            node.forEach(entry -> {
                JsonNode value = strings(entry);
                if (value instanceof ArrayNode list) {
                    read.addAll(list);
                } else {
                    read.add(value);
                }
            });
            return read;
        }
        return node;
    }

    private static boolean namesAny(JsonNode node) {
        return node.isString() || (node.isArray() ? node.valueStream().anyMatch(JsonNode::isString)
                : node.isObject() && node.valueStream().anyMatch(DenyStatements::namesAny));
    }
}
