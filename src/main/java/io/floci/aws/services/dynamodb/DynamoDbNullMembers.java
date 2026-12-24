package io.floci.aws.services.dynamodb;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.stream.Stream;

/**
 * Reads a member that is null as one the request does not have, as every check of the request reads it. A null
 * {@code TableName} names no table: not one called {@code null}, which is a name a table can have.
 */
public final class DynamoDbNullMembers {

    private DynamoDbNullMembers() {}

    /**
     * The request without the null members of its own, of the parts of its transaction and of the table an import
     * makes, or the same instance when it holds none. What an item holds stays as it is.
     */
    public static JsonNode drop(JsonNode request) {
        if (request == null || structures(request).noneMatch(DynamoDbNullMembers::holdsNull)) {
            return request;
        }
        JsonNode copy = request.deepCopy();
        structures(copy).toList().forEach(structure -> structure.properties().removeIf(member -> member.getValue().isNull()));
        return copy;
    }

    private static Stream<ObjectNode> structures(JsonNode request) {
        return Stream.of(Stream.of(request), Stream.of(request.path("TableCreationParameters")),
                        request.path("TransactItems").valueStream().flatMap(JsonNode::valueStream))
                .flatMap(nodes -> nodes)
                .filter(ObjectNode.class::isInstance).map(ObjectNode.class::cast);
    }

    private static boolean holdsNull(ObjectNode structure) {
        return structure.valueStream().anyMatch(JsonNode::isNull);
    }
}
