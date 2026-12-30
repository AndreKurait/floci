package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityJsonHandler;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Provisions {@code AWS::Cognito::IdentityPool}. Each property changes in place, by one {@code UpdateIdentityPool}
 * request with the whole pool, which sets what the template leaves out to its default. The pool keeps its name and
 * its developer provider, which can't be changed once set, where the template gives none.
 */
@ApplicationScoped
public class CognitoIdentityPoolCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::Cognito::IdentityPool";
    private static final String TAG_KEYS_ATTR = "__FlociIdentityPoolTagKeys";
    private static final String SNAPSHOT = CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR;
    private static final int LONGEST_NAME = 128;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoIdentityService pools;

    @Inject
    public CognitoIdentityPoolCfnProvisioner(CognitoIdentityService pools) {
        this.pools = pools;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.endRollbackRetry(r);
        ObjectNode request = (ObjectNode) CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        // Name is read-only too, but AWS's evaluation suite records that a template may set it and that it is ignored.
        CfnExceptions.refuseReadOnly(request, List.of("Id"));
        Map<String, String> tags = ctx.resolveTags(props, "IdentityPoolTags");
        String region = ctx.region();
        IdentityPool pool;
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            pool = updateInPlace(r, ctx, request, tags);
        } else {
            if (!request.has("IdentityPoolName")) {
                request.put("IdentityPoolName", generatedName(r.getLogicalId()));
            }
            pool = pools.createIdentityPool(poolOf(request, tags), region);
        }
        r.setPhysicalId(pool.getIdentityPoolId());
        r.getAttributes().put("Id", pool.getIdentityPoolId());
        r.getAttributes().put("Name", pool.getIdentityPoolName());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private IdentityPool updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode request,
                                       Map<String, String> tags) {
        String region = ctx.region();
        IdentityPool current = pools.describeIdentityPool(ctx.priorPhysicalId(), region);
        Set<String> owned = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", region);
        snapshot.set("pool", CognitoIdentityJsonHandler.identityPoolNode(current));
        Ec2Tags.snapshotOwned(snapshot, owned, tags, current.getIdentityPoolTags(),
                r.getAttributes().get(TAG_KEYS_ATTR));

        request.put("IdentityPoolId", current.getIdentityPoolId());
        if (!request.has("IdentityPoolName")) {
            request.put("IdentityPoolName", current.getIdentityPoolName());
        }
        if (!request.has("DeveloperProviderName")) {
            request.put("DeveloperProviderName", current.getDeveloperProviderName());
        }
        IdentityPool updated = pools.updateIdentityPool(poolOf(request, merged(current, owned, tags)), region);
        r.getAttributes().put(SNAPSHOT, snapshot.toString());
        return updated;
    }

    private static IdentityPool poolOf(JsonNode request, Map<String, String> tags) {
        IdentityPool pool = CognitoIdentityJsonHandler.parsePool(request);
        pool.setIdentityPoolTags(tags);
        return pool;
    }

    /** The tags of {@code current} with {@code tags} in place of those under {@code keys}. */
    private static Map<String, String> merged(IdentityPool current, Set<String> keys, Map<String, String> tags) {
        Map<String, String> merged = new LinkedHashMap<>(current.getIdentityPoolTags());
        merged.keySet().removeAll(keys);
        merged.putAll(tags);
        return merged;
    }

    /** The logical id, an underscore and 12 characters, as CloudFormation names a pool. */
    private static String generatedName(String logicalId) {
        String suffix = "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        int kept = Math.min(logicalId.length(), LONGEST_NAME - suffix.length());
        return logicalId.substring(0, kept) + suffix;
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("Cognito identity pool", physicalId, () -> pools.deleteIdentityPool(physicalId, region),
                "ResourceNotFoundException");
    }

    @Override
    public String snapshotAttribute() {
        return SNAPSHOT;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void restore(StackResource resource, JsonNode snapshot) {
        String region = snapshot.path("region").stringValue();
        JsonNode before = snapshot.path("pool");
        IdentityPool current = pools.describeIdentityPool(resource.getPhysicalId(), region);
        pools.updateIdentityPool(poolOf(before, merged(current, Ec2Tags.touchedKeys(snapshot),
                CfnRollback.snapshotTags(snapshot))), region);
        resource.getAttributes().put("Name", before.path("IdentityPoolName").stringValue());
        Ec2Tags.restoreRecord(resource, TAG_KEYS_ATTR, snapshot);
    }
}
