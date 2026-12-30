package io.floci.aws.services.applicationautoscaling;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.applicationautoscaling.model.Alarm;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.PredictiveScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingActivity;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.ScheduledAction;
import io.floci.aws.services.applicationautoscaling.model.ScheduledAction.State;
import io.floci.aws.services.applicationautoscaling.model.StepScalingConfiguration;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.autoscaling.AutoScalingResourceType;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.MetricStat;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.elbv2.ElbResourceType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.scheduler.SchedulerExpressionParser;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Application Auto Scaling control plane.
 *
 * <p>ECS desired count and Lambda provisioned concurrency use real capacity adapters.
 * Other dimensions retain their control-plane records without changing capacity.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/autoscaling/application/APIReference/Welcome.html">Application Auto Scaling API Reference</a>
 */
@ApplicationScoped
public class ApplicationAutoScalingService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(ApplicationAutoScalingService.class);
    private static final int MAX_TARGET_PAGE_SIZE = 50;
    private static final int MAX_ALARM_NAME_LENGTH = 255;
    private static final int MAX_POLICY_PAGE_SIZE = 10;

    static final Set<String> SERVICE_NAMESPACES = Set.of(
            "ecs", "elasticmapreduce", "ec2", "appstream", "dynamodb", "rds", "sagemaker",
            "custom-resource", "comprehend", "lambda", "cassandra", "kafka", "elasticache",
            "neptune", "workspaces");

    static final Set<String> SCALABLE_DIMENSIONS = Set.of(
            "ecs:service:DesiredCount",
            "ec2:spot-fleet-request:TargetCapacity",
            "elasticmapreduce:instancegroup:InstanceCount",
            "appstream:fleet:DesiredCapacity",
            "dynamodb:table:ReadCapacityUnits",
            "dynamodb:table:WriteCapacityUnits",
            "dynamodb:index:ReadCapacityUnits",
            "dynamodb:index:WriteCapacityUnits",
            "rds:cluster:ReadReplicaCount",
            "sagemaker:variant:DesiredInstanceCount",
            "custom-resource:ResourceType:Property",
            "comprehend:document-classifier-endpoint:DesiredInferenceUnits",
            "comprehend:entity-recognizer-endpoint:DesiredInferenceUnits",
            "lambda:function:ProvisionedConcurrency",
            "cassandra:table:ReadCapacityUnits",
            "cassandra:table:WriteCapacityUnits",
            "kafka:broker-storage:VolumeSize",
            "elasticache:cache-cluster:Nodes",
            "elasticache:replication-group:NodeGroups",
            "elasticache:replication-group:Replicas",
            "neptune:cluster:ReadReplicaCount",
            "sagemaker:variant:DesiredProvisionedConcurrency",
            "sagemaker:inference-component:DesiredCopyCount",
            "workspaces:workspacespool:DesiredUserSessions");

    private static final Duration FORECAST_RANGE = Duration.ofDays(30);
    private static final Set<String> POLICY_TYPES =
            Set.of("StepScaling", "TargetTrackingScaling", "PredictiveScaling");

    private final StorageBackend<String, ScalableTarget> targets;
    private final StorageBackend<String, ScalingPolicy> policies;
    private final StorageBackend<String, ScalingActivity> activities;
    private final Object[] targetLocks = new Object[256];
    private final DynamoDbService dynamoDbService;
    private final DynamoDbTargetTracking dynamoDbTargetTracking;
    private final StorageBackend<String, ScheduledAction> scheduledActions;
    private final EcsCapacityAdjuster ecsCapacityAdjuster;
    private final RegionResolver regionResolver;
    private final CloudWatchMetricsService cloudWatchMetricsService;
    private final LambdaCapacityAdjuster lambdaCapacity;
    private final IamService iamService;
    private final SignedMarkers pageTokens = new SignedMarkers();

    @Inject
    public ApplicationAutoScalingService(StorageFactory factory,
                                         RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         EcsCapacityAdjuster ecsCapacityAdjuster,
                                         LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService,
                                         IamService iamService) {
        this(factory.create("applicationautoscaling", "application-autoscaling-targets.json",
                        new TypeReference<Map<String, ScalableTarget>>() {}),
                factory.create("applicationautoscaling", "application-autoscaling-policies.json",
                        new TypeReference<Map<String, ScalingPolicy>>() {}),
                factory.create("applicationautoscaling", "application-autoscaling-activities.json",
                        new TypeReference<Map<String, ScalingActivity>>() {}),
                factory.create("applicationautoscaling", "application-autoscaling-scheduled-actions.json",
                        new TypeReference<Map<String, ScheduledAction>>() {}),
                regionResolver, cloudWatchMetricsService, ecsCapacityAdjuster, lambdaCapacity, dynamoDbService, iamService);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  StorageBackend<String, ScheduledAction> scheduledActions,
                                  RegionResolver regionResolver,
                                  CloudWatchMetricsService cloudWatchMetricsService,
                                  EcsCapacityAdjuster ecsCapacityAdjuster,
                                  LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService, IamService iamService) {
        this.scheduledActions = scheduledActions;
        this.ecsCapacityAdjuster = ecsCapacityAdjuster;
        this.targets = targets;
        this.policies = policies;
        this.activities = activities;
        this.dynamoDbService = dynamoDbService;
        for (int i = 0; i < targetLocks.length; i++) {
            targetLocks[i] = new Object();
        }
        this.regionResolver = regionResolver;
        this.cloudWatchMetricsService = cloudWatchMetricsService;
        this.dynamoDbTargetTracking = new DynamoDbTargetTracking(this, dynamoDbService, cloudWatchMetricsService, Clock.systemUTC());
        this.lambdaCapacity = lambdaCapacity;
        this.iamService = iamService;
    }

    public ApplicationAutoScalingService(StorageFactory factory, RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         EcsCapacityAdjuster ecsCapacityAdjuster,
                                         LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService) {
        this(factory, regionResolver, cloudWatchMetricsService, ecsCapacityAdjuster,
                lambdaCapacity, dynamoDbService, null);
    }

    public ApplicationAutoScalingService(StorageFactory factory, RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         EcsCapacityAdjuster ecsCapacityAdjuster, IamService iamService) {
        this(factory, regionResolver, cloudWatchMetricsService, ecsCapacityAdjuster, null, null, iamService);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  StorageBackend<String, ScheduledAction> scheduledActions,
                                  RegionResolver regionResolver, CloudWatchMetricsService cloudWatchMetricsService,
                                  EcsCapacityAdjuster ecsCapacityAdjuster, IamService iamService) {
        this(targets, policies, activities, scheduledActions, regionResolver,
                cloudWatchMetricsService, ecsCapacityAdjuster, null, null, iamService);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  StorageBackend<String, ScheduledAction> scheduledActions,
                                  RegionResolver regionResolver, CloudWatchMetricsService cloudWatchMetricsService,
                                  EcsCapacityAdjuster ecsCapacityAdjuster,
                                  LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService) {
        this(targets, policies, activities, scheduledActions, regionResolver,
                cloudWatchMetricsService, ecsCapacityAdjuster, lambdaCapacity, dynamoDbService, null);
    }

    public ApplicationAutoScalingService(StorageFactory factory, RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         EcsCapacityAdjuster ecsCapacityAdjuster) {
        this(factory, regionResolver, cloudWatchMetricsService, ecsCapacityAdjuster, null, null);
    }

    public ApplicationAutoScalingService(StorageFactory factory, RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService) {
        this(factory, regionResolver, cloudWatchMetricsService, null, lambdaCapacity, dynamoDbService);
    }

    public ApplicationAutoScalingService(StorageFactory factory, RegionResolver regionResolver,
                                         CloudWatchMetricsService cloudWatchMetricsService,
                                         EcsCapacityAdjuster ecsCapacityAdjuster, LambdaCapacityAdjuster lambdaCapacity) {
        this(factory, regionResolver, cloudWatchMetricsService, ecsCapacityAdjuster, lambdaCapacity, null);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  RegionResolver regionResolver, CloudWatchMetricsService cloudWatchMetricsService,
                                  LambdaCapacityAdjuster lambdaCapacity, DynamoDbService dynamoDbService) {
        this(targets, policies, activities, new InMemoryStorage<>(), regionResolver,
                cloudWatchMetricsService, null, lambdaCapacity, dynamoDbService);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  StorageBackend<String, ScheduledAction> scheduledActions,
                                  RegionResolver regionResolver, CloudWatchMetricsService cloudWatchMetricsService,
                                  EcsCapacityAdjuster ecsCapacityAdjuster, LambdaCapacityAdjuster lambdaCapacity) {
        this(targets, policies, activities, scheduledActions, regionResolver,
                cloudWatchMetricsService, ecsCapacityAdjuster, lambdaCapacity, null);
    }

    ApplicationAutoScalingService(StorageBackend<String, ScalableTarget> targets,
                                  StorageBackend<String, ScalingPolicy> policies,
                                  StorageBackend<String, ScalingActivity> activities,
                                  StorageBackend<String, ScheduledAction> scheduledActions,
                                  RegionResolver regionResolver,
                                  CloudWatchMetricsService cloudWatchMetricsService,
                                  EcsCapacityAdjuster ecsCapacityAdjuster) {
        this(targets, policies, activities, scheduledActions, regionResolver,
                cloudWatchMetricsService, ecsCapacityAdjuster, null, null);
    }

    // ---------------------------------------------------------------- scalable targets

    /**
     * What a target that does not exist yet needs: both bounds. AWS names the minimum when both are missing, so the
     * minimum is checked first. The one check for RegisterScalableTarget and for the services (DynamoDB's replica
     * auto scaling) that register targets on a caller's behalf and answer with Application Auto Scaling's refusal.
     */
    public static void requireCapacityBounds(Integer minCapacity, Integer maxCapacity) {
        if (minCapacity == null) {
            throw new AwsException("ValidationException", "Minimum capacity must be specified", 400);
        }
        if (maxCapacity == null) {
            throw new AwsException("ValidationException", "Maximum capacity must be specified", 400);
        }
    }

    /** A scaling policy needs a name that is not blank, whoever asks for it. */
    public static void requirePolicyName(String policyName) {
        if (policyName == null || policyName.isBlank()) {
            throw new AwsException("ValidationException", "PolicyName is required.", 400);
        }
    }

    public ScalableTarget registerScalableTarget(String serviceNamespace, String resourceId,
                                                 String scalableDimension, Integer minCapacity,
                                                 Integer maxCapacity, String roleArn,
                                                 SuspendedState suspendedState,
                                                 Map<String, String> tags, String region) {
        synchronized (targetLock(region, serviceNamespace, resourceId, scalableDimension)) {
            validateTriple(serviceNamespace, resourceId, scalableDimension);
            if (DynamoDbRegistrationTarget.supports(serviceNamespace, scalableDimension)) {
                return registerDynamoDbTarget(serviceNamespace, resourceId, scalableDimension,
                        minCapacity, maxCapacity, roleArn, suspendedState, tags, region);
            }

            String key = targetKey(region, serviceNamespace, resourceId, scalableDimension);
            ScalableTarget existing = targets.get(key).map(ScalableTarget::new).orElse(null);

            if (existing == null) {
                requireCapacityBounds(minCapacity, maxCapacity);
                if (lambdaCapacity != null && lambdaCapacity.supports(scalableDimension)) {
                    lambdaCapacity.reconcileRegistration(resourceId, minCapacity, maxCapacity, region);
                }
                ScalableTarget target = new ScalableTarget();
                target.setServiceNamespace(serviceNamespace);
                target.setResourceId(resourceId);
                target.setScalableDimension(scalableDimension);
                target.setMinCapacity(minCapacity);
                target.setMaxCapacity(maxCapacity);
                target.setRoleArn(targetRoleArn(serviceNamespace, roleArn));
                target.setScalableTargetArn(buildScalableTargetArn(region));
                target.setCreationTime(nowEpochSeconds());
                target.setSuspendedState(suspendedState != null ? suspendedState : new SuspendedState());
                if (tags != null) {
                    target.setTags(tags);
                }
                targets.putAllAtomically(Map.of(key, target));
                LOG.infov("RegisterScalableTarget: {0} {1} {2} in {3}",
                        serviceNamespace, resourceId, scalableDimension, region);
                return target;
            }

            // Resolved, and the role made where the namespace has one, before anything about the
            // target changes, so a refusal here leaves the target as it was.
            boolean roleResolved = roleArn != null
                    || ServiceLinkedRoles.find(linkedPrincipal(serviceNamespace)).isPresent();
            String updatedRoleArn = roleResolved ? targetRoleArn(serviceNamespace, roleArn) : null;
            if (suspendedState != null && suspendedState.isScheduledScalingSuspended()
                    != existing.getSuspendedState().isScheduledScalingSuspended()) {
                runTargetScheduledActions(serviceNamespace, resourceId, scalableDimension, region, Instant.now());
                existing = new ScalableTarget(targets.get(key).orElseThrow());
            }
            // Update semantics: only supplied parameters change.
            if (lambdaCapacity != null && lambdaCapacity.supports(scalableDimension)) {
                lambdaCapacity.reconcileRegistration(resourceId,
                        minCapacity != null ? minCapacity : existing.getMinCapacity(),
                        maxCapacity != null ? maxCapacity : existing.getMaxCapacity(), region);
            }
            if (minCapacity != null) {
                existing.setMinCapacity(minCapacity);
            }
            if (maxCapacity != null) {
                existing.setMaxCapacity(maxCapacity);
            }
            if (updatedRoleArn != null) {
                existing.setRoleArn(updatedRoleArn);
            }
            if (suspendedState != null) {
                existing.setSuspendedState(suspendedState);
            }
            if (tags != null && !tags.isEmpty()) {
                existing.putTags(tags);
            }
            targets.putAllAtomically(Map.of(key, existing));
            LOG.infov("RegisterScalableTarget (update): {0} {1} {2} in {3}",
                    serviceNamespace, resourceId, scalableDimension, region);
            return existing;
        }
    }

    /**
     * Gives a target the bounds, the role, the suspended state and the tags it had {@code before} an update. One that
     * was deregistered since is not registered again.
     */
    public void restoreScalableTarget(ScalableTarget before, String region) {
        String namespace = before.getServiceNamespace();
        String resourceId = before.getResourceId();
        String dimension = before.getScalableDimension();
        synchronized (targetLock(region, namespace, resourceId, dimension)) {
            String key = targetKey(region, namespace, resourceId, dimension);
            boolean suspended = requireTarget(region, namespace, resourceId, dimension).getSuspendedState()
                    .isScheduledScalingSuspended();
            if (suspended != before.getSuspendedState().isScheduledScalingSuspended()) {
                runTargetScheduledActions(namespace, resourceId, dimension, region, Instant.now());
            }
            if (lambdaCapacity != null && lambdaCapacity.supports(dimension)) {
                lambdaCapacity.reconcileRegistration(resourceId, before.getMinCapacity(), before.getMaxCapacity(),
                        region);
            }
            publishRegistration(key, before, region);
        }
    }

    private ScalableTarget registerDynamoDbTarget(String namespace, String resourceId, String dimension,
                                                   Integer min, Integer max, String roleArn,
                                                   SuspendedState suspended, Map<String, String> tags, String region) {
        String key = targetKey(region, namespace, resourceId, dimension);
        ScalableTarget existing = targets.get(key).map(ScalableTarget::new).orElse(null);
        if (existing != null && suspended != null
                && suspended.isScheduledScalingSuspended()
                != existing.getSuspendedState().isScheduledScalingSuspended()) {
            runTargetScheduledActions(namespace, resourceId, dimension, region, Instant.now());
            existing = targets.get(key).map(ScalableTarget::new).orElseThrow();
        }
        if (existing == null && (min == null || max == null)) {
            throw new AwsException("ValidationException",
                    "Min and max capacity are required when registering a new scalable target.", 400);
        }
        ScalableTarget candidate = existing != null ? existing : new ScalableTarget();
        if (existing == null) {
            candidate.setServiceNamespace(namespace);
            candidate.setResourceId(resourceId);
            candidate.setScalableDimension(dimension);
            candidate.setScalableTargetArn(buildScalableTargetArn(region));
            candidate.setCreationTime(nowEpochSeconds());
        }
        if (min != null) {
            candidate.setMinCapacity(min);
        }
        if (max != null) {
            candidate.setMaxCapacity(max);
        }
        candidate.setRoleArn(targetRoleArn(namespace, roleArn));
        if (suspended != null) {
            candidate.setSuspendedState(suspended);
        }
        if (tags != null) {
            candidate.putTags(tags);
        }
        publishRegistration(key, candidate, region);
        return candidate;
    }


    private void publishRegistration(String key, ScalableTarget candidate, String region) {
        if (DynamoDbRegistrationTarget.supports(candidate.getServiceNamespace(), candidate.getScalableDimension())) {
            DynamoDbRegistrationTarget publication = new DynamoDbRegistrationTarget(targets, key, candidate);
            dynamoDbService.reconcileScalableTarget(candidate.getResourceId(), candidate.getScalableDimension(),
                    candidate.getMinCapacity(), candidate.getMaxCapacity(), region, publication);
        } else {
            targets.putAllAtomically(Map.of(key, candidate));
        }
    }

    public List<ScalableTarget> describeScalableTargets(String serviceNamespace, List<String> resourceIds,
                                                        String scalableDimension, String region) {
        requireNamespace(serviceNamespace);
        requireResourceWithDimension(scalableDimension, resourceIds != null && !resourceIds.isEmpty(), true);
        requireMaxFifty(resourceIds, "resourceIds");
        String prefix = region + "::" + serviceNamespace + "::";
        return targets.scan(k -> k.startsWith(prefix)).stream()
                .filter(t -> resourceIds == null || resourceIds.isEmpty() || resourceIds.contains(t.getResourceId()))
                .filter(t -> scalableDimension == null || scalableDimension.equals(t.getScalableDimension()))
                .sorted(Comparator.comparing(ScalableTarget::getResourceId)
                        .thenComparing(ScalableTarget::getScalableDimension))
                .toList();
    }

    PaginatedResult<ScalableTarget> describeScalableTargets(String serviceNamespace, List<String> resourceIds,
                                                            String scalableDimension, Integer maxResults,
                                                            String nextToken, String region) {
        String cursor = decodeNextToken(nextToken, "DescribeScalableTargets");
        List<ScalableTarget> matching = describeScalableTargets(serviceNamespace, resourceIds,
                scalableDimension, region);
        return signedPage(Pagination.paginate(matching, ApplicationAutoScalingService::scalableTargetCursor,
                pageSize(maxResults, MAX_TARGET_PAGE_SIZE, false), cursor,
                pageNamespace(resourceIds, "DescribeScalableTargets", region, serviceNamespace, scalableDimension),
                token -> invalidNextToken("DescribeScalableTargets")));
    }

    /**
     * Deregisters a scalable target and, per AWS semantics, deletes every scaling policy
     * attached to it along with the CloudWatch alarms those policies own.
     */
    public void deregisterScalableTarget(String serviceNamespace, String resourceId,
                                         String scalableDimension, String region) {
        if (DynamoDbRegistrationTarget.supports(serviceNamespace, scalableDimension)) {
            synchronized (targetLock(region, serviceNamespace, resourceId, scalableDimension)) {
                deregisterTarget(serviceNamespace, resourceId, scalableDimension, region);
            }
        } else {
            deregisterTarget(serviceNamespace, resourceId, scalableDimension, region);
        }
    }

    private void deregisterTarget(String serviceNamespace, String resourceId,
                                  String scalableDimension, String region) {
        synchronized (targetLock(region, serviceNamespace, resourceId, scalableDimension)) {
            validateTriple(serviceNamespace, resourceId, scalableDimension);
            String key = targetKey(region, serviceNamespace, resourceId, scalableDimension);
            if (targets.get(key).isEmpty()) {
                throw new AwsException("ObjectNotFoundException",
                        "No scalable target found for service namespace: " + serviceNamespace
                                + ", resource ID: " + resourceId
                                + ", scalable dimension: " + scalableDimension, 400);
            }
            for (ScalingPolicy policy : findPolicies(region, serviceNamespace, resourceId, scalableDimension)) {
                deleteAlarms(policy, region);
                policies.delete(policyKey(region, serviceNamespace, resourceId, scalableDimension, policy.getPolicyName()));
            }
            Set<String> actionKeys = scheduledActions.keys().stream()
                    .filter(actionKey -> actionKey.startsWith(key + "::")).collect(Collectors.toSet());
            scheduledActions.deleteAllAtomically(actionKeys);
            targets.deleteAllAtomically(Set.of(key));
            LOG.infov("DeregisterScalableTarget: {0} {1} {2} in {3}",
                    serviceNamespace, resourceId, scalableDimension, region);
        }
    }

    ScheduledAction putScheduledAction(String namespace, String resourceId, String dimension, String name,
                                       String schedule, boolean actionSupplied, Integer min, Integer max,
                                       String timezone, String region, Instant now) {
        return putScheduledAction(namespace, resourceId, dimension, name, schedule, actionSupplied, min, max,
                timezone, null, null, region, now);
    }

    ScheduledAction putScheduledAction(String namespace, String resourceId, String dimension, String name,
                                       String schedule, boolean actionSupplied, Integer min, Integer max,
                                       String timezone, Double startTime, Double endTime, String region,
                                       Instant now) {
        validateTriple(namespace, resourceId, dimension);
        validatePutActionName(name);
        if (schedule != null) {
            validateScheduleSyntax(schedule);
        }
        if (actionSupplied && (min == null && max == null || min != null && min < 0 || max != null && max < 0)) {
            throw new AwsException("ValidationException", "Supply nonnegative capacity bounds with MinCapacity <= MaxCapacity.", 400);
        }
        if (actionSupplied && min != null && max != null && min > max) {
            throw new AwsException("ValidationException", "Maximum capacity cannot be less than minimum capacity", 400);
        }
        if (timezone != null && !ZoneId.getAvailableZoneIds().contains(timezone)) {
            throw new AwsException("ValidationException", "Invalid schedule timezone: " + timezone, 400);
        }
        // Omitted StartTime/EndTime clear the stored window, unlike every other member.
        if (startTime != null && endTime != null && endTime < startTime) {
            throw new AwsException("ValidationException", "StartTime must be before EndTime", 400);
        }
        synchronized (targetLock(region, namespace, resourceId, dimension)) {
            requireTarget(region, namespace, resourceId, dimension);
            String key = policyKey(region, namespace, resourceId, dimension, name);
            ScheduledAction existing = scheduledActions.get(key).orElse(null);
            if (existing == null && schedule == null) {
                throw new AwsException("ValidationException", "Schedule must be set", 400);
            }
            if (existing == null && !actionSupplied) {
                throw new AwsException("ValidationException", "Schedule and ScalableTargetAction are required.", 400);
            }
            ScheduledAction action = existing == null ? new ScheduledAction() : new ScheduledAction(existing);
            if (existing == null) {
                action.setServiceNamespace(namespace);
                action.setResourceId(resourceId);
                action.setScalableDimension(dimension);
                action.setScheduledActionName(name);
                action.setCreationTime(now.getEpochSecond() + now.getNano() / 1_000_000_000.0);
                action.setScheduledActionArn(regionResolver.buildArn("autoscaling", region,
                        AutoScalingResourceType.SCHEDULED_ACTION.prefix() + UUID.randomUUID() + ApplicationAutoScalingArnSegment.RESOURCE.prefix() + namespace + "/" + resourceId
                                + ApplicationAutoScalingArnSegment.SCHEDULED_ACTION_NAME.prefix() + name));
            }
            boolean zoneChanged = timezone != null && !timezone.equals(action.getTimezone());
            if (timezone != null) {
                action.setTimezone(timezone);
            }
            action.setStartTime(startTime);
            action.setEndTime(endTime);
            if (schedule != null || zoneChanged && action.getSchedule().startsWith("at(")) {
                if (schedule != null) {
                    action.setSchedule(schedule);
                }
                // Only at() on executable dimensions fires; other schedules remain stored and described.
                Instant deadline = ("ecs".equals(namespace) || "lambda".equals(namespace)
                        || DynamoDbRegistrationTarget.supports(namespace, dimension))
                        && action.getSchedule().startsWith("at(")
                        ? parseAt(action.getSchedule(), action.getTimezone()) : null;
                action.setDeadline(deadline);
                action.setState(deadline == null ? null
                        : deadline.isBefore(now.truncatedTo(ChronoUnit.SECONDS)) ? State.SKIPPED : State.PENDING);
            }
            if (actionSupplied) {
                action.setMinCapacity(min);
                action.setMaxCapacity(max);
            }
            scheduledActions.putAllAtomically(Map.of(key, action));
            return new ScheduledAction(action);
        }
    }

    public void deleteScheduledAction(String namespace, String resourceId, String dimension, String name, String region) {
        validateTriple(namespace, resourceId, dimension);
        validateDeleteActionName(name);
        synchronized (targetLock(region, namespace, resourceId, dimension)) {
            String key = policyKey(region, namespace, resourceId, dimension, name);
            ScalableTarget target = requireTarget(region, namespace, resourceId, dimension);
            if (scheduledActions.get(key).isEmpty()) {
                String id = AwsArnUtils.afterLastSlash(target.getScalableTargetArn());
                String uuid = id.length() == 32 ? id.replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5") : id;
                throw new AwsException("ObjectNotFoundException", "No scheduled action found for service namespace: "
                        + namespace + ", scalable target ID: " + uuid + ", scheduled action name: " + name, 400);
            }
            scheduledActions.deleteAllAtomically(Set.of(key));
        }
    }

    PaginatedResult<ScheduledAction> describeScheduledActions(String namespace, String resourceId, String dimension,
                                                              List<String> names, Integer maxResults,
                                                              String nextToken, String region) {
        requireNamespace(namespace);
        requireResourceWithDimension(dimension, resourceId != null && !resourceId.isBlank(), false);
        if (dimension != null) {
            validateTriple(namespace, resourceId, dimension);
        }
        requireMaxFifty(names, "scheduledActionNames");
        String prefix = region + "::" + namespace + "::";
        List<ScheduledAction> matching = scheduledActions.scan(key -> key.startsWith(prefix)).stream()
                .filter(a -> resourceId == null || resourceId.equals(a.getResourceId()))
                .filter(a -> dimension == null || dimension.equals(a.getScalableDimension()))
                .filter(a -> names == null || names.isEmpty() || names.contains(a.getScheduledActionName()))
                .map(ScheduledAction::new).sorted(Comparator.comparing(ApplicationAutoScalingService::scheduledActionCursor))
                .toList();
        return signedPage(Pagination.paginate(matching, ApplicationAutoScalingService::scheduledActionCursor,
                pageSize(maxResults, 50, false), decodeNextToken(nextToken, "DescribeScheduledActions"),
                pageNamespace(names, "DescribeScheduledActions", regionResolver.getAccountId(), region, namespace,
                        resourceId, dimension), token -> invalidNextToken("DescribeScheduledActions")));
    }

    private static String scheduledActionCursor(ScheduledAction action) {
        return action.getScheduledActionName() + "\u0000" + action.getResourceId() + "\u0000" + action.getScalableDimension();
    }

    private static void validatePutActionName(String name) {
        validateActionName(name);
    }

    // The model's @pattern for ScheduledActionName, quoted verbatim in the refusal.
    private static final String NAME_PATTERN =
            "(?!((^[ ]+.*)|(.*([\\u0000-\\u001f]|[\\u007f-\\u009f]|[:/|])+.*)|(.*[ ]+$))).+";

    private static void validateActionName(String name) {
        if (name == null) {
            throw new AwsException("ValidationException", "Invalid ScheduledActionName.", 400);
        }
        String violation = SmithyValidationErrors.lengthOutOfRange("scheduledActionName", name, 0, 256);
        if (violation == null && !name.matches(NAME_PATTERN)) {
            violation = SmithyValidationErrors.pattern("scheduledActionName", name, NAME_PATTERN);
        }
        if (violation != null) {
            throw SmithyValidationErrors.validationException(violation);
        }
    }

    private static void validateDeleteActionName(String name) {
        if (name == null || name.isEmpty() || name.codePointCount(0, name.length()) > 1600
                || name.codePoints().anyMatch(c -> !(c == '\t' || c == '\n' || c == '\r'
                        || c >= 0x20 && c <= 0xd7ff || c >= 0xe000 && c <= 0xfffd
                        || c >= 0x10000 && c <= 0x10ffff))) {
            throw new AwsException("ValidationException", "Invalid ScheduledActionName.", 400);
        }
    }

    private CapacityAdjuster scheduledCapacityAdjuster(String namespace, String dimension) {
        if ("ecs".equals(namespace) && "ecs:service:DesiredCount".equals(dimension)) {
            return ecsCapacityAdjuster;
        }
        if ("lambda".equals(namespace) && "lambda:function:ProvisionedConcurrency".equals(dimension)) {
            return lambdaCapacity;
        }
        throw new AwsException("ValidationException",
                "Scheduled actions support ECS desired count and Lambda provisioned concurrency.", 400);
    }

    private static void requireMaxFifty(List<String> values, String member) {
        if (values != null && values.size() > 50) {
            throw new AwsException("ValidationException", "1 validation error detected: Value '["
                    + String.join(", ", values) + "]' at '" + member + "' failed to satisfy constraint: "
                    + "Member must have length less than or equal to 50", 400);
        }
    }

    private static void requireResourceWithDimension(String dimension, boolean hasResource, boolean plural) {
        if (dimension != null && !hasResource) {
            throw new AwsException("ValidationException", "Scalable dimension cannot be provided without "
                    + (plural ? "resource IDs." : "a resource ID."), 400);
        }
    }

    private static final String SCHEDULE_SYNTAX = "Invalid schedule expression. Details: Schedule expressions must "
            + "have the following syntax: rate(<number>\\s?(minutes?|hours?|days?)), cron(<cron_expression>) or "
            + "at(yyyy-MM-dd'T'HH:mm:ss).";
    private static final String CRON_LAYOUT = "the CRON format consists of 6 fields "
            + "([Minutes] [Hours] [Day_of_Month] [Month] [Day_of_Week] [Year]).";
    private static final String[] CRON_FIELD_NAMES =
            {"Minutes", "Hours", "Day_of_Month", "Month", "Day_of_Week", "Year"};
    // ponytail: per-field character classes, not a full Quartz grammar (no range or step arithmetic checks).
    private static final Set<String> MONTHS = Set.of("JAN", "FEB", "MAR", "APR", "MAY", "JUN", "JUL", "AUG", "SEP", "OCT", "NOV", "DEC");
    private static final Set<String> DAYS = Set.of("SUN", "MON", "TUE", "WED", "THU", "FRI", "SAT", "L");
    private static final Pattern LETTER_RUN = Pattern.compile("[A-Za-z]+");
    private static final Pattern[] CRON_FIELDS = {
            Pattern.compile("[0-9,\\-*/]+"), Pattern.compile("[0-9,\\-*/]+"), Pattern.compile("[0-9,\\-*/?LW]+"),
            // Letters are a class here, and the names are checked per run in namesValid: an alternation
            // under + makes Java's matcher recurse once per character.
            Pattern.compile("[0-9,\\-*/A-Za-z]+"), Pattern.compile("[0-9,\\-*/?#A-Za-z]+"),
            Pattern.compile("[0-9,\\-*/]+")};
    private static final Pattern RATE = Pattern.compile("rate\\(\\s*(\\d+)\\s+(minutes?|hours?|days?)\\s*\\)");

    private static void validateScheduleSyntax(String schedule) {
        // AWS caps Schedule at 1600 characters (not 1024); checking first keeps the patterns off huge input.
        String tooLong = SmithyValidationErrors.lengthOutOfRange("schedule", schedule, 1, 1600);
        if (tooLong != null) {
            throw SmithyValidationErrors.validationException(tooLong);
        }
        if (schedule.startsWith("at(")) {
            if (!schedule.matches("at\\(\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\)")) {
                throw new AwsException("ValidationException", SCHEDULE_SYNTAX, 400);
            }
            parseAt(schedule, null);
        } else if (schedule.startsWith("rate(")) {
            Matcher rate = RATE.matcher(schedule);
            if (!rate.matches() || rate.group(1).matches("0+")) {
                throw new AwsException("ValidationException", SCHEDULE_SYNTAX, 400);
            }
        } else if (schedule.startsWith("cron(") && schedule.endsWith(")")) {
            validateCron(schedule.substring(5, schedule.length() - 1));
        } else {
            throw new AwsException("ValidationException", SCHEDULE_SYNTAX, 400);
        }
    }

    private static void validateCron(String body) {
        Matcher token = Pattern.compile("\\S+").matcher(body);
        int index = 0;
        while (token.find()) {
            String field = token.group();
            if (index >= CRON_FIELDS.length) {
                throw cronError(token.start(), "Unexpected token '" + field.toUpperCase(Locale.ROOT)
                        + "' after the Year field, " + CRON_LAYOUT);
            }
            boolean noSpecificValue = field.equals("?") && (index == 2 || index == 4);
            if (!noSpecificValue && !(CRON_FIELDS[index].matcher(field).matches() && namesValid(index, field))
                    || field.equals("?") && !noSpecificValue) {
                throw cronError(token.start(), "Illegal characters for this position: '"
                        + field.toUpperCase(Locale.ROOT) + "'");
            }
            index++;
        }
        if (index < CRON_FIELDS.length) {
            throw cronError(body.length(), "Unexpected end of expression, the " + CRON_FIELD_NAMES[index]
                    + " field is missing, " + CRON_LAYOUT);
        }
    }

    /** Month (3) and day-of-week (4) fields may hold names; every letter run must be one. */
    private static boolean namesValid(int index, String field) {
        if (index != 3 && index != 4) {
            return true;
        }
        Set<String> names = index == 3 ? MONTHS : DAYS;
        Matcher run = LETTER_RUN.matcher(field);
        while (run.find()) {
            if (!names.contains(run.group().toUpperCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static AwsException cronError(int position, String detail) {
        return new AwsException("ValidationException", "Invalid schedule expression. Details: Invalid CRON expression: "
                + "error at position " + position + ", details: " + detail, 400);
    }

    /** Parses an already syntax-checked {@code at(...)} expression in the action's timezone (UTC when unset). */
    private static Instant parseAt(String schedule, String timezone) {
        try {
            return SchedulerExpressionParser.parseAt(schedule, timezone == null ? "UTC" : timezone);
        } catch (DateTimeParseException e) {
            throw new AwsException("ValidationException", "Invalid scheduled date.", 400);
        }
    }

    private ScalableTarget requireTarget(String region, String namespace, String resourceId, String dimension) {
        return targets.get(targetKey(region, namespace, resourceId, dimension))
                .orElseThrow(() -> new AwsException("ObjectNotFoundException", "No scalable target registered for service namespace: " + namespace
                        + ", resource ID: " + resourceId + ", scalable dimension: " + dimension, 400));
    }

    Object targetLock(String region, String namespace, String resourceId, String dimension) {
        int hash = (regionResolver.getAccountId() + "::" + targetKey(region, namespace, resourceId, dimension)).hashCode();
        return targetLocks[Math.floorMod(hash, targetLocks.length)];
    }

    private List<AccountEntry<ScheduledAction>> allScheduledActions() {
        if (scheduledActions instanceof AccountAwareStorageBackend<ScheduledAction> accountAware) {
            return accountAware.scanAllAccountEntries(key -> true);
        }
        return scheduledActions.keys().stream().map(key -> new AccountEntry<>(regionResolver.getAccountId(), key,
                scheduledActions.get(key).orElseThrow())).toList();
    }

    /** Restored overdue occurrences are skipped. Claimed occurrences are never replayed. */
    void recoverScheduledActions(Instant now) {
        for (AccountEntry<ScheduledAction> entry : allScheduledActions()) {
            String region = entry.key().substring(0, entry.key().indexOf("::"));
            RequestScopes.runAs(entry.accountId(), region, () -> {
                ScheduledAction action = entry.value();
                if (action.getState() == State.PENDING && action.getDeadline().isBefore(now)
                        || action.getState() == State.CLAIMED) {
                    ScheduledAction recovered = new ScheduledAction(action);
                    recovered.setState(State.SKIPPED);
                    scheduledActions.putAllAtomically(Map.of(entry.key(), recovered));
                }
            });
        }
    }

    public void runScheduledActions(Instant now) {
        List<AccountEntry<ScheduledAction>> entries = allScheduledActions().stream()
                .filter(e -> e.value().getState() == State.PENDING && !e.value().getDeadline().isAfter(now))
                .sorted(Comparator.comparing((AccountEntry<ScheduledAction> e) -> e.value().getDeadline())
                        .thenComparing(e -> e.value().getScheduledActionName())).toList();
        Set<String> processedTargets = new HashSet<>();
        for (AccountEntry<ScheduledAction> entry : entries) {
            String region = entry.key().substring(0, entry.key().indexOf("::"));
            ScheduledAction candidate = entry.value();
            String targetKey = targetKey(region, candidate.getServiceNamespace(), candidate.getResourceId(),
                    candidate.getScalableDimension());
            if (!processedTargets.add(entry.accountId() + "::" + targetKey)) {
                continue;
            }
            try {
                RequestScopes.runAs(entry.accountId(), region, () -> {
                    ScheduledAction action = entry.value();
                    synchronized (targetLock(region, action.getServiceNamespace(), action.getResourceId(),
                            action.getScalableDimension())) {
                        runTargetScheduledActions(action.getServiceNamespace(), action.getResourceId(),
                                action.getScalableDimension(), region, now);
                    }
                });
            } catch (RuntimeException e) {
                LOG.warnv(e, "Scheduled action {0} failed", entry.key());
            }
        }
    }

    private void runTargetScheduledActions(String namespace, String resourceId, String dimension,
                                           String region, Instant now) {
        String prefix = targetKey(region, namespace, resourceId, dimension) + "::";
        List<ScheduledAction> due = scheduledActions.scan(key -> key.startsWith(prefix)).stream()
                .filter(a -> a.getState() == State.PENDING && !a.getDeadline().isAfter(now))
                .sorted(Comparator.comparing(ScheduledAction::getDeadline)
                        .thenComparing(ScheduledAction::getScheduledActionName)).toList();
        for (ScheduledAction action : due) {
            try {
                executeScheduledAction(prefix + action.getScheduledActionName(), now, region);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Scheduled action {0} failed", action.getScheduledActionName());
            }
        }
    }

    private void executeScheduledAction(String key, Instant now, String region) {
        ScheduledAction stored = scheduledActions.get(key).orElse(null);
        if (stored == null || stored.getState() != State.PENDING || stored.getDeadline().isAfter(now)) {
            return;
        }
        ScheduledAction action = new ScheduledAction(stored);
        ScalableTarget existing = targets.get(targetKey(region, action.getServiceNamespace(), action.getResourceId(),
                action.getScalableDimension())).orElse(null);
        if (existing == null || existing.getSuspendedState().isScheduledScalingSuspended()) {
            action.setState(State.SKIPPED);
            scheduledActions.putAllAtomically(Map.of(key, action));
            return;
        }
        action.setState(State.CLAIMED);
        scheduledActions.putAllAtomically(Map.of(key, new ScheduledAction(action)));
        String description = "Applying scheduled action " + action.getScheduledActionName();
        String failure = null;
        try {
            ScalableTarget target = new ScalableTarget(existing);
            int min = action.getMinCapacity() == null ? target.getMinCapacity() : action.getMinCapacity();
            int max = action.getMaxCapacity() == null ? target.getMaxCapacity() : action.getMaxCapacity();
            if (min > max) {
                throw new AwsException("ValidationException", "Scheduled bounds conflict with the target's current bounds.", 400);
            }
            target.setMinCapacity(min);
            target.setMaxCapacity(max);
            String targetId = targetKey(region, target.getServiceNamespace(), target.getResourceId(),
                    target.getScalableDimension());
            if (DynamoDbRegistrationTarget.supports(target.getServiceNamespace(), target.getScalableDimension())) {
                publishRegistration(targetId, target, region);
            } else {
                targets.putAllAtomically(Map.of(targetId, target));
                CapacityAdjuster adjuster = scheduledCapacityAdjuster(
                        target.getServiceNamespace(), target.getScalableDimension());
                int current = adjuster.getCurrentCapacity(target.getResourceId(), region);
                int desired = Math.max(min, Math.min(max, current));
                if (desired != current) {
                    adjuster.setCapacity(target.getResourceId(), desired, region);
                }
            }
            description = "Setting capacity bounds to " + min + " and " + max;
            action.setState(State.SUCCEEDED);
        } catch (RuntimeException e) {
            action.setState(State.FAILED);
            failure = e.getMessage();
            LOG.warnv(e, "Scheduled action {0} could not complete", action.getScheduledActionName());
        }
        try {
            recordScalingActivity(action.getServiceNamespace(), action.getResourceId(), action.getScalableDimension(),
                    description, "scheduled action " + action.getScheduledActionName(), region,
                    action.getState() == State.SUCCEEDED ? "Successful" : "Failed", failure);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not record activity for scheduled action {0}", action.getScheduledActionName());
        }
        scheduledActions.putAllAtomically(Map.of(key, action));
    }

    // ---------------------------------------------------------------- scaling policies

    public ScalingPolicy putScalingPolicy(String policyName, String policyType, String serviceNamespace,
                                          String resourceId, String scalableDimension,
                                          TargetTrackingConfiguration targetTracking,
                                          StepScalingConfiguration stepScaling, String region) {
        return putScalingPolicy(policyName, policyType, serviceNamespace, resourceId, scalableDimension,
                targetTracking, stepScaling, null, region);
    }

    public ScalingPolicy putScalingPolicy(String policyName, String policyType, String serviceNamespace,
                                          String resourceId, String scalableDimension,
                                          TargetTrackingConfiguration targetTracking,
                                          StepScalingConfiguration stepScaling,
                                          PredictiveScalingConfiguration predictiveScaling, String region) {
        if (DynamoDbRegistrationTarget.supports(serviceNamespace, scalableDimension)) {
            synchronized (targetLock(region, serviceNamespace, resourceId, scalableDimension)) {
                return putScalingPolicyCurrent(policyName, policyType, serviceNamespace, resourceId,
                        scalableDimension, targetTracking, stepScaling, predictiveScaling, region);
            }
        }
        return putScalingPolicyCurrent(policyName, policyType, serviceNamespace, resourceId,
                scalableDimension, targetTracking, stepScaling, predictiveScaling, region);
    }

    private static void requirePredictiveConfiguration(boolean predictive, String serviceNamespace,
                                                       PredictiveScalingConfiguration configuration) {
        if (predictive && !"ecs".equals(serviceNamespace)) {
            throw new AwsException("ValidationException",
                    "Predictive scaling is only supported for the ecs service namespace.", 400);
        }
        PredictiveScalingValidator.validate(predictive, configuration,
                PredictiveScalingValidator.Api.APPLICATION_AUTO_SCALING);
    }

    private ScalingPolicy putScalingPolicyCurrent(String policyName, String policyType, String serviceNamespace,
                                          String resourceId, String scalableDimension,
                                          TargetTrackingConfiguration targetTracking,
                                          StepScalingConfiguration stepScaling,
                                          PredictiveScalingConfiguration predictiveScaling, String region) {
        validateTriple(serviceNamespace, resourceId, scalableDimension);
        requirePolicyName(policyName);
        if (policyType != null && !POLICY_TYPES.contains(policyType)) {
            throw new AwsException("ValidationException",
                    "Unsupported policy type: " + policyType, 400);
        }
        if ("lambda".equals(serviceNamespace) && !"TargetTrackingScaling".equals(policyType)) {
            throw new AwsException("ValidationException",
                    "Lambda provisioned concurrency supports TargetTrackingScaling policies.", 400);
        }
        String key = policyKey(region, serviceNamespace, resourceId, scalableDimension, policyName);
        ScalingPolicy existing = policies.get(key).orElse(null);
        String type = policyType != null ? policyType : existing != null ? existing.getPolicyType() : "StepScaling";
        boolean dynamoPolicy = DynamoDbRegistrationTarget.supports(serviceNamespace, scalableDimension);
        // A DynamoDB target takes target tracking alone, and answers any other type with AccessDeniedException once the
        // target is found, whatever the configuration: DynamoDbTargetTracking.validateAdmission.
        if (!dynamoPolicy || "TargetTrackingScaling".equals(type)) {
            requirePredictiveConfiguration("PredictiveScaling".equals(type), serviceNamespace, predictiveScaling);
        }
        String targetKey = targetKey(region, serviceNamespace, resourceId, scalableDimension);
        if (targets.get(targetKey).isEmpty()) {
            throw new AwsException("ObjectNotFoundException",
                    "No scalable target found for service namespace: " + serviceNamespace
                            + ", resource ID: " + resourceId
                            + ", scalable dimension: " + scalableDimension, 400);
        }

        if (dynamoPolicy) {
            if (policyType == null) {
                if (existing == null) {
                    throw new AwsException("ValidationException", "Scaling policy type must be specified", 400);
                }
                policyType = existing.getPolicyType();
            }
            targetTracking = DynamoDbTargetTracking.resolveConfiguration(targetTracking,
                    existing == null ? null : existing.getTargetTrackingConfiguration());
        }
        ScalingPolicy policy = existing == null ? new ScalingPolicy()
                : dynamoPolicy ? DynamoDbTargetTracking.copyPolicy(existing) : existing;
        policy.setPolicyName(policyName);
        policy.setPolicyType(type);
        policy.setServiceNamespace(serviceNamespace);
        policy.setResourceId(resourceId);
        policy.setScalableDimension(scalableDimension);
        policy.setTargetTrackingConfiguration(targetTracking);
        policy.setStepScalingConfiguration(stepScaling);
        policy.setPredictiveScalingConfiguration(predictiveScaling);
        if (existing == null) {
            policy.setCreationTime(nowEpochSeconds());
            policy.setPolicyArn(buildPolicyArn(region, serviceNamespace, resourceId, policyName));
        }

        if (dynamoPolicy) {
            DynamoDbTargetTracking.validateAdmission(policy);
            if (existing != null && DynamoDbTargetTracking.supports(existing)
                    && DynamoDbTargetTracking.sameTargetTrackingConfiguration(
                            existing.getTargetTrackingConfiguration(), policy.getTargetTrackingConfiguration())) {
                return DynamoDbTargetTracking.copyPolicy(existing);
            }
        }

        try {
            if (DynamoDbTargetTracking.supports(policy)) {
                policy.setAlarms(dynamoDbTargetTracking.createAlarms(policy, existing, region));
                DynamoDbTargetTracking.retainObsoleteAlarms(policy, existing);
            } else {
                if (existing != null) {
                    deleteAlarms(existing, region);
                }
                if ("TargetTrackingScaling".equals(policy.getPolicyType())) {
                    policy.setAlarms(createTargetTrackingAlarms(policy, region));
                } else {
                    policy.setAlarms(new ArrayList<>());
                }
            }
            policies.put(key, policy);
        } catch (RuntimeException failure) {
            if (dynamoPolicy) {
                try {
                    if (existing == null) {
                        policies.delete(key);
                    } else {
                        policies.put(key, existing);
                    }
                } catch (RuntimeException restorationFailure) {
                    failure.addSuppressed(restorationFailure);
                }
                dynamoDbTargetTracking.deleteNewAlarms(policy, existing, region, failure);
                if (existing != null && DynamoDbTargetTracking.supports(existing)) {
                    try {
                        dynamoDbTargetTracking.reconcile(existing, region);
                    } catch (RuntimeException restorationFailure) {
                        failure.addSuppressed(restorationFailure);
                    }
                }
            }
            throw failure;
        }
        if (dynamoPolicy && existing != null && DynamoDbTargetTracking.supports(policy)) {
            try {
                policy = dynamoDbTargetTracking.deleteObsoleteAlarms(policy, region);
            } catch (RuntimeException cleanupFailure) {
                LOG.warnv(cleanupFailure, "Retaining obsolete alarm cleanup for committed policy {0}",
                        policy.getPolicyArn());
            }
        }
        LOG.infov("PutScalingPolicy: {0} ({1}) for {2} {3} in {4}",
                policyName, policy.getPolicyType(), serviceNamespace, resourceId, region);
        return policy;
    }

    public List<ScalingPolicy> describeScalingPolicies(String serviceNamespace, String resourceId,
                                                       String scalableDimension, List<String> policyNames,
                                                       String region) {
        requireNamespace(serviceNamespace);
        requireResourceWithDimension(scalableDimension, resourceId != null && !resourceId.isBlank(), false);
        requireMaxFifty(policyNames, "policyNames");
        String prefix = region + "::" + serviceNamespace + "::";
        return policies.scan(k -> k.startsWith(prefix)).stream()
                .filter(p -> resourceId == null || resourceId.equals(p.getResourceId()))
                .filter(p -> scalableDimension == null || scalableDimension.equals(p.getScalableDimension()))
                .filter(p -> policyNames == null || policyNames.isEmpty() || policyNames.contains(p.getPolicyName()))
                .sorted(Comparator.comparing(ApplicationAutoScalingService::scalingPolicyCursor))
                .toList();
    }

    PaginatedResult<ScalingPolicy> describeScalingPolicies(String serviceNamespace, String resourceId,
                                                           String scalableDimension, List<String> policyNames,
                                                           Integer maxResults, String nextToken, String region) {
        String cursor = decodeNextToken(nextToken, "DescribeScalingPolicies");
        List<ScalingPolicy> matching = describeScalingPolicies(serviceNamespace, resourceId,
                scalableDimension, policyNames, region);
        return signedPage(Pagination.paginate(matching, ApplicationAutoScalingService::scalingPolicyCursor,
                pageSize(maxResults, MAX_POLICY_PAGE_SIZE, true), cursor,
                pageNamespace(policyNames, "DescribeScalingPolicies", region, serviceNamespace,
                        resourceId, scalableDimension),
                token -> invalidNextToken("DescribeScalingPolicies")));
    }

    public void deleteScalingPolicy(String policyName, String serviceNamespace, String resourceId,
                                    String scalableDimension, String region) {
        if (DynamoDbRegistrationTarget.supports(serviceNamespace, scalableDimension)) {
            synchronized (targetLock(region, serviceNamespace, resourceId, scalableDimension)) {
                deleteScalingPolicyCurrent(policyName, serviceNamespace, resourceId, scalableDimension, region);
            }
            return;
        }
        deleteScalingPolicyCurrent(policyName, serviceNamespace, resourceId, scalableDimension, region);
    }

    private void deleteScalingPolicyCurrent(String policyName, String serviceNamespace, String resourceId,
                                    String scalableDimension, String region) {
        validateTriple(serviceNamespace, resourceId, scalableDimension);
        requirePolicyName(policyName);
        String key = policyKey(region, serviceNamespace, resourceId, scalableDimension, policyName);
        ScalingPolicy policy = policies.get(key).orElseThrow(() -> new AwsException("ObjectNotFoundException",
                "No scaling policy found for service namespace: " + serviceNamespace
                        + ", resource ID: " + resourceId
                        + ", scalable dimension: " + scalableDimension
                        + ", policy name: " + policyName, 400));
        deleteAlarms(policy, region);
        policies.delete(key);
        LOG.infov("DeleteScalingPolicy: {0} for {1} {2} in {3}",
                policyName, serviceNamespace, resourceId, region);
    }

    /** The forecast of a predictive scaling policy for the hours from {@code start} to before {@code end}. */
    PredictiveScalingForecaster.Forecast predictiveScalingForecast(String policyName, String serviceNamespace,
                                                                   String resourceId, String scalableDimension,
                                                                   Double start, Double end, String region,
                                                                   Instant now) {
        validateTriple(serviceNamespace, resourceId, scalableDimension);
        requirePolicyName(policyName);
        List<String> missing = new ArrayList<>();
        if (start == null) {
            missing.add(SmithyValidationErrors.notNull("startTime"));
        }
        if (end == null) {
            missing.add(SmithyValidationErrors.notNull("endTime"));
        }
        if (!missing.isEmpty()) {
            throw SmithyValidationErrors.validationException(missing);
        }
        if (!(start < end) || end - start > FORECAST_RANGE.toSeconds()) {
            throw new AwsException("ValidationException",
                    "EndTime must be after StartTime and at most 30 days later.", 400);
        }
        if (start < now.atOffset(ZoneOffset.UTC).minusYears(1).toEpochSecond()) {
            throw new AwsException("ValidationException", "StartTime can be at most one year ago.", 400);
        }
        ScalingPolicy policy = policies
                .get(policyKey(region, serviceNamespace, resourceId, scalableDimension, policyName))
                .filter(found -> found.getPredictiveScalingConfiguration() != null)
                .orElseThrow(() -> new AwsException("ValidationException",
                        "No predictive scaling policy named " + policyName + " was found.", 400));
        return new PredictiveScalingForecaster(cloudWatchMetricsService).forecast(
                policy.getPredictiveScalingConfiguration().metricSpecifications().getFirst(),
                predefined -> predefinedLoadMetric(policy, predefined),
                Instant.ofEpochMilli((long) Math.ceil(policy.getCreationTime() * 1000)),
                Instant.ofEpochMilli(Math.round(start * 1000)), Instant.ofEpochMilli(Math.round(end * 1000)), now,
                region);
    }

    /** The hourly load metric a predefined metric type of predictive scaling stands for. */
    static MetricStat predefinedLoadMetric(ScalingPolicy policy,
                                           PredictiveScalingConfiguration.PredefinedMetric predefined) {
        return switch (predefined.predefinedMetricType()) {
            case "ECSServiceAverageCPUUtilization", "ECSServiceCPUUtilization", "ECSServiceTotalCPUUtilization" ->
                    PredictiveScalingForecaster.hourlySum("AWS/ECS", "CPUUtilization", resolveDimensions(policy));
            case "ECSServiceAverageMemoryUtilization", "ECSServiceMemoryUtilization",
                 "ECSServiceTotalMemoryUtilization" ->
                    PredictiveScalingForecaster.hourlySum("AWS/ECS", "MemoryUtilization", resolveDimensions(policy));
            default -> PredictiveScalingForecaster.requestCount(predefined.resourceLabel());
        };
    }

    // ---------------------------------------------------------------- tagging

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        return findTargetByArn(resourceArn, region).getTags();
    }

    public void tagResource(String resourceArn, Map<String, String> tags, String region) {
        if (tags == null || tags.isEmpty()) {
            throw new AwsException("ValidationException", "Tags are required.", 400);
        }
        ScalableTarget found = findTargetByArn(resourceArn, region);
        synchronized (targetLock(region, found.getServiceNamespace(), found.getResourceId(), found.getScalableDimension())) {
            ScalableTarget target = new ScalableTarget(findTargetByArn(resourceArn, region));
            target.putTags(tags);
            targets.putAllAtomically(Map.of(targetKey(region, target.getServiceNamespace(), target.getResourceId(),
                    target.getScalableDimension()), target));
        }
    }

    public void untagResource(String resourceArn, List<String> tagKeys, String region) {
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("ValidationException", "TagKeys are required.", 400);
        }
        ScalableTarget found = findTargetByArn(resourceArn, region);
        synchronized (targetLock(region, found.getServiceNamespace(), found.getResourceId(), found.getScalableDimension())) {
            ScalableTarget target = new ScalableTarget(findTargetByArn(resourceArn, region));
            target.removeTags(tagKeys);
            targets.putAllAtomically(Map.of(targetKey(region, target.getServiceNamespace(), target.getResourceId(),
                    target.getScalableDimension()), target));
        }
    }

    // ---------------------------------------------------------------- internals

    private ScalableTarget findTargetByArn(String resourceArn, String region) {
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("ValidationException", "ResourceARN is required.", 400);
        }
        String prefix = region + "::";
        return targets.scan(k -> k.startsWith(prefix)).stream()
                .filter(t -> resourceArn.equals(t.getScalableTargetArn()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource not found: " + resourceArn, 400));
    }

    private List<ScalingPolicy> findPolicies(String region, String serviceNamespace, String resourceId,
                                             String scalableDimension) {
        String prefix = region + "::" + serviceNamespace + "::";
        return policies.scan(k -> k.startsWith(prefix)).stream()
                .filter(p -> resourceId.equals(p.getResourceId()))
                .filter(p -> scalableDimension.equals(p.getScalableDimension()))
                .toList();
    }

    static String targetTrackingAlarmName(String resourceId, String kind) {
        String prefix = "TargetTracking-" + resourceId;
        String suffix = "-" + kind + "-" + UUID.randomUUID();
        int available = MAX_ALARM_NAME_LENGTH - suffix.length();
        int prefixLength = Math.min(prefix.codePointCount(0, prefix.length()), available);
        return prefix.substring(0, prefix.offsetByCodePoints(0, prefixLength)) + suffix;
    }

    /**
     * Creates the pair of CloudWatch alarms that AWS provisions on behalf of a target
     * tracking policy. The alarms are real: they show up in DescribeAlarms exactly as they
     * would in AWS. The background evaluator dispatches their supported capacity adapters.
     */
    private List<Alarm> createTargetTrackingAlarms(ScalingPolicy policy, String region) {
        List<Alarm> alarms = new ArrayList<>();
        for (String suffix : List.of("AlarmHigh", "AlarmLow")) {
            String alarmName = targetTrackingAlarmName(policy.getResourceId(), suffix);
            MetricAlarm alarm = new MetricAlarm();
            alarm.setActionsEnabled(true);
            alarm.setAlarmName(alarmName);
            alarm.setAlarmDescription("DO NOT EDIT OR DELETE. For TargetTrackingScaling policy "
                    + policy.getPolicyArn() + ".");
            applyMetricSpecification(alarm, policy);
            alarm.setPeriod(60);
            alarm.setEvaluationPeriods("lambda".equals(policy.getServiceNamespace())
                    || "AlarmHigh".equals(suffix) ? 3 : 15);
            double target = targetValue(policy);
            alarm.setThreshold("lambda".equals(policy.getServiceNamespace()) && "AlarmLow".equals(suffix)
                    ? target * 0.9 : target);
            alarm.setComparisonOperator("AlarmHigh".equals(suffix)
                    ? "GreaterThanThreshold" : "LessThanThreshold");
            alarm.setAlarmActions(List.of(policy.getPolicyArn()));
            cloudWatchMetricsService.putMetricAlarm(alarm, region);
            alarms.add(new Alarm(alarmName, alarm.getAlarmArn()));
        }
        return alarms;
    }

    /**
     * Deletes the policy's alarms one at a time: CloudWatch refuses a whole DeleteAlarms request
     * that names an alarm a composite alarm still names, and the others should go regardless.
     */
    private void deleteAlarms(ScalingPolicy policy, String region) {
        if (!policy.getPendingAlarmDeletions().isEmpty()) {
            try {
                dynamoDbTargetTracking.deleteObsoleteAlarms(policy, region);
            } catch (RuntimeException failure) {
                LOG.debugv(failure, "Could not persist obsolete alarm cleanup for policy {0} in {1}",
                        policy.getPolicyArn(), region);
            }
        }
        for (Alarm alarm : policy.getAlarms()) {
            try {
                cloudWatchMetricsService.deleteAlarms(List.of(alarm.getAlarmName()), region);
            } catch (RuntimeException e) {
                // Alarm cleanup is best-effort: a composite alarm may still name this one.
                LOG.debugv(e, "Could not delete target-tracking alarm {0} in {1}", alarm.getAlarmName(), region);
            }
        }
    }

    /**
     * The alarm needs the same dimensions AWS attaches to the real metric, or the evaluator
     * will never find data an operator pushes in the real ECS shape. Real AWS keys ECS
     * service metrics by {@code ClusterName} + {@code ServiceName}. Lambda's alias metrics
     * use {@code FunctionName} + {@code Resource}.
     */
    static List<Dimension> resolveDimensions(ScalingPolicy policy) {
        if ("ecs".equals(policy.getServiceNamespace()) && policy.getResourceId() != null) {
            String[] parts = policy.getResourceId().split("/");
            if (parts.length == 3 && "service".equals(parts[0])) {
                return List.of(new Dimension("ClusterName", parts[1]), new Dimension("ServiceName", parts[2]));
            }
        }
        if ("lambda".equals(policy.getServiceNamespace())) {
            LambdaCapacityAdjuster.FunctionTarget target = LambdaCapacityAdjuster.parse(policy.getResourceId());
            return List.of(new Dimension("FunctionName", target.name()),
                    new Dimension("Resource", target.name() + ":" + target.qualifier()));
        }
        return List.of();
    }

    /**
     * The alarm must watch the metric the policy scales on, exactly as AWS's own target
     * tracking alarms do, otherwise data published the way AWS (or the caller) publishes it
     * never matches the alarm and the policy never scales. A customized specification
     * carries the caller's namespace, metric name, dimensions and statistic through; a
     * predefined type maps onto the CloudWatch identity its backing service documents.
     */
    private void applyMetricSpecification(MetricAlarm alarm, ScalingPolicy policy) {
        TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
        if (config != null && config.getCustomizedMetricSpecification() != null) {
            applyCustomizedSpecification(alarm, config.getCustomizedMetricSpecification(), policy);
        } else {
            applyPredefinedSpecification(alarm, policy,
                    config == null ? null : config.getPredefinedMetricSpecification());
        }
    }

    private static void applyCustomizedSpecification(MetricAlarm alarm, Map<String, Object> spec,
                                                     ScalingPolicy policy) {
        alarm.setNamespace(metricOrDefault(textValue(spec.get("Namespace")),
                cloudWatchNamespace(policy.getServiceNamespace())));
        alarm.setMetricName(metricOrDefault(textValue(spec.get("MetricName")), "CustomizedMetric"));
        alarm.setDimensions(customizedDimensions(spec));
        alarm.setStatistic(metricOrDefault(textValue(spec.get("Statistic")), "Average"));
        String unit = textValue(spec.get("Unit"));
        if (unit != null) {
            alarm.setUnit(unit);
        }
    }

    private void applyPredefinedSpecification(MetricAlarm alarm, ScalingPolicy policy,
                                              PredefinedMetricSpecification spec) {
        String type = spec == null ? null : spec.getPredefinedMetricType();
        PredefinedMetric metric = type == null ? null : PREDEFINED_METRICS.get(type);
        alarm.setStatistic(metric == null ? "Average" : metric.statistic());
        if (metric != null) {
            alarm.setNamespace(metric.namespace());
            alarm.setMetricName(metric.metricName());
            alarm.setDimensions("ALBRequestCountPerTarget".equals(type)
                    ? resourceLabelDimensions(spec.getResourceLabel()) : resolveDimensions(policy));
        } else {
            alarm.setNamespace(cloudWatchNamespace(policy.getServiceNamespace()));
            alarm.setMetricName(type != null ? type : "CustomizedMetric");
            alarm.setDimensions(resolveDimensions(policy));
        }
    }

    /**
     * The documented CloudWatch identity of each predefined type Floci resolves, exactly as
     * the backing service publishes it: {@code ECSServiceAverageCPUUtilization} and
     * {@code ECSServiceAverageMemoryUtilization} read the AWS/ECS service-level metrics
     * keyed by {@code ClusterName}/{@code ServiceName}, and {@code ALBRequestCountPerTarget}
     * reads the AWS/ApplicationELB per-target request count keyed by the load balancer and
     * target group inside {@code ResourceLabel}. RequestCountPerTarget's only valid
     * CloudWatch statistic is Sum (the value is already the per-minute average across
     * targets), so each mapping carries the statistic the alarm must read. Types without a
     * mapping Floci is certain of
     * are left onto the service namespace's own namespace under the type's name rather than
     * silently pointing at a metric the backing service never publishes.
     */
    private static final Map<String, PredefinedMetric> PREDEFINED_METRICS = Map.of(
            "ECSServiceAverageCPUUtilization", new PredefinedMetric("AWS/ECS", "CPUUtilization", "Average"),
            "ECSServiceAverageMemoryUtilization", new PredefinedMetric("AWS/ECS", "MemoryUtilization", "Average"),
            "LambdaProvisionedConcurrencyUtilization",
            new PredefinedMetric("AWS/Lambda", "ProvisionedConcurrencyUtilization", "Average"),
            "ALBRequestCountPerTarget", new PredefinedMetric("AWS/ApplicationELB", "RequestCountPerTarget", "Sum"));

    private record PredefinedMetric(String namespace, String metricName, String statistic) {
    }

    private static String metricOrDefault(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static String textValue(Object value) {
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static List<Dimension> customizedDimensions(Map<String, Object> spec) {
        List<Dimension> dimensions = new ArrayList<>();
        Object entries = spec.get("Dimensions");
        if (entries instanceof List<?> list) {
            for (Object entry : list) {
                if (entry instanceof Map<?, ?> dimension
                        && dimension.get("Name") instanceof String name
                        && dimension.get("Value") instanceof String value) {
                    dimensions.add(new Dimension(name, value));
                }
            }
        }
        return List.copyOf(dimensions);
    }

    /**
     * AWS's {@code ResourceLabel} for the ALB per-target metric is the tail of the two ARNs,
     * {@code app/{name}/{id}/targetgroup/{name}/{id}}, which are verbatim the {@code
     * LoadBalancer} and {@code TargetGroup} dimension values the metric is published under.
     */
    static List<Dimension> resourceLabelDimensions(String resourceLabel) {
        int split = resourceLabel == null ? -1 : resourceLabel.indexOf("/" + ElbResourceType.TARGET_GROUP.prefix());
        return split <= 0 ? List.of() : List.of(
                new Dimension("LoadBalancer", resourceLabel.substring(0, split)),
                new Dimension("TargetGroup", resourceLabel.substring(split + 1)));
    }

    private static String cloudWatchNamespace(String serviceNamespace) {
        return switch (serviceNamespace) {
            case "ecs" -> "AWS/ECS";
            case "kafka" -> "AWS/Kafka";
            case "dynamodb" -> "AWS/DynamoDB";
            case "lambda" -> "AWS/Lambda";
            case "rds" -> "AWS/RDS";
            case "elasticache" -> "AWS/ElastiCache";
            default -> "AWS/" + serviceNamespace.toUpperCase(Locale.ROOT);
        };
    }

    private static double targetValue(ScalingPolicy policy) {
        TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
        return config != null && config.getTargetValue() != null ? config.getTargetValue() : 0.0d;
    }

    private void validateTriple(String serviceNamespace, String resourceId, String scalableDimension) {
        requireNamespace(serviceNamespace);
        if (resourceId == null || resourceId.isBlank()) {
            throw new AwsException("ValidationException", "ResourceId is required.", 400);
        }
        if (scalableDimension == null || scalableDimension.isBlank()) {
            throw new AwsException("ValidationException", "ScalableDimension is required.", 400);
        }
        if (!SCALABLE_DIMENSIONS.contains(scalableDimension)) {
            throw new AwsException("ValidationException",
                    "Value '" + scalableDimension + "' at 'scalableDimension' failed to satisfy constraint: "
                            + "Member must satisfy enum value set.", 400);
        }
        // AWS refuses a dimension of another namespace as a combination it doesn't support.
        if (!scalableDimension.startsWith(serviceNamespace + ":")) {
            throw new AwsException("ValidationException",
                    "Unsupported service namespace, resource type or scalable dimension", 400);
        }
    }

    private void requireNamespace(String serviceNamespace) {
        if (serviceNamespace == null || serviceNamespace.isBlank()) {
            throw new AwsException("ValidationException", "ServiceNamespace is required.", 400);
        }
        if (!SERVICE_NAMESPACES.contains(serviceNamespace)) {
            throw new AwsException("ValidationException",
                    "Value '" + serviceNamespace + "' at 'serviceNamespace' failed to satisfy constraint: "
                            + "Member must satisfy enum value set.", 400);
        }
    }

    /**
     * The scalable-target ARN must match
     * {@code ^arn:.+:application-autoscaling:.+:[0-9]+:scalable-target/[a-zA-Z0-9-]+$},
     * so the suffix is a dashless UUID.
     */
    private String buildScalableTargetArn(String region) {
        String id = UUID.randomUUID().toString().replace("-", "");
        return regionResolver.buildArn("application-autoscaling", region, ApplicationAutoScalingResourceType.SCALABLE_TARGET.resource(id));
    }

    /**
     * Policy ARNs use the {@code autoscaling} service name — not
     * {@code application-autoscaling} — and embed the resource path and policy name.
     */
    private String buildPolicyArn(String region, String serviceNamespace, String resourceId, String policyName) {
        String resource = AutoScalingResourceType.SCALING_POLICY.prefix() + UUID.randomUUID()
                + ApplicationAutoScalingArnSegment.RESOURCE.prefix() + serviceNamespace + "/" + resourceId
                + ApplicationAutoScalingArnSegment.POLICY_NAME.prefix() + policyName;
        return regionResolver.buildArn("autoscaling", region, resource);
    }

    /**
     * The role a scalable target reports. A namespace whose service has a service-linked role is
     * scaled through that role whatever the request names: AWS reports it for a target registered
     * with a customer role, and for one registered with a role that does not exist. Its name comes
     * from the service-linked role table, which reads it off Application Auto Scaling's ARN
     * reference, and its principal is the namespace in front of Application Auto Scaling's own, as
     * "the service name and the service principal share the same prefix". A namespace the table
     * has no role for, Amazon EMR's, takes the request's, which the API Reference says "is required
     * for services that do not support service-linked roles (such as Amazon EMR)".
     *
     * <p>Every register of such a namespace, an update included, also makes the role in IAM when the
     * account has none: "Application Auto Scaling creates a service-linked role for the target
     * service in your account, if the role does not exist already."
     */
    private String targetRoleArn(String serviceNamespace, String requested) {
        String principal = linkedPrincipal(serviceNamespace);
        Optional<ServiceLinkedRoles.Entry> linked = ServiceLinkedRoles.find(principal);
        if (linked.isPresent()) {
            if (iamService != null) {
                iamService.ensureServiceLinkedRole(principal, null, null);
            }
            return regionResolver.buildGlobalArn("iam",
                    IamResourceType.SERVICE_LINKED_ROLE.prefix() + principal + "/" + linked.get().roleName());
        }
        if (requested == null || requested.isBlank()) {
            throw new AwsException("ValidationException", "Role ARN must be specified", 400);
        }
        return requested;
    }

    private static String linkedPrincipal(String serviceNamespace) {
        return ServicePrincipals.of(serviceNamespace + ".application-autoscaling");
    }

    private static double nowEpochSeconds() {
        Instant now = Instant.now();
        return now.getEpochSecond() + (now.getNano() / 1_000_000 / 1000.0d);
    }

    /**
     * The page size for a {@code MaxResults}, {@code maximum} when it is absent. A value above the
     * maximum is refused, or, where AWS accepts it (DescribeScalingPolicies), held to the maximum.
     */
    private static int pageSize(Integer maxResults, int maximum, boolean clampAboveMaximum) {
        if (maxResults == null) {
            return maximum;
        }
        if (maxResults < 1 || maxResults > maximum && !clampAboveMaximum) {
            throw new AwsException("ValidationException", clampAboveMaximum
                    ? "MaxResults must be at least 1."
                    : "MaxResults must be between 1 and " + maximum + ".", 400);
        }
        return Math.min(maxResults, maximum);
    }

    private static AwsException invalidNextToken(String operation) {
        return new AwsException("InvalidNextTokenException",
                "Invalid NextToken for " + operation + ".", 400);
    }

    private String decodeNextToken(String nextToken, String operation) {
        if (nextToken == null) {
            return null;
        }
        String cursor = pageTokens.cursorOf(nextToken);
        if (cursor == null) {
            throw invalidNextToken(operation);
        }
        return cursor;
    }

    private <T> PaginatedResult<T> signedPage(PaginatedResult<T> page) {
        return new PaginatedResult<>(page.items(),
                page.nextToken() == null ? null : pageTokens.issue(page.nextToken()));
    }

    private static String scalableTargetCursor(ScalableTarget target) {
        return target.getResourceId() + "\u0000" + target.getScalableDimension();
    }

    private static String scalingPolicyCursor(ScalingPolicy policy) {
        return policy.getPolicyName() + "\u0000" + policy.getResourceId()
                + "\u0000" + policy.getScalableDimension();
    }

    private static String pageNamespace(List<String> filters, String... fields) {
        List<String> normalized = filters == null ? List.of() : filters.stream().distinct().sorted().toList();
        String namespace = Pagination.lengthPrefixedScope("", "", fields) + normalized.size() + ":";
        return Pagination.lengthPrefixedScope(namespace, "", normalized.toArray(String[]::new));
    }

    private static String targetKey(String region, String serviceNamespace, String resourceId,
                                    String scalableDimension) {
        return region + "::" + serviceNamespace + "::" + scalableDimension + "::" + resourceId;
    }

    private static String policyKey(String region, String serviceNamespace, String resourceId,
                                    String scalableDimension, String policyName) {
        return targetKey(region, serviceNamespace, resourceId, scalableDimension) + "::" + policyName;
    }

    Optional<ScalableTarget> findTarget(String region, String serviceNamespace, String resourceId,
                                        String scalableDimension) {
        return targets.get(targetKey(region, serviceNamespace, resourceId, scalableDimension));
    }

    @Override
    public String namespace() {
        return "application-autoscaling";
    }

    /**
     * The ARN of the caller's scalable target in the Region named by its service namespace, resource id and scalable
     * dimension, in that order, which ends in the id it was registered with, as its handlers look it up.
     */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        if (!"ScalableTarget".equals(type) || names.size() != 3) {
            return Optional.empty();
        }
        return findTarget(region, names.get(0), names.get(1), names.get(2)).map(ScalableTarget::getScalableTargetArn);
    }

    /**
     * The tags held on the scalable target whose ARN is {@code arn}, read in place where its handlers find it: among
     * the targets of the account and Region the ARN names, a pre-multi-account one of the default account included,
     * matched on the whole ARN. Tagging stores a copy of the target, so the read is of one whole set. Empty for an ARN
     * naming no target.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "application-autoscaling")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        if (account.isEmpty()) {
            return Map.of();
        }
        String prefix = parsed.region() + "::";
        List<ScalableTarget> held;
        if (targets instanceof AccountAwareStorageBackend<ScalableTarget> aware) {
            String scoped = AccountAwareStorageBackend.rawKey(account, prefix);
            boolean legacyToo = account.equals(aware.defaultAccountId());
            held = aware.scanRaw(key -> key.startsWith(scoped)
                    || (legacyToo && !AccountAwareStorageBackend.hasAccountPrefix(key) && key.startsWith(prefix)));
        } else {
            held = targets.scan(key -> key.startsWith(prefix));
        }
        Map<String, String> tags = new LinkedHashMap<>();
        held.stream().filter(target -> arn.equals(target.getScalableTargetArn())).findFirst()
                .ifPresent(target -> target.getTags().forEach((key, value) -> {
                    if (key != null && value != null) {
                        tags.put(key, value);
                    }
                }));
        return tags;
    }

    /**
     * Looked up by {@link ScalingPolicyAlarmActionHandler} when an alarm's AlarmActions references
     * a scaling-policy ARN, and by the CloudFormation provisioner, whose physical id for a policy
     * is that ARN while deleting one takes the triple plus the policy name.
     */
    public Optional<ScalingPolicy> findPolicyByArn(String policyArn, String region) {
        String prefix = region + "::";
        return policies.scan(k -> k.startsWith(prefix)).stream()
                .filter(p -> policyArn.equals(p.getPolicyArn()))
                .findFirst();
    }

    void executeDynamoDbPolicy(ScalingPolicy policy, ScalableTarget target, MetricAlarm alarm,
                              double metricValue, String region) {
        synchronized (targetLock(region, policy.getServiceNamespace(), policy.getResourceId(),
                policy.getScalableDimension())) {
            ScalingPolicy current = findPolicyByArn(policy.getPolicyArn(), region).orElse(null);
            if (current == null || !DynamoDbTargetTracking.supports(current)) {
                return;
            }
            ScalableTarget currentTarget = findTarget(region, current.getServiceNamespace(),
                    current.getResourceId(), current.getScalableDimension()).orElse(null);
            if (currentTarget != null) {
                dynamoDbTargetTracking.execute(current, currentTarget, alarm, metricValue, region);
            }
        }
    }

    /** Each candidate is re-read under its owner and target lock before any alarm publication. */
    public void reconcileDynamoDbPolicies(Instant ignored) {
        List<AccountEntry<ScalingPolicy>> entries;
        if (policies instanceof AccountAwareStorageBackend<ScalingPolicy> accountAware) {
            entries = accountAware.scanAllAccountEntries(key -> true);
        } else {
            entries = policies.keys().stream().map(key -> new AccountEntry<>(regionResolver.getAccountId(), key,
                    policies.get(key).orElseThrow())).toList();
        }
        for (AccountEntry<ScalingPolicy> entry : entries) {
            ScalingPolicy candidate = entry.value();
            if (!DynamoDbTargetTracking.supports(candidate)) {
                continue;
            }
            int separator = entry.key().indexOf("::");
            if (separator <= 0) {
                continue;
            }
            String region = entry.key().substring(0, separator);
            try {
                RequestScopes.runAs(entry.accountId(), region, () -> {
                    synchronized (targetLock(region, candidate.getServiceNamespace(), candidate.getResourceId(),
                            candidate.getScalableDimension())) {
                        ScalingPolicy current = policies.get(entry.key()).orElse(null);
                        if (current == null || !candidate.getPolicyArn().equals(current.getPolicyArn())
                                || !DynamoDbTargetTracking.supports(current)
                                || findTarget(region, current.getServiceNamespace(), current.getResourceId(),
                                        current.getScalableDimension()).isEmpty()) {
                            return;
                        }
                        dynamoDbTargetTracking.reconcile(current, region);
                    }
                });
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not reconcile DynamoDB scaling policy {0}", candidate.getPolicyArn());
            }
        }
    }

    /** Persists a policy after the control loop stamps a cooldown timestamp on it. */
    void savePolicy(ScalingPolicy policy, String region) {
        String key = policyKey(region, policy.getServiceNamespace(), policy.getResourceId(),
                policy.getScalableDimension(), policy.getPolicyName());
        // A policy deleted while the control loop was changing capacity stays deleted.
        if (policies.get(key).isPresent()) {
            policies.put(key, policy);
        }
    }

    /** Records that the control loop changed capacity, mirroring what AWS reports through
     * DescribeScalingActivities. */
    void recordScalingActivity(ScalingPolicy policy, String description, String cause, String region) {
        recordScalingActivity(policy.getServiceNamespace(), policy.getResourceId(), policy.getScalableDimension(),
                description, cause, region, "Successful", null);
    }

    private void recordScalingActivity(String serviceNamespace, String resourceId, String dimension,
                                       String description, String cause, String region,
                                       String status, String statusMessage) {
        ScalingActivity activity = new ScalingActivity();
        activity.setActivityId(UUID.randomUUID().toString());
        activity.setServiceNamespace(serviceNamespace);
        activity.setResourceId(resourceId);
        activity.setScalableDimension(dimension);
        activity.setDescription(description);
        activity.setCause(cause);
        double now = nowEpochSeconds();
        activity.setStartTime(now);
        activity.setEndTime(now);
        activity.setStatusCode(status);
        activity.setStatusMessage(statusMessage);
        String key = region + "::" + serviceNamespace + "::" + dimension
                + "::" + resourceId + "::" + activity.getActivityId();
        activities.putAllAtomically(Map.of(key, activity));
        LOG.infov("Scaling activity for {0}: {1}", resourceId, description);
    }

    public List<ScalingActivity> describeScalingActivities(String serviceNamespace, String resourceId,
                                                            String scalableDimension, String region) {
        requireNamespace(serviceNamespace);
        requireResourceWithDimension(scalableDimension, resourceId != null && !resourceId.isBlank(), false);
        String prefix = region + "::" + serviceNamespace + "::";
        return activities.scan(k -> k.startsWith(prefix)).stream()
                .filter(a -> resourceId == null || resourceId.equals(a.getResourceId()))
                .filter(a -> scalableDimension == null || scalableDimension.equals(a.getScalableDimension()))
                .sorted(Comparator.comparingDouble(ScalingActivity::getStartTime).reversed())
                .toList();
    }
}
