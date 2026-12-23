package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::IAM::RolePolicy}, {@code AWS::IAM::UserPolicy} and {@code AWS::IAM::GroupPolicy}, each one
 * inline policy of one role, user or group. The physical id is {@code <PolicyName>|<principal>}, the two properties
 * that identify the resource; neither name can contain a {@code |}.
 *
 * <p>{@code PolicyDocument} updates in place. A new policy or principal name requires replacement: the policy is put
 * under the new name and the old one is deleted once the update commits. A create fails where the principal has a
 * policy of that name, which is not the stack's to overwrite.
 */
@ApplicationScoped
public class IamInlinePolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String ROLE_POLICY_TYPE = "AWS::IAM::RolePolicy";
    private static final String USER_POLICY_TYPE = "AWS::IAM::UserPolicy";
    private static final String GROUP_POLICY_TYPE = "AWS::IAM::GroupPolicy";
    private static final String SNAPSHOT_ATTR = "__FlociIamInlinePolicyUpdateSnapshot";
    private static final char SEPARATOR = '|';
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CfnIam iam;

    @Inject
    public IamInlinePolicyCfnProvisioner(CfnIam iam) {
        this.iam = iam;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(ROLE_POLICY_TYPE, USER_POLICY_TYPE, GROUP_POLICY_TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case ROLE_POLICY_TYPE -> provisionPolicy(r, props, "RoleName", ctx);
            case USER_POLICY_TYPE -> provisionPolicy(r, props, "UserName", ctx);
            case GROUP_POLICY_TYPE -> provisionPolicy(r, props, "GroupName", ctx);
            default -> throw new IllegalStateException(
                    "IamInlinePolicyCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    private void provisionPolicy(StackResource r, JsonNode props, String principalProperty, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String type = r.getResourceType();
        String policyName = required(r, ctx.resolveOptional(props, "PolicyName"), "PolicyName");
        String principal = required(r, ctx.resolveOptional(props, principalProperty), principalProperty);
        // The schema does not require the document, but IAM has no inline policy without one.
        String document = required(r, props.has("PolicyDocument")
                ? ctx.engine().resolveJsonAttributeStrict(props.get("PolicyDocument")) : null, "PolicyDocument");

        String physicalId = policyName + SEPARATOR + principal;
        String previous = policies(type, principal).get(policyName);
        boolean update = ctx.isUpdate() && !ctx.changes(type, props).requiresReplacement()
                && physicalId.equals(ctx.priorPhysicalId());
        if (previous != null && !update) {
            throw CfnExceptions.alreadyExists(type, physicalId);
        }
        put(type, principal, policyName, document);
        r.setPhysicalId(physicalId);
        if (update) {
            r.getAttributes().put(SNAPSHOT_ATTR,
                    MAPPER.createObjectNode().put("document", previous).toString());
        }
    }

    private Map<String, String> policies(String type, String principal) {
        return switch (type) {
            case ROLE_POLICY_TYPE -> iam.getRole(principal).getInlinePolicies();
            case USER_POLICY_TYPE -> iam.getUser(principal).getInlinePolicies();
            case GROUP_POLICY_TYPE -> iam.getGroup(principal).getInlinePolicies();
            default -> throw new IllegalStateException("IamInlinePolicyCfnProvisioner cannot handle " + type);
        };
    }

    private void put(String type, String principal, String policyName, String document) {
        switch (type) {
            case ROLE_POLICY_TYPE -> iam.putRolePolicy(principal, policyName, document);
            case USER_POLICY_TYPE -> iam.putUserPolicy(principal, policyName, document);
            case GROUP_POLICY_TYPE -> iam.putGroupPolicy(principal, policyName, document);
            default -> throw new IllegalStateException("IamInlinePolicyCfnProvisioner cannot handle " + type);
        }
    }

    private static String required(StackResource r, String value, String property) {
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", r.getResourceType() + " requires " + property + ".", 400);
        }
        return value;
    }

    /** A principal or policy that is gone has nothing left to delete; a refusal keeps the resource. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = physicalId == null ? -1 : physicalId.lastIndexOf(SEPARATOR);
        if (separator < 0) {
            return;
        }
        String policyName = physicalId.substring(0, separator);
        String principal = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("IAM inline policy", physicalId, () -> {
            switch (resourceType) {
                case ROLE_POLICY_TYPE -> iam.deleteRolePolicy(principal, policyName);
                case USER_POLICY_TYPE -> iam.deleteUserPolicy(principal, policyName);
                case GROUP_POLICY_TYPE -> iam.deleteGroupPolicy(principal, policyName);
                default -> throw new IllegalStateException(
                        "IamInlinePolicyCfnProvisioner cannot handle " + resourceType);
            }
        }, "NoSuchEntity");
    }

    /** A replacement is deleted; an update in place puts the earlier document back, and one that wrote nothing stays. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        String document = CfnRollback.snapshotText(snapshot, "document");
        String physicalId = resource.getPhysicalId();
        if (document == null) {
            delete(resource.getResourceType(), physicalId, null);
        } else {
            int separator = physicalId.lastIndexOf(SEPARATOR);
            put(resource.getResourceType(), physicalId.substring(separator + 1), physicalId.substring(0, separator),
                    document);
        }
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    /** The policy's own name, which may also be another resource's. */
    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }
}
