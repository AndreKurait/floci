package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.autoscaling.AutoScalingLaunchRequests;
import io.floci.aws.services.autoscaling.AutoScalingLaunchRequests.Template;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.AutoScalingService.TrafficSourceIdentifier;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneImpairmentPolicy;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLifecyclePolicy;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationOptions;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.NotificationConfiguration;
import io.floci.aws.services.cloudformation.CfnKnownProperties;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * Provisions {@code AWS::AutoScaling::AutoScalingGroup} and
 * {@code AWS::AutoScaling::LaunchConfiguration}.
 *
 * <p>Extracted from the former CloudFormation monolith. The two types share a provisioner
 * because they share {@code AutoScalingService} and because a group names a launch configuration:
 * splitting them would put the same service behind two classes for no gain. The per-type
 * siblings {@link AutoScalingLifecycleHookCfnProvisioner} and
 * {@link AutoScalingScalingPolicyCfnProvisioner} stay separate: they attach to a group rather
 * than being one.
 *
 * <p>Both types delete by physical id alone, so the id-only delete override serves them.
 */
@ApplicationScoped
public class AutoScalingGroupCfnProvisioner implements CfnResourceProvisioner {

    private static final String GROUP = "AWS::AutoScaling::AutoScalingGroup";

    private static final String LAUNCH_CONFIGURATION = "AWS::AutoScaling::LaunchConfiguration";
    private static final String LC_PROPERTIES = CfnRollback.USES_ATTR_PREFIX + "LaunchConfigurationProperties";

    private static final Logger LOG = Logger.getLogger(AutoScalingGroupCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** The shape AWS::AutoScaling::LaunchConfiguration's resource schema declares for MetadataOptions. */
    private static final String METADATA_OPTIONS =
            CfnPropertyTypes.propertyShape(LAUNCH_CONFIGURATION, "MetadataOptions");

    private static final String TAGGED_RESOURCE_TYPE = "auto-scaling-group";

    private static final int DEFAULT_COOLDOWN = 300;
    private static final int DEFAULT_HEARTBEAT_TIMEOUT = 3600;
    private static final String DEFAULT_HOOK_RESULT = "ABANDON";
    private static final String NOTIFICATION_CONFIGURATIONS = "NotificationConfigurations";
    /** The properties that UpdateAutoScalingGroup does not write. */
    private static final String[] WITH_ACTIONS_OF_THEIR_OWN = {"LifecycleHookSpecificationList", "LoadBalancerNames",
            "MetricsCollection", NOTIFICATION_CONFIGURATIONS, "Tags", "TargetGroupARNs", "TrafficSources"};

    private final AutoScalingService autoScalingService;

    @Inject
    public AutoScalingGroupCfnProvisioner(AutoScalingService autoScalingService) {
        this.autoScalingService = autoScalingService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(GROUP, LAUNCH_CONFIGURATION);
    }

    @Override
    public Optional<String> existing(String resourceType, CfnKnownProperties properties, String region) {
        return switch (resourceType) {
            case GROUP -> properties.identifying(id ->
                    !autoScalingService.describeAutoScalingGroups(region, id).isEmpty());
            case LAUNCH_CONFIGURATION -> properties.identifying(id ->
                    !autoScalingService.describeLaunchConfigurations(region, id).isEmpty());
            default -> Optional.empty();
        };
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case LAUNCH_CONFIGURATION -> provisionLaunchConfiguration(r, props, ctx);
            case GROUP -> provisionAutoScalingGroup(r, props, ctx);
            default -> throw unsupported(r.getResourceType());
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case LAUNCH_CONFIGURATION -> deleteLaunchConfiguration(region, physicalId);
            case GROUP -> deleteAutoScalingGroup(region, physicalId);
            default -> throw unsupported(resourceType);
        }
    }

    private void deleteAutoScalingGroup(String region, String physicalId) {
        try {
            autoScalingService.deleteAutoScalingGroup(region, physicalId, true);
        } catch (AwsException failure) {
            if (!"ValidationError".equals(failure.getErrorCode())
                    || !autoScalingService.describeAutoScalingGroups(region, List.of(physicalId)).isEmpty()) {
                throw failure;
            }
            LOG.debugv("Auto Scaling group {0} is already absent", physicalId);
        }
    }

    private void deleteLaunchConfiguration(String region, String physicalId) {
        try {
            autoScalingService.deleteLaunchConfiguration(region, physicalId);
        } catch (AwsException failure) {
            if (!"ValidationError".equals(failure.getErrorCode())
                    || !autoScalingService.describeLaunchConfigurations(region, List.of(physicalId)).isEmpty()) {
                throw failure;
            }
            LOG.debugv("Launch configuration {0} is already absent", physicalId);
        }
    }

