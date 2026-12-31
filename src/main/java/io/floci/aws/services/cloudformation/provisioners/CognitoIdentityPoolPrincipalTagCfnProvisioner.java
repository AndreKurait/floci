package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::IdentityPoolPrincipalTag}, the claims of an identity provider's users that become
 * session tags. Its {@code Ref} is the pool's ID and the provider's name.
 */
@ApplicationScoped
public class CognitoIdentityPoolPrincipalTagCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Cognito::IdentityPoolPrincipalTag";
    private static final String SET = "cognito-identity:SetPrincipalTagAttributeMap";
    private static final String SNAPSHOT_ATTR = "__FlociIdentityPoolPrincipalTagUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoIdentityService pools;
    private final CfnResourceAccess access;

    @Inject
    public CognitoIdentityPoolPrincipalTagCfnProvisioner(CognitoIdentityService pools, CfnResourceAccess access) {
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
        boolean update = ctx.isUpdate() && !ctx.changes(TYPE, props).requiresReplacement()
                && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        String digest = SettledValues.digest(props, ctx);
        if (update && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        String poolId = ctx.resolveOptional(props, "IdentityPoolId");
        String provider = ctx.resolveOptional(props, "IdentityProviderName");
        ObjectNode request = MAPPER.createObjectNode().put("IdentityPoolId", poolId)
                .put("IdentityProviderName", provider)
                .put("UseDefaults", Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "UseDefaults")));
        request.set("PrincipalTags", tags(ctx.engine().resolveNodeOmittingNoValue(props.path("PrincipalTags"))));
        String region = ctx.region();
        PrincipalTagAttributeMap held = pools.findPrincipalTagAttributeMap(poolId, provider, region)
                .orElseGet(PrincipalTagAttributeMap::new);
        if (!update && isSet(held)) {
            throw CfnExceptions.alreadyExists(TYPE, poolId + "|" + provider);
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("before", request.deepCopy().put("UseDefaults", held.isUseDefaults())
                .set("PrincipalTags", MAPPER.valueToTree(held.getPrincipalTags())));
        set(request, region);
        if (update) {
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        r.setPhysicalId(poolId + "|" + provider);
        SettledValues.record(r, digest);
    }

    private static ObjectNode tags(JsonNode written) {
        ObjectNode tags = MAPPER.createObjectNode();
        if (!written.isObject() && !written.isMissingNode() && !written.isNull()) {
            throw invalid("PrincipalTags must be a map.");
        }
        written.properties().forEach(tag -> {
            if (!tag.getValue().isValueNode()) {
                throw invalid("PrincipalTags must hold the names of claims.");
            }
            tags.put(tag.getKey(), JsonNodes.asText(tag.getValue()));
        });
        return tags;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private static boolean isSet(PrincipalTagAttributeMap map) {
        return map.isUseDefaults() || !map.getPrincipalTags().isEmpty();
    }

    private void set(JsonNode request, String region) {
        access.require(SET, request, region);
        Map<String, String> tags = new LinkedHashMap<>();
        request.path("PrincipalTags").properties().forEach(tag ->
                tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        pools.setPrincipalTagAttributeMap(JsonNodes.asText(request.path("IdentityPoolId")),
                JsonNodes.asText(request.path("IdentityProviderName")),
                JsonNodes.asBoolean(request.path("UseDefaults"), false), tags, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        int separator = physicalId.indexOf('|');
        if (separator < 0) {
            return;
        }
        String poolId = physicalId.substring(0, separator);
        String provider = physicalId.substring(separator + 1);
        CfnDeletes.safeDelete("identity pool principal tags", physicalId, () -> {
            if (pools.findPrincipalTagAttributeMap(poolId, provider, region).filter(
                    CognitoIdentityPoolPrincipalTagCfnProvisioner::isSet).isPresent()) {
                set(MAPPER.createObjectNode().put("IdentityPoolId", poolId).put("IdentityProviderName", provider)
                        .put("UseDefaults", false), region);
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
            set(snapshot.path("before"), CfnRollback.snapshotText(snapshot, "region"));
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
