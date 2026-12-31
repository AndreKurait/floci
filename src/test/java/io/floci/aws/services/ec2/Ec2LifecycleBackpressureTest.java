package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Ec2LifecycleBackpressureTest {

    @ParameterizedTest
    @CsvSource({"1, 8", "4, 8", "12, 12", "96, 16"})
    void asManyLaunchesRunAtOnceAsThereAreCpusFromEightToSixteen(int cpus, int atOnce) throws InterruptedException {
        CountDownLatch running = new CountDownLatch(atOnce);
        CountDownLatch release = new CountDownLatch(1);
        try (ThreadPoolExecutor launches = Ec2ContainerManager.createLaunchExecutor(cpus)) {
            try {
                for (int launch = 0; launch <= atOnce; launch++) {
                    launches.execute(() -> {
                        running.countDown();
                        try {
                            release.await();
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                    });
                }
                assertTrue(running.await(10, TimeUnit.SECONDS));
                assertEquals(1, launches.getQueue().size(), "one more waits");
                assertTrue(launches.allowsCoreThreadTimeOut(), "a thread without a launch ends");
                assertEquals(60, launches.getKeepAliveTime(TimeUnit.SECONDS));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void pendingNativeRebootCompletesWhileEveryLaunchWorkerAndQueueSlotIsOccupied() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        EmulatorConfig config = StateDirectories.config();
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("recovery"));
        Instance instance = instance("native");
        instance.setState(InstanceState.pending());
        instance.setOwnerId("123456789012");
        instance.setRegion("us-east-1");
        instance.setContainerBridgeIp("172.18.0.8");
        String container = instance.getDockerContainerId();
        InspectContainerResponse guest = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        AtomicBoolean running = new AtomicBoolean();
        when(guest.getId()).thenReturn(container);
        when(guest.getState().getRunning()).thenAnswer(ignored -> running.get());
        when(guest.getState().getStatus()).thenReturn("exited");
        when(guest.getState().getExitCodeLong()).thenReturn(129L);
        when(guest.getConfig().getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.OWNER_LABEL, "recovery/4566",
                ContainerStorageHelper.SERVICE_LABEL, "ec2",
                ContainerStorageHelper.RESOURCE_ID_LABEL, instance.getInstanceId(),
                ContainerStorageHelper.ACCOUNT_LABEL, instance.getOwnerId(),
                ContainerStorageHelper.REGION_LABEL, instance.getRegion(),
                Ec2SystemdV1Runtime.RUNTIME_LABEL, ResolvedAmiImage.SYSTEMD_V1_RUNTIME));
        when(guest.getHostConfig().getNetworkMode()).thenReturn("bridge");
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(instance.getContainerBridgeIp());
        when(guest.getNetworkSettings().getNetworks()).thenReturn(Map.of("bridge", network));
        when(docker.inspectContainerCmd(container).exec()).thenReturn(guest);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.isContainerRunning(container)).thenAnswer(ignored -> running.get());
        when(lifecycle.probeContainer(container)).thenAnswer(ignored ->
                running.get() ? ContainerLiveness.RUNNING : ContainerLiveness.NOT_RUNNING);
        ContainerExecStubs.completeEveryExec(docker, container, 0, "", "");
        CountDownLatch recovered = new CountDownLatch(1);
        StartContainerCmd start = docker.startContainerCmd(container);
        doAnswer(ignored -> {
            running.set(true);
            recovered.countDown();
            return null;
        }).when(start).exec();
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class), lifecycle, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(DockerHostResolver.class), docker, mock(PortAllocator.class),
                config, mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class), executor, Duration.ofSeconds(1));
        CountDownLatch occupied = new CountDownLatch(1);
        CountDownLatch unblockLaunch = new CountDownLatch(1);
        try (ExecutorService observer = Executors.newVirtualThreadPerTaskExecutor()) {
            executor.submit(() -> {
                occupied.countDown();
                try {
                    unblockLaunch.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            executor.submit(() -> { });
            assertEquals(1, executor.getQueue().size());
            assertTrue(manager.restoreMetadataRegistration(instance));

            assertTrue(observer.submit(() -> manager.isContainerRunning(instance)).get(3, TimeUnit.SECONDS));
            assertTrue(recovered.await(3, TimeUnit.SECONDS), "Recovery must not wait in the occupied launch pool");
            assertTrue(manager.isContainerRunning(instance));
            assertEquals("pending", instance.getState().getName());
        } finally {
            unblockLaunch.countDown();
            manager.stop();
        }
    }

    @Test
    void aNextOperationOfAnInstanceRunsBehindTheLaunchesThatWait() throws Exception {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        DockerClient docker = mock(DockerClient.class);
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(DockerHostResolver.class),
                docker, mock(PortAllocator.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS),
                mock(Ec2MetadataServer.class), mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), mock(VpcNetworkManager.class),
                mock(ContainerReachableEndpoint.class), executor, Duration.ofSeconds(1));
        CountDownLatch entered = new CountDownLatch(2);
        CountDownLatch finishFirst = new CountDownLatch(1);
        CountDownLatch successorsFinished = new CountDownLatch(2);
        CountDownLatch queuedLaunchesFinished = new CountDownLatch(2);
        List<Instance> instances = List.of(instance("one"), instance("two"));
        for (Instance instance : instances) {
            AtomicInteger calls = new AtomicInteger();
            StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
            when(docker.stopContainerCmd(instance.getDockerContainerId())).thenReturn(stop);
            doAnswer(ignored -> {
                if (calls.incrementAndGet() == 1) {
                    entered.countDown();
                    assertTrue(finishFirst.await(10, TimeUnit.SECONDS));
                } else {
                    successorsFinished.countDown();
                }
                return null;
            }).when(stop).exec();
        }

        try {
            instances.forEach(manager::stop);
            assertTrue(entered.await(5, TimeUnit.SECONDS), "Both lifecycle workers must be occupied");
            instances.forEach(manager::stop);
            executor.submit(queuedLaunchesFinished::countDown);
            executor.submit(queuedLaunchesFinished::countDown);
            assertEquals(2, executor.getQueue().size(), "Both launches wait before completion");
            finishFirst.countDown();

            assertTrue(successorsFinished.await(5, TimeUnit.SECONDS),
                    "The next operation of each instance follows its first");
            assertTrue(queuedLaunchesFinished.await(1, TimeUnit.SECONDS));
            for (Instance instance : instances) {
                verify(docker.stopContainerCmd(instance.getDockerContainerId()), times(2)).exec();
            }
        } finally {
            finishFirst.countDown();
            manager.stop();
        }
    }

    @Test
    void aTerminationDoesNotWaitForTheLaunchPool() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Ec2ContainerManager manager = managerWithEveryLaunchThreadHeld(release, mock(VpcNetworkManager.class));
        try {
            Instance ending = instance("ending");
            CountDownLatch gone = new CountDownLatch(1);
            manager.terminate(ending, gone::countDown);

            assertTrue(gone.await(10, TimeUnit.SECONDS), "a termination must not wait for a launch thread");
            assertEquals("terminated", ending.getState().getName());
        } finally {
            release.countDown();
            manager.stop();
        }
        assertTrue(manager.workersStopped());
    }

    @Test
    void aLaunchWhoseInstanceIsTerminatedBeforeItsTurnPreparesNothing() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        VpcNetworkManager networks = mock(VpcNetworkManager.class);
        when(networks.prepare(any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        Ec2ContainerManager manager = managerWithEveryLaunchThreadHeld(release, networks);
        try {
            Instance ending = new Instance();
            ending.setInstanceId("i-waiting");
            ending.setOwnerId("123456789012");
            ending.setRegion("us-east-1");
            ending.setPrivateIpAddress("10.0.0.10");
            CountDownLatch gone = new CountDownLatch(1);
            manager.launch(ending, "ubuntu:24.04", null, "us-east-1");
            manager.terminate(ending, gone::countDown);
            assertTrue(gone.await(10, TimeUnit.SECONDS), "a termination must not wait for a launch thread");
            release.countDown();
            manager.pauseAndDrainLaunches(Duration.ofSeconds(10));

            verify(networks, never()).prepare(any(), any(), any(), any(), any());
            assertEquals("terminated", ending.getState().getName());
        } finally {
            release.countDown();
            manager.stop();
        }
    }

    @Test
    void aStartWhoseInstanceIsTerminatedBeforeItsTurnDoesNothing() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        Ec2ContainerManager manager = managerWithEveryLaunchThreadHeld(release, mock(VpcNetworkManager.class));
        try {
            Instance ending = instance("stopped");
            ending.setOwnerId("123456789012");
            ending.setRegion("us-east-1");
            AtomicBoolean started = new AtomicBoolean();
            CountDownLatch gone = new CountDownLatch(1);
            manager.start(ending, () -> started.set(true), null, null);
            manager.terminate(ending, gone::countDown);
            assertTrue(gone.await(10, TimeUnit.SECONDS), "a termination must not wait for a launch thread");
            release.countDown();
            manager.pauseAndDrainLaunches(Duration.ofSeconds(10));

            assertFalse(started.get(), "the start of a terminated instance must do nothing");
            assertEquals("terminated", ending.getState().getName());
        } finally {
            release.countDown();
            manager.stop();
        }
    }

    /** At most sixteen launches run at once, so of these stops all threads are held and some wait. */
    private static Ec2ContainerManager managerWithEveryLaunchThreadHeld(CountDownLatch release,
                                                                       VpcNetworkManager networks) {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(docker.stopContainerCmd(anyString())).thenReturn(stop);
        doAnswer(ignored -> {
            release.await(30, TimeUnit.SECONDS);
            return null;
        }).when(stop).exec();
        Ec2ContainerManager manager = new Ec2ContainerManager(
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), mock(DockerHostResolver.class), docker, mock(PortAllocator.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), mock(Ec2MetadataServer.class),
                mock(Ec2PortForwardManager.class), mock(RegionResolver.class),
                mock(ContainerNetworkReachability.class), networks, mock(ContainerReachableEndpoint.class));
        for (int held = 0; held < 20; held++) {
            manager.stop(instance("held-" + held));
        }
        return manager;
    }

    private static Instance instance(String suffix) {
        Instance instance = new Instance();
        instance.setInstanceId("i-" + suffix);
        instance.setDockerContainerId("container-" + suffix);
        instance.setState(InstanceState.running());
        return instance;
    }
}
