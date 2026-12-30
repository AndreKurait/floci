package io.floci.aws.services.autoscaling;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2Service;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Descriptions of a group whose deletion waits for EC2 to take its instances' terminations. */
@Timeout(60)
class AutoScalingDescribeDuringDeletionTest {
    private static final String REGION = "us-east-1";
    private static final String GROUP = "ending";

    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final CountDownLatch terminating = new CountDownLatch(1);
    private final CountDownLatch end = new CountDownLatch(1);
    private AutoScalingService service;
    private AutoScalingQueryHandler handler;
    private AutoScalingGroup group;

    @BeforeEach
    void aGroupWithOneInstanceWhoseTerminationIsTakenOnlyWhenToldTo() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().autoscaling().maxCapacityReservationIds()).thenReturn(1);
        when(config.services().autoscaling().multipleCapacityReservationScopes()).thenReturn(Optional.empty());
        service = new AutoScalingService(null, mock(ElbV2Service.class), config, null);
        service.regionResolver = new RegionResolver(REGION, "000000000000");
        service.createAutoScalingGroup(REGION, GROUP, null, "lt-test", null, "1", null, 1, 3, 1, 300,
                List.of(REGION + "a"), List.of(), List.of(), List.of(), "EC2", 0, List.of("Default"), Map.of(), Map.of(),
                AsgOptionalFields.none());
        service.ec2Service = ec2;
        group = service.describeAutoScalingGroups(REGION, List.of(GROUP)).getFirst();
        group.getInstances().add(member(null));
        service.saveAutoScalingGroupIfPresent(group);
        handler = new AutoScalingQueryHandler(service, mock(AutoScalingNotifications.class),
                mock(AutoScalingReconciler.class), mock(AutoScalingInstanceLauncher.class),
                mock(PredictiveScalingForecasts.class));
        when(ec2.terminateInstances(eq(REGION), anyList())).thenAnswer(call -> {
            terminating.countDown();
            assertTrue(end.await(30, TimeUnit.SECONDS));
            return List.of();
        });
    }

    @AfterEach
    void letEverythingEnd() {
        end.countDown();
    }

    // Catches: a client that polls the group it deletes and times out, as the deletion holds the group's lock.
    @Test
    void aDescriptionAnswersWhileEc2TakesTheTerminations() throws Exception {
        CompletableFuture<Void> deletion = deletion();
        assertTrue(terminating.await(10, TimeUnit.SECONDS));

        for (int asked = 0; asked < 2; asked++) {
            String xml = description().get(5, TimeUnit.SECONDS);
            assertTrue(xml.contains("<Status>Delete in progress</Status>"), xml);
            assertTrue(xml.contains("<DesiredCapacity>0</DesiredCapacity>"), xml);
            assertTrue(xml.contains("<InstanceId>i-1</InstanceId>"), xml);
        }
        assertFalse(deletion.isDone());

        end.countDown();
        deletion.get(10, TimeUnit.SECONDS);
        assertFalse(description().get(5, TimeUnit.SECONDS).contains(GROUP));
    }

    // Catches: a second deletion that waits for the first and holds up every description behind it.
    @Test
    void aSecondDeletionHoldsUpNoDescription() throws Exception {
        CompletableFuture<Void> first = deletion();
        assertTrue(terminating.await(10, TimeUnit.SECONDS));
        AtomicReference<Thread> waiting = new AtomicReference<>();
        CompletableFuture<Void> second = started("second-deletion", waiting,
                () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
        await().atMost(Duration.ofSeconds(10)).until(() -> waiting.get().getState() == Thread.State.BLOCKED);

        assertTrue(description().get(5, TimeUnit.SECONDS).contains("<Status>Delete in progress</Status>"));

        end.countDown();
        first.get(10, TimeUnit.SECONDS);
        ExecutionException refused = assertThrows(ExecutionException.class, () -> second.get(10, TimeUnit.SECONDS));
        assertEquals("ValidationError", assertInstanceOf(AwsException.class, refused.getCause()).getErrorCode());
    }

    // Catches: a description that asked before the deletion and is then left waiting for the terminations.
    @Test
    void aDescriptionThatWaitedForAChangeIsAnsweredBeforeTheDeletionBegins() throws Exception {
        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        CompletableFuture<Void> change = started("change", new AtomicReference<>(), () ->
                service.reconcileIfPresent(group, () -> {
                    group.setMaxSize(7);
                    changing.countDown();
                    awaitUninterrupted(changed);
                    group.setMinSize(5);
                }));
        assertTrue(changing.await(10, TimeUnit.SECONDS));
        AtomicReference<Thread> reader = new AtomicReference<>();
        CompletableFuture<String> described = new CompletableFuture<>();
        started("description", reader, () -> described.complete(describe()));
        await().atMost(Duration.ofSeconds(10)).until(() -> reader.get().getState() == Thread.State.BLOCKED);
        AtomicReference<Thread> deleter = new AtomicReference<>();
        CompletableFuture<Void> deletion = started("deletion", deleter,
                () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
        await().atMost(Duration.ofSeconds(10)).until(() -> deleter.get().getState() == Thread.State.WAITING
                || deleter.get().getState() == Thread.State.BLOCKED);

        assertFalse(described.isDone(), "a change half made is not described");
        changed.countDown();

        String xml = described.get(5, TimeUnit.SECONDS);
        assertTrue(xml.contains("<MinSize>5</MinSize>") && xml.contains("<MaxSize>7</MaxSize>"), xml);
        assertFalse(xml.contains("Delete in progress"), xml);
        change.get(10, TimeUnit.SECONDS);
        end.countDown();
        deletion.get(10, TimeUnit.SECONDS);
    }

    // Catches: a deletion that ends or fails, and changes the group, under a description being written.
    @Test
    void theDeletionGoesOnOnlyOnceTheDescriptionIsWritten() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch read = new CountDownLatch(1);
        group.getInstances().clear();
        group.getInstances().add(member(() -> {
            if (Thread.currentThread().getName().equals("slow-description")) {
                reading.countDown();
                awaitUninterrupted(read);
            }
        }));
        AtomicReference<Thread> deleter = new AtomicReference<>();
        CompletableFuture<Void> deletion = started("deletion", deleter,
                () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
        assertTrue(terminating.await(10, TimeUnit.SECONDS));
        CompletableFuture<String> described = new CompletableFuture<>();
        started("slow-description", new AtomicReference<>(), () -> described.complete(describe()));
        assertTrue(reading.await(10, TimeUnit.SECONDS));

        end.countDown();
        await().atMost(Duration.ofSeconds(10)).until(() -> deleter.get().getState() == Thread.State.WAITING);
        assertEquals(1, service.describeAutoScalingGroups(REGION, List.of(GROUP)).size());
        read.countDown();

        assertTrue(described.get(5, TimeUnit.SECONDS).contains("<InstanceId>i-1</InstanceId>"));
        deletion.get(10, TimeUnit.SECONDS);
        assertTrue(service.describeAutoScalingGroups(REGION, List.of(GROUP)).isEmpty());
    }

    // Catches: a deletion that failed and leaves the group's descriptions without the group's lock.
    @Test
    void afterAFailedDeletionADescriptionWaitsForChangesAgain() throws Exception {
        when(ec2.terminateInstances(eq(REGION), anyList())).thenThrow(new IllegalStateException("EC2 refuses"));
        assertThrows(IllegalStateException.class, () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
        assertTrue(describe().contains("<Status>Delete in progress</Status>"));

        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch changed = new CountDownLatch(1);
        CompletableFuture<Void> change = started("change", new AtomicReference<>(), () ->
                service.withGroup(REGION, GROUP, asg -> {
                    changing.countDown();
                    awaitUninterrupted(changed);
                    return null;
                }));
        assertTrue(changing.await(10, TimeUnit.SECONDS));
        AtomicReference<Thread> reader = new AtomicReference<>();
        CompletableFuture<Void> described = started("description", reader, this::describe);
        await().atMost(Duration.ofSeconds(10)).until(() -> reader.get().getState() == Thread.State.BLOCKED);
        assertFalse(described.isDone());

        changed.countDown();
        described.get(10, TimeUnit.SECONDS);
        change.get(10, TimeUnit.SECONDS);
    }

    private CompletableFuture<Void> deletion() {
        return started("deletion", new AtomicReference<>(), () -> service.deleteAutoScalingGroup(REGION, GROUP, true));
    }

    private CompletableFuture<String> description() {
        CompletableFuture<String> described = new CompletableFuture<>();
        started("description", new AtomicReference<>(), () -> described.complete(describe()))
                .exceptionally(failure -> {
                    described.completeExceptionally(failure);
                    return null;
                });
        return described;
    }

    private String describe() {
        MultivaluedHashMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.add("AutoScalingGroupNames.member.1", GROUP);
        try (Response response = handler.handle("DescribeAutoScalingGroups", parameters, REGION)) {
            assertEquals(200, response.getStatus());
            return response.getEntity().toString();
        }
    }

    private static CompletableFuture<Void> started(String name, AtomicReference<Thread> thread, Runnable work) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        thread.set(Thread.ofPlatform().name(name).daemon().start(() -> {
            try {
                work.run();
                done.complete(null);
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        }));
        return done;
    }

    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The instance i-1 in service, which runs {@code whenRead} each time its ID is read. */
    private static AsgInstance member(Runnable whenRead) {
        AsgInstance member = new AsgInstance() {
            @Override
            public String getInstanceId() {
                if (whenRead != null) {
                    whenRead.run();
                }
                return super.getInstanceId();
            }
        };
        member.setInstanceId("i-1");
        member.setAvailabilityZone(REGION + "a");
        member.setLifecycleState("InService");
        member.setHealthStatus("Healthy");
        return member;
    }
}
