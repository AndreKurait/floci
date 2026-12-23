package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.dynamodb.model.SearchSchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/** The {@code VectorIndexes} of a template, and how DynamoDB's requests give one. */
final class DynamoDbCfnVectorIndexes {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private DynamoDbCfnVectorIndexes() {
    }

    /** What the template leaves out is null, for DynamoDB to refuse. */
    static List<VectorIndex> read(JsonNode declared) {
        if (declared == null || !declared.isArray()) {
            return List.of();
        }
        return declared.valueStream().map(index -> new VectorIndex(text(index, "IndexName"),
                text(index.path("VectorAttribute"), "AttributeName"),
                index.path("SearchSchema").valueStream().map(element -> new SearchSchemaElement(
                        text(element, "AttributeName"), text(element, "SearchSchemaElementType"))).toList(),
                text(index.path("Projection"), "ProjectionType"),
                index.path("Projection").path("NonKeyAttributes").valueStream().map(JsonNodes::asText).toList(),
                dimensions(text(index, "Dimensions")), text(index, "DistanceFunction"))).toList();
    }

    private static String text(JsonNode owner, String member) {
        return owner.hasNonNull(member) ? JsonNodes.asText(owner.get(member)) : null;
    }

    private static Long dimensions(String text) {
        try {
            return text == null ? null : Long.valueOf(text.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Value of property Dimensions must be an integer.", 400);
        }
    }

    static boolean names(List<VectorIndex> indexes, String name) {
        return named(indexes, name).findFirst().isPresent();
    }

    /** Refuses another definition under the name of an index the table has: "Updates are not supported". */
    static void requireUnchanged(TableDefinition table, List<VectorIndex> declared) {
        for (VectorIndex index : declared) {
            if (named(table.getVectorIndexes(), index.getIndexName()).anyMatch(current -> !same(index, current))) {
                throw new AwsException("InvalidRequest", "Cannot update the properties of the vector index "
                        + index.getIndexName() + ". You can create a new vector index with a different name.", 400);
            }
        }
    }

    private static Stream<VectorIndex> named(List<VectorIndex> indexes, String name) {
        return indexes.stream().filter(index -> Objects.equals(name, index.getIndexName()));
    }

    private static boolean same(VectorIndex one, VectorIndex other) {
        return Objects.equals(one.getVectorAttributeName(), other.getVectorAttributeName())
                && Objects.equals(one.getDimensions(), other.getDimensions())
                && Objects.equals(one.getDistanceFunction(), other.getDistanceFunction())
                && Objects.equals(one.getProjectionType(), other.getProjectionType())
                && new HashSet<>(one.getNonKeyAttributes()).equals(new HashSet<>(other.getNonKeyAttributes()))
                && searchSchema(one).equals(searchSchema(other));
    }

    private static Set<String> searchSchema(VectorIndex index) {
        Set<String> elements = new HashSet<>();
        index.getSearchSchema().forEach(element ->
                elements.add(element.getSearchSchemaElementType() + " " + element.getAttributeName()));
        return elements;
    }

    static ObjectNode describe(VectorIndex index) {
        ObjectNode node = MAPPER.createObjectNode();
        putGiven(node, "IndexName", index.getIndexName());
        if (index.getVectorAttributeName() != null) {
            node.putObject("VectorAttribute").put("AttributeName", index.getVectorAttributeName());
        }
        index.getSearchSchema().forEach(element -> {
            ObjectNode schema = node.withArray("SearchSchema").addObject();
            putGiven(schema, "AttributeName", element.getAttributeName());
            putGiven(schema, "SearchSchemaElementType", element.getSearchSchemaElementType());
        });
        if (index.getProjectionType() != null) {
            ObjectNode projection = node.putObject("Projection").put("ProjectionType", index.getProjectionType());
            index.getNonKeyAttributes().forEach(name -> projection.withArray("NonKeyAttributes").add(name));
        }
        if (index.getDimensions() != null) {
            node.put("Dimensions", index.getDimensions());
        }
        putGiven(node, "DistanceFunction", index.getDistanceFunction());
        return node;
    }

    private static void putGiven(ObjectNode node, String member, String value) {
        if (value != null) {
            node.put(member, value);
        }
    }
}
