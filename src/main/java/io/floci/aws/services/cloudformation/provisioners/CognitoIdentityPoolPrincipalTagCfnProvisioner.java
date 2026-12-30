package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cognitoidentity.CognitoIdentityJsonHandler;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService;
import io.floci.aws.services.cognitoidentity.model.PrincipalTagAttributeMap;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::Cognito::IdentityPoolPrincipalTag}, the claims of an identity provider's users that become
 * session tags. Its physical id is {@code <identity pool>|<identity provider>}. The API has no delete, so a map that
 * leaves its stack is emptied.
 */
@ApplicationScoped
public class CognitoIdentityPoolPrincipalTagCfnProvisioner implements CfnSnapshotUndo {

    private static final String TYPE = "AWS::Cognito::IdentityPoolPrincipalTag";
    private static final String SNAPSHOT = CfnRollback.COGNITO_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final CognitoIdentityService pools;

    @Inject
    public CognitoIdentityPoolPrincipalTagCfnProvisioner(CognitoIdentityService pools) {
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
        JsonNode given = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        MapAddress at = new MapAddress(given.path("IdentityPoolId").stringValue(),
                given.path("IdentityProviderName").stringValue());
        PrincipalTagAttributeMap held = pools.getPrincipalTagAttributeMap(at.pool(), at.provider(), ctx.region());
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        boolean inPlace = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement();
        if (!inPlace && isSet(held)) {
            throw CfnExceptions.alreadyExists(TYPE, at.physicalId());
        }
        ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
        snapshot.set("map", MAPPER.valueToTree(held));
        set(at, given.path("UseDefaults").booleanValue(false), given.get("PrincipalTags"), ctx.region());
        if (inPlace) {
            r.getAttributes().put(SNAPSHOT, snapshot.toString());
        }
        r.setPhysicalId(at.physicalId());
    }

    private static boolean isSet(PrincipalTagAttributeMap map) {
        return map.isUseDefaults() || !map.getPrincipalTags().isEmpty();
    }

    private void set(MapAddress at, boolean useDefaults, JsonNode tags, String region) {
        pools.setPrincipalTagAttributeMap(at.pool(), at.provider(), useDefaults,
                CognitoIdentityJsonHandler.strictStringMap(tags, "PrincipalTags"), region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!physicalId.contains("|")) {
            return;
        }
        MapAddress at = MapAddress.of(physicalId);
        CfnDeletes.safeDelete("principal tags of a Cognito identity pool", physicalId,
                () -> pools.setPrincipalTagAttributeMap(at.pool(), at.provider(), false, Map.of(), region),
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
        JsonNode map = snapshot.path("map");
        set(MapAddress.of(resource.getPhysicalId()), map.path("useDefaults").booleanValue(), map.get("principalTags"),
                snapshot.path("region").stringValue());
    }

    /** The identity pool and the identity provider a map belongs to; a pool's id has no {@code |}. */
    private record MapAddress(String pool, String provider) {

        static MapAddress of(String physicalId) {
            String[] parts = physicalId.split("\\|", 2);
            return new MapAddress(parts[0], parts[1]);
        }

        String physicalId() {
            return pool + "|" + provider;
        }
    }
}
