package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ReservedTags;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.model.AccessConfig;
import io.floci.aws.services.eks.model.BlockStorage;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ComputeConfig;
import io.floci.aws.services.eks.model.ControlPlaneScalingConfig;
import io.floci.aws.services.eks.model.CreateClusterRequest;
import io.floci.aws.services.eks.model.ElasticLoadBalancing;
import io.floci.aws.services.eks.model.ErrorDetail;
import io.floci.aws.services.eks.model.KubeApiServerConfig;
import io.floci.aws.services.eks.model.KubeControllerManagerConfig;
import io.floci.aws.services.eks.model.KubeSchedulerConfig;
import io.floci.aws.services.eks.model.KubernetesNetworkConfig;
import io.floci.aws.services.eks.model.LogSetup;
import io.floci.aws.services.eks.model.Logging;
import io.floci.aws.services.eks.model.Nodegroup;
import io.floci.aws.services.eks.model.RemoteNetworkConfig;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.eks.model.RollbackConfig;
import io.floci.aws.services.eks.model.StorageConfig;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateClusterConfigRequest;
import io.floci.aws.services.eks.model.UpdateClusterVersionRequest;
import io.floci.aws.services.eks.model.UpgradePolicy;
import io.floci.aws.services.eks.model.ZonalShiftConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for the EKS control-plane types. {@code AWS::EKS::Cluster} and
 * {@code AWS::EKS::Nodegroup} share one provisioner over {@link EksService} because a nodegroup
 * belongs to a cluster and its delete needs the cluster name, which is stored as a create-time
 * attribute. {@code Ref} returns the cluster name for a Cluster and the nodegroup name for a
 * Nodegroup, matching what the legacy switch published.
 */
