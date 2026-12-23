package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The {@code AWS::Serverless::HttpApi} that SAM adds for {@code HttpApi} events without an {@code ApiId}. The rules are
 * those of {@code implicit_api_plugin.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamImplicitHttpApi {

    static final String ID = "ServerlessHttpApi";

    private SamImplicitHttpApi() {
    }

    /**
     * @param functions the functions with such events
     * @param globals   what the template's {@code Globals} say about every function
     */
    static ObjectNode resource(ObjectMapper mapper, Collection<JsonNode> functions, JsonNode globals,
                               SamConditions conditions) {
        ObjectNode api = mapper.createObjectNode();
        api.put("Type", "AWS::Serverless::HttpApi");
        ObjectNode properties = api.putObject("Properties");
        for (JsonNode function : functions) {
            JsonNode tags = setting(function, globals, "Tags");
            if (tags.isObject() && SamTransformProcessor.isTruthy(setting(function, globals, "PropagateTags"))) {
                ObjectNode all = properties.path("Tags") instanceof ObjectNode existing
                        ? existing : properties.putObject("Tags");
                tags.properties().forEach(tag -> all.set(tag.getKey(), tag.getValue().deepCopy()));
            }
        }
        List<String> functionConditions = functions.stream().map(SamConditions::of).toList();
        if (functionConditions.stream().allMatch(Objects::nonNull)) {
            api.put("Condition", conditions.any(ID + "Condition",
                    functionConditions.stream().distinct().sorted().toList()));
        }
        policy(functions, "DeletionPolicy", List.of("Retain", "Delete"))
                .ifPresent(policy -> api.put("DeletionPolicy", policy));
        policy(functions, "UpdateReplacePolicy", List.of("Retain", "Snapshot", "Delete"))
                .ifPresent(policy -> api.put("UpdateReplacePolicy", policy));
        return api;
    }

    private static JsonNode setting(JsonNode function, JsonNode globals, String name) {
        JsonNode own = function.path("Properties").path(name);
        return SamTransformProcessor.isTruthy(own) ? own : globals.path(name);
    }

    /** The first of {@code policies} that a function has. */
    private static Optional<String> policy(Collection<JsonNode> functions, String attribute, List<String> policies) {
        List<String> declared = functions.stream()
                .map(function -> JsonNodes.asText(function.path(attribute), "")).toList();
        return policies.stream().filter(declared::contains).findFirst();
    }
}
