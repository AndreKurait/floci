package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/**
 * Provisions {@code AWS::VerifiedPermissions::PolicyStoreAlias}, whose physical ID is its name. A stack deletes an
 * alias at once, so that the name is free for the next one.
 */
@ApplicationScoped
public class VerifiedPermissionsAliasCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::VerifiedPermissions::PolicyStoreAlias";
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final VerifiedPermissionsService verifiedPermissions;

    @Inject
    public VerifiedPermissionsAliasCfnProvisioner(VerifiedPermissionsService verifiedPermissions) {
        this.verifiedPermissions = verifiedPermissions;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            return;
        }
        ctx.requireCreate(r, props);
        String name = ctx.resolveOptional(props, "AliasName");
        String store = ctx.resolveOptional(props, "PolicyStoreId");
        if (exists(name, ctx.region())) {
            // The API answers a repeated create with the alias that is there, which is not this stack's.
            throw CfnExceptions.alreadyExists(TYPE, name);
        }
        verifiedPermissions.createAlias(MAPPER.createObjectNode().put("aliasName", name).put("policyStoreId", store),
                ctx.region());
        r.setPhysicalId(name);
    }

    private boolean exists(String name, String region) {
        try {
            verifiedPermissions.getAlias(name, region);
            return true;
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> verifiedPermissions.deleteAlias(
                MAPPER.createObjectNode().put("aliasName", physicalId).put("deletionMode", "HardDelete"), region),
                NOT_FOUND);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        // An update that replaced nothing left the resource as it was.
        ReplacementCleanup.rollback(resource, this::delete);
        return true;
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }
}
