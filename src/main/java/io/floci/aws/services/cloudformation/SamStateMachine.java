package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.AwsServiceIntegrationTargetType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.UnaryOperator;

/** What a SAM state machine gets besides itself: a role, a version with an alias, and what its events need. */
final class SamStateMachine {

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final UnaryOperator<JsonNode> parameters;
    private final SamRolePolicies policies;
    private final SamEventRules rules;
    private final String id;
    private final JsonNode source;
    private final JsonNode properties;

    /** @param source the state machine as the template declares it */
    SamStateMachine(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters, String id,
                    JsonNode source) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.policies = new SamRolePolicies(mapper);
        this.rules = new SamEventRules(mapper, resources, parameters, id, source);
        this.id = id;
        this.source = source;
        this.properties = source.path("Properties");
    }

    /** The {@code Role} of the state machine, or else the ARN of the one this adds. */
    JsonNode role(JsonNode tags) {
        JsonNode declared = properties.path("Role");
        if (SamTransformProcessor.isTruthy(declared)) {
            if (SamTransformProcessor.isTruthy(properties.path("Policies"))) {
                throw SamTransformProcessor.invalidResource(id, "Specify either 'Role' or 'Policies' (but not both at "
                        + "the same time) or neither of them");
            }
            return declared.deepCopy();
        }
        String roleId = id + "Role";
        ObjectNode role = rules.addResource(roleId, "AWS::IAM::Role");
        role.set("AssumeRolePolicyDocument", policies.trust("states"));
        ObjectNode resource = (ObjectNode) resources.path(roleId);
        policies.addDeclared(resource, id, properties.path("Policies"));
        if (JsonNodes.asBoolean(parameters.apply(properties.path("Tracing").path("Enabled")), false)) {
            SamRolePolicies.addManaged(resource, "/", "AWSXrayWriteOnlyAccess");
        }
        SamEventRules.copyRenamed(properties, "RolePath", role, "Path");
        SamEventRules.copy(properties, role, List.of("PermissionsBoundary"));
        role.set("Tags", tags.deepCopy());
        return rules.getAtt(roleId, "Arn");
    }

    /** Adds the version and the alias of {@code AutoPublishAlias}. */
    void publish(SamEventTargets targets) {
        JsonNode alias = parameters.apply(properties.path("AutoPublishAlias"));
        JsonNode preference = properties.path("DeploymentPreference");
        boolean aliasIsTarget = JsonNodes.asBoolean(parameters.apply(properties.path("UseAliasAsEventTarget")), false);
        if (!SamTransformProcessor.isTruthy(alias)) {
            if (aliasIsTarget || SamTransformProcessor.isTruthy(preference)) {
                throw SamTransformProcessor.invalidResource(id, (aliasIsTarget ? "'UseAliasAsEventTarget'"
                        : "'DeploymentPreference'") + " requires 'AutoPublishAlias' property to be specified.");
            }
            return;
        }
        if (!alias.isString()) {
            throw SamTransformProcessor.invalidResource(id, "'AutoPublishAlias' must be a string or a Ref to a "
                    + "template parameter");
        }
        if (SamTransformProcessor.isTruthy(preference) && !preference.isObject()) {
            throw SamTransformProcessor.invalidResource(id, "Property 'DeploymentPreference' should be a map.");
        }
        String versionId = id + "Version";
        ObjectNode version = rules.addResource(versionId, "AWS::StepFunctions::StateMachineVersion");
        version.set("StateMachineArn", rules.ref(id));
        version.set("StateMachineRevisionId", rules.getAtt(id, "StateMachineRevisionId"));
        ObjectNode versionResource = (ObjectNode) resources.path(versionId);
        for (String attribute : List.of("DeletionPolicy", "UpdateReplacePolicy")) {
            if (!versionResource.has(attribute)) {
                versionResource.put(attribute, "Retain");
            }
        }

        String aliasId = id + "Alias" + JsonNodes.asText(alias);
        ObjectNode aliasProperties = rules.addResource(aliasId, "AWS::StepFunctions::StateMachineAlias");
        aliasProperties.set("Name", alias.deepCopy());
        ObjectNode deployment = SamTransformProcessor.isTruthy(preference) ? (ObjectNode) preference.deepCopy()
                : mapper.createObjectNode().put("Type", "ALL_AT_ONCE");
        deployment.set("StateMachineVersionArn", rules.ref(versionId));
        aliasProperties.set("DeploymentPreference", deployment);
        if (aliasIsTarget) {
            targets.addAlias(id, aliasId);
        }
    }

    void add(SamEvent event, SamEventTargets targets) {
        ObjectNode target = targets.ref(id);
        switch (event.type()) {
            case "Schedule", "EventBridgeRule", "CloudWatchEvent" -> {
                JsonNode role = event.properties().path("RoleArn");
                rules.addRule(event, target, "StepFunctionsTarget").set("RoleArn",
                        role.isMissingNode() || role.isNull() ? addRole(event, "events", target) : role.deepCopy());
            }
            case "ScheduleV2" -> rules.addSchedule(event, target, start(event.resourceId(), target));
            default -> addRole(event, "apigateway", target);
        }
    }

    private ObjectNode addRole(SamEvent event, String service, JsonNode target) {
        String roleId = roleId(event);
        return rules.addRole(roleId, service, List.of(start(roleId, target)), properties.path("PermissionsBoundary"));
    }

    private static String roleId(SamEvent event) {
        return event.resourceId() + "Role";
    }

    private ObjectNode start(String name, JsonNode target) {
        return policies.policy(name + "StartExecutionPolicy", List.of(policies.allow("states:StartExecution", target)));
    }

    /**
     * Has {@code operation} of a REST API start the state machine with the role of {@code event}, which the state
     * machine adds.
     *
     * @param target the logical ID of the state machine or its alias
     */
    static void integrate(SamEvent event, String target, ObjectNode operation, UnaryOperator<JsonNode> parameters) {
        ObjectNode responses = operation.putObject("responses");
        responses.putObject("200").put("description", "OK");
        responses.putObject("400").put("description", "Bad Request");

        ObjectNode integration = operation.putObject("x-amazon-apigateway-integration");
        integration.put("type", "aws").put("httpMethod", "POST");
        integration.putObject("uri").put("Fn::Sub", new AwsArnUtils.Arn("${AWS::Partition}", "apigateway",
                "${AWS::Region}", "states", AwsServiceIntegrationTargetType.ACTION.prefix() + "StartExecution")
                .toString());
        integration.putObject("credentials").putArray("Fn::GetAtt").add(roleId(event)).add("Arn");
        ObjectNode integrationResponses = integration.putObject("responses");
        integrationResponses.putObject("200").put("statusCode", "200");
        integrationResponses.putObject("400").put("statusCode", "400");
        boolean unescape = JsonNodes.asBoolean(
                parameters.apply(event.properties().path("UnescapeMappingTemplate")), false);
        String input = "$util.escapeJavaScript($input.json('$'))" + (unescape ? ".replaceAll(\"\\\\'\",\"'\")" : "");
        integration.putObject("requestTemplates").putObject("application/json").put("Fn::Sub",
                "{\"input\": \"" + input + "\", \"stateMachineArn\": \"${" + target + "}\"}");
    }
}
