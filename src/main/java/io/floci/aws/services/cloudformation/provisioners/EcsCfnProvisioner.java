package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.CapacityProviderStrategyItem;
import io.floci.aws.services.ecs.model.ClusterSetting;
import io.floci.aws.services.ecs.model.CreateServiceRequest;
import io.floci.aws.services.ecs.model.EcsCluster;
import io.floci.aws.services.ecs.model.EcsLoadBalancer;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.NetworkConfiguration;
import io.floci.aws.services.ecs.model.RegisterTaskDefinitionRequest;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for the ECS core types, {@code AWS::ECS::Cluster},
 * {@code AWS::ECS::TaskDefinition} and {@code AWS::ECS::Service}, moved out of the
 * former CloudFormation monolith's switch. Capacity providers live in
 * {@link EcsCapacityCfnProvisioner}.
 */
@ApplicationScoped
public class EcsCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(EcsCfnProvisioner.class);

    private static final String CLUSTER = "AWS::ECS::Cluster";
    private static final String TASK_DEFINITION = "AWS::ECS::TaskDefinition";
    private static final String SERVICE = "AWS::ECS::Service";
    private static final List<String> SNAPSHOTS =
            List.of(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR, CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);

    private static final Set<String> PROPAGATE_TAGS =
            Set.of(EcsService.PROPAGATE_TAGS_SERVICE, EcsService.PROPAGATE_TAGS_TASK_DEFINITION);
    /** The service tag keys the last deployment wrote: the next update removes the ones its template omits. */
    static final String SERVICE_TAG_KEYS_ATTR = "__FlociEcsServiceTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<List<ClusterSetting>> SETTINGS = new TypeReference<>() { };
    private static final TypeReference<Map<String, Object>> MEMBERS = new TypeReference<>() { };
    /** A member the API takes as a map of free keys, and the members it takes as integers. */
    private static final ApiShapeConverter.Rules MEMBER_SHAPE = new ApiShapeConverter.Rules(Map.of(),
            Set.of("Options"), Set.of("Port", "IdleTimeoutSeconds", "PerRequestTimeoutSeconds", "ContainerPort",
            "Weight", "Base", "IngressPortOverride", "SizeInGiB", "Iops", "Throughput", "VolumeInitializationRate",
            "ResolutionSeconds", "TimeoutSeconds", "HealthCheckIntervalSeconds", "HealthCheckPort",
            "HealthCheckTimeoutSeconds", "HealthyThresholdCount", "UnhealthyThresholdCount"), true);
    private static final Set<String> FLAG_MEMBERS = Set.of("enabled", "cloudWatchEncryptionEnabled",
            "s3EncryptionEnabled", "encrypted");
    static final ApiShapeConverter.Rules API_SHAPE = new ApiShapeConverter.Rules(
            Map.of("EFSVolumeConfiguration", "efsVolumeConfiguration",
                    "FSxWindowsFileServerVolumeConfiguration", "fsxWindowsFileServerVolumeConfiguration",
                    "S3FilesVolumeConfiguration", "s3filesVolumeConfiguration",
                    "FilesystemId", "fileSystemId", "IAM", "iam",
                    "ProxyConfigurationProperties", "properties"),
            Set.of("DockerLabels", "DriverOpts", "Labels", "Options"), Set.of(), false);

    private final EcsService ecsService;
    private final EcsJsonHandler ecsJsonHandler;

    @Inject
    public EcsCfnProvisioner(EcsService ecsService, EcsJsonHandler ecsJsonHandler) {
        this.ecsService = ecsService;
        this.ecsJsonHandler = ecsJsonHandler;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CLUSTER, TASK_DEFINITION, SERVICE);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return CLUSTER.equals(resourceType)
                ? properties.identifying(id -> !ecsService.describeClusters(id, region).isEmpty()) : Optional.empty();
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case CLUSTER -> provisionCluster(r, props, ctx);
            case TASK_DEFINITION -> provisionTaskDefinition(r, props, ctx);
            case SERVICE -> provisionService(r, props, ctx);
            default -> throw new IllegalStateException("EcsCfnProvisioner cannot handle " + r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        switch (resourceType) {
            // Only the service's own not-found code is tolerated: a real failure such as
            // ClusterContainsTasksException must still fail the stack delete (#1634).
            case CLUSTER -> CfnDeletes.safeDelete("ECS cluster", physicalId,
                    () -> ecsService.deleteCluster(physicalId, region), "ClusterNotFoundException");
            // An already-missing task definition, for example after a persistent restore that
            // dropped ECS state, surfaces as ClientException "Unable to describe task definition".
            case TASK_DEFINITION -> CfnDeletes.safeDelete("ECS task definition", physicalId,
                    () -> ecsService.deregisterTaskDefinition(physicalId, region), "ClientException");
            case SERVICE -> deleteService(physicalId, region);
            default -> { }
        }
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
        SNAPSHOTS.forEach(resource.getAttributes()::remove);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        SNAPSHOTS.forEach(resource.getAttributes()::remove);
        ReplacementCleanup.clear(resource);
    }

    /**
     * When an update and its own restore both failed, the snapshot is left on the attempted
     * resource only, and the engine puts back the resource it held before. Carried over, it lets
     * ContinueUpdateRollback retry the restore through {@link #rollbackUpdate} instead of finding
     * nothing to put back. A restore that succeeded removed it, so it is here only after a failed one.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        for (String attribute : SNAPSHOTS) {
            String snapshot = attempted.getAttributes().get(attribute);
            if (snapshot != null) {
                previous.getAttributes().put(attribute, snapshot);
            }
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        Map<String, JsonNode> records = new HashMap<>(ChangedMembers.now(resource,
                CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR, before -> CLUSTER.equals(resource.getResourceType())
                        ? before.set("cluster", MAPPER.valueToTree(cluster(resource, before)))
                        : before.set("service", serviceNow(before.path("service")))));
        records.putAll(ChangedMembers.now(resource, CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR, before ->
                before.set("settings", MAPPER.valueToTree(cluster(resource, before).getSettings()))));
        return records;
    }

    private EcsCluster cluster(StackResource resource, JsonNode snapshot) {
        return ecsService.describeClusters(List.of(resource.getPhysicalId()),
                CfnRollback.snapshotText(snapshot, "region")).getFirst();
    }

    private static ObjectNode withUpdate(ObjectNode service, UpdateServiceRequest update, EcsServiceModel held) {
        service.set("update", MAPPER.valueToTree(update));
        return service.set("deploymentConfiguration", MAPPER.valueToTree(held.getDeploymentConfiguration()));
    }

    private JsonNode serviceNow(JsonNode before) {
        EcsServiceModel held = ecsService.serviceByArn(CfnRollback.snapshotText(before, "arn"));
        return withUpdate((ObjectNode) before,
                restoreRequest(MAPPER.convertValue(before.path("update"), UpdateServiceRequest.class), held), held);
    }

    /**
     * A replacement is undone through the cleanup record. Without one, the resource was updated in
     * place and is put back from the snapshots its update took. A cluster without them had nothing
     * changed, as its name is create-only and the create is idempotent; a service without one is
     * reported as not rolled back.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        boolean retagged = MovedTags.restore(resource, this::tagCalls);
        if (CLUSTER.equals(resource.getResourceType())) {
            restoreCluster(resource);
            return true;
        }
        return SERVICE.equals(resource.getResourceType()) ? restoreService(resource) : retagged;
    }

    private MovedTags.Calls tagCalls(String arn, String region) {
        return new MovedTags.Calls(() -> ecsService.storedTags(arn), keys -> ecsService.untagResource(arn, keys),
                tags -> ecsService.tagResource(arn, tags));
    }

    private void restoreCluster(StackResource resource) {
        restoreSettingsSnapshot(resource);
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        if (!CfnRollback.takeTagsAlone(snapshot)) {
            String region = JsonNodes.asText(snapshot.get("region"));
            EcsCluster before = MAPPER.convertValue(snapshot.get("cluster"), EcsCluster.class);
            ecsService.restoreCluster(before, region);
        }
        resource.getAttributes().remove(CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
    }

    /** Puts a service updated in place back; false when its update took no snapshot. */
    private boolean restoreService(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        PriorService prior = MAPPER.convertValue(snapshot.get("service"), PriorService.class);
        if (CfnRollback.takeTagsAlone(snapshot)) {
            restoreServiceTags(prior);
        } else {
            restoreService(prior);
        }
        endServiceUndo(resource);
        return true;
    }

    /** The stack has the tags of its former template again, and an earlier build did not note which. */
    private static void endServiceUndo(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
        if (snapshot != null && snapshot.has("tagKeys")) {
            Ec2Tags.restoreRecord(resource, SERVICE_TAG_KEYS_ATTR, snapshot);
        }
        resource.getAttributes().remove(CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
    }

    private void restoreService(PriorService prior) {
        // Before updateService, as in the update, so the tasks it starts get these when the service propagates them.
        restoreServiceTags(prior);
        UpdateServiceRequest update = prior.update();
        EcsServiceModel restored = ecsService.restoreService(update, prior.region());
        // After updateService, so the exact prior value, none included, is what stays.
        if (prior.restoresDeploymentConfiguration()) {
            ecsService.replaceServiceDeploymentConfiguration(update.getCluster(), update.getService(),
                    prior.deploymentConfiguration(), prior.region());
        }
        ecsService.awaitServiceStable(restored);
    }

    private void restoreServiceTags(PriorService prior) {
        if (prior.changedTags() != null) {
            reconcileServiceTags(prior.arn(), prior.changedTags(), prior.tags());
        } else if (prior.tags() != null) {
            // A snapshot of an earlier build has every tag of the service.
            applyTags(prior.arn(), ecsService.listTagsForResource(prior.arn()), prior.tags(), true);
        }
    }

    private void restoreSettingsSnapshot(StackResource resource) {
        String rawSnapshot = resource.getAttributes().get(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        if (rawSnapshot == null) {
            return;
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(rawSnapshot);
        } catch (JacksonException e) {
            throw new IllegalStateException("Unreadable ECS cluster settings snapshot for "
                    + resource.getLogicalId(), e);
        }
        ecsService.updateClusterSettings(resource.getPhysicalId(),
                MAPPER.convertValue(snapshot.get("settings"), SETTINGS), JsonNodes.asText(snapshot.get("region")));
        resource.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
    }

    /**
     * The cluster name is create-only and the physical id, so a cluster that stays unnamed keeps
     * the name its first execution generated. Removing an explicit name replaces the cluster under
     * a freshly generated name. createCluster is idempotent, which is what makes an unchanged update
     * a no-op here; a new cluster is refused a name that is taken. A new cluster is created with its
     * declared {@code ClusterSettings} and {@code Tags}; an existing one has them applied when they
     * differ, and an in-place update snapshots the prior ones for its rollback. Settings the previous
     * template declared and this one drops are cleared, as a cluster created without them holds none;
     * settings nobody declared stay.
     */
    private void provisionCluster(StackResource r, JsonNode props, ProvisionContext ctx) {
        SNAPSHOTS.forEach(r.getAttributes()::remove);
        NamedChange change = ctx.changes(CLUSTER, props, ctx.resolveOptional(props, "ClusterName"),
                r.getLogicalId(), 255, false, UnaryOperator.identity());
        String clusterName = change.name();
        boolean inPlace = ctx.isUpdate() && !change.replaces();
        List<ClusterSetting> settings = new ArrayList<>();
        JsonNode declared = props != null ? props.get("ClusterSettings") : null;
        JsonNode resolved = declared != null ? ctx.engine().resolveNode(declared) : null;
        if (resolved != null && resolved.isArray()) {
            for (JsonNode item : resolved) {
                // An entry that resolved to AWS::NoValue is not an object.
                if (item.isObject()) {
                    settings.add(new ClusterSetting(JsonNodes.asText(item.path("Name"), null), JsonNodes.asText(item.path("Value"), null)));
                }
            }
        }
        // A new cluster takes its settings at creation; an existing one has them applied below.
        List<EcsCluster> existing = ecsService.describeClusters(List.of(clusterName), ctx.region());
        boolean missing = existing.isEmpty();
        Map<String, String> tags = checkedTags(declaredTags(props, ctx),
                inPlace && !missing ? existing.getFirst().getTags() : null, ctx);
        if (!inPlace || missing) {
            ctx.requireCreate(r, props);
        }
        if (!inPlace && !missing) {
            throw CfnExceptions.alreadyExists(CLUSTER, clusterName);
        }
        EcsCluster cluster = ecsService.createCluster(clusterName, tags.isEmpty() ? null : tags, settings,
                ctx.region());
        if (inPlace) {
            ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
            snapshot.set("cluster", MAPPER.valueToTree(cluster));
            CfnRollback.noteTagsAlone(snapshot, r, ctx);
            r.getAttributes().put(CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        }
        // Settings the previous template declared and this one drops go back to none, which is what a cluster
        // created without ClusterSettings holds; settings nobody declared, put on the cluster outside the
        // stack, stay.
        boolean dropsSettings = inPlace && settings.isEmpty() && ctx.previouslyDeclared("ClusterSettings")
                && cluster.getSettings() != null && !cluster.getSettings().isEmpty();
        boolean leavesSettings = inPlace && ctx.leaves(CLUSTER, props, "ClusterSettings");
        if (dropsSettings || !leavesSettings && !settings.isEmpty() && !settings.equals(cluster.getSettings())) {
            List<ClusterSetting> prior = cluster.getSettings() == null ? null : List.copyOf(cluster.getSettings());
            if (inPlace) {
                ObjectNode snapshot = MAPPER.createObjectNode().put("region", ctx.region());
                snapshot.set("settings", MAPPER.valueToTree(prior));
                r.getAttributes().put(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR, snapshot.toString());
            }
            try {
                ecsService.updateClusterSettings(clusterName, dropsSettings ? null : settings, ctx.region());
            } catch (RuntimeException failure) {
                if (ctx.mayUndo(r)) {
                    unwindSettings(r, clusterName, prior, ctx.region(), failure);
                }
                throw failure;
            }
        }
        r.setPhysicalId(cluster.getClusterName());
        CfnRollback.guarded(r, ctx, !inPlace, () -> ecsService.deleteCluster(clusterName, ctx.region()),
                () -> restoreCluster(r), () -> {
                    applyClusterMembers(cluster, inPlace, props, ctx);
                    if (inPlace) {
                        MovedTags.move(r, props, ctx, cluster.getClusterArn(), this::tagCalls);
                    } else {
                        applyTags(cluster.getClusterArn(), cluster.getTags(), tags, false);
                    }
                });
        r.getAttributes().put("Arn", cluster.getClusterArn());
    }

    /**
     * What a new cluster takes beyond its name and settings, and what an existing one is brought to:
     * its {@code Configuration} and {@code ServiceConnectDefaults}, and its capacity providers with their
     * default strategy. A cluster the stack updates in place also loses the capacity providers and default
     * strategy the template no longer declares, which is how AWS clears them. UpdateCluster cannot
     * put back a missing configuration, so a dropped one stays.
     */
    private void applyClusterMembers(EcsCluster cluster, boolean inPlace, JsonNode props, ProvisionContext ctx) {
        String clusterName = cluster.getClusterName();
        // Each action takes settings of its own, so what the update does not change stays as the cluster has it.
        Predicate<String> left = property -> inPlace && ctx.leaves(CLUSTER, props, property);
        Map<String, Object> configuration = objectMember(props, "Configuration", ctx);
        Map<String, Object> serviceConnectDefaults = objectMember(props, "ServiceConnectDefaults", ctx);
        boolean configurationChanged = configuration != null && !left.test("Configuration")
                && !configuration.equals(cluster.getConfiguration());
        boolean defaultsChanged = serviceConnectDefaults != null && !left.test("ServiceConnectDefaults")
                && !serviceConnectDefaults.equals(cluster.getServiceConnectDefaults());
        if (configurationChanged || defaultsChanged) {
            ecsService.updateCluster(clusterName, null, configurationChanged ? configuration : null,
                    defaultsChanged ? serviceConnectDefaults : null, ctx.region());
        }
        List<String> providers = props != null && props.hasNonNull("CapacityProviders")
                ? ctx.engine().resolveStringList(props.get("CapacityProviders")) : null;
        List<Map<String, Object>> strategy = objectListMember(props, "DefaultCapacityProviderStrategy", ctx);
        boolean providersDropped = inPlace && providers == null && droppedMember(ctx, "CapacityProviders");
        boolean strategyDropped = inPlace && strategy == null && droppedMember(ctx, "DefaultCapacityProviderStrategy");
        boolean providersChanged = providers != null ? !providers.equals(cluster.getCapacityProviders())
                : providersDropped && cluster.getCapacityProviders() != null;
        boolean strategyChanged = strategy != null ? !strategy.equals(cluster.getDefaultCapacityProviderStrategy())
                : strategyDropped && cluster.getDefaultCapacityProviderStrategy() != null;
        boolean leavesProviders = left.test("CapacityProviders") && left.test("DefaultCapacityProviderStrategy");
        if (!leavesProviders && (providersChanged || strategyChanged)) {
            ecsService.putClusterCapacityProviders(clusterName,
                    providersChanged ? providers : cluster.getCapacityProviders(),
                    strategyChanged ? strategy : cluster.getDefaultCapacityProviderStrategy(), ctx.region());
        }
    }

    /** Whether the prior template declared the property that this one leaves out. */
    private static boolean droppedMember(ProvisionContext ctx, String property) {
        JsonNode prior = ctx.priorProperties();
        return prior != null && prior.hasNonNull(property);
    }

    /**
     * Brings a resource's tags to the declared ones: tags AWS manages ({@code aws:} keys) are never
     * removed, an undeclared tag goes only for a resource the stack owns, and a declared tag that
     * differs or is missing is written.
     */
    private void applyTags(String arn, Map<String, String> current, Map<String, String> declared,
                           boolean removeUndeclared) {
        Map<String, String> live = current == null ? Map.of() : current;
        if (removeUndeclared) {
            List<String> undeclared = live.keySet().stream()
                    .filter(key -> !declared.containsKey(key) && !key.startsWith("aws:"))
                    .toList();
            if (!undeclared.isEmpty()) {
                ecsService.untagResource(arn, undeclared);
            }
        }
        Map<String, String> missing = new LinkedHashMap<>();
        declared.forEach((key, value) -> {
            if (!value.equals(live.get(key))) {
                missing.put(key, value);
            }
        });
        if (!missing.isEmpty()) {
            ecsService.tagResource(arn, missing);
        }
    }

    /**
     * Puts back the settings an existing cluster had before a settings call that failed, which may
     * have changed them before failing. The engine restores the resource it held before the
     * attempt, which never carried the snapshot, so the rollback walker would skip
     * {@link #rollbackUpdate}. A restore that fails too is recorded as a rollback failure, which
     * ends an update in UPDATE_ROLLBACK_FAILED, and is attached to the original failure. The restore
     * repeats the call that just failed, so it can come back with that very exception, which cannot
     * be suppressed under itself.
     */
    private void unwindSettings(StackResource r, String clusterName, List<ClusterSetting> prior, String region,
                                RuntimeException failure) {
        try {
            ecsService.updateClusterSettings(clusterName, prior, region);
            r.getAttributes().remove(CfnRollback.ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR);
        } catch (RuntimeException unwindFailure) {
            String reason = "Could not restore the settings of ECS cluster " + clusterName + ": "
                    + unwindFailure.getMessage();
            LOG.warnv("{0}", reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
            if (unwindFailure != failure) {
                failure.addSuppressed(unwindFailure);
            }
        }
    }

    /**
     * Every property of a task definition but its tags is create-only, so an update registers a fresh revision
     * under the same family, as CloudFormation does on AWS; the physical id is the new revision's
     * ARN, and the displaced revision is deregistered once the stack update commits. CloudFormation
     * hands the properties to the ECS handler without template validation, and they are read as it
     * reads them, failing the resource where its model validation does. What is left goes through
     * RegisterTaskDefinition's own parser in the API's shape, so a member a template declares is kept,
     * checked and applied as one the API is given.
     */
    private void provisionTaskDefinition(StackResource r, JsonNode template, ProvisionContext ctx) {
        if (ctx.changesTagsAlone(r)) {
            MovedTags.move(r, template, ctx, ctx.priorPhysicalId(), this::tagCalls);
            return;
        }
        JsonNode props = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(TASK_DEFINITION, template);
        String family = ctx.resolveOptional(props, "Family");
        if (family == null || family.isBlank()) {
            family = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }
        ObjectNode request = (ObjectNode) ApiShapeConverter.convert(ctx.engine().resolveNode(props), API_SHAPE);
        request.put("family", family);
        for (JsonNode container : request.path("containerDefinitions")) {
            // CloudFormation's handler always sends these two lists, empty when the template has none (measured).
            if (container.path("linuxParameters") instanceof ObjectNode linuxParameters) {
                linuxParameters.withArrayProperty("devices");
                linuxParameters.withArrayProperty("tmpfs");
            }
        }
        ctx.requireCreate(r, template);
        request.remove("tags");
        RegisterTaskDefinitionRequest definition = ecsJsonHandler.parseTaskDefinition(request);
        definition.setTags(checkedTags(declaredTags(props, ctx),
                ctx.isUpdate() ? ecsService.storedTags(ctx.priorPhysicalId()) : null, ctx));
        // An earlier version may have taken what the stack goes back to.
        TaskDefinition td = ctx.takesFormerValues() ? ecsService.restoreTaskDefinition(definition, ctx.region())
                : ecsService.registerTaskDefinition(definition, ctx.region());

        r.setPhysicalId(td.getTaskDefinitionArn());
        r.getAttributes().put("TaskDefinitionArn", td.getTaskDefinitionArn());
    }

    /**
     * The physical id is the service ARN, not the name, so the name an unnamed service got at
     * create time is read back from the {@code Name} attribute rather than the prior id. An update
     * that keeps the name and the cluster updates the service in place; a changed name, cluster or
     * scheduling strategy (all create-only) is a replacement: the new service is created and the
     * displaced one deleted once the stack update commits, through the replacement cleanup. Either
     * way the resource completes only once the service is stable, as CloudFormation's does; an
     * in-place update that does not stabilize is put back on the prior configuration.
     * {@code AWS::ECS::Service} has no vendored property types, so a value a {@code String}
     * parameter gives arrives as text and is converted where ECS expects an integer or a boolean,
     * as CloudFormation's handler converts it (measured).
     */
    private void provisionService(StackResource r, JsonNode props, ProvisionContext ctx) {
        String clusterRef = ctx.resolveOptional(props, "Cluster");
        String taskDefinition = ctx.resolveOptional(props, "TaskDefinition");
        Integer desiredCount = parseDesiredCount(ctx.resolveOptional(props, "DesiredCount"));
        LaunchType launchType = parseEnum(LaunchType.class, ctx.resolveOptional(props, "LaunchType"));
        List<EcsLoadBalancer> loadBalancers =
                parseLoadBalancers(props != null ? props.get("LoadBalancers") : null, ctx);
        NetworkConfiguration networkConfiguration =
                parseNetworkConfiguration(props != null ? props.get("NetworkConfiguration") : null, ctx);
        Map<String, Object> deploymentConfiguration =
                parseDeploymentConfiguration(props != null ? props.get("DeploymentConfiguration") : null, ctx);
        List<CapacityProviderStrategyItem> capacityProviderStrategy =
                parseCapacityProviderStrategy(props != null ? props.get("CapacityProviderStrategy") : null, ctx);
        List<Map<String, Object>> serviceRegistries =
                parseServiceRegistries(props != null ? props.get("ServiceRegistries") : null, ctx);
        Integer healthCheckGracePeriodSeconds = parseHealthCheckGracePeriod(
                ctx.resolveOptional(props, "HealthCheckGracePeriodSeconds"));
        String platformVersion = ctx.resolveOptional(props, "PlatformVersion");
        Boolean enableExecuteCommand = parseFlag(ctx.resolveOptional(props, "EnableExecuteCommand"),
                "EnableExecuteCommand");
        String propagateTags = parsePropagateTags(ctx.resolveOptional(props, "PropagateTags"));
        String schedulingStrategy = parseSchedulingStrategy(ctx.resolveOptional(props, "SchedulingStrategy"));
        Boolean enableManagedTags = parseFlag(ctx.resolveOptional(props, "EnableECSManagedTags"),
                "EnableECSManagedTags");
        String zoneRebalancing = parseZoneRebalancing(ctx.resolveOptional(props, "AvailabilityZoneRebalancing"));
        String deploymentController = parseDeploymentController(props, ctx);
        String role = ctx.resolveOptional(props, "Role");
        Map<String, Object> serviceConnect = objectMember(props, "ServiceConnectConfiguration", ctx);
        Map<String, Object> storedMembers = storedMembers(props, ctx);
        boolean forceNewDeployment = forceNewDeployment(props, ctx);
        Map<String, String> tags = checkedTags(declaredTags(props, ctx),
                ctx.isUpdate() ? ecsService.storedTags(ctx.priorPhysicalId()) : null, ctx);
        PropertyChanges changes = ctx.changes(SERVICE, props);
        Set<String> dropped = changes.dropped();
        String priorName = r.getAttributes().get("Name");
        String serviceName = ctx.resolveOptional(props, "ServiceName");
        boolean named = serviceName != null && !serviceName.isBlank();
        if (!named) {
            serviceName = priorName;
        }
        if (serviceName == null || serviceName.isBlank()) {
            serviceName = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
        }

        EcsServiceModel svc;
        boolean inPlace = ctx.isUpdate() && serviceName.equals(priorName)
                && clusterName(clusterRef).equals(clusterOfServiceArn(ctx.priorPhysicalId()));
        if (inPlace && changesCreateOnlyMember(ctx, changes)) {
            // The displaced service keeps its name in the cluster until the update commits.
            if (named) {
                throw CfnExceptions.customNamedReplacement(serviceName);
            }
            serviceName = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
            inPlace = false;
        }
        r.getAttributes().remove(CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR);
        PriorService restore = null;
        boolean clearDeploymentConfiguration = false;
        // UpdateService takes no tags. The service may have been changed outside the stack since.
        boolean leavesService = inPlace && ctx.changesTagsAlone(r);
        if (inPlace) {
            UpdateServiceRequest update = new UpdateServiceRequest();
            update.setCluster(clusterRef);
            update.setService(serviceName);
            update.setTaskDefinition(taskDefinition);
            // A missing count is left out of the update, as AWS omits it, so the stored count stays. A daemon
            // service's count is the number of its container instances, whatever the template says.
            update.setDesiredCount(EcsService.SCHEDULING_DAEMON.equals(schedulingStrategy) ? null : desiredCount);
            update.setNetworkConfiguration(networkConfiguration);
            update.setDeploymentConfiguration(deploymentConfiguration);
            // Dropped load balancers, a dropped strategy or registries stay null, so the stored value stays; only a
            // declared empty list clears it.
            update.setLoadBalancers(props != null && props.hasNonNull("LoadBalancers") ? loadBalancers : null);
            update.setCapacityProviderStrategy(capacityProviderStrategy);
            update.setServiceRegistries(serviceRegistries);
            // A removed platform version is LATEST; a value the template never declared leaves the stored one alone.
            update.setPlatformVersion(platformVersion != null ? platformVersion
                    : dropped.contains("PlatformVersion") ? EcsService.PLATFORM_VERSION_LATEST : null);
            // A removed AvailabilityZoneRebalancing keeps the stored value, as AWS defaults an update that does not
            // name it to the service's existing one; a dropped service connect configuration or placement is not
            // touched either, and only an explicit empty list clears a placement.
            update.setAvailabilityZoneRebalancing(zoneRebalancing);
            update.setServiceConnectConfiguration(serviceConnect);
            update.setUnparsed(storedMembers);
            // The update runs only for a service whose declaration changed, and a deployment forced by it ends
            // with the rest of the update; a restore needs no such flag.
            update.setForceNewDeployment(forceNewDeployment);

            // Null when dropped too: AWS keeps the stored value of these four (measured).
            update.setEnableExecuteCommand(enableExecuteCommand);
            update.setEnableECSManagedTags(enableManagedTags);
            update.setPropagateTags(propagateTags);
            update.setHealthCheckGracePeriodSeconds(healthCheckGracePeriodSeconds);
            clearDeploymentConfiguration = deploymentConfiguration == null
                    && dropped.contains("DeploymentConfiguration");
            if (leavesService) {
                update = new UpdateServiceRequest();
                update.setCluster(clusterRef);
                update.setService(serviceName);
            }
            // Built before updateService, which changes this same model in place.
            EcsServiceModel prior = ecsService.serviceByArn(ctx.priorPhysicalId());
            Set<String> ownedTags = prior == null || ctx.leavesTags(r) ? null
                    : Ec2Tags.ownedKeys(r, SERVICE_TAG_KEYS_ATTR, ctx);
            PriorService undo = priorService(update, prior, ctx,
                    !leavesService && (deploymentConfiguration != null || clearDeploymentConfiguration),
                    ownedTags == null ? null : Ec2Tags.touched(ownedTags, tags));
            restore = undo;
            if (prior != null) {
                ObjectNode snapshot = MAPPER.createObjectNode();
                snapshot.set("service", MAPPER.valueToTree(undo));
                CfnRollback.noteTagsAlone(snapshot, r, ctx);
                snapshot.put("tagKeys", r.getAttributes().get(SERVICE_TAG_KEYS_ATTR));
                r.getAttributes().put(CfnRollback.ECS_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            }
            try {
                if (ownedTags != null) {
                    // Before updateService, so the tasks it starts get the new tags when the service propagates them.
                    reconcileServiceTags(prior.getServiceArn(), MovedTags.dropped(ownedTags, tags),
                            ctx.givenTags(r, tags));
                }
                svc = leavesService && prior != null ? prior
                        : ctx.takesFormerValues() ? ecsService.restoreService(update, ctx.region())
                        : ecsService.updateService(update, ctx.region());
            } catch (RuntimeException refused) {
                restoreInPlace(r, ctx, refused, () -> {
                    restoreServiceTags(undo);
                    endServiceUndo(r);
                });
                throw refused;
            }
        } else {
            CreateServiceRequest create = new CreateServiceRequest();
            create.setCluster(clusterRef);
            create.setServiceName(serviceName);
            create.setTaskDefinition(taskDefinition);
            create.setDesiredCount(desiredCount != null ? desiredCount : 1);
            create.setSchedulingStrategy(schedulingStrategy);
            create.setLaunchType(launchType);
            create.setLoadBalancers(loadBalancers);
            create.setNetworkConfiguration(networkConfiguration);
            create.setDeploymentConfiguration(deploymentConfiguration);
            create.setCapacityProviderStrategy(
                    capacityProviderStrategy != null && capacityProviderStrategy.isEmpty() ? null : capacityProviderStrategy);
            create.setServiceRegistries(serviceRegistries);
            create.setHealthCheckGracePeriodSeconds(healthCheckGracePeriodSeconds);
            create.setPlatformVersion(platformVersion);
            create.setEnableExecuteCommand(Boolean.TRUE.equals(enableExecuteCommand));
            create.setPropagateTags(propagateTags);
            create.setEnableECSManagedTags(Boolean.TRUE.equals(enableManagedTags));
            create.setAvailabilityZoneRebalancing(zoneRebalancing);
            create.setDeploymentControllerType(deploymentController);
            create.setRoleArn(role);
            create.setServiceConnectConfiguration(serviceConnect);
            create.setUnparsed(storedMembers);
            create.setTags(tags.isEmpty() ? null : tags);
            ctx.requireCreate(r, props);
            svc = ctx.takesFormerValues() ? ecsService.recreateService(create, ctx.region())
                    : ecsService.createService(create, ctx.region());
        }

        r.setPhysicalId(svc.getServiceArn());
        r.getAttributes().put("Name", svc.getServiceName());
        r.getAttributes().put("ServiceArn", svc.getServiceArn());
        Ec2Tags.recordKeys(r, SERVICE_TAG_KEYS_ATTR, tags);
        if (inPlace && !leavesService) {
            PriorService before = restore;
            try {
                if (deploymentConfiguration != null) {
                    ecsService.replaceServiceDeploymentConfiguration(
                            clusterRef, serviceName, deploymentConfiguration, ctx.region());
                }
                if (clearDeploymentConfiguration) {
                    ecsService.replaceServiceDeploymentConfiguration(clusterRef, serviceName, null, ctx.region());
                }
                ecsService.awaitServiceStable(svc);
            } catch (RuntimeException failure) {
                restoreInPlace(r, ctx, failure, () -> {
                    restoreService(before);
                    endServiceUndo(r);
                });
                throw failure;
            }
        } else if (!inPlace) {
            awaitCreatedServiceStable(r, svc, ctx);
        }
    }

    /** The {@code PropagateTags} a template may declare: the type has no {@code NONE}, unlike the ECS API. */
    private static String parsePropagateTags(String value) {
        if (value != null && !PROPAGATE_TAGS.contains(value)) {
            throw CfnPropertyTypes.modelValidation("#/PropagateTags: " + value + " is not a valid enum value)");
        }
        return value;
    }

    /** Drives the tags with {@code managedKeys} to {@code desired}, keeping the ones added outside the stack. */
    private void reconcileServiceTags(String arn, Set<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> ecsService.untagResource(arn, dropped),
                declared -> ecsService.tagResource(arn, declared));
    }

    /**
     * What puts a service updated in place back.
     *
     * @param tags what the changed ones were, null where the update left them
     * @param changedTags the keys of the tags the update gives or takes away
     * @param restoresDeploymentConfiguration whether the update set or dropped the deployment configuration,
     *     which UpdateService cannot put back to none
     */
    @RegisterForReflection
    record PriorService(String arn, String region, UpdateServiceRequest update, Map<String, String> tags,
                        Set<String> changedTags, boolean restoresDeploymentConfiguration,
                        Map<String, Object> deploymentConfiguration) {
    }

    private static PriorService priorService(UpdateServiceRequest update, EcsServiceModel prior, ProvisionContext ctx,
                                             boolean changesDeploymentConfiguration, Set<String> changedTags) {
        return new PriorService(ctx.priorPhysicalId(), ctx.region(), restoreRequest(update, prior),
                changedTags == null ? null
                        : CfnRollback.valuesOf(Objects.requireNonNullElse(prior.getTags(), Map.of()), changedTags),
                changedTags,
                prior != null && changesDeploymentConfiguration,
                prior == null ? null : prior.getDeploymentConfiguration());
    }

    /**
     * The update that puts {@code prior} back on what {@code update} changed: its task definition
     * and network configuration, and each setting the update declared, the desired count among
     * them. Load balancers, a capacity provider strategy or service registries the service did not have are put
     * back empty, so a registry the update added is deregistered; a setting the update left
     * unchanged is left unchanged again, so the restore rolls no deployment for registries nobody
     * touched. The deployment configuration is not here: updateService cannot put back none, so
     * the caller restores it exactly through replaceServiceDeploymentConfiguration.
     */
    static UpdateServiceRequest restoreRequest(UpdateServiceRequest update, EcsServiceModel prior) {
        UpdateServiceRequest restore = new UpdateServiceRequest();
        restore.setCluster(update.getCluster());
        restore.setService(update.getService());
        if (prior == null) {
            return restore;
        }
        restore.setTaskDefinition(prior.getTaskDefinition());
        if (update.getDesiredCount() != null) {
            restore.setDesiredCount(prior.getDesiredCount());
        }
        restore.setNetworkConfiguration(prior.getNetworkConfiguration());
        if (update.getHealthCheckGracePeriodSeconds() != null) {
            restore.setHealthCheckGracePeriodSeconds(
                    Objects.requireNonNullElse(prior.getHealthCheckGracePeriodSeconds(), 0));
        }
        if (update.getEnableExecuteCommand() != null) {
            restore.setEnableExecuteCommand(prior.isEnableExecuteCommand());
        }
        if (update.getEnableECSManagedTags() != null) {
            restore.setEnableECSManagedTags(prior.isEnableECSManagedTags());
        }
        if (update.getPropagateTags() != null) {
            restore.setPropagateTags(
                    Objects.requireNonNullElse(prior.getPropagateTags(), EcsService.PROPAGATE_TAGS_NONE));
        }
        if (update.getPlatformVersion() != null) {
            restore.setPlatformVersion(
                    Objects.requireNonNullElse(prior.getPlatformVersion(), EcsService.PLATFORM_VERSION_LATEST));
        }
        if (update.getCapacityProviderStrategy() != null) {
            restore.setCapacityProviderStrategy(
                    Objects.requireNonNullElse(prior.getCapacityProviderStrategy(), List.of()));
        }
        if (update.getLoadBalancers() != null) {
            restore.setLoadBalancers(Objects.requireNonNullElse(prior.getLoadBalancers(), List.of()));
        }
        if (update.getServiceRegistries() != null) {
            restore.setServiceRegistries(Objects.requireNonNullElse(prior.getServiceRegistries(), List.of()));
        }
        if (update.getAvailabilityZoneRebalancing() != null && prior.getAvailabilityZoneRebalancing() != null) {
            restore.setAvailabilityZoneRebalancing(prior.getAvailabilityZoneRebalancing());
        }
        if (update.getServiceConnectConfiguration() != null && prior.getServiceConnectConfiguration() != null) {
            restore.setServiceConnectConfiguration(prior.getServiceConnectConfiguration());
        }
        if (update.getUnparsed() != null) {
            restore.setUnparsed(restoredMembers(update.getUnparsed(), prior.getUnparsed()));
        }
        return restore;
    }

    /**
     * Puts a service updated in place back on the configuration {@link #restoreRequest} captured
     * when the update does not stabilize, and waits for the restored configuration to stabilize,
     * as CloudFormation's rollback does. An update ECS refuses changed only the service's tags, so
     * {@code restore} puts just those back. CloudFormationService restores the prior resource record
     * and reports the rollback complete unless told otherwise, so without this the stack would
     * claim a rollback while ECS still runs the failed configuration. A restore that fails or does
     * not stabilize is attached to the original failure and recorded as a rollback failure. It takes what
     * the stack's rollback does ({@link ProvisionContext#mayUndo}).
     */
    private void restoreInPlace(StackResource r, ProvisionContext ctx, RuntimeException failure, Runnable restore) {
        if (!ctx.mayUndo(r)) {
            return;
        }
        try {
            restore.run();
        } catch (RuntimeException restoreFailure) {
            String reason = "Could not restore " + r.getPhysicalId() + " after a failed update: "
                    + restoreFailure.getMessage();
            LOG.warnv("{0}", reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
            if (restoreFailure != failure) {
                failure.addSuppressed(restoreFailure);
            }
        }
    }

    /**
     * Waits for a service this provision created to stabilize, as CloudFormation does before it
     * reports the resource complete. The resource is marked as owned meanwhile, so a service that
     * never stabilizes is deleted by the create rollback. A replacement created by a stack update
     * is removed here instead: the engine restores the prior resource and never learns the new ARN.
     */
    private void awaitCreatedServiceStable(StackResource r, EcsServiceModel svc, ProvisionContext ctx) {
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        try {
            ecsService.awaitServiceStable(svc);
        } catch (RuntimeException failure) {
            if (ctx.isUpdate()) {
                CfnRollback.removeCreated(r, ctx, r.getPhysicalId(), failure,
                        () -> deleteService(r.getPhysicalId(), ctx.region()));
            }
            throw failure;
        }
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
    }

    /** The cluster name a template value addresses: a name, an ARN's last segment, or the default. */
    private static String clusterName(String clusterRef) {
        if (clusterRef == null || clusterRef.isBlank()) {
            return "default";
        }
        int slash = clusterRef.lastIndexOf('/');
        return AwsArnUtils.looksLikeArn(clusterRef) && slash >= 0 ? clusterRef.substring(slash + 1) : clusterRef;
    }

    /** The cluster segment of {@code service/<cluster>/<name>}; the legacy {@code service/<name>} form is the default. */
    private static String clusterOfServiceArn(String serviceArn) {
        try {
            String[] segments = AwsArnUtils.parse(serviceArn).resource().split("/");
            return segments.length == 3 ? segments[1] : "default";
        } catch (IllegalArgumentException e) {
            return "default";
        }
    }

    /**
     * Floci service ARNs embed the cluster, {@code arn:aws:ecs:<region>:<acct>:service/<cluster>/<service>},
     * so both are parsed out and the right cluster's tasks get stopped during teardown.
     */
    private void deleteService(String serviceArn, String region) {
        String clusterRef = null;
        String serviceName = serviceArn;
        try {
            String[] segments = AwsArnUtils.parse(serviceArn).resource().split("/");
            if (segments.length == 3) {
                clusterRef = segments[1];
                serviceName = segments[2];
            } else if (segments.length == 2) {
                serviceName = segments[1];
            }
        } catch (IllegalArgumentException e) {
            LOG.debugv("ECS service id {0} is not an ARN, deleting it as a bare service name", serviceArn);
        }
        final String cluster = clusterRef;
        final String name = serviceName;
        CfnDeletes.safeDelete("ECS service", serviceArn,
                () -> ecsService.deleteService(cluster, name, true, region), "ServiceNotFoundException");
    }

    private static List<EcsLoadBalancer> parseLoadBalancers(JsonNode node, ProvisionContext ctx) {
        List<EcsLoadBalancer> result = new ArrayList<>();
        if (node == null || node.isNull()) {
            return result;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return result;
        }
        for (JsonNode item : resolved) {
            EcsLoadBalancer lb = new EcsLoadBalancer();
            if (item.hasNonNull("TargetGroupArn")) {
                lb.setTargetGroupArn(JsonNodes.asText(item.path("TargetGroupArn")));
            }
            if (item.hasNonNull("LoadBalancerName")) {
                lb.setLoadBalancerName(JsonNodes.asText(item.path("LoadBalancerName")));
            }
            if (item.hasNonNull("ContainerName")) {
                lb.setContainerName(JsonNodes.asText(item.path("ContainerName")));
            }
            if (item.hasNonNull("ContainerPort")) {
                lb.setContainerPort(JsonNodes.asInt(item.path("ContainerPort"), 0));
            }
            result.add(lb);
        }
        return result;
    }

    private static NetworkConfiguration parseNetworkConfiguration(JsonNode node, ProvisionContext ctx) {
        if (node == null || node.isNull()) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isObject() || !resolved.hasNonNull("AwsvpcConfiguration")) {
            return null;
        }
        JsonNode awsvpc = ctx.engine().omitNoValue(node).path("AwsvpcConfiguration");
        AwsVpcConfiguration awsvpcConfig = new AwsVpcConfiguration();
        awsvpcConfig.setSubnets(ctx.engine().resolveStringList(awsvpc.get("Subnets")));
        awsvpcConfig.setSecurityGroups(ctx.engine().resolveStringList(awsvpc.get("SecurityGroups")));
        JsonNode assignPublicIp = resolved.path("AwsvpcConfiguration").path("AssignPublicIp");
        if (!assignPublicIp.isMissingNode() && !assignPublicIp.isNull()) {
            awsvpcConfig.setAssignPublicIp(JsonNodes.asText(assignPublicIp));
        }
        NetworkConfiguration networkConfiguration = new NetworkConfiguration();
        networkConfiguration.setAwsvpcConfiguration(awsvpcConfig);
        return networkConfiguration;
    }

    private static List<Map<String, Object>> parseServiceRegistries(JsonNode node, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : resolved) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (item.isObject()) {
                Map<String, Object> registry = new LinkedHashMap<>();
                putText(registry, "registryArn", item, "RegistryArn");
                putInt(registry, "port", item, "Port");
                putText(registry, "containerName", item, "ContainerName");
                putInt(registry, "containerPort", item, "ContainerPort");
                result.add(registry);
            }
        }
        return result;
    }

    /** An empty list stays empty: an update clears the strategy with it, a create treats it as none. */
    private static List<CapacityProviderStrategyItem> parseCapacityProviderStrategy(JsonNode node,
                                                                                    ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isArray()) {
            return null;
        }
        List<CapacityProviderStrategyItem> result = new ArrayList<>();
        for (JsonNode item : resolved) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (item.isObject()) {
                result.add(new CapacityProviderStrategyItem(JsonNodes.asText(item.path("CapacityProvider")),
                        JsonNodes.asInt(item.path("Weight"), 0), JsonNodes.asInt(item.path("Base"), 0)));
            }
        }
        return result;
    }

    /**
     * The members of a {@code DeploymentConfiguration} in the API's shape. Its canary, linear and
     * lifecycle hook members are not forwarded.
     */
    private static Map<String, Object> parseDeploymentConfiguration(JsonNode node, ProvisionContext ctx) {
        JsonNode resolved = ctx.engine().resolveNode(node);
        if (resolved == null || !resolved.isObject()) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        putInt(result, "maximumPercent", resolved, "MaximumPercent");
        putInt(result, "minimumHealthyPercent", resolved, "MinimumHealthyPercent");
        JsonNode breaker = resolved.path("DeploymentCircuitBreaker");
        if (breaker.isObject()) {
            Map<String, Object> circuitBreaker = new LinkedHashMap<>();
            putBoolean(circuitBreaker, "enable", breaker, "Enable");
            putBoolean(circuitBreaker, "rollback", breaker, "Rollback");
            putBoolean(circuitBreaker, "resetOnHealthyTask", breaker, "ResetOnHealthyTask");
            JsonNode threshold = breaker.path("ThresholdConfiguration");
            if (threshold.isObject()) {
                Map<String, Object> thresholdConfiguration = new LinkedHashMap<>();
                putText(thresholdConfiguration, "type", threshold, "Type");
                putInt(thresholdConfiguration, "value", threshold, "Value");
                circuitBreaker.put("thresholdConfiguration", thresholdConfiguration);
            }
            result.put("deploymentCircuitBreaker", circuitBreaker);
        }
        JsonNode alarms = resolved.path("Alarms");
        if (alarms.isObject()) {
            Map<String, Object> deploymentAlarms = new LinkedHashMap<>();
            if (alarms.hasNonNull("AlarmNames")) {
                // Read unresolved, so a list parameter is its items rather than their joined text,
                // unless an intrinsic such as Fn::Select produced the member and only the resolved value holds it.
                JsonNode names = ctx.engine().omitNoValue(node).path("Alarms").path("AlarmNames");
                deploymentAlarms.put("alarmNames", ctx.engine().resolveStringList(
                        names.isMissingNode() ? alarms.get("AlarmNames") : names));
            }
            putBoolean(deploymentAlarms, "enable", alarms, "Enable");
            putBoolean(deploymentAlarms, "rollback", alarms, "Rollback");
            result.put("alarms", deploymentAlarms);
        }
        putText(result, "strategy", resolved, "Strategy");
        putInt(result, "bakeTimeInMinutes", resolved, "BakeTimeInMinutes");
        return result;
    }

    private static void putText(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, JsonNodes.asText(source.path(member)));
        }
    }

    private static void putInt(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, JsonNodes.asInt(source.path(member), 0));
        }
    }

    private static void putBoolean(Map<String, Object> target, String key, JsonNode source, String member) {
        if (source.hasNonNull(member)) {
            target.put(key, Boolean.parseBoolean(JsonNodes.asText(source.path(member)).trim()));
        }
    }

    /** An absent or unknown enum value means "not set", as the switch arms treated it. */
    private static <E extends Enum<E>> E parseEnum(Class<E> type, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException e) {
            LOG.debugv("Ignoring unknown {0} value {1}", type.getSimpleName(), value);
            return null;
        }
    }

    /** An absent DesiredCount is null (1 at create, left out at update); anything present has to be an integer. */
    private static Integer parseDesiredCount(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", "Value of property DesiredCount must be an integer.", 400);
        }
    }

    /** An absent flag is null, which leaves the stored value alone at update; anything present has to be true or false. */
    private static Boolean parseFlag(String value, String property) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
            throw new AwsException("ValidationError", "Value of property " + property + " must be a boolean.", 400);
        }
        return Boolean.parseBoolean(value);
    }

    /** SchedulingStrategy is REPLICA or DAEMON; an absent one is null, which ECS takes as REPLICA. */
    private static String parseSchedulingStrategy(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (!EcsService.DEFAULT_SCHEDULING_STRATEGY.equals(value) && !EcsService.SCHEDULING_DAEMON.equals(value)) {
            throw new AwsException("ValidationError",
                    "Value of property SchedulingStrategy must be one of REPLICA or DAEMON.", 400);
        }
        return value;
    }

    /**
     * Whether the update changes a create-only member the service is built from, its scheduling
     * strategy or its role. As the change set decides it, so adding or removing the property counts too.
     */
    private static boolean changesCreateOnlyMember(ProvisionContext ctx, PropertyChanges changes) {
        if (ctx.priorProperties() == null) {
            return false;
        }
        for (String member : List.of("SchedulingStrategy", "Role")) {
            PropertyChanges.Kind kind = changes.kindOf(member);
            if (kind != null && kind != PropertyChanges.Kind.UNCHANGED) {
                return true;
            }
        }
        return false;
    }

    /** AvailabilityZoneRebalancing is ENABLED or DISABLED; an absent one is null. */
    private static String parseZoneRebalancing(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (!"ENABLED".equals(value) && !"DISABLED".equals(value)) {
            throw new AwsException("ValidationError",
                    "Value of property AvailabilityZoneRebalancing must be one of ENABLED or DISABLED.", 400);
        }
        return value;
    }

    /** The deployment controller type: ECS, CODE_DEPLOY or EXTERNAL; an absent one is null. */
    private static String parseDeploymentController(JsonNode props, ProvisionContext ctx) {
        JsonNode controller = props != null && props.hasNonNull("DeploymentController")
                ? ctx.engine().resolveNode(props.get("DeploymentController")) : null;
        String type = controller != null && controller.isObject()
                ? JsonNodes.asText(controller.path("Type"), null) : null;
        if (type == null || type.isBlank()) {
            return null;
        }
        if (!"ECS".equals(type) && !"CODE_DEPLOY".equals(type) && !"EXTERNAL".equals(type)) {
            throw new AwsException("ValidationError",
                    "Value of property DeploymentController.Type must be one of ECS, CODE_DEPLOY or EXTERNAL.", 400);
        }
        return type;
    }

    /**
     * The members a service keeps without acting on them, in the API's names: placement constraints and
     * strategies, volume and VPC Lattice configurations, gateway connectors and monitoring. An update
     * replaces only the member it names, so an explicit empty list clears one and an undeclared one is left alone.
     */
    private static Map<String, Object> storedMembers(JsonNode props, ProvisionContext ctx) {
        Map<String, Object> members = new LinkedHashMap<>();
        putList(members, "placementConstraints", objectListMember(props, "PlacementConstraints", ctx));
        putList(members, "placementStrategy", objectListMember(props, "PlacementStrategies", ctx));
        putList(members, "volumeConfigurations", objectListMember(props, "VolumeConfigurations", ctx));
        putList(members, "vpcLatticeConfigurations", objectListMember(props, "VpcLatticeConfigurations", ctx));
        putList(members, "gatewayConnectors", objectListMember(props, "GatewayConnectors", ctx));
        Map<String, Object> monitoring = objectMember(props, "Monitoring", ctx);
        if (monitoring != null) {
            members.put("monitoring", monitoring);
        }
        return members.isEmpty() ? null : members;
    }

    private static void putList(Map<String, Object> members, String name, List<Map<String, Object>> value) {
        if (value != null) {
            members.put(name, value);
        }
    }

    /**
     * What puts the stored members an update named back where {@code prior} had them: the prior value, or null
     * for a member it did not have, which an update takes as removing it.
     */
    private static Map<String, Object> restoredMembers(Map<String, Object> named, Map<String, Object> prior) {
        Map<String, Object> restored = new LinkedHashMap<>();
        for (String member : named.keySet()) {
            restored.put(member, prior == null ? null : prior.get(member));
        }
        return restored;
    }

    /**
     * Whether the template asks for a new deployment: its ForceNewDeployment declares EnableForceNewDeployment as
     * true. The nonce only makes the declaration differ, so that the update runs.
     */
    private static boolean forceNewDeployment(JsonNode props, ProvisionContext ctx) {
        JsonNode member = apiMember(props, "ForceNewDeployment", ctx);
        if (member == null || !member.isObject()) {
            return false;
        }
        return Boolean.TRUE.equals(parseFlag(JsonNodes.asText(member.path("enableForceNewDeployment"), null),
                "ForceNewDeployment.EnableForceNewDeployment"));
    }

    /** {@code tags}, once ECS would take them; a rollback puts those of the earlier template back as they were. */
    static Map<String, String> checkedTags(Map<String, String> tags, Map<String, String> held, ProvisionContext ctx) {
        return ctx.takesFormerValues() ? tags : EcsJsonHandler.requireTags(tags, held);
    }

    /** The {@code Tags} the template declares, as the key and value pairs ECS stores. */
    private static Map<String, String> declaredTags(JsonNode props, ProvisionContext ctx) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode resolved = props != null && props.hasNonNull("Tags")
                ? ctx.engine().resolveNode(props.get("Tags")) : null;
        if (resolved == null || !resolved.isArray()) {
            return tags;
        }
        for (JsonNode entry : resolved) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (entry.isObject() && entry.hasNonNull("Key")) {
                tags.put(JsonNodes.asText(entry.path("Key")), JsonNodes.asText(entry.path("Value"), ""));
            }
        }
        return tags;
    }

    /** A declared object member in the API's shape, or null when the template leaves it out. */
    private static Map<String, Object> objectMember(JsonNode props, String name, ProvisionContext ctx) {
        JsonNode member = apiMember(props, name, ctx);
        return member != null && member.isObject() ? MAPPER.convertValue(member, MEMBERS) : null;
    }

    /** A declared list of objects in the API's shape, or null when the template leaves it out; an empty list stays empty. */
    private static List<Map<String, Object>> objectListMember(JsonNode props, String name, ProvisionContext ctx) {
        JsonNode member = apiMember(props, name, ctx);
        if (member == null || !member.isArray()) {
            return null;
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (JsonNode item : member) {
            // An entry that resolved to AWS::NoValue is not an object.
            if (item.isObject()) {
                result.add(MAPPER.convertValue(item, MEMBERS));
            }
        }
        return result;
    }

    private static JsonNode apiMember(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull(name)) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get(name));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        return coerceFlags(ApiShapeConverter.convert(resolved, MEMBER_SHAPE));
    }

    /** A boolean a {@code String} parameter gave arrives as text, which the API's shape wants as a boolean. */
    private static JsonNode coerceFlags(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (Map.Entry<String, JsonNode> field : new ArrayList<>(object.properties())) {
                if (FLAG_MEMBERS.contains(field.getKey()) && field.getValue().isString()) {
                    object.put(field.getKey(), Boolean.parseBoolean(JsonNodes.asText(field.getValue()).trim()));
                } else {
                    coerceFlags(field.getValue());
                }
            }
        } else if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                coerceFlags(item);
            }
        }
        return node;
    }

    /**
     * An absent HealthCheckGracePeriodSeconds is null (0 at create, left alone at update); anything present has
     * to be an integer.
     */
    private static Integer parseHealthCheckGracePeriod(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property HealthCheckGracePeriodSeconds must be an integer.", 400);
        }
    }
}
