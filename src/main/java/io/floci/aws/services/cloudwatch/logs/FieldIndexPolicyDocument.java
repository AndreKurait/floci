package io.floci.aws.services.cloudwatch.logs;

import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The document of a log group's field index policy: {@code Fields}, a list of field names to index, and
 * {@code FieldsV2}, a map from a field name to {@code {"type": "FIELD_INDEX"}} or {@code {"type": "FACET"}}. It has at
 * least one field, and a name is in one of the two.
 */
final class FieldIndexPolicyDocument {
    static final int MAX_LENGTH = 51200;
    private static final Set<String> TYPES = Set.of("FIELD_INDEX", "FACET");
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private FieldIndexPolicyDocument() {
    }

    /** Refuses a document that is not one, as {@code PutIndexPolicy} does, with {@code InvalidParameterException}. */
    static void require(String document) {
        if (document == null || document.isEmpty() || document.length() > MAX_LENGTH) {
            throw ParseJsonTransformer.invalid("policyDocument must be a JSON document of 1 to " + MAX_LENGTH
                    + " characters.");
        }
        JsonNode tree;
        try {
            tree = MAPPER.readTree(document);
        } catch (JacksonException e) {
            throw ParseJsonTransformer.invalid("policyDocument is not valid JSON.");
        }
        if (tree == null || !tree.isObject()) {
            throw ParseJsonTransformer.invalid("policyDocument must be a JSON object.");
        }
        Set<String> names = new HashSet<>();
        JsonNode fields = tree.get("Fields");
        if (fields != null) {
            if (!fields.isArray()) {
                throw ParseJsonTransformer.invalid("Fields must be a list of field names.");
            }
            for (JsonNode field : fields) {
                names.add(fieldName(field));
            }
        }
        JsonNode fieldsV2 = tree.get("FieldsV2");
        if (fieldsV2 != null) {
            if (!fieldsV2.isObject()) {
                throw ParseJsonTransformer.invalid("FieldsV2 must map field names to a type.");
            }
            for (Map.Entry<String, JsonNode> entry : fieldsV2.properties()) {
                if (entry.getKey().isEmpty() || !names.add(entry.getKey())) {
                    throw ParseJsonTransformer.invalid("The field name " + entry.getKey()
                            + " is empty or is named in both Fields and FieldsV2.");
                }
                JsonNode type = entry.getValue().isObject() ? entry.getValue().get("type") : null;
                if (type == null || !type.isString() || !TYPES.contains(type.stringValue())) {
                    throw ParseJsonTransformer.invalid("The type of the field " + entry.getKey()
                            + " must be FIELD_INDEX or FACET.");
                }
            }
        }
        if (names.isEmpty()) {
            throw ParseJsonTransformer.invalid("policyDocument must name at least one field to index.");
        }
    }

    private static String fieldName(JsonNode field) {
        if (!field.isString() || field.stringValue().isEmpty()) {
            throw ParseJsonTransformer.invalid("Fields must be a list of nonempty field names.");
        }
        return field.stringValue();
    }
}
