package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksPodIdentityAssociationService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreatePodIdentityAssociationRequest;
import io.floci.aws.services.eks.model.PodIdentityAssociation;
import io.floci.aws.services.eks.model.UpdatePodIdentityAssociationRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::EKS::PodIdentityAssociation} as CreatePodIdentityAssociation and UpdatePodIdentityAssociation
 * do. {@code Ref} is the association's ID; the physical id Floci keeps, {@code cluster|id}, also names its cluster.
 * {@code ClusterName}, {@code Namespace} and {@code ServiceAccount} are create-only. An update sends what the template
 * changed; the operation has no way to say that a property was dropped, so the association keeps its value.
 */
@ApplicationScoped
public class EksPodIdentityAssociationCfnProvisioner extends EksMemberProvisioner {

    private static final String TYPE = "AWS::EKS::PodIdentityAssociation";

    private final EksService eks;
    private final EksPodIdentityAssociationService associations;

    @Inject
    public EksPodIdentityAssociationCfnProvisioner(EksService eks, EksPodIdentityAssociationService associations) {
        this.eks = eks;
        this.associations = associations;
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
    public String referenceValue(String physicalId) {
        String[] names = physicalId.split("\\|", -1);
        // A stack from before the type had a provisioner still has a stub until its next update.
        return names.length == 2 ? names[1] : physicalId;
    }

    @Override
    public String publicPhysicalId(String physicalId) {
        return physicalId == null ? null : referenceValue(physicalId);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        PropertyChanges changes = ctx.changes(TYPE, props);
        Start start = start(r, ctx, changes);
        JsonNode properties = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String clusterName = text(properties, "ClusterName");
        String role = text(properties, "RoleArn");
        String targetRole = text(properties, "TargetRoleArn");
        Boolean disableSessionTags = properties.has("DisableSessionTags")
                ? JsonNodes.asBoolean(properties.path("DisableSessionTags"), false) : null;
        String policy = text(properties, "Policy");
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        Cluster cluster = settledCluster(clusterName);
        PodIdentityAssociation live = start.keeps()
                ? associations.find(cluster, referenceValue(start.priorId())).orElse(null) : null;
        if (live != null) {
            update(r, ctx, cluster, live, new UpdatePodIdentityAssociationRequest(
                    changed(changes, "RoleArn", ctx) ? role : null, null,
                    changed(changes, "TargetRoleArn", ctx) ? targetRole : null,
                    changed(changes, "DisableSessionTags", ctx) ? disableSessionTags : null,
                    changed(changes, "Policy", ctx) ? policy : null), tags);
        } else {
            CreatePodIdentityAssociationRequest request = new CreatePodIdentityAssociationRequest(clusterName,
                    text(properties, "Namespace"), text(properties, "ServiceAccount"), role, null, tags, targetRole,
                    disableSessionTags, policy);
            create(r, ctx, start, () -> clusterName + "|" + associations.create(cluster, request).associationId(),
                    NOTHING);
        }
        PodIdentityAssociation association = associations.describe(cluster, referenceValue(r.getPhysicalId()));
        r.getAttributes().put("AssociationArn", association.associationArn());
        r.getAttributes().put("AssociationId", association.associationId());
        r.getAttributes().put("ExternalId", association.externalId());
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void update(StackResource r, ProvisionContext ctx, Cluster cluster, PodIdentityAssociation live,
                        UpdatePodIdentityAssociationRequest request, Map<String, String> tags) {
        boolean settings = request.roleArn() != null || request.targetRoleArn() != null
                || request.disableSessionTags() != null || request.policy() != null;
        ObjectNode snapshot = MAPPER.createObjectNode().put("cluster", cluster.getName());
        if (settings) {
            snapshot.set("association", MAPPER.valueToTree(live));
        }
        update(r, ctx, live.associationArn(), snapshot, tags, () -> {
            if (settings) {
                associations.update(cluster, live.associationId(), request);
            }
        });
    }

    @Override
    void restore(JsonNode snapshot) {
        if (snapshot.has("association")) {
            associations.restore(settledCluster(text(snapshot, "cluster")),
                    MAPPER.convertValue(snapshot.get("association"), PodIdentityAssociation.class));
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        String[] names = physicalId == null ? new String[0] : physicalId.split("\\|", -1);
        if (names.length == 2) {
            activeCluster(names[0]).ifPresent(cluster -> CfnDeletes.safeDelete("EKS Pod Identity association",
                    physicalId, () -> associations.delete(cluster, names[1]), "ResourceNotFoundException"));
        }
    }
}
