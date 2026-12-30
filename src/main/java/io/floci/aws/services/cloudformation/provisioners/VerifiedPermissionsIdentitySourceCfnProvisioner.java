package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsService;
import io.floci.aws.services.verifiedpermissions.model.IdentitySource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::VerifiedPermissions::IdentitySource}, whose tokens a policy store takes as principals: each
 * request needs the permission it needs when it is made directly. {@code Ref} is the id of the identity source alone;
 * the delete also takes Cloud Control's {@code IdentitySourceId|PolicyStoreId}.
 */
@ApplicationScoped
public class VerifiedPermissionsIdentitySourceCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::VerifiedPermissions::IdentitySource";
    private static final String SNAPSHOT_ATTR = CfnRollback.VERIFIED_PERMISSIONS_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final VerifiedPermissionsService verifiedPermissions;
    private final CfnResourceAccess access;
    private final CfnOperationCaller operationCaller;

    @Inject
    public VerifiedPermissionsIdentitySourceCfnProvisioner(VerifiedPermissionsService verifiedPermissions,
                                                           CfnResourceAccess access,
                                                           CfnOperationCaller operationCaller) {
        this.verifiedPermissions = verifiedPermissions;
        this.access = access;
        this.operationCaller = operationCaller;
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
    public Map<String, Set<String>> commaListAttributes() {
        return Map.of(TYPE, Set.of("Details.ClientIds"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        r.getAttributes().remove(SNAPSHOT_ATTR);
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String policyStoreId = ctx.resolveOptional(props, "PolicyStoreId");
        JsonNode configuration = ctx.engine().resolveNodeOmittingNoValue(props.path("Configuration"));
        if (policyStoreId == null || !configuration.isObject()) {
            throw new AwsException("ValidationError", TYPE + " requires "
                    + (policyStoreId == null ? "PolicyStoreId" : "Configuration") + ".", 400);
        }
        ObjectNode request = MAPPER.createObjectNode().put("policyStoreId", policyStoreId);
        request.set(update ? "updateConfiguration" : "configuration",
                ApiShapeConverter.convert(configuration, ApiShapeConverter.OMIT_NULL_PROPERTIES));
        String principalEntityType = ctx.resolveOptional(props, "PrincipalEntityType");
        if (principalEntityType != null) {
            request.put("principalEntityType", principalEntityType);
        }

        if (update) {
            request.put("identitySourceId", identitySourceId(ctx.priorPhysicalId()));
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            requireKey("UpdateIdentitySource", policyStoreId, ctx.region());
            publish(r, update(request, ctx.region(), snapshot));
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        } else {
            access.require("verifiedpermissions:CreateIdentitySource", request, ctx.region());
            requireKey("CreateIdentitySource", policyStoreId, ctx.region());
            publish(r, verifiedPermissions.createIdentitySource(request, ctx.region()));
        }
        SettledValues.record(r, digest);
    }

    /**
     * Has whom the stack acts as use the key of the policy store for {@code operation}, as the caller of the API
     * itself. What puts an update back that a later resource failed asks for nothing.
     */
    private void requireKey(String operation, String policyStoreId, String region) {
        verifiedPermissions.requireKey(operation, policyStoreId, region, operationCaller.caller(region));
    }

    /** Makes the update {@code request} and puts the one that undoes it into {@code snapshot}. */
    private IdentitySource update(ObjectNode request, String region, ObjectNode snapshot) {
        access.require("verifiedpermissions:UpdateIdentitySource", request, region);
        IdentitySource current = verifiedPermissions.getIdentitySource(JsonNodes.asText(request.path("policyStoreId")),
                JsonNodes.asText(request.path("identitySourceId")), region);
        IdentitySource updated = verifiedPermissions.updateIdentitySource(request, region);
        snapshot.putObject("undo").put("policyStoreId", current.policyStoreId())
                .put("identitySourceId", current.identitySourceId())
                .put("principalEntityType", current.principalEntityType())
                .set("updateConfiguration", current.configuration().deepCopy());
        return updated;
    }

    private static void publish(StackResource r, IdentitySource source) {
        r.setPhysicalId(source.identitySourceId());
        r.getAttributes().put("IdentitySourceId", source.identitySourceId());
        JsonNode cognito = source.configuration().path("cognitoUserPoolConfiguration");
        if (cognito.isObject()) {
            r.getAttributes().put("Details.ClientIds", cognito.path("clientIds").valueStream().map(JsonNodes::asText)
                    .collect(Collectors.joining(",")));
            r.getAttributes().put("Details.UserPoolArn", JsonNodes.asText(cognito.path("userPoolArn")));
            r.getAttributes().put("Details.DiscoveryUrl",
                    JsonNodes.asText(cognito.path("issuer")) + "/.well-known/openid-configuration");
            r.getAttributes().put("Details.OpenIdIssuer", "COGNITO");
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = physicalId.indexOf('|');
        String id = identitySourceId(physicalId);
        String policyStoreId = separator < 0 ? verifiedPermissions.policyStoreIdOfIdentitySource(id, region)
                : physicalId.substring(separator + 1);
        if (policyStoreId == null) {
            return;
        }
        CfnDeletes.safeDelete("identity source", physicalId, () -> {
            access.require("verifiedpermissions:DeleteIdentitySource", MAPPER.createObjectNode()
                    .put("policyStoreId", policyStoreId).put("identitySourceId", id), region);
            requireKey("DeleteIdentitySource", policyStoreId, region);
            verifiedPermissions.deleteIdentitySource(policyStoreId, id, region);
        }, "ResourceNotFoundException");
    }

    private static String identitySourceId(String physicalId) {
        int separator = physicalId.indexOf('|');
        return separator < 0 ? physicalId : physicalId.substring(0, separator);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        SettledValues.forget(resource);
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot != null) {
            publish(resource, update((ObjectNode) snapshot.path("undo"), CfnRollback.snapshotText(snapshot, "region"),
                    MAPPER.createObjectNode()));
            resource.getAttributes().remove(SNAPSHOT_ATTR);
        }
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
