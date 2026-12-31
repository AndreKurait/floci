package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.cloudformation.provisioners.AutoScalingGroupCfnProvisioner;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The deletion of a group with instances, which goes on behind the answer until the instances are terminated. */
@Timeout(60)
class AutoScalingGroupDeletionTest {
    private static final String REGION = "us-east-1";
    private static final String GROUP = "ending";
    private static final Duration SOON = Duration.ofSeconds(10);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Ec2Service ec2 = mock(Ec2Service.class);
    /** What EC2 has, by ID. An instance that is terminated stays "shutting-down" until a test ends it. */
    private final Map<String, Instance> instances = new ConcurrentHashMap<>();
    private final List<String> terminated = new CopyOnWriteArrayList<>();
    private final AtomicReference<String> refusal = new AtomicReference<>();
    private AutoScalingService service;
    private AutoScalingReconciler reconciler;
    private AutoScalingQueryHandler handler;
    private AutoScalingGroup group;

    @BeforeEach
    void aGroupWithOneInstance() {
        useService(null);
        when(ec2.describeInstances(eq(REGION), anyList(), any())).thenAnswer(call -> {
            Reservation reservation = new Reservation();
            reservation.setInstances(List.copyOf(instances.values()));
            return List.of(reservation);
        });
        when(ec2.terminateInstances(eq(REGION), anyList())).thenAnswer(call -> {
            if (refusal.get() != null) {
                throw new AwsException("InternalError", refusal.get(), 500);
            }
            List<String> ids = call.getArgument(1);
            terminated.addAll(ids);
            ids.forEach(id -> instances.get(id).setState(new InstanceState(32, "shutting-down")));
            return List.of();
        });
        when(ec2.awaitTerminated(eq(REGION), anyList(), any())).thenAnswer(call -> {
            Thread.sleep(10);
            List<String> ids = call.getArgument(1);
            return ids.stream().filter(id -> !"terminated".equals(instances.get(id).getState().getName())).toList();
        });
    }

    @AfterEach
    void stopWhatStillRuns() {
        service.deletions.stop();
    }

