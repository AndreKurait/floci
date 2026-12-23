package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * The URL of a SAM function's {@code FunctionUrlConfig}. Only an {@code AuthType} written as {@code NONE} lets everyone
 * call it: like SAM, one given by an intrinsic function adds no permission.
 */
final class SamFunctionUrl {

    private static final String PERMISSION = "AWS::Lambda::Permission";
    private static final Map<String, JsonNodeType> CORS = Map.of("AllowOrigins", JsonNodeType.ARRAY,
            "AllowMethods", JsonNodeType.ARRAY, "AllowCredentials", JsonNodeType.BOOLEAN,
            "AllowHeaders", JsonNodeType.ARRAY, "ExposeHeaders", JsonNodeType.ARRAY, "MaxAge", JsonNodeType.NUMBER);

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final SamFunctionTargets targets;
    private final String functionId;
    private final JsonNode function;

    /** @param function the function as the template declares it */
    SamFunctionUrl(ObjectMapper mapper, ObjectNode resources, SamFunctionTargets targets, String functionId,
                   JsonNode function) {
        this.mapper = mapper;
        this.resources = resources;
        this.targets = targets;
        this.functionId = functionId;
        this.function = function;
    }

    void add(JsonNode config) {
        if (!SamTransformProcessor.isTruthy(config)) {
            return;
        }
        JsonNode authType = config.path("AuthType");
        boolean open = "NONE".equals(JsonNodes.asText(authType, ""));
        if (!open && !"AWS_IAM".equals(JsonNodes.asText(authType, ""))
                && !SamTransformProcessor.isIntrinsicObject(authType)) {
            throw SamTransformProcessor.invalidResource(functionId, "AuthType is required to configure function property "
                    + "`FunctionUrlConfig`. Please provide either AWS_IAM or NONE.");
        }
        checkCors(config.path("Cors"));

        ObjectNode url = addResource("Url", "AWS::Lambda::Url");
        url.set("AuthType", authType.deepCopy());
        url.set("TargetFunctionArn", targets.name(functionId));
        for (String property : List.of("Cors", "InvokeMode")) {
            if (SamTransformProcessor.isTruthy(config.path(property))) {
                url.set(property, config.get(property).deepCopy());
            }
        }
        if (open) {
            allowEveryone("UrlPublicPermissions", "lambda:InvokeFunctionUrl").put("FunctionUrlAuthType", "NONE");
            allowEveryone("URLInvokeAllowPublicAccess", "lambda:InvokeFunction").put("InvokedViaFunctionUrl", true);
        }
    }

    private void checkCors(JsonNode cors) {
        if (!SamTransformProcessor.isTruthy(cors) || SamTransformProcessor.isIntrinsicObject(cors)) {
            return;
        }
        if (!cors.isObject()) {
            throw SamTransformProcessor.invalidResource(functionId, "Property 'FunctionUrlConfig.Cors' should be a map.");
        }
        cors.properties().forEach(entry -> {
            JsonNodeType type = CORS.get(entry.getKey());
            if (type == null) {
                throw SamTransformProcessor.invalidResource(functionId,
                        entry.getKey() + " is not a valid property for configuring Cors.");
            }
            if (entry.getValue().getNodeType() != type
                    && !SamTransformProcessor.isIntrinsicObject(entry.getValue())) {
                throw SamTransformProcessor.invalidResource(functionId, entry.getKey() + " must be of type "
                        + switch (type) {
                            case ARRAY -> "list";
                            case BOOLEAN -> "bool";
                            default -> "int";
                        } + ".");
            }
        });
    }

    private ObjectNode allowEveryone(String suffix, String action) {
        ObjectNode permission = addResource(suffix, PERMISSION);
        permission.put("Action", action);
        permission.set("FunctionName", targets.name(functionId));
        permission.put("Principal", "*");
        return permission;
    }

    private ObjectNode addResource(String suffix, String type) {
        String id = functionId + suffix;
        SamTransformProcessor.requireUnused(resources, functionId, id, type);
        ObjectNode resource = mapper.createObjectNode().put("Type", type);
        SamTransformProcessor.passThrough(function, resource);
        resources.set(id, resource);
        return resource.putObject("Properties");
    }
}
