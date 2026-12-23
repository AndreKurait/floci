package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** Conditions for what a SAM template's conditional resources expand into, added to the template where needed. */
final class SamConditions {

    /** The most conditions {@code Fn::Or} takes. */
    private static final int MAX_OPERANDS = 10;

    private final ObjectMapper mapper;
    private final ObjectNode template;

    SamConditions(ObjectMapper mapper, ObjectNode template) {
        this.mapper = mapper;
        this.template = template;
    }

    /** The name of the resource's condition, or {@code null} for a resource without one. */
    static String of(JsonNode resource) {
        return JsonNodes.asText(resource.path("Condition"), null);
    }

    /** The condition that holds when both do. {@code null} is one that always holds. */
    String both(String first, String second) {
        if (first == null || first.equals(second)) {
            return second;
        }
        if (second == null) {
            return first;
        }
        String name = SamTransformProcessor.generatedConditionName(first + "AND" + second, first + "," + second);
        ObjectNode and = mapper.createObjectNode();
        and.putArray("Fn::And").add(reference(first)).add(reference(second));
        SamTransformProcessor.conditions(template).set(name, and);
        return name;
    }

    /** The condition that holds when {@code condition} does not. */
    String not(String condition) {
        String name = SamTransformProcessor.generatedConditionName("NOT" + condition, "NOT" + condition);
        ObjectNode not = mapper.createObjectNode();
        not.putArray("Fn::Not").add(reference(condition));
        SamTransformProcessor.conditions(template).set(name, not);
        return name;
    }

    /** The condition that holds when one of several does, called {@code name} unless there is only one. */
    String any(String name, List<String> conditions) {
        if (conditions.size() == 1) {
            return conditions.getFirst();
        }
        SamTransformProcessor.conditions(template).set(name,
                or(conditions.stream().<JsonNode>map(this::reference).toList()));
        return name;
    }

    private JsonNode or(List<JsonNode> operands) {
        List<JsonNode> members = operands;
        if (operands.size() > MAX_OPERANDS) {
            int half = operands.size() / 2;
            members = List.of(or(operands.subList(0, half)), or(operands.subList(half, operands.size())));
        }
        ObjectNode or = mapper.createObjectNode();
        or.putArray("Fn::Or").addAll(members);
        return or;
    }

    /** {@code value} where the condition holds, or else {@code otherwise}, which may be absent. */
    JsonNode onlyIf(String condition, JsonNode value, JsonNode otherwise) {
        ObjectNode choice = mapper.createObjectNode();
        choice.putArray("Fn::If").add(condition).add(value).add(otherwise.isMissingNode() || otherwise.isNull()
                ? mapper.createObjectNode().put("Ref", "AWS::NoValue") : otherwise.deepCopy());
        return choice;
    }

    private JsonNode reference(String condition) {
        return mapper.createObjectNode().put("Condition", condition);
    }
}
