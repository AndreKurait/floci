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
 * The API that SAM adds for {@code Api} events without a {@code RestApiId}, and the one for {@code HttpApi} events
 * without an {@code ApiId}. The rules are those of {@code implicit_api_plugin.py} in
 * <a href="https://github.com/aws/serverless-application-model/tree/develop/samtranslator">AWS SAM</a>.
 */
final class SamImplicitApi {

    static final String REST = "ServerlessRestApi";
    static final String HTTP = "ServerlessHttpApi";

    private SamImplicitApi() {
    }

    /**
     * @param id      {@link #REST} or {@link #HTTP}
     * @param owners  the functions and state machines with such events
     * @param globals the template's {@code Globals}
     */
    static ObjectNode resource(ObjectMapper mapper, String id, Collection<JsonNode> owners, JsonNode globals,
                               SamConditions conditions) {
        ObjectNode api = mapper.createObjectNode();
        api.put("Type", HTTP.equals(id) ? "AWS::Serverless::HttpApi" : "AWS::Serverless::Api");
        ObjectNode properties = api.putObject("Properties");
        if (REST.equals(id)) {
            properties.put("StageName", "Prod");
        }
        for (JsonNode owner : owners) {
            JsonNode tags = setting(owner, globals, "Tags");
            if (tags.isObject() && SamTransformProcessor.isTruthy(setting(owner, globals, "PropagateTags"))) {
                ObjectNode all = properties.path("Tags") instanceof ObjectNode existing
                        ? existing : properties.putObject("Tags");
                tags.properties().forEach(tag -> all.set(tag.getKey(), tag.getValue().deepCopy()));
                properties.put("PropagateTags", true);
            }
        }
        List<String> ownerConditions = owners.stream().map(SamConditions::of).toList();
        if (ownerConditions.stream().allMatch(Objects::nonNull)) {
            api.put("Condition", conditions.any(id + "Condition",
                    ownerConditions.stream().distinct().sorted().toList()));
        }
        policy(owners, "DeletionPolicy", List.of("Retain", "Delete"))
                .ifPresent(policy -> api.put("DeletionPolicy", policy));
        policy(owners, "UpdateReplacePolicy", List.of("Retain", "Snapshot", "Delete"))
                .ifPresent(policy -> api.put("UpdateReplacePolicy", policy));
        return api;
    }

    private static JsonNode setting(JsonNode owner, JsonNode globals, String name) {
        JsonNode own = owner.path("Properties").path(name);
        String section = SamEvent.Owner.of(owner) == SamEvent.Owner.STATE_MACHINE ? "StateMachine" : "Function";
        return SamTransformProcessor.isTruthy(own) ? own : globals.path(section).path(name);
    }

    /** The first of {@code policies} that a function or state machine has. */
    private static Optional<String> policy(Collection<JsonNode> owners, String attribute, List<String> policies) {
        List<String> declared = owners.stream()
                .map(owner -> JsonNodes.asText(owner.path(attribute), "")).toList();
        return policies.stream().filter(declared::contains).findFirst();
    }
}
