package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::IdentityPoolRoleAttachment}, the roles an identity pool gives its users, set with one
 * {@code SetIdentityPoolRoles} request. The physical id is the pool's, as
 * <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-cognito-identitypoolroleattachment.html">AWS
 * documents</a>. A create fails for a pool that has roles, which are not the stack's to overwrite.
 */
@ApplicationScoped
public class CognitoIdentityPoolRolesCfnProvisioner implements CfnResourceProvisioner {

    static final String TYPE = "AWS::Cognito::IdentityPoolRoleAttachment";
    private static final String SET_ROLES = "cognito-identity:SetIdentityPoolRoles";
    private static final String SNAPSHOT_ATTR = "__FlociIdentityPoolRolesUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoIdentityService pools;
    private final CfnResourceAccess access;

    @Inject
    public CognitoIdentityPoolRolesCfnProvisioner(CognitoIdentityService pools, CfnResourceAccess access) {
        this.pools = pools;
        this.access = access;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String poolId = ctx.resolveOptional(props, "IdentityPoolId");
        if (poolId == null || poolId.isBlank()) {
            throw invalid("IdentityPoolId is required.");
        }
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && poolId.equals(ctx.priorPhysicalId());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode roles = ctx.engine().resolveNodeOmittingNoValue(props.path("Roles"));
        JsonNode mappings = ctx.engine().resolveNodeOmittingNoValue(props.path("RoleMappings"));
        ObjectNode request = MAPPER.createObjectNode().put("IdentityPoolId", poolId);
        request.set("Roles", MAPPER.valueToTree(roles(roles)));
        request.set("RoleMappings", roleMappings(mappings));

        IdentityPool pool = pools.getIdentityPoolRoles(poolId, ctx.region());
        if (!update && hasRoles(pool)) {
            throw CfnExceptions.alreadyExists(TYPE, poolId);
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
        snapshot.set("roles", MAPPER.valueToTree(pool.getRoles()));
        snapshot.set("roleMappings", pool.getRoleMappings());
        set(request, ctx.region());
        if (update) {
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        r.setPhysicalId(poolId);
        r.getAttributes().put("Id", poolId);
        SettledValues.record(r, digest);
    }

    /** The roles the request passes are asked for in {@link CfnRoleRequests}. */
    private void set(ObjectNode request, String region) {
        access.requireAction(SET_ROLES, SET_ROLES, request, region);
        pools.setIdentityPoolRoles(JsonNodes.asText(request.path("IdentityPoolId")), roles(request.path("Roles")),
                request.path("RoleMappings"), region);
    }

    private static boolean hasRoles(IdentityPool pool) {
        return !pool.getRoles().isEmpty() || (pool.getRoleMappings() != null && !pool.getRoleMappings().isEmpty());
    }

    private static Map<String, String> roles(JsonNode written) {
        requireMap(written, "Roles");
        Map<String, String> roles = new LinkedHashMap<>();
        written.properties().forEach(role -> {
            if (!role.getValue().isString()) {
                throw invalid("Roles must hold role ARNs.");
            }
            roles.put(role.getKey(), role.getValue().stringValue());
        });
        return roles;
    }

    /** By identity provider, which a mapping names itself or is written under. */
    private static ObjectNode roleMappings(JsonNode written) {
        requireMap(written, "RoleMappings");
        ObjectNode mappings = MAPPER.createObjectNode();
        written.properties().forEach(entry -> {
            requireMap(entry.getValue(), entry.getKey());
            ObjectNode mapping = entry.getValue().isObject() ? ((ObjectNode) entry.getValue()).deepCopy()
                    : MAPPER.createObjectNode();
            String provider = JsonNodes.asText(mapping.path("IdentityProvider"), entry.getKey());
            mapping.remove("IdentityProvider");
            if (mappings.has(provider)) {
                throw invalid("RoleMappings name the identity provider " + provider + " twice.");
            }
            mappings.set(provider, mapping);
        });
        return mappings;
    }

    private static void requireMap(JsonNode value, String name) {
        if (!value.isObject() && !value.isMissingNode() && !value.isNull()) {
            throw invalid(name + " must be a map.");
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    /** Leaves the pool without roles, so that it gives nobody credentials. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("identity pool roles", physicalId, () -> {
            if (hasRoles(pools.getIdentityPoolRoles(physicalId, region))) {
                set(MAPPER.createObjectNode().put("IdentityPoolId", physicalId), region);
            }
        }, "ResourceNotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
            ObjectNode request = MAPPER.createObjectNode().put("IdentityPoolId", resource.getPhysicalId());
            request.set("Roles", snapshot.path("roles"));
            request.set("RoleMappings", snapshot.path("roleMappings"));
            String region = CfnRollback.snapshotText(snapshot, "region");
            access.requireAction(SET_ROLES, SET_ROLES, request, region);
            pools.restoreIdentityPoolRoles(resource.getPhysicalId(), roles(snapshot.path("roles")),
                    snapshot.path("roleMappings"), region);
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
        return true;
    }

    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        SettledValues.carryFailedUndo(previous, attempted, SNAPSHOT_ATTR);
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