    // Catches: an answer that waits for the instances, and a group that is gone before they are.
    @Test
    void theAnswerComesAtOnceAndTheGroupStaysUntilItsInstancesAreTerminated() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));

        String xml = describe();
        assertTrue(xml.contains("<Status>Delete in progress</Status>"), xml);
        assertTrue(xml.contains("<MinSize>0</MinSize>") && xml.contains("<MaxSize>0</MaxSize>")
                && xml.contains("<DesiredCapacity>0</DesiredCapacity>"), xml);
        assertTrue(xml.contains("<InstanceId>i-1</InstanceId>") && xml.contains("InService"), xml);

        service.deleteAutoScalingGroup(REGION, GROUP, true);
        assertRefused("ResourceInUse", null, () -> service.deleteAutoScalingGroup(REGION, GROUP, false));
        assertEquals(List.of("i-1"), terminated, "a repeated deletion terminates nothing again");

        ends("i-1");
        awaitGone();
        assertRefused("ValidationError", "AutoScalingGroup name not found - AutoScalingGroup 'ending' not found",
                () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
    }

    // Catches: a change that brings a group back to life, or an instance into it, while it is being deleted.
    @Test
    void aGroupBeingDeletedRefusesWhatWouldChangeItAndTakesWhatOnlyDescribesIt() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);

        String modified = "The AutoScaling group may not be modified while it is pending delete";
        assertRefused("ValidationError", modified, () -> service.updateAutoScalingGroup(REGION, GROUP, null, null, null,
                null, null, 1, 2, 1, null, null, null, null, null, null, AsgOptionalFields.none()));
        assertRefused("ValidationError", modified, () -> service.attachInstances(REGION, GROUP, List.of("i-2")));
        assertRefused("ValidationError", modified,
                () -> service.enterStandby(REGION, GROUP, List.of("i-1"), true));
        assertRefused("ValidationError", modified,
                () -> service.terminateInstanceInAutoScalingGroup(REGION, "i-1", false));
        assertRefused("ValidationError", modified, () -> service.withGroup(REGION, GROUP, asg -> null));
        assertRefused("ValidationError", modified, () -> service.putWarmPool(REGION, GROUP, null, 1, null, null));
        assertRefused("ValidationError", "New SetDesiredCapacity value 1 is above max value 0 for the AutoScalingGroup.",
                () -> service.setDesiredCapacity(REGION, GROUP, 1));
        assertRefused("ValidationError", "Processes may not be suspended while the AutoScaling group is pending delete",
                () -> service.suspendProcesses(REGION, GROUP, List.of("Launch")));
        assertRefused("AlreadyExists", "AutoScalingGroup by this name already exists - A group with the name ending"
                + " already exists and is pending delete.  Please wait until Autoscaling completes the deletion process"
                + " before creating another group with the same name.", this::createGroup);

        service.createOrUpdateTags(REGION, GROUP, "auto-scaling-group", Map.of("a", "b"), Map.of("a", false));
        assertEquals("b", service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst().getTags().get("a"));
        assertEquals(0, group.getDesiredCapacity());
    }

    // Catches: an instance that outlives its group, launched when the deletion came but not a member yet, or standing by.
    @Test
    void theGroupGoesOnlyOnceNoInstanceOfItIsLeft() {
        group.getInstances().add(member("i-standby", "Standby"));
        runs("i-standby");
        launched("i-unrecorded", group.getAutoScalingGroupArn());

        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.size() == 3);
        ends("i-1");
        ends("i-standby");
        launched("i-late", group.getAutoScalingGroupArn());
        ends("i-unrecorded");
        await().atMost(SOON).until(() -> terminated.contains("i-late"));
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of(GROUP)).size());

        ends("i-late");
        awaitGone();
    }

    // Catches: a deletion that takes an instance for its group's because of the name on it alone. An earlier group of
    // the name may have left it, and it may have started again since; or its owner attached it when Floci was stopped.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInstanceThatTheGroupDidNotLaunchOutlivesIt(boolean force) {
        launched("i-earlier", group.getAutoScalingGroupArn().replaceFirst("autoScalingGroup:[^:]+",
                "autoScalingGroup:11111111-2222-3333-4444-555555555555"));
        launched("i-attached", null);
        instances.values().forEach(instance -> instance.setLaunchTime(Instant.now().plusSeconds(60)));
        if (!force) {
            group.getInstances().clear();
        }

        service.deleteAutoScalingGroup(REGION, GROUP, force);
        if (force) {
            await().atMost(SOON).until(() -> terminated.contains("i-1"));
            ends("i-1");
        }

        awaitGone();
        assertEquals(force ? List.of("i-1") : List.of(), terminated);
    }

    // Catches: an instance that ends although nobody asked for that, or that a deleted group leaves behind.
    @Test
    void withoutForceDeleteAGroupStaysWhileSomethingItLaunchedStands() {
        group.getInstances().clear();
        launched("i-unrecorded", group.getAutoScalingGroupArn());

        assertRefused("ResourceInUse", "Auto Scaling group 'ending' has 1 instance(s). Set ForceDelete=true to delete"
                + " anyway.", () -> service.deleteAutoScalingGroup(REGION, GROUP, false));

        assertNull(group.getStatus());
        assertEquals(1, group.getDesiredCapacity());
        assertEquals(List.of(), terminated);
        ends("i-unrecorded");
        service.deleteAutoScalingGroup(REGION, GROUP, false);
        assertTrue(service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
    }

    // Catches: a deletion that terminates an instance its group had handed back to its owner.
    @Test
    void aDetachedInstanceOutlivesTheGroup() {
        launched("i-1", group.getAutoScalingGroupArn());
        letInstancesGo();

        service.detachInstances(REGION, GROUP, List.of("i-1"), false);
        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals(List.of(), terminated);
    }

    // Catches: a deletion that waits for a scale-out of its group until the client gives it up and repeats it, and one
    // that then leaves the instance of that scale-out running, or the sizes a change of that moment set.
    @Test
    void theAnswerDoesNotWaitForWhoeverHoldsTheGroup() throws Exception {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().daemon().start(() -> service.reconcileIfPresent(group, () -> {
            held.countDown();
            awaitUninterrupted(release);
            runs("i-late");
            group.getInstances().add(member("i-late", "Pending"));
            group.setMaxSize(3);
            group.setDesiredCapacity(2);
            service.saveAutoScalingGroupIfPresent(group);
        }));
        assertTrue(held.await(10, TimeUnit.SECONDS));

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
        assertEquals("Delete in progress", group.getStatus());
        assertEquals(List.of(), terminated);

        release.countDown();
        holder.join();
        await().atMost(SOON).until(() -> terminated.size() == 2);
        assertEquals(0, group.getMaxSize());
        assertEquals(0, group.getDesiredCapacity());
        ends("i-1");
        ends("i-late");
        awaitGone();
    }

    // States what no answer can prevent: a client that lost the answer and repeats the request once the group is gone
    // and another one has its name means that one, as on AWS.
    @Test
    void aRepeatThatArrivesAfterTheNextGroupWasMadeDeletesThatOne() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        ends("i-1");
        awaitGone();
        service.ec2Service = null;
        AutoScalingGroup next = createGroup();
        service.ec2Service = ec2;
        next.getInstances().add(member("i-2", "InService"));
        runs("i-2");

        service.deleteAutoScalingGroup(REGION, GROUP, true);

        assertEquals("Delete in progress", next.getStatus());
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1", "i-2")));
        ends("i-2");
        awaitGone();
    }

    // Catches: a stack that takes its group for deleted, or fails, because the group is being deleted already, and one
    // that holds the group's lock while it waits.
    @Test
    void aStackWaitsForADeletionThatRunsAlready() throws Exception {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        CompletableFuture<Void> stack = stacksDeletion();
        await().during(Duration.ofMillis(200)).atMost(SOON).until(() -> !stack.isDone());

        CompletableFuture<String> described = CompletableFuture.supplyAsync(this::describe);
        assertTrue(described.get(5, TimeUnit.SECONDS).contains("Delete in progress"));

        ends("i-1");
        stack.get(10, TimeUnit.SECONDS);
        assertTrue(service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
        assertEquals(List.of("i-1"), terminated);
    }

    // Catches: a stack that waits for ever, and a deletion that ends with the wait for it.
    @Test
    void aStackGivesUpAfterItsTimeAndTheDeletionGoesOn() {
        assertRefused("ResourceInUse", null,
                () -> service.deleteAutoScalingGroupIfPresent(REGION, GROUP, Duration.ofMillis(100)));

        ends("i-1");
        awaitGone();
    }

    // Catches: a failure nobody sees, one reported again with every attempt, and a deletion that is not repeated.
    @Test
    void aFailedDeletionIsReportedOnceAndRepeatedUntilItSucceeds() {
        refusal.set("EC2 refuses");
        for (int attempt = 0; attempt < 2; attempt++) {
            ExecutionException failed = assertThrows(ExecutionException.class,
                    () -> stacksDeletion().get(10, TimeUnit.SECONDS));
            assertEquals("EC2 refuses", assertInstanceOf(AwsException.class, failed.getCause()).getMessage());
        }
        List<ScalingActivity> failures = service.describeScalingActivities(REGION, GROUP);
        assertEquals(1, failures.size());
        assertEquals("Failed", failures.getFirst().getStatusCode());
        assertEquals("EC2 refuses", failures.getFirst().getStatusMessage());
        assertTrue(failures.getFirst().getCause().endsWith(" a user request force deleted AutoScaling group changing"
                + " the desired capacity from 1 to 0."), failures.getFirst().getCause());
        assertTrue(describe().contains("Delete in progress"));

        refusal.set(null);
        reconciler.reconcile(group);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        ends("i-1");
        awaitGone();
    }

    // Catches: a group a stopped Floci left half deleted, and that stays so for ever.
    @Test
    void aDeletionGoesOnAfterARestart() {
        refusal.set("EC2 refuses");
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        restart();

        refusal.set(null);
        reconciler.reconcile(group);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        ends("i-1");
        awaitGone();
    }

    // Catches: instances that serve on since a deletion failed in an older version, ended by an update of Floci.
    @Test
    void aGroupThatAnOlderVersionLeftHalfDeletedStaysUntilSomebodyAsksAgain() {
        useStoredByAnOlderVersion();

        reconciler.reconcile(group);
        await().during(Duration.ofMillis(300)).atMost(SOON).until(() -> terminated.isEmpty());
        assertSame(group, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());

        refusal.set("EC2 refuses");
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        assertEquals(0, group.getMaxSize());
        assertTrue(group.getDeletionCause().endsWith(" a user request force deleted AutoScaling group changing the"
                + " desired capacity from 1 to 0."), group.getDeletionCause());
        restart();
        refusal.set(null);
        reconciler.reconcile(group);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        ends("i-1");
        awaitGone();
    }

    // Catches: an update of Floci that takes away the only way to keep an instance of a group that is half deleted.
    @Test
    void aGroupThatAnOlderVersionLeftHalfDeletedLetsItsInstanceGo() {
        useStoredByAnOlderVersion();
        launched("i-1", group.getAutoScalingGroupArn());
        letInstancesGo();

        service.ec2Service = null;
        service.updateAutoScalingGroup(REGION, GROUP, null, null, null, null, null, 0, 2, 1, null, null, null, null,
                null, null, AsgOptionalFields.none());
        service.ec2Service = ec2;
        assertEquals(2, group.getMaxSize());
        assertRefused("AlreadyExists", "Auto Scaling group 'ending' already exists.", this::createGroup);
        service.detachInstances(REGION, GROUP, List.of("i-1"), true);
        service.deleteAutoScalingGroup(REGION, GROUP, true);

        awaitGone();
        assertEquals(List.of(), terminated);
    }

    // Catches: a stack that Floci's end leaves as failed, which nothing takes up again after the next start.
    @Test
    void aStackThatWaitsWhenFlociEndsIsNotToldOfAFailure() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        CompletableFuture<Void> stack = stacksDeletion();

        service.deletions.onStop(null);
        CompletableFuture<Void> late = stacksDeletion();

        await().during(Duration.ofMillis(300)).atMost(SOON).until(() -> !stack.isDone() && !late.isDone());
        assertTrue(service.describeScalingActivities(REGION, GROUP).isEmpty(), "a stop is no failure");
        assertEquals("Delete in progress", group.getStatus());
    }

    // Catches: a deletion that ends with another account's, and one that a sweep starts again before the closed
    // account's records are gone.
    @Test
    void closingAnAccountEndsItsDeletionsAndNoOther() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        CompletableFuture<Void> stack = stacksDeletion();
        assertEquals(0, service.deletions.purgeOrder(), "before EC2's part");

        service.deletions.purgeAccount("111122223333");
        await().during(Duration.ofMillis(200)).atMost(SOON).until(() -> !stack.isDone());

        service.deletions.purgeAccount("000000000000");
        assertThrows(ExecutionException.class, () -> stack.get(10, TimeUnit.SECONDS));
        ends("i-1");
        reconciler.reconcile(group);
        await().during(Duration.ofMillis(200)).atMost(SOON)
                .until(() -> !service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
        assertTrue(service.describeScalingActivities(REGION, GROUP).isEmpty());
    }

    // Catches: an activity stored for an account after its records are gone, by a termination that ends late.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTerminationThatOutlastsItsAccountLeavesNoTrace(boolean succeeds) throws Exception {
        LateTermination late = lateTermination(succeeds);
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        assertTrue(late.asked().await(10, TimeUnit.SECONDS));

        assertThrows(IllegalStateException.class, () -> service.deletions.purgeAccount("000000000000"),
                "the purge is tried again");
        service.groups.clear();
        late.release().countDown();
        assertTrue(late.thread().get().join(Duration.ofSeconds(10)));

        service.deletions.purgeAccount("000000000000");
        assertEquals(List.of(), service.describeScalingActivities(REGION, GROUP));
    }

    // Catches: an activity of a group that is no longer stored, whoever removed it.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTerminationThatOutlastsItsGroupLeavesNoTrace(boolean succeeds) throws Exception {
        LateTermination late = lateTermination(succeeds);
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        assertTrue(late.asked().await(10, TimeUnit.SECONDS));

        service.groups.clear();
        late.release().countDown();
        assertTrue(late.thread().get().join(Duration.ofSeconds(10)));

        assertEquals(List.of(), service.describeScalingActivities(REGION, GROUP));
    }

    // Catches: a deletion that goes on after a reset and removes the group made since under the name.
    @Test
    void aDeletionStoppedByAResetTouchesNoLaterGroup() {
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        await().atMost(SOON).until(() -> terminated.equals(List.of("i-1")));
        CompletableFuture<Void> stack = stacksDeletion();

        service.deletions.beforeReset();
        assertThrows(ExecutionException.class, () -> stack.get(10, TimeUnit.SECONDS));
        ends("i-1");
        assertSame(group, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst(), "stopped is stopped");
        reconciler.reconcile(group);
        assertSame(group, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst(), "until the reset is over");
        assertTrue(service.describeScalingActivities(REGION, GROUP).isEmpty(), "a stop is no failure");
        service.groups.clear();
        service.deletions.clear();
        service.ec2Service = null;
        AutoScalingGroup next = createGroup();
        service.ec2Service = ec2;
        service.deletions.afterReset();

        reconciler.reconcile(group);
        assertSame(next, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());
        assertNull(next.getStatus());
    }

    // Catches: a deletion that outlasts the stop and then writes under the name of a group made after the reset.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTerminationThatOutlastsAResetLeavesNoTrace(boolean succeeds) throws Exception {
        LateTermination late = lateTermination(succeeds);
        service.deleteAutoScalingGroup(REGION, GROUP, true);
        assertTrue(late.asked().await(10, TimeUnit.SECONDS));

        service.deletions.beforeReset();
        service.groups.clear();
        service.ec2Service = null;
        AutoScalingGroup next = createGroup();
        service.ec2Service = ec2;
        service.deletions.afterReset();
        late.release().countDown();
        assertTrue(late.thread().get().join(Duration.ofSeconds(10)));

        assertEquals(List.of(), service.describeScalingActivities(REGION, GROUP));
        assertSame(next, service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());
        assertNull(next.getStatus());
        assertEquals(1, next.getDesiredCapacity());
    }

    // Catches: a deletion that waited for a change of its group and then deletes the group made since under the name.
    @Test
    void aDeletionSparesAGroupMadeSinceItWasCalledFor() throws Exception {
        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch waits = new CountDownLatch(1);
        AtomicReference<AutoScalingGroup> made = new AtomicReference<>();
        Thread change = Thread.ofPlatform().daemon().start(() -> service.reconcileIfPresent(group, () -> {
            changing.countDown();
            awaitUninterrupted(waits);
            service.groups.clear();
            service.ec2Service = null;
            made.set(createGroup());
            service.ec2Service = ec2;
        }));
        assertTrue(changing.await(10, TimeUnit.SECONDS));
        CompletableFuture<Void> stack = new CompletableFuture<>();
        Thread deletion = Thread.ofPlatform().daemon().start(() -> deleteAsAStack(stack));
        await().atMost(SOON).until(() -> "Delete in progress".equals(group.getStatus()));
        waits.countDown();

        stack.get(10, TimeUnit.SECONDS);
        change.join();
        assertSame(made.get(), service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst());
        assertNull(made.get().getStatus());
        assertEquals(List.of(), terminated);
    }

    /** A service with the group and its instance; {@code events} may be null. */
    private void useService(AutoScalingEventPublisher events) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        service = new AutoScalingService(null, mock(ElbV2Service.class),
                SharedStubs.among(EmulatorConfig.class, config), null, events);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        group = createGroup();
        group.getInstances().add(member("i-1", "InService"));
        service.saveAutoScalingGroupIfPresent(group);
        service.ec2Service = ec2;
        runs("i-1");
        reconciler = AutoScalingReconcilers.create(service, ec2, mock(ElbV2Service.class));
        handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
    }

    /** Another process on what this one has stored: only what is in the records is left. */
    private void restart() {
        service.deletions.onStop(null);
        String stored = JSON.writeValueAsString(group);
        useService(null);
        useStored(stored);
    }

    /** The group as a version stored it whose deletion failed: marked, and nothing that says who asked for it. */
    private void useStoredByAnOlderVersion() {
        useStored("""
                {"autoScalingGroupName": "ending", "region": "us-east-1", "status": "Delete in progress",
                 "autoScalingGroupArn": "%s", "launchTemplateId": "lt-test", "launchTemplateVersion": "1",
                 "minSize": 1, "maxSize": 3, "desiredCapacity": 1, "availabilityZones": ["us-east-1a"],
                 "instances": [{"instanceId": "i-1", "availabilityZone": "us-east-1a", "lifecycleState": "InService",
                                "healthStatus": "Healthy"}]}
                """.formatted(group.getAutoScalingGroupArn()));
    }

    private void useStored(String record) {
        group = JSON.readValue(record, AutoScalingGroup.class);
        service.groups.put(AutoScalingService.asgKey(REGION, GROUP), group);
    }

    /** EC2 forgets who launched an instance once its group lets it go. */
    private void letInstancesGo() {
        doAnswer(call -> {
            call.<List<String>>getArgument(1).forEach(id -> instances.get(id).setLaunchingGroupArn(null));
            return null;
        }).when(ec2).releaseFromGroup(eq(REGION), anyList());
    }

    private record LateTermination(CountDownLatch asked, CountDownLatch release, AtomicReference<Thread> thread) {
    }

    /** Has EC2 take a termination only once it is released, whoever interrupts it. */
    private LateTermination lateTermination(boolean succeeds) {
        useService(new AutoScalingEventPublisher(mock(EventBridgeService.class), new ObjectMapper()));
        service.deletions = new AutoScalingGroupDeletions(Duration.ofMillis(50));
        LateTermination late = new LateTermination(new CountDownLatch(1), new CountDownLatch(1),
                new AtomicReference<>());
        doAnswer(call -> {
            late.thread().set(Thread.currentThread());
            late.asked().countDown();
            while (late.release().getCount() > 0) {
                LockSupport.parkNanos(1_000_000);
                Thread.interrupted();
            }
            if (!succeeds) {
                throw new AwsException("InternalError", "EC2 refuses", 500);
            }
            return List.of();
        }).when(ec2).terminateInstancesWithCompletion(eq(REGION), anyList(), any());
        return late;
    }

    private AutoScalingGroup createGroup() {
        service.createAutoScalingGroup(REGION, GROUP, null, "lt-test", null, "1", null, 1, 3, 1, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        return service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
    }

    private static AsgInstance member(String id, String lifecycleState) {
        AsgInstance member = new AsgInstance();
        member.setInstanceId(id);
        member.setAvailabilityZone(REGION + "a");
        member.setLifecycleState(lifecycleState);
        member.setHealthStatus("Healthy");
        return member;
    }

    private Instance runs(String id) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setState(new InstanceState(16, "running"));
        instances.put(id, instance);
        return instance;
    }

    /** Runs and has the group's name on it, launched by the group {@code groupArn}, or by its owner when null. */
    private void launched(String id, String groupArn) {
        Instance instance = runs(id);
        instance.setTags(List.of(new Tag(AutoScalingService.GROUP_NAME_TAG, GROUP)));
        instance.setLaunchingGroupArn(groupArn);
    }

    private void ends(String id) {
        instances.get(id).setState(new InstanceState(48, "terminated"));
    }

    private void awaitGone() {
        await().atMost(SOON).until(() -> service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
    }

    private CompletableFuture<Void> stacksDeletion() {
        CompletableFuture<Void> done = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> deleteAsAStack(done));
        return done;
    }

    private void deleteAsAStack(CompletableFuture<Void> done) {
        try {
            new AutoScalingGroupCfnProvisioner(service, mock(AutoScalingNotifications.class))
                    .delete("AWS::AutoScaling::AutoScalingGroup", GROUP, REGION);
            done.complete(null);
        } catch (RuntimeException failure) {
            done.completeExceptionally(failure);
        }
    }

    private String describe() {
        MultivaluedHashMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.add("AutoScalingGroupNames.member.1", GROUP);
        try (Response response = handler.handle("DescribeAutoScalingGroups", parameters, REGION)) {
            assertEquals(200, response.getStatus());
            return response.getEntity().toString();
        }
    }

    private static void assertRefused(String code, String message, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(code, refused.getErrorCode());
        if (message != null) {
            assertEquals(message, refused.getMessage());
        }
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
