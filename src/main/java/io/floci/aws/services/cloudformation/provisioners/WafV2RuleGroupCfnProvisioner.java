package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.services.wafv2.model.RegexPatternSet;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WafV2Resource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::WAFv2::RuleGroup} and {@code AWS::WAFv2::RegexPatternSet}. {@code Name} and {@code Scope}
 * require a new one; everything else is written whole by an update, so replaying the earlier template undoes it.
 */
@ApplicationScoped
public class WafV2RuleGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String RULE_GROUP = "AWS::WAFv2::RuleGroup";
    private static final String PATTERN_SET = "AWS::WAFv2::RegexPatternSet";
    private static final int MAX_NAME_LENGTH = 128;

    private final WafV2Service waf;

    @Inject
    public WafV2RuleGroupCfnProvisioner(WafV2Service waf) {
        this.waf = waf;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(RULE_GROUP, PATTERN_SET);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean update = ctx.isUpdate() && !ctx.changes(r.getResourceType(), props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        Id id = update ? Id.of(ctx.priorPhysicalId()) : null;
        switch (r.getResourceType()) {
            case RULE_GROUP -> {
                RuleGroup group = provisionRuleGroup(r, props, id, ctx);
                r.getAttributes().put("LabelNamespace", group.getLabelNamespace());
            }
            case PATTERN_SET -> provisionPatternSet(r, props, id, ctx);
            default -> throw new IllegalStateException(
                    "WafV2RuleGroupCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    /** UpdateRuleGroup takes no capacity: AWS's page says that it can't be changed, so the group keeps the first one. */
    private RuleGroup provisionRuleGroup(StackResource r, JsonNode props, Id id, ProvisionContext ctx) {
        Integer capacity = ctx.resolveOptionalInt(props, "Capacity");
        RuleGroup wanted = new RuleGroup();
        wanted.setDescription(ctx.resolveOptional(props, "Description"));
        JsonNode rules = ctx.engine().resolveNodeOmittingNoValue(props.path("Rules"));
        wanted.setRules(rules.isEmpty() ? null : WafV2Rules.ofTemplate(rules).toString());
        wanted.setVisibilityConfig(object(props, "VisibilityConfig", ctx));
        wanted.setCustomResponseBodies(object(props, "CustomResponseBodies", ctx));
        wanted.setMonetizationConfig(object(props, "MonetizationConfig", ctx));
        if (capacity == null || wanted.getVisibilityConfig() == null) {
            throw new AwsException("ValidationError", RULE_GROUP + " requires "
                    + (capacity == null ? "Capacity" : "VisibilityConfig") + ".", 400);
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (id != null) {
            RuleGroup current = waf.getRuleGroup(id.scope(), id.id(), id.name());
            boolean retags = requireTags(r, props, current, tags, ctx);
            if (!ctx.leavesAllBut(RULE_GROUP, props, "Tags")) {
                waf.updateRuleGroup(wanted, id.scope(), id.id(), id.name(), current.getLockToken());
            }
            if (retags) {
                reconcileTags(current, tags);
            }
            return current;
        }
        wanted.setCapacity(capacity);
        wanted.setTags(new LinkedHashMap<>(tags));
        RuleGroup created = waf.createRuleGroup(wanted, scope(props, RULE_GROUP, ctx), name(r, props, ctx),
                ctx.region());
        publish(r, created);
        return created;
    }

    private void provisionPatternSet(StackResource r, JsonNode props, Id id, ProvisionContext ctx) {
        if (!props.has("RegularExpressionList")) {
            throw new AwsException("ValidationError", PATTERN_SET + " requires RegularExpressionList.", 400);
        }
        List<String> patterns = ctx.resolveStringList(props, "RegularExpressionList");
        String description = ctx.resolveOptional(props, "Description");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        if (id != null) {
            RegexPatternSet current = waf.getRegexPatternSet(id.scope(), id.id(), id.name());
            boolean retags = requireTags(r, props, current, tags, ctx);
            if (!ctx.leavesAllBut(PATTERN_SET, props, "Tags")) {
                waf.updateRegexPatternSet(id.scope(), id.id(), description, patterns, id.name(),
                        current.getLockToken());
            }
            if (retags) {
                reconcileTags(current, tags);
            }
            return;
        }
        RegexPatternSet wanted = new RegexPatternSet();
        wanted.setDescription(description);
        wanted.setRegularExpressionList(patterns);
        wanted.setTags(new LinkedHashMap<>(tags));
        publish(r, waf.createRegexPatternSet(wanted, scope(props, PATTERN_SET, ctx), name(r, props, ctx),
                ctx.region()));
    }

    private static String scope(JsonNode props, String type, ProvisionContext ctx) {
        String scope = ctx.resolveOptional(props, "Scope");
        if (scope == null || scope.isBlank()) {
            throw new AwsException("ValidationError", type + " requires Scope.", 400);
        }
        return scope;
    }

    private static String name(StackResource r, JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "Name");
        return name == null || name.isBlank()
                ? ctx.generatePhysicalName(r.getLogicalId(), MAX_NAME_LENGTH, false) : name;
    }

    private static String object(JsonNode props, String name, ProvisionContext ctx) {
        JsonNode value = ctx.engine().resolveNodeOmittingNoValue(props.path(name));
        return value.isObject() && !value.isEmpty() ? value.toString() : null;
    }

    /** Whether the update changes the tags: it then needs the requests that {@link #reconcileTags} makes. */
    private static boolean requireTags(StackResource r, JsonNode props, WafV2Resource current,
                                       Map<String, String> desired, ProvisionContext ctx) {
        if (ctx.leaves(r.getResourceType(), props, "Tags")) {
            return false;
        }
        WafV2CfnProvisioner.requireTags(r, current.getArn(), tagsOf(current), desired, ctx);
        return true;
    }

    private void reconcileTags(WafV2Resource resource, Map<String, String> desired) {
        Map<String, String> current = tagsOf(resource);
        CfnRollback.reconcileTags(current, current.keySet(), desired,
                removed -> waf.untagResource(resource.getArn(), removed),
                changed -> waf.tagResource(resource.getArn(), changed));
    }

    private static Map<String, String> tagsOf(WafV2Resource resource) {
        return resource.getTags() == null ? Map.of() : resource.getTags();
    }

    private static void publish(StackResource r, WafV2Resource resource) {
        r.setPhysicalId(new Id(resource.getName(), resource.getId(), resource.getScope()).toString());
        r.getAttributes().put("Arn", resource.getArn());
        r.getAttributes().put("Id", resource.getId());
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Id id = Id.of(physicalId);
        if (id == null) {
            return;
        }
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (RULE_GROUP.equals(resourceType)) {
                waf.deleteRuleGroup(id.scope(), id.id(), id.name(),
                        waf.getRuleGroup(id.scope(), id.id(), id.name()).getLockToken());
            } else {
                waf.deleteRegexPatternSet(id.scope(), id.id(), id.name(),
                        waf.getRegexPatternSet(id.scope(), id.id(), id.name()).getLockToken());
            }
        }, "WAFNonexistentItemException");
    }

    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    /** What {@code Ref} returns: {@code name|id|scope}. */
    private record Id(String name, String id, String scope) {

        static Id of(String physicalId) {
            String[] parts = physicalId.split("\\|", -1);
            return parts.length == 3 ? new Id(parts[0], parts[1], parts[2]) : null;
        }

        @Override
        public String toString() {
            return name + "|" + id + "|" + scope;
        }
    }
}
