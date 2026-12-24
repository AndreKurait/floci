package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksAddonInstaller;
import io.floci.aws.services.eks.EksAddonService;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AddonNamespaceConfig;
import io.floci.aws.services.eks.model.AddonPodIdentityAssociation;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import io.floci.aws.services.eks.model.UpdateAddonRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Provisions {@code AWS::EKS::Addon} as CreateAddon and UpdateAddon do, and waits for the add-on to be installed.
 * {@code Ref} is the cluster's and the add-on's name, {@code cluster|addon}. {@code ClusterName}, {@code AddonName}
 * and {@code NamespaceConfig} are create-only. An update sends what the template changed; UpdateAddon has no way to say
 * that a property was dropped, so the add-on keeps its value. With {@code PreserveOnDelete}, the add-on's software
 * stays on the cluster when the stack deletes the add-on.
 */
@ApplicationScoped
public class EksAddonCfnProvisioner extends EksMemberProvisioner {

    private static final String TYPE = "AWS::EKS::Addon";
    /** The physical ids of the add-ons whose software stays when the stack deletes them, comma separated. */
    static final String PRESERVED_ATTR = CfnRollback.USES_ATTR_PREFIX + "EksPreservedAddons";
    private static final TypeReference<List<AddonPodIdentityAssociation>> ASSOCIATIONS = new TypeReference<>() { };

    private final EksService eks;
    private final EksAddonService addons;
    private final EksAddonInstaller installer;

    @Inject
    public EksAddonCfnProvisioner(EksService eks, EksAddonService addons, EksAddonInstaller installer) {
        this.eks = eks;
        this.addons = addons;
        this.installer = installer;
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
        PropertyChanges changes = ctx.changes(TYPE, props);
        Start start = start(r, ctx, changes);
        JsonNode properties = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String clusterName = text(properties, "ClusterName");
        String addonName = text(properties, "AddonName");
        String role = text(properties, "ServiceAccountRoleArn");
        List<AddonPodIdentityAssociation> associations = associations(properties.path("PodIdentityAssociations"));
        Map<String, String> tags = ReservedTags.stripReservedTags(ctx.resolveTags(props, "Tags"));
        String id = clusterName + "|" + addonName;
        if (start.replaces() && id.equals(start.priorId())) {
            // Only NamespaceConfig changed: the cluster has one add-on of a name until the update is over.
            throw CfnExceptions.customNamedReplacement(addonName);
        }
        Cluster cluster = settledCluster(clusterName);
        Addon live = start.keeps() ? addons.find(cluster, addonName).orElse(null) : null;
        if (live != null) {
            UpdateAddonRequest request = new UpdateAddonRequest(
                    changed(changes, "AddonVersion", ctx) ? text(properties, "AddonVersion") : null,
                    changed(changes, "ServiceAccountRoleArn", ctx) ? role : null,
                    text(properties, "ResolveConflicts"), null,
                    changed(changes, "ConfigurationValues", ctx) ? text(properties, "ConfigurationValues") : null,
                    changed(changes, "PodIdentityAssociations", ctx) ? associations : null);
            update(r, ctx, cluster, live, request, tags);
        } else {
            String namespace = text(properties.path("NamespaceConfig"), "Namespace");
            CreateAddonRequest request = new CreateAddonRequest(addonName, text(properties, "AddonVersion"), role,
                    text(properties, "ResolveConflicts"), null, text(properties, "ConfigurationValues"), tags,
                    associations, namespace == null ? null : new AddonNamespaceConfig(namespace));
            ctx.requireCreate(r, props);
            create(r, ctx, start, () -> {
                installer.create(cluster, request);
                return id;
            }, () -> active(TYPE, id, installer.describe(cluster, addonName),
                    () -> installer.describe(cluster, addonName), Addon::status, Addon::health));
        }
        r.getAttributes().put("Arn", addons.describe(cluster, addonName).addonArn());
        recordPreserved(r, JsonNodes.asBoolean(properties.path("PreserveOnDelete"), false));
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    private void update(StackResource r, ProvisionContext ctx, Cluster cluster, Addon live, UpdateAddonRequest request,
                        Map<String, String> tags) {
        boolean settings = request.addonVersion() != null || request.serviceAccountRoleArn() != null
                || request.configurationValues() != null || request.podIdentityAssociations() != null;
        ObjectNode snapshot = MAPPER.createObjectNode().put("cluster", cluster.getName())
                .put("preserved", r.getAttributes().get(PRESERVED_ATTR));
        if (settings) {
            snapshot.set("addon", MAPPER.valueToTree(live));
        }
        if (request.podIdentityAssociations() != null) {
            snapshot.set("associations", MAPPER.valueToTree(addons.associationsOf(cluster, live)));
        }
        update(r, ctx, live.addonArn(), snapshot, tags, () -> {
            if (settings) {
                addons.update(cluster, live.addonName(), request);
            }
        });
    }

    @Override
    void restore(JsonNode snapshot) {
        if (snapshot.has("addon")) {
            addons.restore(settledCluster(text(snapshot, "cluster")),
                    MAPPER.convertValue(snapshot.get("addon"), Addon.class),
                    snapshot.has("associations") ? MAPPER.convertValue(snapshot.get("associations"), ASSOCIATIONS)
                            : null);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    @Override
    void restoreRecords(StackResource r, JsonNode snapshot) {
        super.restoreRecords(r, snapshot);
        String preserved = text(snapshot, "preserved");
        if (preserved == null) {
            r.getAttributes().remove(PRESERVED_ATTR);
        } else {
            r.getAttributes().put(PRESERVED_ATTR, preserved);
        }
    }

    /** The associations the template names; null when it leaves the property out, which leaves those there are. */
    private static List<AddonPodIdentityAssociation> associations(JsonNode list) {
        return list.isArray() ? list.valueStream().map(item ->
                new AddonPodIdentityAssociation(text(item, "RoleArn"), text(item, "ServiceAccount"))).toList() : null;
    }

    private static Set<String> preserved(StackResource r) {
        String ids = r.getAttributes().get(PRESERVED_ATTR);
        return ids == null ? new TreeSet<>() : new TreeSet<>(Arrays.asList(ids.split(",")));
    }

    /** Records it for the add-on the resource has now; one this update replaces keeps what its template said. */
    private static void recordPreserved(StackResource r, boolean preserve) {
        Set<String> ids = preserved(r);
        if (preserve) {
            ids.add(r.getPhysicalId());
        } else {
            ids.remove(r.getPhysicalId());
        }
        if (ids.isEmpty()) {
            r.getAttributes().remove(PRESERVED_ATTR);
        } else {
            r.getAttributes().put(PRESERVED_ATTR, String.join(",", ids));
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource,
                (type, id, region) -> remove(id, preserved(resource).contains(id)));
    }

    @Override
    public void delete(StackResource resource, String region) {
        String id = resource.getPhysicalId();
        remove(id, id != null && preserved(resource).contains(id));
    }

    /** Undoes a create, so that nothing of the add-on is left whatever its template says of a delete. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        remove(physicalId, false);
    }

    private void remove(String physicalId, boolean preserve) {
        String[] names = physicalId == null ? new String[0] : physicalId.split("\\|", -1);
        if (names.length == 2) {
            activeCluster(names[0]).ifPresent(cluster -> CfnDeletes.safeDelete("EKS add-on", physicalId,
                    () -> installer.delete(cluster, names[1], preserve), "ResourceNotFoundException"));
        }
    }
}
