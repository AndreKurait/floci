package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions {@code AWS::Batch::SchedulingPolicy}, whose physical ID is its ARN. */
@ApplicationScoped
public class BatchSchedulingPolicyCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::Batch::SchedulingPolicy";
    private static final int NAME_LENGTH = 128;

    private final BatchService batch;

    @Inject
    public BatchSchedulingPolicyCfnProvisioner(BatchService batch) {
        this.batch = batch;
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
        // A policy the template drops stays: "Once set, this policy type cannot be removed or changed".
        ObjectNode request = (ObjectNode) BatchCfnKeys.camelCased(take(values, "FairsharePolicy", "QuotaSharePolicy"));
        if (creates) {
            String name = text(values, "Name");
            request.put("name", name == null ? ctx.generatePhysicalName(r.getLogicalId(), NAME_LENGTH, false) : name);
            tags.forEach(request.putObject("tags")::put);
            r.setPhysicalId(text(batch.createSchedulingPolicy(request, ctx.region()), "arn"));
        } else {
            request.put("arn", r.getPhysicalId());
            change(r, r.getPhysicalId(), tags, ctx, () -> batch.updateSchedulingPolicy(request));
        }
        r.getAttributes().put("Arn", r.getPhysicalId());
        settle(r, tags, digest);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        ObjectNode request = MAPPER.createObjectNode();
        request.putArray("arns").add(physicalId);
        return take(batch.describeSchedulingPolicies(request).path("schedulingPolicies").path(0), "fairsharePolicy",
                "quotaSharePolicy");
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        batch.updateSchedulingPolicy(take(held, "fairsharePolicy", "quotaSharePolicy").put("arn", physicalId));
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

    /** The API takes the delete of a policy that is gone already, and refuses one a job queue uses. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        batch.deleteSchedulingPolicy(MAPPER.createObjectNode().put("arn", physicalId));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
