package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The usage plans that the {@code AWS::Serverless::Api} resources of a template ask for in {@code Auth.UsagePlan}, each
 * with its API key: one for each API with {@code PER_API}, and one for all the APIs with {@code SHARED}.
 */
final class SamRestApiUsagePlans {

    private static final String SHARED = "Serverless";
    private static final String CREATE = "CreateUsagePlan";
    private static final List<String> SETTINGS = List.of("Description", "Quota", "Tags", "Throttle", "UsagePlanName");

    private final ObjectMapper mapper;
    private final ObjectNode resources;
    private final UnaryOperator<JsonNode> parameters;
    private final SamConditions conditions;
    private final Map<String, String> references;
    private final List<Member> sharing = new ArrayList<>();

    /** An API of a plan, with its stage, the resource the template declares it as and its {@code UsagePlan}. */
    private record Member(String apiId, String stageId, JsonNode source, JsonNode plan) {
    }

    /**
     * @param parameters replaces the references to template parameters in a node, as SAM does before it reads one
     * @param references takes the logical IDs behind the names a template refers to the plans and keys of an API by
     */
    SamRestApiUsagePlans(ObjectMapper mapper, ObjectNode resources, UnaryOperator<JsonNode> parameters,
                         SamConditions conditions, Map<String, String> references) {
        this.mapper = mapper;
        this.resources = resources;
        this.parameters = parameters;
        this.conditions = conditions;
        this.references = references;
    }

    void add(String apiId, String stageId, JsonNode source, JsonNode plan) {
        if (plan.isMissingNode() || plan.isNull()) {
            return;
        }
        if (!plan.isObject()) {
            throw invalid(apiId, "'UsagePlan' must be a dictionary");
        }
        for (String property : plan.propertyNames()) {
            if (!CREATE.equals(property) && !SETTINGS.contains(property)) {
                throw invalid(apiId, "Invalid property for 'UsagePlan'");
            }
        }
        if (!plan.hasNonNull(CREATE)) {
            throw invalid(apiId, "'CreateUsagePlan' is a required field for UsagePlan.");
        }
        Member member = new Member(apiId, stageId, source, plan);
        switch (JsonNodes.asText(parameters.apply(plan.path(CREATE)), "")) {
            case "PER_API" -> expand(apiId, List.of(member));
            case "SHARED" -> sharing.add(member);
            case "NONE" -> { }
            default -> throw invalid(apiId, "'CreateUsagePlan' accepts one of ['SHARED', 'PER_API', 'NONE'].");
        }
    }

    /** Adds the plan of the APIs that share one. */
    void finish() {
        if (!sharing.isEmpty()) {
            expand(SHARED, sharing);
        }
    }

    private void expand(String prefix, List<Member> members) {
        ObjectNode attributes = attributes(members);
        String condition = SamConditions.of(attributes);
        ObjectNode plan = mapper.createObjectNode();
        ObjectNode key = mapper.createObjectNode().put("Enabled", true);
        ArrayNode apiStages = plan.putArray("ApiStages");
        ArrayNode stageKeys = key.putArray("StageKeys");
        for (Member member : members) {
            apiStages.add(stage(member, "ApiId", "Stage", condition));
            stageKeys.add(stage(member, "RestApiId", "StageName", condition));
            for (String setting : SETTINGS) {
                if (SamTransformProcessor.isTruthy(member.plan().path(setting))) {
                    plan.set(setting, member.plan().path(setting).deepCopy());
                }
            }
        }
        String planId = add(prefix, "UsagePlan", plan, members.stream().map(Member::apiId).toList(), attributes);
        String keyId = add(prefix, "ApiKey", key, List.of(planId), attributes);
        ObjectNode association = mapper.createObjectNode().put("KeyType", "API_KEY");
        association.set("KeyId", reference(keyId));
        association.set("UsagePlanId", reference(planId));
        String associationId = add(prefix, "UsagePlanKey", association, List.of(keyId), attributes);
        for (Member member : members) {
            references.put(member.apiId() + ".UsagePlan", planId);
            references.put(member.apiId() + ".ApiKey", keyId);
            references.put(member.apiId() + ".UsagePlanKey", associationId);
        }
    }

    /** The stage of an API, left out where only the API's own condition does not hold. */
    private JsonNode stage(Member member, String api, String stage, String planCondition) {
        ObjectNode entry = mapper.createObjectNode();
        entry.set(api, reference(member.apiId()));
        entry.set(stage, reference(member.stageId()));
        String condition = SamConditions.of(member.source());
        return condition == null || condition.equals(planCondition) ? entry
                : conditions.onlyIf(condition, entry, mapper.missingNode());
    }

    /** What a plan takes over from its APIs: it exists where one of them does, and is kept when one of them is. */
    private ObjectNode attributes(List<Member> members) {
        ObjectNode attributes = mapper.createObjectNode();
        for (Member member : members) {
            for (String policy : List.of("DeletionPolicy", "UpdateReplacePolicy")) {
                JsonNode declared = member.source().path(policy);
                if (member.source().hasNonNull(policy)
                        && (!attributes.has(policy) || "Retain".equals(JsonNodes.asText(declared)))) {
                    attributes.set(policy, declared.deepCopy());
                }
            }
        }
        List<String> required = members.stream().map(member -> SamConditions.of(member.source())).distinct().toList();
        if (!required.contains(null)) {
            attributes.put("Condition", conditions.any("SharedUsagePlanCondition", required));
        }
        return attributes;
    }

    private String add(String prefix, String type, ObjectNode properties, List<String> dependencies,
                       ObjectNode attributes) {
        ObjectNode resource = mapper.createObjectNode().put("Type", "AWS::ApiGateway::" + type);
        resource.set("Properties", properties);
        dependencies.forEach(resource.putArray("DependsOn")::add);
        SamTransformProcessor.passThrough(attributes, resource);
        String id = SamTransformProcessor.uniqueId(prefix + type, resources);
        resources.set(id, resource);
        return id;
    }

    private ObjectNode reference(String logicalId) {
        return mapper.createObjectNode().put("Ref", logicalId);
    }

    private static AwsException invalid(String logicalId, String reason) {
        return SamTransformProcessor.invalidResource(logicalId, reason);
    }
}
