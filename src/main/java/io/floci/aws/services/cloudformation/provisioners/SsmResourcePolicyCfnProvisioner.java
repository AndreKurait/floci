package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.services.ssm.model.ParameterResourcePolicy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * {@code AWS::SSM::ResourcePolicy}, the one policy of a parameter or of the Region's OpsItem group. An update gives it
 * another document under the ID it has.
 */
@ApplicationScoped
public class SsmResourcePolicyCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String TYPE = "AWS::SSM::ResourcePolicy";

    private final SsmService ssm;

    @Inject
    public SsmResourcePolicyCfnProvisioner(SsmService ssm) {
        this.ssm = ssm;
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
        String region = ctx.region();
        JsonNode values = values(r, props, ctx);
        String resourceArn = text(values, "ResourceArn");
        JsonNode document = values.path("Policy");
        String policy = document.isString() ? document.stringValue() : document.toString();
        if (creates) {
            // Without an ID the service refuses a resource that has a policy.
            create(TYPE, resourceArn, "ResourcePolicyConflictException", () -> r.setPhysicalId(
                    ssm.putResourcePolicy(resourceArn, policy, null, null, region).policyId() + "|" + resourceArn));
        } else {
            change(r, null, Map.of(), ctx, () -> put(r.getPhysicalId(), policy, region));
        }
        ParameterResourcePolicy now = held(TYPE, r.getPhysicalId(), region);
        r.getAttributes().put("PolicyId", now.policyId());
        r.getAttributes().put("PolicyHash", now.policyHash());
        settle(r, Map.of(), digest);
    }

    private void put(String physicalId, String policy, String region) {
        ParameterResourcePolicy now = held(TYPE, physicalId, region);
        ssm.putResourcePolicy(resourceArn(physicalId), policy, now.policyId(), now.policyHash(), region);
    }

    private static String resourceArn(String physicalId) {
        return physicalId.substring(physicalId.indexOf('|') + 1);
    }

    /** The policy the stack made, not one that the resource got after that was deleted. */
    private Optional<ParameterResourcePolicy> find(String physicalId, String region) {
        return ssm.getResourcePolicies(resourceArn(physicalId), region).stream()
                .filter(policy -> physicalId.startsWith(policy.policyId() + "|")).findFirst();
    }

    @Override
    ParameterResourcePolicy held(String resourceType, String physicalId, String region) {
        return find(physicalId, region).orElseThrow(() -> new AwsException("ResourcePolicyNotFoundException",
                "The policy " + physicalId + " does not exist.", 400));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        put(physicalId, text(held, "Policy"), region);
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        throw new UnsupportedOperationException("A resource policy has no tags.");
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        throw new UnsupportedOperationException("A resource policy has no tags.");
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> find(physicalId, region).ifPresent(
                policy -> ssm.deleteResourcePolicy(resourceArn(physicalId), policy.policyId(), policy.policyHash(),
                        region)), "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
