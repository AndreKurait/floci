package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.concurrent.KeyedWorkQueue;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.autoscaling.AutoScalingNotifications.Type;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLaunchRequest;
import io.floci.aws.services.autoscaling.model.InstanceLaunchResult;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.InstanceRefreshLaunch;
import io.floci.aws.services.autoscaling.model.InstanceRefreshReplacement;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.ec2.EbsKeyUser;
import io.floci.aws.services.ec2.Ec2InstanceLaunchSettings;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2UserDataDecoder;
import io.floci.aws.services.ec2.LaunchAddresses;
import io.floci.aws.services.ec2.LaunchingGroup;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elb.ElbClassicService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.aws.services.ssm.SsmCommandService;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@ApplicationScoped
public class AutoScalingReconciler {

    private static final Logger LOG = Logger.getLogger(AutoScalingReconciler.class);
    /** The launch failures that leave something to retry once EC2 has capacity again. */
    private static final Set<String> CAPACITY_ERRORS =
            Set.of("InsufficientInstanceCapacity", "ReservationCapacityExceeded");

    /** "The actual instance count is limited to 100 instances per launch", in LaunchInstances' model. */
    private static final int MAX_INSTANCES_PER_LAUNCH = 100;

    private static final String SCALE_OUT_CAUSE = "An instance was started in response to a desired capacity change.";
    private static final String LAUNCH_ABANDONED = "The instance stopped before it came into service.";
    static final int MAX_PENDING_CHANGES = 4096;

    /** The codes DescribeLaunchTemplates raises for a name or id of no template, be it one none can have. */
    private static final Set<String> LAUNCH_TEMPLATE_NOT_FOUND_CODES =
            Set.of("InvalidLaunchTemplateName.NotFoundException", "InvalidLaunchTemplateName.MalformedException",
                    "InvalidLaunchTemplateId.NotFound");

    /** EC2 states in which a launch that never came up is given up on. */
    private static final Set<String> ABANDONED_LAUNCH_STATES =
            Set.of("shutting-down", "terminated", "stopping", "stopped");

    /**
     * EC2 states of an instance that is already going away. A stopped instance still exists and
     * still needs terminating, so it is not one of them.
     */
    private static final Set<String> TERMINATED_STATES = Set.of("shutting-down", "terminated");

    /** The error EC2 answers, rather than an empty list, for an instance id it has no record of. */
    private static final String INSTANCE_NOT_FOUND = "InvalidInstanceID.NotFound";

    /** The Activity StatusMessage limit (XmlStringMaxLen255). */
    private static final int STATUS_MESSAGE_MAX_LENGTH = 255;

    private final AutoScalingService asgService;
    private final Ec2Service ec2Service;
    private final ElbV2Service elbV2Service;
    private final ElbClassicService elbClassicService;
    private final SsmCommandService ssmCommandService;
    private final AutoScalingNotifications notifications;
    private final ScheduledExecutorService scheduler;
    private final Clock clock;
    private final KeyedWorkQueue<AutoScalingGroupChanged> changes;
    private String repairCursor;
    private final ExecutorService launchWaiters = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<PendingLaunch> pendingLaunches = ConcurrentHashMap.newKeySet();

    private record PendingLaunch(AutoScalingGroupChanged group, String instanceId) {}

