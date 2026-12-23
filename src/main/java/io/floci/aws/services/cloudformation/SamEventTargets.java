package io.floci.aws.services.cloudformation;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;

/**
 * What the events of SAM functions and state machines start: the alias of an {@code AutoPublishAlias}, which a state
 * machine also has to say with {@code UseAliasAsEventTarget}, or else the function or state machine itself.
 */
final class SamEventTargets {

    private final ObjectMapper mapper;
    private final Map<String, String> aliases = new HashMap<>();

    SamEventTargets(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    void addAlias(String ownerId, String aliasId) {
        aliases.put(ownerId, aliasId);
    }

    /** The logical ID of what is started. */
    String id(String ownerId) {
        return aliases.getOrDefault(ownerId, ownerId);
    }

    /** The name of the function, or the ARN of an alias or a state machine. */
    ObjectNode ref(String ownerId) {
        return mapper.createObjectNode().put("Ref", id(ownerId));
    }

    /** The ARN of the function or its alias. */
    ObjectNode arn(String functionId) {
        if (aliases.containsKey(functionId)) {
            return ref(functionId);
        }
        ObjectNode arn = mapper.createObjectNode();
        arn.putArray("Fn::GetAtt").add(functionId).add("Arn");
        return arn;
    }
}
