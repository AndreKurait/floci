package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityJsonHandler;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.IdentityPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::IdentityPool}. Every property updates in place, with one {@code UpdateIdentityPool}
 * request: "If you don't provide a value for a parameter, Amazon Cognito sets it to its default value"
 * (<a href="https://docs.aws.amazon.com/cognitoidentity/latest/APIReference/API_UpdateIdentityPool.html">API
 * Reference</a>). The pool keeps its name and developer provider name where the template gives none, as the first is
 * required and the second can't be changed, and tags added outside the stack.
 */
@ApplicationScoped
public class CognitoIdentityPoolCfnProvisioner implements CfnResourceProvisioner {

    static final String TYPE = "AWS::Cognito::IdentityPool";
    private static final String TAG_KEYS_ATTR = "__FlociIdentityPoolTagKeys";
    private static final String SNAPSHOT_ATTR = "__FlociIdentityPoolUpdateSnapshot";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoIdentityService pools;
    private final CfnResourceAccess access;

    @Inject
    public CognitoIdentityPoolCfnProvisioner(CognitoIdentityService pools, CfnResourceAccess access) {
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
        if (update && !ctx.writes(TYPE, props)) {
            return;
        }
        String region = ctx.region();
        IdentityPool current = update ? pools.describeIdentityPool(ctx.priorPhysicalId(), region) : null;
        Map<String, String> tags = ctx.resolveTags(props, "IdentityPoolTags");
        // The request takes the pool whole. One that only gets other tags may have been changed outside the stack since.
        ObjectNode request = current != null && ctx.changesTagsAlone(r)
                ? CognitoIdentityJsonHandler.identityPoolNode(current) : request(r, props, current, ctx);
        ObjectNode requestTags = request.putObject("IdentityPoolTags");

        IdentityPool pool;
        if (current == null) {
            tags.forEach(requestTags::put);
            access.require("cognito-identity:CreateIdentityPool", request, region);
            pool = pools.createIdentityPool(CognitoIdentityJsonHandler.parsePool(request), region);
            r.setPhysicalId(pool.getIdentityPoolId());
        } else {
            Map<String, String> all = new LinkedHashMap<>(current.getIdentityPoolTags());
            if (!ctx.leavesTags(r)) {
                all.keySet().removeAll(MovedTags.dropped(Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx), tags));
                all.putAll(ctx.givenTags(r, tags));
            }
            all.forEach(requestTags::put);
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", region)
                    .put("ownedTagKeys", r.getAttributes().get(TAG_KEYS_ATTR));
            snapshot.set("pool", CognitoIdentityJsonHandler.identityPoolNode(current));
            CfnRollback.noteTagsAlone(snapshot, r, ctx);
            pool = update(request, region);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        publish(r, pool);
    }

    private IdentityPool update(ObjectNode request, String region) {
        access.require("cognito-identity:UpdateIdentityPool", request, region);
        return pools.updateIdentityPool(CognitoIdentityJsonHandler.parsePool(request), region);
    }

    private static void publish(StackResource r, IdentityPool pool) {
        r.getAttributes().put("Id", pool.getIdentityPoolId());
        r.getAttributes().put("Name", pool.getIdentityPoolName());
    }

