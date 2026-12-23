package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Tells apart what the OpenAPI parser says about a Swagger 2.0 document and what API Gateway warns about on AWS. */
final class SwaggerParserMessages {

    private SwaggerParserMessages() {
    }

    /**
     * The parser's messages about {@code document} that API Gateway has no warning for, so that an import with
     * {@code failOnWarnings} goes through as on AWS. They are about a body parameter without a name, which a REST API has
     * no place for, and about a definition's property whose value is no schema object.
     */
    static Set<String> withoutAwsWarning(String document) {
        JsonNode root;
        try {
            ObjectMapper mapper = document.stripLeading().startsWith("{") ? JacksonConfig.jsonMapper() : JacksonConfig.yamlMapper();
            root = mapper.readTree(document);
        } catch (JacksonException unreadable) {
            return Set.of();
        }
        Set<String> messages = new HashSet<>();
        for (Map.Entry<String, JsonNode> path : root.path("paths").properties()) {
            for (Map.Entry<String, JsonNode> operation : path.getValue().properties()) {
                List<JsonNode> nameless = operation.getValue().path("parameters").valueStream()
                        .filter(parameter -> !parameter.has("name") && !parameter.has("$ref")).toList();
                if (!nameless.isEmpty() && nameless.stream().allMatch(parameter -> "body".equals(parameter.path("in").asString("")))) {
                    messages.add("attribute paths.'" + path.getKey() + "'(" + operation.getKey() + ").[['unknown']].name is missing");
                }
            }
        }
        for (Map.Entry<String, JsonNode> definition : root.path("definitions").properties()) {
            if (definition.getValue().path("properties").properties().stream().anyMatch(property -> !property.getValue().isObject())) {
                messages.add("attribute definitions." + definition.getKey() + ".properties is not of type `object`");
            }
        }
        return messages;
    }
}