    @Inject
    AutoScalingReconciler(AutoScalingService asgService, Ec2Service ec2Service,
                          ElbV2Service elbV2Service, ElbClassicService elbClassicService,
                          SsmCommandService ssmCommandService, AutoScalingNotifications notifications) {
        this(asgService, ec2Service, elbV2Service, elbClassicService, ssmCommandService, notifications,
                Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "asg-reconciler")), Clock.systemUTC());
    }

    /** With the clock launch lifecycle actions start and time out on, the one the service was given. */
    AutoScalingReconciler(AutoScalingService asgService, Ec2Service ec2Service,
                          ElbV2Service elbV2Service, ElbClassicService elbClassicService,
                          SsmCommandService ssmCommandService, AutoScalingNotifications notifications,
                          ScheduledExecutorService scheduler, Clock clock) {
        this.clock = clock;
        this.asgService = asgService;
        this.ec2Service = ec2Service;
        this.elbV2Service = elbV2Service;
        this.elbClassicService = elbClassicService;
        this.ssmCommandService = ssmCommandService;
        this.notifications = notifications;
        this.scheduler = scheduler;
        this.changes = new KeyedWorkQueue<>("asg-work", 4, MAX_PENDING_CHANGES,
                change -> RequestScopes.runAs(change.accountId(), change.region(),
                        () -> reconcileChangedGroup(change)));
    }

    @PostConstruct
    void start() {
        scheduler.scheduleWithFixedDelay(this::requestAll, 5, 10, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
        launchWaiters.shutdownNow();
        changes.close();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        // Stop replacement launches before EC2 drains its workers and removes containers.
        stop();
    }

    void onStart(@Observes StartupEvent event) {
        LOG.debug("Auto Scaling reconciler initialized");
    }

    void onGroupChanged(@Observes AutoScalingGroupChanged change) {
        changes.submit(change);
    }

    void requestAll() {
        try {
            Map<String, AccountAwareStorageBackend.AccountEntry<AutoScalingGroup>> page =
                    asgService.repairInventoryPage(repairCursor, MAX_PENDING_CHANGES);
            if (page.isEmpty()) {
                repairCursor = null;
                return;
            }
            for (Map.Entry<String, AccountAwareStorageBackend.AccountEntry<AutoScalingGroup>> row : page.entrySet()) {
                AccountAwareStorageBackend.AccountEntry<AutoScalingGroup> entry = row.getValue();
                AutoScalingGroup group = entry.value();
                if (group != null && group.getRegion() != null && group.getAutoScalingGroupName() != null) {
                    AutoScalingGroupChanged change = new AutoScalingGroupChanged(entry.accountId(),
                            group.getRegion(), group.getAutoScalingGroupName());
                    if (!changes.submit(change)) {
                        // Keep the rejected row after the cursor so the next sweep retries it.
                        return;
                    }
                }
                repairCursor = row.getKey();
            }
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not schedule Auto Scaling repair; the next sweep will retry");
        }
    }

    private void reconcileChangedGroup(AutoScalingGroupChanged change) {
        try {
            for (AutoScalingGroup group : asgService.describeAutoScalingGroups(
                    change.region(), List.of(change.name()))) {
                reconcile(group);
            }
        } catch (Exception error) {
            LOG.warnv(error, "Reconcile failed for changed ASG {0} in account {1}",
                    change.name(), change.accountId());
        }
    }

    void reconcileAll() {
        Set<String> accountIds;
        try {
            accountIds = asgService.autoScalingGroupAccountIds();
        } catch (Exception e) {
            LOG.warnv("Could not enumerate Auto Scaling group accounts: {0}", e.getMessage());
            return;
        }
        for (String accountId : accountIds) {
            RequestScopes.runAs(accountId, () -> reconcileAccount(accountId));
        }
    }

    private void reconcileAccount(String accountId) {
        try {
            for (AutoScalingGroup asg : asgService.describeAutoScalingGroups(null, null)) {
                try {
                    reconcile(asg);
                } catch (Exception e) {
                    LOG.warnv(e, "Reconcile failed for ASG {0} in account {1}",
                            asg.getAutoScalingGroupName(), accountId);
                }
            }
        } catch (Exception e) {
            LOG.warnv("Could not reconcile Auto Scaling groups in account {0}: {1}", accountId, e.getMessage());
        }
    }

    public void reconcile(AutoScalingGroup asg) {
        // EKS owns the capacity of a managed node group's group. Its instance is the cluster's node, which
        // Auto Scaling never launches, terminates or replaces.
        if (asg.isEksManaged()) {
            return;
        }
        if (AutoScalingService.isDeletionAccepted(asg)) {
            asgService.resumeDeletion(asg);
            return;
        }
        asgService.reconcileIfPresent(asg, () -> {
            settleStandbyMoves(asg);
            asgService.settleLaunchLifecycleActions(asg, clock.instant());
            asgService.markImpairedInstances(asg, ec2Service::failedStatusChecks, ec2Service::failsStatusCheckNow);
            asgService.selectUnhealthyInstances(asg);
            removeTerminatingInstances(asg);
            removeStaleInstances(asg);
            promoteReadyInstances(asg);
            linkReplacedInstances(asg);
            retireReplacedInstances(asg);
            reconcileRefreshReplacements(asg);
            InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
            if (refresh != null && "Cancelling".equals(refresh.getStatus())) {
                // Before the group's own scale-out, whose failure must not hold the cancellation back.
                asgService.completeInstanceRefreshIfSettled(asg.getRegion(), asg.getAutoScalingGroupName());
            }

            long activeCapacity = lastingCapacity(asg);
            long reservedCapacity = reservedRefreshCapacity(asg);
            int desired = asg.getDesiredCapacity();
            if (activeCapacity + reservedCapacity < desired && !asg.getSuspendedProcesses().contains("Launch")) {
                long launches = desired - activeCapacity - reservedCapacity;
                int surplus = asgService.replacementSurplus(asg);
                if (surplus > 0) {
                    launches = Math.min(launches, desired + surplus - activeCapacity(asg));
                }
                if (launches > 0 && !scaleOut(asg, (int) launches)) {
                    return;
                }
                // A synchronous EC2 launch can already be running. Observe that state
                // now instead of imposing another periodic-reconciliation interval.
                promoteReadyInstances(asg);
            } else if (activeCapacity > desired && !asg.getSuspendedProcesses().contains("Terminate")) {
                scaleIn(asg, (int) (activeCapacity - desired));
            }
            if (asgService.saveAutoScalingGroupIfPresent(asg)) {
                asgService.completeInstanceRefreshIfSettled(asg.getRegion(), asg.getAutoScalingGroupName());
            }
        });
    }

    private static boolean refreshPaused(AutoScalingGroup asg) {
        return asg.getSuspendedProcesses().contains("InstanceRefresh")
                || asg.getSuspendedProcesses().contains("Launch")
                || asg.getSuspendedProcesses().contains("Terminate");
    }

    // A refresh being cancelled starts no launch, so there is nothing of it to pause.
    private static boolean refreshHeld(AutoScalingGroup asg, InstanceRefresh refresh) {
        return !"Cancelling".equals(refresh.getStatus()) && refreshPaused(asg);
    }

    private boolean pausedRefreshOwns(AutoScalingGroup asg, String instanceId) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        boolean terminateSuspended = asg.getSuspendedProcesses().contains("Terminate");
        return refresh != null && (terminateSuspended || refreshHeld(asg, refresh)) && refresh.getReplacements() != null
                && refresh.getReplacements().stream()
                .anyMatch(replacement -> instanceId.equals(replacement.getOriginalInstanceId()));
    }

    /**
     * The active capacity without the instances that go once what replaces them is in service: those of a refresh
     * whose replacement is launched, and the unhealthy ones of a group that launches before it terminates.
     */
    private long lastingCapacity(AutoScalingGroup asg) {
        Set<String> leaving = new HashSet<>();
        asg.getInstances().stream()
                .filter(instance -> isActiveLifecycleState(instance.getLifecycleState()))
                .filter(instance -> AutoScalingService.isActiveMember(asg, instance.getReplacedBy()))
                .forEach(instance -> leaving.add(instance.getInstanceId()));
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh != null && refresh.isLaunchBeforeTerminate()) {
            refresh.getReplacements().stream()
                    .filter(replacement -> AutoScalingService.isActiveMember(asg,
                            replacement.getReplacementInstanceId()))
                    .map(InstanceRefreshReplacement::getOriginalInstanceId)
                    .filter(original -> AutoScalingService.isActiveMember(asg, original))
                    .forEach(leaving::add);
        }
        if (asgService.replacementSurplus(asg) > 0) {
            AutoScalingService.markedUnhealthy(asg).forEach(instance -> leaving.add(instance.getInstanceId()));
        }
        return activeCapacity(asg) - leaving.size();
    }

    private long reservedRefreshCapacity(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || refresh.getReplacements() == null) {
            return 0;
        }
        return refresh.getReplacements().stream()
                .filter(replacement -> !replacement.isComplete())
                .filter(replacement -> !AutoScalingService.isActiveMember(asg, replacement.getOriginalInstanceId()))
                .filter(replacement -> asg.getInstances().stream().noneMatch(instance ->
                        instance.getInstanceId().equals(replacement.getReplacementInstanceId())
                                && isActiveLifecycleState(instance.getLifecycleState())))
                .count();
    }

    private void reconcileRefreshReplacements(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || refresh.getReplacements() == null || refreshHeld(asg, refresh)) {
            return;
        }
        boolean cancelling = "Cancelling".equals(refresh.getStatus());
        Map<String, List<Instance>> acceptedLaunches = null;
        for (InstanceRefreshReplacement replacement : refresh.getReplacements()) {
            if (replacement.isComplete()) {
                continue;
            }
            AsgInstance launchedInstance = asg.getInstances().stream()
                    .filter(instance -> instance.getInstanceId().equals(replacement.getReplacementInstanceId()))
                    .findFirst().orElse(null);
            if (launchedInstance != null) {
                if ("InService".equals(launchedInstance.getLifecycleState())
                        && !AutoScalingService.awaitsRetirement(asg, replacement)) {
                    replacement.setPhase("Complete");
                    asgService.saveInstanceRefresh(refresh);
                }
                continue;
            }
            AsgInstance original = originalOf(asg, replacement);
            boolean inStandby = original != null
                    && AutoScalingService.STANDBY_STATES.contains(original.getLifecycleState());
            if (cancelling && AutoScalingService.isActiveMember(asg, replacement.getOriginalInstanceId())) {
                // Its replacement has gone, and a refresh being cancelled launches no other: the original stays.
                replacement.setPhase("NoLongerRequired");
                asgService.saveInstanceRefresh(refresh);
                continue;
            }
            if (original != null && !inStandby && (cancelling || !hasRoomToReplace(asg, refresh, replacement))) {
                continue;
            }
            if (acceptedLaunches == null) {
                acceptedLaunches = acceptedLaunches(asg);
            }
            List<Instance> accepted = acceptedLaunches.getOrDefault(replacement.getLaunchClientToken(), List.of());
            List<Instance> existing = accepted.stream().filter(instance -> isLive(instance.getInstanceId())).toList();
            // Once cancelled, what the refresh has not launched is left to the group's desired capacity.
            if (existing.isEmpty() && (inStandby || original == null
                    && (cancelling || lastingCapacity(asg) >= asg.getDesiredCapacity()))) {
                replacement.setPhase("NoLongerRequired");
                asgService.saveInstanceRefresh(refresh);
                continue;
            }
            if (existing.isEmpty() && !accepted.isEmpty()) {
                // EC2 would answer the same token with the instance that no longer runs.
                replacement.setLaunchClientToken(UUID.randomUUID().toString());
            }
            launchReplacement(asg, refresh, replacement, existing, acceptedLaunches);
        }
    }

    private static AsgInstance originalOf(AutoScalingGroup asg, InstanceRefreshReplacement replacement) {
        return asg.getInstances().stream()
                .filter(instance -> instance.getInstanceId().equals(replacement.getOriginalInstanceId()))
                .findFirst().orElse(null);
    }

    private boolean isLive(String instanceId) {
        return ec2Service.instanceContainerLiveness(instanceId) != ContainerLiveness.NOT_RUNNING;
    }

    /** Whether the replacement of an instance that stays in service meanwhile can be launched now. */
    private boolean hasRoomToReplace(AutoScalingGroup asg, InstanceRefresh refresh,
                                     InstanceRefreshReplacement replacement) {
        // A refresh that started this way goes on, one instance at a time if nothing asks for it any more.
        int surplus = Math.max(1, asgService.refreshSurplus(asg, refresh));
        return refresh.isLaunchBeforeTerminate()
                && AutoScalingService.isActiveMember(asg, replacement.getOriginalInstanceId())
                && activeCapacity(asg) < asg.getDesiredCapacity() + surplus;
    }

    /** Notes on each original of the group's refresh the replacement that is in service for it. */
    private void linkReplacedInstances(AutoScalingGroup asg) {
        InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
        if (refresh == null || !refresh.isLaunchBeforeTerminate() || refreshHeld(asg, refresh)) {
            return;
        }
        for (InstanceRefreshReplacement replacement : refresh.getReplacements()) {
            AsgInstance original = originalOf(asg, replacement);
            if (original != null && isInService(asg, replacement.getReplacementInstanceId())) {
                original.setReplacedBy(replacement.getReplacementInstanceId());
            }
        }
    }

    /**
     * Has each instance leave whose replacement is in service and running. One whose replacement has gone, or that has
     * moved to standby, stays.
     */
    private void retireReplacedInstances(AutoScalingGroup asg) {
        if (asg.getSuspendedProcesses().contains("Terminate")) {
            return;
        }
        boolean retired = false;
        for (AsgInstance instance : asg.getInstances()) {
            String successor = instance.getReplacedBy();
            if (successor == null || "Terminating".equals(instance.getLifecycleState())) {
                continue;
            }
            if (!isActiveLifecycleState(instance.getLifecycleState())
                    || !AutoScalingService.isActiveMember(asg, successor)) {
                instance.setReplacedBy(null);
            } else if (isInService(asg, successor) && isLive(successor)) {
                instance.setLifecycleState("Terminating");
                retired = true;
            }
        }
        if (retired) {
            // Saved first, so that a stop in between still has them leave.
            asgService.saveAutoScalingGroupIfPresent(asg);
            removeTerminatingInstances(asg);
        }
    }

    private static boolean isInService(AutoScalingGroup asg, String instanceId) {
        return asg.getInstances().stream().anyMatch(instance -> instance.getInstanceId().equals(instanceId)
                && "InService".equals(instance.getLifecycleState()));
    }

    private void launchReplacement(AutoScalingGroup asg, InstanceRefresh refresh,
                                   InstanceRefreshReplacement replacement, List<Instance> existing,
                                   Map<String, List<Instance>> acceptedLaunches) {
        replacement.setPhase("AwaitingReplacement");
        asgService.saveInstanceRefresh(refresh);
        List<String> launched = launchInstances(asg, refresh, replacement, existing, acceptedLaunches);
        if (!launched.isEmpty()) {
            replacement.setReplacementInstanceId(launched.getFirst());
            replacement.setPhase("Warming");
            asgService.saveInstanceRefresh(refresh);
        }
    }

    /**
     * Takes into the group the replacements EC2 launched for its refresh that the group never recorded, as when Floci
     * stopped in between, so that stopping the refresh accounts for them. Launches nothing.
     */
    void recoverRefreshLaunches(String region, String asgName) {
        for (AutoScalingGroup asg : asgService.describeAutoScalingGroups(region, List.of(asgName))) {
            asgService.reconcileIfPresent(asg, () -> {
                InstanceRefresh refresh = asgService.activeInstanceRefresh(asg);
                if (refresh == null || refresh.getReplacements() == null) {
                    return;
                }
                Set<String> members = asg.getInstances().stream().map(AsgInstance::getInstanceId)
                        .collect(Collectors.toSet());
                List<InstanceRefreshReplacement> unrecorded = refresh.getReplacements().stream()
                        .filter(replacement -> !replacement.isComplete())
                        .filter(replacement -> refresh.isLaunchBeforeTerminate()
                                || !members.contains(replacement.getOriginalInstanceId()))
                        .filter(replacement -> replacement.getReplacementInstanceId() == null
                                || !members.contains(replacement.getReplacementInstanceId()))
                        .toList();
                if (unrecorded.isEmpty()) {
                    return;
                }
                Map<String, List<Instance>> acceptedLaunches = acceptedLaunches(asg);
                for (InstanceRefreshReplacement replacement : unrecorded) {
                    List<Instance> existing = acceptedLaunches.get(replacement.getLaunchClientToken());
                    if (existing != null) {
                        launchReplacement(asg, refresh, replacement, existing, acceptedLaunches);
                    }
                }
            });
        }
    }

    /**
     * Finishes each move into standby: the instance leaves the group's target groups and Classic load
     * balancers, then becomes Standby. A move whose instance left its transient state some other way, such
     * as being terminated or refreshed, is cancelled. A move out of standby is finished by
     * {@link #promoteReadyInstances} once the instance is running.
     */
    private void settleStandbyMoves(AutoScalingGroup asg) {
        List<AsgInstance> entering = new ArrayList<>();
        List<AsgInstance> interrupted = new ArrayList<>();
        for (AsgInstance instance : asg.getInstances()) {
            if ("EnteringStandby".equals(instance.getLifecycleState())) {
                entering.add(instance);
            } else if (instance.getStandbyActivityId() != null && !"Pending".equals(instance.getLifecycleState())) {
                interrupted.add(instance);
            }
        }
        if (entering.isEmpty() && interrupted.isEmpty()) {
            return;
        }
        if (!entering.isEmpty()) {
            List<String> instanceIds = entering.stream().map(AsgInstance::getInstanceId).toList();
            AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
            AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
            for (AsgInstance instance : entering) {
                instance.setLifecycleState("Standby");
                if (instance.getStandbyActivityId() != null) {
                    asgService.completeActivity(instance.getStandbyActivityId(), "Successful", null);
                    instance.setStandbyActivityId(null);
                }
            }
            LOG.infov("ASG {0}: instance(s) {1} are now in Standby", asg.getAutoScalingGroupName(), instanceIds);
        }
        asgService.cancelStandbyMoves(interrupted);
        asgService.saveAutoScalingGroupIfPresent(asg);
    }

    static long activeCapacity(AutoScalingGroup asg) {
        return asg.getInstances().stream()
                .filter(instance -> isActiveLifecycleState(instance.getLifecycleState()))
                .count();
    }

    private record CompletedLaunch(AsgInstance member, Instance instance, ScalingActivity activity) {}

    private void promoteReadyInstances(AutoScalingGroup asg) {
        boolean changed = false;
        List<CompletedLaunch> completed = new ArrayList<>();
        for (AsgInstance asgInst : asg.getInstances()) {
            if (!"Pending".equals(asgInst.getLifecycleState())
                    && !"Pending:Proceed".equals(asgInst.getLifecycleState())) {
                continue;
            }
            try {
                List<Instance> ec2Instances = ec2Service
                        .describeInstances(asg.getRegion(), List.of(asgInst.getInstanceId()), null)
                        .stream().flatMap(r -> r.getInstances().stream()).collect(Collectors.toList());
                if (ec2Instances.isEmpty()) {
                    continue;
                }
                String ec2State = ec2Instances.get(0).getState().getName();
                if ("pending".equals(ec2State)) {
                    watchPendingLaunch(asg, ec2Instances.getFirst());
                }
                if ("running".equals(ec2State)) {
                    boolean returningFromStandby = asgInst.getStandbyActivityId() != null;
                    // An attached instance was not launched by the group, so it only waits for registration.
                    if (!returningFromStandby && !asgInst.isPendingAttachment()
                            && "Pending".equals(asgInst.getLifecycleState())
                            && asgService.beginLaunchLifecycleActions(asg, asgInst, clock.instant())) {
                        changed = true;
                        continue;
                    }
                    if (asgInst.isPendingAttachment()) {
                        registerWithTargetGroups(asg, asgInst, returningFromStandby);
                        registerWithClassicLoadBalancers(asg, asgInst, returningFromStandby);
                    } else {
                        AutoScalingService.registerWithTargetGroups(elbV2Service, asg,
                                AutoScalingService.attachedTargetGroups(asg), asgInst.getInstanceId(), returningFromStandby);
                        AutoScalingService.registerWithClassicLoadBalancers(elbClassicService, asg,
                                AutoScalingService.attachedClassicLoadBalancers(asg),
                                List.of(asgInst.getInstanceId()), returningFromStandby);
                    }
                    asgInst.setLifecycleState("InService");
                    asgInst.setInServiceSince(clock.instant());
                    if (asgInst.isPendingAttachment()) {
                        asgInst.setPendingAttachment(false);
                        asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                                "Attaching an EC2 instance: " + asgInst.getInstanceId(),
                                "An instance was attached to the Auto Scaling group.", "Successful");
                    } else if (returningFromStandby) {
                        asgService.completeStandbyActivity(asgInst, "Successful", null);
                    } else {
                        asgInst.setHealthStatus("Healthy");
                        startCooldown(asg);
                        ScalingActivity activity = asgService.recordActivity(
                                asg.getRegion(), asg.getAutoScalingGroupName(),
                                "Launching a new EC2 instance: " + asgInst.getInstanceId(),
                                SCALE_OUT_CAUSE, "Successful");
                        completed.add(new CompletedLaunch(asgInst, ec2Instances.getFirst(), activity));
                    }
                    changed = true;
                    LOG.infov("ASG {0}: instance {1} is now InService",
                            asg.getAutoScalingGroupName(), asgInst.getInstanceId());
                }
            } catch (Exception e) {
                LOG.debugv("ASG {0}: could not promote instance {1}: {2}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), e.getMessage());
            }
        }
        if (changed && asgService.saveAutoScalingGroupIfPresent(asg)) {
            completed.forEach(launch -> {
                asgService.instanceLaunched(asg, launch.instance(), launch.activity());
                tell(asg, Type.LAUNCH, launch.activity(), List.of(launch.member()));
            });
        }
    }

    void watchPendingLaunch(AutoScalingGroup asg, Instance instance) {
        String account = AwsArnUtils.accountOrDefault(asg.getAutoScalingGroupArn(), instance.getOwnerId());
        if (account == null || account.isBlank()) {
            return;
        }
        PendingLaunch launch = new PendingLaunch(
                new AutoScalingGroupChanged(account, asg.getRegion(), asg.getAutoScalingGroupName()),
                instance.getInstanceId());
        synchronized (pendingLaunches) {
            if (launchWaiters.isShutdown() || pendingLaunches.size() >= MAX_PENDING_CHANGES
                    || !pendingLaunches.add(launch)) {
                return;
            }
        }
        try {
            launchWaiters.execute(() -> {
                try {
                    long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(5);
                    synchronized (instance) {
                        while (instance.getState() != null
                                && "pending".equals(instance.getState().getName())) {
                            long remaining = deadline - System.nanoTime();
                            if (remaining <= 0) {
                                return;
                            }
                            TimeUnit.NANOSECONDS.timedWait(instance, remaining);
                        }
                    }
                    // A launch that failed is tried again by the next sweep, not at once: its cause may well last.
                    if (instance.getState() != null && "running".equals(instance.getState().getName())) {
                        onGroupChanged(launch.group());
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    pendingLaunches.remove(launch);
                }
            });
        } catch (RejectedExecutionException rejected) {
            pendingLaunches.remove(launch);
            if (!launchWaiters.isShutdown()) {
                LOG.warn("Could not watch pending EC2 launch; periodic reconciliation will retry", rejected);
            }
        }
    }

    private void removeStaleInstances(AutoScalingGroup asg) {
        List<AsgInstance> staleInstances = asg.getInstances().stream()
                .filter(instance -> isStaleInstance(asg, instance))
                .collect(Collectors.toList());
        List<AsgInstance> backFromStandby = staleInstances.stream()
                .filter(instance -> instance.getStandbyActivityId() != null)
                .toList();
        if (!backFromStandby.isEmpty()) {
            replaceUnhealthyReturns(asg, backFromStandby);
            staleInstances.removeAll(backFromStandby);
        }
        if (staleInstances.isEmpty()) {
            return;
        }

        List<String> instanceIds = staleInstances.stream()
                .map(AsgInstance::getInstanceId)
                .collect(Collectors.toList());
        failActiveSsmInvocations(asg, instanceIds);
        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        staleInstances.forEach(instance -> asgService.completeStandbyActivity(instance, "Failed",
                "The EC2 instance is no longer running."));
        List<AsgInstance> abandoned = staleInstances.stream()
                .filter(instance -> AutoScalingService.isPendingLaunch(instance.getLifecycleState()))
                .toList();
        List<String> untracked = untrackedTerminations(staleInstances.stream()
                .filter(instance -> !abandoned.contains(instance)).toList(), instanceIds);
        staleInstances.forEach(instance -> asgService.completeTerminationActivity(instance, "Successful", null));
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        asgService.saveAutoScalingGroupIfPresent(asg);
        for (AsgInstance instance : abandoned) {
            String description = "Launching a new EC2 instance: " + instance.getInstanceId();
            recordFailedActivity(asg, Type.LAUNCH_ERROR, description + "  Status Reason: " + LAUNCH_ABANDONED,
                    SCALE_OUT_CAUSE, LAUNCH_ABANDONED, description, List.of(instance));
        }
        if (!untracked.isEmpty()) {
            ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                    "Removing stale EC2 instance reference(s): " + untracked,
                    "Persisted Auto Scaling state referenced instance containers that are no longer running.",
                    "Successful");
            tell(asg, Type.TERMINATE, activity, withIds(staleInstances, untracked));
        }
        LOG.infov("ASG {0}: removed stale instance reference(s) {1}",
                asg.getAutoScalingGroupName(), instanceIds);
    }

    /**
     * Instances back from standby whose EC2 instance stopped or went away fail the health check AWS runs on their
     * return: each is terminated, if EC2 still has it, and leaves the group with AWS's termination activity, and the
     * group launches a replacement for the capacity ExitStandby restored. A termination EC2 refuses is retried on
     * the next pass.
     */
    private void replaceUnhealthyReturns(AutoScalingGroup asg, List<AsgInstance> returning) {
        List<AsgInstance> leaving = returning;
        List<String> stillThere = returning.stream().map(AsgInstance::getInstanceId)
                .filter(id -> !isMissingOrTerminalEc2Instance(asg, id, TERMINATED_STATES))
                .toList();
        AutoScalingEventPublisher.Termination termination = null;
        if (!stillThere.isEmpty()) {
            termination = asgService.terminationObserver(asg, stillThere);
            try {
                terminateEc2Instances(asg, stillThere, termination);
            } catch (Exception e) {
                LOG.warnv("ASG {0}: could not terminate instance(s) {1} back from standby: {2}",
                        asg.getAutoScalingGroupName(), stillThere, e.getMessage());
                leaving = withIds(returning, endingIn(termination));
                if (leaving.isEmpty()) {
                    return;
                }
            }
        }
        removeUnhealthyReturns(asg, leaving, !stillThere.isEmpty(), termination);
    }

    private void removeUnhealthyReturns(AutoScalingGroup asg, List<AsgInstance> returning, boolean terminated,
                                        AutoScalingEventPublisher.Termination termination) {
        List<String> instanceIds = returning.stream().map(AsgInstance::getInstanceId).toList();
        failActiveSsmInvocations(asg, instanceIds);
        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        asgService.cancelStandbyMoves(returning);
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        if (terminated) {
            asg.setPolicyCooldown(null);
            startCooldown(asg);
        }
        asgService.saveAutoScalingGroupIfPresent(asg);
        String now = clock.instant().truncatedTo(ChronoUnit.SECONDS).toString();
        for (String instanceId : instanceIds) {
            ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                    "Terminating EC2 instance: " + instanceId,
                    "At " + now + " an instance was taken out of service in response to an EC2 health check"
                            + " indicating it has been terminated or stopped.",
                    "Successful");
            if (termination != null) {
                termination.activity(List.of(instanceId), activity);
            }
        }
        LOG.infov("ASG {0}: instance(s) {1} back from standby were not running and were replaced",
                asg.getAutoScalingGroupName(), instanceIds);
    }

    /** The instances that end although EC2's call failed: they leave now, as no later call tells of them. */
    private static List<String> endingIn(AutoScalingEventPublisher.Termination termination) {
        return termination == null ? List.of() : termination.ending();
    }

    private void terminateEc2Instances(AutoScalingGroup group, List<String> instanceIds,
                                       AutoScalingEventPublisher.Termination observer) {
        if (observer == null) {
            ec2Service.terminateInstances(group.getRegion(), instanceIds);
        } else {
            ec2Service.terminateInstancesWithCompletion(group.getRegion(), instanceIds, observer);
        }
    }

    private void failActiveSsmInvocations(AutoScalingGroup asg, List<String> instanceIds) {
        if (ssmCommandService == null) {
            return;
        }
        int failed = ssmCommandService.failActiveInvocationsForInstances(
                asg.getRegion(),
                Set.copyOf(instanceIds),
                "Undeliverable");
        if (failed > 0) {
            LOG.infov("ASG {0}: marked {1} active SSM command invocation(s) failed for stale instances {2}",
                    asg.getAutoScalingGroupName(), failed, instanceIds);
        }
    }

    private boolean isStaleInstance(AutoScalingGroup asg, AsgInstance instance) {
        String lifecycleState = instance.getLifecycleState();
        if ("InService".equals(lifecycleState)) {
            return ec2Service.instanceContainerLiveness(instance.getInstanceId()) == ContainerLiveness.NOT_RUNNING
                    && terminateExitedInstance(asg, instance.getInstanceId());
        }
        if (AutoScalingService.isPendingLaunch(lifecycleState)) {
            if (instance.getStandbyActivityId() != null) {
                return isFailedStandbyReturn(asg, instance.getInstanceId());
            }
            return isMissingOrTerminalEc2Instance(asg, instance.getInstanceId(), ABANDONED_LAUNCH_STATES);
        }
        if ("Terminating".equals(lifecycleState)) {
            return isMissingOrTerminalEc2Instance(asg, instance.getInstanceId(), TERMINATED_STATES);
        }
        return false;
    }

    private boolean terminateExitedInstance(AutoScalingGroup asg, String instanceId) {
        if (isMissingOrTerminalEc2Instance(asg, instanceId, TERMINATED_STATES)) {
            return true;
        }
        if (asg.getSuspendedProcesses().stream()
                .anyMatch(Set.of("Terminate", "HealthCheck", "ReplaceUnhealthy")::contains)) {
            return false;
        }
        // Container exit alone does not release EC2 identity, ENIs or volumes.
        // Keep membership until normal EC2 termination succeeds so cleanup can retry.
        AutoScalingEventPublisher.Termination termination = asgService.terminationObserver(asg, List.of(instanceId));
        try {
            terminateEc2Instances(asg, List.of(instanceId), termination);
        } catch (Exception failure) {
            if (failure instanceof AwsException aws && "InvalidInstanceID.NotFound".equals(aws.getErrorCode())) {
                return true;
            }
            if (endingIn(termination).isEmpty()) {
                LOG.debugv("ASG {0}: keeping exited instance {1} for cleanup retry: {2}",
                        asg.getAutoScalingGroupName(), instanceId, failure.getMessage());
                return false;
            }
        }
        if (termination != null) {
            try {
                ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                        "Terminating EC2 instance: " + instanceId,
                        "An instance failed the EC2 health check.", "Successful");
                termination.activity(List.of(instanceId), activity);
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "Could not record termination event activity for {0}", instanceId);
            }
        }
        return true;
    }

    private boolean isFailedStandbyReturn(AutoScalingGroup asg, String instanceId) {
        // Terminate suspension protects InService members, not instances that fail to resume from standby.
        try {
            List<Instance> instances = ec2Service.describeInstances(asg.getRegion(), List.of(instanceId), null)
                    .stream().flatMap(reservation -> reservation.getInstances().stream()).toList();
            if (instances.isEmpty()) {
                return true;
            }
            Instance instance = instances.getFirst();
            String state = instance.getState() == null ? null : instance.getState().getName();
            if ("stopping".equals(state) || "stopped".equals(state)) {
                return true;
            }
            return state != null && TERMINATED_STATES.contains(state);
        } catch (AwsException failure) {
            if ("InvalidInstanceID.NotFound".equals(failure.getErrorCode())) {
                return true;
            }
            LOG.debugv("ASG {0}: keeping returning standby instance {1} for retry: {2}",
                    asg.getAutoScalingGroupName(), instanceId, failure.getMessage());
            return false;
        } catch (Exception failure) {
            LOG.debugv("ASG {0}: keeping returning standby instance {1} for retry: {2}",
                    asg.getAutoScalingGroupName(), instanceId, failure.getMessage());
            return false;
        }
    }

    /**
     * Whether EC2 has no record of the instance at all, whatever state a record would be in. Any EC2 error other than
     * {@code InvalidInstanceID.NotFound} counts as a record, so the instance is not given up on.
     */
    private boolean hasNoEc2Record(AutoScalingGroup asg, String instanceId) {
        return isMissingOrTerminalEc2Instance(asg, instanceId, Set.of());
    }

    private boolean isMissingOrTerminalEc2Instance(AutoScalingGroup asg, String instanceId,
                                                   Set<String> terminalStates) {
        try {
            List<Instance> ec2Instances = ec2Service
                    .describeInstances(asg.getRegion(), List.of(instanceId), null)
                    .stream()
                    .flatMap(r -> r.getInstances().stream())
                    .collect(Collectors.toList());
            if (ec2Instances.isEmpty()) {
                return true;
            }
            String state = ec2Instances.getFirst().getState() != null
                    ? ec2Instances.getFirst().getState().getName()
                    : null;
            return state != null && terminalStates.contains(state);
        }
        catch (Exception e) {
            if (e instanceof AwsException aws && INSTANCE_NOT_FOUND.equals(aws.getErrorCode())) {
                return true;
            }
            LOG.debugv("ASG {0}: keeping instance {1} during stale check: {2}",
                    asg.getAutoScalingGroupName(), instanceId, e.getMessage());
            return false;
        }
    }

    private void removeTerminatingInstances(AutoScalingGroup asg) {
        List<AsgInstance> terminatingInstances = asg.getInstances().stream()
                .filter(instance -> "Terminating".equals(instance.getLifecycleState()))
                .filter(instance -> !pausedRefreshOwns(asg, instance.getInstanceId()))
                .collect(Collectors.toList());
        if (terminatingInstances.isEmpty()) {
            return;
        }

        terminateSelectedInstances(asg, terminatingInstances.stream()
                .filter(AsgInstance::isScaleInTermination).toList(), true);
        terminateSelectedInstances(asg, terminatingInstances.stream()
                .filter(instance -> !instance.isScaleInTermination()).toList(), false);
    }

    private void terminateSelectedInstances(AutoScalingGroup asg, List<AsgInstance> selected, boolean scaleIn) {
        // A terminating instance whose EC2 record is already gone is not a failure: it is pruned as stale by
        // removeStaleInstances in this same pass. It stays out of the batch, which EC2 would stop at its id.
        List<String> instanceIds = selected.stream()
                .map(AsgInstance::getInstanceId)
                .filter(id -> !hasNoEc2Record(asg, id))
                .collect(Collectors.toList());
        if (instanceIds.isEmpty()) {
            return;
        }
        retainInstancesReadyForTermination(asg, instanceIds);
        if (instanceIds.isEmpty()) {
            return;
        }
        String description = scaleIn ? "Terminating EC2 instance(s): "
                : "Terminating EC2 instance(s) for refresh: ";
        String cause = scaleIn ? "An instance was terminated in response to a desired capacity change."
                : "An instance refresh requested replacement of active instances.";
        AutoScalingEventPublisher.Termination termination = asgService.terminationObserver(asg, instanceIds);
        try {
            terminateEc2Instances(asg, instanceIds, termination);
        } catch (Exception e) {
            LOG.warnv("ASG {0}: failed to terminate selected instances {1}: {2}",
                    asg.getAutoScalingGroupName(), instanceIds, e.getMessage());
            List<String> ending = endingIn(termination);
            // Only real failures are recorded, not an instance that is going away or has gone in the meantime.
            List<String> stillPresent = instanceIds.stream()
                    .filter(id -> !ending.contains(id))
                    .filter(id -> !isMissingOrTerminalEc2Instance(asg, id, TERMINATED_STATES))
                    .toList();
            List<String> untracked = untrackedTerminations(selected, stillPresent);
            selected.stream().filter(instance -> stillPresent.contains(instance.getInstanceId()))
                    .forEach(instance -> {
                        String activityId = instance.getTerminationActivityId();
                        asgService.completeTerminationActivity(instance, "Failed", statusMessage(e, ""));
                        tell(asg, Type.TERMINATE_ERROR, asgService.activityForEvent(activityId), List.of(instance));
                    });
            if (!untracked.isEmpty()) {
                recordFailedActivity(asg, Type.TERMINATE_ERROR, description + untracked, cause, e,
                        withIds(selected, untracked));
            }
            if (!ending.isEmpty()) {
                removeTerminated(asg, selected, ending, termination, scaleIn, description, cause);
            }
            return;
        }
        removeTerminated(asg, selected, instanceIds, termination, scaleIn, description, cause);
    }

    private void removeTerminated(AutoScalingGroup asg, List<AsgInstance> selected, List<String> instanceIds,
                                  AutoScalingEventPublisher.Termination termination, boolean scaleIn,
                                  String description, String cause) {
        Map<String, ScalingActivity> tracked = new LinkedHashMap<>();
        if (termination != null) {
            selected.forEach(instance -> {
                ScalingActivity activity = asgService.activityForEvent(instance.getTerminationActivityId());
                if (activity != null) {
                    tracked.put(instance.getInstanceId(), activity);
                }
            });
        }
        List<String> untracked = untrackedTerminations(selected, instanceIds);
        selected.stream().filter(instance -> instanceIds.contains(instance.getInstanceId()))
                .forEach(instance -> asgService.completeTerminationActivity(instance, "Successful", null));
        asg.getInstances().removeIf(instance -> instanceIds.contains(instance.getInstanceId()));
        if (!scaleIn) {
            asg.setPolicyCooldown(null);
        }
        startCooldown(asg);
        asgService.saveAutoScalingGroupIfPresent(asg);
        if (!untracked.isEmpty()) {
            ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                    description + untracked, cause, "Successful");
            if (termination != null) {
                termination.activity(untracked, activity);
            }
        }
        if (termination != null) {
            tracked.forEach((id, activity) -> termination.activity(List.of(id), activity));
        }
        LOG.infov("ASG {0}: terminated selected instance(s) {1}", asg.getAutoScalingGroupName(), instanceIds);
    }

    private static List<String> untrackedTerminations(List<AsgInstance> selected, List<String> instanceIds) {
        return selected.stream().filter(instance -> instanceIds.contains(instance.getInstanceId()))
                .filter(instance -> instance.getTerminationActivityId() == null)
                .map(AsgInstance::getInstanceId).toList();
    }

    private static boolean isActiveLifecycleState(String state) {
        return AutoScalingService.isPendingLaunch(state) || "InService".equals(state);
    }

    private boolean scaleOut(AutoScalingGroup asg, int count) {
        LaunchSource launchSource = resolveLaunchSource(asg);
        if (launchSource == null) {
            LOG.warnv("ASG {0}: no launch source found, cannot scale out", asg.getAutoScalingGroupName());
            return true;
        }
        LOG.infov("ASG {0}: scaling out by {1}", asg.getAutoScalingGroupName(), count);
        List<String> launchedInstanceIds = new ArrayList<>();
        RuntimeException launchFailure = null;
        try {
            List<LaunchPlacement> placements = new ArrayList<>(launchPlacements(asg));
            // A deletion comes without waiting for this scale-out, and would terminate what it launches from then on.
            for (int index = 0; index < count && !AutoScalingService.isDeletionAccepted(asg); index++) {
                LaunchPlacement placement = leastPopulatedPlacement(asg, placements);
                List<Instance> launched = launchInstance(asg, launchSource, placement, false, null, null,
                        List.of(), launchedInstanceIds, false);
                takeAddresses(placements, placement, launched.size());
            }
        } catch (RuntimeException e) {
            launchFailure = e;
        }
        // Preserve successful allocations even if a later single-instance launch fails.
        if (!launchedInstanceIds.isEmpty()) {
            try {
                preserveScaleOutAllocations(asg, launchedInstanceIds);
            } catch (RuntimeException persistenceFailure) {
                if (launchFailure != null) {
                    launchFailure.addSuppressed(persistenceFailure);
                    throw launchFailure;
                }
                throw persistenceFailure;
            }
        }
        if (launchFailure instanceof AwsException) {
            recordFailedLaunch(asg, launchFailure);
            return false;
        }
        if (launchFailure != null) {
            throw launchFailure;
        }
        return true;
    }

    private void recordFailedLaunch(AutoScalingGroup asg, RuntimeException launchFailure) {
        String description = "Launching a new EC2 instance.";
        String message = statusMessage(launchFailure, " Launching EC2 instance failed.");
        recordFailedActivity(asg, Type.LAUNCH_ERROR, description + "  Status Reason: " + message,
                SCALE_OUT_CAUSE, message, description, List.of());
    }

    /**
     * Launches what a LaunchInstances request asks for right away, where it asks for it, and raises the group's
     * desired capacity by what was launched. A launch EC2 refuses is reported in the result, not thrown.
     * {@code beforeLaunching} runs once the request is accepted. A repeat with the same {@code launchTokens} takes
     * over the instances EC2 already launched under them, as after a request that was cut short.
     */
    InstanceLaunchResult launchRequested(String region, InstanceLaunchRequest request, Instant requestedAt,
                                         IntFunction<String> launchTokens, Runnable beforeLaunching) {
        return asgService.withGroup(region, request.autoScalingGroupName(), asg -> {
            requireLaunchableGroup(asg);
            List<LaunchPlacement> placements = new ArrayList<>(requestedPlacements(asg, request));
            int requested = request.requestedCapacity();
            int count = Math.min(requested, MAX_INSTANCES_PER_LAUNCH);
            Map<String, List<Instance>> accepted = acceptedLaunches(asg);
            Set<String> members = asg.getInstances().stream().map(AsgInstance::getInstanceId)
                    .collect(Collectors.toSet());
            // What an earlier attempt added to the group is in its desired capacity already.
            int counted = (int) IntStream.range(0, count).mapToObj(launchTokens)
                    .flatMap(token -> accepted.getOrDefault(token, List.of()).stream())
                    .filter(instance -> members.contains(instance.getInstanceId())).count();
            // A group whose capacity is only filled up to its maximum could not keep what is launched above it.
            AutoScalingService.requireDesiredCapacityWithinBounds(asg,
                    (int) Math.min(Integer.MAX_VALUE, (long) asg.getDesiredCapacity() + requested - counted),
                    "To launch " + requested + " instances");
            LaunchSource launchSource = resolveLaunchSource(asg);
            if (launchSource == null) {
                throw new AwsException("ValidationError", "The launch template of Auto Scaling group "
                        + asg.getAutoScalingGroupName() + " does not exist.", 400);
            }
            beforeLaunching.run();
            boolean spot = buysOnlySpot(asg);
            List<Instance> launched = new ArrayList<>();
            List<String> launchedInstanceIds = new ArrayList<>();
            LaunchPlacement placement = placements.getFirst();
            RuntimeException launchFailure = null;
            try {
                for (int index = 0; index < count; index++) {
                    String token = launchTokens.apply(index);
                    List<Instance> existing = accepted.getOrDefault(token, List.of());
                    if (existing.isEmpty() && asg.getSuspendedProcesses().contains("Launch")) {
                        throw new AwsException("ValidationError", "The Launch process of the Auto Scaling group is "
                                + "suspended, so no instance was added.", 400);
                    }
                    placement = leastPopulatedPlacement(asg, placements);
                    launched.addAll(launchInstance(asg, launchSource, placement, spot, token, null, existing,
                            launchedInstanceIds, false));
                    if (existing.isEmpty()) {
                        takeAddresses(placements, placement, 1);
                    }
                }
            } catch (RuntimeException e) {
                launchFailure = e;
            }
            AwsException refusal = launchFailure instanceof AwsException refused ? refused : null;
            boolean retried = refusal != null && "retry-with-group-configuration".equals(request.retryStrategy())
                    && CAPACITY_ERRORS.contains(refusal.getErrorCode());
            AutoScalingService.resize(asg,
                    asg.getDesiredCapacity() + (retried ? count : launched.size()) - counted, null);
            try {
                preserveScaleOutAllocations(asg, launchedInstanceIds);
            } catch (RuntimeException persistenceFailure) {
                if (launchFailure == null) {
                    throw persistenceFailure;
                }
                launchFailure.addSuppressed(persistenceFailure);
                throw launchFailure;
            }
            if (launchFailure == null) {
                return new InstanceLaunchResult(request, requestedAt, launchedInstances(launched), List.of());
            }
            if (refusal == null) {
                throw launchFailure;
            }
            recordFailedLaunch(asg, refusal);
            InstanceLaunchResult.Placed failed = placed(launchSource.instanceType(), spot, placement.subnetId(),
                    placement.availabilityZone(), zoneId(region, placement.availabilityZone()));
            return new InstanceLaunchResult(request, requestedAt, launchedInstances(launched),
                    List.of(new InstanceLaunchResult.Failed(failed, refusal.getErrorCode(), refusal.getMessage())));
        });
    }

    private static void requireLaunchableGroup(AutoScalingGroup asg) {
        if (asg.getLaunchConfigurationName() != null) {
            throw new AwsException("ValidationError", "Auto Scaling group " + asg.getAutoScalingGroupName()
                    + " must use a launch template in order to use this API", 400);
        }
        Integer onDemandPercentage = onDemandPercentage(asg);
        if (onDemandPercentage != null && onDemandPercentage != 0 && onDemandPercentage != 100) {
            throw new AwsException("ValidationError", "Your MixedInstancesPolicy must use a single market option in "
                    + "order to use this API 0 your OnDemandPercentageAboveBaseCapacity must be either 0 or 100", 400);
        }
    }

    private static boolean buysOnlySpot(AutoScalingGroup asg) {
        Integer onDemandPercentage = onDemandPercentage(asg);
        return onDemandPercentage != null && onDemandPercentage == 0;
    }

    private static Integer onDemandPercentage(AutoScalingGroup asg) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        return policy == null || policy.getInstancesDistribution() == null ? null
                : policy.getInstancesDistribution().getOnDemandPercentageAboveBaseCapacity();
    }

    /** The group's placements the request names, refused when it names one the group does not have, or none of several. */
    private List<LaunchPlacement> requestedPlacements(AutoScalingGroup asg, InstanceLaunchRequest request) {
        List<String> subnets = request.subnetIds();
        boolean byId = !request.availabilityZoneIds().isEmpty();
        if (byId && !request.availabilityZones().isEmpty()) {
            throw new AwsException("ValidationError",
                    "You cannot specify both AvailabilityZones and AvailabilityZoneIds in the same request", 400);
        }
        for (String subnet : subnets) {
            if (!asg.getSubnetIds().contains(subnet)) {
                throw new AwsException("ValidationError", "Unrecognized Subnet: " + subnet
                        + ". The subnets on the Auto Scaling Group are: " + String.join(", ", asg.getSubnetIds()), 400);
            }
        }
        UnaryOperator<String> asRequested = zone -> byId ? zoneId(asg.getRegion(), zone) : zone;
        List<LaunchPlacement> placements = launchPlacements(asg);
        List<String> groupZones = placements.stream().map(LaunchPlacement::availabilityZone).filter(Objects::nonNull)
                .map(asRequested).distinct().toList();
        List<String> zones = byId ? request.availabilityZoneIds() : request.availabilityZones();
        for (String zone : zones) {
            if (!groupZones.contains(zone)) {
                throw new AwsException("ValidationError", "Unrecognized Availability Zone: " + zone
                        + ". The zones on the Auto Scaling Group are: " + String.join(", ", groupZones), 400);
            }
        }
        if (zones.isEmpty() && subnets.isEmpty() && groupZones.size() > 1) {
            throw new AwsException("ValidationError",
                    "You must specify 1 of either AvailabilityZones, AvailabilityZoneIds, or Subnets", 400);
        }
        List<LaunchPlacement> requested = placements.stream()
                .filter(placement -> subnets.isEmpty() || subnets.contains(placement.subnetId()))
                .filter(placement -> zones.isEmpty() || zones.contains(
                        asRequested.apply(placement.availabilityZone())))
                .toList();
        if (requested.isEmpty()) {
            throw new AwsException("ValidationError", "The availability zones of the specified subnets and the Auto "
                    + "Scaling group do not match", 400);
        }
        return requested;
    }

    private static List<InstanceLaunchResult.Launched> launchedInstances(List<Instance> launched) {
        Map<InstanceLaunchResult.Placed, List<String>> instanceIds = new LinkedHashMap<>();
        for (Instance instance : launched) {
            String zone = instance.getPlacement() == null ? null : instance.getPlacement().getAvailabilityZone();
            InstanceLaunchResult.Placed placed = placed(instance.getInstanceType(), instance.isSpot(),
                    instance.getSubnetId(), zone, zoneId(instance.getRegion(), zone));
            instanceIds.computeIfAbsent(placed, ignored -> new ArrayList<>()).add(instance.getInstanceId());
        }
        return instanceIds.entrySet().stream()
                .map(entry -> new InstanceLaunchResult.Launched(entry.getKey(), entry.getValue())).toList();
    }

    private static InstanceLaunchResult.Placed placed(String instanceType, boolean spot, String subnetId, String zone,
                                                      String zoneId) {
        return new InstanceLaunchResult.Placed(instanceType, spot ? "spot" : "on-demand", subnetId, zone, zoneId);
    }

    private static String zoneId(String region, String zone) {
        return zone == null ? null : AvailabilityZoneIds.forZoneName(region, zone);
    }

    private void preserveScaleOutAllocations(AutoScalingGroup asg, List<String> launchedInstanceIds) {
        RuntimeException saveFailure = null;
        try {
            if (asgService.saveAutoScalingGroupIfPresent(asg)) {
                return;
            }
        } catch (RuntimeException e) {
            saveFailure = e;
        }
        try {
            ec2Service.terminateInstances(asg.getRegion(), launchedInstanceIds);
            asg.getInstances().removeIf(instance -> launchedInstanceIds.contains(instance.getInstanceId()));
        } catch (RuntimeException cleanupFailure) {
            if (saveFailure == null) {
                throw cleanupFailure;
            }
            saveFailure.addSuppressed(cleanupFailure);
        }
        if (saveFailure != null) {
            throw saveFailure;
        }
    }

    private Map<String, List<Instance>> acceptedLaunches(AutoScalingGroup asg) {
        return ec2Service.describeInstances(asg.getRegion(), List.of(), null).stream()
                .flatMap(result -> result.getInstances().stream())
                .filter(instance -> instance.getClientToken() != null)
                .filter(instance -> instance.getState() != null
                        && !ABANDONED_LAUNCH_STATES.contains(instance.getState().getName()))
                .collect(Collectors.groupingBy(Instance::getClientToken));
    }

    private List<String> launchInstances(AutoScalingGroup asg, InstanceRefresh refresh,
                                         InstanceRefreshReplacement replacement, List<Instance> existing,
                                         Map<String, List<Instance>> acceptedLaunches) {
        String clientToken = replacement.getLaunchClientToken();
        LaunchSource launchSource = existing.isEmpty() ? resolveLaunchSource(asg) : null;
        if (existing.isEmpty() && launchSource == null) {
            LOG.warnv("ASG {0}: no launch source found, cannot scale out", asg.getAutoScalingGroupName());
            return List.of();
        }
        List<String> launchedInstanceIds = new ArrayList<>();
        LaunchPlacement placement = existing.isEmpty() ? leastPopulatedPlacement(asg, launchPlacements(asg)) : null;
        InstanceRefreshLaunch metadata = replacement.getLaunch();
        if (existing.isEmpty()) {
            metadata = new InstanceRefreshLaunch(launchSource.launchConfigurationName(),
                    launchSource.launchTemplateId(), launchSource.launchTemplateName(),
                    launchSource.launchTemplateVersion(), launchSource.instanceType(), placement.availabilityZone());
            replacement.setLaunch(metadata);
            asgService.saveInstanceRefresh(refresh);
        }
        List<Instance> launched = launchInstance(asg, launchSource, placement, false, clientToken, metadata,
                existing, launchedInstanceIds, true);
        if (!launched.isEmpty()) {
            acceptedLaunches.put(clientToken, launched);
            preserveScaleOutAllocations(asg, launchedInstanceIds);
        }
        // Cleanup after a removed group releases these allocations rather than publishing ownership.
        launchedInstanceIds.removeIf(id -> asg.getInstances().stream()
                .noneMatch(instance -> id.equals(instance.getInstanceId())));
        return launchedInstanceIds;
    }

    private Reservation launchWithGroupCapacity(AutoScalingGroup asg, LaunchSource launchSource,
                                                 LaunchPlacement placement, boolean spot, String clientToken) {
        CapacityReservationSpecification groupSpecification = asg.getCapacityReservationSpecification();
        asgService.validateCapacityReservationSpecification(groupSpecification, asg.getRegion());
        String preference = groupSpecification == null ? null
                : groupSpecification.getCapacityReservationPreference();
        if (preference == null || "default".equals(preference)) {
            return launchWithCapacity(asg, launchSource, placement, spot, clientToken,
                    launchSource.capacityReservationSpecification());
        }
        LaunchTemplateData.CapacityReservationSpecification specification =
                new LaunchTemplateData.CapacityReservationSpecification();
        boolean fallback = "capacity-reservations-first".equals(preference);
        int targetCount = Math.max(1, groupSpecification.getCapacityReservationIds().size());
        for (int index = 0; index < targetCount; index++) {
            if (!"none".equals(preference)) {
                specification.setCapacityReservationTarget(capacityTarget(groupSpecification,
                        launchSource.capacityReservationSpecification(), index));
            }
            specification.setCapacityReservationPreference(fallback
                    ? specification.getCapacityReservationTarget() == null ? "open" : "capacity-reservations-only"
                    : preference);
            try {
                return launchWithCapacity(asg, launchSource, placement, spot, clientToken, specification);
            } catch (AwsException failure) {
                // EC2 owns zone, type, platform, tenancy and capacity matching for each target.
                // Try the remaining supplied reservations before considering on-demand capacity.
                if (!CAPACITY_ERRORS.contains(failure.getErrorCode()) || (!fallback && index + 1 == targetCount)) {
                    throw failure;
                }
            }
        }
        specification.setCapacityReservationPreference("none");
        specification.setCapacityReservationTarget(null);
        return launchWithCapacity(asg, launchSource, placement, spot, clientToken, specification);
    }

    private static LaunchTemplateData.CapacityReservationTarget capacityTarget(
            CapacityReservationSpecification groupSpecification,
            LaunchTemplateData.CapacityReservationSpecification templateSpecification, int index) {
        if (!groupSpecification.hasTarget()) {
            return templateSpecification == null ? null : templateSpecification.getCapacityReservationTarget();
        }
        LaunchTemplateData.CapacityReservationTarget target = new LaunchTemplateData.CapacityReservationTarget();
        if (!groupSpecification.getCapacityReservationIds().isEmpty()) {
            target.setCapacityReservationId(groupSpecification.getCapacityReservationIds().get(index));
        } else {
            target.setCapacityReservationResourceGroupArn(
                    groupSpecification.getCapacityReservationResourceGroupArns().getFirst());
        }
        return target;
    }

    private Reservation launchWithCapacity(AutoScalingGroup asg, LaunchSource launchSource,
                                           LaunchPlacement placement, boolean spot, String clientToken,
                                           LaunchTemplateData.CapacityReservationSpecification capacitySpecification) {
        String launchZone = Ec2Service.isModelledAvailabilityZone(asg.getRegion(), placement.availabilityZone())
                ? placement.availabilityZone() : null;
        // AWS: "Tags are not propagated to Amazon EBS volumes. To add tags to Amazon EBS volumes, specify the tags in a
        // launch template."
        Ec2Service.validateNewResourceTags(launchSource.volumeTags());
        Ec2Service.validateNewResourceTags(launchSource.networkInterfaceTags());
        Ec2InstanceLaunchSettings settings = Ec2InstanceLaunchSettings.ofTemplate(launchSource.options());
        settings.validate();
        Reservation reservation;
        try (EbsKeyUser.Scope role = launchRole(asg).enter();
             LaunchingGroup.Scope owner = LaunchingGroup.enter(asg.getAutoScalingGroupArn())) {
            reservation = ec2Service.runInstances(
                    asg.getRegion(), launchSource.imageId(), launchSource.instanceType(), 1, 1,
                    launchSource.keyName(), securityGroups(asg.getRegion(), launchSource, placement),
                    placement.subnetId(), clientToken,
                    AutoScalingService.propagatedInstanceTags(asg, launchSource.instanceTags()), launchSource.userData(),
                    launchSource.launchConfigurationName() == null ? launchSource.iamInstanceProfile()
                            : asgService.resolveLaunchConfigurationProfile(launchSource.iamInstanceProfile()),
                    launchSource.associatePublicIpAddress(), null, 0, launchZone, launchSource.metadataOptions(), null,
                    launchSource.encodedUserData() != null ? launchSource.encodedUserData()
                            : encodeLegacyUserData(launchSource.userData()),
                    false, null, launchSource.tenancy(), launchSource.blockDeviceMappings(), spot, null,
                    capacitySpecification, launchSource.deleteInterface(), launchSource.shutdownBehavior(),
                    launchSource.addresses());
        }
        // "Amazon EC2 Auto Scaling tries to launch an instance that has an encrypted EBS volume, but the service-linked
        // role does not have access to the AWS KMS customer managed key used to encrypt it."
        for (Instance instance : reservation.getInstances()) {
            if (Ec2Service.LAUNCH_REFUSED_CODE.equals(instance.getStateReasonCode())) {
                throw new AwsException(instance.getStateReasonCode(), instance.getStateReasonMessage() + ".", 400);
            }
        }
        try {
            ec2Service.recordLaunchOptions(asg.getRegion(), reservation.getInstances(), settings);
            ec2Service.tagLaunch(asg.getRegion(), reservation, launchSource.volumeTags(),
                    launchSource.networkInterfaceTags());
        } catch (RuntimeException failure) {
            // The group launches another one instead, so this one would stay outside it.
            try {
                ec2Service.rollBackLaunch(asg.getRegion(), reservation);
            } catch (RuntimeException left) {
                failure.addSuppressed(left);
            }
            throw failure;
        }
        return reservation;
    }

    /**
     * The service-linked role the group launches its instances as, which needs the KMS keys of their volumes: "Your KMS
     * keys must have a key policy that allows Amazon EC2 Auto Scaling to launch instances with Amazon EBS volumes
     * encrypted with a customer managed key". It is the group's own, or else the account's default one, which Auto
     * Scaling makes.
     */
    private static EbsKeyUser launchRole(AutoScalingGroup asg) {
        String principal = ServicePrincipals.of("autoscaling");
        String role = asg.getServiceLinkedRoleArn();
        return role == null || role.isBlank() || ServiceLinkedRoles.roleName(principal)
                .filter(name -> role.endsWith("/" + name)).isPresent()
                ? EbsKeyUser.serviceLinkedRole(principal) : EbsKeyUser.of(Caller.role(role));
    }

    private List<Instance> launchInstance(AutoScalingGroup asg, LaunchSource launchSource,
                                          LaunchPlacement placement, boolean spot, String clientToken,
                                          InstanceRefreshLaunch metadata, List<Instance> existing,
                                          List<String> launchedInstanceIds, boolean refreshLaunch) {
        List<Instance> instances = existing;
        if (instances.isEmpty()) {
            Reservation reservation;
            try {
                reservation = launchWithGroupCapacity(asg, launchSource, placement, spot, clientToken);
            } catch (RuntimeException launchFailure) {
                if (!refreshLaunch) {
                    throw launchFailure;
                }
                recordFailedActivity(asg, Type.LAUNCH_ERROR, "Launching a replacement EC2 instance.",
                        "An instance refresh requested replacement of active instances.", launchFailure, List.of());
                return List.of();
            }
            instances = reservation.getInstances();
        }
        for (Instance instance : instances) {
            launchedInstanceIds.add(instance.getInstanceId());
        }
        for (Instance ec2Inst : instances) {
            if (asg.getInstances().stream().anyMatch(instance ->
                    instance.getInstanceId().equals(ec2Inst.getInstanceId()))) {
                continue;
            }
            AsgInstance asgInst = new AsgInstance();
            asgInst.setInstanceId(ec2Inst.getInstanceId());
            asgInst.setLifecycleState("Pending");
            asgInst.setHealthStatus("Healthy");
            asgInst.setProtectedFromScaleIn(Boolean.TRUE.equals(asg.getNewInstancesProtectedFromScaleIn()));
            if (metadata != null) {
                asgInst.setAvailabilityZone(metadata.availabilityZone() != null ? metadata.availabilityZone()
                        : ec2Inst.getPlacement() != null ? ec2Inst.getPlacement().getAvailabilityZone() : null);
                asgInst.setLaunchConfigurationName(metadata.launchConfigurationName());
                asgInst.setLaunchTemplateId(metadata.launchTemplateId());
                asgInst.setLaunchTemplateName(metadata.launchTemplateName());
                asgInst.setLaunchTemplateVersion(metadata.launchTemplateVersion());
                asgInst.setInstanceType(metadata.instanceType());
            } else if (launchSource != null) {
                asgInst.setAvailabilityZone(placement.subnetId() == null && placement.availabilityZone() != null
                        ? placement.availabilityZone() : ec2Inst.getPlacement() != null
                        ? ec2Inst.getPlacement().getAvailabilityZone() : placement.availabilityZone());
                asgInst.setLaunchConfigurationName(launchSource.launchConfigurationName());
                asgInst.setLaunchTemplateId(launchSource.launchTemplateId());
                asgInst.setLaunchTemplateName(launchSource.launchTemplateName());
                asgInst.setLaunchTemplateVersion(launchSource.launchTemplateVersion());
                asgInst.setInstanceType(launchSource.instanceType());
            } else {
                // Older accepted attempts have no saved source identity; retain actual EC2 metadata.
                asgInst.setInstanceType(ec2Inst.getInstanceType());
                if (ec2Inst.getPlacement() != null) {
                    asgInst.setAvailabilityZone(ec2Inst.getPlacement().getAvailabilityZone());
                }
            }
            asg.getInstances().add(asgInst);
            if (ec2Inst.getState() != null && "pending".equals(ec2Inst.getState().getName())) {
                watchPendingLaunch(asg, ec2Inst);
            }
            LOG.infov("ASG {0}: launched instance {1} (Pending)", asg.getAutoScalingGroupName(), ec2Inst.getInstanceId());
        }
        return instances;
    }

    private List<LaunchPlacement> launchPlacements(AutoScalingGroup asg) {
        if (!asg.getSubnetIds().isEmpty()) {
            Map<String, Subnet> subnets = ec2Service.describeSubnets(asg.getRegion(), asg.getSubnetIds(), Map.of())
                    .stream().collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet));
            List<LaunchPlacement> placements = new ArrayList<>();
            for (String id : asg.getSubnetIds()) {
                Subnet subnet = subnets.get(id);
                if (subnet == null) {
                    throw new AwsException("InvalidSubnetID.NotFound", "The subnet ID '" + id + "' does not exist", 400);
                }
                // Subnets remain authoritative when an update leaves older zone metadata behind.
                placements.add(new LaunchPlacement(id, subnet.getAvailabilityZone(), subnet.getAvailableIpAddressCount(),
                        subnet.getCidrBlock() != null && !subnet.getCidrBlock().isBlank()));
            }
            return placements;
        }
        if (!asg.getAvailabilityZones().isEmpty()) {
            return asg.getAvailabilityZones().stream().map(zone -> new LaunchPlacement(null, zone, 0, false)).toList();
        }
        return List.of(new LaunchPlacement(null, null, 0, false));
    }

    /** Counts the addresses a launch took from its subnet, so the next one is placed by what is left. */
    private static void takeAddresses(List<LaunchPlacement> placements, LaunchPlacement placement, int count) {
        if (placement.subnetId() != null) {
            placements.set(placements.indexOf(placement), new LaunchPlacement(placement.subnetId(),
                    placement.availabilityZone(), Math.max(0, placement.availableIpAddresses() - count),
                    placement.requiresIpv4Address()));
        }
    }

    private LaunchPlacement leastPopulatedPlacement(AutoScalingGroup asg, List<LaunchPlacement> placements) {
        Map<String, Long> zoneCounts = new LinkedHashMap<>();
        for (LaunchPlacement placement : placements) {
            zoneCounts.putIfAbsent(placement.availabilityZone(), 0L);
        }
        for (AsgInstance instance : asg.getInstances()) {
            if (!isActiveLifecycleState(instance.getLifecycleState())) {
                continue;
            }
            Instance actual = asg.getSubnetIds().isEmpty() ? null
                    : ec2Service.getInstance(asg.getRegion(), instance.getInstanceId()).orElse(null);
            String zone = actual != null && actual.getPlacement() != null
                    ? actual.getPlacement().getAvailabilityZone() : instance.getAvailabilityZone();
            if (zoneCounts.containsKey(zone)) {
                zoneCounts.compute(zone, (ignored, count) -> count + 1);
            }
        }
        Comparator<LaunchPlacement> preference = Comparator
                .comparingLong((LaunchPlacement placement) -> zoneCounts.get(placement.availabilityZone()))
                .thenComparing(Comparator.comparingInt(LaunchPlacement::availableIpAddresses).reversed());
        return placements.stream()
                .filter(placement -> !placement.requiresIpv4Address() || placement.availableIpAddresses() > 0)
                .min(preference)
                .orElseGet(() -> placements.stream().min(preference).orElseThrow());
    }

    /** The groups a launch gives its instance, with those its template names as EC2 looks them up for a launch. */
    private List<String> securityGroups(String region, LaunchSource source, LaunchPlacement placement) {
        LaunchTemplateData template = source.options();
        return template == null || template.getSecurityGroups().isEmpty() ? source.securityGroupIds()
                : ec2Service.templateSecurityGroupIds(region, template, !template.getNetworkInterfaces().isEmpty(),
                        placement.subnetId());
    }

    private record LaunchPlacement(String subnetId, String availabilityZone, int availableIpAddresses,
                                   boolean requiresIpv4Address) {}

    private void retainInstancesReadyForTermination(AutoScalingGroup asg, List<String> instanceIds) {
        AutoScalingService.deregisterFromTargetGroups(elbV2Service, asg, instanceIds);
        AutoScalingService.deregisterFromClassicLoadBalancers(elbClassicService, asg, instanceIds);
        Set<String> draining = new HashSet<>();
        for (String loadBalancer : AutoScalingService.attachedClassicLoadBalancers(asg)) {
            try {
                draining.addAll(elbClassicService.deregisteringInstances(asg.getRegion(), loadBalancer));
            } catch (AwsException failure) {
                if (!"LoadBalancerNotFound".equals(failure.getErrorCode())) {
                    throw failure;
                }
                LOG.debugv("ASG {0}: Classic load balancer {1} was deleted during deregistration",
                        asg.getAutoScalingGroupName(), loadBalancer);
            }
        }
        instanceIds.removeIf(draining::contains);
    }

    private void scaleIn(AutoScalingGroup asg, int count) {
        List<AsgInstance> candidates = asg.getInstances().stream()
                .filter(instance -> isActiveLifecycleState(instance.getLifecycleState()))
                .filter(i -> !i.isProtectedFromScaleIn())
                .sorted(Comparator.comparing(instance -> !"InService".equals(instance.getLifecycleState())))
                .collect(Collectors.toList());

        List<AsgInstance> toTerminate = candidates.subList(0, Math.min(count, candidates.size()));
        if (toTerminate.isEmpty()) {
            return;
        }
        LOG.infov("ASG {0}: scaling in {1} instance(s)", asg.getAutoScalingGroupName(), toTerminate.size());
        for (AsgInstance instance : toTerminate) {
            instance.setLifecycleState("Terminating");
            instance.setScaleInTermination(true);
        }
        // Persist non-cancellable selection before mutating the load balancer or terminating EC2.
        if (asgService.saveAutoScalingGroupIfPresent(asg)) {
            terminateSelectedInstances(asg, toTerminate, true);
        }
    }

    /** A cooldown runs from the end of the last launch or termination. Called before the group is saved. */
    private void startCooldown(AutoScalingGroup asg) {
        asg.setCooldownStartedAt(clock.instant());
    }

    /**
     * Records a failed scaling activity with the error text, matching AWS (100% progress and a
     * {@code StatusMessage}). A failure that repeats on a later pass with the same error, because
     * scaling keeps failing, is not recorded again: the latest activity with the same
     * description already records it, whatever other activities were recorded after it. A
     * different error is recorded and sent to the group's topics, so the history carries the current reason.
     */
    private void recordFailedActivity(AutoScalingGroup asg, Type type, String description, String cause,
                                      Exception failure, List<AsgInstance> instances) {
        recordFailedActivity(asg, type, description, cause, statusMessage(failure, ""), description, instances);
    }

    private void recordFailedActivity(AutoScalingGroup asg, Type type, String description, String cause,
                                      String statusMessage, String descriptionPrefix,
                                      List<AsgInstance> instances) {
        ScalingActivity previous = asgService.describeScalingActivities(asg.getRegion(), asg.getAutoScalingGroupName())
                .stream()
                .filter(activity -> activity.getDescription() != null
                        && activity.getDescription().startsWith(descriptionPrefix))
                .findFirst()
                .orElse(null);
        if (previous != null && "Failed".equals(previous.getStatusCode())
                && statusMessage.equals(previous.getStatusMessage())) {
            return;
        }
        ScalingActivity activity = asgService.recordActivity(asg.getRegion(), asg.getAutoScalingGroupName(),
                description, cause, "Failed");
        asgService.completeActivity(activity.getActivityId(), "Failed", statusMessage);
        tell(asg, type, activity, instances);
    }

    /** Tells the group's topics of {@code activity}, which stands as it is recorded whatever comes of that. */
    private void tell(AutoScalingGroup asg, Type type, ScalingActivity activity, List<AsgInstance> instances) {
        if (activity == null) {
            return;
        }
        try {
            notifications.send(asg, type, activity, instances);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not send the {0} notifications of {1}", type.event(),
                    asg.getAutoScalingGroupName());
        }
    }

    private static List<AsgInstance> withIds(List<AsgInstance> instances, List<String> instanceIds) {
        return instances.stream().filter(instance -> instanceIds.contains(instance.getInstanceId())).toList();
    }

    static String statusMessage(Exception failure, String suffix) {
        String message = failure.getMessage() != null && !failure.getMessage().isBlank()
                ? failure.getMessage()
                : failure.getClass().getSimpleName();
        int maxLength = STATUS_MESSAGE_MAX_LENGTH - suffix.length();
        if (message.length() <= maxLength) {
            return message + suffix;
        }
        int end = Character.isHighSurrogate(message.charAt(maxLength - 1)) ? maxLength - 1 : maxLength;
        return message.substring(0, end) + suffix;
    }


    /**
     * Registers a newly launched or returning instance with every Classic load balancer the group names.
     *
     * <p>An ASG attached through {@code LoadBalancerNames} feeds a Classic load balancer, not a
     * target group, and the two lists are independent; a group can carry either or both. Without
     * this the Classic load balancer would stay empty, and a {@code min_elb_capacity} wait would
     * never be satisfied.
     */
    private void registerWithClassicLoadBalancers(AutoScalingGroup asg, AsgInstance asgInst,
                                                 boolean returningFromStandby) {
        if (elbClassicService == null) {
            return;
        }
        for (String lbName : AutoScalingService.attachedClassicLoadBalancers(asg)) {
            try {
                elbClassicService.registerInstances(asg.getRegion(), lbName,
                        List.of(asgInst.getInstanceId()));
                LOG.debugv("ASG {0}: registered {1} with Classic ELB {2}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), lbName);
            } catch (Exception e) {
                LOG.warnv(e, "ASG {0}: could not register {1} with Classic ELB {2}: {3}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), lbName, e.getMessage());
                if (asgInst.isPendingAttachment() || (returningFromStandby && !(e instanceof AwsException aws
                        && "LoadBalancerNotFound".equals(aws.getErrorCode())))) {
                    throw e;
                }
            }
        }
    }

    private void registerWithTargetGroups(AutoScalingGroup asg, AsgInstance asgInst,
                                          boolean returningFromStandby) {
        for (String tgArn : AutoScalingService.attachedTargetGroups(asg)) {
            try {
                TargetDescription td = new TargetDescription();
                td.setId(asgInst.getInstanceId());
                elbV2Service.registerTargets(asg.getRegion(), tgArn, List.of(td));
                LOG.debugv("ASG {0}: registered {1} with TG {2}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), tgArn);
            } catch (Exception e) {
                LOG.warnv(e, "ASG {0}: could not register {1} with TG {2}: {3}",
                        asg.getAutoScalingGroupName(), asgInst.getInstanceId(), tgArn, e.getMessage());
                if (asgInst.isPendingAttachment() || (returningFromStandby && !(e instanceof AwsException aws
                        && "TargetGroupNotFound".equals(aws.getErrorCode())))) {
                    throw e;
                }
            }
        }
    }

    private LaunchSource resolveLaunchSource(AutoScalingGroup asg) {
        LaunchConfiguration lc = resolveLaunchConfiguration(asg);
        if (lc != null) {
            String userData = lc.getUserData();
            if (Boolean.TRUE.equals(lc.getUserDataBase64Encoded())) {
                try {
                    userData = Ec2UserDataDecoder.decode(userData);
                } catch (AwsException e) {
                    LOG.warnv("ASG {0}: cannot decode user data for launch configuration {1}: {2}",
                            asg.getAutoScalingGroupName(), lc.getLaunchConfigurationName(), e.getMessage());
                    return null;
                }
            }
            return new LaunchSource(
                    lc.getLaunchConfigurationName(),
                    lc.getImageId(),
                    lc.getInstanceType(),
                    lc.getKeyName(),
                    lc.getSecurityGroups(),
                    List.of(),
                    List.of(),
                    List.of(),
                    userData,
                    Boolean.TRUE.equals(lc.getUserDataBase64Encoded()) ? lc.getUserData() : null,
                    lc.getIamInstanceProfile(),
                    null,
                    null,
                    null,
                    // Forwarded as-is: an explicit false has to beat a public
                    // subnet's MapPublicIpOnLaunch, and only null means
                    // "fall back to the subnet default".
                    lc.getAssociatePublicIpAddress(),
                    launchConfigurationBlockDevices(lc), lc.getMetadataOptions(), null, null, null,
                    LaunchAddresses.NONE, lc.getPlacementTenancy(), launchConfigurationOptions(lc));
        }

        LaunchTemplate launchTemplate = resolveLaunchTemplate(asg);
        if (launchTemplate != null) {
            LaunchTemplate version = ec2Service.describeLaunchTemplateVersions(
                    asg.getRegion(),
                    launchTemplate.getLaunchTemplateId(),
                    null,
                    AutoScalingService.launchTemplateVersionSelector(asg.getLaunchTemplateVersion()))
                    .getFirst();
            String resolvedVersion = version.getLatestVersionNumber() != null
                    ? version.getLatestVersionNumber()
                    : asg.getLaunchTemplateVersion();
            return new LaunchSource(
                    null,
                    version.getData().getImageId(),
                    version.getData().getInstanceType(),
                    version.getData().getKeyName(),
                    version.getData().effectiveSecurityGroupIds(),
                    version.getData().getInstanceTags(),
                    version.getData().tagsForResource(Ec2ResourceType.VOLUME.typeName()),
                    version.getData().tagsForResource(Ec2ResourceType.NETWORK_INTERFACE.typeName()),
                    Ec2UserDataDecoder.decodeIfMissing(
                            version.getData().getUserData(), version.getData().getEncodedUserData()),
                    version.getData().getEncodedUserData(),
                    ec2Service.iamInstanceProfileArn(version.getData()),
                    asg.getLaunchTemplateId(),
                    asg.getLaunchTemplateName(),
                    resolvedVersion,
                    version.getData().effectiveAssociatePublicIpAddress(),
                    version.getData().getBlockDeviceMappings(), version.getData().getMetadataOptions(),
                    version.getData().getCapacityReservationSpecification(),
                    version.getData().effectiveDeleteInterfaceOnTermination(),
                    version.getData().getInstanceInitiatedShutdownBehavior(), LaunchAddresses.of(version.getData()),
                    null, version.getData());
        }

        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                mixedInstancesLaunchTemplateSpecification(asg);
        if (specification != null) {
            LaunchTemplate mixedLaunchTemplate = resolveMixedInstancesLaunchTemplate(asg, specification);
            if (mixedLaunchTemplate != null) {
                LaunchTemplate version = ec2Service.describeLaunchTemplateVersions(
                        asg.getRegion(),
                        mixedLaunchTemplate.getLaunchTemplateId(),
                        null,
                        AutoScalingService.launchTemplateVersionSelector(specification.getVersion()))
                        .getFirst();
                String resolvedVersion = version.getLatestVersionNumber() != null
                        ? version.getLatestVersionNumber()
                        : specification.getVersion();
                String instanceType = mixedInstancesInstanceType(asg, version);
                return new LaunchSource(
                        null,
                        version.getData().getImageId(),
                        instanceType,
                        version.getData().getKeyName(),
                        version.getData().effectiveSecurityGroupIds(),
                        version.getData().getInstanceTags(),
                        version.getData().tagsForResource(Ec2ResourceType.VOLUME.typeName()),
                        version.getData().tagsForResource(Ec2ResourceType.NETWORK_INTERFACE.typeName()),
                        Ec2UserDataDecoder.decodeIfMissing(
                                version.getData().getUserData(), version.getData().getEncodedUserData()),
                        version.getData().getEncodedUserData(),
                        ec2Service.iamInstanceProfileArn(version.getData()),
                        specification.getLaunchTemplateId() == null
                                ? mixedLaunchTemplate.getLaunchTemplateId()
                                : specification.getLaunchTemplateId(),
                        specification.getLaunchTemplateName(),
                        resolvedVersion,
                        version.getData().effectiveAssociatePublicIpAddress(),
                        version.getData().getBlockDeviceMappings(), version.getData().getMetadataOptions(),
                    version.getData().getCapacityReservationSpecification(),
                    version.getData().effectiveDeleteInterfaceOnTermination(),
                    version.getData().getInstanceInitiatedShutdownBehavior(), LaunchAddresses.of(version.getData()),
                    null, version.getData());
            }
        }

        return null;
    }

    /**
     * A launch configuration's block device mappings in the shape RunInstances takes. Auto Scaling
     * marks a suppressed device with a Boolean {@code NoDevice}, EC2 with an empty string.
     */
    private static List<LaunchTemplateData.BlockDeviceMapping> launchConfigurationBlockDevices(
            LaunchConfiguration configuration) {
        List<LaunchTemplateData.BlockDeviceMapping> mappings = new ArrayList<>();
        if (configuration.getBlockDeviceMappings() == null) {
            return mappings;
        }
        for (LaunchConfigurationBlockDeviceMapping source : configuration.getBlockDeviceMappings()) {
            LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
            mapping.setDeviceName(source.getDeviceName());
            mapping.setVirtualName(source.getVirtualName());
            mapping.setNoDevice(Boolean.TRUE.equals(source.getNoDevice()) ? "" : null);
            LaunchConfigurationBlockDeviceMapping.Ebs sourceEbs = source.getEbs();
            if (sourceEbs != null) {
                LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
                ebs.setSnapshotId(sourceEbs.getSnapshotId());
                ebs.setVolumeSize(sourceEbs.getVolumeSize());
                ebs.setVolumeType(sourceEbs.getVolumeType());
                ebs.setDeleteOnTermination(!Boolean.FALSE.equals(sourceEbs.getDeleteOnTermination()));
                ebs.setIops(sourceEbs.getIops());
                ebs.setThroughput(sourceEbs.getThroughput());
                ebs.setEncrypted(sourceEbs.getEncrypted());
                mapping.setEbs(ebs);
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    private static String encodeLegacyUserData(String userData) {
        return userData == null ? null : Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
    }

    private LaunchConfiguration resolveLaunchConfiguration(AutoScalingGroup asg) {
        String lcName = asg.getLaunchConfigurationName();
        if (lcName == null || lcName.isBlank()) {
            return null;
        }
        List<LaunchConfiguration> lcs = asgService.describeLaunchConfigurations(
                asg.getRegion(), List.of(lcName));
        return lcs.isEmpty() ? null : lcs.get(0);
    }

    private LaunchTemplate resolveLaunchTemplate(AutoScalingGroup asg) {
        String ltId = asg.getLaunchTemplateId();
        String ltName = asg.getLaunchTemplateName();
        if ((ltId == null || ltId.isBlank()) && (ltName == null || ltName.isBlank())) {
            return null;
        }
        return lookupLaunchTemplate(asg, ltId, ltName);
    }

    /**
     * The launch template a group points at, or null when it is gone. DescribeLaunchTemplates
     * reports an explicitly requested name or id that does not exist as an error, which must not
     * abort a reconcile pass: a group whose template was deleted simply has nothing to launch from.
     * Only those codes read as "gone"; any other failure propagates rather than quietly
     * skipping the group's scaling.
     */
    private LaunchTemplate lookupLaunchTemplate(AutoScalingGroup asg, String ltId, String ltName) {
        try {
            List<LaunchTemplate> launchTemplates = ec2Service.describeLaunchTemplates(
                    asg.getRegion(),
                    ltId == null || ltId.isBlank() ? List.of() : List.of(ltId),
                    ltName == null || ltName.isBlank() ? List.of() : List.of(ltName),
                    Map.of());
            return launchTemplates.isEmpty() ? null : launchTemplates.get(0);
        } catch (AwsException e) {
            if (!LAUNCH_TEMPLATE_NOT_FOUND_CODES.contains(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("ASG {0}: launch template {1} is gone: {2}",
                    asg.getAutoScalingGroupName(),
                    ltId == null || ltId.isBlank() ? ltName : ltId,
                    e.getMessage());
            return null;
        }
    }

    private MixedInstancesPolicy.LaunchTemplateSpecification mixedInstancesLaunchTemplateSpecification(
            AutoScalingGroup asg) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        if (policy == null || policy.getLaunchTemplate() == null) {
            return null;
        }
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                policy.getLaunchTemplate().getLaunchTemplateSpecification();
        if (specification == null) {
            return null;
        }
        String ltId = specification.getLaunchTemplateId();
        String ltName = specification.getLaunchTemplateName();
        if ((ltId == null || ltId.isBlank()) && (ltName == null || ltName.isBlank())) {
            return null;
        }
        return specification;
    }

    private LaunchTemplate resolveMixedInstancesLaunchTemplate(
            AutoScalingGroup asg, MixedInstancesPolicy.LaunchTemplateSpecification specification) {
        return lookupLaunchTemplate(
                asg, specification.getLaunchTemplateId(), specification.getLaunchTemplateName());
    }

    private String mixedInstancesInstanceType(AutoScalingGroup asg, LaunchTemplate version) {
        MixedInstancesPolicy policy = asg.getMixedInstancesPolicy();
        if (policy != null && policy.getLaunchTemplate() != null) {
            List<MixedInstancesPolicy.LaunchTemplateOverride> overrides =
                    policy.getLaunchTemplate().getOverrides();
            if (overrides != null) {
                for (MixedInstancesPolicy.LaunchTemplateOverride override : overrides) {
                    if (override.getInstanceType() != null && !override.getInstanceType().isBlank()) {
                        return override.getInstanceType();
                    }
                }
            }
        }
        return version.getData().getInstanceType();
    }

    /**
     * The options of a launch configuration as those of launch template data. Its instances have detailed monitoring
     * unless it says otherwise: "The default value is true (enabled)".
     */
    private static LaunchTemplateData launchConfigurationOptions(LaunchConfiguration lc) {
        LaunchTemplateData options = new LaunchTemplateData();
        options.setKernelId(lc.getKernelId());
        options.setRamDiskId(lc.getRamDiskId());
        options.setEbsOptimized(lc.getEbsOptimized());
        LaunchTemplateData.Monitoring monitoring = new LaunchTemplateData.Monitoring();
        monitoring.setEnabled(!Boolean.FALSE.equals(lc.getInstanceMonitoringEnabled()));
        options.setMonitoring(monitoring);
        return options;
    }

    private record LaunchSource(
            String launchConfigurationName,
            String imageId,
            String instanceType,
            String keyName,
            List<String> securityGroupIds,
            List<Tag> instanceTags,
            List<Tag> volumeTags,
            List<Tag> networkInterfaceTags,
            String userData,
            String encodedUserData,
            String iamInstanceProfile,
            String launchTemplateId,
            String launchTemplateName,
            String launchTemplateVersion,
            Boolean associatePublicIpAddress,
            List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings,
            LaunchTemplateData.MetadataOptions metadataOptions,
            LaunchTemplateData.CapacityReservationSpecification capacityReservationSpecification,
            Boolean deleteInterface,
            String shutdownBehavior,
            LaunchAddresses addresses,
            String tenancy,
            LaunchTemplateData options) {}

    // Override for describeAutoScalingGroups with null region (all regions)
    // The service only filters by region when non-null; null means all.
    // We add a bridge here to avoid changing the service signature.
}
