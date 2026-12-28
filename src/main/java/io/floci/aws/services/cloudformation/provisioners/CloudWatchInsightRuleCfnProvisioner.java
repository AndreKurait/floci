package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.insights.CloudWatchInsightRulesService;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/** Stores the ARN as the physical identity, which also supplies this type's documented Ref. */
@ApplicationScoped
public class CloudWatchInsightRuleCfnProvisioner implements CfnResourceProvisioner {
    private static final String TYPE = "AWS::CloudWatch::InsightRule";
    private static final String OWNER = "FlociInsightRuleOwner";
    private static final String TAG_KEYS = "FlociInsightRuleTagKeys";
    private static final String SNAPSHOT = "FlociInsightRuleSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final CloudWatchInsightRulesService service;

    public CloudWatchInsightRuleCfnProvisioner(CloudWatchInsightRulesService service) {
        this.service = service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String name = required(props, "RuleName", ctx);
        String definition = required(props, "RuleBody", ctx);
        String state = required(props, "RuleState", ctx);
        String transformed = ctx.resolveOptional(props, "ApplyOnTransformedLogs");
        if (transformed != null && !"true".equals(transformed) && !"false".equals(transformed)) {
            throw new AwsException("ValidationError", "ApplyOnTransformedLogs must be a boolean.", 400);
        }
        Map<String, String> priorAttributes = new HashMap<>(resource.getAttributes());
        priorAttributes.remove(SNAPSHOT);
        String owner = priorAttributes.getOrDefault(OWNER, UUID.randomUUID().toString());
        String arn = service.arn(name, ctx.region());
        boolean inPlace = ctx.isUpdate() && arn.equals(ctx.priorPhysicalId());
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        Set<String> ownedTags = inPlace ? tagKeys(priorAttributes.get(TAG_KEYS)) : Set.of();
        // What the update leaves as it was is written as the rule has it. A rule that was deleted outside the
        // stack is made again from the whole template.
        Optional<InsightRule> present = inPlace ? service.find(name, ctx.region()) : Optional.empty();
        if (present.isEmpty()) {
            ctx.requireCreate(resource, props);
        }
        Optional<InsightRule> held = present.filter(rule -> ctx.changesTagsAlone(resource));
        boolean leavesTags = present.isPresent() && ctx.leavesTags(resource);
        Map<String, String> given = present.isEmpty() ? desiredTags
                : leavesTags ? Map.of() : ctx.givenTags(resource, desiredTags);
        InsightRule rule = service.putOwned(name, held.map(InsightRule::definition).orElse(definition),
                held.map(InsightRule::state).orElse(state),
                held.map(InsightRule::applyOnTransformedLogs).orElse(Boolean.valueOf(transformed)),
                given, leavesTags ? Set.of() : MovedTags.dropped(ownedTags, desiredTags), owner, inPlace, previous -> {
                    if (inPlace) {
                        ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region())
                                .put("name", name).put("owner", owner);
                        snapshot.set("previous", MAPPER.valueToTree(previous));
                        CfnRollback.noteTagsAlone(snapshot, resource, ctx);
                        snapshot.set("attributes", MAPPER.valueToTree(priorAttributes));
                        resource.getAttributes().put(SNAPSHOT, snapshot.toString());
                    }
                }, ctx.region());
        if (!inPlace) {
            resource.getAttributes().remove(SNAPSHOT);
        } else if (present.isEmpty()) {
            ctx.undoneByDelete(resource);
        }
        resource.setPhysicalId(rule.arn());
        resource.getAttributes().put("Arn", rule.arn());
        resource.getAttributes().put("RuleName", rule.name());
        resource.getAttributes().put(OWNER, owner);
        resource.getAttributes().put(TAG_KEYS, MAPPER.valueToTree(desiredTags.keySet()).toString());
        ReplacementCleanup.record(resource, ctx, priorAttributes);
    }

    private static String required(JsonNode props, String field, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, field);
        if (value == null || value.isEmpty()) {
            throw new AwsException("ValidationError", field + " is required.", 400);
        }
        return value;
    }

    private static Set<String> tagKeys(String value) {
        if (value == null) {
            return Set.of();
        }
        try {
            JsonNode parsed = MAPPER.readTree(value);
            if (!parsed.isArray()) {
                throw new IllegalStateException("Invalid insight rule tag ownership");
            }
            Set<String> result = new TreeSet<>();
            for (JsonNode key : parsed) {
                if (!key.isString()) {
                    throw new IllegalStateException("Invalid insight rule tag ownership");
                }
                result.add(key.textValue());
            }
            return result;
        } catch (JacksonException error) {
            throw new IllegalStateException("Cannot read insight rule tag ownership", error);
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        service.deleteOwned(resource.getPhysicalId(), resource.getAttributes().get(OWNER), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        throw new IllegalStateException("Insight rule deletion requires its CloudFormation owner token");
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(SNAPSHOT);
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT, before -> before.set("previous", MAPPER.valueToTree(
                service.find(CfnRollback.snapshotText(before, "name"), CfnRollback.snapshotText(before, "region"))
                        .orElse(null))));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String owner = resource.getAttributes().get(OWNER);
        if (ReplacementCleanup.rollback(resource,
                (type, id, region) -> service.deleteOwned(id, owner, region))) {
            return true;
        }
        String raw = resource.getAttributes().get(SNAPSHOT);
        if (raw == null) {
            return true;
        }
        try {
            JsonNode snapshot = MAPPER.readTree(raw);
            String name = snapshot.path("name").asString();
            String region = snapshot.path("region").asString();
            InsightRule previous = snapshot.path("previous").isNull() ? null
                    : MAPPER.treeToValue(snapshot.path("previous"), InsightRule.class);
            boolean tagsAlone = previous != null && CfnRollback.takeTagsAlone(snapshot);
            service.restoreOwned(name, !tagsAlone ? previous
                    : service.find(name, region).map(held -> held.withTags(previous.tags()))
                            .orElseThrow(() -> CfnExceptions.notFound(TYPE, resource.getPhysicalId())),
                    snapshot.path("owner").asString(), region);
            resource.getAttributes().clear();
            snapshot.path("attributes").properties().forEach(entry ->
                    resource.getAttributes().put(entry.getKey(), entry.getValue().textValue()));
        } catch (JacksonException error) {
            throw new IllegalStateException("Cannot read insight rule rollback snapshot", error);
        }
        return true;
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if (resource.getAttributes().containsKey(SNAPSHOT) && !ReplacementCleanup.hasReplacement(resource)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        String owner = resource.getAttributes().get(OWNER);
        return ReplacementCleanup.complete(resource, (type, id, region) -> service.deleteOwned(id, owner, region));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }
}
