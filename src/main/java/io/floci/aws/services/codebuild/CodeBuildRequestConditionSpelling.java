package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.RequestConditionSpelling;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Environment values as CodeBuild's handler and runner pass them to the build. */
@ApplicationScoped
public class CodeBuildRequestConditionSpelling implements RequestConditionSpelling {
    @Override
    public String namespace() {
        return "codebuild";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    @Override
    public JsonNode requestBody(JsonNode body) {
        if (!body.isObject()) {
            return body;
        }
        JsonNode prepared = body.deepCopy();
        defaultValues(prepared.path("environment").path("environmentVariables"));
        defaultValues(prepared.path("environmentVariablesOverride"));
        return prepared;
    }

    private static void defaultValues(JsonNode variables) {
        if (!variables.isArray()) {
            return;
        }
        for (JsonNode variable : variables) {
            if (variable instanceof ObjectNode object && (!object.has("value") || object.path("value").isNull())) {
                object.put("value", "");
            }
        }
    }
}
