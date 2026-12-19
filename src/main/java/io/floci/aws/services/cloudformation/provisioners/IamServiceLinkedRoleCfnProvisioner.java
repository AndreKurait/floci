package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::IAM::ServiceLinkedRole}: the stack makes the role through
 * {@code CreateServiceLinkedRole}, so its name, its path under {@code /aws-service-role/<principal>/} and the managed
 * policies it starts with are the ones that action gives the principal (see {@code ServiceLinkedRoles}). {@code Ref}
 * and {@code Fn::GetAtt RoleName} return the role name, the resource's primary identifier.
 *
 * <p>{@code AWSServiceName} and {@code CustomSuffix} are create-only, so a change to either makes another role, and the
 * displaced one is deleted when the update commits, through the engine's replacement record. A role of the same name
 * already in the account is refused as {@code CreateServiceLinkedRole} refuses it, so such a stack does not adopt a
 * role it did not make. {@code Description} updates in place, and a rolled-back update puts it back. The stack deletes
 * the role with {@code DeleteServiceLinkedRole}.
 */
@ApplicationScoped
public class IamServiceLinkedRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::IAM::ServiceLinkedRole";
    /** The description a role held before an update changed it in place, kept so a rollback can restore it. */
    private static final String PRIOR_DESCRIPTION_ATTR = "__FlociServiceLinkedRolePriorDescription";

    private final IamService iamService;

    @Inject
    public IamServiceLinkedRoleCfnProvisioner(IamService iamService) {
        this.iamService = iamService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // Left over from an earlier update, a snapshot would make a later rollback restore a stale description.
        r.getAttributes().remove(PRIOR_DESCRIPTION_ATTR);
        String serviceName = ctx.resolveOptional(props, "AWSServiceName");
        if (serviceName == null || serviceName.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires AWSServiceName", 400);
        }
        String customSuffix = ctx.resolveOptionalWritten(props, "CustomSuffix");
        String description = ctx.resolveOptionalWritten(props, "Description");
        IamRole prior = ctx.isUpdate() ? find(ctx.priorPhysicalId()) : null;
        if (prior != null && !ctx.changes(TYPE, props).requiresReplacement()) {
            r.setPhysicalId(prior.getRoleName());
            r.getAttributes().put("RoleName", prior.getRoleName());
            // A description the template drops goes back to none, as a property the template no longer states does.
            String wanted = description == null ? "" : description;
            String held = prior.getDescription() == null ? "" : prior.getDescription();
            if (!wanted.equals(held)) {
                r.getAttributes().put(PRIOR_DESCRIPTION_ATTR, held);
                iamService.updateRoleDescription(prior.getRoleName(), wanted);
            }
            return;
        }
        IamRole role = iamService.createServiceLinkedRole(serviceName, customSuffix, description);
        r.setPhysicalId(role.getRoleName());
        r.getAttributes().put("RoleName", role.getRoleName());
        // replacement-policy.tsv gives this type to the engine, which records a replacement once this returns.
    }

    private IamRole find(String roleName) {
        try {
            return roleName == null ? null : iamService.getRole(roleName);
        } catch (AwsException e) {
            if ("NoSuchEntity".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("service-linked role", physicalId,
                () -> iamService.deleteServiceLinkedRole(physicalId), "NoSuchEntity");
    }

    /** A replacement is undone through the cleanup record, and an in-place description change from its snapshot. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        ReplacementCleanup.rollback(resource, this::delete);
        String prior = resource.getAttributes().remove(PRIOR_DESCRIPTION_ATTR);
        if (prior != null) {
            iamService.updateRoleDescription(resource.getPhysicalId(), prior);
        }
        return true;
    }
}