@ApplicationScoped
public class EksCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EksCfnProvisioner.class);
    private static final String CLUSTER = "AWS::EKS::Cluster";
    private static final String NODEGROUP = "AWS::EKS::Nodegroup";

    /** Every attribute {@code publish} writes for a cluster. */
    private static final List<String> CLUSTER_ATTRIBUTES =
            List.of("Arn", "Endpoint", "CertificateAuthorityData", "OpenIdConnectIssuerUrl",
                    "ClusterSecurityGroupId");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** Every attribute {@code publishNodegroup} writes for a nodegroup. */
    private static final List<String> NODEGROUP_ATTRIBUTES = List.of("Id", "ClusterName", "NodegroupName", "Arn");
    private static final String SNAPSHOT_ATTR = CfnRollback.EKS_CLUSTER_UPDATE_SNAPSHOT_ATTR;
    /** The cluster properties updateInPlace applies, besides Tags. */
    private static final Set<String> CLUSTER_APPLIED =
            Set.of("ResourcesVpcConfig", "Logging", "AccessConfig", "UpgradePolicy", "ComputeConfig", "StorageConfig",
                    "KubernetesNetworkConfig", "DeletionProtection", "ZonalShiftConfig", "RemoteNetworkConfig",
                    "ControlPlaneScalingConfig", "KubeApiServerConfig", "KubeSchedulerConfig",
                    "KubeControllerManagerConfig", "Version", "Force", "RollbackConfig");
    /** Longer than EksService waits for a node of a new version, whose image is pulled first. */
    private static final Duration VERSION_UPDATE_TIMEOUT = Duration.ofMinutes(30);
    private static final String NODEGROUP_SNAPSHOT_ATTR = CfnRollback.EKS_NODEGROUP_UPDATE_SNAPSHOT_ATTR;
    /** The nodegroup properties updateNodegroupInPlace applies through EksService.updateNodeGroup, besides Tags. */
    private static final Set<String> NODEGROUP_APPLIED =
            Set.of("ScalingConfig", "Labels", "Taints", "UpdateConfig", "NodeRepairConfig", "WarmPoolConfig", "Version",
                    "ReleaseVersion", "LaunchTemplate", "ForceUpdateEnabled");
    /** UpdateConfig's counts, which the registry types as numbers and EKS as integers. */
    private static final Set<String> UPDATE_CONFIG_COUNTS = Set.of("MaxUnavailable", "MaxUnavailablePercentage");
    // The tag keys the last deployment resolved, reserved ones included, as Ec2Tags.recordKeys records
    // them, so an update removes only those and keeps a tag added outside the stack.
    private static final String TAG_KEYS_ATTR = "__FlociEksClusterTagKeys";
    private static final String NODEGROUP_TAG_KEYS_ATTR = "__FlociEksNodegroupTagKeys";

    private final EksService eksService;
    private final CfnOperationCaller operationCaller;

    @Inject
    public EksCfnProvisioner(EksService eksService, CfnOperationCaller operationCaller) {
        this.eksService = eksService;
        this.operationCaller = operationCaller;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, NODEGROUP);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return CLUSTER.equals(resourceType)
                ? properties.identifying(id -> eksService.describeCluster(id.getFirst()) != null) : Optional.empty();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CLUSTER -> provisionCluster(r, props, ctx);
            case NODEGROUP -> provisionNodegroup(r, props, ctx);
            default -> throw new IllegalStateException("Unhandled type: " + r.getResourceType());
        }
    }

    private void provisionCluster(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names
        // no cluster, so the cluster is created as on a first deploy.
        boolean updates = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        // Name, RoleArn, EncryptionConfig, BootstrapSelfManagedAddons, OutpostConfig, the network
        // family and CIDR and the bootstrap admin permission are create-only in the registry: a change
        // to one replaces the cluster.
        PropertyChanges changes = updates ? ctx.changes(CLUSTER, props) : null;
        boolean replaces = changes != null && changes.requiresReplacement();
        String name = ctx.resolveOptional(props, "Name");
        if (name == null || name.isBlank()) {
            // The name is the physical id, so an update that replaces nothing keeps it rather than
            // creating a second cluster and orphaning the first.
            name = updates && !replaces ? ctx.priorPhysicalId()
                    : ctx.generatePhysicalName(r.getLogicalId(), 100, false);
        }
        if (replaces && ctx.reusesPriorEntity(name)) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        Cluster live = updates && !replaces ? liveCluster(ctx.priorPhysicalId()) : null;
        if (live != null) {
            updateInPlace(r, props, ctx, live, changes);
            return;
        }
        CreateClusterRequest request = new CreateClusterRequest();
        request.setName(name);
        request.setVersion(ctx.resolveOptional(props, "Version"));
        request.setRoleArn(ctx.resolveOptional(props, "RoleArn"));
        // Unstripped: createCluster reads the reserved cluster-args tag, then drops it.
        Map<String, String> templateTags = ctx.resolveTags(props, "Tags");
        request.setTags(templateTags);
        request.setEncryptionConfig(createSetting(props, "EncryptionConfig", ctx, new TypeReference<>() { }));
        request.setKubernetesNetworkConfig(createSetting(props, "KubernetesNetworkConfig", ctx, new TypeReference<>() { }));
        request.setComputeConfig(createSetting(props, "ComputeConfig", ctx, new TypeReference<>() { }));
        request.setStorageConfig(createSetting(props, "StorageConfig", ctx, new TypeReference<>() { }));
        request.setResourcesVpcConfig(createSetting(props, "ResourcesVpcConfig", ctx, new TypeReference<>() { }));
        request.setAccessConfig(createSetting(props, "AccessConfig", ctx, new TypeReference<>() { }));
        request.setLogging(logging(props, ctx));
        request.setUpgradePolicy(createSetting(props, "UpgradePolicy", ctx, new TypeReference<>() { }));
        request.setDeletionProtection(createSetting(props, "DeletionProtection", ctx, new TypeReference<>() { }));
        request.setZonalShiftConfig(createSetting(props, "ZonalShiftConfig", ctx, new TypeReference<>() { }));
        request.setRemoteNetworkConfig(createSetting(props, "RemoteNetworkConfig", ctx, new TypeReference<>() { }));
        request.setControlPlaneScalingConfig(
                createSetting(props, "ControlPlaneScalingConfig", ctx, new TypeReference<>() { }));
        request.setKubeApiServerConfig(createSetting(props, "KubeApiServerConfig", ctx, new TypeReference<>() { }));
        request.setKubeSchedulerConfig(createSetting(props, "KubeSchedulerConfig", ctx, new TypeReference<>() { }));
        request.setKubeControllerManagerConfig(
                createSetting(props, "KubeControllerManagerConfig", ctx, new TypeReference<>() { }));
        ctx.requireCreate(r, props);
        // CloudFormation creates the cluster as the identity the stack operation runs as, its creator.
        Cluster created = eksService.createClusterFor(request, operationCaller.caller(ctx.region()),
                operationCaller.principalArn());
        // The cluster this resource named before is gone or replaced; publish writes only what the
        // new one has, so its endpoint and certificate must not outlive it.
        CLUSTER_ATTRIBUTES.forEach(r.getAttributes()::remove);
        publish(r, created);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, templateTags);
        // Its endpoint and certificate authority are there once its control plane answers.
        CfnRollback.guardedCreate(r, ctx, () -> eksService.hasGone(created), () -> eksService.deleteCreated(created),
                () -> publish(r, EksMemberProvisioner.active(CLUSTER, created.getName(), created,
                        () -> eksService.describeCluster(created.getName()), Cluster::getStatus,
                        Cluster::getHealth)));
        if (updates && !replaces) {
            // The cluster the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, SNAPSHOT_ATTR);
        }
        if (ctx.isUpdate()) {
            // The cluster the prior physical id named is deleted once the update commits, and the
            // new one is removed if the update rolls back.
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
        }
    }

    /**
     * A cluster property in its API request shape, or null when the template leaves it out. The
     * template value is read against the type the resource schema declares, so a value of another type
     * fails the resource with CloudFormation's wording. The request model has no ServiceIpv6Cidr member
     * of KubernetesNetworkConfig and no ControlPlaneEgressMode member of ResourcesVpcConfig, so those
     * are not read.
     */
    private static <T> T createSetting(JsonNode props, String name, ProvisionContext ctx, TypeReference<T> type) {
        return apiSetting(CLUSTER, name, readSetting(CLUSTER, props, name, ctx), type);
    }

    /** A nodegroup property in its API request shape, read as {@link #createSetting} reads a cluster's. */
    private static <T> T nodegroupSetting(JsonNode props, String name, ProvisionContext ctx, TypeReference<T> type) {
        return apiSetting(NODEGROUP, name, readSetting(NODEGROUP, props, name, ctx), type);
    }

    private static <T> T apiSetting(String resourceType, String name, JsonNode resolved, TypeReference<T> type) {
        return resolved == null ? null : bound(resourceType, name,
                ApiShapeConverter.convert(resolved, ApiShapeConverter.OMIT_NULL_PROPERTIES), type);
    }

    private static <T> T bound(String resourceType, String name, JsonNode value, TypeReference<T> type) {
        try {
            return MAPPER.convertValue(value, type);
        } catch (IllegalArgumentException | JacksonException e) {
            throw new AwsException("ValidationError", resourceType + " " + name + " is not valid: "
                    + e.getMessage(), 400);
        }
    }

    private static JsonNode readSetting(String resourceType, JsonNode props, String name, ProvisionContext ctx) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode resolved = types.readProperty(resourceType, props, name);
        types.finish();
        return resolved;
    }

    /**
     * Logging in the API shape. The template lists the enabled types as
     * {@code ClusterLogging.EnabledTypes[].Type}; the service disables every type not listed.
     */
    private static Logging logging(JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = readSetting(CLUSTER, props, "Logging", ctx);
        if (resolved == null) {
            return null;
        }
        List<String> enabled = new ArrayList<>();
        JsonNode types = resolved.path("ClusterLogging").path("EnabledTypes");
        types.forEach(entry -> {
            String type = JsonNodes.asText(entry.path("Type"), "");
            if (type.isBlank()) {
                throw new AwsException("ValidationError",
                        "AWS::EKS::Cluster Logging.ClusterLogging.EnabledTypes entry has no Type", 400);
            }
            enabled.add(type);
        });
        return new Logging(List.of(new LogSetup(enabled, true)));
    }

    private void publish(StackResource r, Cluster cluster) {
        r.setPhysicalId(cluster.getName());
        r.getAttributes().put("Arn", cluster.getArn());
        String endpoint = cluster.getEndpoint() == null ? null : eksService.stackEndpoint(cluster);
        if (endpoint != null) {
            r.getAttributes().put("Endpoint", endpoint);
        }
        if (cluster.getResourcesVpcConfig() != null
                && cluster.getResourcesVpcConfig().getClusterSecurityGroupId() != null) {
            r.getAttributes().put("ClusterSecurityGroupId", cluster.getResourcesVpcConfig().getClusterSecurityGroupId());
        }
        if (cluster.getCertificateAuthority() != null && cluster.getCertificateAuthority().getData() != null) {
            r.getAttributes().put("CertificateAuthorityData", cluster.getCertificateAuthority().getData());
        }
        if (cluster.getIdentity() != null && cluster.getIdentity().getOidc() != null
                && cluster.getIdentity().getOidc().getIssuer() != null) {
            r.getAttributes().put("OpenIdConnectIssuerUrl", cluster.getIdentity().getOidc().getIssuer());
        }
    }

    /** The cluster an update starts from, or null when it is gone and the update creates one. */
    private Cluster liveCluster(String name) {
        return orNullWhenGone(() -> eksService.describeCluster(name));
    }

    /** What {@code lookup} returns, or null when it reports the entity gone; any other failure is thrown. */
    private static <T> T orNullWhenGone(Supplier<T> lookup) {
        try {
            return lookup.get();
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        }
    }

    /**
     * The update AWS makes for the properties it does not replace on: the cluster keeps its name.
     * Tags, the endpoint access members of ResourcesVpcConfig, AccessConfig.AuthenticationMode and the other
     * properties of {@link #CLUSTER_APPLIED} are applied, and only when the template's value differs from the live
     * cluster's.
     * The snapshot holds, and the rollback restores, only the config families the update changes, taken from the same
     * read the request is computed from. A rollback leaves a changed Version, as EKS's user guide says of a failed
     * stack update: the cluster is not rolled back to the version before.
     */
    private void updateInPlace(StackResource r, JsonNode props, ProvisionContext ctx, Cluster live,
                               PropertyChanges changes) {
        warnIgnoredChanges("cluster", live.getName(), changes, CLUSTER_APPLIED);
        // One read of the cluster: the request, the snapshot and the apply all start from it.
        Cluster current = currentOr(live);
        UpdateClusterConfigRequest configRequest = configRequest(props, ctx, changes, current);
        UpgradePolicy unstoredPolicy = unstoredPolicy(props, ctx, changes, current);
        UpdateClusterVersionRequest versionRequest = versionRequest(props, ctx, changes, current);
        // A policy of STANDARD can need the newer version first, and the way back to an older version EXTENDED.
        boolean versionFirst = versionRequest != null && configRequest != null && configRequest.upgradePolicy() != null
                && UpgradePolicy.STANDARD.equals(configRequest.upgradePolicy().supportType());
        updateTagsInPlace(r, props, ctx, live.getArn(), live.getTags(), live.getName(), TAG_KEYS_ATTR, SNAPSHOT_ATTR,
                () -> publish(r, live), true, snapshot -> {
                    snapshot.put("name", live.getName());
                    snapshotConfig(snapshot, current, configRequest);
                    snapshotNodeEntry(snapshot, current, configRequest);
                }, () -> {
                    if (versionFirst) {
                        updateVersion(live.getName(), versionRequest);
                    }
                    if (configRequest != null) {
                        applyConfig(live.getName(), configRequest);
                        // The endpoint a stack reads follows the endpoint access the update set.
                        publish(r, currentOr(live));
                    }
                    if (unstoredPolicy != null) {
                        eksService.restoreClusterConfig(live.getName(), null, null, null, unstoredPolicy);
                    }
                    if (versionRequest != null && !versionFirst) {
                        updateVersion(live.getName(), versionRequest);
                    }
                });
    }

    /**
     * The UpdateClusterVersion request for a changed Version, with the template's Force and RollbackConfig, or null
     * when it did not change, the template dropped it or the cluster is on it already. Force and RollbackConfig say
     * how a version changes, so a change to one of them alone sends nothing.
     */
    private static UpdateClusterVersionRequest versionRequest(JsonNode props, ProvisionContext ctx,
                                                              PropertyChanges changes, Cluster live) {
        String version = createSetting(props, "Version", ctx, new TypeReference<>() { });
        Boolean force = createSetting(props, "Force", ctx, new TypeReference<>() { });
        RollbackConfig rollback = createSetting(props, "RollbackConfig", ctx, new TypeReference<>() { });
        return version == null || !changed(changes, "Version", ctx) || version.equals(live.getVersion()) ? null
                : new UpdateClusterVersionRequest(version, null, force, rollback);
    }

    /**
     * Sends the request and waits for its update to end, as CloudFormation does: the cluster is UPDATING, and takes no
     * other change, until a node of the new version answers. An update that fails fails the resource with its errors.
     */
    private void updateVersion(String name, UpdateClusterVersionRequest request) {
        String updateId = eksService.updateClusterVersion(name, request).id();
        Update ended = EksMemberProvisioner.settled("cluster " + name, VERSION_UPDATE_TIMEOUT,
                () -> eksService.describeClusterUpdate(name, updateId),
                update -> "InProgress".equals(update.status()));
        if (!"Successful".equals(ended.status())) {
            throw new AwsException("NotStabilized", "Resource of type '" + CLUSTER + "' with identifier '" + name
                    + "' did not stabilize: its update to Kubernetes " + request.version() + " is " + ended.status()
                    + ". " + ended.errors().stream().map(ErrorDetail::errorMessage).collect(Collectors.joining(" ")),
                    400);
        }
    }

    /**
     * Sends the request, with a list change apart from an endpoint change: UpdateClusterConfig takes one type of
     * VPC update per request.
     */
    private void applyConfig(String name, UpdateClusterConfigRequest request) {
        ResourcesVpcConfig vpc = request.resourcesVpcConfig();
        if (vpc == null || vpc.getEndpointPublicAccess() == null
                || (vpc.getSubnetIds() == null && vpc.getSecurityGroupIds() == null)) {
            eksService.updateClusterConfig(name, request);
            return;
        }
        ResourcesVpcConfig lists = new ResourcesVpcConfig();
        lists.setSubnetIds(vpc.getSubnetIds());
        lists.setSecurityGroupIds(vpc.getSecurityGroupIds());
        ResourcesVpcConfig endpoint = vpc.copy();
        endpoint.setSubnetIds(null);
        endpoint.setSecurityGroupIds(null);
        eksService.updateClusterConfig(name, request.withResourcesVpcConfig(endpoint));
        eksService.updateClusterConfig(name, new UpdateClusterConfigRequest(lists, null, null, null, null));
    }

    /**
     * The policy an unchanged template declares for a cluster created before Floci kept the policy, whose create
     * therefore never stored it, or null. It is written as that create would have written it, without
     * UpdateClusterConfig's rules, and stays when the update rolls back. A changed policy goes through
     * UpdateClusterConfig instead, and a cluster that holds a policy keeps it, as one changed outside the stack does.
     */
    private static UpgradePolicy unstoredPolicy(JsonNode props, ProvisionContext ctx, PropertyChanges changes,
                                                Cluster live) {
        if (live.hasStoredUpgradePolicy() || changed(changes, "UpgradePolicy", ctx)) {
            return null;
        }
        UpgradePolicy declared = createSetting(props, "UpgradePolicy", ctx, new TypeReference<>() { });
        return declared == null || !UpgradePolicy.SUPPORT_TYPES.contains(declared.supportType())
                || declared.supportType().equals(live.getUpgradePolicy().supportType()) ? null : declared;
    }

    /**
     * Nothing create-only changed on the in-place path, so every other property the engine reports
     * as added, changed or dropped is one EksService has no call to apply: it is accepted with a
     * warning. Tags are applied by {@link #updateTagsInPlace}, and {@code applied} names the others the caller applies.
     */
    private static void warnIgnoredChanges(String kind, String name, PropertyChanges changes, Set<String> applied) {
        List<String> ignored = new ArrayList<>();
        for (PropertyChanges.PropertyChange change : changes.byName().values()) {
            if (change.kind() != PropertyChanges.Kind.UNCHANGED && !"Tags".equals(change.name())
                    && !applied.contains(change.name())) {
                ignored.add(change.name());
            }
        }
        if (!ignored.isEmpty()) {
            LOG.warnv("EKS {0} {1}: in-place modification is not supported, changes to {2} are ignored",
                    kind, name, String.join(", ", ignored));
        }
    }

    /**
     * The tag half of an in-place update, shared by cluster and nodegroup: drives the tags the stack
     * owns to the template's, snapshots them for the rollback and publishes the live entity.
     * {@code warnReserved} reports a reserved tag change that is ignored, for a type that reads one at create,
     * {@code snapshotExtra} adds what else the rollback restores and {@code applyExtra} runs with the tag
     * convergence when the update is applied.
     */
    private void updateTagsInPlace(StackResource r, JsonNode props, ProvisionContext ctx, String arn,
                                   Map<String, String> currentTags, String name, String keysAttr,
                                   String snapshotAttr, Runnable publish, boolean warnReserved,
                                   Consumer<ObjectNode> snapshotExtra, Runnable applyExtra) {
        Map<String, String> templateTags = ctx.resolveTags(props, "Tags");
        Map<String, String> desired = ReservedTags.stripReservedTags(templateTags);
        Map<String, String> liveTags = currentTags == null ? Map.of() : currentTags;
        // The keys the last deployment wrote, as it resolved them; see Ec2Tags.ownedKeys.
        Set<String> recorded = Ec2Tags.ownedKeys(r, keysAttr, ctx);
        Set<String> owned = userKeys(recorded);
        if (warnReserved) {
            warnReservedTagChanges(name, templateTags, desired, recorded, owned);
        }
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("arn", arn);
        snapshotExtra.accept(snapshot);
        Ec2Tags.snapshotOwned(snapshot, owned, desired, liveTags, r.getAttributes().get(keysAttr));
        publish.run();
        r.getAttributes().put(snapshotAttr, snapshot.toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restore(r, snapshot, keysAttr), () -> {
            applyExtra.run();
            if (!ctx.leavesTags(r)) {
                converge(arn, ctx.givenTags(r, desired), MovedTags.dropped(owned, desired));
            }
            Ec2Tags.recordKeys(r, keysAttr, templateTags);
        });
    }

    /** Only a reserved key added or removed is seen: the record holds keys, not values. */
    private static void warnReservedTagChanges(String name, Map<String, String> templateTags,
                                               Map<String, String> desired, Set<String> recorded, Set<String> owned) {
        Set<String> reservedNow = new TreeSet<>(templateTags.keySet());
        reservedNow.removeAll(desired.keySet());
        Set<String> reservedBefore = new TreeSet<>(recorded);
        reservedBefore.removeAll(owned);
        Set<String> reservedChanged = new TreeSet<>(reservedNow);
        reservedChanged.addAll(reservedBefore);
        reservedChanged.removeIf(key -> reservedNow.contains(key) && reservedBefore.contains(key));
        reservedChanged.forEach(key -> LOG.warnv(
                "EKS cluster {0}: the reserved tag {1} is read at create only, the change on update is ignored",
                name, key));
    }

    /**
     * The UpdateClusterConfig request for the families whose changed template value differs from the live
     * cluster, or null when none does. A member the template dropped is read as its AWS default: public access
     * on, private access off, every address allowed, no log type exported and extended support; floci applies that
     * default itself.
     * A dropped AuthenticationMode asks for nothing, as a mode cannot be moved back, and neither does a dropped
     * DeletionProtection, ZonalShiftConfig or ControlPlaneScalingConfig: CloudFormation's reference names no value
     * they return to. Neither does a dropped Kubernetes control plane setting: EKS's user guide says one left out of
     * an update keeps its value. RemoteNetworkConfig can be removed, says the reference, so a dropped one is.
     * A subnet or security group list is named only when it differs from the live cluster's, a dropped list counting
     * as an empty one, so an unchanged list does not turn an endpoint change into a second type of update.
     */
    private UpdateClusterConfigRequest configRequest(JsonNode props, ProvisionContext ctx, PropertyChanges changes,
                                                     Cluster live) {
        ResourcesVpcConfig vpc = null;
        Logging logging = null;
        AccessConfig access = null;
        UpgradePolicy upgradePolicy = null;
        ResourcesVpcConfig current = live.getResourcesVpcConfig();
        if (changed(changes, "ResourcesVpcConfig", ctx) && current != null) {
            ResourcesVpcConfig desired = createSetting(props, "ResourcesVpcConfig", ctx, new TypeReference<>() { });
            boolean publicAccess = desired == null || desired.getEndpointPublicAccess() == null
                    || desired.getEndpointPublicAccess();
            boolean privateAccess = desired != null && Boolean.TRUE.equals(desired.getEndpointPrivateAccess());
            List<String> cidrs = desired == null || desired.getPublicAccessCidrs() == null
                    ? EksService.defaultPublicAccessCidrs(live) : desired.getPublicAccessCidrs();
            List<String> subnets = desired == null ? null
                    : desired.getSubnetIds() == null ? List.of() : desired.getSubnetIds();
            List<String> securityGroups = desired == null ? null
                    : desired.getSecurityGroupIds() == null ? List.of() : desired.getSecurityGroupIds();
            boolean listsDiffer = desired != null && (differs(subnets, current.getSubnetIds())
                    || differs(securityGroups, current.getSecurityGroupIds()));
            boolean endpointDiffers = publicAccess != Boolean.TRUE.equals(current.getEndpointPublicAccess())
                    || privateAccess != Boolean.TRUE.equals(current.getEndpointPrivateAccess())
                    || differs(cidrs, current.getPublicAccessCidrs());
            if (listsDiffer || endpointDiffers) {
                vpc = new ResourcesVpcConfig();
                // UpdateClusterConfig records a list it is named as its own update and refuses it beside an
                // endpoint member, so each is named only when it changed; applyConfig sends both kinds apart.
                if (endpointDiffers) {
                    vpc.setEndpointPublicAccess(publicAccess);
                    vpc.setEndpointPrivateAccess(privateAccess);
                    vpc.setPublicAccessCidrs(cidrs);
                }
                vpc.setSubnetIds(differs(subnets, current.getSubnetIds()) ? subnets : null);
                vpc.setSecurityGroupIds(differs(securityGroups, current.getSecurityGroupIds()) ? securityGroups : null);
            }
        }
        if (changed(changes, "Logging", ctx)) {
            Logging enabled = logging(props, ctx);
            List<String> on = enabled == null ? List.of() : enabled.getClusterLogging().get(0).getTypes();
            if (!new HashSet<>(on).equals(EksService.enabledLogTypes(live.getLogging()))) {
                List<String> off = new ArrayList<>(EksService.ALL_LOG_TYPES);
                off.removeAll(on);
                List<LogSetup> entries = new ArrayList<>();
                if (!on.isEmpty()) {
                    entries.add(new LogSetup(on, true));
                }
                if (!off.isEmpty()) {
                    entries.add(new LogSetup(off, false));
                }
                logging = new Logging(entries);
            }
        }
        if (changed(changes, "AccessConfig", ctx)) {
            AccessConfig desired = createSetting(props, "AccessConfig", ctx, new TypeReference<>() { });
            AccessConfig liveAccess = live.getAccessConfig();
            if (desired != null && desired.authenticationMode() != null && (liveAccess == null
                    || !desired.authenticationMode().equals(liveAccess.authenticationMode()))) {
                access = new AccessConfig(desired.authenticationMode(), null);
            }
        }
        if (changed(changes, "UpgradePolicy", ctx)) {
            UpgradePolicy desired = createSetting(props, "UpgradePolicy", ctx, new TypeReference<>() { });
            String supportType = desired == null || desired.supportType() == null
                    ? UpgradePolicy.EXTENDED : desired.supportType();
            if (!supportType.equals(live.getUpgradePolicy().supportType())) {
                upgradePolicy = new UpgradePolicy(supportType);
            }
        }
        Boolean protection = null;
        if (changed(changes, "DeletionProtection", ctx)) {
            Boolean desired = createSetting(props, "DeletionProtection", ctx, new TypeReference<>() { });
            protection = desired == null || desired == live.isDeletionProtection() ? null : desired;
        }
        ZonalShiftConfig zonalShift = null;
        if (changed(changes, "ZonalShiftConfig", ctx)) {
            ZonalShiftConfig desired = createSetting(props, "ZonalShiftConfig", ctx, new TypeReference<>() { });
            zonalShift = desired == null || desired.enabled() == null
                    || desired.enabled() == ZonalShiftConfig.zonalShiftOn(live.getZonalShiftConfig()) ? null : desired;
        }
        RemoteNetworkConfig remoteNetworks = null;
        if (changed(changes, "RemoteNetworkConfig", ctx)) {
            RemoteNetworkConfig desired = RemoteNetworkConfig.named(
                    createSetting(props, "RemoteNetworkConfig", ctx, new TypeReference<>() { }));
            if (!Objects.equals(desired, live.getRemoteNetworkConfig())) {
                remoteNetworks = desired == null ? RemoteNetworkConfig.REMOVED : desired;
            }
        }
        ControlPlaneScalingConfig scaling = null;
        if (changed(changes, "ControlPlaneScalingConfig", ctx)) {
            ControlPlaneScalingConfig desired =
                    createSetting(props, "ControlPlaneScalingConfig", ctx, new TypeReference<>() { });
            scaling = desired == null || desired.tier() == null || desired.tier().equals(
                    ControlPlaneScalingConfig.tierOf(live.getControlPlaneScalingConfig())) ? null : desired;
        }
        KubeApiServerConfig apiServer = null;
        if (changed(changes, "KubeApiServerConfig", ctx)) {
            KubeApiServerConfig desired = createSetting(props, "KubeApiServerConfig", ctx, new TypeReference<>() { });
            KubeApiServerConfig now = KubeApiServerConfig.of(live.getKubeApiServerConfig());
            apiServer = now.with(desired).equals(now) ? null : desired;
        }
        KubeSchedulerConfig scheduler = null;
        if (changed(changes, "KubeSchedulerConfig", ctx)) {
            KubeSchedulerConfig desired = createSetting(props, "KubeSchedulerConfig", ctx, new TypeReference<>() { });
            KubeSchedulerConfig now = KubeSchedulerConfig.of(live.getKubeSchedulerConfig());
            scheduler = now.with(desired).equals(now) ? null : desired;
        }
        KubeControllerManagerConfig controllerManager = null;
        if (changed(changes, "KubeControllerManagerConfig", ctx)) {
            KubeControllerManagerConfig desired =
                    createSetting(props, "KubeControllerManagerConfig", ctx, new TypeReference<>() { });
            KubeControllerManagerConfig now = KubeControllerManagerConfig.of(live.getKubeControllerManagerConfig());
            controllerManager = now.with(desired).equals(now) ? null : desired;
        }
        AutoModeChange autoMode = autoModeChange(props, ctx, changes, live);
        UpdateClusterConfigRequest request = new UpdateClusterConfigRequest(vpc, logging, access, upgradePolicy, null,
                autoMode == null ? null : autoMode.compute(), autoMode == null ? null : autoMode.storage(),
                autoMode == null ? null : autoMode.network(), protection, zonalShift, remoteNetworks, scaling,
                apiServer, scheduler, controllerManager);
        return request.namesNoSetting() ? null : request;
    }

    /** The EKS Auto Mode members of an UpdateClusterConfig request. */
    private record AutoModeChange(ComputeConfig compute, StorageConfig storage, KubernetesNetworkConfig network) { }

    /**
     * The EKS Auto Mode change the template asks for, or null when it asks for none. ComputeConfig, StorageConfig
     * and KubernetesNetworkConfig.ElasticLoadBalancing are updated in place, not create-only, and go to
     * UpdateClusterConfig together, as its Auto Mode members: one the template drops is read as disabled. The
     * request is sent only when it changes the live cluster's configuration, as {@link EksService#changesAutoMode}
     * decides with UpdateClusterConfig's own rules, and names the node role {@link EksService#keepingNodeRole}
     * keeps.
     */
    private static AutoModeChange autoModeChange(JsonNode props, ProvisionContext ctx, PropertyChanges changes,
                                                 Cluster live) {
        if (!changed(changes, "ComputeConfig", ctx) && !changed(changes, "StorageConfig", ctx)
                && !loadBalancingChanged(changes)) {
            return null;
        }
        ComputeConfig compute = createSetting(props, "ComputeConfig", ctx, new TypeReference<>() { });
        StorageConfig storage = createSetting(props, "StorageConfig", ctx, new TypeReference<>() { });
        KubernetesNetworkConfig declaredNetwork =
                createSetting(props, "KubernetesNetworkConfig", ctx, new TypeReference<>() { });
        ElasticLoadBalancing loadBalancing = declaredNetwork == null || declaredNetwork.getElasticLoadBalancing() == null
                ? new ElasticLoadBalancing(false) : declaredNetwork.getElasticLoadBalancing();
        compute = compute == null ? new ComputeConfig(false, null, null) : compute;
        storage = storage == null || storage.blockStorage() == null ? new StorageConfig(new BlockStorage(false)) : storage;
        if (!EksService.changesAutoMode(live, compute, storage, loadBalancing)) {
            return null;
        }
        // A role the template leaves out is the live one; UpdateClusterConfig refuses node pools named without one.
        compute = EksService.keepingNodeRole(live, compute);
        KubernetesNetworkConfig network = new KubernetesNetworkConfig();
        network.setElasticLoadBalancing(loadBalancing);
        return new AutoModeChange(compute, storage, network);
    }

    /**
     * Whether KubernetesNetworkConfig's ElasticLoadBalancing is what changed. Its other members are create-only
     * (IpFamily, ServiceIpv4Cidr) or not applied (ServiceIpv6Cidr), so a change to one of them asks for no Auto Mode
     * change, and doesn't turn off Auto Mode a cluster got outside the stack.
     */
    private static boolean loadBalancingChanged(PropertyChanges changes) {
        if (!changed(changes, "KubernetesNetworkConfig")) {
            return false;
        }
        PropertyChanges.PropertyChange change = changes.byName().get("KubernetesNetworkConfig");
        JsonNode prior = change.prior() == null ? null : change.prior().get("ElasticLoadBalancing");
        JsonNode current = change.current() == null ? null : change.current().get("ElasticLoadBalancing");
        return !Objects.equals(prior, current);
    }

    private static boolean changed(PropertyChanges changes, String name) {
        return !changes.unchanged().contains(name) && changes.kindOf(name) != null;
    }

    /**
     * As above, and also for a property the template says as before but whose value moved with a resource it reads:
     * the latest version of a launch template, or the ID of a resource this update replaces.
     */
    static boolean changed(PropertyChanges changes, String name, ProvisionContext ctx) {
        PropertyChanges.PropertyChange change = changes.byName().get(name);
        if (change == null || change.kind() != PropertyChanges.Kind.UNCHANGED) {
            return changed(changes, name);
        }
        return !Objects.equals(ctx.priorEngine().resolveNodeOmittingNoValue(change.prior()),
                ctx.engine().resolveNodeOmittingNoValue(change.current()));
    }

    private static boolean differs(List<String> desired, List<String> live) {
        return desired != null && !new HashSet<>(desired).equals(new HashSet<>(live == null ? List.of() : live));
    }

    /** The cluster as it is now, or {@code live} when it cannot be read again. */
    private Cluster currentOr(Cluster live) {
        Cluster current = liveCluster(live.getName());
        return current == null ? live : current;
    }

    /**
     * Saves the live value of each family {@code request} changes, and only those, so the rollback restores
     * only what this update wrote and leaves a family another writer changed since untouched. A null request
     * (a tag-only update) saves no config.
     */
    private static void snapshotConfig(ObjectNode snapshot, Cluster live, UpdateClusterConfigRequest request) {
        if (request == null) {
            return;
        }
        ResourcesVpcConfig vpc = live.getResourcesVpcConfig();
        if (request.resourcesVpcConfig() != null && vpc != null) {
            ObjectNode endpoint = MAPPER.valueToTree(vpc);
            // The lists go back only when this update names them, as the other families do.
            if (request.resourcesVpcConfig().getSubnetIds() == null) {
                endpoint.remove("subnetIds");
            }
            if (request.resourcesVpcConfig().getSecurityGroupIds() == null) {
                endpoint.remove("securityGroupIds");
            }
            snapshot.set("endpoint", endpoint);
        }
        // A cluster that never set logging reports the default, which is what a rollback puts back.
        if (request.logging() != null) {
            snapshot.set("logging", MAPPER.valueToTree(EksService.withReportedDefaults(live).getLogging()));
        }
        if (request.accessConfig() != null && live.getAccessConfig() != null
                && live.getAccessConfig().authenticationMode() != null) {
            snapshot.put("authenticationMode", live.getAccessConfig().authenticationMode());
        }
        if (request.upgradePolicy() != null) {
            snapshot.set("upgradePolicy", MAPPER.valueToTree(live.getUpgradePolicy()));
        }
        if (request.deletionProtection() != null) {
            snapshot.put("deletionProtection", live.isDeletionProtection());
        }
        // Null for a cluster that had none, which the rollback puts back as such.
        if (request.zonalShiftConfig() != null) {
            snapshot.set("zonalShiftConfig", MAPPER.valueToTree(live.getZonalShiftConfig()));
        }
        if (request.remoteNetworkConfig() != null) {
            snapshot.set("remoteNetworkConfig", MAPPER.valueToTree(live.getRemoteNetworkConfig()));
        }
        if (request.controlPlaneScalingConfig() != null) {
            snapshot.set("controlPlaneScalingConfig", MAPPER.valueToTree(live.getControlPlaneScalingConfig()));
        }
        if (request.kubeApiServerConfig() != null || request.kubeSchedulerConfig() != null
                || request.kubeControllerManagerConfig() != null) {
            ObjectNode components = snapshot.putObject("controlPlaneComponents");
            components.set("apiServer", MAPPER.valueToTree(live.getKubeApiServerConfig()));
            components.set("scheduler", MAPPER.valueToTree(live.getKubeSchedulerConfig()));
            components.set("controllerManager", MAPPER.valueToTree(live.getKubeControllerManagerConfig()));
        }
        if (request.changesAutoMode()) {
            ObjectNode autoMode = snapshot.putObject("autoMode");
            autoMode.set("compute", MAPPER.valueToTree(live.getComputeConfig()));
            autoMode.set("storage", MAPPER.valueToTree(live.getStorageConfig()));
            KubernetesNetworkConfig network = live.getKubernetesNetworkConfig();
            autoMode.set("loadBalancing", MAPPER.valueToTree(network == null ? null : network.getElasticLoadBalancing()));
        }
    }

    /**
     * Names the node role of a cluster with EKS Auto Mode compute when it has no access entry before a request that
     * makes EKS give it one, so the rollback takes that one back. An entry it has already is not the update's.
     */
    private void snapshotNodeEntry(ObjectNode snapshot, Cluster live, UpdateClusterConfigRequest request) {
        if (request == null || !request.changesAutoMode() && request.accessConfig() == null) {
            return;
        }
        ComputeConfig compute = request.computeConfig() == null ? live.getComputeConfig() : request.computeConfig();
        if (compute != null && Boolean.TRUE.equals(compute.enabled()) && compute.nodeRoleArn() != null
                && !eksService.hasAccessEntry(live.getName(), compute.nodeRoleArn())) {
            snapshot.put("nodeRoleWithoutEntry", compute.nodeRoleArn());
        }
    }

    /**
     * Drives the tags of a cluster or nodegroup to {@code tags}: the one path an update and its rollback take.
     */
    private void converge(String arn, Map<String, String> tags, Collection<String> managedKeys) {
        CfnRollback.reconcileTags(managedKeys, tags, dropped -> eksService.untagResource(arn, dropped),
                added -> eksService.tagResource(arn, added));
    }

    private static Set<String> userKeys(Set<String> keys) {
        Map<String, String> byKey = new HashMap<>();
        keys.forEach(key -> byKey.put(key, ""));
        return new TreeSet<>(ReservedTags.stripReservedTags(byKey).keySet());
    }

    private void restore(StackResource r, JsonNode snapshot, String keysAttr) {
        converge(CfnRollback.snapshotText(snapshot, "arn"), CfnRollback.snapshotTags(snapshot),
                Ec2Tags.touchedKeys(snapshot));
        String name = CfnRollback.snapshotText(snapshot, "name");
        if (name != null && (snapshot.has("endpoint") || snapshot.has("logging") || snapshot.has("authenticationMode")
                || snapshot.has("upgradePolicy"))) {
            eksService.restoreClusterConfig(name,
                    snapshot.has("endpoint") ? MAPPER.convertValue(snapshot.get("endpoint"), ResourcesVpcConfig.class) : null,
                    snapshot.has("logging") ? MAPPER.convertValue(snapshot.get("logging"), Logging.class) : null,
                    snapshot.has("authenticationMode") ? JsonNodes.asText(snapshot.get("authenticationMode")) : null,
                    snapshot.has("upgradePolicy")
                            ? MAPPER.convertValue(snapshot.get("upgradePolicy"), UpgradePolicy.class) : null);
        }
        if (name != null && snapshot.has("deletionProtection")) {
            eksService.restoreDeletionProtection(name, JsonNodes.asBoolean(snapshot.get("deletionProtection"), false));
        }
        if (name != null && snapshot.has("zonalShiftConfig")) {
            eksService.restoreZonalShift(name,
                    MAPPER.convertValue(snapshot.get("zonalShiftConfig"), ZonalShiftConfig.class));
        }
        if (name != null && snapshot.has("remoteNetworkConfig")) {
            eksService.restoreRemoteNetworks(name,
                    MAPPER.convertValue(snapshot.get("remoteNetworkConfig"), RemoteNetworkConfig.class));
        }
        if (name != null && snapshot.has("controlPlaneScalingConfig")) {
            eksService.restoreControlPlaneScaling(name,
                    MAPPER.convertValue(snapshot.get("controlPlaneScalingConfig"), ControlPlaneScalingConfig.class));
        }
        JsonNode components = snapshot.get("controlPlaneComponents");
        if (name != null && components != null) {
            eksService.restoreControlPlaneComponents(name,
                    MAPPER.convertValue(components.get("apiServer"), KubeApiServerConfig.class),
                    MAPPER.convertValue(components.get("scheduler"), KubeSchedulerConfig.class),
                    MAPPER.convertValue(components.get("controllerManager"), KubeControllerManagerConfig.class));
        }
        JsonNode autoMode = snapshot.get("autoMode");
        if (name != null && autoMode != null) {
            eksService.restoreAutoMode(name, MAPPER.convertValue(autoMode.get("compute"), ComputeConfig.class),
                    MAPPER.convertValue(autoMode.get("storage"), StorageConfig.class),
                    MAPPER.convertValue(autoMode.get("loadBalancing"), ElasticLoadBalancing.class));
        }
        String nodeRole = CfnRollback.snapshotText(snapshot, "nodeRoleWithoutEntry");
        if (name != null && nodeRole != null) {
            eksService.undoAutoModeNodeEntry(name, nodeRole);
        }
        JsonNode nodegroup = snapshot.get("nodegroup");
        if (nodegroup != null) {
            Nodegroup before = MAPPER.convertValue(nodegroup, Nodegroup.class);
            eksService.restoreNodeGroup(before.getClusterName(), before.getNodegroupName(), before);
        }
        Ec2Tags.restoreRecord(r, keysAttr, snapshot);
        Cluster restored = name != null && snapshot.has("endpoint") ? liveCluster(name) : null;
        if (restored != null) {
            // The endpoint a stack reads follows the endpoint access restored.
            publish(r, restored);
        }
    }

    private static String snapshotAttr(StackResource resource) {
        return NODEGROUP.equals(resource.getResourceType()) ? NODEGROUP_SNAPSHOT_ATTR : SNAPSHOT_ATTR;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean nodegroup = NODEGROUP.equals(resource.getResourceType());
        String snapshotAttr = snapshotAttr(resource);
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, snapshotAttr);
        if (snapshot == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        // An entity the update created because the prior one was gone is deleted instead.
        if (CfnRollback.undoCreatedByUpdate(resource, snapshot, snapshotAttr, null,
                (createdId, region) -> delete(resource.getResourceType(), createdId, region))) {
            // The prior entity is gone and these attributes described the one just deleted.
            (nodegroup ? NODEGROUP_ATTRIBUTES : CLUSTER_ATTRIBUTES).forEach(resource.getAttributes()::remove);
            return true;
        }
        // Spent only once the restore succeeded: one that throws leaves it for the next attempt.
        restore(resource, snapshot, nodegroup ? NODEGROUP_TAG_KEYS_ATTR : TAG_KEYS_ATTR);
        resource.getAttributes().remove(snapshotAttr);
        return true;
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(snapshotAttr(resource));
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(snapshotAttr(resource));
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (NODEGROUP.equals(resourceType)) {
            deleteNodegroup(physicalId, Map.of());
            return;
        }
        if (!CLUSTER.equals(resourceType)) {
            throw new IllegalArgumentException("Unsupported resource type: " + resourceType);
        }
        CfnDeletes.safeDelete("EKS cluster", physicalId, () -> eksService.deleteCluster(physicalId),
                "ResourceNotFoundException");
    }

    private void provisionNodegroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(NODEGROUP_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        boolean updates = ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        // CapacityType, NodegroupName, RemoteAccess, NodeRole, ClusterName, InstanceTypes, DiskSize,
        // AmiType and Subnets are create-only in the registry: a change to one replaces the nodegroup.
        PropertyChanges changes = updates ? ctx.changes(NODEGROUP, props) : null;
        boolean replaces = changes != null && changes.requiresReplacement();
        String clusterName = ctx.resolveOptional(props, "ClusterName");
        String[] prior = updates ? nodegroupNames(ctx.priorPhysicalId(), r.getAttributes()) : null;
        if (updates && prior == null) {
            LOG.warnv("EKS nodegroup {0}: the prior physical id names no nodegroup, treated as gone",
                    ctx.priorPhysicalId());
        }
        String nodegroupName = ctx.resolveOptional(props, "NodegroupName");
        if (nodegroupName == null || nodegroupName.isBlank()) {
            // The name is part of the physical id, so an update that replaces nothing keeps it rather
            // than creating a second nodegroup and orphaning the first.
            nodegroupName = prior != null && !replaces ? prior[1]
                    : ctx.generatePhysicalName(r.getLogicalId(), 100, false);
        }
        if (replaces && ctx.reusesPriorEntity(clusterName + "/" + nodegroupName)) {
            throw CfnExceptions.customNamedReplacement(nodegroupName);
        }
        Nodegroup live = prior != null && !replaces ? liveNodegroup(prior[0], prior[1]) : null;
        if (live != null) {
            updateNodegroupInPlace(r, props, ctx, live, changes);
            return;
        }
        Nodegroup request = new Nodegroup();
        request.setNodegroupName(nodegroupName);
        request.setNodeRole(ctx.resolveOptional(props, "NodeRole"));
        request.setSubnets(ctx.resolveStringList(props, "Subnets"));
        request.setAmiType(nodegroupSetting(props, "AmiType", ctx, new TypeReference<>() { }));
        request.setCapacityType(nodegroupSetting(props, "CapacityType", ctx, new TypeReference<>() { }));
        request.setDiskSize(nodegroupSetting(props, "DiskSize", ctx, new TypeReference<>() { }));
        request.setInstanceTypes(nodegroupSetting(props, "InstanceTypes", ctx, new TypeReference<>() { }));
        request.setRemoteAccess(nodegroupSetting(props, "RemoteAccess", ctx, new TypeReference<>() { }));
        readUpdatableSettings(request, props, ctx);
        readVersion(request, props, ctx);
        Map<String, String> templateTags = ctx.resolveTags(props, "Tags");
        request.setTags(ReservedTags.stripReservedTags(templateTags));

        ctx.requireCreate(r, props);
        Nodegroup nodegroup = eksService.createNodeGroup(clusterName, request);
        // The nodegroup this resource named before is gone or replaced; its attributes must not outlive it.
        NODEGROUP_ATTRIBUTES.forEach(r.getAttributes()::remove);
        publishNodegroup(r, nodegroup);
        Ec2Tags.recordKeys(r, NODEGROUP_TAG_KEYS_ATTR, templateTags);
        String made = nodegroup.getNodegroupName();
        CfnRollback.guarded(r, ctx, true, () -> deleteNodegroup(r.getPhysicalId(), r.getAttributes()),
                EksMemberProvisioner.NOTHING, () -> EksMemberProvisioner.active(NODEGROUP, r.getPhysicalId(), nodegroup,
                        () -> eksService.describeNodeGroup(clusterName, made), Nodegroup::getStatus,
                        Nodegroup::getHealth));
        if (updates && !replaces) {
            // The nodegroup the update started from is gone, so this one is the update's to undo.
            CfnRollback.recordCreatedByUpdate(r, ctx, NODEGROUP_SNAPSHOT_ATTR);
        }
        if (ctx.isUpdate()) {
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces);
        }
    }

    /** The settings UpdateNodegroupConfig changes, each left null when the template leaves it out. */
    private static void readUpdatableSettings(Nodegroup request, JsonNode props, ProvisionContext ctx) {
        request.setScalingConfig(nodegroupSetting(props, "ScalingConfig", ctx, new TypeReference<>() { }));
        // The label keys are the template's own, so they keep their case.
        JsonNode labels = readSetting(NODEGROUP, props, "Labels", ctx);
        request.setLabels(labels == null ? null : bound(NODEGROUP, "Labels", labels, new TypeReference<>() { }));
        request.setTaints(nodegroupSetting(props, "Taints", ctx, new TypeReference<>() { }));
        request.setUpdateConfig(updateConfig(props, ctx));
        request.setNodeRepairConfig(nodegroupSetting(props, "NodeRepairConfig", ctx, new TypeReference<>() { }));
        request.setWarmPoolConfig(nodegroupSetting(props, "WarmPoolConfig", ctx, new TypeReference<>() { }));
    }

    /** The settings UpdateNodegroupVersion changes, each left null when the template leaves it out. */
    private static void readVersion(Nodegroup request, JsonNode props, ProvisionContext ctx) {
        request.setVersion(nodegroupSetting(props, "Version", ctx, new TypeReference<>() { }));
        request.setReleaseVersion(nodegroupSetting(props, "ReleaseVersion", ctx, new TypeReference<>() { }));
        request.setLaunchTemplate(nodegroupSetting(props, "LaunchTemplate", ctx, new TypeReference<>() { }));
        // Only its type is checked: it lets an update pass over pods that can't be drained, and floci drains none.
        readSetting(NODEGROUP, props, "ForceUpdateEnabled", ctx);
    }

    /**
     * UpdateConfig in the API shape. The registry types its counts as numbers, which are read as they are, so one a
     * template gives as text, as a parameter's value is, is made the integer EKS takes here.
     */
    private static Object updateConfig(JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = readSetting(NODEGROUP, props, "UpdateConfig", ctx);
        if (!(resolved instanceof ObjectNode config)) {
            return null;
        }
        for (String count : UPDATE_CONFIG_COUNTS) {
            JsonNode value = config.get(count);
            if (value == null) {
                continue;
            }
            try {
                config.put(count, new BigDecimal(JsonNodes.asText(value)).intValueExact());
            } catch (ArithmeticException | NumberFormatException e) {
                throw new AwsException("ValidationError", NODEGROUP + " UpdateConfig." + count
                        + " is not a whole number: " + JsonNodes.asText(value), 400);
            }
        }
        return apiSetting(NODEGROUP, "UpdateConfig", config, new TypeReference<Map<String, Object>>() { });
    }

    private void publishNodegroup(StackResource r, Nodegroup nodegroup) {
        // Ref (and the readOnly Id) is the composite the registry primary identifier declares,
        // clusterName/nodegroupName, matching AWS. The plain names stay as their own attributes:
        // ClusterName and NodegroupName back delete() and Fn::GetAtt.
        String id = nodegroup.getClusterName() + "/" + nodegroup.getNodegroupName();
        r.setPhysicalId(id);
        r.getAttributes().put("Id", id);
        r.getAttributes().put("ClusterName", nodegroup.getClusterName());
        r.getAttributes().put("NodegroupName", nodegroup.getNodegroupName());
        if (nodegroup.getNodegroupArn() != null) {
            r.getAttributes().put("Arn", nodegroup.getNodegroupArn());
        }
    }

    /**
     * {clusterName, nodegroupName} of a nodegroup: from the composite physical id, or, for a plain
     * name a stack from before the composite id holds, from the {@code ClusterName} and
     * {@code NodegroupName} attributes. Null when neither names it.
     */
    private static String[] nodegroupNames(String physicalId, Map<String, String> attributes) {
        int slash = physicalId == null ? -1 : physicalId.indexOf('/');
        if (slash > 0 && slash < physicalId.length() - 1) {
            return new String[] {physicalId.substring(0, slash), physicalId.substring(slash + 1)};
        }
        String cluster = attributes.get("ClusterName");
        String nodegroup = attributes.get("NodegroupName");
        if (cluster != null && !cluster.isBlank() && nodegroup != null && !nodegroup.isBlank()) {
            return new String[] {cluster, nodegroup};
        }
        return null;
    }

    private void deleteNodegroup(String physicalId, Map<String, String> attributes) {
        String[] names = nodegroupNames(physicalId, attributes);
        if (names == null) {
            LOG.warnv("EKS nodegroup {0}: no cluster and nodegroup name to delete it by, treated as gone", physicalId);
            return;
        }
        CfnDeletes.safeDelete("EKS nodegroup", physicalId, () -> eksService.deleteNodeGroup(names[0], names[1]),
                "ResourceNotFoundException");
    }

    /** The nodegroup an update starts from, or null when it or its cluster is gone and the update creates one. */
    private Nodegroup liveNodegroup(String clusterName, String nodegroupName) {
        return orNullWhenGone(() -> eksService.describeNodeGroup(clusterName, nodegroupName));
    }

    /**
     * The update AWS makes for the properties it does not replace on: the nodegroup keeps its name. Tags and the
     * settings of UpdateNodegroupConfig and UpdateNodegroupVersion are applied, each only when the template's value
     * changed: CloudFormation's reference names no value a dropped one returns to, so it stays as it is.
     * ForceUpdateEnabled goes with a version update and has nothing to force, as floci drains no node.
     */
    private void updateNodegroupInPlace(StackResource r, JsonNode props, ProvisionContext ctx, Nodegroup live,
                                        PropertyChanges changes) {
        warnIgnoredChanges("nodegroup", live.getNodegroupName(), changes, NODEGROUP_APPLIED);
        Nodegroup request = nodegroupChanges(props, ctx, live, changes);
        updateTagsInPlace(r, props, ctx, live.getNodegroupArn(), live.getTags(), live.getNodegroupName(),
                NODEGROUP_TAG_KEYS_ATTR, NODEGROUP_SNAPSHOT_ATTR, () -> publishNodegroup(r, live), false, snapshot -> {
                    if (request != null) {
                        snapshot.set("nodegroup", MAPPER.valueToTree(live));
                    }
                }, () -> {
                    if (request != null) {
                        eksService.updateNodeGroup(live.getClusterName(), live.getNodegroupName(), request);
                    }
                });
    }

    /**
     * The changed settings of a nodegroup, or null when none changed. A change to any of Version, ReleaseVersion and
     * LaunchTemplate names all three, as the release a nodegroup gets depends on the others. A launch template the
     * stack declared before Floci applied the property is not the nodegroup's, so a change to it is not sent: the
     * nodegroup would refuse it as one it was not created with.
     */
    private static Nodegroup nodegroupChanges(JsonNode props, ProvisionContext ctx, Nodegroup live,
                                              PropertyChanges changes) {
        Nodegroup declared = new Nodegroup();
        readUpdatableSettings(declared, props, ctx);
        readVersion(declared, props, ctx);
        if (declared.getLaunchTemplate() != null && live.getLaunchTemplate() == null
                && changes.kindOf("LaunchTemplate") != PropertyChanges.Kind.ADDED) {
            LOG.warnv("EKS nodegroup {0}: it was created without the LaunchTemplate its stack declares, which is "
                    + "ignored until the nodegroup is replaced", live.getNodegroupName());
            declared.setLaunchTemplate(null);
        }
        Nodegroup request = new Nodegroup();
        request.setScalingConfig(changed(changes, "ScalingConfig", ctx) ? declared.getScalingConfig() : null);
        request.setLabels(changed(changes, "Labels", ctx) ? declared.getLabels() : null);
        request.setTaints(changed(changes, "Taints", ctx) ? declared.getTaints() : null);
        request.setUpdateConfig(changed(changes, "UpdateConfig", ctx) ? declared.getUpdateConfig() : null);
        request.setNodeRepairConfig(changed(changes, "NodeRepairConfig", ctx) ? declared.getNodeRepairConfig() : null);
        request.setWarmPoolConfig(changed(changes, "WarmPoolConfig", ctx) ? declared.getWarmPoolConfig() : null);
        boolean versionChanged = (changed(changes, "Version", ctx) && declared.getVersion() != null)
                || (changed(changes, "ReleaseVersion", ctx) && declared.getReleaseVersion() != null)
                || (changed(changes, "LaunchTemplate", ctx) && declared.getLaunchTemplate() != null);
        if (versionChanged) {
            request.setVersion(declared.getVersion());
            request.setReleaseVersion(declared.getReleaseVersion());
            request.setLaunchTemplate(declared.getLaunchTemplate());
        }
        boolean any = versionChanged || Stream.of(request.getScalingConfig(), request.getLabels(), request.getTaints(),
                request.getUpdateConfig(), request.getNodeRepairConfig(), request.getWarmPoolConfig())
                .anyMatch(Objects::nonNull);
        return any ? request : null;
    }

    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case CLUSTER -> delete(CLUSTER, resource.getPhysicalId(), region);
            case NODEGROUP -> deleteNodegroup(resource.getPhysicalId(), resource.getAttributes());
            default -> {
                // No other type reaches this provisioner's delete.
            }
        }
    }
}
