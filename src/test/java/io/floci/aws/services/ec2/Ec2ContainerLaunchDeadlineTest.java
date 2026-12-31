package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A container-backed launch or start is given five minutes to reach running, counted on the injected deadline source.
 * Only a launch is ended when they are up.
 */
class Ec2ContainerLaunchDeadlineTest {

    private static final String ACCOUNT = "000000000000";
    private static final Duration LAUNCH_TIMEOUT = Duration.ofMinutes(5);

    private final TestTime time = TestTime.create();
    private final TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);
    private final Ec2ContainerManager containerManager = mock(Ec2ContainerManager.class);
    private final Ec2Service service = new Ec2Service(containerBackedConfig(), containerManager,
            mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class),
            new Ec2InstanceTypeCatalog(), new InMemoryStorageFactory(ACCOUNT), time.clock(), waits);

    @Test
    void aPendingLaunchIsCancelledWhenItsFiveMinutesAreUpAndNotBefore() throws Exception {
        Instance instance = pendingInstance("i-pending");
        when(containerManager.cancelLaunch(instance)).thenReturn(true);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> launch = executor.submit(() -> service.awaitContainerLaunch(instance));
            waits.awaitWaiting(1);

            time.advance(LAUNCH_TIMEOUT.minusNanos(1));
            assertFalse(launch.isDone(), "one nanosecond before the timeout the launch is still awaited");
            verify(containerManager, never()).cancelLaunch(instance);

            time.advance(Duration.ofNanos(1));
            ExecutionException failure = assertThrows(ExecutionException.class, launch::get);
            assertThat(failure.getCause(), instanceOf(AwsException.class));
            assertEquals("InternalError", ((AwsException) failure.getCause()).getErrorCode());
            assertThat(failure.getCause().getMessage(),
                    containsString("did not reach running state before the launch timeout"));
            verify(containerManager).cancelLaunch(instance);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theFiveMinutesCountFromTheTurnOfALaunchOrStart(boolean start) throws Exception {
        Instance instance = pendingInstance("i-queued");
        when(containerManager.cancelLaunch(instance)).thenReturn(true);
        when(containerManager.awaitsTurn(instance)).thenReturn(true);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> waiter = executor.submit(() -> {
                if (start) {
                    service.awaitContainerStart(instance);
                } else {
                    service.awaitContainerLaunch(instance);
                }
            });
            waits.awaitWaiting(1);
            time.advance(LAUNCH_TIMEOUT.multipliedBy(2));
            waits.awaitWaiting(1);
            assertFalse(waiter.isDone(), "it is still to begin");
            verify(containerManager, never()).cancelLaunch(instance);

            CountDownLatch asked = new CountDownLatch(1);
            doAnswer(call -> {
                asked.countDown();
                return false;
            }).when(containerManager).awaitsTurn(instance);
            synchronized (instance) {
                instance.notifyAll();
            }
            assertTrue(asked.await(10, TimeUnit.SECONDS), "the waiter is woken at the turn");
            synchronized (instance) {
                // The waiter gives this monitor up only inside its next wait, whose end is on the timeline then.
                waits.awaitWaiting(1);
            }
            time.advance(LAUNCH_TIMEOUT.minusNanos(1));
            assertFalse(waiter.isDone(), "the time spent behind others is not its own");
            verify(containerManager, never()).cancelLaunch(instance);

            time.advance(Duration.ofNanos(1));
            assertThrows(ExecutionException.class, waiter::get);
            verify(containerManager, times(start ? 0 : 1)).cancelLaunch(instance);
        }
    }

    @Test
    void everyWaiterIsReleasedByTheInstanceReachingRunningWithNoTimePassing() throws Exception {
        Instance instance = pendingInstance("i-signalled");
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(() -> service.awaitContainerLaunch(instance));
            Future<?> second = executor.submit(() -> service.awaitContainerLaunch(instance));
            waits.awaitWaiting(2);

            instance.setState(InstanceState.running());

            first.get();
            second.get();
            verify(containerManager, never()).cancelLaunch(instance);
        }
    }

    @Test
    void aWaiterIsToldAtOnceThatTheContainerTerminatedDuringLaunch() throws Exception {
        Instance instance = pendingInstance("i-terminated");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> launch = executor.submit(() -> service.awaitContainerLaunch(instance));
            waits.awaitWaiting(1);

            instance.setState(InstanceState.terminated());

            ExecutionException failure = assertThrows(ExecutionException.class, launch::get);
            assertThat(failure.getCause().getMessage(), containsString("container terminated during launch"));
            verify(containerManager, never()).cancelLaunch(instance);
        }
    }

    /** The container manager ends a failed launch with {@code markTerminated}, once its cleanup is done. */
    @Test
    void aWaiterIsToldAtOnceThatAFailedLaunchWasCleanedUp() throws Exception {
        Instance instance = pendingInstance("i-failed");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> launch = executor.submit(() -> service.awaitContainerLaunch(instance));
            waits.awaitWaiting(1);
            try {
                instance.markTerminated(1L);

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> launch.get(10, TimeUnit.SECONDS), "the waiter is woken with no time passing");
                assertThat(failure.getCause().getMessage(), containsString("container terminated during launch"));
                verify(containerManager, never()).cancelLaunch(instance);
            } finally {
                executor.shutdownNow();
            }
        }
    }

    @Test
    void aStartStillGoingOnAfterFiveMinutesIsReportedAndLeftAsItIs() throws Exception {
        Instance instance = pendingInstance("i-late");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> start = executor.submit(() -> service.awaitContainerStart(instance));
            waits.awaitWaiting(1);

            time.advance(LAUNCH_TIMEOUT.minusNanos(1));
            assertFalse(start.isDone(), "one nanosecond before the timeout the start is still awaited");

            time.advance(Duration.ofNanos(1));
            ExecutionException failure = assertThrows(ExecutionException.class, start::get);
            assertThat(failure.getCause(), instanceOf(AwsException.class));
            assertEquals("EC2 instance i-late failed to start because it did not reach running state before the start "
                    + "timeout", failure.getCause().getMessage());
            assertEquals("pending", instance.getState().getName());
            verify(containerManager, never()).cancelLaunch(any());

            instance.setState(InstanceState.running());
            service.awaitContainerStart(instance);
        }
    }

    @Test
    void aWaiterIsToldAtOnceThatTheStartedInstanceIsStoppedAgain() throws Exception {
        Instance instance = pendingInstance("i-stopped");
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> start = executor.submit(() -> service.awaitContainerStart(instance));
            waits.awaitWaiting(1);
            try {
                instance.setState(InstanceState.stopped());

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> start.get(10, TimeUnit.SECONDS), "the waiter is woken with no time passing");
                assertEquals("EC2 instance i-stopped failed to start because it is stopped again",
                        failure.getCause().getMessage());
                verify(containerManager, never()).cancelLaunch(any());
            } finally {
                executor.shutdownNow();
            }
        }
    }

    private static Instance pendingInstance(String instanceId) {
        Instance instance = new Instance();
        instance.setInstanceId(instanceId);
        instance.setState(InstanceState.pending());
        return instance;
    }

    private static EmulatorConfig containerBackedConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.ec2()).thenReturn(ec2);
        when(ec2.enabled()).thenReturn(true);
        when(ec2.mock()).thenReturn(false);
        return config;
    }
}
