package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.securityhub.ActionTargetService;
import io.floci.aws.services.securityhub.AutomationRuleService;
import io.floci.aws.services.securityhub.InsightService;
import io.floci.aws.services.securityhub.model.SecurityHubActionTarget;
import io.floci.aws.services.securityhub.model.SecurityHubAutomationRule;
import io.floci.aws.services.securityhub.model.SecurityHubInsight;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Provisions what an account makes for itself in Security Hub: custom insights, custom actions and automation rules. */
@ApplicationScoped
public class SecurityHubResourceCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String INSIGHT = "AWS::SecurityHub::Insight";
    private static final String ACTION = "AWS::SecurityHub::ActionTarget";
    private static final String RULE = "AWS::SecurityHub::AutomationRule";

    private final InsightService insights;
    private final ActionTargetService actions;
    private final AutomationRuleService rules;
    private final RegionResolver regionResolver;
    private final CfnOperationCaller operationCaller;

    @Inject
    public SecurityHubResourceCfnProvisioner(InsightService insights, ActionTargetService actions,
                                             AutomationRuleService rules, RegionResolver regionResolver,
                                             CfnOperationCaller operationCaller) {
        this.insights = insights;
        this.actions = actions;
        this.rules = rules;
        this.regionResolver = regionResolver;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INSIGHT, ACTION, RULE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case INSIGHT -> insight(r, values, creates, ctx);
            case ACTION -> action(r, values, creates, ctx);
            case RULE -> automationRule(r, values, tags, creates, !ctx.leavesAllBut(RULE, props, "Tags"), ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void insight(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ObjectNode request = take(values, "Name", "Filters", "GroupByAttribute");
        if (creates) {
            r.setPhysicalId(insights.create(ctx.region(), request));
        } else {
            change(r, null, Map.of(), ctx, () -> insights.update(ctx.region(), r.getPhysicalId(), request));
        }
        r.getAttributes().put("InsightArn", r.getPhysicalId());
    }

    private void action(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        ObjectNode request = take(values, "Name", "Description");
        if (creates) {
            request.set("Id", values.get("Id"));
            create(ACTION, text(values, "Id"), "ResourceConflictException",
                    () -> r.setPhysicalId(actions.create(ctx.region(), request)));
        } else {
            change(r, null, Map.of(), ctx, () -> actions.update(ctx.region(), r.getPhysicalId(), request));
        }
        r.getAttributes().put("ActionTargetArn", r.getPhysicalId());
    }

    /**
     * @param rewrites whether more than the tags changed: another request would give the rule a later place among those
     *                 of its order
     */
    private void automationRule(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                                boolean rewrites, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode request = take(values, "RuleName", "RuleOrder", "RuleStatus", "Description", "IsTerminal",
                "Criteria", "Actions");
        if (creates) {
            if (!tags.isEmpty()) {
                request.set("Tags", MAPPER.valueToTree(tags));
            }
            r.setPhysicalId(rules.create(region, request, Objects.requireNonNullElseGet(operationCaller.principalArn(),
                    () -> regionResolver.buildGlobalArn("iam", ctx.accountId(), IamResourceType.ROOT.prefix()))));
        } else {
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (rewrites) {
                    updateRule(r.getPhysicalId(), request, region);
                }
            });
        }
        SecurityHubAutomationRule rule = rule(r.getPhysicalId(), region);
        r.getAttributes().put("RuleArn", r.getPhysicalId());
        r.getAttributes().put("CreatedAt", rule.createdAt());
        r.getAttributes().put("CreatedBy", rule.createdBy());
        r.getAttributes().put("UpdatedAt", rule.updatedAt());
    }

    private void updateRule(String arn, ObjectNode settings, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("UpdateAutomationRulesRequestItems").add(settings.deepCopy().put("RuleArn", arn));
        only(RULE, arn, rules.update(region, request).rules());
    }

    private SecurityHubAutomationRule rule(String arn, String region) {
        return only(RULE, arn, rules.get(region, naming("AutomationRulesArns", arn)).rules());
    }

    private static ObjectNode naming(String member, String arn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray(member).add(arn);
        return request;
    }

    /** The one a request that names {@code arn} alone found or changed. */
    private static <T> T only(String type, String arn, List<T> found) {
        return found.stream().findFirst().orElseThrow(() -> new AwsException("NotFound",
                "Resource of type '" + type + "' with identifier '" + arn + "' was not found.", 404));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case INSIGHT -> insights.delete(region, physicalId);
                case ACTION -> actions.delete(region, physicalId);
                default -> rules.delete(region, naming("AutomationRulesArns", physicalId));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode held = MAPPER.createObjectNode();
        return switch (resourceType) {
            case INSIGHT -> {
                SecurityHubInsight insight = only(INSIGHT, physicalId,
                        insights.insights(region, naming("InsightArns", physicalId)).items());
                yield held.put("Name", insight.name()).put("GroupByAttribute", insight.groupByAttribute())
                        .set("Filters", insight.filters());
            }
            case ACTION -> {
                SecurityHubActionTarget action = only(ACTION, physicalId,
                        actions.describe(region, naming("ActionTargetArns", physicalId)).items());
                yield held.put("Name", action.name()).put("Description", action.description());
            }
            default -> {
                SecurityHubAutomationRule rule = rule(physicalId, region);
                yield held.put("RuleName", rule.name()).put("RuleOrder", rule.order()).put("RuleStatus", rule.status())
                        .put("Description", rule.description()).put("IsTerminal", rule.terminal())
                        .<ObjectNode>set("Criteria", rule.criteria()).set("Actions", rule.actions());
            }
        };
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        switch (resourceType) {
            case INSIGHT -> insights.update(region, physicalId, held);
            case ACTION -> actions.update(region, physicalId, held);
            default -> updateRule(physicalId, (ObjectNode) held, region);
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return rules.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        rules.tag(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        rules.untag(region, arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
