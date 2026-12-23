package io.floci.aws.services.cloudformation;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;

/** What the events of a SAM function call: the alias of its {@code AutoPublishAlias}, or else the function. */
final class SamFunctionTargets {

    private final ObjectMapper mapper;
    private final Map<String, String> aliases = new HashMap<>();

    SamFunctionTargets(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    void addAlias(String functionId, String aliasId) {
        aliases.put(functionId, aliasId);
    }

    /** The logical ID of what is called. */
    String id(String functionId) {
        return aliases.getOrDefault(functionId, functionId);
    }

    /** A value for a {@code FunctionName}: the name of the function, or the ARN of the alias. */
    ObjectNode name(String functionId) {
        return mapper.createObjectNode().put("Ref", id(functionId));
    }

    ObjectNode arn(String functionId) {
        if (aliases.containsKey(functionId)) {
            return name(functionId);
        }
        ObjectNode arn = mapper.createObjectNode();
        arn.putArray("Fn::GetAtt").add(functionId).add("Arn");
        return arn;
    }
}
