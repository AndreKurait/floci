package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class Ec2TerminationCompletionTest {
    private static final String REGION = "us-east-1";

    @Test
    void mockCompletionReportsSuccessfulTransitionOnce() {
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        Instance instance = launch(service);
        List<Instance> completed = new ArrayList<>();

        service.terminateInstancesWithCompletion(REGION, List.of(instance.getInstanceId()), completed::add);
        service.terminateInstancesWithCompletion(REGION, List.of(instance.getInstanceId()), completed::add);

        assertEquals(List.of(instance), completed);
        assertEquals("terminated", completed.getFirst().getState().getName());
    }

    @Test
    void rejectedBatchDoesNotPublishACompletion() {
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        Instance instance = launch(service);
        List<Instance> completed = new ArrayList<>();

        AwsException failure = assertThrows(AwsException.class, () ->
                service.terminateInstancesWithCompletion(REGION,
                        List.of(instance.getInstanceId(), "i-00000000000000000"), completed::add));

        assertEquals("InvalidInstanceID.NotFound", failure.getErrorCode());
        assertTrue(completed.isEmpty());
    }

    @Test
    void modelTerminationAloneDoesNotProveNativeTeardown() {
        NativeFixture fixture = new NativeFixture();
        Instance instance = launch(fixture.service);
        fixture.nativeMode();
        List<Instance> completed = new ArrayList<>();
        AtomicReference<Runnable> afterTeardown = new AtomicReference<>();
        doAnswer(call -> {
            instance.setState(InstanceState.shuttingDown());
            afterTeardown.set(call.getArgument(1));
            return null;
        }).when(fixture.containers).terminate(eq(instance), any(Runnable.class));

        fixture.service.terminateInstancesWithCompletion(REGION, List.of(instance.getInstanceId()), completed::add);
        assertTrue(completed.isEmpty());
        instance.setState(InstanceState.terminated());
        assertTrue(completed.isEmpty(), "A model state is not the native proven-gone callback");
        afterTeardown.get().run();

        assertEquals(List.of(instance), completed);
    }

    /** Catches: an instance that ended without its notification, as its own part of the request then failed. */
    @Test
    void anInstanceThatEndedIsToldOfOnceAlthoughItsOwnRequestFailed() {
        NativeFixture fixture = new NativeFixture();
        Instance instance = launch(fixture.service);
        fixture.nativeMode();
        List<Instance> completed = new ArrayList<>();
        doAnswer(call -> {
            instance.setState(InstanceState.terminated());
            Runnable callback = call.getArgument(1);
            callback.run();
            throw new IllegalStateException("termination request did not finish");
        }).when(fixture.containers).terminate(eq(instance), any(Runnable.class));

        assertThrows(IllegalStateException.class, () -> fixture.service.terminateInstancesWithCompletion(
                REGION, List.of(instance.getInstanceId()), completed::add));
        assertEquals(List.of(instance), completed);
        doNothing().when(fixture.containers).terminate(eq(instance), any(Runnable.class));
        fixture.service.terminateInstancesWithCompletion(REGION, List.of(instance.getInstanceId()), completed::add);
        assertEquals(List.of(instance), completed);
    }

    /** Catches: a notification for an instance that runs on, or a second one from the request that failed for it. */
    @Test
    void failedNativeTeardownDoesNotPublish() {
        NativeFixture fixture = new NativeFixture();
        Instance instance = launch(fixture.service);
        fixture.nativeMode();
        List<Instance> completed = new ArrayList<>();
        doThrow(new IllegalStateException("native termination rejected")).when(fixture.containers)
                .terminate(eq(instance), any(Runnable.class));

        RecordingObserver observer = new RecordingObserver(completed);
        assertThrows(IllegalStateException.class, () -> fixture.service.terminateInstancesWithCompletion(
                REGION, List.of(instance.getInstanceId()), observer));
        assertEquals("pending", instance.getState().getName(), "It goes on");
        assertTrue(observer.states.isEmpty());
        assertTrue(completed.isEmpty());

        doAnswer(call -> {
            instance.setState(InstanceState.terminated());
            Runnable callback = call.getArgument(1);
            callback.run();
            return null;
        }).when(fixture.containers).terminate(eq(instance), any(Runnable.class));
        fixture.service.terminateInstancesWithCompletion(REGION, List.of(instance.getInstanceId()), observer);
        assertEquals(List.of(instance), completed);
    }

    /** Catches: an instance that ends without its notification, as EC2 then refused to end the next one. */
    @Test
    void anInstanceIsToldOfAlthoughTheCallFailsForTheNext() {
        NativeFixture fixture = new NativeFixture();
        Instance first = launch(fixture.service);
        Instance second = launch(fixture.service);
        fixture.nativeMode();
        List<Instance> completed = new ArrayList<>();
        RecordingObserver observer = new RecordingObserver(completed);
        AtomicReference<Runnable> afterTeardown = new AtomicReference<>();
        doAnswer(call -> {
            first.setState(InstanceState.shuttingDown());
            // A teardown under way keeps the callback it began with.
            afterTeardown.compareAndSet(null, call.getArgument(1));
            return null;
        }).when(fixture.containers).terminate(eq(first), any(Runnable.class));
        doThrow(new IllegalStateException("native termination rejected")).when(fixture.containers)
                .terminate(eq(second), any(Runnable.class));

        assertThrows(IllegalStateException.class, () -> fixture.service.terminateInstancesWithCompletion(REGION,
                List.of(first.getInstanceId(), second.getInstanceId()), observer));
        assertEquals(List.of(first.getInstanceId() + " shutting-down"), observer.states);
        assertTrue(completed.isEmpty(), "Its guest is still there");

        fixture.service.terminateInstancesWithCompletion(REGION, List.of(first.getInstanceId()), observer);
        first.setState(InstanceState.terminated());
        afterTeardown.get().run();
        afterTeardown.get().run();
        fixture.service.terminateInstancesWithCompletion(REGION, List.of(first.getInstanceId()), observer);

        assertEquals(List.of(first), completed, "Once, whatever ends it again");
        assertEquals(List.of(first.getInstanceId() + " shutting-down"), observer.states);
    }

    @Test
    void anInstanceNamedTwiceIsToldOfOnce() {
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        String id = launch(service).getInstanceId();
        List<Instance> completed = new ArrayList<>();

        service.terminateInstancesWithCompletion(REGION, List.of(id, id), completed::add);

        assertEquals(1, completed.size());
    }

    /** Records each instance with the state it had when it was named as ending. */
    private static final class RecordingObserver implements TerminationObserver {
        private final List<String> states = new ArrayList<>();
        private final List<Instance> completed;

        private RecordingObserver(List<Instance> completed) {
            this.completed = completed;
        }

        @Override
        public void ending(Instance instance) {
            states.add(instance.getInstanceId() + " " + instance.getState().getName());
        }

        @Override
        public void accept(Instance instance) {
            completed.add(instance);
        }
    }

    @Test
    void observerFailureDoesNotReverseSuccessfulTermination() {
        Ec2Service service = Ec2ServiceFixtures.mockModeService();
        Instance instance = launch(service);

        assertDoesNotThrow(() -> service.terminateInstancesWithCompletion(REGION,
                List.of(instance.getInstanceId()), ignored -> {
                    throw new IllegalStateException("event bus unavailable");
                }));

        assertEquals("terminated", instance.getState().getName());
    }

    @Test
    void theWaitForFreedInterfacesEndsWithTheGuestOrWithTheInterfaces() throws Exception {
        NativeFixture fixture = new NativeFixture();
        Instance instance = launch(fixture.service);
        fixture.nativeMode();
        AtomicReference<Runnable> afterTeardown = new AtomicReference<>();
        doAnswer(call -> {
            instance.setState(InstanceState.shuttingDown());
            afterTeardown.set(call.getArgument(1));
            return null;
        }).when(fixture.containers).terminate(eq(instance), any(Runnable.class));
        List<String> ids = List.of("i-00000000000000000", instance.getInstanceId());
        fixture.service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        fixture.service.awaitFreedInterfaces(REGION, ids, Duration.ofMillis(30));
        assertEquals("shutting-down", instance.getState().getName(), "It returns at its limit");

        CompletableFuture<Void> waiting = awaitFreedInterfaces(fixture, ids);
        assertThrows(TimeoutException.class, () -> waiting.get(100, TimeUnit.MILLISECONDS), "The guest still runs");
        instance.setInterfacesFreed(true);
        waiting.get(10, TimeUnit.SECONDS);
        assertEquals("shutting-down", instance.getState().getName());

        // One that outlives the instance is in use until its address is free too.
        instance.getNetworkInterfaces().getFirst().setDeleteOnTermination(false);
        CompletableFuture<Void> waitingLonger = awaitFreedInterfaces(fixture, ids);
        assertThrows(TimeoutException.class, () -> waitingLonger.get(100, TimeUnit.MILLISECONDS));
        instance.setState(InstanceState.terminated());
        afterTeardown.get().run();
        waitingLonger.get(10, TimeUnit.SECONDS);
        assertTrue(instance.getNetworkInterfaces().isEmpty());
    }

    /** As the wait above and DescribeInstances do while the teardown takes them from the instance. */
    @Test
    void anInstancesInterfacesCanBeReadWhileTheyGo() {
        Instance instance = new Instance();
        instance.setNetworkInterfaces(List.of(new InstanceNetworkInterface(), new InstanceNetworkInterface()));
        List<InstanceNetworkInterface> read = new ArrayList<>();
        for (InstanceNetworkInterface eni : instance.getNetworkInterfaces()) {
            instance.getNetworkInterfaces().remove(eni);
            read.add(eni);
        }

        assertEquals(2, read.size());
        assertTrue(instance.getNetworkInterfaces().isEmpty());
    }

    private static CompletableFuture<Void> awaitFreedInterfaces(NativeFixture fixture, List<String> ids) {
        return CompletableFuture.runAsync(
                () -> fixture.service.awaitFreedInterfaces(REGION, ids, Duration.ofSeconds(30)));
    }

    private static Instance launch(Ec2Service service) {
        return service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null,
                null, List.of(), null, null).getInstances().getFirst();
    }

    private static final class NativeFixture {
        private final EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        private final Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        private final Ec2Service service;

        private NativeFixture() {
            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            when(config.defaultAccountId()).thenReturn(Ec2ServiceFixtures.ACCOUNT);
            when(config.services()).thenReturn(services);
            when(services.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
            when(services.ec2()).thenReturn(ec2);
            when(ec2.mock()).thenReturn(true);
            service = new Ec2Service(config, containers, mock(Ec2PortForwardManager.class),
                    mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                    new InMemoryStorageFactory(Ec2ServiceFixtures.ACCOUNT));
        }

        private void nativeMode() {
            when(ec2.mock()).thenReturn(false);
        }
    }
}