    @Override
    public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
        return ChangedMembers.now(resource, CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR, before -> {
            String region = CfnRollback.snapshotText(before, "region");
            return MAPPER.valueToTree(snapshotOf(
                    requireAutoScalingGroup(region, CfnRollback.snapshotText(before, "name")), region, name -> false,
                    false, false, texts(before.path("touchedLifecycleHooks")),
                    texts(before.path("touchedNotificationTopics"))));
        });
    }

    private static List<String> texts(JsonNode array) {
        return array.valueStream().map(JsonNodes::asText).toList();
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        if (GROUP.equals(resource.getResourceType())) {
            // Spent once all of it is put back, so that a rollback that fails here can be continued.
            String rawSnapshot = resource.getAttributes().get(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
            if (rawSnapshot != null) {
                try {
                    AsgSnapshot snapshot = MAPPER.readValue(rawSnapshot, AsgSnapshot.class);
                    if (snapshot.minSize() != null) {
                        restoreFields(snapshot);
                    }
                    if (snapshot.enabledMetrics() != null) {
                        reconcileMetricsCollection(snapshot.region(), snapshot.name(), snapshot.enabledMetrics());
                    }
                    AutoScalingGroup group = requireAutoScalingGroup(snapshot.region(), snapshot.name());
                    if (snapshot.targetGroupArns() != null) {
                        reconcileAttachments(snapshot.region(), snapshot.name(), List.copyOf(group.getTargetGroupARNs()),
                                snapshot.targetGroupArns(), List.of(), List.of());
                    }
                    if (snapshot.loadBalancerNames() != null) {
                        reconcileAttachments(snapshot.region(), snapshot.name(), List.of(), List.of(),
                                List.copyOf(group.getLoadBalancerNames()), snapshot.loadBalancerNames());
                    }
                    if (snapshot.tags() != null) {
                        reconcileGroupTags(snapshot.region(), snapshot.name(), Set.copyOf(group.getTags().keySet()),
                                snapshot.tags(), snapshot.tagPropagateAtLaunch());
                    }
                    if (snapshot.trafficSources() != null) {
                        restoreTrafficSources(snapshot);
                    }
                    if (snapshot.touchedLifecycleHooks() != null && snapshot.lifecycleHooks() != null) {
                        restoreLifecycleHooks(snapshot);
                    }
                    if (snapshot.touchedNotificationTopics() != null && snapshot.notificationConfigurations() != null) {
                        restoreNotificationConfigurations(snapshot);
                    }
                    resource.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
                    return true;
                } catch (JacksonException e) {
                    LOG.errorv("Could not restore Auto Scaling group update snapshot for {0}: {1}",
                            resource.getLogicalId(), e.getMessage());
                    return false;
                }
            }
        }
        return false;
    }

    /** Puts back what UpdateAutoScalingGroup writes. */
    private void restoreFields(AsgSnapshot snapshot) {
        // UpdateAutoScalingGroup treats null as "leave unchanged". Restore an unset
        // snapshot member with its API default instead; -1 removes DefaultInstanceWarmup.
        // InstanceMaintenancePolicy clears with -1 on both percentages. A default is stored
        // as a value, and the service-linked role, AZ distribution and capacity reservation
        // members have no clearing value, so an unset snapshot member is cleared afterwards.
        AsgOptionalFields optionalFields = new AsgOptionalFields(
                snapshot.desiredCapacityType() != null ? snapshot.desiredCapacityType() : "units",
                snapshot.capacityRebalance() != null ? snapshot.capacityRebalance() : false,
                snapshot.maxInstanceLifetime() != null ? snapshot.maxInstanceLifetime() : 0,
                snapshot.defaultInstanceWarmup() != null
                        ? snapshot.defaultInstanceWarmup()
                        : AsgOptionalFields.DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL,
                snapshot.serviceLinkedRoleArn(),
                snapshot.instanceMaintenancePolicy() != null
                        ? snapshot.instanceMaintenancePolicy()
                        : new InstanceMaintenancePolicy(InstanceMaintenancePolicy.REMOVAL_SENTINEL,
                                InstanceMaintenancePolicy.REMOVAL_SENTINEL),
                snapshot.availabilityZoneDistribution(),
                snapshot.capacityReservationSpecification(),
                snapshot.placementGroup(),
                snapshot.newInstancesProtectedFromScaleIn(),
                snapshot.deletionProtection(),
                snapshot.context(),
                snapshot.availabilityZoneIds(),
                snapshot.availabilityZoneImpairmentPolicy(),
                snapshot.instanceLifecyclePolicy()
        );
        // A group made before its sizes were checked may have had some no update takes.
        boolean settable = AutoScalingService.isRange(snapshot.minSize(), snapshot.maxSize());
        if (!settable) {
            autoScalingService.restoreSizes(snapshot.region(), snapshot.name(), snapshot.minSize(), snapshot.maxSize(),
                    snapshot.desiredCapacity());
        }
        autoScalingService.updateAutoScalingGroup(
                snapshot.region(),
                snapshot.name(),
                snapshot.launchConfigName(),
                snapshot.launchTemplateId(),
                snapshot.launchTemplateName(),
                snapshot.launchTemplateVersion(),
                snapshot.mixedInstancesPolicy(),
                settable ? snapshot.minSize() : null,
                settable ? snapshot.maxSize() : null,
                settable ? sizeWithinLimits(snapshot) : null,
                snapshot.cooldown(),
                snapshot.availabilityZones(),
                snapshot.subnetIds(),
                snapshot.healthCheckType(),
                snapshot.healthCheckGracePeriod(),
                snapshot.terminationPolicies(),
                optionalFields
        );
        clearUnsetSnapshotMembers(snapshot);
    }

    /**
     * The size of the group, which stays as it is where the update did not change it, moved to a limit that is put back
     * and that it does not keep. That is what UpdateAutoScalingGroup does with a limit that comes without a size:
     * https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_UpdateAutoScalingGroup.html
     */
    private static Integer sizeWithinLimits(AsgSnapshot snapshot) {
        return snapshot.desiredCapacity() == null ? null
                : Math.max(snapshot.minSize(), Math.min(snapshot.maxSize(), snapshot.desiredCapacity()));
    }

    @Override
    public boolean leavesUndoToTheStack(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void forgetUndo(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        forgetUndo(resource);
        ReplacementCleanup.clear(resource);
    }

    /**
     * What a group was before an update. What the update leaves is null here, and {@code minSize} is when it leaves all
     * that UpdateAutoScalingGroup writes; so is what an earlier build did not record.
     */
    @RegisterForReflection
    public record AsgSnapshot(
            String region,
            String name,
            String launchConfigName,
            String launchTemplateId,
            String launchTemplateName,
            String launchTemplateVersion,
            MixedInstancesPolicy mixedInstancesPolicy,
            Integer minSize,
            Integer maxSize,
            Integer desiredCapacity,
            Integer cooldown,
            List<String> availabilityZones,
            List<String> subnetIds,
            String healthCheckType,
            Integer healthCheckGracePeriod,
            List<String> terminationPolicies,
            String desiredCapacityType,
            Boolean capacityRebalance,
            Integer maxInstanceLifetime,
            Integer defaultInstanceWarmup,
            String serviceLinkedRoleArn,
            InstanceMaintenancePolicy instanceMaintenancePolicy,
            AvailabilityZoneDistribution availabilityZoneDistribution,
            CapacityReservationSpecification capacityReservationSpecification,
            List<String> enabledMetrics,
            List<String> targetGroupArns,
            List<String> loadBalancerNames,
            Map<String, String> tags,
            Map<String, Boolean> tagPropagateAtLaunch,
            Map<String, String> trafficSources,
            List<HookSnapshot> lifecycleHooks,
            List<String> touchedLifecycleHooks,
            String placementGroup,
            Boolean newInstancesProtectedFromScaleIn,
            String deletionProtection,
            String context,
            List<String> availabilityZoneIds,
            AvailabilityZoneImpairmentPolicy availabilityZoneImpairmentPolicy,
            InstanceLifecyclePolicy instanceLifecyclePolicy,
            List<NotificationSnapshot> notificationConfigurations,
            List<String> touchedNotificationTopics
    ) {}

    /** What a group sent to one topic before an update, for the update to put it back if it fails. */
    @RegisterForReflection
    public record NotificationSnapshot(String topicArn, List<String> notificationTypes) {}

    /** A lifecycle hook as it stood before an update, for the update to put it back if it fails. */
    @RegisterForReflection
    public record HookSnapshot(
            String name,
            String transition,
            String notificationTargetArn,
            String roleArn,
            String notificationMetadata,
            Integer heartbeatTimeout,
            String defaultResult
    ) {}

    /** One entry of {@code LifecycleHookSpecificationList}, as the template declares it. */
    private record LifecycleHookSpec(
            String name,
            String transition,
            Integer heartbeatTimeout,
            String defaultResult,
            String notificationMetadata,
            String notificationTargetArn,
            String roleArn
    ) {}

    private static IllegalStateException unsupported(String resourceType) {
        return new IllegalStateException(
                "AutoScalingGroupCfnProvisioner received an unsupported type: " + resourceType);
    }

    private void provisionLaunchConfiguration(StackResource r, JsonNode props, ProvisionContext ctx) {
        String region = ctx.region();
        String explicitName = ctx.resolveOptional(props, "LaunchConfigurationName");
        String name = ctx.stablePhysicalName(explicitName, r.getLogicalId(), 255, false);
        JsonNode resolved = ctx.engine().resolveNode(props);
        List<LaunchConfigurationBlockDeviceMapping> mappings = blockDeviceMappings(props, ctx);
        LaunchTemplateData.MetadataOptions metadata = metadataOptions(props, ctx);
        LaunchConfiguration prior = existingEntity(ctx, ctx.priorPhysicalId(),
                n -> requireLaunchConfiguration(region, n));
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
            String stored = r.getAttributes().get(LC_PROPERTIES);
            JsonNode previous = stored == null ? null : readLaunchConfigurationProperties(stored);
            boolean unchanged = ctx.changes() != null ? !ctx.changes().requiresReplacement()
                    : previous == null ? legacyLaunchConfigurationMatches(prior, props, ctx, mappings, metadata)
                    : resolved.equals(previous);
            boolean explicitNameRemoved = (explicitName == null || explicitName.isBlank())
                    && (previous == null
                            ? !ctx.isGeneratedPhysicalName(ctx.priorPhysicalId(), r.getLogicalId(), 255, false)
                            : previous.hasNonNull("LaunchConfigurationName"));
            if (unchanged && !ctx.changes(LAUNCH_CONFIGURATION, props).requiresReplacement()
                    && ctx.reusesPriorEntity(name) && !explicitNameRemoved && prior != null) {
                r.getAttributes().put(LC_PROPERTIES, resolved.toString());
                return;
            }
            if (explicitName != null && !explicitName.isBlank() && ctx.reusesPriorEntity(name)) {
                throw CfnExceptions.customNamedReplacement(name);
            }
            if (explicitName == null || explicitName.isBlank()) {
                name = ctx.generatePhysicalName(r.getLogicalId(), 255, false);
            }
        }
        Map<String, String> before = Map.copyOf(r.getAttributes());
        String associatePublicIp = ctx.resolveOptional(props, "AssociatePublicIpAddress");
        ctx.requireCreate(r, props, prior != null);
        LaunchConfiguration lc = autoScalingService.createLaunchConfiguration(region, name,
                ctx.resolveOptional(props, "InstanceId"), ctx.resolveOptional(props, "ImageId"),
                ctx.resolveOptional(props, "InstanceType"), ctx.resolveOptional(props, "KeyName"),
                ctx.resolveStringList(props, "SecurityGroups"), ctx.resolveOptional(props, "UserData"),
                ctx.resolveOptional(props, "IamInstanceProfile"),
                associatePublicIp == null || associatePublicIp.isBlank() ? null
                        : Boolean.parseBoolean(associatePublicIp),
                ctx.resolveOptionalBoolean(props, "InstanceMonitoring"), mappings, metadata,
                launchConfigurationOptions(props, ctx));
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", lc.getLaunchConfigurationArn());
        r.getAttributes().put(LC_PROPERTIES, resolved.toString());
        ReplacementCleanup.record(r, ctx, before);
    }

    /**
     * The launch configuration members Auto Scaling stores and describes without acting on:
     * ClassicLinkVPCId and its security groups, EbsOptimized, KernelId, RamDiskId, PlacementTenancy
     * and SpotPrice. Nothing here names a role, a key or another account's resource.
     */
    private LaunchConfigurationOptions launchConfigurationOptions(JsonNode props, ProvisionContext ctx) {
        return new LaunchConfigurationOptions(
                ctx.resolveOptional(props, "ClassicLinkVPCId"),
                ctx.resolveStringList(props, "ClassicLinkVPCSecurityGroups"),
                optionalBoolean(ctx.resolveOptional(props, "EbsOptimized")),
                ctx.resolveOptional(props, "KernelId"),
                ctx.resolveOptional(props, "RamDiskId"),
                ctx.resolveOptional(props, "PlacementTenancy"),
                ctx.resolveOptional(props, "SpotPrice"));
    }

    private static Boolean optionalBoolean(String value) {
        return value == null || value.isBlank() ? null : Boolean.valueOf(value.trim());
    }

    private JsonNode readLaunchConfigurationProperties(String stored) {
        try {
            return MAPPER.readTree(stored);
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid persisted launch configuration properties", e);
        }
    }

    private boolean legacyLaunchConfigurationMatches(LaunchConfiguration prior, JsonNode props,
            ProvisionContext ctx, List<LaunchConfigurationBlockDeviceMapping> mappings,
            LaunchTemplateData.MetadataOptions metadata) {
        if (prior == null) {
            return false;
        }
        if (ctx.resolveOptional(props, "InstanceId") != null) {
            JsonNode previous = ctx.priorProperties();
            // A prior literal template proves the source without resolving old references using new parameters.
            return previous != null && previous.path("InstanceId").isTextual()
                    && previous.equals(ctx.engine().resolveNode(props));
        }
        String publicIp = ctx.resolveOptional(props, "AssociatePublicIpAddress");
        Boolean associatePublicIp = publicIp == null || publicIp.isBlank() ? null : Boolean.parseBoolean(publicIp);
        LaunchConfigurationOptions options = launchConfigurationOptions(props, ctx);
        return Objects.equals(prior.getImageId(), ctx.resolveOptional(props, "ImageId"))
                && Objects.equals(prior.getClassicLinkVpcId(), options.classicLinkVpcId())
                && Objects.equals(prior.getClassicLinkVpcSecurityGroups(), options.classicLinkVpcSecurityGroups())
                && Objects.equals(prior.getEbsOptimized(), options.ebsOptimized())
                && Objects.equals(prior.getKernelId(), options.kernelId())
                && Objects.equals(prior.getRamDiskId(), options.ramDiskId())
                && Objects.equals(prior.getPlacementTenancy(), options.placementTenancy())
                && Objects.equals(prior.getSpotPrice(), options.spotPrice())
                && Objects.equals(prior.getInstanceType(), ctx.resolveOptional(props, "InstanceType"))
                && Objects.equals(prior.getKeyName(), ctx.resolveOptional(props, "KeyName"))
                && Objects.equals(prior.getSecurityGroups(), ctx.resolveStringList(props, "SecurityGroups"))
                && Objects.equals(prior.getUserData(), ctx.resolveOptional(props, "UserData"))
                && Objects.equals(prior.getIamInstanceProfile(), ctx.resolveOptional(props, "IamInstanceProfile"))
                && Objects.equals(prior.getAssociatePublicIpAddress(), associatePublicIp)
                && monitored(prior.getInstanceMonitoringEnabled())
                        == monitored(ctx.resolveOptionalBoolean(props, "InstanceMonitoring"))
                && MAPPER.valueToTree(prior.getBlockDeviceMappings()).equals(MAPPER.valueToTree(mappings))
                && MAPPER.valueToTree(prior.getMetadataOptions()).equals(MAPPER.valueToTree(metadata));
    }

    /** Detailed monitoring is on unless a launch configuration turns it off. */
    private static boolean monitored(Boolean instanceMonitoring) {
        return !Boolean.FALSE.equals(instanceMonitoring);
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /**
     * The block read against its schema types, as CloudFormation checks it before the handler sees
     * it: a value of the wrong type fails template validation, and a hop limit beyond 32 bits the
     * handler's model validation. Fn::If may select the block or AWS::NoValue, and a member set to
     * AWS::NoValue is absent.
     */
    private LaunchTemplateData.MetadataOptions metadataOptions(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("MetadataOptions")) {
            return null;
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode node = types.read("MetadataOptions", props.get("MetadataOptions"), METADATA_OPTIONS);
        types.finish();
        if (node == null) {
            return null;
        }
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setHttpTokens(blankToNull(JsonNodes.asText(node.path("HttpTokens"), null)));
        options.setHttpEndpoint(blankToNull(JsonNodes.asText(node.path("HttpEndpoint"), null)));
        JsonNode hopLimit = node.path("HttpPutResponseHopLimit");
        if (hopLimit.isInt()) {
            options.setHttpPutResponseHopLimit(JsonNodes.intValue(hopLimit));
        }
        return options;
    }

    private List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings(JsonNode props, ProvisionContext ctx) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine());
        JsonNode mappings = types.read("BlockDeviceMappings", props.get("BlockDeviceMappings"),
                CfnPropertyTypes.propertyShape(LAUNCH_CONFIGURATION, "BlockDeviceMappings"));
        types.finish();
        List<LaunchConfigurationBlockDeviceMapping> result = new ArrayList<>();
        if (mappings == null) {
            return result;
        }
        for (JsonNode mapping : mappings) {
            LaunchConfigurationBlockDeviceMapping value = new LaunchConfigurationBlockDeviceMapping();
            value.setDeviceName(JsonNodes.asText(mapping.path("DeviceName"), null));
            value.setVirtualName(JsonNodes.asText(mapping.path("VirtualName"), null));
            if (mapping.hasNonNull("NoDevice")) {
                value.setNoDevice(mapping.get("NoDevice").booleanValue(false));
            }
            JsonNode ebs = mapping.get("Ebs");
            if (ebs != null && !ebs.isNull()) {
                LaunchConfigurationBlockDeviceMapping.Ebs disk = new LaunchConfigurationBlockDeviceMapping.Ebs();
                disk.setSnapshotId(JsonNodes.asText(ebs.path("SnapshotId"), null));
                disk.setVolumeType(JsonNodes.asText(ebs.path("VolumeType"), null));
                if (ebs.hasNonNull("VolumeSize")) {
                    disk.setVolumeSize(JsonNodes.intValue(ebs.get("VolumeSize")));
                }
                if (ebs.hasNonNull("Iops")) {
                    disk.setIops(JsonNodes.intValue(ebs.get("Iops")));
                }
                if (ebs.hasNonNull("Throughput")) {
                    disk.setThroughput(JsonNodes.intValue(ebs.get("Throughput")));
                }
                if (ebs.hasNonNull("Encrypted")) {
                    disk.setEncrypted(ebs.get("Encrypted").booleanValue(false));
                }
                if (ebs.hasNonNull("DeleteOnTermination")) {
                    disk.setDeleteOnTermination(ebs.get("DeleteOnTermination").booleanValue(false));
                }
                value.setEbs(disk);
            }
            result.add(value);
        }
        return result;
    }

    private LaunchConfiguration requireLaunchConfiguration(String region, String name) {
        List<LaunchConfiguration> found = autoScalingService.describeLaunchConfigurations(region, List.of(name));
        if (found.isEmpty()) {
            throw new AwsException("ValidationError", "Launch configuration '" + name + "' not found.", 400);
        }
        return found.getFirst();
    }

    private void provisionAutoScalingGroup(StackResource r, JsonNode props, ProvisionContext ctx) {
        ReplacementCleanup.endRollbackRetry(r);
        Map<String, String> attributesBefore = new LinkedHashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        // InstanceId is create-only, as the name is: a change to either replaces the group.
        NamedChange change = ctx.changes(GROUP, props, ctx.resolveOptional(props, "AutoScalingGroupName"),
                r.getLogicalId(), 255, false, UnaryOperator.identity());
        String name = change.name();
        String launchConfigName = ctx.resolveOptional(props, "LaunchConfigurationName");
        String launchTemplateId = null;
        String launchTemplateName = null;
        String launchTemplateVersion = null;
        if (props != null && props.has("LaunchTemplate")) {
            JsonNode lt = props.get("LaunchTemplate");
            // Id and name are distinct lookup keys in Auto Scaling: passing an lt- id in the name slot
            // never matches a stored template.
            launchTemplateId = engine.resolve(lt.path("LaunchTemplateId"));
            launchTemplateName = engine.resolve(lt.path("LaunchTemplateName"));
            launchTemplateVersion = engine.resolve(lt.path("Version"));
        }
        MixedInstancesPolicy mixedInstancesPolicy = resolveMixedInstancesPolicy(props, engine);
        int minSize = parseIntProp(props, "MinSize", ctx, 0);
        int maxSize = parseIntProp(props, "MaxSize", ctx, 0);
        Integer desiredCapacity = props != null && props.has("DesiredCapacity")
                ? parseIntProp(props, "DesiredCapacity", ctx, 0) : null;
        Integer cooldown = declaredOrReset(props, "Cooldown", ctx, DEFAULT_COOLDOWN);
        List<String> availabilityZones = ctx.resolveStringList(props, "AvailabilityZones");
        List<String> subnetIds = ctx.resolveStringList(props, "VPCZoneIdentifier");
        String healthCheckType = ctx.resolveOptional(props, "HealthCheckType");
        Integer healthCheckGracePeriod = declaredOrReset(props, "HealthCheckGracePeriod", ctx, 0);
        List<String> terminationPolicies = ctx.resolveStringList(props, "TerminationPolicies");
        AsgOptionalFields optionalFields = resolveOptionalFields(props, ctx);
        List<String> metricsCollection = resolveMetricsCollection(props, ctx);
        String instanceId = blankToNull(ctx.resolveOptional(props, "InstanceId"));
        List<TrafficSourceIdentifier> trafficSources = resolveTrafficSources(props, engine);
        List<LifecycleHookSpec> lifecycleHooks = resolveLifecycleHooks(props, engine);
        Map<String, List<String>> notifications = resolveNotificationConfigurations(props, engine);

        // provision() re-runs on every UpdateStack, so a same-named group already on file must be
        // reconciled via UpdateAutoScalingGroup instead of re-created (createAutoScalingGroup throws
        // AlreadyExists). TargetGroupARNs, LoadBalancerNames and Tags follow through their own
        // attach, detach and tagging calls. CloudFormation's own tags are written again, so that a
        // group which lacks one gets it back.
        Map<String, String> stackTags = ctx.stackOwnTags(r);
        Map<String, String> tags = resolveAsgTags(props, engine);
        tags.putAll(stackTags);
        Map<String, Boolean> tagPropagation = resolveAsgTagPropagation(props, engine);
        tagPropagation.putAll(propagated(stackTags));
        AutoScalingGroup prior = existingEntity(ctx, ctx.priorPhysicalId(), n -> requireAutoScalingGroup(region, n));
        AutoScalingGroup existing = ctx.reusesPriorEntity(name) ? prior : null;
        AutoScalingGroup asg;
        if (existing != null) {
            JsonNode priorProps = ctx.priorProperties();
            List<TrafficSourceIdentifier> priorTrafficSources = resolveTrafficSources(priorProps, ctx.priorEngine());
            List<LifecycleHookSpec> priorHooks = resolveLifecycleHooks(priorProps, ctx.priorEngine());
            // Each of these has actions of its own and acts only where the update changes it, so what was changed
            // outside the stack stays.
            Predicate<String> left = property -> ctx.leaves(GROUP, props, property);
            boolean leavesFields = ctx.leavesAllBut(GROUP, props, WITH_ACTIONS_OF_THEIR_OWN);
            boolean leavesTags = ctx.leavesTags(r);
            List<String> touchedHooks = left.test("LifecycleHookSpecificationList") ? List.of()
                    : touchedHookNames(priorHooks, lifecycleHooks);
            boolean notifies = !left.test(NOTIFICATION_CONFIGURATIONS);
            Map<String, List<String>> priorNotifications = notifies
                    ? resolveNotificationConfigurations(priorProps, ctx.priorEngine()) : Map.of();
            List<String> touchedTopics = notifies ? touchedTopics(priorNotifications, notifications) : List.of();
            AsgSnapshot snapshot = snapshotOf(existing, region, left, leavesFields, leavesTags, touchedHooks,
                    touchedTopics);
            if (ctx.writes(GROUP, props)) {
                requireLaunches(props, ctx, subnetIds, availabilityZones);
            }
            requireLost(r, name, "TargetGroupARNs", existing.getTargetGroupARNs(),
                    priorList(priorProps, "TargetGroupARNs", ctx), ctx.resolveStringList(props, "TargetGroupARNs"),
                    "LoadBalancerTargetGroups", left, ctx);
            requireLost(r, name, "LoadBalancerNames", existing.getLoadBalancerNames(),
                    priorList(priorProps, "LoadBalancerNames", ctx), ctx.resolveStringList(props, "LoadBalancerNames"),
                    "LoadBalancers", left, ctx);
            requireLost(r, name, "TrafficSources", existing.getTrafficSourceTypeByIdentifier().keySet(),
                    identifiers(priorTrafficSources), identifiers(trafficSources), "TrafficSources", left, ctx);
            if (!left.test("LifecycleHookSpecificationList")) {
                requireLostHooks(r, name, priorHooks, lifecycleHooks, ctx);
            }
            try {
                r.getAttributes().put(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR, MAPPER.writeValueAsString(snapshot));
            } catch (JacksonException e) {
                LOG.warnv("Could not serialize Auto Scaling group update snapshot for {0}: {1}",
                        r.getLogicalId(), e.getMessage());
            }

            if (!leavesFields) {
                autoScalingService.updateAutoScalingGroup(region, name,
                        blankToNull(launchConfigName),
                        blankToNull(launchTemplateId), blankToNull(launchTemplateName),
                        blankToNull(launchTemplateVersion),
                        mixedInstancesPolicy, minSize, maxSize, desiredCapacity, cooldown,
                        availabilityZones, subnetIds, healthCheckType, healthCheckGracePeriod, terminationPolicies,
                        optionalFields);
                clearDroppedFields(region, name, optionalFields, ctx);
            }
            if (!left.test("MetricsCollection")
                    && (metricsCollection != null || ctx.previouslyDeclared("MetricsCollection"))) {
                reconcileMetricsCollection(region, name, metricsCollection != null ? metricsCollection : List.of());
            }
            // What the previous template declared and this one does not goes; what was added outside the stack stays.
            reconcileAttachments(region, name,
                    left.test("TargetGroupARNs") ? List.of() : priorList(priorProps, "TargetGroupARNs", ctx),
                    left.test("TargetGroupARNs") ? List.of() : ctx.resolveStringList(props, "TargetGroupARNs"),
                    left.test("LoadBalancerNames") ? List.of() : priorList(priorProps, "LoadBalancerNames", ctx),
                    left.test("LoadBalancerNames") ? List.of() : ctx.resolveStringList(props, "LoadBalancerNames"));
            reconcileGroupTags(region, name, leavesTags ? Set.of()
                            : MovedTags.dropped(resolveAsgTags(priorProps, ctx.priorEngine()).keySet(), tags),
                    leavesTags || ctx.onlyTakesTags(r) ? stackTags : tags, tagPropagation);
            if (!left.test("TrafficSources")) {
                reconcileTrafficSources(region, name, priorTrafficSources, trafficSources);
            }
            if (!left.test("LifecycleHookSpecificationList")) {
                reconcileLifecycleHooks(region, name, priorHooks, lifecycleHooks);
            }
            if (notifies) {
                reconcileNotificationConfigurations(region, name, priorNotifications, notifications);
            }
            asg = requireAutoScalingGroup(region, name);
        } else {
            ctx.requireCreate(r, props);
            requireLaunches(props, ctx, subnetIds, availabilityZones);
            asg = autoScalingService.createAutoScalingGroup(region, name,
                    blankToNull(launchConfigName), instanceId,
                    blankToNull(launchTemplateId), blankToNull(launchTemplateName), blankToNull(launchTemplateVersion),
                    mixedInstancesPolicy, minSize, maxSize, desiredCapacity != null ? desiredCapacity : minSize,
                    cooldown != null ? cooldown : DEFAULT_COOLDOWN,
                    availabilityZones, subnetIds,
                    ctx.resolveStringList(props, "TargetGroupARNs"),
                    ctx.resolveStringList(props, "LoadBalancerNames"),
                    healthCheckType, healthCheckGracePeriod != null ? healthCheckGracePeriod : 0, terminationPolicies,
                    tags, tagPropagation, optionalFields);
            if (metricsCollection != null && !metricsCollection.isEmpty()) {
                autoScalingService.enableMetricsCollection(region, name, metricsCollection,
                        AutoScalingService.METRICS_GRANULARITY);
            }
            attachCreatedGroupExtras(r, ctx, name, trafficSources, lifecycleHooks, notifications);
            r.getAttributes().remove(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
        }
        // Ref returns the Auto Scaling group name.
        r.setPhysicalId(name);
        // AutoScalingGroupARN is the schema's only readOnlyProperty, so it is the attribute real
        // CloudFormation resolves. Arn is kept beside it because templates and tests here already
        // read that name, and dropping it would break them for no gain.
        r.getAttributes().put("AutoScalingGroupARN", asg.getAutoScalingGroupArn());
        r.getAttributes().put("Arn", asg.getAutoScalingGroupArn());
        ReplacementCleanup.record(r, ctx, attributesBefore, prior != null && change.replaces());
    }

    /**
     * Requires each launch from the launch templates the group names, as Auto Scaling does of who creates a group or
     * updates it ({@link AutoScalingLaunchRequests}), before the group is written. A tag of the stack may be on the
     * instances too, so it is none of the tags that are given here.
     */
    private void requireLaunches(JsonNode props, ProvisionContext ctx, List<String> subnetIds,
                                 List<String> availabilityZones) {
        if (props == null) {
            return;
        }
        CloudFormationTemplateEngine engine = ctx.engine();
        JsonNode mixed = props.path("MixedInstancesPolicy").path("LaunchTemplate");
        List<Template> overrides = new ArrayList<>();
        for (JsonNode override : mixed.path("Overrides")) {
            overrides.add(launchTemplate(override.path("LaunchTemplateSpecification"),
                    engine.resolve(override.path("InstanceType")), engine));
        }
        AutoScalingLaunchRequests.launches(AutoScalingLaunchRequests.launched(
                        launchTemplate(props.path("LaunchTemplate"), null, engine),
                        launchTemplate(mixed.path("LaunchTemplateSpecification"), null, engine), overrides),
                subnetIds, availabilityZones, AutoScalingLaunchRequests.propagated(resolveAsgTags(props, engine),
                        resolveAsgTagPropagation(props, engine))).forEach(launch -> requireLaunch(launch, ctx));
    }

    private static void requireLaunch(SentRequest launch, ProvisionContext ctx) {
        try {
            ctx.requireCreateRequest("ec2:RunInstances", launch);
        } catch (AwsException refused) {
            throw AutoScalingLaunchRequests.notAuthorized(launch, refused.getMessage());
        }
    }

    private static Template launchTemplate(JsonNode named, String instanceType, CloudFormationTemplateEngine engine) {
        return new Template(engine.resolve(named.path("LaunchTemplateId")),
                engine.resolve(named.path("LaunchTemplateName")), engine.resolve(named.path("Version")), instanceType);
    }

    /**
     * Requires the request that attaches the entries of {@code property} which both templates have and the group lost,
     * as the update attaches all of them. The right to attach a new one was asked for with the change of the property.
     */
    private static void requireLost(StackResource r, String group, String property, Collection<String> held,
                                    List<String> prior, List<String> wanted, String entries, Predicate<String> left,
                                    ProvisionContext ctx) {
        List<String> lost = wanted.stream().filter(entry -> prior.contains(entry) && !held.contains(entry)).toList();
        if (!lost.isEmpty() && !left.test(property)) {
            ObjectNode request = MAPPER.createObjectNode().put("AutoScalingGroupName", group);
            ArrayNode named = request.putArray(property);
            if ("TrafficSources".equals(property)) {
                lost.forEach(identifier -> named.addObject().put("Identifier", identifier));
            } else {
                lost.forEach(named::add);
            }
            ctx.requireMove(r, "autoscaling:Attach" + entries, "autoscaling:Detach" + entries, request);
        }
    }

    /** The same of the lifecycle hooks, of which one that was changed is written again too. */
    private void requireLostHooks(StackResource r, String group, List<LifecycleHookSpec> prior,
                                  List<LifecycleHookSpec> wanted, ProvisionContext ctx) {
        Map<String, LifecycleHook> held = autoScalingService.describeLifecycleHooks(ctx.region(), group, List.of())
                .stream().collect(Collectors.toMap(LifecycleHook::getLifecycleHookName, hook -> hook));
        for (LifecycleHookSpec spec : wanted) {
            LifecycleHook hook = held.get(spec.name());
            if (prior.contains(spec) && (hook == null || changes(spec, hook))) {
                ObjectNode request = MAPPER.createObjectNode().put("AutoScalingGroupName", group)
                        .put("LifecycleHookName", spec.name()).put("RoleARN", spec.roleArn())
                        .put("NotificationTargetARN", spec.notificationTargetArn());
                ctx.requireUpdateCall(r, "autoscaling:PutLifecycleHook", request);
                if (hook == null) {
                    ctx.undoneBy(r, "autoscaling:DeleteLifecycleHook", request);
                }
            }
        }
    }

    /** Whether {@code hook} is another one once {@code spec} is put, which leaves what it does not name. */
    private static boolean changes(LifecycleHookSpec spec, LifecycleHook hook) {
        return differs(spec.transition(), hook.getLifecycleTransition())
                || differs(spec.heartbeatTimeout(), hook.getHeartbeatTimeout())
                || differs(spec.defaultResult(), hook.getDefaultResult())
                || differs(spec.notificationMetadata(), hook.getNotificationMetadata())
                || differs(spec.notificationTargetArn(), hook.getNotificationTargetArn())
                || differs(spec.roleArn(), hook.getRoleArn());
    }

    private static boolean differs(Object named, Object held) {
        return named != null && !named.equals(held);
    }

    private static List<String> identifiers(List<TrafficSourceIdentifier> sources) {
        return sources.stream().map(TrafficSourceIdentifier::identifier).toList();
    }

    private static List<String> priorList(JsonNode priorProps, String name, ProvisionContext ctx) {
        return priorProps == null || !priorProps.hasNonNull(name) ? List.of()
                : ctx.priorEngine().resolveStringList(priorProps.get(name));
    }

    /**
     * The {@code TrafficSources} the template declares. The schema requires both members of an entry, so one that
     * names no {@code Identifier} or no {@code Type} is a template error.
     */
    private List<TrafficSourceIdentifier> resolveTrafficSources(JsonNode props, CloudFormationTemplateEngine engine) {
        List<TrafficSourceIdentifier> sources = new ArrayList<>();
        JsonNode node = props != null ? engine.resolveNode(props.get("TrafficSources")) : null;
        if (node == null || !node.isArray()) {
            return sources;
        }
        for (JsonNode entry : node) {
            String identifier = blankToNull(engine.resolve(entry.path("Identifier")));
            String type = blankToNull(engine.resolve(entry.path("Type")));
            if (identifier == null || type == null) {
                throw new AwsException("ValidationError", "TrafficSources requires Identifier and Type.", 400);
            }
            sources.add(new TrafficSourceIdentifier(identifier, type));
        }
        return sources;
    }

    /** Attaches the declared traffic sources, and detaches the ones that only the previous template declared. */
    private void reconcileTrafficSources(String region, String name, List<TrafficSourceIdentifier> prior,
                                         List<TrafficSourceIdentifier> desired) {
        Set<String> wanted = desired.stream().map(TrafficSourceIdentifier::identifier).collect(Collectors.toSet());
        List<TrafficSourceIdentifier> left = prior.stream().filter(source -> !wanted.contains(source.identifier()))
                .toList();
        if (!left.isEmpty()) {
            autoScalingService.detachTrafficSources(region, name, left);
        }
        if (!desired.isEmpty()) {
            autoScalingService.attachTrafficSources(region, name, desired);
        }
    }

    /** Puts the traffic sources back as they were: the ones attached since go, and the earlier ones are attached again. */
    private void restoreTrafficSources(AsgSnapshot snapshot) {
        AutoScalingGroup group = requireAutoScalingGroup(snapshot.region(), snapshot.name());
        List<TrafficSourceIdentifier> added = new ArrayList<>();
        group.getTrafficSourceTypeByIdentifier().forEach((identifier, type) -> {
            if (!snapshot.trafficSources().containsKey(identifier)) {
                added.add(new TrafficSourceIdentifier(identifier, type));
            }
        });
        if (!added.isEmpty()) {
            autoScalingService.detachTrafficSources(snapshot.region(), snapshot.name(), added);
        }
        if (!snapshot.trafficSources().isEmpty()) {
            List<TrafficSourceIdentifier> earlier = new ArrayList<>();
            snapshot.trafficSources().forEach((identifier, type) ->
                    earlier.add(new TrafficSourceIdentifier(identifier, type)));
            autoScalingService.attachTrafficSources(snapshot.region(), snapshot.name(), earlier);
        }
    }

    /**
     * The {@code LifecycleHookSpecificationList} the template declares. The schema requires the name and the
     * transition of every entry.
     */
    private List<LifecycleHookSpec> resolveLifecycleHooks(JsonNode props, CloudFormationTemplateEngine engine) {
        List<LifecycleHookSpec> hooks = new ArrayList<>();
        JsonNode node = props != null ? engine.resolveNode(props.get("LifecycleHookSpecificationList")) : null;
        if (node == null || !node.isArray()) {
            return hooks;
        }
        for (JsonNode entry : node) {
            String hookName = blankToNull(engine.resolve(entry.path("LifecycleHookName")));
            String transition = blankToNull(engine.resolve(entry.path("LifecycleTransition")));
            if (hookName == null || transition == null) {
                throw new AwsException("ValidationError",
                        "LifecycleHookSpecificationList requires LifecycleHookName and LifecycleTransition.", 400);
            }
            hooks.add(new LifecycleHookSpec(hookName, transition,
                    parseOptionalInt("HeartbeatTimeout", engine.resolve(entry.path("HeartbeatTimeout"))),
                    blankToNull(engine.resolve(entry.path("DefaultResult"))),
                    blankToNull(engine.resolve(entry.path("NotificationMetadata"))),
                    blankToNull(engine.resolve(entry.path("NotificationTargetARN"))),
                    blankToNull(engine.resolve(entry.path("RoleARN")))));
        }
        return hooks;
    }

    /**
     * Puts the declared hooks on the group and deletes the ones that only the previous template declared. PutLifecycleHook
     * leaves what it does not get, so a heartbeat timeout or default result that this template drops is sent with its
     * default.
     */
    private void reconcileLifecycleHooks(String region, String name, List<LifecycleHookSpec> prior,
                                         List<LifecycleHookSpec> desired) {
        Set<String> wanted = desired.stream().map(LifecycleHookSpec::name).collect(Collectors.toSet());
        for (LifecycleHookSpec left : prior) {
            if (!wanted.contains(left.name())) {
                autoScalingService.deleteLifecycleHook(region, name, left.name());
            }
        }
        Map<String, LifecycleHookSpec> declaredBefore = new LinkedHashMap<>();
        prior.forEach(spec -> declaredBefore.put(spec.name(), spec));
        for (LifecycleHookSpec spec : desired) {
            LifecycleHookSpec before = declaredBefore.get(spec.name());
            Integer heartbeat = spec.heartbeatTimeout() == null && before != null && before.heartbeatTimeout() != null
                    ? Integer.valueOf(DEFAULT_HEARTBEAT_TIMEOUT) : spec.heartbeatTimeout();
            String defaultResult = spec.defaultResult() == null && before != null && before.defaultResult() != null
                    ? DEFAULT_HOOK_RESULT : spec.defaultResult();
            autoScalingService.putLifecycleHook(region, name, spec.name(), spec.transition(),
                    spec.notificationTargetArn(), spec.roleArn(), spec.notificationMetadata(), heartbeat,
                    defaultResult);
        }
    }

    /**
     * Sets up what a group created by CloudFormation carries beyond the create call: its traffic sources, its
     * lifecycle hooks and its notification configurations. A group that cannot take them is deleted again, since a
     * create that fails leaves the stack no physical id to delete it by.
     */
    private void attachCreatedGroupExtras(StackResource r, ProvisionContext ctx, String name,
                                          List<TrafficSourceIdentifier> trafficSources,
                                          List<LifecycleHookSpec> lifecycleHooks,
                                          Map<String, List<String>> notifications) {
        String region = ctx.region();
        try {
            if (!trafficSources.isEmpty()) {
                autoScalingService.attachTrafficSources(region, name, trafficSources);
            }
            reconcileLifecycleHooks(region, name, List.of(), lifecycleHooks);
            reconcileNotificationConfigurations(region, name, Map.of(), notifications);
        } catch (RuntimeException failure) {
            CfnRollback.removeCreated(r, ctx, name, failure, () -> deleteAutoScalingGroup(region, name));
            throw failure;
        }
    }

    private static List<String> touchedHookNames(List<LifecycleHookSpec> prior, List<LifecycleHookSpec> desired) {
        List<String> names = new ArrayList<>();
        for (LifecycleHookSpec spec : prior) {
            if (!names.contains(spec.name())) {
                names.add(spec.name());
            }
        }
        for (LifecycleHookSpec spec : desired) {
            if (!names.contains(spec.name())) {
                names.add(spec.name());
            }
        }
        return names;
    }

    /** What {@code existing} is, without what {@code left} says that the update leaves. */
    private AsgSnapshot snapshotOf(AutoScalingGroup existing, String region, Predicate<String> left,
                                   boolean leavesFields, boolean leavesTags, List<String> touchedHooks,
                                   List<String> touchedTopics) {
        String name = existing.getAutoScalingGroupName();
        return new AsgSnapshot(
                region,
                name,
                existing.getLaunchConfigurationName(),
                existing.getLaunchTemplateId(),
                existing.getLaunchTemplateName(),
                existing.getLaunchTemplateVersion(),
                existing.getMixedInstancesPolicy(),
                leavesFields ? null : existing.getMinSize(),
                existing.getMaxSize(),
                existing.getDesiredCapacity(),
                existing.getDefaultCooldown(),
                existing.getAvailabilityZones() != null ? List.copyOf(existing.getAvailabilityZones()) : List.of(),
                existing.getSubnetIds() != null ? List.copyOf(existing.getSubnetIds()) : List.of(),
                existing.getHealthCheckType(),
                existing.getHealthCheckGracePeriod(),
                existing.getTerminationPolicies() != null ? List.copyOf(existing.getTerminationPolicies()) : List.of(),
                existing.getDesiredCapacityType(),
                existing.getCapacityRebalance(),
                existing.getMaxInstanceLifetime(),
                existing.getDefaultInstanceWarmup(),
                existing.getServiceLinkedRoleArn(),
                existing.getInstanceMaintenancePolicy(),
                existing.getAvailabilityZoneDistribution(),
                existing.getCapacityReservationSpecification(),
                left.test("MetricsCollection") ? null : existing.getEnabledMetrics() != null
                        ? List.copyOf(existing.getEnabledMetrics()) : List.of(),
                left.test("TargetGroupARNs") ? null : List.copyOf(existing.getTargetGroupARNs()),
                left.test("LoadBalancerNames") ? null : List.copyOf(existing.getLoadBalancerNames()),
                leavesTags ? null : new LinkedHashMap<>(existing.getTags()),
                leavesTags ? null : new LinkedHashMap<>(existing.getTagPropagateAtLaunch()),
                left.test("TrafficSources") ? null
                        : new LinkedHashMap<>(existing.getTrafficSourceTypeByIdentifier()),
                hookSnapshots(region, name, touchedHooks),
                touchedHooks,
                existing.getPlacementGroup(),
                existing.getNewInstancesProtectedFromScaleIn(),
                existing.getDeletionProtection(),
                existing.getContext(),
                existing.getAvailabilityZoneIds() != null ? List.copyOf(existing.getAvailabilityZoneIds()) : null,
                existing.getAvailabilityZoneImpairmentPolicy(),
                existing.getInstanceLifecyclePolicy(),
                notificationSnapshots(region, name, touchedTopics),
                touchedTopics
        );
    }

    /** The stored form of the hooks this update can change. An empty name list would describe every hook, so it asks for none. */
    private List<HookSnapshot> hookSnapshots(String region, String name, List<String> hookNames) {
        if (hookNames.isEmpty()) {
            return List.of();
        }
        List<HookSnapshot> snapshots = new ArrayList<>();
        for (LifecycleHook hook : autoScalingService.describeLifecycleHooks(region, name, hookNames)) {
            snapshots.add(new HookSnapshot(hook.getLifecycleHookName(), hook.getLifecycleTransition(),
                    hook.getNotificationTargetArn(), hook.getRoleArn(), hook.getNotificationMetadata(),
                    hook.getHeartbeatTimeout(), hook.getDefaultResult()));
        }
        return snapshots;
    }

    /** Puts back the hooks the update could change: the ones that existed as they were, the ones it added gone. */
    private void restoreLifecycleHooks(AsgSnapshot snapshot) {
        Map<String, HookSnapshot> before = new LinkedHashMap<>();
        snapshot.lifecycleHooks().forEach(hook -> before.put(hook.name(), hook));
        for (String hookName : snapshot.touchedLifecycleHooks()) {
            HookSnapshot hook = before.get(hookName);
            if (hook == null) {
                autoScalingService.deleteLifecycleHook(snapshot.region(), snapshot.name(), hookName);
            } else {
                // An empty target removes the one an update set, as PutLifecycleHook describes.
                autoScalingService.putLifecycleHook(snapshot.region(), snapshot.name(), hook.name(),
                        hook.transition(), hook.notificationTargetArn() != null ? hook.notificationTargetArn() : "",
                        hook.roleArn(), hook.notificationMetadata(), hook.heartbeatTimeout(), hook.defaultResult());
            }
        }
    }

    /**
     * The {@code NotificationConfigurations} the template declares: the event types of each topic, in the order the
     * template gives them. The service takes no topic without an event type, so an entry that names no
     * {@code TopicARN} or no {@code NotificationTypes} is a template error; a topic named twice keeps its last entry.
     */
    private Map<String, List<String>> resolveNotificationConfigurations(JsonNode props,
                                                                        CloudFormationTemplateEngine engine) {
        Map<String, List<String>> topics = new LinkedHashMap<>();
        JsonNode node = props != null ? engine.resolveNode(props.get(NOTIFICATION_CONFIGURATIONS)) : null;
        if (node == null || !node.isArray()) {
            return topics;
        }
        for (JsonNode entry : node) {
            String topicArn = blankToNull(engine.resolve(entry.path("TopicARN")));
            List<String> types = new ArrayList<>();
            JsonNode declared = engine.resolveNode(entry.get("NotificationTypes"));
            if (declared != null && declared.isArray()) {
                for (JsonNode declaredType : declared) {
                    String type = blankToNull(engine.resolve(declaredType));
                    if (type != null && !types.contains(type)) {
                        types.add(type);
                    }
                }
            }
            if (topicArn == null || types.isEmpty()) {
                throw new AwsException("ValidationError",
                        "NotificationConfigurations requires TopicARN and NotificationTypes.", 400);
            }
            topics.put(topicArn, types);
        }
        return topics;
    }

    /**
     * Sends the declared topics what the template names for them, and stops sending to the ones that only the
     * previous template declared, where it still does. A topic whose event types are as the previous template gave them
     * is left alone.
     */
    private void reconcileNotificationConfigurations(String region, String name, Map<String, List<String>> prior,
                                                     Map<String, List<String>> desired) {
        List<String> dropped = prior.keySet().stream().filter(topicArn -> !desired.containsKey(topicArn)).toList();
        notificationSnapshots(region, name, dropped).forEach(sent ->
                autoScalingService.deleteNotificationConfiguration(region, name, sent.topicArn()));
        desired.forEach((topicArn, types) -> {
            List<String> before = prior.get(topicArn);
            if (before == null || !Set.copyOf(before).equals(Set.copyOf(types))) {
                autoScalingService.putNotificationConfiguration(region, name, topicArn, types);
            }
        });
    }

    private static List<String> touchedTopics(Map<String, List<String>> prior, Map<String, List<String>> desired) {
        Set<String> topics = new LinkedHashSet<>(prior.keySet());
        topics.addAll(desired.keySet());
        return List.copyOf(topics);
    }

    /** The stored form of what the group sends to the topics this update can change. */
    private List<NotificationSnapshot> notificationSnapshots(String region, String name, List<String> topics) {
        Map<String, List<String>> typesByTopic = new LinkedHashMap<>();
        for (NotificationConfiguration configuration : autoScalingService.notificationsOf(region, name)) {
            if (topics.contains(configuration.getTopicArn())) {
                typesByTopic.computeIfAbsent(configuration.getTopicArn(), topic -> new ArrayList<>())
                        .add(configuration.getNotificationType());
            }
        }
        List<NotificationSnapshot> snapshots = new ArrayList<>();
        typesByTopic.forEach((topicArn, types) -> snapshots.add(new NotificationSnapshot(topicArn, types)));
        return snapshots;
    }

    /** Puts back what the update could change: the topics that were sent to as they were, the ones it added gone. */
    private void restoreNotificationConfigurations(AsgSnapshot snapshot) {
        Map<String, List<String>> before = new LinkedHashMap<>();
        snapshot.touchedNotificationTopics().forEach(topicArn -> before.put(topicArn, List.of()));
        snapshot.notificationConfigurations().forEach(entry -> before.put(entry.topicArn(), entry.notificationTypes()));
        if (!before.isEmpty()) {
            autoScalingService.putBackNotificationConfigurations(snapshot.region(), snapshot.name(), before);
        }
    }

    /** Attaches the desired target groups and load balancers, and detaches the ones that only the prior lists name. */
    private void reconcileAttachments(String region, String name, List<String> priorTargetGroups,
                                      List<String> targetGroups, List<String> priorLoadBalancers,
                                      List<String> loadBalancers) {
        List<String> leftTargetGroups = priorTargetGroups.stream().filter(arn -> !targetGroups.contains(arn)).toList();
        if (!leftTargetGroups.isEmpty()) {
            autoScalingService.detachLoadBalancerTargetGroups(region, name, leftTargetGroups);
        }
        if (!targetGroups.isEmpty()) {
            autoScalingService.attachLoadBalancerTargetGroups(region, name, targetGroups);
        }
        List<String> leftLoadBalancers = priorLoadBalancers.stream().filter(lb -> !loadBalancers.contains(lb)).toList();
        if (!leftLoadBalancers.isEmpty()) {
            autoScalingService.detachLoadBalancers(region, name, leftLoadBalancers);
        }
        if (!loadBalancers.isEmpty()) {
            autoScalingService.attachLoadBalancers(region, name, loadBalancers);
        }
    }

    private void reconcileGroupTags(String region, String name, Set<String> priorKeys, Map<String, String> tags,
                                    Map<String, Boolean> propagateAtLaunch) {
        List<String> dropped = priorKeys.stream().filter(key -> !tags.containsKey(key)).toList();
        if (!dropped.isEmpty()) {
            autoScalingService.deleteTags(region, name, TAGGED_RESOURCE_TYPE, dropped);
        }
        if (!tags.isEmpty()) {
            autoScalingService.createOrUpdateTags(region, name, TAGGED_RESOURCE_TYPE, tags, propagateAtLaunch);
        }
    }

    /**
     * Unsets the settings this update drops, as they are in a group created without them: the update call would
     * keep a false, a 0 and the stored text. The zone ids are not here: a group keeps the zones it has.
     */
    private void clearDroppedFields(String region, String name, AsgOptionalFields declared, ProvisionContext ctx) {
        boolean rebalance = declared.capacityRebalance() == null && ctx.previouslyDeclared("CapacityRebalance");
        boolean lifetime = declared.maxInstanceLifetime() == null && ctx.previouslyDeclared("MaxInstanceLifetime");
        boolean protectedFromScaleIn = declared.newInstancesProtectedFromScaleIn() == null
                && ctx.previouslyDeclared("NewInstancesProtectedFromScaleIn");
        boolean placement = declared.placementGroup() == null && ctx.previouslyDeclared("PlacementGroup");
        boolean deletionProtection = declared.deletionProtection() == null
                && ctx.previouslyDeclared("DeletionProtection");
        boolean groupContext = declared.context() == null && ctx.previouslyDeclared("Context");
        boolean impairment = declared.availabilityZoneImpairmentPolicy() == null
                && ctx.previouslyDeclared("AvailabilityZoneImpairmentPolicy");
        boolean lifecyclePolicy = declared.instanceLifecyclePolicy() == null
                && ctx.previouslyDeclared("InstanceLifecyclePolicy");
        if (!rebalance && !lifetime && !protectedFromScaleIn && !placement && !deletionProtection && !groupContext
                && !impairment && !lifecyclePolicy) {
            return;
        }
        AutoScalingGroup group = requireAutoScalingGroup(region, name);
        if (rebalance) {
            group.setCapacityRebalance(null);
        }
        if (lifetime) {
            group.setMaxInstanceLifetime(null);
        }
        if (protectedFromScaleIn) {
            group.setNewInstancesProtectedFromScaleIn(null);
        }
        if (placement) {
            group.setPlacementGroup(null);
        }
        if (deletionProtection) {
            group.setDeletionProtection(null);
        }
        if (groupContext) {
            group.setContext(null);
        }
        if (impairment) {
            group.setAvailabilityZoneImpairmentPolicy(null);
        }
        if (lifecyclePolicy) {
            group.setInstanceLifecyclePolicy(null);
        }
        autoScalingService.saveAutoScalingGroupIfPresent(group);
    }

    /** "Stack-level tags are automatically applied to EC2 instances regardless of the PropagateAtLaunch setting." */
    private static Map<String, Boolean> propagated(Map<String, String> tags) {
        Map<String, Boolean> propagation = new LinkedHashMap<>();
        tags.keySet().forEach(key -> propagation.put(key, true));
        return propagation;
    }

    private void clearUnsetSnapshotMembers(AsgSnapshot snapshot) {
        AutoScalingGroup group = requireAutoScalingGroup(snapshot.region(), snapshot.name());
        if (snapshot.desiredCapacityType() == null) {
            group.setDesiredCapacityType(null);
        }
        if (snapshot.capacityRebalance() == null) {
            group.setCapacityRebalance(null);
        }
        if (snapshot.maxInstanceLifetime() == null) {
            group.setMaxInstanceLifetime(null);
        }
        if (snapshot.placementGroup() == null) {
            group.setPlacementGroup(null);
        }
        if (snapshot.newInstancesProtectedFromScaleIn() == null) {
            group.setNewInstancesProtectedFromScaleIn(null);
        }
        if (snapshot.deletionProtection() == null) {
            group.setDeletionProtection(null);
        }
        if (snapshot.context() == null) {
            group.setContext(null);
        }
        if (snapshot.availabilityZoneIds() == null) {
            group.setAvailabilityZoneIds(null);
        }
        if (snapshot.availabilityZoneImpairmentPolicy() == null) {
            group.setAvailabilityZoneImpairmentPolicy(null);
        }
        if (snapshot.instanceLifecyclePolicy() == null) {
            group.setInstanceLifecyclePolicy(null);
        }
        if (snapshot.serviceLinkedRoleArn() == null) {
            group.setServiceLinkedRoleArn(null);
        }
        if (snapshot.availabilityZoneDistribution() == null) {
            group.setAvailabilityZoneDistribution(null);
        }
        if (snapshot.capacityReservationSpecification() == null) {
            group.setCapacityReservationSpecification(null);
        }
        autoScalingService.saveAutoScalingGroupIfPresent(group);
    }

    private AutoScalingGroup requireAutoScalingGroup(String region, String name) {
        List<AutoScalingGroup> found = autoScalingService.describeAutoScalingGroups(region, List.of(name));
        if (found.isEmpty()) {
            throw new AwsException("ValidationError", "Auto Scaling group '" + name + "' not found.", 400);
        }
        return found.getFirst();
    }

    /**
     * The optional group properties the schema defines that Create/UpdateAutoScalingGroup also
     * carry. Absent stays null so an update overwrites only what the template set, which is what
     * {@code AsgOptionalFields.applyToExistingGroup} and the Query handler's
     * {@code UpdateAutoScalingGroup} both do.
     */
    private AsgOptionalFields resolveOptionalFields(JsonNode props, ProvisionContext ctx) {
        String capacityRebalance = ctx.resolveOptional(props, "CapacityRebalance");
        return new AsgOptionalFields(
                blankToNull(ctx.resolveOptional(props, "DesiredCapacityType")),
                capacityRebalance == null || capacityRebalance.isBlank()
                        ? null
                        : Boolean.parseBoolean(capacityRebalance),
                parseOptionalInt("MaxInstanceLifetime", ctx.resolveOptional(props, "MaxInstanceLifetime")),
                parseOptionalInt("DefaultInstanceWarmup", ctx.resolveOptional(props, "DefaultInstanceWarmup")),
                ctx.resolveOptional(props, "ServiceLinkedRoleARN"),
                resolveInstanceMaintenancePolicy(props, ctx),
                resolveAvailabilityZoneDistribution(props, ctx),
                resolveCapacityReservationSpecification(props, ctx),
                blankToNull(ctx.resolveOptional(props, "PlacementGroup")),
                ctx.resolveOptionalBoolean(props, "NewInstancesProtectedFromScaleIn"),
                blankToNull(ctx.resolveOptional(props, "DeletionProtection")),
                blankToNull(ctx.resolveOptional(props, "Context")),
                props != null && props.hasNonNull("AvailabilityZoneIds")
                        ? ctx.resolveStringList(props, "AvailabilityZoneIds") : null,
                resolveAvailabilityZoneImpairmentPolicy(props, ctx),
                resolveInstanceLifecyclePolicy(props, ctx));
    }

    private AvailabilityZoneImpairmentPolicy resolveAvailabilityZoneImpairmentPolicy(JsonNode props,
                                                                                    ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "AvailabilityZoneImpairmentPolicy", ctx);
        if (node == null) {
            return null;
        }
        return new AvailabilityZoneImpairmentPolicy(ctx.resolveOptionalBoolean(node, "ZonalShiftEnabled"),
                blankToNull(ctx.resolveOptional(node, "ImpairedZoneHealthCheckBehavior")));
    }

    private InstanceLifecyclePolicy resolveInstanceLifecyclePolicy(JsonNode props, ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "InstanceLifecyclePolicy", ctx);
        if (node == null) {
            return null;
        }
        JsonNode triggers = objectProperty(node, "RetentionTriggers", ctx);
        return new InstanceLifecyclePolicy(triggers != null
                ? blankToNull(ctx.resolveOptional(triggers, "TerminateHookAbandon")) : null);
    }

    private InstanceMaintenancePolicy resolveInstanceMaintenancePolicy(JsonNode props, ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "InstanceMaintenancePolicy", ctx);
        if (node == null) {
            return null;
        }
        return new InstanceMaintenancePolicy(
                parseOptionalInt("MinHealthyPercentage", ctx.resolveOptional(node, "MinHealthyPercentage")),
                parseOptionalInt("MaxHealthyPercentage", ctx.resolveOptional(node, "MaxHealthyPercentage")));
    }

    private AvailabilityZoneDistribution resolveAvailabilityZoneDistribution(JsonNode props, ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "AvailabilityZoneDistribution", ctx);
        if (node == null) {
            return null;
        }
        String strategy = blankToNull(ctx.resolveOptional(node, "CapacityDistributionStrategy"));
        return strategy != null ? new AvailabilityZoneDistribution(strategy) : null;
    }

    private CapacityReservationSpecification resolveCapacityReservationSpecification(JsonNode props,
                                                                                    ProvisionContext ctx) {
        JsonNode node = objectProperty(props, "CapacityReservationSpecification", ctx);
        if (node == null) {
            return null;
        }
        String preference = blankToNull(ctx.resolveOptional(node, "CapacityReservationPreference"));
        if (preference == null) {
            throw new AwsException("ValidationError",
                    "CapacityReservationSpecification requires CapacityReservationPreference.", 400);
        }
        CapacityReservationSpecification specification = new CapacityReservationSpecification();
        specification.setCapacityReservationPreference(preference);
        JsonNode target = objectProperty(node, "CapacityReservationTarget", ctx);
        if (target != null) {
            specification.setCapacityReservationIds(ctx.resolveStringList(target, "CapacityReservationIds"));
            specification.setCapacityReservationResourceGroupArns(
                    ctx.resolveStringList(target, "CapacityReservationResourceGroupArns"));
        }
        return specification;
    }

    /**
     * The metric names that {@code MetricsCollection} enables, or {@code null} when the template
     * omits the property. The schema allows several entries. Their metric lists are merged, and an
     * entry naming no metrics stands for all of them, as it does on EnableMetricsCollection. The
     * schema requires {@code Granularity} on every entry.
     */
    private List<String> resolveMetricsCollection(JsonNode props, ProvisionContext ctx) {
        JsonNode node = props != null ? ctx.engine().resolveNode(props.get("MetricsCollection")) : null;
        if (node == null || !node.isArray()) {
            return null;
        }
        List<String> metrics = new ArrayList<>();
        for (JsonNode entry : node) {
            String granularity = blankToNull(ctx.resolveOptional(entry, "Granularity"));
            if (granularity == null) {
                throw new AwsException("ValidationError", "MetricsCollection requires Granularity.", 400);
            }
            if (!AutoScalingService.METRICS_GRANULARITY.equals(granularity)) {
                throw new AwsException("ValidationError", AutoScalingService.INVALID_GRANULARITY_MESSAGE, 400);
            }
            List<String> named = ctx.resolveStringList(entry, "Metrics");
            AutoScalingService.validateMetricNames(named);
            for (String metric : named.isEmpty() ? AutoScalingService.GROUP_METRICS : named) {
                if (!metrics.contains(metric)) {
                    metrics.add(metric);
                }
            }
        }
        return metrics;
    }

    /**
     * Makes the group's enabled metrics exactly {@code desired}, so an empty list, which is also what an
     * update that drops {@code MetricsCollection} gives, disables them all.
     */
    private void reconcileMetricsCollection(String region, String name, List<String> desired) {
        autoScalingService.disableMetricsCollection(region, name, List.of());
        if (!desired.isEmpty()) {
            autoScalingService.enableMetricsCollection(region, name, desired,
                    AutoScalingService.METRICS_GRANULARITY);
        }
    }

    private JsonNode objectProperty(JsonNode props, String name, ProvisionContext ctx) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode node = ctx.engine().resolveNode(props.get(name));
        return node != null && node.isObject() ? node : null;
    }

    /**
     * Builds the {@code MixedInstancesPolicy} of an Auto Scaling group from template properties, in the
     * same shape the Query API parser produces. Returns {@code null} when the property is absent, so
     * that the group falls back to its {@code LaunchTemplate} or {@code LaunchConfigurationName}.
     */
    private MixedInstancesPolicy resolveMixedInstancesPolicy(JsonNode props,
                                                             CloudFormationTemplateEngine engine) {
        if (props == null || !props.has("MixedInstancesPolicy") || props.get("MixedInstancesPolicy").isNull()) {
            return null;
        }
        JsonNode policyNode = props.get("MixedInstancesPolicy");
        MixedInstancesPolicy policy = new MixedInstancesPolicy();

        JsonNode launchTemplateNode = policyNode.path("LaunchTemplate");
        if (launchTemplateNode.isObject()) {
            MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
            JsonNode specNode = launchTemplateNode.path("LaunchTemplateSpecification");
            if (specNode.isObject()) {
                MixedInstancesPolicy.LaunchTemplateSpecification specification =
                        new MixedInstancesPolicy.LaunchTemplateSpecification();
                specification.setLaunchTemplateId(blankToNull(engine.resolve(specNode.path("LaunchTemplateId"))));
                specification.setLaunchTemplateName(blankToNull(engine.resolve(specNode.path("LaunchTemplateName"))));
                specification.setVersion(blankToNull(engine.resolve(specNode.path("Version"))));
                launchTemplate.setLaunchTemplateSpecification(specification);
            }
            for (JsonNode overrideNode : launchTemplateNode.path("Overrides")) {
                JsonNode ownTemplate = overrideNode.path("LaunchTemplateSpecification");
                AutoScalingService.requireTemplateOfVersion(engine.resolve(ownTemplate.path("LaunchTemplateId")),
                        engine.resolve(ownTemplate.path("LaunchTemplateName")),
                        blankToNull(engine.resolve(ownTemplate.path("Version"))));
                String instanceType = engine.resolve(overrideNode.path("InstanceType"));
                if (instanceType != null && !instanceType.isBlank()) {
                    MixedInstancesPolicy.LaunchTemplateOverride override =
                            new MixedInstancesPolicy.LaunchTemplateOverride();
                    override.setInstanceType(instanceType);
                    override.setWeightedCapacity(overrideNode.hasNonNull("WeightedCapacity")
                            ? engine.resolve(overrideNode.get("WeightedCapacity"))
                            : null);
                    launchTemplate.getOverrides().add(override);
                }
            }
            policy.setLaunchTemplate(launchTemplate);
        }

        JsonNode distributionNode = policyNode.path("InstancesDistribution");
        if (distributionNode.isObject()) {
            MixedInstancesPolicy.InstancesDistribution distribution =
                    new MixedInstancesPolicy.InstancesDistribution();
            distribution.setOnDemandBaseCapacity(parseOptionalInt("OnDemandBaseCapacity",
                    engine.resolve(distributionNode.path("OnDemandBaseCapacity"))));
            distribution.setOnDemandPercentageAboveBaseCapacity(
                    parseOptionalInt("OnDemandPercentageAboveBaseCapacity",
                            engine.resolve(distributionNode.path("OnDemandPercentageAboveBaseCapacity"))));
            distribution.setSpotAllocationStrategy(
                    blankToNull(engine.resolve(distributionNode.path("SpotAllocationStrategy"))));
            policy.setInstancesDistribution(distribution);
        }
        return policy;
    }

    /**
     * Reads an optional integer property. A value that is present but not a number is a template
     * error, and AWS rejects it rather than treating it as absent.
     */
    private Integer parseOptionalInt(String field, String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    "Value of property " + field + " must be an integer.", 400);
        }
    }

    private int parseIntProp(JsonNode props, String name, ProvisionContext ctx, int fallback) {
        String value = ctx.resolveOptional(props, name);
        if (value == null || value.isBlank()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** The declared value, {@code byDefault} when this update drops it, and null when the stack never declared it. */
    private Integer declaredOrReset(JsonNode props, String name, ProvisionContext ctx, int byDefault) {
        return blankToNull(ctx.resolveOptional(props, name)) != null || ctx.previouslyDeclared(name)
                ? Integer.valueOf(parseIntProp(props, name, ctx, byDefault)) : null;
    }

    private Map<String, String> resolveAsgTags(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, String> tags = new LinkedHashMap<>();
        JsonNode tagsNode = props != null ? engine.resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = engine.resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    tags.put(key, engine.resolve(tag.path("Value")));
                }
            }
        }
        return tags;
    }

    private Map<String, Boolean> resolveAsgTagPropagation(JsonNode props, CloudFormationTemplateEngine engine) {
        Map<String, Boolean> propagation = new LinkedHashMap<>();
        JsonNode tagsNode = props != null ? engine.resolveNode(props.get("Tags")) : null;
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = engine.resolve(tag.path("Key"));
                if (!key.isEmpty()) {
                    propagation.put(key, Boolean.parseBoolean(engine.resolve(tag.path("PropagateAtLaunch"))));
                }
            }
        }
        return propagation;
    }

    /**
     * Looks up {@code name} when this is an update re-invocation for the same physical entity,
     * returning {@code null} on a fresh create, on a rename (which the caller handles as a
     * replacement), or when the entity is missing on the backend despite the stack still
     * remembering a physical id, for instance because it was deleted out of band.
     */
    private <T> T existingEntity(ProvisionContext ctx, String name, Function<String, T> lookup) {
        if (!ctx.reusesPriorEntity(name)) {
            return null;
        }
        try {
            return lookup.apply(name);
        } catch (AwsException notFound) {
            // Expected when the resource was deleted out of band since the prior update; the
            // caller falls back to creating it fresh under the same name.
            LOG.debugv(notFound, "No existing {0} found on file, falling back to create", name);
            return null;
        }
    }

    private String blankToNull(String value) {
        return (value == null || value.isBlank()) ? null : value;
    }
}
