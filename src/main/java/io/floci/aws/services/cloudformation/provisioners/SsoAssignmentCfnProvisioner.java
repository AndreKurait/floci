package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.AssignmentOperation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Set;

/**
 * Provisions {@code AWS::SSO::Assignment}, a user's or group's access to an account with a permission set, as far as
 * the stack's service role, or the caller of the operation, may make the same requests of IAM Identity Center
 * ({@link CfnResourceAccess}). Every property requires a new one.
 */
@ApplicationScoped
public class SsoAssignmentCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SSO::Assignment";
    /** The members of both requests, which are the type's properties, in the order the physical id has them. */
    private static final List<String> MEMBERS =
            List.of("InstanceArn", "TargetId", "TargetType", "PermissionSetArn", "PrincipalType", "PrincipalId");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SsoAdminService sso;
    private final CfnResourceAccess access;

    @Inject
    public SsoAssignmentCfnProvisioner(SsoAdminService sso, CfnResourceAccess access) {
        this.sso = sso;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        if (ctx.isUpdate() && !stub && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        List<String> values = List.of(required(props, "InstanceArn", ctx), required(props, "TargetId", ctx),
                required(props, "TargetType", ctx), required(props, "PermissionSetArn", ctx),
                required(props, "PrincipalType", ctx), required(props, "PrincipalId", ctx));
        ObjectNode request = request(values);
        String id = String.join("|", values);
        access.require("sso:CreateAccountAssignment", request, ctx.region());
        AssignmentOperation operation;
        try {
            operation = sso.createAssignment(request);
        } catch (AwsException e) {
            throw "ConflictException".equals(e.getErrorCode()) ? CfnExceptions.alreadyExists(TYPE, id) : e;
        }
        if (operation.failureReason() != null) {
            throw new AwsException("NotStabilized", "The permission set could not be assigned in the account "
                    + operation.accountId() + ": " + operation.failureReason(), 400);
        }
        r.setPhysicalId(id);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        List<String> values = List.of(physicalId.split("\\|"));
        if (values.size() != MEMBERS.size()) {
            return;
        }
        ObjectNode request = request(values);
        CfnDeletes.safeDelete("account assignment", physicalId, () -> {
            access.require("sso:DeleteAccountAssignment", request, region);
            sso.deleteAssignment(request);
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean idPrefixCanNameParent(String resourceType) {
        return false;
    }

    private static String required(JsonNode props, String name, ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            throw new AwsException("ValidationError", TYPE + " requires " + name + ".", 400);
        }
        return value;
    }

    private static ObjectNode request(List<String> values) {
        ObjectNode request = MAPPER.createObjectNode();
        for (int i = 0; i < values.size(); i++) {
            request.put(MEMBERS.get(i), values.get(i));
        }
        return request;
    }
}
