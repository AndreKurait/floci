package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.RequestShapeModel.Shape;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.BooleanNode;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Template properties written in the type their resource schema declares, for the comparison that decides what an
 * update changes. CloudFormation converts a value to the schema's type before it compares: an integer property written
 * {@code "25"} is the integer {@code 25} it already holds, so the update changes nothing (measured on
 * {@code AWS::CodeDeploy::DeploymentConfig}, {@code AWS::DynamoDB::Table} and {@code AWS::Logs::LogGroup}). The conversion is the one
 * {@link CfnPropertyTypes} makes when a provisioner reads the property: a whole number in text for an integer, and
 * {@code true} or {@code false} in any of the three cases CloudFormation accepts for a boolean.
 *
 * <p>Only the resource types whose schema is vendored in {@code cfn-property-types.json} are converted. A value the
 * conversion does not accept, an intrinsic function, and everything the schema leaves free are returned as they are,
 * so a conversion never hides a difference it cannot be sure of. The input is not modified.
 */
public final class CfnPropertyCoercion {

    private static final Pattern WHOLE_NUMBER = Pattern.compile("-?\\d+");
    private static final Set<String> TRUE_TEXT = Set.of("true", "True", "TRUE");
    private static final Set<String> FALSE_TEXT = Set.of("false", "False", "FALSE");

    private CfnPropertyCoercion() {
    }

    /** {@code props} of {@code resourceType} with each scalar in its schema's type; {@code props} when none is vendored. */
    public static JsonNode coerce(String resourceType, JsonNode props) {
        return coerce(CfnPropertyTypes.model(), resourceType, props);
    }

    static JsonNode coerce(RequestShapeModel model, String resourceType, JsonNode props) {
        String shape = model.operations().get(resourceType);
        return shape == null || props == null || !props.isObject() ? props : coerceShape(model, shape, props);
    }

    private static JsonNode coerceShape(RequestShapeModel model, String shapeName, JsonNode value) {
        Shape shape = model.shapes().get(shapeName);
        if (shape == null || value == null || CloudFormationTemplateEngine.callsIntrinsic(value)) {
            return value;
        }
        return switch (shape.type()) {
            case "structure" -> value.isObject() ? structure(model, shape, value) : value;
            case "map" -> value.isObject() ? map(model, shape, value) : value;
            case "list" -> value.isArray() ? list(model, shape, value) : value;
            case "integer" -> integer(value);
            case "boolean" -> bool(value);
            default -> value;
        };
    }

    private static JsonNode structure(RequestShapeModel model, Shape shape, JsonNode value) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> member : value.properties()) {
            String memberShape = shape.members().get(member.getKey());
            out.set(member.getKey(), memberShape == null ? member.getValue()
                    : coerceShape(model, memberShape, member.getValue()));
        }
        return out;
    }

    private static JsonNode map(RequestShapeModel model, Shape shape, JsonNode value) {
        ObjectNode out = JsonNodeFactory.instance.objectNode();
        for (Map.Entry<String, JsonNode> entry : value.properties()) {
            out.set(entry.getKey(), coerceShape(model, shape.element(), entry.getValue()));
        }
        return out;
    }

    private static JsonNode list(RequestShapeModel model, Shape shape, JsonNode value) {
        ArrayNode out = JsonNodeFactory.instance.arrayNode();
        for (JsonNode item : value) {
            out.add(coerceShape(model, shape.element(), item));
        }
        return out;
    }

    /** A whole number written as text, within 32 bits, as the integer it names. */
    private static JsonNode integer(JsonNode value) {
        if (value.isString() && WHOLE_NUMBER.matcher(value.stringValue(null)).matches()) {
            try {
                return IntNode.valueOf(Integer.parseInt(value.stringValue(null)));
            } catch (NumberFormatException beyond32Bits) {
                return value;
            }
        }
        return value;
    }

    private static JsonNode bool(JsonNode value) {
        if (value.isString()) {
            String text = value.stringValue(null);
            if (TRUE_TEXT.contains(text)) {
                return BooleanNode.TRUE;
            }
            if (FALSE_TEXT.contains(text)) {
                return BooleanNode.FALSE;
            }
        }
        return value;
    }
}
