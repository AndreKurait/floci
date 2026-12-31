package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Adds the EventBridge rules and EventBridge Scheduler schedules of a SAM function or state machine. */
final class SamEventRules {

    private static final int MAX_TARGET_ID = 64;

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final UnaryOperator<JsonNode> parameters;
    private final SamRolePolicies policies;
    private final String ownerId;
    private final JsonNode owner;

    /** @param owner the function or state machine as the template declares it */
    SamEventRules(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters, String ownerId,
                  JsonNode owner) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.policies = new SamRolePolicies(mapper);
        this.ownerId = ownerId;
        this.owner = owner;
    }

    /**
     * Adds the rule of a {@code Schedule}, {@code EventBridgeRule} or {@code CloudWatchEvent}, and returns its target.
     *
     * @param targetSuffix what the target's {@code Id} ends in when the event names none
     */
    ObjectNode addRule(SamEvent event, JsonNode targetArn, String targetSuffix) {
        JsonNode properties = event.properties();
        ObjectNode rule = addResource(event.resourceId(), "AWS::Events::Rule");
        if ("Schedule".equals(event.type())) {
            copyRenamed(properties, "Schedule", rule, "ScheduleExpression");
            copy(properties, rule, List.of("Name", "Description"));
        } else {
            copy(properties, rule, List.of("EventBusName"));
            copyRenamed(properties, "Pattern", rule, "EventPattern");
            copyRenamed(properties, "RuleName", rule, "Name");
        }
        addState(event, rule);

        ObjectNode target = rule.putArray("Targets").addObject();
        target.set("Arn", targetArn);
        JsonNode targetId = properties.path("Target").path("Id");
        String prefix = event.resourceId();
        target.set("Id", targetId.isMissingNode() ? StringNode.valueOf(prefix.substring(0,
                Math.min(prefix.length(), MAX_TARGET_ID - targetSuffix.length())) + targetSuffix)
                : targetId.deepCopy());
        copy(properties, target, List.of("Input", "InputPath", "InputTransformer", "RetryPolicy"));
        addDeadLetterQueue(event, target, getAtt(event.resourceId(), "Arn"));
        return target;
    }

    private void addState(SamEvent event, ObjectNode rule) {
        JsonNode state = event.properties().path("State");
        JsonNode enabled = parameters.apply(event.properties().path("Enabled"));
        boolean given = event.properties().hasNonNull("Enabled");
        if (SamTransformProcessor.isTruthy(state)) {
            if (given) {
                throw event.invalid("State and Enabled Properties cannot both be specified.");
            }
            rule.set("State", state.deepCopy());
        } else if (given) {
            rule.put("State", SamTransformProcessor.isTruthy(enabled)
                    && !"false".equalsIgnoreCase(JsonNodes.asText(enabled, "")) ? "ENABLED" : "DISABLED");
        }
    }

    /**
     * Sets the {@code DeadLetterConfig} of {@code target} and creates its queue if the event gives only a type.
     *
     * @param ruleArn the rule the queue is to accept messages of, or {@code null} for a schedule, whose role sends them
     */
    private JsonNode addDeadLetterQueue(SamEvent event, ObjectNode target, JsonNode ruleArn) {
        JsonNode config = event.properties().path("DeadLetterConfig");
        if (config.isMissingNode() || config.isNull()) {
            return null;
        }
        if (config.has("Arn") && config.has("Type")) {
            throw event.invalidResource("You can either define 'Arn' or 'Type' property of DeadLetterConfig.");
        }
        if (config.has("Type") && !"SQS".equals(JsonNodes.asText(config.path("Type"), null))) {
            throw event.invalidResource("The only valid value for 'Type' property of DeadLetterConfig is 'SQS'.");
        }
        if (!config.has("Arn") && !config.has("Type")) {
            throw event.invalidResource("No 'Arn' or 'Type' property provided for DeadLetterConfig.");
        }
        JsonNode queueArn = config.path("Arn");
        if (queueArn.isMissingNode() || queueArn.isNull()) {
            JsonNode named = config.path("QueueLogicalId");
            if (!named.isMissingNode() && !named.isNull() && !named.isString()) {
                throw event.invalidResource("QueueLogicalId must be a string");
            }
            String queueId = SamTransformProcessor.isTruthy(named) ? JsonNodes.asText(named)
                    : event.resourceId() + "Queue";
            addResource(queueId, "AWS::SQS::Queue");
            queueArn = getAtt(queueId, "Arn");
            if (ruleArn != null) {
                addQueuePolicy(event.resourceId() + "QueuePolicy", ref(queueId),
                        "eventbridge_dlq_send_message_resource_based_policy",
                        Map.of("rule_arn", ruleArn, "queue_arn", queueArn));
            }
        }
        target.putObject("DeadLetterConfig").set("Arn", queueArn.deepCopy());
        return queueArn;
    }

    /** Adds a queue's policy, the one the translator's {@code maker} writes with the ARNs of {@code parameters}. */
    void addQueuePolicy(String id, JsonNode queueUrl, String maker, Map<String, JsonNode> parameters) {
        ObjectNode policy = addResource(id, "AWS::SQS::QueuePolicy");
        policy.set("PolicyDocument", SamPolicies.queuePolicy(maker, parameters));
        policy.putArray("Queues").add(queueUrl.deepCopy());
    }

    /**
     * Adds the schedule of a {@code ScheduleV2}, with a role unless the event names one.
     *
     * @param start the policy that lets the role start the target
     */
    void addSchedule(SamEvent event, JsonNode targetArn, ObjectNode start) {
        JsonNode properties = event.properties();
        ObjectNode schedule = addResource(event.resourceId(), "AWS::Scheduler::Schedule");
        copy(properties, schedule, List.of("ScheduleExpression", "State", "Description", "StartDate", "EndDate",
                "ScheduleExpressionTimezone", "GroupName", "KmsKeyArn"));
        boolean named = SamTransformProcessor.isTruthy(properties.path("Name"));
        JsonNode omitName = parameters.apply(properties.path("OmitName"));
        if (omitName.isValueNode() && !omitName.isNull() && !omitName.isBoolean()) {
            throw SamTransformProcessor.invalidResource(event.resourceId(), "Type of property 'OmitName' is invalid.");
        }
        if (!SamTransformProcessor.isTruthy(omitName)) {
            schedule.set("Name", named ? properties.path("Name").deepCopy() : StringNode.valueOf(event.resourceId()));
        } else if (named) {
            throw event.invalidResource("Name cannot be set when OmitName is True");
        }
        JsonNode window = properties.path("FlexibleTimeWindow");
        schedule.set("FlexibleTimeWindow", SamTransformProcessor.isTruthy(window) ? window.deepCopy()
                : mapper.createObjectNode().put("Mode", "OFF"));

        ObjectNode target = schedule.putObject("Target");
        target.set("Arn", targetArn);
        copy(properties, target, List.of("Input", "RetryPolicy"));
        JsonNode queueArn = addDeadLetterQueue(event, target, null);
        if (SamTransformProcessor.isTruthy(properties.path("RoleArn"))) {
            copy(properties, target, List.of("RoleArn"));
        } else {
            target.set("RoleArn", addRole(event.resourceId() + "Role", "scheduler", queueArn == null ? List.of(start)
                    : List.of(start, policies.delivery("SQS", event.resourceId(), queueArn)),
                    properties.path("PermissionsBoundary")));
        }
    }

    /** Adds a role that {@code service} assumes, and returns its ARN. */
    ObjectNode addRole(String id, String service, List<ObjectNode> granted, JsonNode permissionsBoundary) {
        ObjectNode role = addResource(id, "AWS::IAM::Role");
        role.set("AssumeRolePolicyDocument", policies.trust(service));
        ArrayNode inline = role.putArray("Policies");
        granted.forEach(inline::add);
        if (SamTransformProcessor.isTruthy(permissionsBoundary)) {
            role.set("PermissionsBoundary", permissionsBoundary.deepCopy());
        }
        return getAtt(id, "Arn");
    }

    /** Adds a resource that exists where the function or state machine does, and returns its properties. */
    ObjectNode addResource(String id, String type) {
        SamTransformProcessor.requireUnused(resources, ownerId, id, type);
        ObjectNode resource = resources.putObject(id).put("Type", type);
        SamTransformProcessor.passThrough(owner, resource);
        return resource.putObject("Properties");
    }

    static void copy(JsonNode source, ObjectNode target, List<String> properties) {
        properties.forEach(property -> copyRenamed(source, property, target, property));
    }

    static void copyRenamed(JsonNode source, String property, ObjectNode target, String name) {
        if (source.hasNonNull(property)) {
            target.set(name, source.path(property).deepCopy());
        }
    }

    ObjectNode ref(String id) {
        return mapper.createObjectNode().put("Ref", id);
    }

    ObjectNode getAtt(String id, String attribute) {
        ObjectNode reference = mapper.createObjectNode();
        reference.putArray("Fn::GetAtt").add(id).add(attribute);
        return reference;
    }
}
