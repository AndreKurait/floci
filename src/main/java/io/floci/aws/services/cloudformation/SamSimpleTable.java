package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** The DynamoDB table of an {@code AWS::Serverless::SimpleTable}. */
final class SamSimpleTable {

    private static final Map<String, String> ATTRIBUTE_TYPES = Map.of("String", "S", "Number", "N", "Binary", "B");

    private SamSimpleTable() {
    }

    static ObjectNode table(ObjectMapper mapper, UnaryOperator<JsonNode> parameters, String tableId,
                            JsonNode properties) {
        ObjectNode definition = mapper.createObjectNode().put("Type", "AWS::DynamoDB::Table");
        ObjectNode table = definition.putObject("Properties");
        JsonNode key = properties.path("PrimaryKey");
        ObjectNode attribute = table.putArray("AttributeDefinitions").addObject();
        ObjectNode schema = table.putArray("KeySchema").addObject();
        if (SamTransformProcessor.isTruthy(key)) {
            attribute.set("AttributeName", required(tableId, key, "Name").deepCopy());
            attribute.put("AttributeType", attributeType(tableId, parameters.apply(required(tableId, key, "Type"))));
        } else {
            attribute.put("AttributeName", "id").put("AttributeType", "S");
        }
        schema.set("AttributeName", attribute.get("AttributeName").deepCopy());
        schema.put("KeyType", "HASH");

        if (!SamTransformProcessor.isTruthy(properties.path("ProvisionedThroughput"))) {
            table.put("BillingMode", "PAY_PER_REQUEST");
        }
        for (String property : List.of("TableName", "ProvisionedThroughput", "SSESpecification",
                "PointInTimeRecoverySpecification")) {
            if (SamTransformProcessor.isTruthy(properties.path(property))) {
                table.set(property, properties.get(property).deepCopy());
            }
        }
        JsonNode tags = properties.path("Tags");
        if (SamTransformProcessor.isTruthy(tags)) {
            table.set("Tags", SamTransformProcessor.isIntrinsicObject(tags) ? tags.deepCopy()
                    : SamTransformProcessor.tagList(mapper, tags));
        }
        return definition;
    }

    private static JsonNode required(String tableId, JsonNode key, String property) {
        if (!key.hasNonNull(property)) {
            throw SamTransformProcessor.invalidResource(tableId,
                    "Property 'PrimaryKey." + property + "' is required.");
        }
        return key.get(property);
    }

    private static String attributeType(String tableId, JsonNode type) {
        String name = JsonNodes.asText(type, "");
        if (!ATTRIBUTE_TYPES.containsKey(name)) {
            throw SamTransformProcessor.invalidResource(tableId, "Invalid 'Type' \"" + name + "\".");
        }
        return ATTRIBUTE_TYPES.get(name);
    }
}
