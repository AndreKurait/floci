package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dlm.DlmService;
import io.floci.aws.services.dlm.model.LifecyclePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Provisions the lifecycle policies of Amazon Data Lifecycle Manager. */
@ApplicationScoped
public class DlmCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String POLICY = "AWS::DLM::LifecyclePolicy";

    private final DlmService dlm;

    @Inject
    public DlmCfnProvisioner(DlmService dlm) {
        this.dlm = dlm;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(POLICY);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(POLICY, props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        ObjectNode request = take(values, "ExecutionRoleArn", "Description", "State", "PolicyDetails", "CreateInterval",
                "RetainInterval", "CopyTags", "ExtendDeletion", "CrossRegionCopyTargets", "Exclusions");
        if (creates) {
            request.setAll(take(values, "DefaultPolicy"));
            request.set("Tags", MAPPER.valueToTree(tags));
            r.setPhysicalId(dlm.createLifecyclePolicy(request, region).getPolicyId());
        } else {
            change(r, arn(r.getPhysicalId(), region), tags, ctx,
                    () -> dlm.updateLifecyclePolicy(r.getPhysicalId(), request, region));
        }
        r.getAttributes().put("PolicyId", r.getPhysicalId());
        r.getAttributes().put("Arn", arn(r.getPhysicalId(), region));
        settle(r, tags, digest);
    }

    private String arn(String policyId, String region) {
        return dlm.getLifecyclePolicy(policyId, region).getPolicyArn();
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        try {
            dlm.deleteLifecyclePolicy(physicalId, region);
        } catch (AwsException refused) {
            if (!"ResourceNotFoundException".equals(refused.getErrorCode())) {
                throw refused;
            }
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return dlm.getLifecyclePolicy(physicalId, region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        dlm.restoreLifecyclePolicy(MAPPER.convertValue(held, LifecyclePolicy.class), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return dlm.listTags(region, arn);
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        dlm.tagResource(region, arn, tags);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        dlm.untagResource(region, arn, keys);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
