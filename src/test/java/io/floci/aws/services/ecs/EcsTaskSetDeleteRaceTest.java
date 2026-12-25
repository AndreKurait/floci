package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.CreateTaskSetRequest;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskSet;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A task set that is deleted while another call changes it, or its service, does not come back. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcsTaskSetDeleteRaceTest {

    private static final String REGION = "us-east-1";
    private static final String CLUSTER = "cluster";
    private static final String SERVICE = "service";
    private static final String FAMILY = "app";

    private final ParkingClock clock = new ParkingClock();
    private final Queue<RuntimeException> refusals = new ConcurrentLinkedQueue<>();
    private EcsService service;

    @BeforeEach
    void setUp() {
        service = EcsServiceFixtures.builder().clock(clock).build();
        service.createCluster(CLUSTER, REGION);
        ContainerDefinition container = new ContainerDefinition();
        container.setName("app");
        container.setImage("app:1");
        container.setEssential(true);
        service.registerTaskDefinition(FAMILY, List.of(container), null, null, null, null, null, List.of(), REGION);
    }

    @AfterEach
    void stop() {
        clock.release();
        service.stopManagedContainers();
    }

    @Test
    void aTaskSetDeletedWhileItIsScaledStaysDeleted() throws InterruptedException {
        createService("EXTERNAL");
        String scaled = createTaskSet().getId();

        // The update has read the task set and looks at the clock for its updatedAt.
        overlap(() -> service.updateTaskSet(CLUSTER, SERVICE, scaled, 50, "PERCENT", REGION), 1,
                () -> service.deleteTaskSet(CLUSTER, SERVICE, scaled, true, REGION));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals(List.of(), taskSets());
    }

    @Test
    void aTaskSetDeletedWhileAnotherBecomesPrimaryStaysDeleted() throws InterruptedException {
        createService("CODE_DEPLOY");
        String blue = taskSets().getFirst();
        String green = createTaskSet().getId();
        service.reconcile();

        // The change has read both task sets and looks at the clock again as blue's tasks have come to run.
        overlap(() -> service.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION), 2,
                () -> service.deleteTaskSet(CLUSTER, SERVICE, blue, true, REGION));

        assertEquals(List.of(), List.copyOf(refusals));
        assertEquals(List.of(green), taskSets());
    }

    @Test
    void aTaskSetDeletedWhileItsTasksStartLeavesNoneRunning() throws InterruptedException {
        createService("CODE_DEPLOY");
        String green = createTaskSet().getId();

        // The start looks at the clock for the createdAt of its first task.
        overlap(() -> service.startTaskSetTasks(CLUSTER, SERVICE, green, REGION), 1,
                () -> service.deleteTaskSet(CLUSTER, SERVICE, green, true, REGION));

        assertEquals(List.of("TaskSetNotFoundException"), refusalCodes());
        assertEquals(0, tasksOf(green, "RUNNING"));
        assertEquals(2, tasksOf(green, "STOPPED"));
    }

    /** The service runs them, as those of any primary task set that is deleted. */
    @Test
    void aTaskSetMadePrimaryAndDeletedWhileItsTasksStartLeavesThemToTheService() throws InterruptedException {
        createService("CODE_DEPLOY");
        String green = createTaskSet().getId();

        overlap(() -> service.startTaskSetTasks(CLUSTER, SERVICE, green, REGION), 1, () -> {
            service.updateServicePrimaryTaskSet(CLUSTER, SERVICE, green, REGION);
            service.deleteTaskSet(CLUSTER, SERVICE, green, true, REGION);
        });

        assertEquals(List.of("TaskSetNotFoundException"), refusalCodes());
        assertEquals(2, tasksOf(green, "RUNNING"));
        assertEquals(0, tasksOf(green, "STOPPED"));
    }

    /** Its service is deleted before the creation looks at the service's state (1), or after that (3). */
    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void aTaskSetCreatedWhileItsServiceIsDeletedIsNotLeftBehind(int look) throws InterruptedException {
        createService("EXTERNAL");

        overlap(this::createTaskSet, look, () -> service.deleteService(CLUSTER, SERVICE, true, REGION));

        assertEquals(List.of(), taskSets());
    }

    @Test
    void aDeletedServiceTakesNoTaskSet() {
        createService("EXTERNAL");
        service.deleteService(CLUSTER, SERVICE, true, REGION);

        AwsException refused = assertThrows(AwsException.class, this::createTaskSet);

        assertEquals("ServiceNotActiveException", refused.getErrorCode());
        assertEquals(List.of(), taskSets());
    }

    /** Holds {@code change} at its given look at the clock until {@code delete} is done or waits for it. */
    private void overlap(Runnable change, int look, Runnable delete) throws InterruptedException {
        Thread changing = new Thread(() -> recordRefusal(change), "change");
        Thread deleting = new Thread(() -> recordRefusal(delete), "delete");
        clock.parkAt(changing, look);
        changing.start();
        assertTrue(clock.awaitParked(), "the change reached look " + look + " at the clock");
        deleting.start();
        ThreadStates.awaitBlockedOrDone(deleting);
        clock.release();
        changing.join();
        deleting.join();
    }

    private void recordRefusal(Runnable call) {
        try {
            call.run();
        } catch (RuntimeException e) {
            refusals.add(e);
        }
    }

    private List<String> refusalCodes() {
        return refusals.stream().map(refusal -> ((AwsException) refusal).getErrorCode()).toList();
    }

    private long tasksOf(String taskSetId, String desiredStatus) {
        return EcsServiceFixtures.tasksOfEveryCluster(service, desiredStatus, REGION).stream()
                .filter(task -> taskSetId.equals(task.getDeploymentId())).count();
    }

    private void createService(String controller) {
        service.createService(CLUSTER, SERVICE, FAMILY, 2, LaunchType.FARGATE, List.of(), null, null, null,
                controller, null, REGION);
    }

    private TaskSet createTaskSet() {
        CreateTaskSetRequest request = new CreateTaskSetRequest();
        request.setCluster(CLUSTER);
        request.setService(SERVICE);
        request.setTaskDefinition(FAMILY);
        return service.createTaskSet(request, REGION);
    }

    private List<String> taskSets() {
        return service.describeTaskSets(CLUSTER, SERVICE, null, REGION).stream().map(TaskSet::getId).toList();
    }

    /** The system clock, which holds one thread at one of its looks at it. */
    private static final class ParkingClock extends Clock {

        private final CountDownLatch parked = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);
        private volatile Thread thread;
        private int looksLeft;

        void parkAt(Thread thread, int look) {
            this.looksLeft = look;
            this.thread = thread;
        }

        boolean awaitParked() throws InterruptedException {
            return parked.await(10, TimeUnit.SECONDS);
        }

        void release() {
            released.countDown();
        }

        @Override
        public Instant instant() {
            if (Thread.currentThread() == thread && --looksLeft == 0) {
                parked.countDown();
                try {
                    released.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return Instant.now();
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
