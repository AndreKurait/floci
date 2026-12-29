package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.ce.CostAnomalyService;
import io.floci.aws.services.ce.CostCategoryService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::CE::CostCategory}, whose physical ID is its ARN. */
@ApplicationScoped
public class CostCategoryCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::CE::CostCategory";

    private final CostCategoryService categories;
    private final CostAnomalyService tagged;

    @Inject
    public CostCategoryCfnProvisioner(CostCategoryService categories, CostAnomalyService tagged) {
        this.categories = categories;
        this.tagged = tagged;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(TYPE, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        if (creates) {
            ctx.requireCreate(r, props);
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode definition = take(values, "RuleVersion", "Rules", "DefaultValue", "SplitChargeRules");
        CostAnomalyCfnProvisioner.expression(definition, "Rules");
        CostAnomalyCfnProvisioner.expression(definition, "SplitChargeRules");
        if (creates) {
            definition.set("Name", values.get("Name"));
            if (!tags.isEmpty()) {
                CostAnomalyCfnProvisioner.withTags(definition, tags);
            }
            r.setPhysicalId(text(categories.create(definition), "CostCategoryArn"));
        } else {
            // New tags alone don't start another definition this month.
            boolean redefines = !ctx.leavesAllBut(TYPE, props, "Tags");
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (redefines) {
                    categories.update(definition.put("CostCategoryArn", r.getPhysicalId()));
                }
            });
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        r.getAttributes().put("EffectiveStart",
                text(held(TYPE, r.getPhysicalId(), ctx.region()), "EffectiveStart"));
        settle(r, tags, digest);
    }

    @Override
    JsonNode held(String resourceType, String physicalId, String region) {
        return categories.describe(named(physicalId)).path("CostCategory");
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        categories.update(take(held, "CostCategoryArn", "RuleVersion", "Rules", "DefaultValue", "SplitChargeRules"));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> categories.delete(named(physicalId)),
                "ResourceNotFoundException");
    }

    private static ObjectNode named(String arn) {
        return MAPPER.createObjectNode().put("CostCategoryArn", arn);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return tagged.storedTags(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        tagged.tagResource(CostAnomalyCfnProvisioner.withTags(
                MAPPER.createObjectNode().put("ResourceArn", arn), tags));
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        ObjectNode request = MAPPER.createObjectNode().put("ResourceArn", arn);
        keys.forEach(request.putArray("ResourceTagKeys")::add);
        tagged.untagResource(request);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
