package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * The role of a SAM function: the one its {@code Role} names, or the one SAM generates, also where {@code Role} is an
 * {@code Fn::If} that names one in one branch only.
 */
final class SamFunctionRole {

    private final ObjectMapper mapper;
    private final UnaryOperator<JsonNode> parameters;
    private final String functionId;
    private final JsonNode source;
    private final JsonNode properties;
    private final boolean generated;
    private final String condition;
    private final JsonNode arn;

    /**
     * @param source     the function as the template declares it
     * @param properties its properties, with those of {@code Globals}
     */
    SamFunctionRole(ObjectMapper mapper, SamConditions conditions, UnaryOperator<JsonNode> parameters,
                    String functionId, JsonNode source, JsonNode properties) {
        this.mapper = mapper;
        this.parameters = parameters;
        this.functionId = functionId;
        this.source = source;
        this.properties = properties;
        JsonNode declared = properties.path("Role");
        ObjectNode generatedArn = mapper.createObjectNode();
        generatedArn.putArray("Fn::GetAtt").add(functionId + "Role").add("Arn");
        String functionCondition = SamConditions.of(source);
        JsonNode choice = declared.path("Fn::If");
        if (absent(declared) || absent(choice.path(1)) && absent(choice.path(2)) && choice.size() == 3) {
            generated = true;
            condition = functionCondition;
            arn = generatedArn;
        } else if (choice.size() == 3 && (absent(choice.get(1)) || absent(choice.get(2)))) {
            generated = true;
            String chosen = JsonNodes.asText(choice.get(0));
            boolean first = absent(choice.get(1));
            condition = conditions.both(functionCondition, first ? chosen : conditions.not(chosen));
            arn = first ? conditions.onlyIf(chosen, generatedArn, choice.get(2))
                    : conditions.onlyIf(chosen, choice.get(1), generatedArn);
        } else {
            generated = false;
            condition = null;
            arn = declared.deepCopy();
        }
    }

    private static boolean absent(JsonNode value) {
        return value.isMissingNode() || value.isNull() || SamTransformProcessor.isNoValue(value);
    }

    /** What the function's {@code Role} is. */
    JsonNode arn() {
        return arn;
    }

    /**
     * The role to add to the template, empty where the function always names its own.
     *
     * @param maker     the method of SAM's translator that makes the role, which decides its AWS managed policies
     * @param partition the stack's partition
     */
    Optional<ObjectNode> generate(String maker, String partition, List<ObjectNode> eventInvokePolicies) {
        if (!generated) {
            return Optional.empty();
        }
        SamRolePolicies policies = new SamRolePolicies(mapper);
        ObjectNode role = mapper.createObjectNode().put("Type", "AWS::IAM::Role");
        ObjectNode roleProperties = role.putObject("Properties");
        JsonNode trust = properties.path("AssumeRolePolicyDocument");
        roleProperties.set("AssumeRolePolicyDocument", absent(trust) ? SamPolicies.functionTrustPolicy()
                : trust.deepCopy());
        SamPolicies.managedPolicies(maker, properties, parameters, partition)
                .forEach(policy -> SamRolePolicies.addManaged(role, policy));
        deadLetterArn().ifPresent(target -> SamRolePolicies.addInline(role,
                (ObjectNode) SamPolicies.deadLetterQueuePolicy(deadLetterType(), target)));
        eventInvokePolicies.forEach(policy -> SamRolePolicies.inline(role).add(policy));
        policies.addDeclared(role, functionId, properties.path("Policies"));
        copy("RolePath", roleProperties, "Path");
        copy("PermissionsBoundary", roleProperties, "PermissionsBoundary");
        roleProperties.set("Tags", SamTransformProcessor.functionTags(mapper, functionId, properties.path("Tags")));
        SamTransformProcessor.passThrough(source, role);
        if (condition != null) {
            role.put("Condition", condition);
        }
        return Optional.of(role);
    }

    /** Whether the function traces its requests, which {@code Disabled} says it does not. */
    static boolean traces(JsonNode properties, UnaryOperator<JsonNode> parameters) {
        JsonNode tracing = properties.path("Tracing");
        return SamTransformProcessor.isTruthy(tracing)
                && !"Disabled".equals(JsonNodes.asText(parameters.apply(tracing), ""));
    }

    /** The queue or topic of the function's {@code DeadLetterQueue}. */
    Optional<JsonNode> deadLetterArn() {
        JsonNode queue = properties.path("DeadLetterQueue");
        if (!SamTransformProcessor.isTruthy(queue)) {
            return Optional.empty();
        }
        if (!queue.isObject()) {
            throw SamTransformProcessor.invalidResource(functionId, "Type of property 'DeadLetterQueue' is invalid.");
        }
        if (!SamTransformProcessor.isTruthy(queue.path("Type"))
                || !SamTransformProcessor.isTruthy(queue.path("TargetArn"))) {
            throw SamTransformProcessor.invalidResource(functionId,
                    "'DeadLetterQueue' requires Type and TargetArn properties to be specified.");
        }
        if (!parameters.apply(queue.path("Type")).isString()) {
            throw SamTransformProcessor.invalidResource(functionId,
                    "Property 'DeadLetterQueue.Type' should be a string.");
        }
        List<String> types = SamPolicies.deadLetterQueueTypes();
        if (!types.contains(deadLetterType())) {
            throw SamTransformProcessor.invalidResource(functionId,
                    "'DeadLetterQueue' requires Type of " + SamTransformProcessor.pythonRepr(types));
        }
        return Optional.of(queue.get("TargetArn"));
    }

    private String deadLetterType() {
        return JsonNodes.asText(parameters.apply(properties.path("DeadLetterQueue").path("Type")), "");
    }

    private void copy(String property, ObjectNode target, String name) {
        if (properties.hasNonNull(property)) {
            target.set(name, properties.get(property).deepCopy());
        }
    }
}