    /** The request without its tags. */
    private static ObjectNode request(StackResource r, JsonNode props, IdentityPool current, ProvisionContext ctx) {
        ObjectNode request = MAPPER.createObjectNode();
        String name = ctx.resolveOptional(props, "IdentityPoolName");
        String developerProvider = ctx.resolveOptional(props, "DeveloperProviderName");
        if (current != null) {
            request.put("IdentityPoolId", current.getIdentityPoolId());
            name = name == null ? current.getIdentityPoolName() : name;
            developerProvider = developerProvider == null ? current.getDeveloperProviderName() : developerProvider;
        }
        request.put("IdentityPoolName", name == null ? ctx.generatePhysicalName(r.getLogicalId(), 128, false) : name);
        if (developerProvider != null) {
            request.put("DeveloperProviderName", developerProvider);
        }
        Boolean guests = flag(ctx.resolveOptional(props, "AllowUnauthenticatedIdentities"),
                "AllowUnauthenticatedIdentities");
        if (guests == null) {
            throw invalid("AllowUnauthenticatedIdentities is required.");
        }
        request.put("AllowUnauthenticatedIdentities", guests);
        Boolean classicFlow = flag(ctx.resolveOptional(props, "AllowClassicFlow"), "AllowClassicFlow");
        if (classicFlow != null) {
            request.put("AllowClassicFlow", classicFlow);
        }

        JsonNode logins = ctx.engine().resolveNodeOmittingNoValue(props.path("SupportedLoginProviders"));
        if (logins.isObject()) {
            request.set("SupportedLoginProviders", logins);
        } else if (!isAbsent(logins)) {
            throw invalid("SupportedLoginProviders must be a map.");
        }
        texts(request, "OpenIdConnectProviderARNs", ctx.resolveStringList(props, "OpenIdConnectProviderARNs"));
        texts(request, "SamlProviderARNs", ctx.resolveStringList(props, "SamlProviderARNs"));

        JsonNode providers = ctx.engine().resolveNodeOmittingNoValue(props.path("CognitoIdentityProviders"));
        if (!providers.isArray() && !isAbsent(providers)) {
            throw invalid("CognitoIdentityProviders must be a list.");
        }
        ArrayNode userPools = request.putArray("CognitoIdentityProviders");
        for (JsonNode provider : providers) {
            String providerName = JsonNodes.asText(provider.path("ProviderName"), null);
            String clientId = JsonNodes.asText(provider.path("ClientId"), null);
            if (providerName == null || clientId == null) {
                throw invalid("CognitoIdentityProviders need a ProviderName and a ClientId.");
            }
            Boolean checked = flag(JsonNodes.asText(provider.path("ServerSideTokenCheck"), null),
                    "ServerSideTokenCheck");
            userPools.addObject().put("ProviderName", providerName).put("ClientId", clientId)
                    .put("ServerSideTokenCheck", Boolean.TRUE.equals(checked));
        }
        return request;
    }

    private static void texts(ObjectNode request, String member, List<String> values) {
        values.forEach(request.putArray(member)::add);
    }

    private static boolean isAbsent(JsonNode value) {
        return value.isMissingNode() || value.isNull();
    }

    private static Boolean flag(String value, String property) {
        if (value == null) {
            return null;
        }
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw invalid(property + " must be true or false.");
        }
        return Boolean.valueOf(value);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("identity pool", physicalId, () -> {
            pools.describeIdentityPool(physicalId, region);
            access.require("cognito-identity:DeleteIdentityPool",
                    MAPPER.createObjectNode().put("IdentityPoolId", physicalId), region);
            pools.deleteIdentityPool(physicalId, region);
        }, "ResourceNotFoundException");
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, SNAPSHOT_ATTR, before -> before.set("pool",
                CognitoIdentityJsonHandler.identityPoolNode(pools.describeIdentityPool(resource.getPhysicalId(),
                        CfnRollback.snapshotText(before, "region")))));
    }

    /** A developer provider name the update set stays, as no request takes it off. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return true;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        IdentityPool current = pools.describeIdentityPool(resource.getPhysicalId(), region);
        ObjectNode request = (ObjectNode) snapshot.path("pool").deepCopy();
        if (CfnRollback.takeTagsAlone(snapshot)) {
            JsonNode tags = request.path("IdentityPoolTags");
            request = CognitoIdentityJsonHandler.identityPoolNode(current);
            request.set("IdentityPoolTags", tags);
        }
        String developerProvider = current.getDeveloperProviderName();
        if (developerProvider != null) {
            request.put("DeveloperProviderName", developerProvider);
        }
        publish(resource, update(request, region));
        resource.getAttributes().put(TAG_KEYS_ATTR, CfnRollback.snapshotText(snapshot, "ownedTagKeys"));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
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
