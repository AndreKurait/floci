package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::Batch::ConsumableResource}, whose physical ID is its ARN. */
@ApplicationScoped
public class BatchConsumableResourceCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Batch::ConsumableResource";
    private static final int NAME_LENGTH = 128;
    private static final String TOTAL = "totalQuantity";

    private final BatchService batch;

    @Inject
    public BatchConsumableResourceCfnProvisioner(BatchService batch) {
        this.batch = batch;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public Map<String, Set<String>> integerAttributes() {
        return Map.of(TYPE, Set.of("AvailableQuantity", "CreatedAt", "InUseQuantity"));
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
        if (creates) {
            create(r, values, tags, ctx);
        } else {
            // Jobs use up a resource that isn't replenished: new tags alone don't fill it up again.
            boolean sets = !ctx.leavesAllBut(TYPE, props, "Tags");
            change(r, r.getPhysicalId(), tags, ctx, () -> {
                if (sets) {
                    rememberForUndo(r, TOTAL, describe(r.getPhysicalId()).path(TOTAL));
                    set(r.getPhysicalId(), values.path("TotalQuantity"));
                }
            });
        }
        JsonNode made = describe(r.getPhysicalId());
        r.getAttributes().put("ConsumableResourceArn", r.getPhysicalId());
        r.getAttributes().put("AvailableQuantity", JsonNodes.asText(made.path("availableQuantity")));
        r.getAttributes().put("CreatedAt", JsonNodes.asText(made.path("createdAt")));
        r.getAttributes().put("InUseQuantity", JsonNodes.asText(made.path("inUseQuantity")));
        settle(r, tags, digest);
    }

    private void create(StackResource r, JsonNode values, Map<String, String> tags, ProvisionContext ctx) {
        ObjectNode request = (ObjectNode) BatchCfnKeys.camelCased(
                take(values, "ConsumableResourceName", "ResourceType", "TotalQuantity"));
        if (!request.has("consumableResourceName")) {
            request.put("consumableResourceName",
                    ctx.generatePhysicalName(r.getLogicalId(), NAME_LENGTH, false));
        }
        tags.forEach(request.putObject("tags")::put);
        try {
            r.setPhysicalId(text(batch.createConsumableResource(request), "consumableResourceArn"));
        } catch (AwsException refused) {
            if (refused.getHttpStatus() == 409) {
                throw CfnExceptions.alreadyExists(TYPE, text(request, "consumableResourceName"));
            }
            throw refused;
        }
    }

    private void set(String arn, JsonNode quantity) {
        batch.updateConsumableResource(named(arn).put("operation", "SET").set("quantity", quantity));
    }

    private JsonNode describe(String arn) {
        return batch.describeConsumableResource(named(arn));
    }

    private static ObjectNode named(String arn) {
        return MAPPER.createObjectNode().put("consumableResource", arn);
    }

    /** The total only when the update sets it, as jobs may have lowered it since. */
    @Override
    Object held(String resourceType, String physicalId, String region) {
        return MAPPER.createObjectNode();
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (held.has(TOTAL)) {
            set(physicalId, held.path(TOTAL));
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return batch.listTagsForResource(arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        batch.tagResource(arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        batch.untagResource(arn, keys);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (batch.hasConsumableResource(physicalId)) {
            batch.deleteConsumableResource(named(physicalId));
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
