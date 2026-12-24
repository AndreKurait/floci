package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AssociateIdentityProviderConfigRequest;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest;
import io.floci.aws.services.eks.model.IdentityProviderConfigRequest.IdentityProviderConfig;
import io.floci.aws.services.eks.model.OidcIdentityProviderConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions {@code AWS::EKS::IdentityProviderConfig} as AssociateIdentityProviderConfig does. {@code Ref} is
 * {@code cluster/oidc/name}. Every property but {@code Tags} is create-only. The resource schema has a replacement
 * delete first ({@code delete_then_create}), as a cluster before Kubernetes 1.32 takes one provider: the provider is
 * disassociated, the new one associated, and a failure of either, or of a later resource, gives the cluster the first
 * one again. {@code UpdateReplacePolicy: Retain} leaves it associated.
 */
@ApplicationScoped
public class EksIdentityProviderConfigCfnProvisioner extends EksMemberProvisioner {

    private static final String TYPE = "AWS::EKS::IdentityProviderConfig";

    private final EksService eks;

    @Inject
    public EksIdentityProviderConfigCfnProvisioner(EksService eks) {
        this.eks = eks;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    EksService eks() {
        return eks;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> before = new HashMap<>(r.getAttributes());
        Start start = start(r, ctx, ctx.changes(TYPE, props));
        JsonNode properties = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String type = text(properties, "Type");
        if (!IdentityProviderConfig.OIDC.equals(type)) {
            throw CfnPropertyTypes.modelValidation("#/Type: " + type + " is not a valid enum value)");
        }
        String clusterName = text(properties, "ClusterName");
        String name = memberName(text(properties, "IdentityProviderConfigName"), r, ctx, start);
        String id = clusterName + "/" + type + "/" + name;
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        settledCluster(clusterName);
        OidcIdentityProviderConfig live = start.priorId() == null ? null : find(start.priorId()).orElse(null);
        if (start.keeps() && live != null) {
            update(r, ctx, live.identityProviderConfigArn(), MAPPER.createObjectNode(), tags, NOTHING);
        } else {
            AssociateIdentityProviderConfigRequest request = new AssociateIdentityProviderConfigRequest(
                    provider(name, properties.path("Oidc")), tags, null);
            ctx.requireCreate(r, props);
            create(r, ctx, start, () -> {
                if (live == null || "Retain".equals(r.getUpdateReplacePolicy())) {
                    eks.associateIdentityProviderConfig(clusterName, request);
                } else {
                    replace(r, ctx, live, clusterName, request);
                }
                return id;
            }, NOTHING);
        }
        r.getAttributes().put("IdentityProviderConfigArn", find(id).orElseThrow().identityProviderConfigArn());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
        ReplacementCleanup.record(r, ctx, before, start.replaces());
    }

    private void replace(StackResource r, ProvisionContext ctx, OidcIdentityProviderConfig live, String clusterName,
                         AssociateIdentityProviderConfigRequest request) {
        ctx.requireDelete(r);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.set("removed", MAPPER.valueToTree(live));
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, NOTHING, () -> putBack(snapshot), () -> {
            eks.disassociateIdentityProviderConfig(live.clusterName(), named(live.identityProviderConfigName()));
            eks.associateIdentityProviderConfig(clusterName, request);
        });
    }

    private void putBack(JsonNode snapshot) {
        OidcIdentityProviderConfig removed = removed(snapshot);
        settledCluster(removed.clusterName());
        eks.restoreIdentityProviderConfig(removed.clusterName(), removed);
    }

    private static OidcIdentityProviderConfig removed(JsonNode snapshot) {
        return MAPPER.convertValue(snapshot.get("removed"), OidcIdentityProviderConfig.class);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null || !snapshot.has("removed")) {
            return undoUpdate(resource);
        }
        // The replacement goes first. One with the name of the provider it replaced makes way as that is put back.
        ReplacementCleanup.rollback(resource, this::delete);
        putBack(snapshot);
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return true;
    }

    /** The provider a replacement disassociated is gone; one with its name by now is another resource's. */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        String gone = snapshot == null || !snapshot.has("removed") ? null : physicalId(removed(snapshot));
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, id, region) -> {
            if (!id.equals(gone)) {
                delete(type, id, region);
            }
        });
    }

    private static OidcIdentityProviderConfig provider(String name, JsonNode oidc) {
        Map<String, String> claims = null;
        if (oidc.path("RequiredClaims").isArray()) {
            claims = new LinkedHashMap<>();
            for (JsonNode claim : oidc.path("RequiredClaims")) {
                claims.put(text(claim, "Key"), text(claim, "Value"));
            }
        }
        return new OidcIdentityProviderConfig(name, null, null, text(oidc, "IssuerUrl"), text(oidc, "ClientId"),
                text(oidc, "UsernameClaim"), text(oidc, "UsernamePrefix"), text(oidc, "GroupsClaim"),
                text(oidc, "GroupsPrefix"), claims, null, null);
    }

    private static String physicalId(OidcIdentityProviderConfig provider) {
        return provider.clusterName() + "/" + IdentityProviderConfig.OIDC + "/"
                + provider.identityProviderConfigName();
    }

    private static IdentityProviderConfigRequest named(String name) {
        return new IdentityProviderConfigRequest(IdentityProviderConfig.oidc(name), null);
    }

    private Optional<OidcIdentityProviderConfig> find(String physicalId) {
        String[] names = physicalId.split("/", -1);
        return names.length != 3 ? Optional.empty()
                : found(() -> eks.describeIdentityProviderConfig(names[0], named(names[2])));
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] names = physicalId == null ? new String[0] : physicalId.split("/", -1);
        if (names.length == 3) {
            activeCluster(names[0]).ifPresent(cluster -> CfnDeletes.safeDelete("EKS identity provider config",
                    physicalId, () -> eks.disassociateIdentityProviderConfig(names[0], named(names[2])),
                    "ResourceNotFoundException"));
        }
    }
}
