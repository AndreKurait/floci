package io.floci.aws.services.iam;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads the entries of a {@code Deny} that the policy grammar has no place for: a number, such as an account ID without
 * its quotes, and a list inside a list. A policy evaluator passes over such an entry, which in an {@code Allow} grants
 * nothing, but in a {@code Deny} would let in the caller it names. No service should store one, yet not all refuse it.
 */
public final class DenyStatements {

    private DenyStatements() {
    }

    /**
     * The statement, or list of statements, with these entries of each {@code Deny} as strings of one flat list. A
     * {@code Deny} in a list inside the list follows at the end, so that every other statement keeps its position.
     */
    public static JsonNode readable(JsonNode statements) {
        return readable(statements, false);
    }

    /**
     * The same for a trust policy, but with each {@code NotAction} as it is written: one that names no action by a
     * string leaves no action out there, so its {@code Deny} covers them all, and reading more names would deny less.
     */
    static JsonNode readableTrust(JsonNode statements) {
        return readable(statements, true);
    }

    private static JsonNode readable(JsonNode statements, boolean trust) {
        if (statements.isArray()) {
            ArrayNode read = JsonNodeFactory.instance.arrayNode();
            List<JsonNode> inner = new ArrayList<>();
            for (JsonNode statement : statements) {
                JsonNode value = readable(statement, trust);
                read.add(value);
                if (value.isArray()) {
                    value.valueStream().filter(DenyStatements::isDeny).forEach(inner::add);
                }
            }
            return read.addAll(inner);
        }
        if (!isDeny(statements)) {
            return statements;
        }
        ObjectNode read = JsonNodeFactory.instance.objectNode();
        statements.properties().forEach(element -> {
            JsonNode value = element.getValue();
            read.set(element.getKey(), switch (element.getKey()) {
                case "Principal", "Action", "Resource" -> strings(value);
                // One more name here denies less, so only where there is none, which would deny nobody.
                case "NotPrincipal", "NotAction", "NotResource" -> namesAny(value)
                        || trust && "NotAction".equals(element.getKey()) ? value : strings(value);
                case "Condition" -> condition(value);
                default -> value;
            });
        });
        return read;
    }

    private static boolean isDeny(JsonNode statement) {
        return statement.isObject() && "Deny".equalsIgnoreCase(JsonNodes.asText(statement.path("Effect")));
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
