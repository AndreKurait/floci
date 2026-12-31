package io.floci.aws.services.autoscaling;

import com.cronutils.model.CronType;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.parser.CronParser;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ScalingAdjustments;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingValidator;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneImpairmentPolicy;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLifecyclePolicy;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.InstanceRefreshLaunch;
import io.floci.aws.services.autoscaling.model.InstanceRefreshReplacement;
import io.floci.aws.services.autoscaling.model.InstanceRefreshRollback;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationOptions;
import io.floci.aws.services.autoscaling.model.LaunchLifecycleAction;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.autoscaling.model.ScheduledAction;
import io.floci.aws.services.autoscaling.model.WarmPoolConfiguration;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2UserDataDecoder;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class AutoScalingService implements PassedRoleLookup {

    /** The tag Auto Scaling puts on every instance it launches or attaches, valued with the group's name. */
    static final String GROUP_NAME_TAG = "aws:autoscaling:groupName";

    static boolean isPendingLaunch(String state) {
        return "Pending".equals(state) || "Pending:Wait".equals(state) || "Pending:Proceed".equals(state);
    }

    /** How long a request waits for its instances at most: less than an SDK waits for an answer. */
    private static final Duration INSTANCES_WAIT = Duration.ofSeconds(25);
    private static final Duration INSTANCES_POLL = Duration.ofMillis(50);
    /** The status of a group from the request to delete it until its instances are terminated. */
    static final String DELETING = "Delete in progress";
    /** How long a stack waits for the end of its group's deletion before it fails; another attempt waits again. */
    private static final Duration DELETION_WAIT = Duration.ofMinutes(30);
    /** How often a deletion looks again for instances of its group that still run. */
    private static final Duration DELETION_POLL = Duration.ofSeconds(5);
    /** How long the deletion of a group without instances is waited for, which mostly takes milliseconds. */
    private static final Duration EMPTY_GROUP_WAIT = Duration.ofSeconds(2);
    private static final Set<String> ENDING_STATES = Set.of("shutting-down", "terminated");
    /** The status checks, one a minute, that an instance fails in a row before its group replaces it. */
    private static final int FAILED_STATUS_CHECKS = 3;

    private static final Set<String> DETACHABLE_STATES = Set.of("InService", "Standby", "Pending:Retained",
            "Terminating:Retained", "Warmed:Pending:Retained", "Warmed:Terminating:Retained");

    private final Event<AutoScalingGroupChanged> groupChanges;
    private final ElbV2Service elbV2Service;
    private final int maxCapacityReservationIds;
    private final List<String> multipleCapacityReservationScopes;
    private final Clock clock;
    // Not final: only the CDI constructor has the configuration.
    private boolean forceDeleteAwaitsInstances;
    private boolean updateAwaitsInstances;
    private List<String> additionalScalingProcesses = List.of();

    public AutoScalingService() {
        this((Event<AutoScalingGroupChanged>) null, null);
    }

    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges) {
        this(groupChanges, null);
    }

    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                       EmulatorConfig config, ElbClassicService elbClassicService) {
        this(groupChanges, elbV2Service, config, elbClassicService, null);
    }

    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                       EmulatorConfig config, ElbClassicService elbClassicService,
                       AutoScalingEventPublisher eventPublisher) {
        this(groupChanges, elbV2Service, config, elbClassicService, eventPublisher, null);
    }

    @Inject
    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                       EmulatorConfig config, ElbClassicService elbClassicService,
                       AutoScalingEventPublisher eventPublisher, AutoScalingLifecycleNotifier lifecycleNotifier) {
        this(groupChanges, elbV2Service, config.services().autoscaling().maxCapacityReservationIds(),
                config.services().autoscaling().multipleCapacityReservationScopes().orElse(List.of()),
                elbClassicService, Clock.systemUTC(), eventPublisher, lifecycleNotifier);
        this.forceDeleteAwaitsInstances = config.services().autoscaling().forceDeleteAwaitsInstances();
        this.updateAwaitsInstances = config.services().autoscaling().updateAwaitsInstances();
        this.additionalScalingProcesses = config.services().autoscaling().additionalScalingProcesses()
                .orElse(List.of()).stream().map(String::trim).filter(process -> !process.isEmpty()).toList();
    }

    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service) {
        this(groupChanges, elbV2Service, 1);
    }

    AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                       int maxCapacityReservationIds) {
        this(groupChanges, elbV2Service, maxCapacityReservationIds, List.of());
    }

    private AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                              int maxCapacityReservationIds, List<String> multipleCapacityReservationScopes) {
        this(groupChanges, elbV2Service, maxCapacityReservationIds, multipleCapacityReservationScopes, null);
    }

    private AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                               int maxCapacityReservationIds, List<String> multipleCapacityReservationScopes,
                               ElbClassicService elbClassicService) {
        this(groupChanges, elbV2Service, maxCapacityReservationIds, multipleCapacityReservationScopes,
                elbClassicService, Clock.systemUTC());
    }

    private AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                               int maxCapacityReservationIds, List<String> multipleCapacityReservationScopes,
                               ElbClassicService elbClassicService, Clock clock) {
        this(groupChanges, elbV2Service, maxCapacityReservationIds, multipleCapacityReservationScopes,
                elbClassicService, clock, null);
    }

    private AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                               int maxCapacityReservationIds, List<String> multipleCapacityReservationScopes,
                               ElbClassicService elbClassicService, Clock clock,
                               AutoScalingEventPublisher eventPublisher) {
        this(groupChanges, elbV2Service, maxCapacityReservationIds, multipleCapacityReservationScopes,
                elbClassicService, clock, eventPublisher, null);
    }

    private AutoScalingService(Event<AutoScalingGroupChanged> groupChanges, ElbV2Service elbV2Service,
                               int maxCapacityReservationIds, List<String> multipleCapacityReservationScopes,
                               ElbClassicService elbClassicService, Clock clock,
                               AutoScalingEventPublisher eventPublisher,
                               AutoScalingLifecycleNotifier lifecycleNotifier) {
        this.eventPublisher = eventPublisher;
        this.lifecycleNotifier = lifecycleNotifier;
        if (maxCapacityReservationIds < 1) {
            throw new IllegalArgumentException("floci.services.autoscaling.max-capacity-reservation-ids must be positive");
        }
        this.clock = clock;
        this.elbClassicService = elbClassicService;
        this.groupChanges = groupChanges;
        this.elbV2Service = elbV2Service;
        this.maxCapacityReservationIds = maxCapacityReservationIds;
        this.multipleCapacityReservationScopes = multipleCapacityReservationScopes.stream().map(String::trim).toList();
    }

    private void requestReconciliation(AutoScalingGroup group) {
        if (groupChanges != null) {
            groupChanges.fire(new AutoScalingGroupChanged(
                    regionResolver.getAccountId(), group.getRegion(), group.getAutoScalingGroupName()));
        }
    }

    private static final Logger LOG = Logger.getLogger(AutoScalingService.class);
    static final Set<String> STANDBY_STATES = Set.of("EnteringStandby", "Standby");
    private static final String LAUNCH_BEFORE_TERMINATE = "launchBeforeTerminate";
    private static final String FULLY_FORMED_LAUNCH_TEMPLATE = "You must use a valid fully-formed launch template. ";
    static final String MISSING_LAUNCH_TEMPLATE_IMAGE_ID_MESSAGE =
            FULLY_FORMED_LAUNCH_TEMPLATE + "The request must contain the parameter ImageId";
    static final String INVALID_LAUNCH_TEMPLATE_MESSAGE =
            "The specified launch template does not exist.";
    static final String INVALID_LAUNCH_CONFIGURATION_PARAMETERS_MESSAGE =
            "Valid requests must contain either the InstanceID parameter "
                    + "or both the ImageId and InstanceType parameters.";
    static final List<String> METRIC_AGGREGATION_TYPES = List.of("Minimum", "Maximum", "Average");
    static final Set<String> PLACEMENT_TENANCIES = Set.of("default", "dedicated");
    static final String INVALID_PLACEMENT_TENANCY_MESSAGE =
            "The specified value for PlacementTenancy is not valid. Valid values are: default, dedicated.";
    static final String CLASSIC_LINK_SECURITY_GROUPS_REQUIRED_MESSAGE =
            "ClassicLinkVPCSecurityGroups must be specified when ClassicLinkVPCId is specified.";
    static final Set<String> DESIRED_CAPACITY_TYPES = Set.of("units", "vcpu", "memory-mib");
    static final int MIN_MAX_INSTANCE_LIFETIME_SECONDS = 86400;
    static final String INVALID_DESIRED_CAPACITY_TYPE_MESSAGE =
            "The specified value for DesiredCapacityType is not valid. Valid values are: units, vcpu, memory-mib.";
    static final String INVALID_MAX_INSTANCE_LIFETIME_MESSAGE =
            "MaxInstanceLifetime must be equal to 0 or a value greater than or equal to 86400 seconds.";
    static final String INVALID_DEFAULT_INSTANCE_WARMUP_MESSAGE =
            "DefaultInstanceWarmup must be greater than or equal to 0, or -1 to remove a previously set value.";
    static final String INSTANCE_REQUIREMENTS_AND_INSTANCE_TYPE_MESSAGE =
            "A launch template override must not specify both InstanceType and InstanceRequirements.";
    static final String DEFAULT_DESIRED_CAPACITY_TYPE = "units";
    static final String INSTANCE_REQUIREMENTS_MISSING_RANGES_MESSAGE =
            "You must specify VCpuCount and MemoryMiB when you specify InstanceRequirements "
                    + "on a launch template override.";
    static final String DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE =
            "Amazon EC2 Auto Scaling supports DesiredCapacityType for attribute-based instance type "
                    + "selection only. Specify InstanceRequirements on a MixedInstancesPolicy launch "
                    + "template override, or use the default DesiredCapacityType of units.";
    static final String INSTANCE_MAINTENANCE_POLICY_BOTH_REQUIRED_MESSAGE =
            "Both MinHealthyPercentage and MaxHealthyPercentage must be specified in InstanceMaintenancePolicy.";
    static final String INVALID_MIN_HEALTHY_PERCENTAGE_MESSAGE =
            "MinHealthyPercentage must be between 0 and 100, or -1 to clear a previously set value.";
    static final String INVALID_MAX_HEALTHY_PERCENTAGE_MESSAGE =
            "MaxHealthyPercentage must be between 100 and 200, or -1 to clear a previously set value.";
    static final String INSTANCE_MAINTENANCE_POLICY_PARTIAL_CLEAR_MESSAGE =
            "To clear an InstanceMaintenancePolicy, specify -1 for both MinHealthyPercentage and MaxHealthyPercentage.";
    static final String INSTANCE_MAINTENANCE_POLICY_RANGE_MESSAGE =
            "The difference between MaxHealthyPercentage and MinHealthyPercentage cannot be greater than 100.";
    static final Set<String> CAPACITY_DISTRIBUTION_STRATEGIES =
            Set.of("balanced-only", "balanced-best-effort", "reservations-then-balanced");
    static final String INVALID_CAPACITY_DISTRIBUTION_STRATEGY_MESSAGE =
            "The specified value for CapacityDistributionStrategy is not valid. Valid values are: "
                    + "balanced-only, balanced-best-effort, reservations-then-balanced.";
    static final Set<String> DELETION_PROTECTION_VALUES =
            Set.of("none", "prevent-force-deletion", "prevent-all-deletion");
    static final String INVALID_DELETION_PROTECTION_MESSAGE =
            "The specified value for DeletionProtection is not valid. Valid values are: "
                    + "none, prevent-force-deletion, prevent-all-deletion.";
    static final Set<String> IMPAIRED_ZONE_HEALTH_CHECK_BEHAVIORS = Set.of("ReplaceUnhealthy", "IgnoreUnhealthy");
    static final String INVALID_IMPAIRED_ZONE_HEALTH_CHECK_BEHAVIOR_MESSAGE =
            "The specified value for ImpairedZoneHealthCheckBehavior is not valid. Valid values are: "
                    + "ReplaceUnhealthy, IgnoreUnhealthy.";
    static final Set<String> TERMINATE_HOOK_ABANDON_VALUES = Set.of("retain", "terminate");
    static final String INVALID_TERMINATE_HOOK_ABANDON_MESSAGE =
            "The specified value for TerminateHookAbandon is not valid. Valid values are: retain, terminate.";
    static final Set<String> CAPACITY_RESERVATION_PREFERENCES =
            Set.of("capacity-reservations-only", "capacity-reservations-first", "none", "default");
    static final String INVALID_CAPACITY_RESERVATION_PREFERENCE_MESSAGE =
            "The specified value for CapacityReservationPreference is not valid. Valid values are: "
                    + "capacity-reservations-only, capacity-reservations-first, none, default.";
    static final String CAPACITY_RESERVATION_TARGET_WITH_NONE_MESSAGE =
            "You cannot specify a CapacityReservationTarget when CapacityReservationPreference is none.";
    // AWS returns "Resoure" verbatim; retain it for callers that classify service errors by message.
    static final String MULTIPLE_CAPACITY_RESERVATION_TARGETS_MESSAGE =
            "Specifying more than one target CapacityReservationIds or CapacityReservationResoureGroupArns "
                    + "is not supported.";
    static final String MIXED_CAPACITY_RESERVATION_TARGETS_MESSAGE =
            "You can't specify CapacityReservationIds and CapacityReservationResourceGroupArns in the same request. "
                    + "Remove either CapacityReservationIds or CapacityReservationResourceGroupArns.";
    static final int MAX_SERVICE_LINKED_ROLE_ARN_LENGTH = 1600;
    static final int MAX_RESOURCE_NAME_LENGTH = 1600;
    private static final Pattern CAPACITY_RESERVATION_ID_PATTERN = Pattern.compile("^[A-Za-z0-9\\-_/]+$");
    static final int MAX_WEIGHTED_CAPACITY_LENGTH = 32;
    static final String INVALID_SERVICE_LINKED_ROLE_ARN_MESSAGE =
            "ServiceLinkedRoleARN must be between 1 and 1600 characters long.";
    static final int MIN_WEIGHTED_CAPACITY = 1;
    static final int MAX_WEIGHTED_CAPACITY = 999;
    static final String INVALID_WEIGHTED_CAPACITY_MESSAGE =
            "WeightedCapacity must be an integer in the range of 1-999.";
    static final String PARTIAL_WEIGHTED_CAPACITY_MESSAGE =
            "If you specify a value for WeightedCapacity for one instance type, you must specify a value "
                    + "for WeightedCapacity for all of them.";
    public static final List<String> GROUP_METRICS = List.of(
            "GroupMinSize", "GroupMaxSize", "GroupDesiredCapacity", "GroupInServiceInstances",
            "GroupPendingInstances", "GroupStandbyInstances", "GroupTerminatingInstances",
            "GroupTotalInstances", "GroupInServiceCapacity", "GroupPendingCapacity",
            "GroupStandbyCapacity", "GroupTerminatingCapacity", "GroupTotalCapacity",
            "WarmPoolDesiredCapacity", "WarmPoolWarmedCapacity", "WarmPoolPendingCapacity",
            "WarmPoolTerminatingCapacity", "WarmPoolTotalCapacity",
            "GroupAndWarmPoolDesiredCapacity", "GroupAndWarmPoolTotalCapacity");
    public static final String METRICS_GRANULARITY = "1Minute";
    static final String MISSING_GRANULARITY_MESSAGE =
            SmithyValidationErrors.message(List.of(SmithyValidationErrors.notNull("granularity")));
    public static final String INVALID_GRANULARITY_MESSAGE =
            "Granularity must be 1Minute. 1Minute is the only valid value.";
    static final String ACTIVE_INSTANCE_REFRESH_DESIRED_CONFIGURATION_MESSAGE =
            "An active instance refresh with a desired configuration exists. All configuration options derived from the desired configuration are not available for update while the instance refresh is active.";

    @Inject
    RegionResolver regionResolver;

    @Inject
    StorageFactory storageFactory;

    @Inject
    Ec2Service ec2Service;

    @Inject
    AutoScalingGroupDeletions deletions = new AutoScalingGroupDeletions();

    /** Null in a service made by hand, whose groups tell nobody of their terminations. */
    @Inject
    AutoScalingNotifications notifications;

    private final ElbClassicService elbClassicService;
    private final AutoScalingEventPublisher eventPublisher;
    private final AutoScalingLifecycleNotifier lifecycleNotifier;

    public AutoScalingService(ElbV2Service elbV2Service, ElbClassicService elbClassicService) {
        this(null, elbV2Service, 1, List.of(), elbClassicService);
    }

    /** With the clock every timestamp and lifecycle action deadline is read from. */
    AutoScalingService(ElbV2Service elbV2Service, ElbClassicService elbClassicService, Clock clock) {
        this(null, elbV2Service, 1, List.of(), elbClassicService, clock);
    }

    // region :: name → resource
    private Map<String, LaunchConfiguration> launchConfigs = new ConcurrentHashMap<>();
    Map<String, AutoScalingGroup> groups = new ConcurrentHashMap<>();
    private final Map<String, Object> groupLocks = new ConcurrentHashMap<>();
    /** Held to store a group as being deleted and to remove it, for that alone. Taken after a group's lock. */
    private final Object deletionMark = new Object();
    private AccountAwareStorageBackend<AutoScalingGroup> groupsStore;
    private Map<String, LifecycleHook> hooks = new ConcurrentHashMap<>();
    Map<String, ScalingPolicy> policies = new ConcurrentHashMap<>();
    private Map<String, ScalingActivity> activities = new ConcurrentHashMap<>();
    private Map<String, InstanceRefresh> instanceRefreshes = new ConcurrentHashMap<>();
    Map<String, ScheduledAction> scheduledActions = new ConcurrentHashMap<>();
    private Map<String, WarmPoolConfiguration> warmPools = new ConcurrentHashMap<>();
    private Map<String, String> accountSettings = new ConcurrentHashMap<>();
    /**
     * Held over each write of a scaling policy or a scheduled action, from reading it to writing it back, and over
     * each delete, so an update cannot write a deleted one, and its ARN, back over the one created in its place.
     */
    private final Object groupItemsLock = new Object();

    @PostConstruct
    void initializeStorage()
    {
        if (storageFactory == null) {
            return;
        }
        this.launchConfigs = storageBacked("autoscaling-launch-configurations.json", new TypeReference<Map<String, LaunchConfiguration>>() {});
        this.groupsStore = storageFactory.create("autoscaling", "autoscaling-groups.json",
                new TypeReference<Map<String, AutoScalingGroup>>() {});
        this.groups = new StorageBackedMap<>(groupsStore);
        this.hooks = storageBacked("autoscaling-lifecycle-hooks.json", new TypeReference<Map<String, LifecycleHook>>() {});
        this.policies = storageBacked("autoscaling-policies.json", new TypeReference<Map<String, ScalingPolicy>>() {});
        this.activities = storageBacked("autoscaling-activities.json", new TypeReference<Map<String, ScalingActivity>>() {});
        this.instanceRefreshes = storageBacked("autoscaling-instance-refreshes.json", new TypeReference<Map<String, InstanceRefresh>>() {});
        this.scheduledActions = storageBacked("autoscaling-scheduled-actions.json", new TypeReference<Map<String, ScheduledAction>>() {});
        this.accountSettings = storageBacked("autoscaling-account-settings.json",
                new TypeReference<Map<String, String>>() {});
        this.warmPools = storageBacked("autoscaling-warm-pools.json", new TypeReference<Map<String, WarmPoolConfiguration>>() {});
        moveNotificationTypes(storageFactory.create("autoscaling", "autoscaling-notification-configurations.json",
                new TypeReference<Map<String, JsonNode>>() {}));
    }

    /**
     * Gives each group the topics {@code stored} has for it: Floci once kept them there, an entry for each type under
     * {@code region::group::topic::type}. The entries go once the groups are written, those without a group as well.
     */
    private void moveNotificationTypes(AccountAwareStorageBackend<JsonNode> stored) {
        List<AccountEntry<JsonNode>> entries = stored.scanAllAccountEntries(key -> true);
        for (AccountEntry<JsonNode> entry : entries) {
            String region = entry.key().substring(0, entry.key().indexOf("::"));
            String key = asgKey(region, entry.value().path("autoScalingGroupName").asString());
            groupsStore.getForAccount(entry.accountId(), key).ifPresent(group -> {
                Map<String, List<String>> topics = new LinkedHashMap<>(group.getNotificationTypesByTopic());
                topics.merge(entry.value().path("topicArn").asString(),
                        List.of(entry.value().path("notificationType").asString()),
                        (types, type) -> Stream.concat(types.stream(), type.stream()).distinct().toList());
                group.setNotificationTypesByTopic(topics);
                groupsStore.putForAccount(entry.accountId(), key, group);
            });
        }
        if (!entries.isEmpty()) {
            groupsStore.flushOrThrow();
            entries.forEach(entry -> stored.deleteForAccount(entry.accountId(), entry.key()));
        }
    }

    private <V> Map<String, V> storageBacked(String fileName, TypeReference<Map<String, V>> typeReference)
    {
        return new StorageBackedMap<>(storageFactory.create("autoscaling", fileName, typeReference));
    }

    // ── Launch Configurations ──────────────────────────────────────────────────

    public LaunchConfiguration createLaunchConfiguration(String region, String name, String instanceId,
                                                          String imageId, String instanceType, String keyName,
                                                          List<String> securityGroups, String userData,
                                                          String iamInstanceProfile,
                                                          Boolean associatePublicIpAddress) {
        return createLaunchConfiguration(region, name, instanceId, imageId, instanceType, keyName,
                securityGroups, userData, iamInstanceProfile, associatePublicIpAddress, null, List.of());
    }

    public LaunchConfiguration createLaunchConfiguration(String region, String name, String instanceId,
                                                          String imageId, String instanceType, String keyName,
                                                          List<String> securityGroups, String userData,
                                                          String iamInstanceProfile,
                                                          Boolean associatePublicIpAddress,
                                                          Boolean instanceMonitoringEnabled,
                                                          List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings) {
        return createLaunchConfiguration(region, name, instanceId, imageId, instanceType, keyName,
                securityGroups, userData, iamInstanceProfile, associatePublicIpAddress,
                instanceMonitoringEnabled, blockDeviceMappings, null);
    }

    public LaunchConfiguration createLaunchConfiguration(String region, String name, String instanceId,
                                                          String imageId, String instanceType, String keyName,
                                                          List<String> securityGroups, String userData,
                                                          String iamInstanceProfile, Boolean associatePublicIpAddress,
                                                          Boolean instanceMonitoringEnabled,
                                                          List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings,
                                                          LaunchTemplateData.MetadataOptions metadataOptions) {
        return createLaunchConfiguration(region, name, instanceId, imageId, instanceType, keyName,
                securityGroups, userData, iamInstanceProfile, associatePublicIpAddress,
                instanceMonitoringEnabled, blockDeviceMappings, metadataOptions,
                LaunchConfigurationOptions.none());
    }

    public LaunchConfiguration createLaunchConfiguration(String region, String name, String instanceId,
                                                          String imageId, String instanceType, String keyName,
                                                          List<String> securityGroups, String userData,
                                                          String iamInstanceProfile, Boolean associatePublicIpAddress,
                                                          Boolean instanceMonitoringEnabled,
                                                          List<LaunchConfigurationBlockDeviceMapping> blockDeviceMappings,
                                                          LaunchTemplateData.MetadataOptions metadataOptions,
                                                          LaunchConfigurationOptions options) {
        validateMetadataOptions(metadataOptions);
        LaunchConfigurationOptions stored = options != null ? options : LaunchConfigurationOptions.none();
        validateLaunchConfigurationOptions(stored);
        String key = lcKey(region, name);
        if (launchConfigs.containsKey(key)) {
            throw new AwsException("AlreadyExists",
                    "Launch configuration '" + name + "' already exists.", 400);
        }
        if (isBlank(instanceId) && (isBlank(imageId) || isBlank(instanceType))) {
            throw new AwsException("ValidationError", INVALID_LAUNCH_CONFIGURATION_PARAMETERS_MESSAGE, 400);
        }
        if (notBlank(instanceId) && ec2Service != null) {
            Optional<Instance> sourceInstance = sourceInstance(region, instanceId);
            if (sourceInstance.isPresent()) {
                Instance source = sourceInstance.get();
                if (isBlank(imageId)) {
                    imageId = source.getImageId();
                }
                if (isBlank(instanceType)) {
                    instanceType = source.getInstanceType();
                }
                if (isBlank(keyName)) {
                    keyName = source.getKeyName();
                }
                if ((securityGroups == null || securityGroups.isEmpty())
                        && source.getSecurityGroups() != null) {
                    securityGroups = source.getSecurityGroups().stream()
                            .map(group -> group.getGroupId() != null ? group.getGroupId() : group.getGroupName())
                            .filter(Objects::nonNull)
                            .collect(Collectors.toList());
                }
                if (isBlank(userData)) {
                    userData = source.getEncodedUserData();
                    if (userData == null && source.getUserData() != null) {
                        userData = Base64.getEncoder().encodeToString(
                                source.getUserData().getBytes(StandardCharsets.UTF_8));
                    }
                }
                if (isBlank(iamInstanceProfile)) {
                    iamInstanceProfile = source.getIamInstanceProfileArn();
                }
                if (associatePublicIpAddress == null) {
                    associatePublicIpAddress = source.isAssociatePublicIp();
                }
            }
        }
        resolveLaunchConfigurationProfile(iamInstanceProfile);
        Ec2UserDataDecoder.decode(userData);
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName(name);
        lc.setLaunchConfigurationArn(
                AwsArnUtils.Arn.of("autoscaling", region, regionResolver.getAccountId(),
                        AutoScalingResourceType.LAUNCH_CONFIGURATION.resource(
                                UUID.randomUUID() + AutoScalingArnSegment.LAUNCH_CONFIGURATION_NAME.resource(name))).toString());
        lc.setImageId(imageId);
        lc.setInstanceType(instanceType);
        lc.setKeyName(keyName);
        lc.setSecurityGroups(securityGroups != null ? new ArrayList<>(securityGroups) : new ArrayList<>());
        lc.setUserData(userData);
        lc.setUserDataBase64Encoded(Boolean.TRUE);
        lc.setIamInstanceProfile(iamInstanceProfile);
        lc.setMetadataOptions(metadataOptions);
        lc.setAssociatePublicIpAddress(associatePublicIpAddress);
        // AWS documents InstanceMonitoring as enabled by default and always returns the
        // structure from Describe, unlike AssociatePublicIpAddress whose absence is meaningful.
        lc.setInstanceMonitoringEnabled(instanceMonitoringEnabled != null ? instanceMonitoringEnabled : Boolean.TRUE);
        lc.setBlockDeviceMappings(blockDeviceMappings != null ? new ArrayList<>(blockDeviceMappings) : new ArrayList<>());
        lc.setClassicLinkVpcId(stored.classicLinkVpcId());
        lc.setClassicLinkVpcSecurityGroups(stored.classicLinkVpcSecurityGroups() != null
                ? new ArrayList<>(stored.classicLinkVpcSecurityGroups()) : new ArrayList<>());
        lc.setEbsOptimized(stored.ebsOptimized());
        lc.setKernelId(stored.kernelId());
        lc.setRamDiskId(stored.ramDiskId());
        lc.setPlacementTenancy(stored.placementTenancy());
        lc.setSpotPrice(stored.spotPrice());
        lc.setCreatedTime(clock.instant());
        lc.setRegion(region);
        launchConfigs.put(key, lc);
        return lc;
    }

    /**
     * Refuses launch configuration settings outside the Auto Scaling model before anything is stored:
     * a string member of 1 to 255 characters (64 for the tenancy), a tenancy of {@code default} or
     * {@code dedicated}, and ClassicLink security groups whenever a ClassicLink VPC is named.
     */
    private static void validateLaunchConfigurationOptions(LaunchConfigurationOptions options) {
        List<String> violations = new ArrayList<>();
        addLengthViolation(violations, "classicLinkVPCId", options.classicLinkVpcId(), 255);
        addLengthViolation(violations, "kernelId", options.kernelId(), 255);
        addLengthViolation(violations, "ramdiskId", options.ramDiskId(), 255);
        addLengthViolation(violations, "spotPrice", options.spotPrice(), 255);
        addLengthViolation(violations, "placementTenancy", options.placementTenancy(), 64);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
        if (options.placementTenancy() != null && !PLACEMENT_TENANCIES.contains(options.placementTenancy())) {
            throw new AwsException("ValidationError", INVALID_PLACEMENT_TENANCY_MESSAGE, 400);
        }
        boolean hasGroups = options.classicLinkVpcSecurityGroups() != null
                && !options.classicLinkVpcSecurityGroups().isEmpty();
        if (notBlank(options.classicLinkVpcId()) && !hasGroups) {
            throw new AwsException("ValidationError", CLASSIC_LINK_SECURITY_GROUPS_REQUIRED_MESSAGE, 400);
        }
    }

    private static void addLengthViolation(List<String> violations, String member, String value, int max) {
        if (value == null) {
            return;
        }
        String violation = SmithyValidationErrors.lengthOutOfRange(member, value, 1, max);
        if (violation != null) {
            violations.add(violation);
        }
    }

    /**
     * Refuses metadata options outside the Auto Scaling model, every violation in one
     * {@code ValidationError} with AWS's texts.
     */
    private static void validateMetadataOptions(LaunchTemplateData.MetadataOptions options) {
        if (options == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        requireMetadataEnum(violations, "httpTokens", options.getHttpTokens(), "optional", "required");
        Integer hopLimit = options.getHttpPutResponseHopLimit();
        if (hopLimit != null && (hopLimit < 1 || hopLimit > 64)) {
            violations.add("Value '" + hopLimit + "' at 'metadataOptions.httpPutResponseHopLimit' failed to satisfy"
                    + " constraint: Member must have value "
                    + (hopLimit < 1 ? "greater than or equal to 1" : "less than or equal to 64"));
        }
        requireMetadataEnum(violations, "httpEndpoint", options.getHttpEndpoint(), "disabled", "enabled");
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    private static void requireMetadataEnum(List<String> violations, String member, String value,
                                            String... allowed) {
        if (value != null && !List.of(allowed).contains(value)) {
            violations.add("Value '" + value + "' at 'metadataOptions." + member + "' failed to satisfy constraint:"
                    + " Member must satisfy enum value set: [" + String.join(", ", allowed) + "]");
        }
    }

    /** The EC2 instance a launch configuration is made from, which it derives what the request leaves out from. */
    private Optional<Instance> sourceInstance(String region, String instanceId) {
        return ec2Service.describeInstances(region, List.of(instanceId), Map.of()).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .findFirst();
    }

    /**
     * The instance a group is created from, refused before anything is stored unless it is running, belongs to no
     * group and was launched from an image that still exists.
     */
    private Instance requireEligibleSourceInstance(String region, String instanceId) {
        Instance source = sourceInstance(region, instanceId).orElseThrow(() -> new AwsException(
                "InvalidInstanceID.NotFound", "The instance ID '" + instanceId + "' does not exist", 400));
        if (source.getState() == null || !"running".equals(source.getState().getName())) {
            throw new AwsException("ValidationError",
                    "The instance '" + instanceId + "' is not in the running state.", 400);
        }
        Optional<AutoScalingGroup> owner = groupHoldingInstance(region, instanceId);
        if (owner.isPresent()) {
            throw new AwsException("ValidationError", "The instance '" + instanceId
                    + "' is already a member of Auto Scaling group '" + owner.get().getAutoScalingGroupName() + "'.",
                    400);
        }
        String imageId = source.getImageId();
        if (imageId == null || ec2Service.describeImages(region, List.of(imageId), null).isEmpty()) {
            throw new AwsException("ValidationError", "The image '" + imageId + "' that instance '" + instanceId
                    + "' was launched from does not exist.", 400);
        }
        return source;
    }

    private static boolean isEmptyList(List<String> values) {
        return values == null || values.isEmpty();
    }

    private static List<String> zoneOf(Instance source) {
        return source.getPlacement() == null || source.getPlacement().getAvailabilityZone() == null
                ? List.of() : List.of(source.getPlacement().getAvailabilityZone());
    }

    private static List<String> subnetOf(Instance source) {
        return source.getSubnetId() == null ? List.of() : List.of(source.getSubnetId());
    }

    /** The instance profile a launch configuration made from the instance takes, for the {@code iam:PassRole} check. */
    @Override
    public Optional<String> launchConfigurationInstanceProfile(String instanceId, String region) {
        if (ec2Service == null || isBlank(instanceId)) {
            return Optional.empty();
        }
        try {
            return sourceInstance(region, instanceId).map(Instance::getIamInstanceProfileArn)
                    .filter(profile -> !isBlank(profile));
        } catch (AwsException e) {
            // An instance that does not exist is the operation's to refuse, and passes no role.
            LOG.debugv("Instance {0} passes no role: {1}", instanceId, e.getMessage());
            return Optional.empty();
        }
    }

    String resolveLaunchConfigurationProfile(String profile) {
        if (isBlank(profile)) {
            return null;
        }
        boolean arn = AwsArnUtils.isArn(profile);
        String name = arn ? profile.substring(profile.lastIndexOf('/') + 1) : profile;
        try {
            String resolved = ec2Service.resolveIamInstanceProfileName(name);
            if (arn && !profile.equals(resolved)) {
                throw new AwsException("ValidationError", "Invalid IamInstanceProfile: " + profile, 400);
            }
            return resolved;
        } catch (AwsException error) {
            if (!"InvalidParameterValue".equals(error.getErrorCode())) {
                throw error;
            }
            throw new AwsException("ValidationError", "Invalid IamInstanceProfile: " + profile, 400);
        }
    }

    public List<LaunchConfiguration> describeLaunchConfigurations(String region, List<String> names) {
        if (names != null && !names.isEmpty()) {
            return names.stream()
                    .map(n -> launchConfigs.get(lcKey(region, n)))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        }
        return launchConfigs.values().stream()
                .filter(lc -> region.equals(lc.getRegion()))
                .collect(Collectors.toList());
    }

    public void deleteLaunchConfiguration(String region, String name) {
        synchronized (lockFor(region)) {
            String key = lcKey(region, name);
            if (!launchConfigs.containsKey(key)) {
                throw new AwsException("ValidationError",
                        "Launch configuration '" + name + "' not found.", 400);
            }
            // Refreshes first: one that is stopped gives its group the configuration back before it ends.
            boolean inUse = instanceRefreshes.values().stream().anyMatch(refresh -> region.equals(refresh.getRegion())
                    && isActiveRefreshStatus(refresh.getStatus()) && refresh.getPreviousLaunch() != null
                    && name.equals(refresh.getPreviousLaunch().launchConfigurationName()))
                    || groups.values().stream().anyMatch(group -> region.equals(group.getRegion())
                    && name.equals(group.getLaunchConfigurationName()));
            if (inUse) {
                throw new AwsException("ResourceInUse",
                        "Launch configuration '" + name + "' is in use by an Auto Scaling group.", 400);
            }
            launchConfigs.remove(key);
        }
    }

    // ── Auto Scaling Groups ────────────────────────────────────────────────────

    public AutoScalingGroup createAutoScalingGroup(String region, String name,
                                                    String launchConfigName,
                                                    String launchTemplateId, String launchTemplateName,
                                                    String launchTemplateVersion,
                                                    MixedInstancesPolicy mixedInstancesPolicy,
                                                    int minSize, int maxSize, int desiredCapacity,
                                                    int defaultCooldown, List<String> availabilityZones,
                                                    List<String> subnetIds,
                                                    List<String> targetGroupArns, List<String> lbNames,
                                                    String healthCheckType, int healthCheckGracePeriod,
                                                    List<String> terminationPolicies,
                                                    Map<String, String> tags,
                                                    Map<String, Boolean> tagPropagateAtLaunch,
                                                    AsgOptionalFields optionalFields) {
        return createAutoScalingGroup(region, name, launchConfigName, null, launchTemplateId, launchTemplateName,
                launchTemplateVersion, mixedInstancesPolicy, minSize, maxSize, desiredCapacity, defaultCooldown,
                availabilityZones, subnetIds, targetGroupArns, lbNames, healthCheckType, healthCheckGracePeriod,
                terminationPolicies, tags, tagPropagateAtLaunch, optionalFields);
    }

    public AutoScalingGroup createAutoScalingGroup(String region, String name,
                                                    String launchConfigName, String instanceId,
                                                    String launchTemplateId, String launchTemplateName,
                                                    String launchTemplateVersion,
                                                    MixedInstancesPolicy mixedInstancesPolicy,
                                                    int minSize, int maxSize, int desiredCapacity,
                                                    int defaultCooldown, List<String> availabilityZones,
                                                    List<String> subnetIds,
                                                    List<String> targetGroupArns, List<String> lbNames,
                                                    String healthCheckType, int healthCheckGracePeriod,
                                                    List<String> terminationPolicies,
                                                    Map<String, String> tags,
                                                    Map<String, Boolean> tagPropagateAtLaunch,
                                                    AsgOptionalFields optionalFields) {
        synchronized (lockFor(region)) {
            String key = asgKey(region, name);
            synchronized (lockFor(key)) {
                AutoScalingGroup holder = groups.get(key);
                if (holder != null && isDeletionAccepted(holder)) {
                    // AWS's own text, with its two spaces.
                    throw new AwsException("AlreadyExists", "AutoScalingGroup by this name already exists - A group"
                            + " with the name " + name + " already exists and is pending delete.  Please wait until"
                            + " Autoscaling completes the deletion process before creating another group with the same"
                            + " name.", 400);
                }
                if (holder != null) {
                    throw new AwsException("AlreadyExists",
                            "Auto Scaling group '" + name + "' already exists.", 400);
                }
                validateLaunchSource(launchConfigName, instanceId, launchTemplateId, launchTemplateName,
                        launchTemplateVersion, mixedInstancesPolicy);
                if (launchConfigName == null && instanceId == null && launchTemplateId == null
                        && launchTemplateName == null && mixedInstancesPolicy == null) {
                    throw new AwsException("ValidationError",
                            "Valid requests must contain either LaunchTemplate, LaunchConfigurationName, "
                                    + "InstanceId or MixedInstancesPolicy parameter.", 400);
                }
                requireSizes(minSize, maxSize, desiredCapacity);
                validateEffectiveLaunchImage(region, launchConfigName, launchTemplateId, launchTemplateName,
                        launchTemplateVersion, mixedInstancesPolicy, isEmptyList(subnetIds) ? List.of() : subnetIds);
                validateOptionalFields(optionalFields, region);
                validateDesiredCapacityType(
                        optionalFields != null ? optionalFields.desiredCapacityType() : null,
                        mixedInstancesPolicy);
                Instance source = instanceId != null && ec2Service != null
                        ? requireEligibleSourceInstance(region, instanceId) : null;
                List<String> namedZones = withZoneIds(region, availabilityZones,
                        optionalFields != null ? optionalFields.availabilityZoneIds() : null);
                boolean namesPlacement = !isEmptyList(namedZones) || !isEmptyList(subnetIds);
                List<String> groupZones = source != null && !namesPlacement ? zoneOf(source) : namedZones;
                List<String> groupSubnets = source != null && !namesPlacement ? subnetOf(source) : subnetIds;
                List<String> zones = resolveAvailabilityZones(region, groupZones, groupSubnets);

                if (instanceId != null) {
                    createLaunchConfiguration(region, name, instanceId, null, null, null, null, null, null, null);
                }
                AutoScalingGroup asg = newGroup(region, name, minSize, maxSize, desiredCapacity,
                        zones, groupSubnets, terminationPolicies, tags, tagPropagateAtLaunch);
                asg.setLaunchConfigurationName(instanceId != null ? name : launchConfigName);
                asg.setLaunchTemplateId(launchTemplateId);
                asg.setLaunchTemplateName(launchTemplateName);
                asg.setLaunchTemplateVersion(launchTemplateVersion);
                asg.setMixedInstancesPolicy(mixedInstancesPolicy);
                asg.setDefaultCooldown(defaultCooldown);
                asg.setTargetGroupARNs(targetGroupArns != null ? new ArrayList<>(targetGroupArns) : new ArrayList<>());
                asg.setLoadBalancerNames(lbNames != null ? new ArrayList<>(lbNames) : new ArrayList<>());
                asg.setHealthCheckType(healthCheckType != null ? healthCheckType : "EC2");
                asg.setHealthCheckGracePeriod(healthCheckGracePeriod);
                if (optionalFields != null) {
                    optionalFields.applyToNewGroup(asg);
                }
                groups.put(key, asg);
                requestReconciliation(asg);
                return asg;
            }
        }
    }

    /**
     * A new group {@code name} in {@code region} with what every group is created with: its sizes, zones, subnets,
     * termination policies, {@code Default} when none are given, and tags. The launch source is the caller's.
     */
    private AutoScalingGroup newGroup(String region, String name, int minSize, int maxSize, int desiredCapacity,
                                      List<String> availabilityZones, List<String> subnetIds,
                                      List<String> terminationPolicies, Map<String, String> tags,
                                      Map<String, Boolean> tagPropagateAtLaunch) {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setAutoScalingGroupName(name);
        asg.setMetricsIncarnation(UUID.randomUUID().toString());
        asg.setAutoScalingGroupArn(AwsArnUtils.Arn.of("autoscaling", region, regionResolver.getAccountId(),
                AutoScalingResourceType.AUTO_SCALING_GROUP.resource(
                        UUID.randomUUID() + AutoScalingArnSegment.AUTO_SCALING_GROUP_NAME.resource(name))).toString());
        asg.setMinSize(minSize);
        asg.setMaxSize(maxSize);
        asg.setDesiredCapacity(desiredCapacity);
        asg.setAvailabilityZones(new ArrayList<>(availabilityZones));
        asg.setSubnetIds(subnetIds != null ? new ArrayList<>(subnetIds) : new ArrayList<>());
        asg.setTerminationPolicies(terminationPolicies != null ? new ArrayList<>(terminationPolicies) : List.of("Default"));
        asg.setCreatedTime(clock.instant());
        asg.setRegion(region);
        if (tags != null) {
            asg.getTags().putAll(tags);
        }
        if (tagPropagateAtLaunch != null) {
            asg.getTagPropagateAtLaunch().putAll(tagPropagateAtLaunch);
        }
        return asg;
    }

    /**
     * {@code availabilityZones} and the zones {@code zoneIds} name, which only this region's modelled zones do. A
     * request that names no zone ids keeps its zones as they are.
     */
    private static List<String> withZoneIds(String region, List<String> availabilityZones, List<String> zoneIds) {
        if (isEmptyList(zoneIds)) {
            return availabilityZones;
        }
        List<String> zones = new ArrayList<>(availabilityZones != null ? availabilityZones : List.of());
        for (String zoneId : zoneIds) {
            int index = AvailabilityZoneIds.indexOf(region, zoneId);
            if (index < 1 || index > Ec2Service.MODELLED_ZONE_COUNT) {
                throw new AwsException("ValidationError", "Invalid availability zone ID: '" + zoneId + "'.", 400);
            }
            String zone = AvailabilityZones.name(region, index);
            if (!zones.contains(zone)) {
                zones.add(zone);
            }
        }
        return zones;
    }

    public void updateAutoScalingGroup(String region, String name,
                                        String launchConfigName,
                                        String launchTemplateId, String launchTemplateName,
                                        String launchTemplateVersion,
                                        MixedInstancesPolicy mixedInstancesPolicy,
                                        Integer minSize, Integer maxSize, Integer desiredCapacity,
                                        Integer defaultCooldown, List<String> availabilityZones,
                                        List<String> subnetIds,
                                        String healthCheckType, Integer healthCheckGracePeriod,
                                        List<String> terminationPolicies,
                                        AsgOptionalFields optionalFields) {
        synchronized (lockFor(region)) {
            // Under the group's lock, which EnterStandby, ExitStandby and the reconciler hold while they read and
            // change the group's capacity.
            String key = asgKey(region, name);
            synchronized (lockFor(key)) {
                AutoScalingGroup asg = requireGroup(region, name);
                refuseWhileBeingDeleted(asg);
                validateLaunchSource(launchConfigName, null, launchTemplateId, launchTemplateName,
                        launchTemplateVersion, mixedInstancesPolicy);
                requireNewSizes(asg, minSize, maxSize, desiredCapacity);
                validateOptionalFields(optionalFields, region);
                rejectDesiredConfigurationUpdateDuringActiveRefresh(region, name,
                        launchConfigName, launchTemplateId, launchTemplateName, launchTemplateVersion, mixedInstancesPolicy);
                LaunchIdentity effectiveIdentity = effectiveLaunchIdentity(asg, launchConfigName,
                        launchTemplateId, launchTemplateName, launchTemplateVersion, mixedInstancesPolicy);
                validateEffectiveLaunchImage(region,
                        effectiveIdentity.launchConfigurationName(),
                        effectiveIdentity.launchTemplateId(),
                        effectiveIdentity.launchTemplateName(),
                        effectiveIdentity.launchTemplateVersion(),
                        effectiveIdentity.mixedInstancesPolicy(),
                        launchTemplateId != null || launchTemplateName != null || mixedInstancesPolicy != null
                                || subnetIds != null
                                ? Objects.requireNonNullElse(subnetIds, asg.getSubnetIds()) : null);
                validateDesiredCapacityType(
                        effectiveDesiredCapacityType(asg, optionalFields),
                        effectiveIdentity.mixedInstancesPolicy());
                List<String> updatedZones = withZoneIds(region, availabilityZones,
                        optionalFields != null ? optionalFields.availabilityZoneIds() : null);
                if (subnetIds != null && !subnetIds.isEmpty()) {
                    updatedZones = resolveAvailabilityZones(region, updatedZones, subnetIds);
                }
                if (launchConfigName != null) {
                    asg.setLaunchConfigurationName(launchConfigName);
                    asg.setLaunchTemplateId(null);
                    asg.setLaunchTemplateName(null);
                    asg.setLaunchTemplateVersion(null);
                    asg.setMixedInstancesPolicy(null);
                }
                if (launchTemplateId != null || launchTemplateName != null) {
                    asg.setLaunchConfigurationName(null);
                    asg.setLaunchTemplateId(launchTemplateId);
                    asg.setLaunchTemplateName(launchTemplateName);
                    asg.setLaunchTemplateVersion(launchTemplateVersion);
                    asg.setMixedInstancesPolicy(null);
                }
                if (mixedInstancesPolicy != null) {
                    asg.setLaunchConfigurationName(null);
                    asg.setLaunchTemplateId(null);
                    asg.setLaunchTemplateName(null);
                    asg.setLaunchTemplateVersion(null);
                    asg.setMixedInstancesPolicy(mixedInstancesPolicy);
                }
                if (minSize != null) { asg.setMinSize(minSize); }
                if (maxSize != null) { asg.setMaxSize(maxSize); }
                if (desiredCapacity != null) {
                    resize(asg, desiredCapacity, null);
                } else if (minSize != null || maxSize != null) {
                    moveToLimits(asg);
                }
                if (defaultCooldown != null) { asg.setDefaultCooldown(defaultCooldown); }
                if (updatedZones != null) { asg.setAvailabilityZones(new ArrayList<>(updatedZones)); }
                if (subnetIds != null) { asg.setSubnetIds(new ArrayList<>(subnetIds)); }
                if (healthCheckType != null) { asg.setHealthCheckType(healthCheckType); }
                if (healthCheckGracePeriod != null) { asg.setHealthCheckGracePeriod(healthCheckGracePeriod); }
                if (terminationPolicies != null) { asg.setTerminationPolicies(new ArrayList<>(terminationPolicies)); }
                if (optionalFields != null) {
                    optionalFields.applyToExistingGroup(asg);
                }
                groups.put(key, asg);
                requestReconciliation(asg);
            }
        }
    }

    /** The sizes the group has after an update that names one of them; an update that names none may leave any. */
    private static void requireNewSizes(AutoScalingGroup asg, Integer minSize, Integer maxSize,
                                        Integer desiredCapacity) {
        if (minSize == null && maxSize == null && desiredCapacity == null) {
            return;
        }
        int min = Objects.requireNonNullElse(minSize, asg.getMinSize());
        int max = Objects.requireNonNullElse(maxSize, asg.getMaxSize());
        // Without a desired capacity, the group's own moves to the limit it doesn't keep.
        requireSizes(min, max, Objects.requireNonNullElse(desiredCapacity, min));
    }

    private static void requireSizes(int minSize, int maxSize, int desiredCapacity) {
        if (!isRange(minSize, maxSize)) {
            throw new AwsException("ValidationError", minSize < 0 ? "Min bound, " + minSize + ", must be non-negative"
                    : "Max bound, " + maxSize + ", must be greater than or equal to min bound, " + minSize, 400);
        }
        if (desiredCapacity < minSize || desiredCapacity > maxSize) {
            throw new AwsException("ValidationError", "Desired capacity:" + desiredCapacity
                    + " must be between the specified min size:" + minSize + " and max size:" + maxSize, 400);
        }
    }

    /** Whether a group may have these sizes. One stored earlier may have others. */
    public static boolean isRange(int minSize, int maxSize) {
        return minSize >= 0 && maxSize >= minSize;
    }

    /** Gives a group back the sizes it had before an update, though no request may set them: see {@link #isRange}. */
    public void restoreSizes(String region, String name, int minSize, int maxSize, Integer desiredCapacity) {
        updateGroup(region, name, asg -> {
            refuseWhileBeingDeleted(asg);
            asg.setMinSize(minSize);
            asg.setMaxSize(maxSize);
            if (desiredCapacity != null) {
                resize(asg, desiredCapacity, null);
            }
        });
    }

    /**
     * A new minimum or maximum size that comes without a desired capacity becomes the desired capacity of a group that
     * does not keep it: https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_UpdateAutoScalingGroup.html
     */
    private static void moveToLimits(AutoScalingGroup asg) {
        resize(asg, Math.clamp(asg.getDesiredCapacity(), asg.getMinSize(), asg.getMaxSize()), null);
    }

    private List<String> resolveAvailabilityZones(String region, List<String> availabilityZones, List<String> subnetIds) {
        if ((availabilityZones == null || availabilityZones.isEmpty()) && subnetIds != null && !subnetIds.isEmpty()) {
            Map<String, String> zones = subnetZones(region, subnetIds);
            for (String subnetId : subnetIds) {
                if (!zones.containsKey(subnetId)) {
                    throw new AwsException("ValidationError", "The subnet ID '" + subnetId + "' does not exist", 400);
                }
            }
            return zones.values().stream().distinct().toList();
        }
        return availabilityZones != null ? availabilityZones : List.of();
    }

    /**
     * The zone of each subnet EC2 has among {@code subnetIds}, by subnet ID, in the order EC2 lists them. An ID EC2
     * does not have is left out.
     */
    private Map<String, String> subnetZones(String region, List<String> subnetIds) {
        Map<String, String> zones = new LinkedHashMap<>();
        if (!subnetIds.isEmpty()) {
            for (Subnet subnet : ec2Service.describeSubnets(region, subnetIds, null)) {
                zones.put(subnet.getSubnetId(), subnet.getAvailabilityZone());
            }
        }
        return zones;
    }

    /**
     * EnableMetricsCollection: {@code Granularity} is required and 1Minute is its only valid value.
     * Naming no metrics enables all of them.
     */
    public void enableMetricsCollection(String region, String name, List<String> metrics, String granularity) {
        if (granularity == null) {
            throw new AwsException("ValidationError", MISSING_GRANULARITY_MESSAGE, 400);
        }
        if (!METRICS_GRANULARITY.equals(granularity)) {
            throw new AwsException("ValidationError", INVALID_GRANULARITY_MESSAGE, 400);
        }
        validateMetricNames(metrics);
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            List<String> requested = metrics == null || metrics.isEmpty() ? GROUP_METRICS : metrics;
            LinkedHashSet<String> enabled = new LinkedHashSet<>(asg.getEnabledMetrics());
            enabled.addAll(requested);
            asg.setEnabledMetrics(new ArrayList<>(enabled));
            groups.put(key, asg);
        }
    }

    /** DisableMetricsCollection: naming no metrics disables all of them. */
    public void disableMetricsCollection(String region, String name, List<String> metrics) {
        validateMetricNames(metrics);
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            if (metrics == null || metrics.isEmpty()) {
                asg.setEnabledMetrics(new ArrayList<>());
            } else {
                List<String> remaining = new ArrayList<>(asg.getEnabledMetrics());
                remaining.removeAll(metrics);
                asg.setEnabledMetrics(remaining);
            }
            groups.put(key, asg);
        }
    }

    public static void validateMetricNames(List<String> metrics) {
        if (metrics == null) {
            return;
        }
        for (String metric : metrics) {
            if (!GROUP_METRICS.contains(metric)) {
                throw new AwsException("ValidationError",
                        "Metric " + metric + " is not a valid Auto Scaling group metric.", 400);
            }
        }
    }

    /**
     * With {@code floci.services.autoscaling.update-awaits-instances}, waits until every instance of the group is in
     * service, or in standby, and there are as many in service as desired. Only a request waits for that: a stack goes
     * on without it, as on AWS.
     */
    void awaitUpdatedInstances(String region, String name) {
        if (!updateAwaitsInstances) {
            return;
        }
        String key = asgKey(region, name);
        long deadline = System.nanoTime() + INSTANCES_WAIT.toNanos();
        try {
            while (!hasDesiredInstances(key) && System.nanoTime() < deadline) {
                Thread.sleep(INSTANCES_POLL);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean hasDesiredInstances(String key) {
        synchronized (lockFor(key)) {
            AutoScalingGroup group = groups.get(key);
            if (group == null || group.getSuspendedProcesses().contains("Launch")
                    || group.getSuspendedProcesses().contains("Terminate")) {
                // Nothing brings it to that number.
                return true;
            }
            List<String> states = group.getInstances().stream().map(AsgInstance::getLifecycleState).toList();
            return states.stream().filter("InService"::equals).count() == group.getDesiredCapacity()
                    && states.stream().allMatch(state -> "InService".equals(state) || "Standby".equals(state));
        }
    }

    /**
     * Answers as soon as the group is stored as being deleted. With ForceDelete its instances are terminated behind
     * the answer, and the group is described until they are.
     */
    public void deleteAutoScalingGroup(String region, String name, boolean forceDelete) {
        AutoScalingGroup asked = requireGroup(region, name, deletedGroupNotFound(name));
        List<String> members = memberIds(asked);
        CompletableFuture<Void> deletion = beginDeletion(region, asked, forceDelete);
        if (deletion == null) {
            throw new AwsException("ValidationError", deletedGroupNotFound(name), 400);
        }
        if (forceDeleteAwaitsInstances && !deletion.isDone()) {
            // The group's lock is free, so this holds up only the answer, which is the same if the time runs out.
            ec2Service.awaitFreedInterfaces(region, members, INSTANCES_WAIT);
        }
    }

    private static String deletedGroupNotFound(String name) {
        return "AutoScalingGroup name not found - AutoScalingGroup '" + name + "' not found";
    }

    /**
     * Deletes the group {@code name} with its instances and waits until it is gone, for a caller that only wants
     * that: there may be none, or it may be being deleted already. A group made under the name after this call stays.
     * Fails with what the deletion fails for, which Floci still repeats, or when it takes too long.
     */
    public void deleteAutoScalingGroupIfPresent(String region, String name) {
        deleteAutoScalingGroupIfPresent(region, name, DELETION_WAIT);
    }

    void deleteAutoScalingGroupIfPresent(String region, String name, Duration timeout) {
        AutoScalingGroup asked = groups.get(asgKey(region, name));
        CompletableFuture<Void> deletion = asked == null ? null : beginDeletion(region, asked, true);
        if (deletion == null) {
            LOG.debugv("Auto Scaling group {0} is already absent", name);
            return;
        }
        try {
            deletion.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException failure) {
            throw failure.getCause() instanceof RuntimeException reason ? reason
                    : new IllegalStateException(failure.getCause());
        } catch (TimeoutException late) {
            throw new AwsException("ResourceInUse", "Auto Scaling group '" + name + "' is still being deleted after "
                    + timeout.toSeconds() + " seconds.", 400);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while Auto Scaling group '" + name + "' was deleted", e);
        }
    }

    /**
     * Stores {@code asked}, the group that had its name when the deletion was called for, as being deleted, and
     * answers with the end of its deletion. Null when it is gone already. Another group made under the name since
     * stays.
     */
    private CompletableFuture<Void> beginDeletion(String region, AutoScalingGroup asked, boolean forceDelete) {
        if (asked.isEksManaged()) {
            // Before the group's own lock, as every change to an EKS group's members or target groups takes it.
            synchronized (lockFor(region)) {
                return beginDeletionInTurn(region, asked, forceDelete);
            }
        }
        return forceDelete && ec2Service != null ? beginForcedDeletion(region, asked)
                : beginDeletionInTurn(region, asked, forceDelete);
    }

    /**
     * Doesn't wait for the group's lock, which a scale-out holds until EC2 has taken all its launches: the caller
     * would give the request up and repeat it, and the repeat could reach the next group of the name. Whoever holds
     * the lock ends what it does, and the deletion then takes what came of it.
     */
    private CompletableFuture<Void> beginForcedDeletion(String region, AutoScalingGroup asg) {
        String key = asgKey(region, asg.getAutoScalingGroupName());
        synchronized (deletionMark) {
            if (groups.get(key) != asg) {
                return null;
            }
            rejectProtectedDeletion(asg, true);
            markAsBeingDeleted(key, asg, true);
        }
        CompletableFuture<Void> deletion = startDeletion(asg);
        if (activeMembers(asg).isEmpty()) {
            // Mostly nothing is left to wait for, and the group is gone with the answer.
            try {
                deletion.get(EMPTY_GROUP_WAIT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException | ExecutionException later) {
                LOG.debugv("Auto Scaling group {0} is not deleted yet: {1}", asg.getAutoScalingGroupName(),
                        later.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return deletion;
    }

    private CompletableFuture<Void> beginDeletionInTurn(String region, AutoScalingGroup asg, boolean forceDelete) {
        String key = asgKey(region, asg.getAutoScalingGroupName());
        synchronized (lockFor(key)) {
            if (groups.get(key) != asg) {
                return null;
            }
            rejectProtectedDeletion(asg, forceDelete);
            List<AsgInstance> active = activeMembers(asg);
            int left = active.size() + (asg.isEksManaged() || ec2Service == null ? 0
                    : launchesOutside(asg, instancesIn(region)).size());
            if (left > 0 && !forceDelete) {
                throw new AwsException("ResourceInUse",
                        "Auto Scaling group '" + asg.getAutoScalingGroupName() + "' has " + left
                                + " instance(s). Set ForceDelete=true to delete anyway.", 400);
            }
            synchronized (deletionMark) {
                markAsBeingDeleted(key, asg, false);
            }
            if (asg.isEksManaged()) {
                // The instance is the cluster's node, which EKS owns and the cluster's other node groups share: it
                // is not terminated, and stays in the load balancers another of their groups has attached.
                deregisterFromUnsharedTargetGroups(asg, memberIds(asg), attachedTargetGroups(asg));
                deregisterFromUnsharedClassicLoadBalancers(asg, memberIds(asg), attachedClassicLoadBalancers(asg));
            }
            removeDeletedGroup(asg);
            return CompletableFuture.completedFuture(null);
        }
    }

    private static List<AsgInstance> activeMembers(AutoScalingGroup asg) {
        return asg.getInstances().stream().filter(member -> !"Terminated".equals(member.getLifecycleState())).toList();
    }

    /**
     * Whether the group's instances end and Floci goes on with that by itself: a forced deletion that was answered. A
     * group marked as deleting without a cause is one whose deletion failed in a version that left the next attempt to
     * the caller. Its members may serve on, so it stays as it is until somebody asks again.
     */
    static boolean isDeletionAccepted(AutoScalingGroup asg) {
        return DELETING.equals(asg.getStatus()) && asg.getDeletionCause() != null;
    }

    /**
     * The group stays stored, marked as deleting, until its children are gone. With its instances, its deletion then
     * goes on after a failure or a restart of Floci, and nothing joins it from here on.
     */
    private void markAsBeingDeleted(String key, AutoScalingGroup asg, boolean withInstances) {
        if (isDeletionAccepted(asg)) {
            return;
        }
        String status = asg.getStatus();
        int minSize = asg.getMinSize();
        int maxSize = asg.getMaxSize();
        int desired = asg.getDesiredCapacity();
        asg.setStatus(DELETING);
        if (withInstances) {
            asg.setMinSize(0);
            asg.setMaxSize(0);
            asg.setDesiredCapacity(0);
            asg.setDeletionCause("At " + clock.instant().truncatedTo(ChronoUnit.SECONDS)
                    + " a user request force deleted AutoScaling group"
                    + (desired == 0 ? "." : " changing the desired capacity from " + desired + " to 0."));
        }
        try {
            groups.put(key, asg);
        } catch (RuntimeException failure) {
            asg.setStatus(status);
            if (withInstances && asg.getMinSize() == 0 && asg.getMaxSize() == 0 && asg.getDesiredCapacity() == 0) {
                // Unless whoever holds the group's lock has set other sizes since.
                asg.setMinSize(minSize);
                asg.setMaxSize(maxSize);
                asg.setDesiredCapacity(desired);
            }
            asg.setDeletionCause(null);
            throw failure;
        }
    }

    /** Goes on with an accepted deletion, after a failure or a restart of Floci. */
    void resumeDeletion(AutoScalingGroup asg) {
        String key = asgKey(asg.getRegion(), asg.getAutoScalingGroupName());
        synchronized (lockFor(key)) {
            if (groups.get(key) == asg && isDeletionAccepted(asg) && !asg.isEksManaged() && ec2Service != null) {
                startDeletion(asg);
            }
        }
    }

    private CompletableFuture<Void> startDeletion(AutoScalingGroup asg) {
        String accountId = regionResolver.getAccountId();
        return deletions.start(accountId, asg.getRegion() + "::" + asg.getAutoScalingGroupArn(),
                turn -> RequestScopes.runAs(accountId, asg.getRegion(), () -> {
                    try {
                        deleteWithInstances(asg, turn);
                    } catch (RuntimeException failure) {
                        if (turn.isOpen()) {
                            reportFailedDeletion(asg, failure, turn);
                        }
                        throw failure;
                    }
                }));
    }

    /**
     * Terminates every instance of the group and removes the group once they are terminated. Holds the group's lock
     * only for that last step, so the group is described and other requests are answered meanwhile.
     */
    private void deleteWithInstances(AutoScalingGroup asg, AutoScalingGroupDeletions.Turn turn) {
        String region = asg.getRegion();
        String key = asgKey(region, asg.getAutoScalingGroupName());
        Set<String> gone = new HashSet<>();
        Set<String> waitedFor = new LinkedHashSet<>();
        settleBeforeDeletion(key, asg, turn);
        do {
            if (turn.whileOpen(() -> groups.get(key) != asg)) {
                return;
            }
            List<Instance> instances = instancesIn(region);
            Map<String, String> states = new HashMap<>();
            instances.forEach(instance -> states.put(instance.getInstanceId(), instance.getState().getName()));
            activeMembers(asg).stream().map(AsgInstance::getInstanceId).filter(Objects::nonNull)
                    .forEach(waitedFor::add);
            waitedFor.addAll(launchesOutside(asg, instances));
            List<String> leaving = waitedFor.stream()
                    .filter(id -> !gone.contains(id) && !ENDING_STATES.contains(states.getOrDefault(id, "running")))
                    .toList();
            if (!leaving.isEmpty()) {
                // The members leave the load balancers before they are terminated, as on a scale-in.
                if (elbV2Service != null) {
                    deregisterFromTargetGroups(elbV2Service, asg, leaving);
                }
                deregisterFromClassicLoadBalancers(elbClassicService, asg, leaving);
                terminateOnDeletion(asg, leaving, gone, turn);
            }
        } while (!ec2Service.awaitTerminated(region, List.copyOf(waitedFor), DELETION_POLL).isEmpty()
                || !removeOnceEmpty(key, asg, turn));
    }

    /**
     * After whoever held the group's lock when its deletion was stored, who may have set its sizes since. Stores the
     * group in any case, so that no store of theirs from before the deletion is the last one.
     */
    private void settleBeforeDeletion(String key, AutoScalingGroup asg, AutoScalingGroupDeletions.Turn turn) {
        // The lock first, so that a stop of the deletions doesn't wait for whoever holds it.
        synchronized (lockFor(key)) {
            turn.whileOpen(() -> {
                if (groups.get(key) == asg) {
                    asg.setMinSize(0);
                    asg.setMaxSize(0);
                    asg.setDesiredCapacity(0);
                    groups.put(key, asg);
                }
                return null;
            });
        }
    }

    private List<Instance> instancesIn(String region) {
        return ec2Service.describeInstances(region, List.of(), null).stream()
                .flatMap(reservation -> reservation.getInstances().stream())
                .filter(instance -> instance.getState() != null).toList();
    }

    /**
     * The instances EC2 has launched for the group that never became members, as when Floci stopped in between. Those
     * that are ending are left out. The group's name on an instance is not enough: one that an earlier group of the
     * name left has it, and one whose owner was attaching it when Floci stopped. Both stay.
     */
    private static List<String> launchesOutside(AutoScalingGroup asg, List<Instance> instances) {
        Set<String> members = new HashSet<>(memberIds(asg));
        return instances.stream().filter(instance -> !members.contains(instance.getInstanceId()))
                .filter(instance -> !ENDING_STATES.contains(instance.getState().getName()))
                .filter(instance -> instance.getLaunchingGroupArn() != null
                        && instance.getLaunchingGroupArn().equals(asg.getAutoScalingGroupArn()))
                .map(Instance::getInstanceId).toList();
    }

    /** False when an instance of the group turned up that still runs. */
    private boolean removeOnceEmpty(String key, AutoScalingGroup asg, AutoScalingGroupDeletions.Turn turn) {
        synchronized (lockFor(key)) {
            // Outside whileOpen, which a stop waits for. With the lock held nothing is launched for the group.
            boolean empty = launchesOutside(asg, instancesIn(asg.getRegion())).isEmpty();
            return turn.whileOpen(() -> {
                if (groups.get(key) != asg) {
                    return true;
                }
                if (!empty) {
                    return false;
                }
                removeDeletedGroup(asg);
                return true;
            });
        }
    }

    /** With the group's lock held. */
    private void removeDeletedGroup(AutoScalingGroup asg) {
        String region = asg.getRegion();
        String name = asg.getAutoScalingGroupName();
        List<AsgInstance> active = activeMembers(asg);
        active.forEach(instance -> completeStandbyActivity(instance, "Cancelled",
                "The Auto Scaling group was deleted."));
        active.forEach(instance -> completeTerminationActivity(instance, "Cancelled",
                "The Auto Scaling group was deleted."));
        instanceRefreshes.entrySet().removeIf(e -> region.equals(e.getValue().getRegion())
                && name.equals(e.getValue().getAutoScalingGroupName()));
        hooks.entrySet().removeIf(e -> e.getKey().startsWith(region + "::")
                && name.equals(e.getValue().getAutoScalingGroupName()));
        synchronized (groupItemsLock) {
            policies.entrySet().removeIf(e -> region.equals(e.getValue().getRegion())
                    && name.equals(e.getValue().getAutoScalingGroupName()));
            scheduledActions.entrySet().removeIf(e -> region.equals(e.getValue().getRegion())
                    && name.equals(e.getValue().getAutoScalingGroupName()));
        }
        warmPools.remove(warmPoolKey(region, name));
        synchronized (deletionMark) {
            groups.remove(asgKey(region, name));
        }
    }

    /** Once for each reason in a row: the deletion is repeated until it succeeds. */
    private void reportFailedDeletion(AutoScalingGroup asg, RuntimeException failure,
                                      AutoScalingGroupDeletions.Turn turn) {
        String description = "Deleting Auto Scaling group: " + asg.getAutoScalingGroupName();
        String reason = AutoScalingReconciler.statusMessage(failure, "");
        try {
            boolean reported = describeScalingActivities(asg.getRegion(), asg.getAutoScalingGroupName()).stream()
                    .filter(activity -> description.equals(activity.getDescription())).findFirst()
                    .filter(activity -> reason.equals(activity.getStatusMessage())).isPresent();
            if (reported) {
                return;
            }
            turn.whileOpen(() -> {
                if (isStored(asg)) {
                    ScalingActivity activity = recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                            description, deletionCause(asg), "Failed");
                    completeActivity(activity.getActivityId(), "Failed", reason);
                }
                return null;
            });
        } catch (RuntimeException unrecorded) {
            failure.addSuppressed(unrecorded);
        }
        LOG.warnv(failure, "Auto Scaling group {0} could not be deleted yet; its deletion is repeated",
                asg.getAutoScalingGroupName());
    }

    /** False once the group is gone, with its account perhaps: nothing is written about it any more. */
    private boolean isStored(AutoScalingGroup asg) {
        return groups.get(asgKey(asg.getRegion(), asg.getAutoScalingGroupName())) == asg;
    }

    private static String deletionCause(AutoScalingGroup asg) {
        return asg.getDeletionCause() == null ? "The Auto Scaling group was deleted." : asg.getDeletionCause();
    }

    /** Refuses a change to the instances or the settings of a group that is being deleted. */
    private static void refuseWhileBeingDeleted(AutoScalingGroup asg, String refusal) {
        // An EKS group is being deleted for longer only after a failure, and EKS has to get its node out then.
        if (isDeletionAccepted(asg) && !asg.isEksManaged()) {
            throw new AwsException("ValidationError", refusal, 400);
        }
    }

    private static void refuseWhileBeingDeleted(AutoScalingGroup asg) {
        refuseWhileBeingDeleted(asg, "The AutoScaling group may not be modified while it is pending delete");
    }

    /**
     * DeletionProtection {@code prevent-all-deletion} refuses every delete, and {@code prevent-force-deletion}
     * refuses one with ForceDelete, until the group is updated to {@code none}.
     */
    private static void rejectProtectedDeletion(AutoScalingGroup asg, boolean forceDelete) {
        String protection = asg.getDeletionProtection();
        if ("prevent-all-deletion".equals(protection) || (forceDelete && "prevent-force-deletion".equals(protection))) {
            throw new AwsException("ValidationError", "Auto Scaling group '" + asg.getAutoScalingGroupName()
                    + "' cannot be deleted: its DeletionProtection is " + protection
                    + ". Update DeletionProtection to none first.", 400);
        }
    }

    /**
     * In one call, as each call waits until the network routes have followed. An instance EC2 no longer has is added
     * to {@code gone}.
     */
    private void terminateOnDeletion(AutoScalingGroup asg, List<String> instanceIds, Set<String> gone,
                                     AutoScalingGroupDeletions.Turn turn) {
        AutoScalingEventPublisher.Termination termination = terminationObserver(asg, instanceIds);
        try {
            terminateEc2Instances(asg, ec2Service, instanceIds, termination);
        } catch (RuntimeException e) {
            List<String> ending = termination == null ? List.of() : termination.ending();
            recordDeletionTerminations(asg, ending, termination, turn);
            if (!(e instanceof AwsException aws) || !"InvalidInstanceID.NotFound".equals(aws.getErrorCode())) {
                throw e;
            }
            // ForceDelete should remove stale ASG membership even if EC2 no longer has the instance. EC2 refuses the
            // whole call for it, so the others go one by one.
            if (instanceIds.size() > 1) {
                instanceIds.stream().filter(instanceId -> !ending.contains(instanceId))
                        .forEach(instanceId -> terminateOnDeletion(asg, List.of(instanceId), gone, turn));
            } else {
                gone.addAll(instanceIds);
            }
            return;
        }
        recordDeletionTerminations(asg, instanceIds, termination, turn);
    }

    private void recordDeletionTerminations(AutoScalingGroup asg, List<String> instanceIds,
                                            AutoScalingEventPublisher.Termination termination,
                                            AutoScalingGroupDeletions.Turn turn) {
        if (termination == null) {
            return;
        }
        for (String instanceId : instanceIds) {
            if (!turn.isOpen()) {
                return;
            }
            try {
                String cause = deletionCause(asg) + (asg.getDeletionCause() == null ? "" : "  At "
                        + clock.instant().truncatedTo(ChronoUnit.SECONDS) + " instance " + instanceId
                        + " was selected for termination.");
                ScalingActivity activity = turn.whileOpen(() -> isStored(asg) ? recordActivity(asg.getRegion(),
                        asg.getAutoScalingGroupName(), "Terminating EC2 instance: " + instanceId, cause,
                        "Successful") : null);
                if (activity != null) {
                    termination.activity(List.of(instanceId), activity);
                }
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not record termination event activity for {0}", instanceId);
            }
        }
    }

    void instanceLaunched(AutoScalingGroup group, Instance instance, ScalingActivity activity) {
        if (eventPublisher != null) {
            eventPublisher.launched(group, instance, activity);
        }
    }

    private static void terminateEc2Instances(AutoScalingGroup group, Ec2Service ec2, List<String> instanceIds,
                                              AutoScalingEventPublisher.Termination observer) {
        if (observer == null) {
            ec2.terminateInstances(group.getRegion(), instanceIds);
        } else {
            ec2.terminateInstancesWithCompletion(group.getRegion(), instanceIds, observer);
        }
    }

    AutoScalingEventPublisher.Termination terminationObserver(AutoScalingGroup group, List<String> instanceIds) {
        return eventPublisher == null ? null
                : eventPublisher.termination(group, instanceIds,
                        notifications == null ? null : notifications.onceEnded(group));
    }

    public List<AutoScalingGroup> describeAutoScalingGroups(String region, List<String> names) {
        if (names != null && !names.isEmpty()) {
            return names.stream()
                    .map(n -> groups.get(asgKey(region, n)))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        }
        // StorageBackedMap reads each value lazily, so a group deleted mid-iteration shows up as null.
        return groups.values().stream()
                .filter(Objects::nonNull)
                .filter(g -> region == null || region.equals(g.getRegion()))
                .collect(Collectors.toList());
    }

    // AWS documents no error for an unknown filter name, so it is ignored.
    public PaginatedResult<AutoScalingGroup> describeAutoScalingGroups(String region, List<String> names,
            List<Map.Entry<String, List<String>>> filters, Integer maxRecords, String nextToken) {
        int limit = checkMaxRecords(maxRecords);
        List<AutoScalingGroup> matches = describeAutoScalingGroups(region, names).stream()
                .filter(g -> filters.stream().allMatch(f -> matchesGroupFilter(g, f)))
                .toList();
        return Pagination.paginate(matches, AutoScalingGroup::getAutoScalingGroupName, limit, nextToken,
                "autoscaling-groups",
                token -> new AwsException("InvalidNextToken", "The token '" + token + "' was invalid", 400));
    }

    private static boolean matchesGroupFilter(AutoScalingGroup g, Map.Entry<String, List<String>> f) {
        String name = f.getKey();
        List<String> values = f.getValue();
        if (name == null || values == null || values.isEmpty()) { return true; }
        Map<String, String> tags = g.getTags();
        if (name.startsWith("tag:")) { return values.contains(tags.get(name.substring(4))); }
        return switch (name) {
            case "tag-key" -> tags.keySet().stream().anyMatch(values::contains);
            case "tag-value" -> tags.values().stream().anyMatch(values::contains);
            default -> true;
        };
    }

    // Shared by every Describe call that rejects an out-of-range MaxRecords; returns the page size.
    static int checkMaxRecords(Integer maxRecords) {
        if (maxRecords != null && (maxRecords < 1 || maxRecords > 100)) {
            throw new AwsException("ValidationError", "MaxRecords must be between 1 and 100.", 400);
        }
        return maxRecords != null ? maxRecords : 50;
    }

    public boolean saveAutoScalingGroupIfPresent(AutoScalingGroup asg) {
        String key = asgKey(asg.getRegion(), asg.getAutoScalingGroupName());
        synchronized (lockFor(key)) {
            AutoScalingGroup current = groups.get(key);
            if (current == asg) {
                groups.put(key, asg);
                return true;
            }
            return false;
        }
    }

    /** Runs {@code work} on the group while nothing else changes it. */
    <T> T withGroup(String region, String name, Function<AutoScalingGroup, T> work) {
        synchronized (lockFor(asgKey(region, name))) {
            AutoScalingGroup asg = requireGroup(region, name, launchedGroupNotFound(name));
            refuseForEksGroup(asg);
            refuseWhileBeingDeleted(asg);
            T result = work.apply(asg);
            requestReconciliation(asg);
            return result;
        }
    }

    void reconcileIfPresent(AutoScalingGroup asg, Runnable reconciliation) {
        String key = asgKey(asg.getRegion(), asg.getAutoScalingGroupName());
        synchronized (lockFor(key)) {
            if (groups.get(key) == asg && !DELETING.equals(asg.getStatus())) {
                reconciliation.run();
            }
        }
    }

    /** Keep a group's Query response consistent with its reconciler and API mutations. */
    void withGroupDescriptionLock(AutoScalingGroup asg, Runnable description) {
        synchronized (lockFor(asgKey(asg.getRegion(), asg.getAutoScalingGroupName()))) {
            description.run();
        }
    }

    Object lockFor(String key) {
        return groupLocks.computeIfAbsent(regionResolver.getAccountId() + "::" + key, ignored -> new Object());
    }

    Map<String, AccountAwareStorageBackend.AccountEntry<AutoScalingGroup>> repairInventoryPage(
            String afterRawKey, int limit) {
        return groupsStore == null ? Map.of() : groupsStore.scanAllAccountEntriesAfter(afterRawKey, limit);
    }

    Set<String> autoScalingGroupAccountIds() {
        if (groupsStore == null) {
            return Set.of();
        }
        return groupsStore.scanAllAccountEntries(key -> true).stream()
                .map(AccountAwareStorageBackend.AccountEntry::accountId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    public void setDesiredCapacity(String region, String name, int desiredCapacity) {
        setDesiredCapacity(region, name, desiredCapacity, false);
    }

    /** With {@code honorCooldown}, a group whose cooldown still runs refuses to be resized. */
    public void setDesiredCapacity(String region, String name, int desiredCapacity, boolean honorCooldown) {
        updateGroup(region, name, asg -> {
            boolean below = desiredCapacity < asg.getMinSize();
            if (below || desiredCapacity > asg.getMaxSize()) {
                throw new AwsException("ValidationError", "New SetDesiredCapacity value " + desiredCapacity + " is "
                        + (below ? "below min value " + asg.getMinSize() : "above max value " + asg.getMaxSize())
                        + " for the AutoScalingGroup.", 400);
            }
            // Not the cooldown of the policy that ran last: a manual resize waits for the group's own.
            if (honorCooldown && inCooldown(asg, asg.getDefaultCooldown(), clock.instant())) {
                // AWS's own text, with the space where it names no activity.
                throw new AwsException("ScalingActivityInProgress",
                        "Scaling activity  is in progress and blocks this action", 400);
            }
            resize(asg, desiredCapacity, null);
        });
    }

    /** Sets the capacity a scaling activity asks for; {@code policyCooldown} is that of the policy asking, if any. */
    static void resize(AutoScalingGroup asg, int desiredCapacity, Integer policyCooldown) {
        if (asg.getDesiredCapacity() != desiredCapacity) {
            asg.setDesiredCapacity(desiredCapacity);
            asg.setPolicyCooldown(policyCooldown);
        }
    }

    public void createOrUpdateTags(
            String region,
            String resourceId,
            String resourceType,
            Map<String, String> tags,
            Map<String, Boolean> tagPropagateAtLaunch) {
        synchronized (lockFor(asgKey(region, resourceId))) {
            AutoScalingGroup asg = requireTaggableGroup(region, resourceId, resourceType);
            asg.getTags().putAll(tags);
            asg.getTagPropagateAtLaunch().putAll(tagPropagateAtLaunch);
            groups.put(asgKey(region, asg.getAutoScalingGroupName()), asg);
            requestReconciliation(asg);
        }
    }

    public void deleteTags(String region, String resourceId, String resourceType, List<String> tagKeys) {
        synchronized (lockFor(asgKey(region, resourceId))) {
            AutoScalingGroup asg = requireTaggableGroup(region, resourceId, resourceType);
            tagKeys.forEach(asg.getTags()::remove);
            tagKeys.forEach(asg.getTagPropagateAtLaunch()::remove);
            groups.put(asgKey(region, asg.getAutoScalingGroupName()), asg);
            requestReconciliation(asg);
        }
    }

    // AWS: values inside one filter are ORed, separate filters are ANDed; only these four
    // filter names exist. Ordered by (group, key); NextToken is the last pair returned, so tags
    // added or removed between pages neither skip nor repeat an entry.
    public PaginatedResult<TagDescription> describeTags(String region, List<Map.Entry<String, List<String>>> filters,
                                                         Integer maxRecords, String nextToken) {
        List<Map.Entry<String, List<String>>> normalizedFilters = new ArrayList<>();
        for (Map.Entry<String, List<String>> filter : filters) {
            String name = filter.getKey() == null ? "" : filter.getKey().toLowerCase(Locale.ROOT);
            if (!Set.of("auto-scaling-group", "key", "value", "propagate-at-launch").contains(name)) {
                throw new AwsException("ValidationError", "Filter name '" + filter.getKey() + "' is not valid.", 400);
            }
            if (filter.getValue() == null) {
                throw new AwsException("ValidationError", "The Values attribute and one or more filter values are required.", 400);
            }
            List<String> values = filter.getValue();
            if ("propagate-at-launch".equals(name)) {
                values = values.stream().map(value -> value.trim().toLowerCase(Locale.ROOT)).toList();
                if (values.stream().anyMatch(value -> !Set.of("true", "false").contains(value))) {
                    throw new AwsException("ValidationError", "The propagate-at-launch filter requires true or false.", 400);
                }
            }
            normalizedFilters.add(Map.entry(name, values));
        }
        int limit = checkMaxRecords(maxRecords);
        if (nextToken != null && nextToken.isBlank()) {
            throw new AwsException("ValidationError", "The NextToken value is not valid.", 400);
        }
        List<TagDescription> matches = groups.values().stream()
                .filter(Objects::nonNull) // group deleted between key snapshot and value read
                .filter(g -> region.equals(g.getRegion()))
                .flatMap(g -> g.getTags().entrySet().stream()
                        .map(t -> new TagDescription(g.getAutoScalingGroupName(), t.getKey(), t.getValue(),
                                g.getTagPropagateAtLaunch().getOrDefault(t.getKey(), false))))
                .filter(t -> matchesFilter(normalizedFilters, "auto-scaling-group", t.resourceId())
                        && matchesFilter(normalizedFilters, "key", t.key())
                        && matchesFilter(normalizedFilters, "value", t.value())
                        && matchesFilter(normalizedFilters, "propagate-at-launch", String.valueOf(t.propagateAtLaunch())))
                .collect(Collectors.toList());
        // "\0" sorts below every other character, so the cursor orders as the (group, key) pair.
        return Pagination.paginate(matches,
                t -> t.resourceId() + "\0" + t.key(), limit, nextToken, "autoscaling-tags",
                token -> new AwsException("ValidationError", "The NextToken value is not valid.", 400));
    }

    // Every filter of this name must match (a repeated name is a second filter, ANDed).
    private static boolean matchesFilter(List<Map.Entry<String, List<String>>> filters, String name, String actual) {
        return filters.stream()
                .filter(f -> f.getKey().equals(name) && !f.getValue().isEmpty())
                .allMatch(f -> f.getValue().contains(actual));
    }

    public record TagDescription(String resourceId, String key, String value, boolean propagateAtLaunch) {}

    private AutoScalingGroup requireTaggableGroup(String region, String resourceId, String resourceType) {
        if (!"auto-scaling-group".equals(resourceType)) {
            throw new AwsException("ValidationError",
                    "Unsupported tag resource type '" + resourceType + "'.", 400);
        }
        return requireGroup(region, resourceId);
    }

    // An empty list suspends all processes. The reconciler honors Launch and Terminate
    // for desired-capacity adjustments and owned refresh replacements. Other names remain
    // stored state; InstanceRefresh also pauses its owned replacement work.
    static final List<String> ALL_SCALING_PROCESSES = List.of(
            "Launch", "Terminate", "AddToLoadBalancer", "AlarmNotification", "AZRebalance",
            "HealthCheck", "InstanceRefresh", "ReplaceUnhealthy", "ScheduledActions");

    private void requireScalingProcesses(List<String> processes) {
        List<String> unknown = processes.stream().filter(process -> !ALL_SCALING_PROCESSES.contains(process)
                && !additionalScalingProcesses.contains(process)).toList();
        if (!unknown.isEmpty()) {
            throw new AwsException("ValidationError", "Request contained illegal suspendable process names: " + unknown
                    + ".Valid names are :[AZRebalance, AddToLoadBalancer, AlarmNotification, HealthCheck, "
                    + "InstanceRefresh, Launch, ReplaceUnhealthy, ScheduledActions, Terminate].", 400);
        }
    }

    public void suspendProcesses(String region, String name, List<String> processes) {
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            refuseWhileBeingDeleted(asg,
                    "Processes may not be suspended while the AutoScaling group is pending delete");
            requireScalingProcesses(processes);
            List<String> toSuspend = processes.isEmpty() ? ALL_SCALING_PROCESSES : processes;
            AutoScalingGroup.SuspensionState previous = asg.suspensionState();
            Set<String> suspended = new LinkedHashSet<>(previous.processes());
            Map<String, Instant> times = new LinkedHashMap<>(previous.times());
            Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
            for (String process : toSuspend) {
                if (suspended.add(process)) {
                    times.put(process, now);
                }
            }
            times.keySet().retainAll(suspended);
            asg.updateSuspensionState(new ArrayList<>(suspended), times);
            groups.put(key, asg);
        }
    }

    public void resumeProcesses(String region, String name, List<String> processes) {
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            refuseWhileBeingDeleted(asg,
                    "Processes may not be resumed while the AutoScaling group is pending delete");
            requireScalingProcesses(processes);
            AutoScalingGroup.SuspensionState previous = asg.suspensionState();
            List<String> remaining = new ArrayList<>(previous.processes());
            if (processes.isEmpty()) {
                remaining.clear();
            } else {
                remaining.removeAll(processes);
            }
            Map<String, Instant> times = new LinkedHashMap<>(previous.times());
            times.keySet().retainAll(remaining);
            asg.updateSuspensionState(remaining, times);
            groups.put(key, asg);
            requestReconciliation(asg);
        }
    }

    // ── Instance management ────────────────────────────────────────────────────

    public List<AutoScalingInstanceDetails> describeAutoScalingInstances(String region, List<String> instanceIds) {
        return describeAutoScalingInstances(region, instanceIds, null);
    }

    public List<AutoScalingInstanceDetails> describeAutoScalingInstances(String region, List<String> instanceIds,
                                                                         String nextToken) {
        rejectUnissuedToken(region, nextToken, "is");
        List<AutoScalingInstanceDetails> all = groups.values().stream()
                .filter(Objects::nonNull)
                .filter(g -> region.equals(g.getRegion()))
                .flatMap(g -> g.getInstances().stream()
                        .map(instance -> new AutoScalingInstanceDetails(g.getAutoScalingGroupName(), instance)))
                .collect(Collectors.toList());
        if (instanceIds != null && !instanceIds.isEmpty()) {
            Set<String> ids = new HashSet<>(instanceIds);
            return all.stream().filter(i -> ids.contains(i.instance().getInstanceId())).collect(Collectors.toList());
        }
        return all;
    }

    public record AutoScalingInstanceDetails(String autoScalingGroupName, AsgInstance instance) {}

    public List<ScalingActivity> enterStandby(String region, String name, List<String> instanceIds,
                                              boolean shouldDecrementDesiredCapacity) {
        validateStandbyRequest(name, instanceIds);
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            refuseWhileBeingDeleted(asg);
            refuseForEksGroup(asg);
            List<AsgInstance> moving = membersInState(asg, instanceIds, "InService");
            int desired = asg.getDesiredCapacity();
            int newDesired = shouldDecrementDesiredCapacity ? desired - moving.size() : desired;
            if (newDesired != desired) {
                requireDesiredCapacityWithinBounds(asg, newDesired,
                        "To place into standby " + moving.size() + " instances");
            }
            if (!moving.isEmpty()) {
                completeInstanceRefreshIfSettled(region, name, asg);
            }
            Instant now = clock.instant();
            List<ScalingActivity> started = new ArrayList<>();
            for (AsgInstance instance : moving) {
                String cause = "At " + now.truncatedTo(ChronoUnit.SECONDS) + " instance " + instance.getInstanceId()
                        + " was moved to standby in response to a user request"
                        + (newDesired != desired ? ", shrinking the capacity from " + desired + " to " + newDesired : "")
                        + ".";
                started.add(newActivity(region, name, "Moving EC2 instance to Standby: " + instance.getInstanceId(),
                        cause, "InProgress", 50, now));
                instance.setLifecycleState("EnteringStandby");
            }
            return startStandbyMoves(key, asg, moving, started, newDesired);
        }
    }

    /**
     * ExitStandby. Each instance, which must be in Standby, moves to Pending with a PreInService activity
     * and desired capacity grows by one for it, refused above MaxSize. The reconciler puts the instance
     * back in service, registering it with the group's load balancers, once its EC2 instance is running.
     */
    public List<ScalingActivity> exitStandby(String region, String name, List<String> instanceIds) {
        validateStandbyRequest(name, instanceIds);
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            refuseWhileBeingDeleted(asg);
            refuseForEksGroup(asg);
            if (asg.getSuspendedProcesses().contains("Launch")) {
                throw new AwsException("ValidationError", "Cannot exit standby for AutoScalingGroup " + name
                        + " while the Launch process is suspended", 400);
            }
            List<AsgInstance> moving = membersInState(asg, instanceIds, "Standby");
            int desired = asg.getDesiredCapacity();
            int newDesired = desired + moving.size();
            if (newDesired != desired) {
                requireDesiredCapacityWithinBounds(asg, newDesired,
                        "To exit standby " + moving.size() + " instances");
            }
            Instant now = clock.instant();
            List<ScalingActivity> started = new ArrayList<>();
            for (AsgInstance instance : moving) {
                String cause = "At " + now.truncatedTo(ChronoUnit.SECONDS) + " instance " + instance.getInstanceId()
                        + " was moved out of standby in response to a user request, increasing the capacity from "
                        + desired + " to " + newDesired + ".";
                started.add(newActivity(region, name, "Moving EC2 instance out of Standby: " + instance.getInstanceId(),
                        cause, "PreInService", 30, now));
                instance.setLifecycleState("Pending");
            }
            return startStandbyMoves(key, asg, moving, started, newDesired);
        }
    }

    private static void validateStandbyRequest(String name, List<String> ids) {
        String invalid = name == null ? SmithyValidationErrors.notNull("autoScalingGroupName")
                : SmithyValidationErrors.lengthOutOfRange("autoScalingGroupName", name, 1, 255);
        if (invalid == null) {
            invalid = SmithyValidationErrors.sizeOutOfRange("instanceIds", ids == null ? 0 : ids.size(), 0, 20);
        }
        if (invalid != null) {
            throw SmithyValidationErrors.validationError(invalid);
        }
    }

    /** Links each moving member to its activity, saves the group, then stores the activities. */
    private List<ScalingActivity> startStandbyMoves(String key, AutoScalingGroup asg, List<AsgInstance> moving,
                                                    List<ScalingActivity> started, int newDesired) {
        for (int index = 0; index < moving.size(); index++) {
            moving.get(index).setStandbyActivityId(started.get(index).getActivityId());
        }
        resize(asg, newDesired, null);
        groups.put(key, asg);
        List<ScalingActivity> response = new ArrayList<>();
        for (ScalingActivity activity : started) {
            activities.put(activity.getActivityId(), activity);
            response.add(copyOf(activity));
        }
        if (!moving.isEmpty()) {
            requestReconciliation(asg);
        }
        return response;
    }

    public List<ScalingActivity> changeStandby(String region, String name, List<String> instanceIds,
                                               boolean entering, boolean decrementDesiredCapacity) {
        return entering ? enterStandby(region, name, instanceIds, decrementDesiredCapacity)
                : exitStandby(region, name, instanceIds);
    }

    void completeStandbyActivity(AsgInstance instance, String status, String message) {
        if (instance.getStandbyActivityId() != null) {
            completeActivity(instance.getStandbyActivityId(), status, message);
            instance.setStandbyActivityId(null);
        }
    }

    ScalingActivity activityForEvent(String activityId) {
        return activityId == null ? null : activities.get(activityId);
    }

    void completeTerminationActivity(AsgInstance instance, String status, String message) {
        if (instance.getTerminationActivityId() != null) {
            completeActivity(instance.getTerminationActivityId(), status, message);
            instance.setTerminationActivityId(null);
        }
    }

    public void setInstanceProtection(String region, String groupName, List<String> instanceIds,
                                      boolean protectedFromScaleIn) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            throw new AwsException("ValidationError", "At least one instance ID is required.", 400);
        }
        updateGroup(region, groupName, asg -> {
            refuseWhileBeingDeleted(asg);
            Set<String> requested = new HashSet<>(instanceIds);
            Set<String> found = asg.getInstances().stream()
                    .map(AsgInstance::getInstanceId)
                    .filter(requested::contains)
                    .collect(Collectors.toSet());
            if (!found.containsAll(requested)) {
                String missing = requested.stream()
                        .filter(id -> !found.contains(id))
                        .collect(Collectors.joining(", "));
                throw new AwsException("ValidationError",
                        "Instance(s) '" + missing + "' is/are not part of Auto Scaling group '" + groupName + "'.", 400);
            }
            asg.getInstances().stream()
                    .filter(instance -> requested.contains(instance.getInstanceId()))
                    .forEach(instance -> instance.setProtectedFromScaleIn(protectedFromScaleIn));
        });
    }

    /**
     * Marks a member. An unhealthy one is replaced at the group's next reconciliation, which this requests. With
     * {@code shouldRespectGracePeriod} a member cannot be marked as unhealthy within the group's health check grace
     * period, which starts when the member comes into service.
     */
    public void setInstanceHealth(String region, String instanceId, String healthStatus,
                                   boolean shouldRespectGracePeriod) {
        if (!"Healthy".equals(healthStatus) && !"Unhealthy".equals(healthStatus)) {
            throw new AwsException("ValidationError",
                    "HealthStatus must be Healthy or Unhealthy.", 400);
        }
        updateGroupOfInstance(region, instanceId, asg -> {
            // Auto Scaling replaces an unhealthy instance.
            if ("Unhealthy".equals(healthStatus)) {
                refuseForEksGroup(asg);
            }
            asg.getInstances().stream()
                    .filter(instance -> instanceId.equals(instance.getInstanceId()))
                    .findFirst()
                    .filter(instance -> "Healthy".equals(healthStatus) || !shouldRespectGracePeriod
                            || !inGracePeriod(asg, instance))
                    .ifPresentOrElse(instance -> {
                                instance.setHealthStatus(healthStatus);
                                instance.setUnhealthyCause(null);
                            },
                            () -> LOG.debugv("ASG {0}: {1} is not marked as unhealthy within its grace period of {2} s",
                                    asg.getAutoScalingGroupName(), instanceId, asg.getHealthCheckGracePeriod()));
        });
    }

    /**
     * The grace period covers members in service. One in standby still has the time it last came into service, and a
     * mark set there waits for its return. A member stored without that time counts as past the period.
     */
    private boolean inGracePeriod(AutoScalingGroup asg, AsgInstance instance) {
        Instant since = instance.getInServiceSince();
        return "InService".equals(instance.getLifecycleState()) && since != null
                && clock.instant().isBefore(since.plusSeconds(asg.getHealthCheckGracePeriod()));
    }

    /**
     * Marks members in service whose EC2 status checks fail as unhealthy. AWS "waits a few minutes" before it does so,
     * without a number; here that is {@link #FAILED_STATUS_CHECKS} checks in a row. As on AWS, a member has its grace
     * period, a suspended HealthCheck process keeps all, and a group replaces one member or a tenth of its capacity
     * at a time, for which those that are missing or still warm up count, too.
     *
     * @param failedChecks the failed status checks in a row of an instance
     * @param failsNow     whether an instance would still fail, asked only of one that is to be marked
     */
    void markImpairedInstances(AutoScalingGroup asg, ToIntFunction<String> failedChecks, Predicate<String> failsNow) {
        if (asg.getSuspendedProcesses().contains("HealthCheck")) {
            return;
        }
        List<AsgInstance> healthy = asg.getInstances().stream()
                .filter(instance -> "InService".equals(instance.getLifecycleState())
                        && !"Unhealthy".equals(instance.getHealthStatus())).toList();
        List<AsgInstance> impaired = healthy.stream()
                .filter(instance -> failedChecks.applyAsInt(instance.getInstanceId()) >= FAILED_STATUS_CHECKS
                        && !inGracePeriod(asg, instance)).toList();
        long ready = healthy.stream().filter(instance -> !warmsUp(asg, instance)).count();
        long missing = Math.max(0, asg.getDesiredCapacity() - ready);
        impaired.stream().filter(instance -> failsNow.test(instance.getInstanceId()))
                .limit(Math.max(0, Math.max(1, asg.getDesiredCapacity() / 10) - missing))
                .forEach(instance -> {
                    instance.setHealthStatus("Unhealthy");
                    instance.setUnhealthyCause("an EC2 instance status check failure");
                });
    }

    private boolean warmsUp(AutoScalingGroup asg, AsgInstance instance) {
        return asg.getDefaultInstanceWarmup() != null && instance.getInServiceSince() != null
                && clock.instant().isBefore(instance.getInServiceSince().plusSeconds(asg.getDefaultInstanceWarmup()));
    }

    /**
     * Selects every member in service that is marked as unhealthy for termination, so that the group replaces it. As on
     * AWS, only a suspended ReplaceUnhealthy or Terminate process keeps it, until the process is resumed. Protection
     * from scale-in does not, and a suspended HealthCheck process only stops the checks that would mark a member. A
     * group that launches before it terminates keeps each until it has enough healthy members in service without it.
     */
    void selectUnhealthyInstances(AutoScalingGroup asg) {
        List<AsgInstance> marked = markedUnhealthy(asg);
        if (replacementSurplus(asg) > 0) {
            long inService = asg.getInstances().stream()
                    .filter(instance -> "InService".equals(instance.getLifecycleState())).count();
            marked = marked.stream().limit(Math.max(0, inService - asg.getDesiredCapacity())).toList();
        }
        for (AsgInstance instance : marked) {
            selectForTermination(asg, instance);
            recordTermination(asg, instance, "At " + clock.instant().truncatedTo(ChronoUnit.SECONDS)
                    + " an instance was taken out of service in response to "
                    + Objects.requireNonNullElse(instance.getUnhealthyCause(), "a user health-check") + ".");
        }
    }

    /** The members the ReplaceUnhealthy process is to replace: none while it, or Terminate, is suspended. */
    static List<AsgInstance> markedUnhealthy(AutoScalingGroup asg) {
        if (asg.getSuspendedProcesses().stream().anyMatch(Set.of("ReplaceUnhealthy", "Terminate")::contains)) {
            return List.of();
        }
        return asg.getInstances().stream()
                .filter(instance -> "InService".equals(instance.getLifecycleState()))
                .filter(instance -> "Unhealthy".equals(instance.getHealthStatus()))
                .toList();
    }

    private void selectForTermination(AutoScalingGroup asg, AsgInstance instance) {
        InstanceRefresh refresh = activeInstanceRefresh(asg);
        completeInstanceRefreshIfSettled(asg.getRegion(), asg.getAutoScalingGroupName(), asg);
        releaseRefreshOwnership(asg, refresh, List.of(instance.getInstanceId()));
        completeStandbyActivity(instance, "Cancelled", "The instance was selected for termination.");
        instance.setLifecycleState("Terminating");
        instance.setScaleInTermination(true);
        // No policy asked for this termination, so the group's default cooldown follows it.
        asg.setPolicyCooldown(null);
    }

    private ScalingActivity recordTermination(AutoScalingGroup asg, AsgInstance instance, String cause) {
        ScalingActivity activity = recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                "Terminating EC2 instance: " + instance.getInstanceId(), cause, "InProgress");
        instance.setTerminationActivityId(activity.getActivityId());
        return activity;
    }

    /** Updates the current group atomically with deletion and reconciliation. */
    AutoScalingGroup updateGroup(String region, String name, Consumer<AutoScalingGroup> update) {
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            update.accept(asg);
            groups.put(key, asg);
            requestReconciliation(asg);
            return asg;
        }
    }

    /** The group of {@code region} that holds {@code instanceId} as a member, if any. */
    Optional<AutoScalingGroup> groupHoldingInstance(String region, String instanceId) {
        return groups.values().stream()
                .filter(Objects::nonNull)
                .filter(group -> region.equals(group.getRegion()) && containsInstance(group, instanceId))
                .findFirst();
    }

    /** Applies {@code update} to the group holding {@code instanceId}, under that group's lock. */
    private void updateGroupOfInstance(String region, String instanceId, Consumer<AutoScalingGroup> update) {
        String name = groupHoldingInstance(region, instanceId)
                .map(AutoScalingGroup::getAutoScalingGroupName)
                .orElseThrow(() -> instanceNotFound(instanceId));
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            // Re-read under the lock: the group may have been deleted or replaced since the scan.
            AutoScalingGroup asg = groups.get(key);
            if (asg == null || !containsInstance(asg, instanceId)) {
                throw instanceNotFound(instanceId);
            }
            update.accept(asg);
            groups.put(key, asg);
            requestReconciliation(asg);
        }
    }

    /**
     * Refuses an operation that would launch, terminate, replace or move an instance of {@code asg} when it is an
     * EKS group: its instance is the cluster's node, which Floci runs once for all of the cluster's node groups,
     * and which the reconciler never acts on. DetachInstances and changes to the group's settings stay allowed.
     */
    private static void refuseForEksGroup(AutoScalingGroup asg) {
        if (asg.isEksManaged()) {
            throw new AwsException("ValidationError", "Auto Scaling group '" + asg.getAutoScalingGroupName()
                    + "' is managed by Amazon EKS for a node group. Its instance is the cluster's node,"
                    + " which the cluster's node groups share.", 400);
        }
    }

    private static AwsException instanceNotFound(String instanceId) {
        return new AwsException("ValidationError",
                "Instance '" + instanceId + "' not found in any Auto Scaling group.", 400);
    }

    private static boolean containsInstance(AutoScalingGroup asg, String instanceId) {
        return instanceId != null && asg.getInstances().stream().anyMatch(i -> instanceId.equals(i.getInstanceId()));
    }

    /**
     * The tags an instance carries as a member of {@code asg}: the launch template's instance tags,
     * then the group's PropagateAtLaunch tags, which win a key both set, then the group-name tag,
     * which names {@code asg} whatever the other two say.
     */
    static List<Tag> propagatedInstanceTags(AutoScalingGroup asg, List<Tag> templateTags) {
        Map<String, String> tags = new LinkedHashMap<>();
        templateTags.forEach(tag -> tags.put(tag.getKey(), tag.getValue()));
        tags.putAll(AutoScalingLaunchRequests.propagated(asg.getTags(), asg.getTagPropagateAtLaunch()));
        tags.put(GROUP_NAME_TAG, asg.getAutoScalingGroupName());
        return tags.entrySet().stream().map(entry -> new Tag(entry.getKey(), entry.getValue())).toList();
    }

    public void attachInstances(String region, String name, List<String> instanceIds) {
        List<String> requested = distinctInstanceIds(instanceIds);
        // Serialize ownership checks across groups in the same account and region.
        synchronized (lockFor(region)) {
            synchronized (lockFor(asgKey(region, name))) {
                AutoScalingGroup asg = requireGroup(region, name);
                refuseForEksGroup(asg);
                refuseWhileBeingDeleted(asg);
                // An instance belongs to one group at a time, so the whole batch fails before any tag changes.
                if (asg.getSuspendedProcesses().contains("Launch")) {
                    throw new AwsException("ValidationError", "Cannot attach instances to AutoScalingGroup " + name
                            + " while the Launch process is suspended", 400);
                }
                List<String> conflicts = new ArrayList<>();
                forEachGroupInRegion(region, group -> {
                    for (AsgInstance member : group.getInstances()) {
                        if (requested.contains(member.getInstanceId())) {
                            conflicts.add("The Instance: " + member.getInstanceId()
                                    + " is already part of AutoScalingGroup:" + group.getAutoScalingGroupName());
                        }
                    }
                });
                if (!conflicts.isEmpty()) {
                    throw new AwsException("ValidationError", conflicts.toString(), 400);
                }
                long desired = (long) asg.getDesiredCapacity() + requested.size();
                if (desired > asg.getMaxSize()) {
                    throw capacityChangeError(asg, requested.size(), "attach");
                }
                Map<String, Instance> instances = attachmentInstances(region, asg, requested);
                // One that another group launched and never heard of would otherwise end with that group.
                ec2Service.releaseFromGroup(region, requested);
                ec2Service.createSystemTags(region, requested, propagatedInstanceTags(asg, List.of()));
                boolean registrationPending = !asg.getTargetGroupARNs().isEmpty()
                        || !asg.getLoadBalancerNames().isEmpty();
                for (String id : requested) {
                    Instance instance = instances.get(id);
                    AsgInstance inst = new AsgInstance();
                    inst.setInstanceId(id);
                    inst.setLifecycleState(registrationPending ? "Pending" : "InService");
                    inst.setInServiceSince(registrationPending ? null : clock.instant());
                    inst.setPendingAttachment(registrationPending);
                    inst.setHealthStatus("Healthy");
                    inst.setAvailabilityZone(instance.getPlacement().getAvailabilityZone());
                    inst.setInstanceType(instance.getInstanceType());
                    inst.setLaunchConfigurationName(asg.getLaunchConfigurationName());
                    inst.setLaunchTemplateId(asg.getLaunchTemplateId());
                    inst.setLaunchTemplateName(asg.getLaunchTemplateName());
                    inst.setLaunchTemplateVersion(asg.getLaunchTemplateVersion());
                    asg.getInstances().add(inst);
                }
                resize(asg, (int) desired, null);
                groups.put(asgKey(region, name), asg);
                requestReconciliation(asg);
            }
        }
    }

    private static List<String> distinctInstanceIds(List<String> instanceIds) {
        if (instanceIds == null || instanceIds.isEmpty()) {
            throw new AwsException("ValidationError", "Instance ID(s) must be provided", 400);
        }
        return new ArrayList<>(new LinkedHashSet<>(instanceIds));
    }

    private static AwsException capacityChangeError(AutoScalingGroup asg, int count, String action) {
        return new AwsException("ValidationError", "AutoScalingGroup " + asg.getAutoScalingGroupName()
                + " has min-size=" + asg.getMinSize() + ", max-size=" + asg.getMaxSize()
                + ", and desired-size=" + asg.getDesiredCapacity() + ". To " + action + " " + count
                + " instance" + (count == 1 ? "" : "s")
                + ", please update the AutoScalingGroup sizes appropriately.", 400);
    }

    private Map<String, Instance> attachmentInstances(String region, AutoScalingGroup asg, List<String> requested) {
        List<Instance> instances;
        try {
            instances = ec2Service.describeInstances(region, requested, null).stream()
                    .flatMap(reservation -> reservation.getInstances().stream()).toList();
        } catch (AwsException e) {
            if (!Set.of("InvalidInstanceID.NotFound", "InvalidInstanceID.Malformed").contains(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("ValidationError", "Instance " + requested + " is invalid.", 400);
        }
        Map<String, Instance> byId = new LinkedHashMap<>();
        instances.forEach(instance -> byId.put(instance.getInstanceId(), instance));
        if (!byId.keySet().containsAll(requested)) {
            throw new AwsException("ValidationError", "Instance " + requested + " is invalid.", 400);
        }
        List<String> zones = asg.getSubnetIds().isEmpty() ? asg.getAvailabilityZones()
                : ec2Service.describeSubnets(region, asg.getSubnetIds(), null).stream()
                        .map(Subnet::getAvailabilityZone).distinct().toList();
        for (String id : requested) {
            Instance instance = byId.get(id);
            if (instance.getState() == null || !"running".equals(instance.getState().getName())) {
                String state = instance.getState() == null ? "null"
                        : "{Code: " + instance.getState().getCode() + ",Name: " + instance.getState().getName() + "}";
                throw new AwsException("ValidationError", "Instance " + id + " [" + state
                        + "] is not in correct state. Instance(s) must be in 'running' state.", 400);
            }
            String zone = instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone();
            if (zone == null || !zones.contains(zone)) {
                throw new AwsException("ValidationError", "The list of availability zones " + zones
                        + " for the group " + asg.getAutoScalingGroupName()
                        + " does not contain the zone occupied by the instance " + id + " [" + zone + "]", 400);
            }
        }
        return byId;
    }

    /**
     * Registers {@code instanceId} with each of {@code targetGroupArns}. A target group that refuses it is logged
     * and skipped, unless {@code strict}: then only a target group that is gone is skipped, and any other failure
     * is thrown.
     */
    static void registerWithTargetGroups(ElbV2Service elb, AutoScalingGroup asg, Collection<String> targetGroupArns,
                                         String instanceId, boolean strict) {
        registerWithTargetGroups(elb, asg, targetGroupArns, List.of(instanceId), strict);
    }

    /** As above, for several instances, with one call to each target group. */
    static void registerWithTargetGroups(ElbV2Service elb, AutoScalingGroup asg, Collection<String> targetGroupArns,
                                         List<String> instanceIds, boolean strict) {
        if (instanceIds.isEmpty()) {
            return;
        }
        String instances = String.join(", ", instanceIds);
        for (String tgArn : targetGroupArns) {
            // Fresh targets for each target group: ELBv2 fills a target's missing port in with the group's own.
            List<TargetDescription> targets = instanceIds.stream().map(id -> {
                TargetDescription target = new TargetDescription();
                target.setId(id);
                return target;
            }).toList();
            try {
                elb.registerTargets(asg.getRegion(), tgArn, targets);
                LOG.debugv("ASG {0}: registered {1} with TG {2}",
                        asg.getAutoScalingGroupName(), instances, tgArn);
            } catch (Exception e) {
                LOG.warnv(e, "ASG {0}: could not register {1} with TG {2}: {3}",
                        asg.getAutoScalingGroupName(), instances, tgArn, e.getMessage());
                if (strict && !(e instanceof AwsException aws
                        && "TargetGroupNotFound".equals(aws.getErrorCode()))) {
                    throw e;
                }
            }
        }
    }

    /**
     * Registers {@code instanceIds} with each of {@code loadBalancerNames}, Classic Load Balancers, in one call to
     * each. A load balancer that refuses them is logged and skipped, unless {@code strict}: then only a load balancer
     * that is gone is skipped, and any other failure is thrown.
     */
    static void registerWithClassicLoadBalancers(ElbClassicService elb, AutoScalingGroup asg,
                                                 Collection<String> loadBalancerNames, List<String> instanceIds,
                                                 boolean strict) {
        if (elb == null || instanceIds.isEmpty()) {
            return;
        }
        String instances = String.join(", ", instanceIds);
        for (String loadBalancer : loadBalancerNames) {
            try {
                elb.registerInstances(asg.getRegion(), loadBalancer, instanceIds);
                LOG.debugv("ASG {0}: registered {1} with Classic ELB {2}",
                        asg.getAutoScalingGroupName(), instances, loadBalancer);
            } catch (Exception e) {
                LOG.warnv(e, "ASG {0}: could not register {1} with Classic ELB {2}: {3}",
                        asg.getAutoScalingGroupName(), instances, loadBalancer, e.getMessage());
                if (strict && !(e instanceof AwsException aws
                        && "LoadBalancerNotFound".equals(aws.getErrorCode()))) {
                    throw e;
                }
            }
        }
    }

    /**
     * Runs {@code action} on each group in {@code region}, under the group's own lock, which guards its member list
     * against the reconciler. Callers hold the Region's lock, so no other change to which group holds an instance
     * runs meanwhile.
     */
    private void forEachGroupInRegion(String region, Consumer<AutoScalingGroup> action) {
        for (AutoScalingGroup group : groups.values()) {
            if (group == null || !region.equals(group.getRegion())) {
                continue;
            }
            synchronized (lockFor(asgKey(region, group.getAutoScalingGroupName()))) {
                action.accept(group);
            }
        }
    }

    /** Deregisters {@code instanceIds} from every target group attached to {@code asg}, elbv2 sources included. */
    static void deregisterFromTargetGroups(ElbV2Service elb, AutoScalingGroup asg, List<String> instanceIds) {
        deregisterFromTargetGroups(elb, asg, attachedTargetGroups(asg), instanceIds);
    }

    /** As above, from {@code targetGroupArns} rather than from every target group the group has attached. */
    static void deregisterFromTargetGroups(ElbV2Service elb, AutoScalingGroup asg, Collection<String> targetGroupArns,
                                           List<String> instanceIds) {
        List<TargetDescription> targets = instanceIds.stream().map(id -> {
            TargetDescription target = new TargetDescription();
            target.setId(id);
            return target;
        }).toList();
        for (String targetGroup : targetGroupArns) {
            try {
                elb.deregisterTargets(asg.getRegion(), targetGroup, targets);
            } catch (AwsException e) {
                if (!"TargetGroupNotFound".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("ASG {0}: target group {1} is already deleted", asg.getAutoScalingGroupName(), targetGroup);
            }
        }
    }

    /**
     * Deregisters {@code instanceIds} from every Classic Load Balancer attached to {@code asg}, elb sources included.
     */
    static void deregisterFromClassicLoadBalancers(ElbClassicService elb, AutoScalingGroup asg,
                                                    List<String> instanceIds) {
        deregisterFromClassicLoadBalancers(elb, asg, attachedClassicLoadBalancers(asg), instanceIds);
    }

    /** As above, from {@code loadBalancerNames} rather than from every Classic Load Balancer the group has attached. */
    static void deregisterFromClassicLoadBalancers(ElbClassicService elb, AutoScalingGroup asg,
                                                    Collection<String> loadBalancerNames, List<String> instanceIds) {
        if (elb == null || instanceIds.isEmpty()) {
            return;
        }
        for (String loadBalancer : loadBalancerNames) {
            try {
                elb.deregisterInstances(asg.getRegion(), loadBalancer, instanceIds);
            } catch (AwsException e) {
                if (!"LoadBalancerNotFound".equals(e.getErrorCode())) {
                    throw e;
                }
                LOG.debugv("ASG {0}: Classic load balancer {1} is already deleted",
                        asg.getAutoScalingGroupName(), loadBalancer);
            }
        }
    }

    public void detachInstances(String region, String name, List<String> instanceIds,
                                 boolean decrementDesiredCapacity) {
        withRegionLockForEksGroup(region, name,
                () -> detachMembers(region, name, instanceIds, decrementDesiredCapacity));
    }

    private void detachMembers(String region, String name, List<String> instanceIds,
                               boolean decrementDesiredCapacity) {
        List<String> requested = distinctInstanceIds(instanceIds);
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireGroup(region, name);
            refuseWhileBeingDeleted(asg);
            List<String> detached = new ArrayList<>();
            for (String id : requested) {
                AsgInstance instance = asg.getInstances().stream().filter(i -> id.equals(i.getInstanceId()))
                        .findFirst().orElseThrow(() -> new AwsException("ValidationError",
                                "The instance " + id + " is not part of Auto Scaling group " + name + ".", 400));
                if ((instance.getLifecycleState() == null || !DETACHABLE_STATES.contains(instance.getLifecycleState()))
                        && !selectedRefreshOriginalIsRunning(region, asg, instance)) {
                    throw new AwsException("ValidationError", "The instance " + id
                            + " is not in InService or Standby or Pending:Retained or Terminating:Retained"
                            + " or Warmed:Pending:Retained or Warmed:Terminating:Retained.", 400);
                }
                if (decrementDesiredCapacity && instance.getLifecycleState().endsWith(":Retained")) {
                    throw new AwsException("ValidationError",
                            "ShouldDecrementDesiredCapacity must be false for a retained instance.", 400);
                }
                detached.add(id);
            }
            int desired = asg.getDesiredCapacity() - detached.size();
            if (decrementDesiredCapacity && desired < asg.getMinSize()) {
                throw capacityChangeError(asg, detached.size(), "detach");
            }
            InstanceRefresh refresh = activeInstanceRefresh(asg);
            if (!detached.isEmpty()) {
                if (asg.isEksManaged()) {
                    // The node stays in the load balancers another group holding it has attached.
                    deregisterFromUnsharedTargetGroups(asg, detached, attachedTargetGroups(asg));
                    deregisterFromUnsharedClassicLoadBalancers(asg, detached, attachedClassicLoadBalancers(asg));
                } else {
                    deregisterFromTargetGroups(elbV2Service, asg, detached);
                    deregisterFromClassicLoadBalancers(elbClassicService, asg, detached);
                }
                // First, so that one cut short leaves an instance that outlives the group rather than one that doesn't.
                ec2Service.releaseFromGroup(region, detached);
                // Detaching removes only the group-name tag, and only where it still names this group.
                ec2Service.deleteSystemTag(region, detached, GROUP_NAME_TAG, name);
                completeInstanceRefreshIfSettled(region, name, asg);
            }
            releaseRefreshOwnership(asg, refresh, detached);
            asg.getInstances().removeIf(i -> detached.contains(i.getInstanceId()));
            if (decrementDesiredCapacity) {
                resize(asg, desired, null);
            }
            groups.put(key, asg);
            requestReconciliation(asg);
        }
    }

    private boolean selectedRefreshOriginalIsRunning(String region, AutoScalingGroup asg, AsgInstance instance) {
        InstanceRefresh refresh = activeInstanceRefresh(asg);
        if (!"Terminating".equals(instance.getLifecycleState()) || refresh == null
                || (refresh.getReplacements() != null && refresh.getReplacements().stream().noneMatch(replacement ->
                instance.getInstanceId().equals(replacement.getOriginalInstanceId())
                        && "Selected".equals(replacement.getPhase())))) {
            return false;
        }
        // Selection marks the member Terminating before the refresh actually stops its EC2 instance.
        try {
            return ec2Service.describeInstances(region, List.of(instance.getInstanceId()), null).stream()
                    .flatMap(reservation -> reservation.getInstances().stream())
                    .anyMatch(ec2 -> instance.getInstanceId().equals(ec2.getInstanceId())
                            && ec2.getState() != null && "running".equals(ec2.getState().getName()));
        } catch (AwsException e) {
            if (!"InvalidInstanceID.NotFound".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Selected refresh original {0} no longer exists in EC2", instance.getInstanceId());
            return false;
        }
    }

    public ScalingActivity terminateInstanceInAutoScalingGroup(String region, String instanceId,
                                                                boolean decrementDesiredCapacity) {
        List<ScalingActivity> started = new ArrayList<>(1);
        updateGroupOfInstance(region, instanceId, asg -> {
            refuseForEksGroup(asg);
            refuseWhileBeingDeleted(asg);
            AsgInstance instance = asg.getInstances().stream()
                    .filter(member -> instanceId.equals(member.getInstanceId()))
                    .findFirst().orElseThrow(() -> instanceNotFound(instanceId));
            if ("Terminating".equals(instance.getLifecycleState())
                    && !selectedRefreshOriginalIsRunning(region, asg, instance)) {
                throw new AwsException("ScalingActivityInProgress",
                        "Instance '" + instanceId + "' is already being terminated.", 400);
            }
            int previousDesired = asg.getDesiredCapacity();
            if (decrementDesiredCapacity && previousDesired <= asg.getMinSize()) {
                throw new AwsException("ValidationError", "Currently, desiredSize equals minSize (" + asg.getMinSize()
                        + "). Terminating instance without replacement will violate group's min size constraint. "
                        + "Either set shouldDecrementDesiredCapacity flag to false or lower group's min size.", 400);
            }
            selectForTermination(asg, instance);
            if (decrementDesiredCapacity) {
                resize(asg, previousDesired - 1, null);
            }
            String cause = "At " + clock.instant().truncatedTo(ChronoUnit.SECONDS) + " instance " + instanceId
                    + " was taken out of service in response to a user request"
                    + (previousDesired != asg.getDesiredCapacity() ? ", shrinking the capacity from "
                    + previousDesired + " to " + asg.getDesiredCapacity() : "") + ".";
            started.add(copyOf(recordTermination(asg, instance, cause)));
        });
        return started.getFirst();
    }

    private static List<AsgInstance> membersInState(AutoScalingGroup asg, List<String> instanceIds,
                                                    String requiredState) {
        List<String> requested = instanceIds == null ? List.of() : new ArrayList<>(new LinkedHashSet<>(instanceIds));
        Map<String, AsgInstance> members = new LinkedHashMap<>();
        for (AsgInstance member : asg.getInstances()) {
            members.put(member.getInstanceId(), member);
        }
        List<String> strangers = requested.stream().filter(id -> !members.containsKey(id)).toList();
        if (strangers.size() == 1) {
            throw new AwsException("ValidationError", "The instance " + strangers.getFirst()
                    + " is not part of Auto Scaling group " + asg.getAutoScalingGroupName() + ".", 400);
        }
        if (!strangers.isEmpty()) {
            throw new AwsException("ValidationError", "The instances " + String.join(", ", strangers)
                    + " are not part of Auto Scaling group " + asg.getAutoScalingGroupName() + ".", 400);
        }
        List<AsgInstance> named = requested.stream().map(members::get).toList();
        for (AsgInstance member : named) {
            if (!requiredState.equals(member.getLifecycleState())) {
                throw new AwsException("ValidationError",
                        "The instance " + member.getInstanceId() + " is not in " + requiredState + ".", 400);
            }
        }
        return named;
    }

    static boolean isStandbyState(String lifecycleState) {
        return "EnteringStandby".equals(lifecycleState) || "Standby".equals(lifecycleState);
    }

    static void requireDesiredCapacityWithinBounds(AutoScalingGroup asg, int newDesired, String change) {
        if (newDesired < asg.getMinSize() || newDesired > asg.getMaxSize()) {
            throw new AwsException("ValidationError", "AutoScalingGroup " + asg.getAutoScalingGroupName()
                    + " has min-size=" + asg.getMinSize() + ", max-size=" + asg.getMaxSize()
                    + ", and desired-size=" + asg.getDesiredCapacity() + ". " + change
                    + ", please update the AutoScalingGroup sizes appropriately.", 400);
        }
    }

    /** Cancels the standby activity of each member that leaves the group, or its move, while the move is in progress. */
    void cancelStandbyMoves(List<AsgInstance> leaving) {
        for (AsgInstance member : leaving) {
            if (member.getStandbyActivityId() != null) {
                completeActivity(member.getStandbyActivityId(), "Cancelled", null);
                member.setStandbyActivityId(null);
            }
        }
    }

    private void releaseRefreshOwnership(AutoScalingGroup asg, InstanceRefresh refresh, List<String> instanceIds) {
        if (refresh != null && refresh.getReplacements() != null) {
            // A set that can be asked for the ID a replacement not launched yet has none of.
            Set<String> leaving = new HashSet<>(instanceIds);
            refresh.getReplacements().removeIf(replacement -> leaving.contains(replacement.getOriginalInstanceId())
                    || leaving.contains(replacement.getReplacementInstanceId())
                    && !isActiveMember(asg, replacement.getOriginalInstanceId()));
            // An original still in service gets another replacement, by a token EC2 has launched nothing for.
            refresh.getReplacements().stream()
                    .filter(replacement -> leaving.contains(replacement.getReplacementInstanceId()))
                    .forEach(replacement -> {
                        replacement.setReplacementInstanceId(null);
                        replacement.setLaunchClientToken(UUID.randomUUID().toString());
                        replacement.setPhase("Selected");
                    });
            saveInstanceRefresh(refresh);
        }
    }

    // ── Instance refreshes ────────────────────────────────────────────────────

    public InstanceRefresh startInstanceRefresh(String region, String asgName, InstanceRefresh requestedRefresh) {
        // The region lock keeps the launch configuration the refresh takes the group off from being deleted meanwhile.
        synchronized (lockFor(region)) {
            return startGroupRefresh(region, asgName, requestedRefresh);
        }
    }

    private InstanceRefresh startGroupRefresh(String region, String asgName, InstanceRefresh requestedRefresh) {
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup asg = requireGroup(region, asgName);
            refuseWhileBeingDeleted(asg);
            refuseForEksGroup(asg);
            boolean activeRefresh = instanceRefreshes.values().stream()
                    .filter(r -> region.equals(r.getRegion()))
                    .filter(r -> asgName.equals(r.getAutoScalingGroupName()))
                    .anyMatch(r -> isActiveRefreshStatus(r.getStatus()));
            if (activeRefresh) {
                throw new AwsException("InstanceRefreshInProgress",
                        "An active instance refresh already exists for Auto Scaling group '" + asgName + "'.", 400);
            }

            Instant now = clock.instant();
            InstanceRefresh refresh = new InstanceRefresh();
            refresh.setInstanceRefreshId(UUID.randomUUID().toString());
            refresh.setAutoScalingGroupName(asgName);
            refresh.setStrategy(normalizeRefreshStrategy(requestedRefresh.getStrategy()));
            refresh.setStartTime(now);
            refresh.setRegion(region);
            copyDesiredConfiguration(requestedRefresh, refresh);
            copyPreferences(requestedRefresh, refresh);

            refresh.setPreviousLaunch(new InstanceRefreshLaunch(asg.getLaunchConfigurationName(),
                    asg.getLaunchTemplateId(), asg.getLaunchTemplateName(), asg.getLaunchTemplateVersion(),
                    null, null));
            applyDesiredConfiguration(asg, refresh);
            refresh.setLaunchBeforeTerminate("Rolling".equals(refresh.getStrategy())
                    && refreshSurplus(asg, refresh) > 0);
            List<InstanceRefreshReplacement> replacements = markInstancesForRefresh(asg, refresh);
            List<String> instanceIds = replacements.stream()
                    .map(InstanceRefreshReplacement::getOriginalInstanceId).toList();
            refresh.setReplacements(replacements);
            if (instanceIds.isEmpty()) {
                refresh.setStatus("Successful");
                refresh.setStatusReason("Instance refresh completed.");
                refresh.setPercentageComplete(100);
                refresh.setInstancesToUpdate(0);
                refresh.setEndTime(now);
            } else {
                refresh.setStatus("InProgress");
                refresh.setStatusReason("Instance refresh in progress.");
                refresh.setPercentageComplete(0);
                refresh.setInstancesToUpdate(instanceIds.size());
            }
            instanceRefreshes.put(instanceRefreshKey(region, asgName, refresh.getInstanceRefreshId()), refresh);
            groups.put(asgKey(region, asgName), asg);
            if (!instanceIds.isEmpty()) {
                recordActivity(region, asgName,
                        "Marked EC2 instance(s) for refresh: " + instanceIds,
                        "At " + now + " an instance refresh selected active instances for replacement.",
                        "Successful");
            }
            recordActivity(region, asgName,
                    "Started instance refresh " + refresh.getInstanceRefreshId() + ".",
                    "At " + now + " an instance refresh was started.",
                    "Successful");
            requestReconciliation(asg);
            return refresh;
        }
    }

    /**
     * Stops the group's active refresh or rollback. The instances not replaced yet stay, and so do the new ones, but
     * the group launches from what it did before the refresh. While a replacement is in flight the refresh is
     * {@code Cancelling}, unless the caller does not wait for it.
     */
    public String cancelInstanceRefresh(String region, String asgName, boolean waitForTransitioningInstances) {
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup asg = requireGroup(region, asgName, refreshedGroupNotFound(asgName));
            refuseWhileBeingDeleted(asg);
            InstanceRefresh refresh = activeInstanceRefresh(asg);
            if (refresh == null) {
                throw new AwsException("ActiveInstanceRefreshNotFound", "No in progress, baking, pending, or "
                        + "cancelling Instance Refresh found for Auto Scaling group " + asgName + ".", 400);
            }
            boolean inFlight = keepUnreplacedInstances(asg, refresh,
                    waitForTransitioningInstances ? LaunchedReplacements.FINISH : LaunchedReplacements.LEAVE_TO_GROUP);
            restorePreviousLaunch(asg, refresh);
            refresh.setStatusReason("Cancelled due to user request.");
            if (inFlight && waitForTransitioningInstances) {
                refresh.setStatus("Cancelling");
            } else {
                refresh.setStatus("Cancelled");
                refresh.setEndTime(clock.instant());
            }
            // The group first: should Floci stop in between, the refresh is still active and can be cancelled again.
            groups.put(asgKey(region, asgName), asg);
            saveInstanceRefresh(refresh);
            requestReconciliation(asg);
            return refresh.getInstanceRefreshId();
        }
    }

    /** Stops the group's active refresh and replaces the instances it made from what the group launched from before. */
    public String rollbackInstanceRefresh(String region, String asgName) {
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup asg = requireGroup(region, asgName, refreshedGroupNotFound(asgName));
            refuseWhileBeingDeleted(asg);
            InstanceRefresh refresh = activeInstanceRefresh(asg);
            if (refresh != null && "RollbackInProgress".equals(refresh.getStatus())) {
                return refresh.getInstanceRefreshId();
            }
            refuseIrreversibleLaunch(region, asg, refresh);
            if (refresh == null || "Cancelling".equals(refresh.getStatus())) {
                throw new AwsException("ActiveInstanceRefreshNotFound",
                        "No in progress or baking Instance Refresh found for Auto Scaling group " + asgName + ".",
                        400);
            }
            if (!refresh.hasDesiredConfiguration()) {
                throw irreversibleRefresh("The instance refresh cannot be rolled back because there is no desired "
                        + "configuration specified for the instance refresh.");
            }
            if (refresh.getPreviousLaunch() == null || refresh.getReplacements() == null) {
                throw irreversibleRefresh("The instance refresh cannot be rolled back because an earlier version of "
                        + "Floci started it and did not keep the previous configuration.");
            }
            keepUnreplacedInstances(asg, refresh, LaunchedReplacements.UNDO);
            restorePreviousLaunch(asg, refresh);
            Set<String> replaced = refresh.getReplacements().stream()
                    .map(InstanceRefreshReplacement::getReplacementInstanceId)
                    .filter(Objects::nonNull).collect(Collectors.toSet());
            List<InstanceRefreshReplacement> replacements = new ArrayList<>();
            asg.getInstances().stream().filter(instance -> replaced.contains(instance.getInstanceId()))
                    .filter(AutoScalingService::isPendingOrInService)
                    .forEach(instance -> replacements.add(markForRefresh(instance, refresh)));
            refresh.setRollback(new InstanceRefreshRollback("Rollback triggered due to user request.", clock.instant(),
                    refresh.getPercentageComplete(), refresh.getInstancesToUpdate()));
            refresh.setReplacements(replacements);
            refresh.setStatus("RollbackInProgress");
            // The group first: should Floci stop in between, the refresh is still active and can be rolled back again.
            groups.put(asgKey(region, asgName), asg);
            completeInstanceRefreshIfSettled(region, asgName, asg);
            requestReconciliation(asg);
            return refresh.getInstanceRefreshId();
        }
    }

    private static String refreshedGroupNotFound(String asgName) {
        return "AutoScalingGroup name not found - Auto Scaling group with name " + asgName + " not found";
    }

    private static AwsException irreversibleRefresh(String reason) {
        return new AwsException("IrreversibleInstanceRefresh", reason, 400);
    }

    /** Refuses a group that had no fixed configuration to go back to, whether or not it has a refresh. */
    private void refuseIrreversibleLaunch(String region, AutoScalingGroup asg, InstanceRefresh refresh) {
        InstanceRefreshLaunch previous = refresh == null ? null : refresh.getPreviousLaunch();
        String templateId = previous == null ? asg.getLaunchTemplateId() : previous.launchTemplateId();
        String templateName = previous == null ? asg.getLaunchTemplateName() : previous.launchTemplateName();
        String version = previous == null ? asg.getLaunchTemplateVersion() : previous.launchTemplateVersion();
        if (templateId == null && templateName == null) {
            MixedInstancesPolicy.LaunchTemplateSpecification specification =
                    mixedInstancesLaunchTemplateSpecification(asg.getMixedInstancesPolicy());
            if (specification == null) {
                return;
            }
            templateId = specification.getLaunchTemplateId();
            templateName = specification.getLaunchTemplateName();
            version = specification.getVersion();
        }
        if (isDynamicLaunchTemplateVersion(version)) {
            throw irreversibleRefresh("This Auto Scaling group's launch template version isn't compatible with a "
                    + "rollback. Rollbacks are not supported when the Auto Scaling group uses the launch template's "
                    + "'$Latest' or '$Default' version.");
        }
        boolean parameterImage = ec2Service != null && ec2Service.describeLaunchTemplateVersions(region, templateId,
                        templateName, launchTemplateVersionSelector(version)).stream()
                .map(template -> template.getData().getImageId())
                .anyMatch(imageId -> imageId != null && imageId.startsWith("resolve:ssm:"));
        if (parameterImage) {
            throw irreversibleRefresh("The instance refresh cannot be rolled back because the Auto Scaling group has "
                    + "a launch template that uses a Systems Manager parameter instead of an AMI ID for the ImageId "
                    + "property.");
        }
    }

    /**
     * Gives each instance the refresh selected and has not terminated the state it had before, and drops it from the
     * refresh's replacements. A refresh an earlier Floci started does not record which instances it selected, so
     * those are left to be replaced. {@code launchedReplacements} says what becomes of an instance still in the group
     * whose replacement is launched.
     *
     * @return whether a replacement is still in flight
     */
    private static boolean keepUnreplacedInstances(AutoScalingGroup asg, InstanceRefresh refresh,
                                                   LaunchedReplacements launchedReplacements) {
        if (refresh.getReplacements() == null) {
            return remainingInstancesToUpdate(asg) > 0;
        }
        Map<String, AsgInstance> members = new HashMap<>();
        asg.getInstances().forEach(instance -> members.put(instance.getInstanceId(), instance));
        refresh.getReplacements().removeIf(replacement -> {
            AsgInstance original = members.get(replacement.getOriginalInstanceId());
            if (original == null) {
                return false;
            }
            AsgInstance launched = members.get(replacement.getReplacementInstanceId());
            if (launched != null) {
                switch (launchedReplacements) {
                    case FINISH -> {
                        return false;
                    }
                    case LEAVE_TO_GROUP -> {
                        original.setReplacedBy(launched.getInstanceId());
                        return true;
                    }
                    case UNDO -> {
                        launched.setLifecycleState("Terminating");
                        original.setReplacedBy(null);
                    }
                }
            }
            // One whose replacement is launched first kept its state, and can have moved to standby since.
            if (!refresh.isLaunchBeforeTerminate() || "Terminating".equals(original.getLifecycleState())) {
                original.setLifecycleState(replacement.getOriginalLifecycleState() == null ? "InService"
                        : replacement.getOriginalLifecycleState());
            }
            return true;
        });
        return refresh.getReplacements().stream().anyMatch(replacement -> !replacement.isComplete());
    }

    /** What stopping a refresh does with a launched replacement whose original is still in the group. */
    private enum LaunchedReplacements {
        /** The refresh waits for it to take over. */
        FINISH,
        /** It takes over in the background, the refresh having stopped. */
        LEAVE_TO_GROUP,
        /** It goes, and the original stays. */
        UNDO
    }

    private static void restorePreviousLaunch(AutoScalingGroup asg, InstanceRefresh refresh) {
        InstanceRefreshLaunch previous = refresh.getPreviousLaunch();
        if (previous == null || !refresh.hasDesiredConfiguration()) {
            return;
        }
        asg.setLaunchConfigurationName(previous.launchConfigurationName());
        asg.setLaunchTemplateId(previous.launchTemplateId());
        asg.setLaunchTemplateName(previous.launchTemplateName());
        asg.setLaunchTemplateVersion(previous.launchTemplateVersion());
    }

    InstanceRefresh activeInstanceRefresh(AutoScalingGroup asg) {
        return instanceRefreshes.values().stream()
                .filter(refresh -> asg.getRegion().equals(refresh.getRegion()))
                .filter(refresh -> asg.getAutoScalingGroupName().equals(refresh.getAutoScalingGroupName()))
                .filter(refresh -> isActiveRefreshStatus(refresh.getStatus()))
                .findFirst().orElse(null);
    }

    void saveInstanceRefresh(InstanceRefresh refresh) {
        instanceRefreshes.put(instanceRefreshKey(refresh.getRegion(), refresh.getAutoScalingGroupName(),
                refresh.getInstanceRefreshId()), refresh);
    }

    public void completeInstanceRefreshIfSettled(String region, String asgName) {
        completeInstanceRefreshIfSettled(region, asgName, requireGroup(region, asgName));
    }

    private void completeInstanceRefreshIfSettled(String region, String asgName, AutoScalingGroup asg) {
        List<InstanceRefresh> activeRefreshes = instanceRefreshes.values().stream()
                .filter(r -> region.equals(r.getRegion()))
                .filter(r -> asgName.equals(r.getAutoScalingGroupName()))
                .filter(r -> isActiveRefreshStatus(r.getStatus()))
                .collect(Collectors.toList());
        for (InstanceRefresh refresh : activeRefreshes) {
            if (refresh.getReplacements() != null) {
                for (InstanceRefreshReplacement replacement : refresh.getReplacements()) {
                    if (refresh.isLaunchBeforeTerminate() && awaitsRetirement(asg, replacement)) {
                        continue;
                    }
                    if (asg.getInstances().stream().anyMatch(instance ->
                            instance.getInstanceId().equals(replacement.getReplacementInstanceId())
                                    && "InService".equals(instance.getLifecycleState()))) {
                        replacement.setPhase("Complete");
                    }
                }
            }
            int remaining = refresh.getReplacements() == null ? remainingInstancesToUpdate(asg)
                    : (int) refresh.getReplacements().stream()
                    .filter(replacement -> !replacement.isComplete())
                    .count();
            boolean cancelling = "Cancelling".equals(refresh.getStatus());
            // A cancelled refresh keeps the progress it had: what is left of it is not updated any more.
            if (!cancelling) {
                reportProgress(refresh, remaining);
            }
            if (remaining == 0) {
                if (cancelling) {
                    refresh.setStatus("Cancelled");
                } else {
                    refresh.setStatus("RollbackInProgress".equals(refresh.getStatus()) ? "RollbackSuccessful"
                            : "Successful");
                    refresh.setStatusReason("Instance refresh completed.");
                }
                refresh.setEndTime(clock.instant());
            }
            instanceRefreshes.put(instanceRefreshKey(region, asgName, refresh.getInstanceRefreshId()), refresh);
        }
    }

    /**
     * A refresh counts its instances down and its percentage up. A rollback keeps the count of the instances the
     * refresh never updated, and its percentage goes back down to zero.
     */
    private static void reportProgress(InstanceRefresh refresh, int remaining) {
        int total = refresh.getReplacements() == null ? remaining : refresh.getReplacements().size();
        if ("RollbackInProgress".equals(refresh.getStatus())) {
            refresh.setPercentageComplete(total == 0 ? 0
                    : refresh.getRollback().percentageComplete() * remaining / total);
            return;
        }
        refresh.setInstancesToUpdate(remaining);
        refresh.setPercentageComplete(remaining == 0 ? 100
                : Math.max(refresh.getPercentageComplete(), (total - remaining) * 100 / total));
    }

    public InstanceRefreshPage describeInstanceRefreshes(String region, String asgName, List<String> refreshIds,
                                                          Integer maxRecords, String nextToken) {
        requireGroup(region, asgName);
        int offset = parseNextToken(nextToken);
        int limit = maxRecords != null ? Math.min(Math.max(maxRecords, 1), 100) : 50;
        Set<String> requestedIds = refreshIds != null && !refreshIds.isEmpty()
                ? new HashSet<>(refreshIds) : null;
        List<InstanceRefresh> matches = instanceRefreshes.values().stream()
                .filter(r -> region.equals(r.getRegion()))
                .filter(r -> asgName.equals(r.getAutoScalingGroupName()))
                .filter(r -> requestedIds == null || requestedIds.contains(r.getInstanceRefreshId()))
                .sorted(Comparator.comparing(InstanceRefresh::getStartTime).reversed())
                .collect(Collectors.toList());
        if (offset > matches.size()) {
            throw new AwsException("InvalidNextToken", "The NextToken value is not valid.", 400);
        }
        int end = Math.min(offset + limit, matches.size());
        String followingToken = end < matches.size() ? String.valueOf(end) : null;
        return new InstanceRefreshPage(matches.subList(offset, end), followingToken);
    }

    // ── Load balancer attachment ───────────────────────────────────────────────

    public void attachLoadBalancerTargetGroups(String region, String name, List<String> tgArns) {
        changeAttachments(region, name, asg -> {
            for (String arn : tgArns) {
                if (!asg.getTargetGroupARNs().contains(arn)) {
                    asg.getTargetGroupARNs().add(arn);
                }
            }
        });
    }

    public void detachLoadBalancerTargetGroups(String region, String name, List<String> tgArns) {
        changeAttachments(region, name, asg -> asg.getTargetGroupARNs().removeAll(tgArns));
    }

    public List<String> describeLoadBalancerTargetGroups(String region, String name) {
        return requireGroup(region, name).getTargetGroupARNs();
    }

    // The group's load balancer names. A missing group describes as empty, as it did before paging was checked.
    public List<String> describeLoadBalancers(String region, String name, Integer maxRecords, String nextToken) {
        requireMaxRecordsForNextToken(maxRecords, nextToken);
        return describeAutoScalingGroups(region, List.of(name)).stream().findFirst()
                .map(AutoScalingGroup::getLoadBalancerNames).orElse(List.of());
    }

    // These two calls take no real page, so a NextToken is refused unless MaxRecords came with it.
    private static void requireMaxRecordsForNextToken(Integer maxRecords, String nextToken) {
        if (nextToken != null && maxRecords == null) {
            throw new AwsException("ValidationError", "Cannot specify NextToken without MaxRecords", 400);
        }
    }

    public void attachLoadBalancers(String region, String name, List<String> lbNames) {
        changeAttachments(region, name, asg -> {
            for (String lb : lbNames) {
                if (!asg.getLoadBalancerNames().contains(lb)) {
                    asg.getLoadBalancerNames().add(lb);
                }
            }
        });
    }

    public void detachLoadBalancers(String region, String name, List<String> lbNames) {
        changeAttachments(region, name, asg -> asg.getLoadBalancerNames().removeAll(lbNames));
    }

    // ── Traffic sources ─────────────────────────────────────────────────────────────
    // AttachTrafficSources/DetachTrafficSources/DescribeTrafficSources is the modern,
    // unified ASG-to-load-balancer wiring API (elb, elbv2, vpc-lattice), which
    // aws_autoscaling_traffic_source_attachment uses instead of the older
    // AttachLoadBalancerTargetGroups. Like the target-group attachment above, each source is
    // stored with its type, and the group's instances join and leave an elbv2 source as they
    // do a target group attached the older way. Floci has no real health-checking loop, so
    // every attached traffic source is reported InService immediately.

    public record TrafficSourceIdentifier(String identifier, String type) {}

    public void attachTrafficSources(String region, String name, List<TrafficSourceIdentifier> sources) {
        changeAttachments(region, name, asg -> {
            for (TrafficSourceIdentifier source : sources) {
                asg.getTrafficSourceTypeByIdentifier().put(source.identifier(),
                        source.type() != null ? source.type() : "elbv2");
            }
        });
    }

    public void detachTrafficSources(String region, String name, List<TrafficSourceIdentifier> sources) {
        changeAttachments(region, name, asg -> {
            for (TrafficSourceIdentifier source : sources) {
                asg.getTrafficSourceTypeByIdentifier().remove(source.identifier());
            }
        });
    }

    public Map<String, String> describeTrafficSources(String region, String name, String trafficSourceType) {
        return describeTrafficSources(region, name, trafficSourceType, null, null);
    }

    public Map<String, String> describeTrafficSources(String region, String name, String trafficSourceType,
                                                      Integer maxRecords, String nextToken) {
        requireMaxRecordsForNextToken(maxRecords, nextToken);
        Map<String, String> all = requireGroup(region, name).getTrafficSourceTypeByIdentifier();
        if (trafficSourceType == null || trafficSourceType.isBlank()) {
            return all;
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        all.forEach((identifier, type) -> {
            if (trafficSourceType.equals(type)) {
                filtered.put(identifier, type);
            }
        });
        return filtered;
    }

    /** The target groups attached to {@code asg}: as target groups, and as {@code elbv2} traffic sources. */
    static Set<String> attachedTargetGroups(AutoScalingGroup asg) {
        return attached(asg.getTargetGroupARNs(), asg, "elbv2");
    }

    /** The Classic Load Balancers attached to {@code asg}: by name, and as {@code elb} traffic sources. */
    static Set<String> attachedClassicLoadBalancers(AutoScalingGroup asg) {
        return attached(asg.getLoadBalancerNames(), asg, "elb");
    }

    private static Set<String> attached(List<String> listed, AutoScalingGroup asg, String sourceType) {
        Set<String> attached = new LinkedHashSet<>(listed);
        asg.getTrafficSourceTypeByIdentifier().forEach((identifier, type) -> {
            if (sourceType.equals(type)) {
                attached.add(identifier);
            }
        });
        return attached;
    }

    // ── EKS managed node groups ────────────────────────────────────────────────
    // EKS keeps a group for each managed node group, under the name DescribeNodegroup reports. Floci runs one node
    // per cluster, which all of the cluster's node groups share, so their groups all hold that node, and the
    // reconciler leaves them alone. The reconciler registers other groups' members with their target groups and
    // Classic Load Balancers as they come into service; these groups' members are registered and deregistered here,
    // as those are attached and detached.

    /**
     * Creates the group EKS keeps for a managed node group, unless a group of that name exists. It has no launch
     * source: its instances are added with {@link #addEksManagedInstance}. Its zones are those of the subnets EC2
     * knows, since CreateNodegroup does not check its subnets.
     */
    public void createEksManagedGroup(String region, String name, int minSize, int maxSize, int desiredCapacity,
                                      List<String> subnetIds, Map<String, String> tags) {
        String key = asgKey(region, name);
        synchronized (lockFor(key)) {
            if (groups.containsKey(key)) {
                return;
            }
            Map<String, Boolean> propagateAtLaunch = new LinkedHashMap<>();
            tags.keySet().forEach(tagKey -> propagateAtLaunch.put(tagKey, true));
            AutoScalingGroup asg = newGroup(region, name, minSize, maxSize, desiredCapacity,
                    subnetZones(region, subnetIds).values().stream().distinct().toList(), subnetIds, null,
                    tags, propagateAtLaunch);
            asg.setEksManaged(true);
            groups.put(key, asg);
        }
    }

    /**
     * Gives the EKS group {@code name} the sizes its node group was updated to. They are only what the group reports:
     * the cluster's one node stays its instance. Does nothing when there is no EKS group of that name.
     */
    public void resizeEksManagedGroup(String region, String name, int minSize, int maxSize, int desiredCapacity) {
        String key = asgKey(region, name);
        synchronized (lockFor(region)) {
            synchronized (lockFor(key)) {
                AutoScalingGroup asg = groups.get(key);
                if (asg == null || !asg.isEksManaged()) {
                    return;
                }
                asg.setMinSize(minSize);
                asg.setMaxSize(maxSize);
                asg.setDesiredCapacity(desiredCapacity);
                groups.put(key, asg);
            }
        }
    }

    /**
     * Puts {@code instance} in service in the EKS group {@code name}, unless it is a member already, and registers
     * it with the group's target groups and Classic Load Balancers. Does nothing when there is no EKS group of that
     * name.
     */
    public void addEksManagedInstance(String region, String name, Instance instance) {
        String key = asgKey(region, name);
        synchronized (lockFor(region)) {
            synchronized (lockFor(key)) {
                AutoScalingGroup asg = groups.get(key);
                if (asg == null || !asg.isEksManaged() || containsInstance(asg, instance.getInstanceId())) {
                    return;
                }
                AsgInstance member = new AsgInstance();
                member.setInstanceId(instance.getInstanceId());
                member.setLifecycleState("InService");
                member.setHealthStatus("Healthy");
                member.setAvailabilityZone(instance.getPlacement() != null
                        ? instance.getPlacement().getAvailabilityZone() : null);
                member.setInstanceType(instance.getInstanceType());
                asg.getInstances().add(member);
                groups.put(key, asg);
                registerWithTargetGroups(elbV2Service, asg, attachedTargetGroups(asg), member.getInstanceId(),
                        false);
                registerWithClassicLoadBalancers(elbClassicService, asg, attachedClassicLoadBalancers(asg),
                        List.of(member.getInstanceId()), false);
            }
        }
    }

    /**
     * Deletes the EKS group {@code name}, if there is one, as {@link #deleteAutoScalingGroup} deletes it: its
     * instance, which EKS owns, is not terminated, and leaves the group's target groups and Classic Load Balancers
     * except those another group holding it has attached. Does nothing when there is no EKS group of that name, or
     * another deletion was faster.
     */
    public void deleteEksManagedGroup(String region, String name) {
        AutoScalingGroup asked = groups.get(asgKey(region, name));
        if (asked != null && asked.isEksManaged()) {
            beginDeletion(region, asked, true);
        }
    }

    /**
     * Applies {@code change} to the target groups, Classic Load Balancers and traffic sources attached to the group
     * {@code name}, and stores it. The group's members are deregistered from the target groups and Classic Load
     * Balancers the change detached, and its in-service members registered with those it attached, as AWS does, all
     * under the Region's lock and then the group's, in the order {@code attachInstances} and the changes to an EKS
     * group's members take them. An instance an EKS group shares with another group stays in a target group or
     * Classic Load Balancer that other group still has attached.
     */
    private void changeAttachments(String region, String name, Consumer<AutoScalingGroup> change) {
        String key = asgKey(region, name);
        synchronized (lockFor(region)) {
            synchronized (lockFor(key)) {
                AutoScalingGroup current = requireGroup(region, name);
                refuseWhileBeingDeleted(current);
                List<String> targetGroupsBefore = new ArrayList<>(current.getTargetGroupARNs());
                List<String> loadBalancersBefore = new ArrayList<>(current.getLoadBalancerNames());
                Map<String, String> trafficSourcesBefore = new LinkedHashMap<>(current.getTrafficSourceTypeByIdentifier());
                Set<String> attachedBefore = attachedTargetGroups(current);
                Set<String> classicBefore = attachedClassicLoadBalancers(current);
                change.accept(current);
                Set<String> attached = attachedTargetGroups(current);
                Set<String> detached = new LinkedHashSet<>(attachedBefore);
                detached.removeAll(attached);
                attached.removeAll(attachedBefore);
                Set<String> classicAttached = attachedClassicLoadBalancers(current);
                Set<String> classicDetached = new LinkedHashSet<>(classicBefore);
                classicDetached.removeAll(classicAttached);
                classicAttached.removeAll(classicBefore);
                List<String> members = memberIds(current);
                List<String> inService = current.getInstances().stream()
                        .filter(member -> "InService".equals(member.getLifecycleState()))
                        .map(AsgInstance::getInstanceId).filter(Objects::nonNull).toList();
                // The members leave the target groups and Classic Load Balancers the change detached before the change
                // is stored, one load balancer at a time. When one refuses, the in-service members rejoin those they
                // had already left and the group keeps them all attached, as it was, so the detach can be sent again.
                // An ordinary group's instances are its own, so they leave every one it detached.
                List<Runnable> rejoin = new ArrayList<>();
                try {
                    for (String targetGroup : detached) {
                        if (current.isEksManaged()) {
                            deregisterFromUnsharedTargetGroups(current, members, Set.of(targetGroup));
                        } else if (!members.isEmpty()) {
                            deregisterFromTargetGroups(elbV2Service, current, List.of(targetGroup), members);
                        }
                        rejoin.add(() -> registerWithTargetGroups(elbV2Service, current, List.of(targetGroup),
                                inService, false));
                    }
                    for (String loadBalancer : classicDetached) {
                        if (current.isEksManaged()) {
                            deregisterFromUnsharedClassicLoadBalancers(current, members, Set.of(loadBalancer));
                        } else {
                            deregisterFromClassicLoadBalancers(elbClassicService, current, List.of(loadBalancer),
                                    members);
                        }
                        rejoin.add(() -> registerWithClassicLoadBalancers(elbClassicService, current,
                                List.of(loadBalancer), inService, false));
                    }
                } catch (RuntimeException e) {
                    rejoin.forEach(Runnable::run);
                    current.setTargetGroupARNs(targetGroupsBefore);
                    current.setLoadBalancerNames(loadBalancersBefore);
                    current.setTrafficSourceTypeByIdentifier(trafficSourcesBefore);
                    throw e;
                }
                groups.put(key, current);
                registerWithTargetGroups(elbV2Service, current, attached, inService, false);
                registerWithClassicLoadBalancers(elbClassicService, current, classicAttached, inService, false);
                requestReconciliation(current);
            }
        }
    }

    /**
     * Runs {@code body} holding the Region's lock when {@code name} is an EKS group, so it takes that lock before
     * the group's own, as every change to an EKS group's members or target groups does.
     */
    private void withRegionLockForEksGroup(String region, String name, Runnable body) {
        AutoScalingGroup asg = groups.get(asgKey(region, name));
        if (asg == null || !asg.isEksManaged()) {
            body.run();
            return;
        }
        synchronized (lockFor(region)) {
            body.run();
        }
    }

    private static List<String> memberIds(AutoScalingGroup asg) {
        return asg.getInstances().stream().map(AsgInstance::getInstanceId).filter(Objects::nonNull).toList();
    }

    /**
     * Deregisters each of {@code instanceIds}, members of {@code asg}, from those of {@code targetGroupArns} that no
     * other group holding the instance has attached: the groups of a cluster's node groups share its node. Called
     * holding the Region's lock and the group's, so no other group gains or loses the instance or a target group
     * meanwhile, and the other groups' members are read under their own locks.
     */
    private void deregisterFromUnsharedTargetGroups(AutoScalingGroup asg, List<String> instanceIds,
                                                    Set<String> targetGroupArns) {
        forEachUnshared(asg, instanceIds, targetGroupArns, AutoScalingService::attachedTargetGroups,
                (instanceId, leaving) -> deregisterFromTargetGroups(elbV2Service, asg, leaving, List.of(instanceId)));
    }

    /** As {@link #deregisterFromUnsharedTargetGroups}, from Classic Load Balancers. */
    private void deregisterFromUnsharedClassicLoadBalancers(AutoScalingGroup asg, List<String> instanceIds,
                                                            Set<String> loadBalancerNames) {
        forEachUnshared(asg, instanceIds, loadBalancerNames, AutoScalingService::attachedClassicLoadBalancers,
                (instanceId, leaving) -> deregisterFromClassicLoadBalancers(elbClassicService, asg, leaving,
                        List.of(instanceId)));
    }

    /**
     * Calls {@code deregister} for each of {@code instanceIds} with those of {@code loadBalancers} that no other group
     * holding the instance has attached, as {@code attachedOf} reads a group's.
     */
    private void forEachUnshared(AutoScalingGroup asg, List<String> instanceIds, Set<String> loadBalancers,
                                 Function<AutoScalingGroup, Set<String>> attachedOf,
                                 BiConsumer<String, Set<String>> deregister) {
        if (loadBalancers.isEmpty()) {
            return;
        }
        for (String instanceId : instanceIds) {
            Set<String> leaving = new LinkedHashSet<>(loadBalancers);
            forEachGroupInRegion(asg.getRegion(), other -> {
                if (!asg.getAutoScalingGroupName().equals(other.getAutoScalingGroupName())
                        && containsInstance(other, instanceId)) {
                    leaving.removeAll(attachedOf.apply(other));
                }
            });
            if (!leaving.isEmpty()) {
                deregister.accept(instanceId, leaving);
            }
        }
    }

    // ── Lifecycle hooks ────────────────────────────────────────────────────────

    public void putLifecycleHook(String region, String asgName, String hookName,
                                  String transition, String notificationTargetArn,
                                  String roleArn, String notificationMetadata,
                                  Integer heartbeatTimeout, String defaultResult) {
        // AWS publishes a test notification to the target before it stores the hook, so a target or role that
        // fails stores nothing. It is sent outside the group's lock, which delivery to SNS or SQS must not hold,
        // so only a hook with a target to send to is stored in a second step.
        String groupArn = null;
        String testedTarget = null;
        String testedRole = null;
        synchronized (lockFor(asgKey(region, asgName))) {
            LifecycleHook current = validatedLifecycleHook(region, asgName, hookName, transition,
                    heartbeatTimeout, defaultResult);
            if (lifecycleNotifier != null && (notificationTargetArn != null || roleArn != null)) {
                testedTarget = notificationTargetArn != null
                        ? notificationTargetArn : current.getNotificationTargetArn();
                testedRole = roleArn != null ? roleArn : current.getRoleArn();
                groupArn = requireGroup(region, asgName).getAutoScalingGroupArn();
            }
            if (!AutoScalingLifecycleNotifier.delivers(testedTarget)) {
                storeLifecycleHook(region, asgName, hookName, current, transition, notificationTargetArn, roleArn,
                        notificationMetadata, heartbeatTimeout, defaultResult);
                return;
            }
        }
        lifecycleNotifier.testNotification(groupArn, asgName, testedTarget, testedRole);
        synchronized (lockFor(asgKey(region, asgName))) {
            LifecycleHook hook = validatedLifecycleHook(region, asgName, hookName, transition,
                    heartbeatTimeout, defaultResult);
            storeLifecycleHook(region, asgName, hookName, hook, transition, notificationTargetArn, roleArn,
                    notificationMetadata, heartbeatTimeout, defaultResult);
        }
    }

    /** Gives a group the hook as it was {@code before} an update. The target gets no test notification again. */
    public void restoreLifecycleHook(String region, LifecycleHook before) {
        String asgName = before.getAutoScalingGroupName();
        synchronized (lockFor(asgKey(region, asgName))) {
            requireGroup(region, asgName);
            hooks.put(hookKey(region, asgName, before.getLifecycleHookName()), before);
        }
    }

    private void storeLifecycleHook(String region, String asgName, String hookName, LifecycleHook hook,
                                    String transition, String notificationTargetArn, String roleArn,
                                    String notificationMetadata, Integer heartbeatTimeout, String defaultResult) {
        hook.setLifecycleHookName(hookName);
        hook.setAutoScalingGroupName(asgName);
        if (transition != null) { hook.setLifecycleTransition(transition); }
        // An empty string removes the target, as the PutLifecycleHook reference describes.
        if (notificationTargetArn != null) {
            hook.setNotificationTargetArn(notificationTargetArn.isEmpty() ? null : notificationTargetArn);
        }
        if (roleArn != null) { hook.setRoleArn(roleArn); }
        if (notificationMetadata != null) { hook.setNotificationMetadata(notificationMetadata); }
        if (heartbeatTimeout != null) { hook.setHeartbeatTimeout(heartbeatTimeout); }
        if (defaultResult != null) { hook.setDefaultResult(defaultResult); }
        hook.setGlobalTimeout(Math.min(172800, hook.getHeartbeatTimeout() * 100));
        hooks.put(hookKey(region, asgName, hookName), hook);
    }

    /** The stored hook {@code hookName} names, or a new one, once the group exists and the request is valid. */
    private LifecycleHook validatedLifecycleHook(String region, String asgName, String hookName,
                                                 String transition, Integer heartbeatTimeout, String defaultResult) {
        requireGroup(region, asgName);
        validateLifecycleHookName(hookName);
        if (heartbeatTimeout != null && (heartbeatTimeout < 30 || heartbeatTimeout > 7200)) {
            throw new AwsException("ValidationError", "HeartbeatTimeout must be between 30 and 7200 seconds", 400);
        }
        if (defaultResult != null && !Set.of("CONTINUE", "ABANDON").contains(defaultResult)) {
            throw new AwsException("ValidationError", "DefaultResult must be CONTINUE or ABANDON", 400);
        }
        LifecycleHook hook = hooks.getOrDefault(hookKey(region, asgName, hookName), new LifecycleHook());
        if (transition != null && !Set.of("autoscaling:EC2_INSTANCE_LAUNCHING",
                "autoscaling:EC2_INSTANCE_TERMINATING").contains(transition)) {
            throw new AwsException("ValidationError", "Invalid LifecycleTransition", 400);
        }
        if (transition == null && hook.getLifecycleTransition() == null) {
            throw new AwsException("ValidationError", "LifecycleTransition is required for a new hook", 400);
        }
        return hook;
    }

    public void deleteLifecycleHook(String region, String asgName, String hookName) {
        validateLifecycleHookName(hookName);
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup group = requireGroup(region, asgName);
            for (AsgInstance instance : group.getInstances()) {
                LaunchLifecycleAction action = instance.getLaunchLifecycleActions().get(hookName);
                if ("Pending:Wait".equals(instance.getLifecycleState()) && action != null && action.result() == null) {
                    instance.getLaunchLifecycleActions().put(hookName,
                            action.complete("ABANDON", "Lifecycle hook deleted"));
                }
            }
            hooks.remove(hookKey(region, asgName, hookName));
            settleLaunchLifecycleActions(group, clock.instant());
            saveAutoScalingGroupIfPresent(group);
            requestReconciliation(group);
        }
    }

    /**
     * Deletes every hook with this name in the region, whichever group owns it. Callers that only
     * hold the hook name use this — the CloudFormation delete path is keyed by physical id, and a
     * lifecycle hook's physical id is its name, not its group.
     */
    public void deleteLifecycleHookByName(String region, String hookName) {
        if (hookName == null) {
            return;
        }
        // The physical id was only ever assigned from a name that already passed this check
        // (see putLifecycleHook), so this call for parity with deleteLifecycleHook should never
        // reject a hook created through the normal path — it exists to fail loudly, not silently
        // no-op, if a corrupted or hand-authored physical id ever reaches this delete path.
        validateLifecycleHookName(hookName);
        record HookLocation(String region, String groupName) {}
        List<HookLocation> selected = new ArrayList<>();
        for (Map.Entry<String, LifecycleHook> entry : hooks.entrySet()) {
            LifecycleHook hook = entry.getValue();
            if (hook == null || !hookName.equals(hook.getLifecycleHookName())) {
                continue;
            }
            if (region != null && !entry.getKey().startsWith(region + "::")) {
                continue;
            }
            selected.add(new HookLocation(entry.getKey().substring(0, entry.getKey().indexOf("::")),
                    hook.getAutoScalingGroupName()));
        }
        for (HookLocation hook : selected) {
            deleteLifecycleHook(hook.region(), hook.groupName(), hookName);
        }
    }

    public List<LifecycleHook> describeLifecycleHooks(String region, String asgName, List<String> hookNames) {
        requireGroup(region, asgName);
        List<LifecycleHook> result = hooks.entrySet().stream()
                .filter(e -> e.getKey().startsWith(region + "::")
                        && asgName.equals(e.getValue().getAutoScalingGroupName()))
                .map(Map.Entry::getValue)
                .collect(Collectors.toList());
        if (hookNames != null && !hookNames.isEmpty()) {
            Set<String> names = new HashSet<>(hookNames);
            result = result.stream().filter(h -> names.contains(h.getLifecycleHookName())).collect(Collectors.toList());
        }
        return result;
    }

    public void completeLifecycleAction(String region, String asgName, String hookName,
                                         String instanceId, String actionResult, String token) {
        if (actionResult == null || !Set.of("CONTINUE", "ABANDON").contains(actionResult)) {
            throw new AwsException("ValidationError", "LifecycleActionResult must be CONTINUE or ABANDON", 400);
        }
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup group = requireGroup(region, asgName);
            AsgInstance instance = findLaunchLifecycleAction(group, hookName, instanceId, token, clock.instant());
            LaunchLifecycleAction action = instance.getLaunchLifecycleActions().get(hookName);
            instance.getLaunchLifecycleActions().put(hookName,
                    action.complete(actionResult, "Lifecycle action completed"));
            settleLaunchLifecycleActions(group, clock.instant());
            saveAutoScalingGroupIfPresent(group);
            requestReconciliation(group);
        }
    }

    public void recordLifecycleActionHeartbeat(String region, String asgName, String hookName,
                                                String instanceId, String token) {
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup group = requireGroup(region, asgName);
            Instant now = clock.instant();
            AsgInstance instance = findLaunchLifecycleAction(group, hookName, instanceId, token, now);
            LaunchLifecycleAction action = instance.getLaunchLifecycleActions().get(hookName);
            instance.getLaunchLifecycleActions().put(hookName, action.heartbeat(now));
            saveAutoScalingGroupIfPresent(group);
        }
    }

    public record LaunchInstance(String instanceId, String lifecycleState, LaunchLifecycleAction action) {}

    /** A managed deployment observes immutable actions under the same lock that completes them. */
    public List<LaunchInstance> launchInstances(String region, String asgName, String hookName) {
        synchronized (lockFor(asgKey(region, asgName))) {
            AutoScalingGroup group = groups.get(asgKey(region, asgName));
            if (group == null) {
                return List.of();
            }
            List<LaunchInstance> instances = new ArrayList<>();
            for (AsgInstance instance : group.getInstances()) {
                LaunchLifecycleAction action = instance.getLaunchLifecycleActions().get(hookName);
                if (action != null) {
                    instances.add(new LaunchInstance(instance.getInstanceId(), instance.getLifecycleState(), action));
                }
            }
            return List.copyOf(instances);
        }
    }

    private AsgInstance findLaunchLifecycleAction(AutoScalingGroup group, String hookName,
                                                   String instanceId, String token, Instant now) {
        validateLifecycleHookName(hookName);
        if (token != null) {
            validateLifecycleActionToken(token);
        }
        if ((token == null || token.isBlank()) && (instanceId == null || instanceId.isBlank())) {
            throw new AwsException("ValidationError", "Specify LifecycleActionToken or InstanceId", 400);
        }
        for (AsgInstance instance : group.getInstances()) {
            if (!"Pending:Wait".equals(instance.getLifecycleState())
                    || (instanceId != null && !instanceId.equals(instance.getInstanceId()))) {
                continue;
            }
            LaunchLifecycleAction action = instance.getLaunchLifecycleActions().get(hookName);
            if (action != null && action.result() == null && !action.expired(now)
                    && (token == null || token.equals(action.token()))) {
                return instance;
            }
        }
        throw new AwsException("ValidationError", "No active Lifecycle Action found for the supplied hook and instance", 400);
    }

    /** Called under the group lock before a newly running instance can register with a load balancer. */
    boolean beginLaunchLifecycleActions(AutoScalingGroup group, AsgInstance instance, Instant now) {
        List<LifecycleHook> launching = describeLifecycleHooks(
                group.getRegion(), group.getAutoScalingGroupName(), null).stream()
                .filter(hook -> "autoscaling:EC2_INSTANCE_LAUNCHING".equals(hook.getLifecycleTransition()))
                .toList();
        if (launching.isEmpty()) {
            return false;
        }
        for (LifecycleHook hook : launching) {
            instance.getLaunchLifecycleActions().put(hook.getLifecycleHookName(),
                    LaunchLifecycleAction.start(hook, now));
        }
        instance.setLifecycleState("Pending:Wait");
        for (LifecycleHook hook : launching) {
            announceLaunchLifecycleAction(group, instance, hook, now);
        }
        return true;
    }

    /** Queues, without blocking, the target message and the event a launching hook sends once its instance waits. */
    private void announceLaunchLifecycleAction(AutoScalingGroup group, AsgInstance instance, LifecycleHook hook,
                                               Instant now) {
        String token = instance.getLaunchLifecycleActions().get(hook.getLifecycleHookName()).token();
        if (eventPublisher != null) {
            eventPublisher.launchLifecycleAction(group, hook, instance.getInstanceId(), token, now);
        }
        if (lifecycleNotifier != null) {
            lifecycleNotifier.launching(group, hook, instance.getInstanceId(), token, now);
        }
    }

    /** Resolve all hooks for each waiting instance; a single abandonment prevents admission. */
    void settleLaunchLifecycleActions(AutoScalingGroup group, Instant now) {
        boolean changed = false;
        for (AsgInstance instance : group.getInstances()) {
            if (!"Pending:Wait".equals(instance.getLifecycleState())
                    || instance.getLaunchLifecycleActions().isEmpty()) {
                continue;
            }
            changed |= instance.getLaunchLifecycleActions().values().stream()
                    .anyMatch(action -> action.result() == null && action.expired(now));
            instance.getLaunchLifecycleActions().replaceAll((name, action) ->
                    action.result() == null && action.expired(now)
                            ? action.complete(action.defaultResult(), "Heartbeat Timeout") : action);
            LaunchLifecycleAction abandoned = instance.getLaunchLifecycleActions().values().stream()
                    .filter(action -> "ABANDON".equals(action.result())).findFirst().orElse(null);
            if (abandoned != null) {
                changed = true;
                instance.setLifecycleState("Terminating");
                instance.setScaleInTermination(false);
                recordActivity(group.getRegion(), group.getAutoScalingGroupName(),
                        "Launching a new EC2 instance: " + instance.getInstanceId(),
                        "Lifecycle Action with token " + abandoned.token() + " was abandoned: " + abandoned.reason(),
                        "Failed");
            } else if (instance.getLaunchLifecycleActions().values().stream()
                    .allMatch(action -> "CONTINUE".equals(action.result()))) {
                changed = true;
                instance.setLifecycleState("Pending:Proceed");
            }
        }
        if (changed) {
            saveAutoScalingGroupIfPresent(group);
        }
    }

    /** LifecycleHookName pattern/length from the Auto Scaling model (autoscaling/2011-01-01/service-2.json). */
    private static final Pattern LIFECYCLE_HOOK_NAME_PATTERN =
            Pattern.compile("^[A-Za-z0-9\\-_/]+$");

    private static void validateLifecycleHookName(String hookName) {
        if (hookName == null) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notNull("lifecycleHookName"));
        }
        if (hookName.length() > 255) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + hookName
                            + "' at 'lifecycleHookName' failed to satisfy constraint: Member must have length "
                            + "less than or equal to 255");
        }
        if (!LIFECYCLE_HOOK_NAME_PATTERN.matcher(hookName).matches()) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + hookName
                            + "' at 'lifecycleHookName' failed to satisfy constraint: Member must satisfy "
                            + "regular expression pattern: [A-Za-z0-9\\-_/]+");
        }
    }

    /** LifecycleActionToken is modeled as a fixed 36-character token (autoscaling/2011-01-01/service-2.json). */
    private static void validateLifecycleActionToken(String token) {
        if (token == null || token.length() != 36) {
            throw SmithyValidationErrors.validationError(
                    "Value at 'lifecycleActionToken' failed to satisfy constraint: "
                            + "Member must have length equal to 36");
        }
    }

    // ── Scaling policies ───────────────────────────────────────────────────────

    private static final String SIMPLE_SCALING = "SimpleScaling";
    private static final String PREDICTIVE_SCALING = "PredictiveScaling";
    private static final ObjectReader PREDICTIVE_CONFIGURATION = JacksonConfig.jsonMapper()
            .readerFor(PredictiveScalingConfiguration.class)
            .without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final List<String> ADJUSTMENT_TYPES = List.of(ScalingAdjustments.PERCENT_CHANGE_IN_CAPACITY,
            ScalingAdjustments.CHANGE_IN_CAPACITY, ScalingAdjustments.EXACT_CAPACITY);

    public ScalingPolicy putScalingPolicy(String region, String asgName, String policyName,
                                           String policyType, String adjustmentType,
                                           Integer scalingAdjustment, Integer cooldown,
                                           Integer estimatedInstanceWarmup,
                                           ScalingPolicy.TargetTrackingConfiguration targetTrackingConfiguration) {
        return putScalingPolicy(region, asgName, policyName, policyType, adjustmentType, scalingAdjustment, cooldown,
                estimatedInstanceWarmup, targetTrackingConfiguration, ScalingPolicy.Steps.NONE, null);
    }

    /**
     * PutScalingPolicy with the step, aggregation and predictive members. They replace what the policy
     * held, as every other member does: a put that leaves them out clears them.
     */
    public ScalingPolicy putScalingPolicy(String region, String asgName, String policyName,
                                           String policyType, String adjustmentType,
                                           Integer scalingAdjustment, Integer cooldown,
                                           Integer estimatedInstanceWarmup,
                                           ScalingPolicy.TargetTrackingConfiguration targetTrackingConfiguration,
                                           ScalingPolicy.Steps steps,
                                           PredictiveScalingConfiguration predictiveScaling) {
        validateScalingPolicy(steps);
        synchronized (lockFor(asgKey(region, asgName))) {
            requireGroup(region, asgName);
            String key = policyKey(region, asgName, policyName);
            synchronized (groupItemsLock) {
                // A policy is replaced whole, so an execution that has read the earlier one sees none of the new settings.
                ScalingPolicy earlier = policies.get(key);
                ScalingPolicy policy = new ScalingPolicy();
                policy.setPolicyArn(earlier != null ? earlier.getPolicyArn()
                        : groupItemArn(region, AutoScalingResourceType.SCALING_POLICY, asgName,
                                AutoScalingArnSegment.POLICY_NAME, policyName));
                policy.setPolicyName(policyName);
                policy.setAutoScalingGroupName(asgName);
                policy.setPolicyType(policyType != null ? policyType : SIMPLE_SCALING);
                policy.setAdjustmentType(adjustmentType);
                policy.setScalingAdjustment(scalingAdjustment);
                policy.setCooldown(cooldown);
                policy.setEstimatedInstanceWarmup(estimatedInstanceWarmup);
                policy.setTargetTrackingConfiguration(targetTrackingConfiguration);
                policy.setStepAdjustments(new ArrayList<>(steps.adjustments()));
                policy.setMinAdjustmentMagnitude(steps.minAdjustmentMagnitude());
                policy.setMetricAggregationType(steps.metricAggregationType());
                policy.setEnabled(!Boolean.FALSE.equals(steps.enabled()));
                if (predictiveScaling != null) {
                    policy.setPredictiveScalingConfiguration(withDefaults(predictiveScaling));
                    policy.setPredictiveSince(earlier != null && earlier.getPredictiveSince() != null
                            ? earlier.getPredictiveSince() : clock.instant());
                }
                policy.setRegion(region);
                policies.put(key, policy);
                return policy;
            }
        }
    }

    /**
     * Applies the adjustment of the policy {@code policyNameOrArn} names to its group's desired capacity, within the
     * group's sizes. {@code metricValue} and {@code breachThreshold} choose the step of a step policy.
     */
    public void executePolicy(String region, String asgName, String policyNameOrArn, boolean honorCooldown,
                              Double metricValue, Double breachThreshold) {
        if (asgName == null && !AwsArnUtils.isArn(policyNameOrArn)) {
            throw new AwsException("ValidationError",
                    "The AutoScaling Group name is required when specifying a policy by its name", 400);
        }
        if (asgName != null) {
            requireNamedGroup(region, asgName);
        }
        String groupName = requirePolicy(region, asgName, policyNameOrArn).getAutoScalingGroupName();
        String key = asgKey(region, groupName);
        synchronized (lockFor(key)) {
            AutoScalingGroup asg = requireNamedGroup(region, groupName);
            refuseForEksGroup(asg);
            ScalingPolicy policy = requirePolicy(region, groupName, policyNameOrArn);
            if (Boolean.FALSE.equals(policy.getEnabled())) {
                throw new AwsException("ValidationError", "Cannot execute a disabled policy. Enable the "
                        + policyNameOrArn + " policy and try again", 400);
            }
            requireKnownAdjustmentType(policy.getAdjustmentType());
            int current = asg.getDesiredCapacity();
            int adjusted = ScalingAdjustments.apply(policy.getAdjustmentType(),
                    policyAdjustment(policy, metricValue, breachThreshold), policy.getMinAdjustmentMagnitude(), current);
            Instant now = clock.instant();
            if (honorCooldown && SIMPLE_SCALING.equals(policy.getPolicyType()) && inCooldown(asg, now)) {
                throw new AwsException("ScalingActivityInProgress",
                        "Scaling activity is in progress and blocks the execution of this policy", 400);
            }
            int capacity = Math.max(asg.getMinSize(), Math.min(asg.getMaxSize(), adjusted));
            if (capacity == current) {
                return;
            }
            resize(asg, capacity, policy.getCooldown());
            asg.setCooldownStartedAt(now);
            groups.put(key, asg);
            requestReconciliation(asg);
            recordActivity(region, groupName, "Setting desired capacity to " + capacity + ".",
                    "At " + now + " a user request executed policy " + policy.getPolicyName()
                            + " changing the desired capacity from " + current + " to " + capacity + ".", "Successful");
        }
    }

    /**
     * Refuses an adjustment type AWS has none of, and a predictive configuration AWS doesn't take for a policy of the
     * type, each unless the policy has it already.
     */
    public void requireNewSettings(String region, String asgName, String policyName, String policyType,
                                   String adjustmentType, PredictiveScalingConfiguration predictive) {
        requireGroup(region, asgName);
        ScalingPolicy held = policies.get(policyKey(region, asgName, policyName));
        if (held == null || !Objects.equals(adjustmentType, held.getAdjustmentType())) {
            requireKnownAdjustmentType(adjustmentType);
        }
        boolean forecasts = PREDICTIVE_SCALING.equals(policyType);
        if (held == null || forecasts != PREDICTIVE_SCALING.equals(held.getPolicyType())
                || !Objects.equals(withDefaults(predictive), withDefaults(held.getPredictiveScalingConfiguration()))) {
            PredictiveScalingValidator.validate(forecasts, predictive, PredictiveScalingValidator.Api.EC2_AUTO_SCALING);
        }
    }

    /** The two members whose defaults AWS reports. That of SchedulingBufferTime it leaves out. */
    private static PredictiveScalingConfiguration withDefaults(PredictiveScalingConfiguration given) {
        return given == null ? null : new PredictiveScalingConfiguration(given.metricSpecifications(),
                Objects.requireNonNullElse(given.mode(), "ForecastOnly"), given.schedulingBufferTime(),
                Objects.requireNonNullElse(given.maxCapacityBreachBehavior(), "HonorMaxCapacity"),
                given.maxCapacityBuffer());
    }

    /**
     * Reads a {@code PredictiveScalingConfiguration} under the member names of the API, or null when there is none. A
     * member the API has none of, as the Period of a metric, is left out: a stack whose template has one goes on.
     */
    public static PredictiveScalingConfiguration predictiveScalingConfiguration(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        try {
            return PREDICTIVE_CONFIGURATION.readValue(node);
        } catch (JacksonException e) {
            LOG.debugv(e, "Unreadable predictive scaling configuration");
            throw new AwsException("ValidationError",
                    "PredictiveScalingConfiguration has a value of the wrong type.", 400);
        }
    }

    ScalingPolicy requirePredictivePolicy(String region, String asgName, String policyName) {
        requireNamedGroup(region, asgName);
        ScalingPolicy policy = policies.get(policyKey(region, asgName, policyName));
        if (policy == null) {
            throw new AwsException("ValidationError", "Policy " + policyName + " not found.", 400);
        }
        if (policy.getPredictiveScalingConfiguration() == null) {
            throw new AwsException("ValidationError",
                    "Policy " + policyName + " is not a predictive scaling policy.", 400);
        }
        // An earlier Floci took some configurations that no forecast can be made from.
        PredictiveScalingValidator.validate(true, policy.getPredictiveScalingConfiguration(),
                PredictiveScalingValidator.Api.EC2_AUTO_SCALING);
        return policy;
    }

    private static void requireKnownAdjustmentType(String adjustmentType) {
        if (adjustmentType != null && !ADJUSTMENT_TYPES.contains(adjustmentType)) {
            throw new AwsException("ValidationError",
                    "Valid adjustment types are: [" + String.join(", ", ADJUSTMENT_TYPES) + "].", 400);
        }
    }

    private ScalingPolicy requirePolicy(String region, String asgName, String policyNameOrArn) {
        return policies.values().stream()
                .filter(policy -> region.equals(policy.getRegion()))
                .filter(policy -> asgName == null || asgName.equals(policy.getAutoScalingGroupName()))
                .filter(policy -> policyNameOrArn.equals(policy.getPolicyArn())
                        || asgName != null && policyNameOrArn.equals(policy.getPolicyName()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ValidationError",
                        "Policy " + policyNameOrArn + " not found", 400));
    }

    /** What the policy scales by: the adjustment of a simple policy, or of the step of a step policy that matches. */
    private static int policyAdjustment(ScalingPolicy policy, Double metricValue, Double breachThreshold) {
        String type = policy.getPolicyType();
        boolean steps = "StepScaling".equals(type);
        if (!steps && !SIMPLE_SCALING.equals(type)) {
            throw new AwsException("ValidationError", "ExecutePolicy is not allowed for policy type " + type, 400);
        }
        if (steps && (metricValue == null || breachThreshold == null)) {
            throw new AwsException("ValidationError", (metricValue == null ? "Metric value" : "Breach threshold")
                    + " must be specified for policy type " + type, 400);
        }
        if (!steps && (metricValue != null || breachThreshold != null)) {
            throw new AwsException("ValidationError", (metricValue != null ? "MetricValue" : "BreachThreshold")
                    + " is not supported for scaling policies of type " + type + ".", 400);
        }
        Integer adjustment = policy.getScalingAdjustment();
        if (steps) {
            double delta = metricValue - breachThreshold;
            // At the threshold itself, a policy whose steps all end there or below it is one that scales in.
            boolean below = delta < 0 || delta == 0 && policy.getStepAdjustments().stream().allMatch(step ->
                    step.metricIntervalUpperBound() != null && step.metricIntervalUpperBound() <= 0);
            adjustment = ScalingAdjustments.matchingStep(policy.getStepAdjustments(),
                    ScalingPolicy.StepAdjustment::metricIntervalLowerBound,
                    ScalingPolicy.StepAdjustment::metricIntervalUpperBound, delta, below)
                    .orElseThrow(() -> new AwsException("ValidationError", "No StepAdjustment of the policy matches "
                            + "the metric value " + metricValue + " for the breach threshold " + breachThreshold + ".",
                            400))
                    .scalingAdjustment();
        }
        if (adjustment == null || policy.getAdjustmentType() == null) {
            throw new AwsException("ValidationError", "The scaling policy has no "
                    + (adjustment == null ? "ScalingAdjustment" : "AdjustmentType") + " to execute.", 400);
        }
        return adjustment;
    }

    /** The activity that ran sets how long the group waits, not the policy asking for the next one. */
    private static boolean inCooldown(AutoScalingGroup asg, Instant now) {
        return inCooldown(asg, asg.getPolicyCooldown() != null ? asg.getPolicyCooldown() : asg.getDefaultCooldown(),
                now);
    }

    private static boolean inCooldown(AutoScalingGroup asg, int cooldown, Instant now) {
        Instant started = asg.getCooldownStartedAt();
        return started != null && now.isBefore(started.plusSeconds(cooldown));
    }

    /**
     * Refuses policy members outside the Auto Scaling model before anything is stored: an aggregation
     * type of Minimum, Maximum or Average, and a scaling adjustment on every step. Every violation comes
     * in one {@code ValidationError}.
     */
    private static void validateScalingPolicy(ScalingPolicy.Steps steps) {
        List<String> violations = new ArrayList<>();
        if (steps.metricAggregationType() != null
                && !METRIC_AGGREGATION_TYPES.contains(steps.metricAggregationType())) {
            violations.add(SmithyValidationErrors.notInEnum(steps.metricAggregationType(),
                    "metricAggregationType", METRIC_AGGREGATION_TYPES));
        }
        for (int i = 0; i < steps.adjustments().size(); i++) {
            if (steps.adjustments().get(i).scalingAdjustment() == null) {
                violations.add(SmithyValidationErrors.notNull(
                        "stepAdjustments." + (i + 1) + ".member.scalingAdjustment"));
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    /**
     * Deletes the policy {@code policyNameOrArn} names: by ARN, or by name on the group {@code asgName}
     * (https://docs.aws.amazon.com/autoscaling/ec2/APIReference/API_DeletePolicy.html), in {@code region}.
     */
    public void deletePolicy(String region, String asgName, String policyNameOrArn) {
        synchronized (groupItemsLock) {
            policies.entrySet().removeIf(e -> {
                ScalingPolicy p = e.getValue();
                return region.equals(p.getRegion())
                        && (asgName == null || asgName.equals(p.getAutoScalingGroupName()))
                        && names(p, policyNameOrArn);
            });
        }
    }

    public List<ScalingPolicy> describePolicies(String region, String asgName, List<String> policyNames) {
        return policies.values().stream()
                .filter(p -> region.equals(p.getRegion()))
                .filter(p -> asgName == null || asgName.equals(p.getAutoScalingGroupName()))
                .filter(p -> policyNames == null || policyNames.isEmpty() || policyNames.contains(p.getPolicyName()))
                .collect(Collectors.toList());
    }

    // ── Scheduled actions ───────────────────────────────────────────────────
    // PutScheduledUpdateGroupAction/DescribeScheduledActions/DeleteScheduledAction -
    // aws_autoscaling_schedule's whole lifecycle. Floci has no cron scheduler to
    // actually run these, so - same "accept and remember" shape as scaling
    // policies above - this only needs to record and read back the schedule
    // definition itself; the AWS provider's own Read never expects a scheduled
    // action to have fired inside an emulator.

    private static final int MAX_SCHEDULED_ACTIONS = 125;
    private static final int MAX_BATCH = 50;
    private static final String SCHEDULED_ACTION_NOT_FOUND_MESSAGE = "Scheduled action name not found";
    private static final CronParser RECURRENCE =
            new CronParser(CronDefinitionBuilder.instanceDefinitionFor(CronType.UNIX));

    /** What a request asks of one scheduled action. */
    public record ScheduledActionRequest(String name, Instant startTime, Instant endTime, String recurrence,
                                         String timeZone, Integer minSize, Integer maxSize,
                                         Integer desiredCapacity) {
    }

    /** A feature the account turns on or off for all its groups. */
    record AccountSetting(String name, String value, String enforcementType) {
    }

    /** One action a batch could not write or delete. */
    public record FailedScheduledAction(String name, String errorCode, String errorMessage) {
    }

    public ScheduledAction putScheduledUpdateGroupAction(String region, String asgName, String actionName,
                                                           Instant startTime, Instant endTime, String recurrence,
                                                           String timeZone, Integer minSize, Integer maxSize,
                                                           Integer desiredCapacity) {
        ScheduledActionRequest request = new ScheduledActionRequest(actionName, startTime, endTime, recurrence,
                timeZone, minSize, maxSize, desiredCapacity);
        // The group's lock too, so a deletion of the group leaves no action behind.
        synchronized (lockFor(asgKey(region, asgName))) {
            refuseWhileBeingDeleted(requireScheduledGroup(region, asgName));
            requireValidSchedule(request);
            synchronized (groupItemsLock) {
                if (startsWithAnother(region, asgName, request)) {
                    throw new AwsException("AlreadyExists",
                            "Scheduled action with this scheduled start time already exists", 400);
                }
                requireScheduledActionLimit(region, asgName, actionName);
                return storeScheduledAction(region, asgName, request);
            }
        }
    }

    /**
     * Writes an action as the group had it, for the rollback of a stack's update. Another action the same update moved
     * to this one's start time may still have it, and moves back in its turn.
     */
    public void restoreScheduledAction(ScheduledAction earlier) {
        String region = earlier.getRegion();
        String asgName = earlier.getAutoScalingGroupName();
        synchronized (lockFor(asgKey(region, asgName))) {
            refuseWhileBeingDeleted(requireScheduledGroup(region, asgName));
            synchronized (groupItemsLock) {
                storeScheduledAction(region, asgName, new ScheduledActionRequest(earlier.getScheduledActionName(),
                        earlier.getStartTime(), earlier.getEndTime(), earlier.getRecurrence(), earlier.getTimeZone(),
                        earlier.getMinSize(), earlier.getMaxSize(), earlier.getDesiredCapacity()));
            }
        }
    }

    /** Writes each action it can. One that is refused, or shares its name with another, comes back as failed. */
    public List<FailedScheduledAction> batchPutScheduledUpdateGroupAction(String region, String asgName,
                                                                          List<ScheduledActionRequest> requests) {
        requireBatchSize(requests);
        Map<String, Long> named = requests.stream()
                .collect(Collectors.groupingBy(ScheduledActionRequest::name, Collectors.counting()));
        List<FailedScheduledAction> failed = new ArrayList<>();
        synchronized (lockFor(asgKey(region, asgName))) {
            refuseWhileBeingDeleted(requireScheduledGroup(region, asgName));
            synchronized (groupItemsLock) {
                for (ScheduledActionRequest request : requests) {
                    try {
                        if (named.get(request.name()) > 1) {
                            throw new AwsException("ValidationError", "Duplicate scheduled action name", 400);
                        }
                        requireValidSchedule(request);
                        if (startsWithAnother(region, asgName, request)) {
                            throw new AwsException("ValidationError",
                                    "A future action already exists with the same scheduled start time", 400);
                        }
                        requireScheduledActionLimit(region, asgName, request.name());
                        storeScheduledAction(region, asgName, request);
                    } catch (AwsException refused) {
                        failed.add(new FailedScheduledAction(request.name(), refused.getErrorCode(),
                                refused.getMessage()));
                    }
                }
            }
        }
        return failed;
    }

    /** Sets an account setting in {@code region}. AWS documents one, to be {@code enabled} or {@code disabled}. */
    void putAccountSetting(String region, String name, String value) {
        if (!LAUNCH_BEFORE_TERMINATE.equals(name)) {
            throw new AwsException("ValidationError", "The account setting " + name + " does not exist.", 400);
        }
        if (!"enabled".equals(value) && !"disabled".equals(value)) {
            throw new AwsException("ValidationError",
                    "The account setting " + name + " must be enabled or disabled.", 400);
        }
        accountSettings.put(accountSettingKey(region), value);
    }

    private String launchBeforeTerminate(String region) {
        return Objects.requireNonNullElse(accountSettings.get(accountSettingKey(region)), "disabled");
    }

    private static String accountSettingKey(String region) {
        return region + "::" + LAUNCH_BEFORE_TERMINATE;
    }

    /**
     * How many instances a group may have above its desired capacity while it replaces some, each launched before the
     * one it replaces is terminated, or 0 for a group that terminates first. The group's maintenance policy decides,
     * and without one the account setting, which stands for 100 to 110 percent.
     */
    int replacementSurplus(AutoScalingGroup asg) {
        InstanceMaintenancePolicy policy = asg.getInstanceMaintenancePolicy();
        if (policy != null && policy.getMinHealthyPercentage() != null) {
            return surplus(asg, policy.getMinHealthyPercentage(), policy.getMaxHealthyPercentage());
        }
        return "enabled".equals(launchBeforeTerminate(asg.getRegion())) ? surplus(asg, 100, 110) : 0;
    }

    /** As {@link #replacementSurplus}, for a refresh, whose own preferences come first. */
    int refreshSurplus(AutoScalingGroup asg, InstanceRefresh refresh) {
        Integer minHealthy = refresh.getMinHealthyPercentage();
        Integer maxHealthy = refresh.getMaxHealthyPercentage();
        if (minHealthy == null) {
            return replacementSurplus(asg);
        }
        // Set to 100 both, no instance could be replaced within them, so AWS goes above by one. A maximum left out
        // is the policy's, or else 100, and then the instance is terminated first.
        if (minHealthy == 100 && maxHealthy != null && maxHealthy == 100) {
            return 1;
        }
        InstanceMaintenancePolicy policy = asg.getInstanceMaintenancePolicy();
        if (maxHealthy == null && policy != null) {
            maxHealthy = policy.getMaxHealthyPercentage();
        }
        return surplus(asg, minHealthy, maxHealthy);
    }

    private static int surplus(AutoScalingGroup asg, int minHealthy, Integer maxHealthy) {
        return minHealthy < 100 || maxHealthy == null || maxHealthy <= 100 ? 0
                : (int) Math.max(1, asg.getDesiredCapacity() * (maxHealthy - 100L) / 100);
    }

    /** The account's settings in {@code region}: the one the user guide names, disabled until it is set. */
    PaginatedResult<AccountSetting> describeAccountSettings(String region, String name, Integer maxRecords,
                                                            String nextToken) {
        List<AccountSetting> settings = Stream.of(new AccountSetting(LAUNCH_BEFORE_TERMINATE,
                        launchBeforeTerminate(region), "none"))
                .filter(setting -> name == null || name.equals(setting.name()))
                .toList();
        return Pagination.paginate(settings, AccountSetting::name, checkMaxRecords(maxRecords), nextToken,
                "autoscaling-settings:" + region, AutoScalingService::invalidNextToken);
    }

    static AwsException invalidNextToken(String token) {
        return new AwsException("InvalidNextToken", "The token '" + token + "' is invalid", 400);
    }

    /** Deletes each action the group has. A name it does not have comes back as failed. */
    public List<FailedScheduledAction> batchDeleteScheduledAction(String region, String asgName,
                                                                  List<String> actionNames) {
        requireBatchSize(actionNames);
        requireScheduledGroup(region, asgName);
        List<FailedScheduledAction> failed = new ArrayList<>();
        synchronized (groupItemsLock) {
            for (String actionName : actionNames) {
                if (scheduledActions.remove(scheduledActionKey(region, asgName, actionName)) == null) {
                    failed.add(new FailedScheduledAction(actionName, "ValidationError",
                            SCHEDULED_ACTION_NOT_FOUND_MESSAGE));
                }
            }
        }
        return failed;
    }

    private static void requireBatchSize(List<?> actions) {
        if (actions.size() > MAX_BATCH) {
            throw new AwsException("ValidationError", "A batch can have at most " + MAX_BATCH
                    + " scheduled actions.", 400);
        }
    }

    private static void requireValidSchedule(ScheduledActionRequest request) {
        if (request.startTime() != null && request.endTime() != null
                && !request.endTime().isAfter(request.startTime())) {
            throw new AwsException("ValidationError", "Given end time must be after start time", 400);
        }
        if (notBlank(request.recurrence())) {
            try {
                RECURRENCE.parse(request.recurrence()).validate();
            } catch (IllegalArgumentException e) {
                throw new AwsException("ValidationError",
                        "Given recurrence string: " + request.recurrence() + " is invalid", 400);
            }
        }
        if (notBlank(request.timeZone()) && !ZoneId.getAvailableZoneIds().contains(request.timeZone())) {
            throw new AwsException("ValidationError", "Time zone specified does not conform to standardized time zones"
                    + " found in IANA Time Zone Database", 400);
        }
    }

    private boolean startsWithAnother(String region, String asgName, ScheduledActionRequest request) {
        return request.startTime() != null && describeScheduledActions(region, asgName, List.of()).stream()
                .anyMatch(action -> request.startTime().equals(action.getStartTime())
                        && !request.name().equals(action.getScheduledActionName()));
    }

    private void requireScheduledActionLimit(String region, String asgName, String actionName) {
        if (!scheduledActions.containsKey(scheduledActionKey(region, asgName, actionName))
                && describeScheduledActions(region, asgName, List.of()).size() >= MAX_SCHEDULED_ACTIONS) {
            throw new AwsException("LimitExceeded", "The maximum limit of " + MAX_SCHEDULED_ACTIONS
                    + " scheduled actions has been reached.", 400);
        }
    }

    private ScheduledAction storeScheduledAction(String region, String asgName, ScheduledActionRequest request) {
        String actionName = request.name();
        String key = scheduledActionKey(region, asgName, actionName);
        ScheduledAction action = scheduledActions.computeIfAbsent(key, k -> {
            ScheduledAction created = new ScheduledAction();
            created.setScheduledActionArn(groupItemArn(region, AutoScalingResourceType.SCHEDULED_UPDATE_GROUP_ACTION,
                    asgName, AutoScalingArnSegment.SCHEDULED_ACTION_NAME, actionName));
            return created;
        });
        action.setScheduledActionName(actionName);
        action.setAutoScalingGroupName(asgName);
        action.setStartTime(request.startTime());
        action.setEndTime(request.endTime());
        action.setRecurrence(request.recurrence());
        action.setTimeZone(request.timeZone());
        action.setMinSize(request.minSize());
        action.setMaxSize(request.maxSize());
        action.setDesiredCapacity(request.desiredCapacity());
        action.setRegion(region);
        scheduledActions.put(key, action);
        return action;
    }

    /**
     * The ARN of a group's scaling policy or scheduled action, a {@code type}: an id of its own, then the group's name
     * and its own under {@code nameKey}, as botocore's examples give them, such as
     * {@code scalingPolicy:2233f3d7-6290-403b-b632-93c553560106:autoScalingGroupName/my-auto-scaling-group:}
     * {@code policyName/ScaleIn}. It is minted once, when the policy or action is created, so an update keeps the ARN
     * an alarm or a stack names.
     */
    private String groupItemArn(String region, AutoScalingResourceType type, String asgName,
                                AutoScalingArnSegment nameKey, String name) {
        return AwsArnUtils.Arn.of("autoscaling", region, regionResolver.getAccountId(),
                type.prefix() + UUID.randomUUID() + AutoScalingArnSegment.AUTO_SCALING_GROUP_NAME.resource(asgName)
                        + nameKey.resource(name))
                .toString();
    }

    public void deleteScheduledAction(String region, String asgName, String actionName) {
        requireScheduledGroup(region, asgName);
        synchronized (groupItemsLock) {
            if (scheduledActions.remove(scheduledActionKey(region, asgName, actionName)) == null) {
                throw new AwsException("ValidationError", SCHEDULED_ACTION_NOT_FOUND_MESSAGE, 400);
            }
        }
    }

    public List<ScheduledAction> describeScheduledActions(String region, String asgName, List<String> actionNames) {
        return scheduledActions.values().stream()
                .filter(a -> region.equals(a.getRegion()))
                .filter(a -> asgName == null || asgName.equals(a.getAutoScalingGroupName()))
                .filter(a -> actionNames == null || actionNames.isEmpty() || actionNames.contains(a.getScheduledActionName()))
                .collect(Collectors.toList());
    }

    private static String scheduledActionKey(String region, String asgName, String actionName) {
        return region + "::" + asgName + "::" + actionName;
    }

    // ── Warm pools ──────────────────────────────────────────────────────────
    // PutWarmPool/DescribeWarmPool/DeleteWarmPool - aws_autoscaling_group's
    // warm_pool block. Verified directly against botocore's
    // autoscaling/2011-01-01/service-2.json wire model rather than docs prose:
    // PutWarmPoolType/DeleteWarmPoolType/DescribeWarmPoolType
    // and their *Answer response shapes, WarmPoolConfiguration, WarmPoolState,
    // InstanceReusePolicy. PutWarmPool is a full replace: MinSize's own shape
    // doc says "Defaults to 0 if not specified" and PoolState's says "Default is
    // Stopped" - an omitted field resets to that default, it does not carry the
    // prior value forward, which is why putWarmPool always rebuilds the
    // configuration from scratch rather than mutating the stored one in place.
    // MaxGroupPreparedCapacity has no default (absent unless set), and the shape
    // doc calls out -1 as the caller's own documented sentinel for "clear a
    // previously-set value" - not a real capacity, so it maps back to null and
    // is never rendered as -1.
    //
    // Floci has no scaling loop that actually launches pre-initialized instances
    // into the pool, so DescribeWarmPool's own Instances list is always empty
    // and WarmPoolConfiguration.Status ("PendingDelete") is never set - the
    // "accept and remember" shape scaling policies and scheduled actions above
    // already use for AWS features with no local reconciler. DeleteWarmPool
    // removes the stored configuration outright and is silently idempotent when
    // no warm pool exists, matching deletePolicy above rather than throwing.

    public WarmPoolConfiguration putWarmPool(String region, String asgName,
                                              Integer maxGroupPreparedCapacity,
                                              Integer minSize,
                                              String poolState,
                                              Boolean reuseOnScaleIn) {
        synchronized (lockFor(asgKey(region, asgName))) {
            refuseWhileBeingDeleted(requireGroup(region, asgName));
            WarmPoolConfiguration pool = new WarmPoolConfiguration();
            pool.setAutoScalingGroupName(asgName);
            pool.setRegion(region);
            // -1 is the wire model's own documented sentinel for "remove a
            // previously-set value" - not a literal capacity.
            pool.setMaxGroupPreparedCapacity(
                    maxGroupPreparedCapacity != null && maxGroupPreparedCapacity != -1
                            ? maxGroupPreparedCapacity : null);
            pool.setMinSize(minSize != null ? minSize : 0);
            pool.setPoolState(poolState != null && !poolState.isBlank() ? poolState : "Stopped");
            pool.setReuseOnScaleIn(Boolean.TRUE.equals(reuseOnScaleIn));
            warmPools.put(warmPoolKey(region, asgName), pool);
            return pool;
        }
    }

    public WarmPoolConfiguration describeWarmPool(String region, String asgName) {
        return warmPoolOf(requireGroup(region, asgName));
    }

    // For a caller that already holds the group: a listing still describes a group deleted since it was read.
    WarmPoolConfiguration warmPoolOf(AutoScalingGroup asg) {
        return warmPools.get(warmPoolKey(asg.getRegion(), asg.getAutoScalingGroupName()));
    }

    /** The stored group, or null when it was deleted since a listing read it. */
    AutoScalingGroup findGroup(String region, String name) {
        return groups.get(asgKey(region, name));
    }

    Optional<LaunchConfiguration> findLaunchConfiguration(String region, String name) {
        return Optional.ofNullable(launchConfigs.get(lcKey(region, name)));
    }

    /** The groups in the Region with a scaling policy of that name or ARN, as {@link #deletePolicy} reads it. */
    List<AutoScalingGroup> groupsWithPolicy(String region, String policyNameOrArn) {
        return policies.values().stream()
                .filter(policy -> region.equals(policy.getRegion()) && names(policy, policyNameOrArn))
                .map(policy -> findGroup(region, policy.getAutoScalingGroupName()))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private static boolean names(ScalingPolicy policy, String policyNameOrArn) {
        return policy.getPolicyName().equals(policyNameOrArn) || policy.getPolicyArn().equals(policyNameOrArn);
    }

    public void deleteWarmPool(String region, String asgName, boolean forceDelete) {
        requireGroup(region, asgName);
        warmPools.remove(warmPoolKey(region, asgName));
    }

    private static String warmPoolKey(String region, String asgName) {
        return region + "::" + asgName;
    }

    // ── Scaling activities ─────────────────────────────────────────────────────

    public List<ScalingActivity> describeScalingActivities(String region, String asgName) {
        return describeScalingActivities(region, asgName, List.of());
    }

    public List<ScalingActivity> describeScalingActivities(String region, String asgName, List<String> activityIds) {
        return describeScalingActivities(region, asgName, activityIds, null);
    }

    public List<ScalingActivity> describeScalingActivities(String region, String asgName, List<String> activityIds,
                                                           String nextToken) {
        rejectUnissuedToken(region, nextToken, "was");
        Set<String> requestedIds = activityIds == null ? Set.of() : new HashSet<>(activityIds);
        return activities.values().stream()
                .filter(a -> a.getRegion() == null || a.getRegion().equals(region))
                .filter(a -> asgName == null || asgName.equals(a.getAutoScalingGroupName()))
                .filter(a -> requestedIds.isEmpty() || requestedIds.contains(a.getActivityId()))
                .sorted(Comparator.comparing(ScalingActivity::getStartTime).reversed())
                .collect(Collectors.toList());
    }

    public ScalingActivity recordActivity(String region, String asgName, String description,
                                           String cause, String statusCode) {
        ScalingActivity activity = newActivity(region, asgName, description, cause, statusCode,
                "Successful".equals(statusCode) ? 100 : 0, clock.instant());
        activities.put(activity.getActivityId(), activity);
        return activity;
    }

    private static ScalingActivity newActivity(String region, String asgName, String description, String cause,
                                               String statusCode, int progress, Instant startTime) {
        ScalingActivity activity = new ScalingActivity();
        activity.setActivityId(UUID.randomUUID().toString());
        activity.setAutoScalingGroupName(asgName);
        activity.setRegion(region);
        activity.setDescription(description);
        activity.setCause(cause);
        activity.setStartTime(startTime);
        activity.setStatusCode(statusCode);
        activity.setProgress(progress);
        return activity;
    }

    private static ScalingActivity copyOf(ScalingActivity activity) {
        ScalingActivity copy = new ScalingActivity();
        copy.setActivityId(activity.getActivityId());
        copy.setAutoScalingGroupName(activity.getAutoScalingGroupName());
        copy.setRegion(activity.getRegion());
        copy.setDescription(activity.getDescription());
        copy.setCause(activity.getCause());
        copy.setStartTime(activity.getStartTime());
        copy.setEndTime(activity.getEndTime());
        copy.setStatusCode(activity.getStatusCode());
        copy.setStatusMessage(activity.getStatusMessage());
        copy.setProgress(activity.getProgress());
        return copy;
    }

    public void completeActivity(String activityId, String statusCode, String statusMessage) {
        ScalingActivity activity = activities.get(activityId);
        if (activity != null) {
            activity.setEndTime(clock.instant());
            activity.setStatusCode(statusCode);
            activity.setStatusMessage(statusMessage);
            activity.setProgress(100);
            activities.put(activityId, activity);
        }
    }

    public record InstanceRefreshPage(List<InstanceRefresh> instanceRefreshes, String nextToken) {}

    // ── Internal helpers ───────────────────────────────────────────────────────

    /** {@link #requireGroup} with the refusal AWS words for the notification operations. */
    AutoScalingGroup requireNamedGroup(String region, String name) {
        return requireGroup(region, name, "AutoScalingGroup name not found - " + name);
    }

    /** The refusal of the schedule operations, in which AWS leaves the name out. */
    private AutoScalingGroup requireScheduledGroup(String region, String name) {
        return requireGroup(region, name, "AutoScalingGroup name not found - null");
    }

    static String launchedGroupNotFound(String name) {
        return "AutoScalingGroup not found - No such Auto Scaling group: " + name;
    }

    AutoScalingGroup requireGroup(String region, String name, String refusal) {
        AutoScalingGroup asg = groups.get(asgKey(region, name));
        if (asg == null) {
            throw new AwsException("ValidationError", refusal, 400);
        }
        return asg;
    }

    AutoScalingGroup requireGroup(String region, String name) {
        return requireGroup(region, name, groupNotFoundMessage(name));
    }

    private static String groupNotFoundMessage(String name) {
        return "Auto Scaling group '" + name + "' not found.";
    }

    private static String lcKey(String region, String name) {
        return region + "::" + name;
    }

    static String asgKey(String region, String name) {
        return region + "::" + name;
    }

    private static String hookKey(String region, String asgName, String hookName) {
        return region + "::" + asgName + "::" + hookName;
    }

    private static String policyKey(String region, String asgName, String policyName) {
        return region + "::" + asgName + "::" + policyName;
    }

    private static void validateLaunchSource(String launchConfigName,
                                             String instanceId,
                                             String launchTemplateId,
                                             String launchTemplateName,
                                             String launchTemplateVersion,
                                             MixedInstancesPolicy mixedInstancesPolicy) {
        requireTemplateOfVersion(launchTemplateId, launchTemplateName, launchTemplateVersion);
        int sources = 0;
        if (launchConfigName != null) {
            sources++;
        }
        if (instanceId != null) {
            sources++;
        }
        if (launchTemplateId != null || launchTemplateName != null) {
            sources++;
        }
        if (mixedInstancesPolicy != null) {
            sources++;
        }
        if (sources > 1) {
            throw new AwsException("ValidationError",
                    "LaunchConfigurationName, LaunchTemplate, and MixedInstancesPolicy are mutually exclusive.", 400);
        }
        if (mixedInstancesPolicy != null && !hasUsableLaunchTemplate(mixedInstancesPolicy)) {
            throw new AwsException("ValidationError",
                    "A MixedInstancesPolicy must specify a LaunchTemplate with a LaunchTemplateId "
                            + "or LaunchTemplateName.", 400);
        }
        validateLaunchTemplateOverrides(mixedInstancesPolicy);
    }

    /**
     * Refuses a launch template that is a {@code version} and no template, "You must specify either a LaunchTemplateId
     * or a LaunchTemplateName", so that no group is made of something else under a version its request gives.
     */
    public static void requireTemplateOfVersion(String launchTemplateId, String launchTemplateName, String version) {
        if (version != null && !notBlank(launchTemplateId) && !notBlank(launchTemplateName)) {
            throw new AwsException("ValidationError",
                    "LaunchTemplateVersion requires a LaunchTemplateId or LaunchTemplateName.", 400);
        }
    }

    private static void validateLaunchTemplateOverrides(MixedInstancesPolicy mixedInstancesPolicy) {
        validateWeightedCapacities(overridesOf(mixedInstancesPolicy));
        for (MixedInstancesPolicy.LaunchTemplateOverride override : overridesOf(mixedInstancesPolicy)) {
            MixedInstancesPolicy.InstanceRequirements requirements = override.getInstanceRequirements();
            if (requirements == null || requirements.isEmpty()) {
                continue;
            }
            if (override.getInstanceType() != null) {
                throw new AwsException("ValidationError",
                        INSTANCE_REQUIREMENTS_AND_INSTANCE_TYPE_MESSAGE, 400);
            }
            if (requirements.getVCpuCount() == null || requirements.getMemoryMiB() == null) {
                throw new AwsException("ValidationError",
                        INSTANCE_REQUIREMENTS_MISSING_RANGES_MESSAGE, 400);
            }
        }
    }

    /**
     * Botocore types {@code WeightedCapacity} as a string of 1-32 characters, while its prose
     * requires a value in the range 1-999 and requires every override to carry one once any does.
     */
    private static void validateWeightedCapacities(List<MixedInstancesPolicy.LaunchTemplateOverride> overrides) {
        int weighted = 0;
        for (MixedInstancesPolicy.LaunchTemplateOverride override : overrides) {
            String weightedCapacity = override.getWeightedCapacity();
            if (weightedCapacity == null) {
                continue;
            }
            weighted++;
            if (weightedCapacity.isEmpty() || weightedCapacity.length() > MAX_WEIGHTED_CAPACITY_LENGTH) {
                throw new AwsException("ValidationError", INVALID_WEIGHTED_CAPACITY_MESSAGE, 400);
            }
            int value;
            try {
                value = Integer.parseInt(weightedCapacity.trim());
            } catch (NumberFormatException e) {
                throw new AwsException("ValidationError", INVALID_WEIGHTED_CAPACITY_MESSAGE, 400);
            }
            if (value < MIN_WEIGHTED_CAPACITY || value > MAX_WEIGHTED_CAPACITY) {
                throw new AwsException("ValidationError", INVALID_WEIGHTED_CAPACITY_MESSAGE, 400);
            }
        }
        if (weighted > 0 && weighted < overrides.size()) {
            throw new AwsException("ValidationError", PARTIAL_WEIGHTED_CAPACITY_MESSAGE, 400);
        }
    }

    /**
     * Botocore documents {@code DesiredCapacityType} as supported "for attribute-based instance type
     * selection only", and it types the member as a plain string rather than an enum, so the rule
     * lives in prose and not in the model constraints.
     *
     * <p>Attribute-based selection here means the mixed instances policy that the request leaves in
     * effect carries at least one launch template override holding a non-empty
     * {@code InstanceRequirements}. On create that is the policy the request supplies. On update it
     * is the policy the request supplies, or the stored one when the request names no launch source
     * at all, or none when the request switches the group to a launch configuration or a plain
     * launch template.
     *
     * <p>{@code units} is the documented default and stays legal for every group.
     */
    private static void validateDesiredCapacityType(String desiredCapacityType,
                                                    MixedInstancesPolicy effectivePolicy) {
        if (desiredCapacityType == null || DEFAULT_DESIRED_CAPACITY_TYPE.equals(desiredCapacityType)) {
            return;
        }
        if (!usesInstanceRequirements(effectivePolicy)) {
            throw new AwsException("ValidationError",
                    DESIRED_CAPACITY_TYPE_NEEDS_INSTANCE_REQUIREMENTS_MESSAGE, 400);
        }
    }

    private static String effectiveDesiredCapacityType(AutoScalingGroup asg,
                                                       AsgOptionalFields optionalFields) {
        if (optionalFields != null && optionalFields.desiredCapacityType() != null) {
            return optionalFields.desiredCapacityType();
        }
        return asg.getDesiredCapacityType();
    }

    private static boolean usesInstanceRequirements(MixedInstancesPolicy mixedInstancesPolicy) {
        for (MixedInstancesPolicy.LaunchTemplateOverride override : overridesOf(mixedInstancesPolicy)) {
            MixedInstancesPolicy.InstanceRequirements requirements = override.getInstanceRequirements();
            if (requirements != null && !requirements.isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static List<MixedInstancesPolicy.LaunchTemplateOverride> overridesOf(
            MixedInstancesPolicy mixedInstancesPolicy) {
        if (mixedInstancesPolicy == null || mixedInstancesPolicy.getLaunchTemplate() == null) {
            return List.of();
        }
        List<MixedInstancesPolicy.LaunchTemplateOverride> overrides =
                mixedInstancesPolicy.getLaunchTemplate().getOverrides();
        return overrides != null ? overrides : List.of();
    }

    private void validateOptionalFields(AsgOptionalFields optionalFields, String region) {
        if (optionalFields == null) {
            return;
        }
        String desiredCapacityType = optionalFields.desiredCapacityType();
        if (desiredCapacityType != null && !DESIRED_CAPACITY_TYPES.contains(desiredCapacityType)) {
            throw new AwsException("ValidationError", INVALID_DESIRED_CAPACITY_TYPE_MESSAGE, 400);
        }
        Integer maxInstanceLifetime = optionalFields.maxInstanceLifetime();
        if (maxInstanceLifetime != null && maxInstanceLifetime != 0
                && maxInstanceLifetime < MIN_MAX_INSTANCE_LIFETIME_SECONDS) {
            throw new AwsException("ValidationError", INVALID_MAX_INSTANCE_LIFETIME_MESSAGE, 400);
        }
        Integer defaultInstanceWarmup = optionalFields.defaultInstanceWarmup();
        if (defaultInstanceWarmup != null
                && defaultInstanceWarmup < AsgOptionalFields.DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL) {
            throw new AwsException("ValidationError", INVALID_DEFAULT_INSTANCE_WARMUP_MESSAGE, 400);
        }
        String serviceLinkedRoleArn = optionalFields.serviceLinkedRoleArn();
        if (serviceLinkedRoleArn != null
                && (serviceLinkedRoleArn.isEmpty() || serviceLinkedRoleArn.length() > MAX_SERVICE_LINKED_ROLE_ARN_LENGTH)) {
            throw new AwsException("ValidationError", INVALID_SERVICE_LINKED_ROLE_ARN_MESSAGE, 400);
        }
        validateInstanceMaintenancePolicy(optionalFields.instanceMaintenancePolicy());
        AvailabilityZoneDistribution azDistribution = optionalFields.availabilityZoneDistribution();
        if (azDistribution != null && azDistribution.getCapacityDistributionStrategy() != null
                && !CAPACITY_DISTRIBUTION_STRATEGIES.contains(azDistribution.getCapacityDistributionStrategy())) {
            throw new AwsException("ValidationError", INVALID_CAPACITY_DISTRIBUTION_STRATEGY_MESSAGE, 400);
        }
        validateCapacityReservationSpecification(optionalFields.capacityReservationSpecification(), region);
        String deletionProtection = optionalFields.deletionProtection();
        if (deletionProtection != null && !DELETION_PROTECTION_VALUES.contains(deletionProtection)) {
            throw new AwsException("ValidationError", INVALID_DELETION_PROTECTION_MESSAGE, 400);
        }
        AvailabilityZoneImpairmentPolicy impairmentPolicy = optionalFields.availabilityZoneImpairmentPolicy();
        if (impairmentPolicy != null && impairmentPolicy.getImpairedZoneHealthCheckBehavior() != null
                && !IMPAIRED_ZONE_HEALTH_CHECK_BEHAVIORS.contains(impairmentPolicy.getImpairedZoneHealthCheckBehavior())) {
            throw new AwsException("ValidationError", INVALID_IMPAIRED_ZONE_HEALTH_CHECK_BEHAVIOR_MESSAGE, 400);
        }
        InstanceLifecyclePolicy lifecyclePolicy = optionalFields.instanceLifecyclePolicy();
        if (lifecyclePolicy != null && lifecyclePolicy.getTerminateHookAbandon() != null
                && !TERMINATE_HOOK_ABANDON_VALUES.contains(lifecyclePolicy.getTerminateHookAbandon())) {
            throw new AwsException("ValidationError", INVALID_TERMINATE_HOOK_ABANDON_MESSAGE, 400);
        }
    }

    /**
     * Botocore bounds MinHealthyPercentage to [-1, 100] and MaxHealthyPercentage to [-1, 200], and
     * its prose narrows the maximum to 100-200, requires both members, caps their difference at 100,
     * and reserves -1 for clearing a previously set policy.
     */
    private static void validateInstanceMaintenancePolicy(InstanceMaintenancePolicy policy) {
        if (policy == null) {
            return;
        }
        Integer min = policy.getMinHealthyPercentage();
        Integer max = policy.getMaxHealthyPercentage();
        if (min == null || max == null) {
            throw new AwsException("ValidationError", INSTANCE_MAINTENANCE_POLICY_BOTH_REQUIRED_MESSAGE, 400);
        }
        if (policy.isRemoval()) {
            return;
        }
        if (min == InstanceMaintenancePolicy.REMOVAL_SENTINEL || max == InstanceMaintenancePolicy.REMOVAL_SENTINEL) {
            throw new AwsException("ValidationError", INSTANCE_MAINTENANCE_POLICY_PARTIAL_CLEAR_MESSAGE, 400);
        }
        if (min < 0 || min > 100) {
            throw new AwsException("ValidationError", INVALID_MIN_HEALTHY_PERCENTAGE_MESSAGE, 400);
        }
        if (max < 100 || max > 200) {
            throw new AwsException("ValidationError", INVALID_MAX_HEALTHY_PERCENTAGE_MESSAGE, 400);
        }
        if (max - min > 100) {
            throw new AwsException("ValidationError", INSTANCE_MAINTENANCE_POLICY_RANGE_MESSAGE, 400);
        }
    }

    void validateCapacityReservationSpecification(CapacityReservationSpecification specification) {
        validateCapacityReservationSpecification(specification, regionResolver == null ? null : regionResolver.getRegion());
    }

    void validateCapacityReservationSpecification(CapacityReservationSpecification specification, String region) {
        int maxCapacityReservationIds = this.maxCapacityReservationIds;
        if (!multipleCapacityReservationScopes.isEmpty()
                && (regionResolver == null || !multipleCapacityReservationScopes.contains(
                        regionResolver.getAccountId() + "/" + region))) {
            maxCapacityReservationIds = 1;
        }
        if (specification == null) {
            return;
        }
        String preference = specification.getCapacityReservationPreference();
        if (preference != null && !CAPACITY_RESERVATION_PREFERENCES.contains(preference)) {
            throw new AwsException("ValidationError", INVALID_CAPACITY_RESERVATION_PREFERENCE_MESSAGE, 400);
        }
        if ("none".equals(preference) && specification.hasTarget()) {
            throw new AwsException("ValidationError", CAPACITY_RESERVATION_TARGET_WITH_NONE_MESSAGE, 400);
        }
        if (!specification.getCapacityReservationIds().isEmpty()
                && !specification.getCapacityReservationResourceGroupArns().isEmpty()) {
            throw new AwsException("ValidationError", MIXED_CAPACITY_RESERVATION_TARGETS_MESSAGE, 400);
        }
        if (specification.getCapacityReservationResourceGroupArns().size() > 1) {
            throw new AwsException("ValidationError", MULTIPLE_CAPACITY_RESERVATION_TARGETS_MESSAGE, 400);
        }
        if (specification.getCapacityReservationIds().size() > maxCapacityReservationIds) {
            String message = maxCapacityReservationIds == 1 ? MULTIPLE_CAPACITY_RESERVATION_TARGETS_MESSAGE
                    : "Specifying more than " + maxCapacityReservationIds + " CapacityReservationIds is not supported.";
            throw new AwsException("ValidationError", message, 400);
        }
        for (String id : specification.getCapacityReservationIds()) {
            if (id == null || id.isEmpty() || id.length() > 255
                    || !CAPACITY_RESERVATION_ID_PATTERN.matcher(id).matches()) {
                throw SmithyValidationErrors.validationError(
                        "Value '" + id
                                + "' at 'capacityReservationSpecification.capacityReservationTarget"
                                + ".capacityReservationIds' failed to satisfy constraint: Member must have length "
                                + "between 1 and 255 and satisfy regular expression pattern: [A-Za-z0-9\\-_\\/]+");
            }
        }
        for (String arn : specification.getCapacityReservationResourceGroupArns()) {
            if (arn == null || arn.isEmpty() || arn.length() > MAX_RESOURCE_NAME_LENGTH) {
                throw SmithyValidationErrors.validationError(
                        "Value at 'capacityReservationSpecification"
                                + ".capacityReservationTarget.capacityReservationResourceGroupArns' failed to "
                                + "satisfy constraint: Member must have length between 1 and 1600");
            }
        }
    }

    private static boolean hasUsableLaunchTemplate(MixedInstancesPolicy mixedInstancesPolicy) {
        MixedInstancesPolicy.LaunchTemplate launchTemplate = mixedInstancesPolicy.getLaunchTemplate();
        if (launchTemplate == null) {
            return false;
        }
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                launchTemplate.getLaunchTemplateSpecification();
        if (specification == null) {
            return false;
        }
        return notBlank(specification.getLaunchTemplateId())
                || notBlank(specification.getLaunchTemplateName());
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private LaunchIdentity effectiveLaunchIdentity(AutoScalingGroup asg,
                                                   String launchConfigName,
                                                   String launchTemplateId,
                                                   String launchTemplateName,
                                                   String launchTemplateVersion,
                                                   MixedInstancesPolicy mixedInstancesPolicy) {
        LaunchIdentity identity = new LaunchIdentity(
                asg.getLaunchConfigurationName(),
                asg.getLaunchTemplateId(),
                asg.getLaunchTemplateName(),
                asg.getLaunchTemplateVersion(),
                asg.getMixedInstancesPolicy());
        if (launchConfigName != null) {
            return new LaunchIdentity(launchConfigName, null, null, null, null);
        }
        if (launchTemplateId != null || launchTemplateName != null) {
            return new LaunchIdentity(null, launchTemplateId, launchTemplateName, launchTemplateVersion, null);
        }
        if (mixedInstancesPolicy != null) {
            return new LaunchIdentity(null, null, null, null, mixedInstancesPolicy);
        }
        return identity;
    }

    private void validateEffectiveLaunchImage(String region,
                                              String launchConfigName,
                                              String launchTemplateId,
                                              String launchTemplateName,
                                              String launchTemplateVersion,
                                              MixedInstancesPolicy mixedInstancesPolicy,
                                              List<String> placedIn) {
        if (launchConfigName != null) {
            if (!launchConfigs.containsKey(lcKey(region, launchConfigName))) {
                throw new AwsException("ValidationError",
                        "Launch configuration '" + launchConfigName + "' not found.", 400);
            }
            return;
        }
        if (launchTemplateId != null || launchTemplateName != null) {
            validateLaunchTemplateImage(region, launchTemplateId, launchTemplateName, launchTemplateVersion, placedIn);
            return;
        }
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                mixedInstancesLaunchTemplateSpecification(mixedInstancesPolicy);
        if (specification != null) {
            validateLaunchTemplateImage(region,
                    specification.getLaunchTemplateId(),
                    specification.getLaunchTemplateName(),
                    specification.getVersion(), placedIn);
        }
    }

    /**
     * Refuses a template no launch of a group can use. The security groups it names are looked up as its launches do
     * for the subnets {@code placedIn}, null where the request changes neither those nor the template.
     */
    private void validateLaunchTemplateImage(String region, String launchTemplateId, String launchTemplateName,
                                             String launchTemplateVersion, List<String> placedIn) {
        if (ec2Service == null) {
            return;
        }
        List<LaunchTemplate> launchTemplateVersions = ec2Service.describeLaunchTemplateVersions(
                region,
                launchTemplateId,
                launchTemplateName,
                launchTemplateVersionSelector(launchTemplateVersion));
        if (launchTemplateVersions.isEmpty()) {
            throw invalidLaunchTemplate();
        }
        LaunchTemplateData data = launchTemplateVersions.getFirst().getData();
        if (isBlank(data.getImageId())) {
            throw missingLaunchTemplateImageId();
        }
        // EC2 stores a template naming both profile selectors; the group's launch would fail, so
        // the group is refused up front, as AWS does.
        if (data.getIamInstanceProfile() != null) {
            try {
                Ec2Service.validateLaunchProfileSelectors(data.getIamInstanceProfile().getName(),
                        data.getIamInstanceProfile().getArn());
            } catch (AwsException invalid) {
                throw new AwsException("ValidationError", FULLY_FORMED_LAUNCH_TEMPLATE + invalid.getMessage(), 400);
            }
        }
        if (placedIn != null && !data.getSecurityGroups().isEmpty()) {
            try {
                ec2Service.templateSecurityGroupIds(region, data, !data.getNetworkInterfaces().isEmpty(),
                        placedIn.stream().findFirst().orElse(null));
            } catch (AwsException invalid) {
                throw new AwsException("ValidationError", FULLY_FORMED_LAUNCH_TEMPLATE + invalid.getMessage(), 400);
            }
        }
    }

    /**
     * The instance profile a group's instances get from the launch template version, resolved as the
     * group's own validation resolves it, for the {@code iam:PassRole} check of the operations naming it.
     */
    @Override
    public Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version,
                                                          String region) {
        if (ec2Service == null || (isBlank(templateId) && isBlank(templateName))) {
            return Optional.empty();
        }
        List<LaunchTemplate> versions;
        try {
            versions = ec2Service.describeLaunchTemplateVersions(region, templateId, templateName,
                    launchTemplateVersionSelector(version));
        } catch (AwsException e) {
            // A version that does not exist is the operation's to refuse, and passes no role.
            LOG.debugv("Launch template {0} has no version {1}, so it passes no role: {2}",
                    isBlank(templateId) ? templateName : templateId, version, e.getMessage());
            return Optional.empty();
        }
        LaunchTemplateData.IamInstanceProfile profile =
                versions.isEmpty() ? null : versions.getFirst().getData().getIamInstanceProfile();
        if (profile == null) {
            return Optional.empty();
        }
        if (!isBlank(profile.getArn())) {
            return Optional.of(profile.getArn());
        }
        return isBlank(profile.getName()) ? Optional.empty() : Optional.of(profile.getName());
    }

    private static MixedInstancesPolicy.LaunchTemplateSpecification mixedInstancesLaunchTemplateSpecification(
            MixedInstancesPolicy policy) {
        if (policy == null || policy.getLaunchTemplate() == null) {
            return null;
        }
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                policy.getLaunchTemplate().getLaunchTemplateSpecification();
        if (specification == null) {
            return null;
        }
        if (isBlank(specification.getLaunchTemplateId()) && isBlank(specification.getLaunchTemplateName())) {
            return null;
        }
        return specification;
    }

    private static AwsException missingLaunchTemplateImageId() {
        return new AwsException("ValidationError", MISSING_LAUNCH_TEMPLATE_IMAGE_ID_MESSAGE, 400);
    }

    private static AwsException invalidLaunchTemplate() {
        return new AwsException("ValidationError", INVALID_LAUNCH_TEMPLATE_MESSAGE, 400);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    static List<String> launchTemplateVersionSelector(String version) {
        return List.of(isBlank(version) ? "$Default" : version);
    }

    private record LaunchIdentity(
            String launchConfigurationName,
            String launchTemplateId,
            String launchTemplateName,
            String launchTemplateVersion,
            MixedInstancesPolicy mixedInstancesPolicy) {}

    private static String instanceRefreshKey(String region, String asgName, String refreshId) {
        return region + "::" + asgName + "::" + refreshId;
    }

    private static boolean isActiveRefreshStatus(String status) {
        return "Pending".equals(status)
                || "InProgress".equals(status)
                || "Cancelling".equals(status)
                || "RollbackInProgress".equals(status)
                || "Baking".equals(status);
    }

    private void rejectDesiredConfigurationUpdateDuringActiveRefresh(String region, String asgName,
                                                                     String launchConfigName,
                                                                     String launchTemplateId,
                                                                     String launchTemplateName,
                                                                     String launchTemplateVersion,
                                                                     MixedInstancesPolicy mixedInstancesPolicy) {
        if (!updatesLaunchSource(launchConfigName, launchTemplateId, launchTemplateName, launchTemplateVersion, mixedInstancesPolicy)) {
            return;
        }
        boolean activeDesiredConfigurationRefresh = instanceRefreshes.values().stream()
                .filter(r -> region.equals(r.getRegion()))
                .filter(r -> asgName.equals(r.getAutoScalingGroupName()))
                .filter(r -> isActiveRefreshStatus(r.getStatus()))
                .anyMatch(InstanceRefresh::hasDesiredConfiguration);
        if (activeDesiredConfigurationRefresh) {
            throw new AwsException("ValidationError", ACTIVE_INSTANCE_REFRESH_DESIRED_CONFIGURATION_MESSAGE, 400);
        }
    }

    private static boolean updatesLaunchSource(String launchConfigName,
                                               String launchTemplateId,
                                               String launchTemplateName,
                                               String launchTemplateVersion,
                                               MixedInstancesPolicy mixedInstancesPolicy) {
        return launchConfigName != null
                || launchTemplateId != null
                || launchTemplateName != null
                || launchTemplateVersion != null
                || mixedInstancesPolicy != null;
    }

    private static String normalizeRefreshStrategy(String strategy) {
        if (strategy == null || strategy.isBlank()) {
            return "Rolling";
        }
        if (!"Rolling".equals(strategy) && !"ReplaceRootVolume".equals(strategy)) {
            throw new AwsException("ValidationError",
                    "Unsupported instance refresh strategy '" + strategy + "'.", 400);
        }
        return strategy;
    }

    /**
     * Floci issues no token for these two operations, so any NextToken is one it never gave out. AWS words it
     * "is invalid" on DescribeAutoScalingInstances and "was invalid" on DescribeScalingActivities. The no-group case
     * is not rejected because AWS validates the token only when the account holds a group.
     */
    private void rejectUnissuedToken(String region, String nextToken, String verb) {
        if (nextToken != null && !nextToken.isBlank()
                && groups.values().stream().anyMatch(g -> g != null && region.equals(g.getRegion()))) {
            throw new AwsException("InvalidNextToken",
                    "The token '" + XmlBuilder.cleaned(nextToken) + "' " + verb + " invalid", 400);
        }
    }

    private static int parseNextToken(String nextToken) {
        if (nextToken == null || nextToken.isBlank()) {
            return 0;
        }
        try {
            int offset = Integer.parseInt(nextToken);
            if (offset < 0) {
                throw new NumberFormatException("negative");
            }
            return offset;
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidNextToken", "The NextToken value is not valid.", 400);
        }
    }

    private static void copyDesiredConfiguration(InstanceRefresh source, InstanceRefresh target) {
        target.setDesiredLaunchTemplateId(source.getDesiredLaunchTemplateId());
        target.setDesiredLaunchTemplateName(source.getDesiredLaunchTemplateName());
        target.setDesiredLaunchTemplateVersion(source.getDesiredLaunchTemplateVersion());
    }

    private static void copyPreferences(InstanceRefresh source, InstanceRefresh target) {
        target.setMinHealthyPercentage(source.getMinHealthyPercentage());
        target.setMaxHealthyPercentage(source.getMaxHealthyPercentage());
        target.setInstanceWarmup(source.getInstanceWarmup());
        target.setSkipMatching(source.getSkipMatching());
        target.setAutoRollback(source.getAutoRollback());
        target.setScaleInProtectedInstances(source.getScaleInProtectedInstances());
        target.setStandbyInstances(source.getStandbyInstances());
        target.setCheckpointDelay(source.getCheckpointDelay());
        target.setBakeTime(source.getBakeTime());
        target.setCheckpointPercentages(new ArrayList<>(source.getCheckpointPercentages()));
    }

    private static void applyDesiredConfiguration(AutoScalingGroup asg, InstanceRefresh refresh) {
        if (!refresh.hasDesiredConfiguration()) {
            return;
        }
        DesiredLaunchTemplate desired = desiredLaunchTemplate(asg, refresh.getDesiredLaunchTemplateId(),
                refresh.getDesiredLaunchTemplateName(), refresh.getDesiredLaunchTemplateVersion());
        if (desired.replacesTemplate()) {
            asg.setLaunchConfigurationName(null);
        }
        asg.setLaunchTemplateId(desired.id());
        asg.setLaunchTemplateName(desired.name());
        asg.setLaunchTemplateVersion(desired.version());
    }

    /** The launch template a group launches from once a refresh's desired configuration is applied to it. */
    private record DesiredLaunchTemplate(String id, String name, String version, boolean replacesTemplate) {
    }

    /**
     * A desired configuration naming a template replaces the group's, and one naming a version replaces
     * its version, so a template named without a version keeps the group's version number.
     */
    private static DesiredLaunchTemplate desiredLaunchTemplate(AutoScalingGroup asg, String templateId,
                                                               String templateName, String version) {
        boolean replacesTemplate = templateId != null || templateName != null;
        return new DesiredLaunchTemplate(
                replacesTemplate ? templateId : asg.getLaunchTemplateId(),
                replacesTemplate ? templateName : asg.getLaunchTemplateName(),
                version != null ? version : asg.getLaunchTemplateVersion(),
                replacesTemplate);
    }

    /** The launch template {@code group} launches from once a refresh naming {@code desired} is applied to it. */
    AutoScalingLaunchRequests.Template refreshedFrom(AutoScalingGroup group,
                                                     AutoScalingLaunchRequests.Template desired) {
        DesiredLaunchTemplate launched =
                desiredLaunchTemplate(group, desired.id(), desired.name(), desired.version());
        return new AutoScalingLaunchRequests.Template(launched.id(), launched.name(), launched.version(), null);
    }

    /**
     * The instance profile the group launches with once the refresh applies its desired configuration,
     * merged with the group as {@link #applyDesiredConfiguration} merges it, for the {@code iam:PassRole} check.
     */
    @Override
    public Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId, String templateName,
                                                           String version, String region) {
        AutoScalingGroup asg = isBlank(groupName) ? null : groups.get(asgKey(region, groupName));
        if (asg == null || (templateId == null && templateName == null && version == null)) {
            return Optional.empty();
        }
        DesiredLaunchTemplate desired = desiredLaunchTemplate(asg, templateId, templateName, version);
        return launchTemplateInstanceProfile(desired.id(), desired.name(), desired.version(), region);
    }

    private List<InstanceRefreshReplacement> markInstancesForRefresh(AutoScalingGroup asg, InstanceRefresh refresh) {
        boolean skipMatching = Boolean.TRUE.equals(refresh.getSkipMatching());
        List<InstanceRefreshReplacement> replacements = new ArrayList<>();
        for (AsgInstance instance : asg.getInstances()) {
            // One an earlier refresh has already launched a replacement for is on its way out.
            if (!isRefreshCandidate(instance, asg, skipMatching) || isActiveMember(asg, instance.getReplacedBy())) {
                continue;
            }
            replacements.add(markForRefresh(instance, refresh));
        }
        return replacements;
    }

    private InstanceRefreshReplacement markForRefresh(AsgInstance instance, InstanceRefresh refresh) {
        InstanceRefreshReplacement replacement = new InstanceRefreshReplacement();
        replacement.setOriginalInstanceId(instance.getInstanceId());
        replacement.setOriginalLifecycleState(instance.getLifecycleState());
        replacement.setLaunchClientToken(UUID.randomUUID().toString());
        if (!refresh.isLaunchBeforeTerminate()) {
            completeStandbyActivity(instance, "Cancelled", "The instance was selected for an instance refresh.");
            instance.setLifecycleState("Terminating");
        }
        return replacement;
    }

    /** Whether the original is still to go. One moved to standby is not: the refresh leaves it alone. */
    static boolean awaitsRetirement(AutoScalingGroup asg, InstanceRefreshReplacement replacement) {
        return asg.getInstances().stream()
                .anyMatch(instance -> instance.getInstanceId().equals(replacement.getOriginalInstanceId())
                        && !STANDBY_STATES.contains(instance.getLifecycleState()));
    }

    static boolean isActiveMember(AutoScalingGroup asg, String instanceId) {
        return asg.getInstances().stream().anyMatch(instance -> instance.getInstanceId().equals(instanceId)
                && isPendingOrInService(instance));
    }

    private static boolean isPendingOrInService(AsgInstance instance) {
        return isPendingLaunch(instance.getLifecycleState()) || "InService".equals(instance.getLifecycleState());
    }

    private static boolean isRefreshCandidate(AsgInstance instance, AutoScalingGroup asg, boolean skipMatching) {
        if (!isPendingOrInService(instance)) {
            return false;
        }
        if (!skipMatching) {
            return true;
        }
        if (isDynamicLaunchTemplateVersion(asg.getLaunchTemplateVersion())
                && (asg.getLaunchTemplateId() != null || asg.getLaunchTemplateName() != null)) {
            return true;
        }
        return !Objects.equals(instance.getLaunchConfigurationName(), asg.getLaunchConfigurationName())
                || !Objects.equals(instance.getLaunchTemplateId(), asg.getLaunchTemplateId())
                || !Objects.equals(instance.getLaunchTemplateName(), asg.getLaunchTemplateName())
                || !Objects.equals(instance.getLaunchTemplateVersion(), asg.getLaunchTemplateVersion());
    }

    private static int remainingInstancesToUpdate(AutoScalingGroup asg) {
        int remaining = 0;
        int matchingInService = 0;
        for (AsgInstance instance : asg.getInstances()) {
            String state = instance.getLifecycleState();
            if ("Terminating".equals(state) || isPendingLaunch(state)) {
                remaining++;
                continue;
            }
            if ("InService".equals(state)) {
                if (matchesCurrentLaunchSource(instance, asg)) {
                    matchingInService++;
                } else {
                    remaining++;
                }
            }
        }
        remaining += Math.max(0, asg.getDesiredCapacity() - matchingInService);
        return remaining;
    }

    private static boolean matchesCurrentLaunchSource(AsgInstance instance, AutoScalingGroup asg) {
        if (isDynamicLaunchTemplateVersion(asg.getLaunchTemplateVersion())
                && Objects.equals(instance.getLaunchTemplateId(), asg.getLaunchTemplateId())
                && Objects.equals(instance.getLaunchTemplateName(), asg.getLaunchTemplateName())) {
            return true;
        }
        return Objects.equals(instance.getLaunchConfigurationName(), asg.getLaunchConfigurationName())
                && Objects.equals(instance.getLaunchTemplateId(), asg.getLaunchTemplateId())
                && Objects.equals(instance.getLaunchTemplateName(), asg.getLaunchTemplateName())
                && Objects.equals(instance.getLaunchTemplateVersion(), asg.getLaunchTemplateVersion());
    }

    private static boolean isLaunchTemplateVersionAlias(String version) {
        return "$Latest".equals(version) || "$Default".equals(version);
    }

    private static boolean isDynamicLaunchTemplateVersion(String version) {
        return version == null || version.isBlank() || isLaunchTemplateVersionAlias(version);
    }
}
