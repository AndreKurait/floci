package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.securityhub.SecurityHubAutomationRulesService;
import io.floci.aws.services.securityhub.SecurityHubCustomActionsService;
import io.floci.aws.services.securityhub.SecurityHubInsightsService;
import io.floci.aws.services.securityhub.SecurityHubService;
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

    private final SecurityHubService securityHub;
    private final SecurityHubInsightsService insights;
    private final SecurityHubCustomActionsService actions;
    private final SecurityHubAutomationRulesService rules;
    private final RegionResolver regionResolver;
    private final CfnOperationCaller operationCaller;

    @Inject
    public SecurityHubResourceCfnProvisioner(SecurityHubService securityHub, SecurityHubInsightsService insights,
                                             SecurityHubCustomActionsService actions,
                                             SecurityHubAutomationRulesService rules, RegionResolver regionResolver,
                                             CfnOperationCaller operationCaller) {
        this.securityHub = securityHub;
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
        JsonNode rule = rule(r.getPhysicalId(), region);
        r.getAttributes().put("RuleArn", r.getPhysicalId());
        r.getAttributes().put("CreatedAt", text(rule, "CreatedAt"));
        r.getAttributes().put("CreatedBy", text(rule, "CreatedBy"));
        r.getAttributes().put("UpdatedAt", text(rule, "UpdatedAt"));
    }

    private void updateRule(String arn, ObjectNode settings, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("UpdateAutomationRulesRequestItems").add(settings.deepCopy().put("RuleArn", arn));
        requireFound(rules.update(region, request), arn);
    }

    private ObjectNode rule(String arn, String region) {
        return requireFound(rules.get(region, naming(arn)), arn);
    }

    private static ObjectNode naming(String arn) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("AutomationRulesArns").add(arn);
        return request;
    }

    /** What the request did with the one rule it names. */
    private static <T> T requireFound(SecurityHubAutomationRulesService.Outcome<T> outcome, String arn) {
        return outcome.processed().stream().findFirst().orElseThrow(() -> new AwsException("NotFound",
                "Resource of type '" + RULE + "' with identifier '" + arn + "' was not found.", 404));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            switch (resourceType) {
                case INSIGHT -> insights.delete(region, physicalId);
                case ACTION -> actions.delete(region, physicalId);
                default -> rules.delete(region, naming(physicalId));
            }
        }, "ResourceNotFoundException");
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return switch (resourceType) {
            case INSIGHT -> take(insights.insight(region, physicalId), "Name", "Filters", "GroupByAttribute");
            case ACTION -> take(actions.action(region, physicalId), "Name", "Description");
            default -> take(rule(physicalId, region), "RuleName", "RuleOrder", "RuleStatus", "Description",
                    "IsTerminal", "Criteria", "Actions");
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
        return securityHub.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        securityHub.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        securityHub.untagResource(region, arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
