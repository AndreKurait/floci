package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.DockerException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceNetworkInterface;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsCredentialsProxy;
import io.floci.aws.services.ecs.container.EcsTaskLinkLocalAddresses;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real ECS and EC2 callers with real firewall cleanup control; Docker and peripherals are mocks. The ECS
 * cases release through the firewall's owner continuation. EC2 termination keeps its own captured cleanup
 * and retry (the firewall only retires the registration and removes its helper strictly), so its cases
 * assert that cleanup: workload removal first, then the strict helper removal, then each captured release
 * once, and the post-teardown callback only after the workload and helper are both established gone.
 */
@Timeout(15)
class CallerFirewallCleanupRetryTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";

    @Test
    void ecsSuccessfulHelperReleaseDeletesTheExactOwnedEniOnce() {
        try (Harness h = new Harness(false)) {
            h.ecs.releaseTaskNetwork(h.task, REGION);
            h.ecs.releaseTaskNetwork(h.task, REGION);

            assertTrue(h.workloadGone);
            assertEquals(1, h.helperAttempts.get());
            h.assertEcsCleanup();
            assertTrue(h.events.indexOf("helper-removed") < h.events.indexOf("eni-hold-released"));
            assertTrue(h.events.indexOf("eni-hold-released") < h.events.indexOf("eni-deleted"));
        }
    }

    @Test
    void ecsReleaseAfterHelperRetryCompletesTheInterruptedEniCleanup() {
        try (Harness h = new Harness(true)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class,
                    () -> h.ecs.releaseTaskNetwork(h.task, REGION));
            assertSame(h.helperFailure, failure);
            assertEquals("ATTACHED", h.task.getAttachmentStatus());
            verify(h.ec2Service, never()).releaseNetworkInterfaceFromService(REGION, h.eni);
            verify(h.ec2Service, never()).deleteNetworkInterface(REGION, h.eni);

            h.firewall.retireDnsOrigins();
            assertEquals(2, h.helperAttempts.get());
            assertTrue(h.helperGone);
            h.ecs.releaseTaskNetwork(h.task, REGION);
            h.ecs.releaseTaskNetwork(h.task, REGION);

            // A DELETED attachment alone is not evidence that the ENI was released.
            h.assertEcsCleanup();
        }
    }

    @Test
    void ec2SuccessfulHelperRemovalCompletesTheOwningInstanceCleanup() throws Exception {
        try (Ec2Harness h = new Ec2Harness(false, false)) {
            h.terminate();
            h.drain();

            assertEquals(1, h.callbacks.get());
            assertTrue(h.workloadGone);
            assertEquals(1, h.helperAttempts.get());
            assertTrue(h.events.indexOf("workload-removed") < h.events.indexOf("helper-removed"),
                    "the namespace helper outlives its workload: " + h.events);
            h.assertEc2Cleanup();
            assertFalse(h.firewall.vpcForClient(h.bridgeIp).isPresent(), "the registration is retired");
            h.firewall.retireDnsOrigins();
            assertEquals(1, h.helperAttempts.get(), "observer must not repeat a completed removal");
        }
    }

    @Test
    void ec2HelperRetryAlsoCompletesTheInterruptedOwningInstanceCleanup() throws Exception {
        try (Ec2Harness h = new Ec2Harness(true, false)) {
            h.terminate();
            h.drain();

            assertTrue(h.workloadGone);
            assertEquals(1, h.helperAttempts.get());
            assertFalse(h.helperGone);
            // The helper is not established gone: the instance keeps its leases and the callback waits.
            assertEquals("shutting-down", h.instance.getState().getName());
            assertEquals(0, h.instance.getTerminatedAt());
            assertEquals(0, h.callbacks.get());
            verify(h.ports, never()).release(h.sshPort);
            verify(h.vpcNetworks, never()).releasePrivateIp(any(), any(), any(), any());

            // The observer retries the strict removal; the owner's own retry then finishes the rest once.
            h.firewall.retireDnsOrigins();
            assertTrue(h.helperGone);
            h.awaitUntil(() -> h.callbacks.get() == 1 && "terminated".equals(h.instance.getState().getName()));
            h.assertEc2Cleanup();
            assertEquals(2, h.helperAttempts.get());
            assertEquals(1, h.workloadAttempts.get());
            assertEquals(1, h.callbacks.get());
        }
    }

    @Test
    void ec2HelperRetryDoesNotQualifyAnUncertainWorkloadForItsImageCallback() throws Exception {
        try (Ec2Harness h = new Ec2Harness(true, true)) {
            h.terminate();
            h.drain();

            assertFalse(h.workloadGone);
            assertEquals(1, h.workloadAttempts.get());
            h.firewall.retireDnsOrigins();
            // The owner's own retry fails again; neither it nor the observer removes the namespace holder.
            h.awaitUntil(() -> h.workloadAttempts.get() >= 2);
            h.firewall.retireDnsOrigins();

            assertFalse(h.workloadGone);
            assertEquals(0, h.helperAttempts.get(), "a helper is never removed before its workload");
            assertEquals(0, h.callbacks.get());
            verify(h.ports, never()).release(h.sshPort);
            verify(h.metadata, never()).unregisterInstance(h.instance);
            verify(h.vpcNetworks, never()).releasePrivateIp(any(), any(), any(), any());
        }
    }

    @Test
    void repeatedRealTerminationAfterCompletionDoesNotReopenStateOrRepeatCallback() throws Exception {
        try (Ec2Harness h = new Ec2Harness(false, false)) {
            h.terminate();
            h.drain();
            h.assertEc2Cleanup();
            long completedAt = h.instance.getTerminatedAt();
            AtomicInteger repeatedCallback = new AtomicInteger();

            // The real manager is called again after it finished, as a repeated TerminateInstances does.
            h.ec2.terminate(h.instance, repeatedCallback::incrementAndGet);
            h.ec2.terminate(h.instance);
            h.drain();
            h.firewall.retireDnsOrigins();

            h.assertEc2Cleanup();
            assertEquals(completedAt, h.instance.getTerminatedAt());
            assertEquals(0, repeatedCallback.get(), "terminal state does not prove a fresh workload removal");
            assertEquals(1, h.callbacks.get());
            assertEquals(1, h.workloadAttempts.get());
            assertEquals(1, h.helperAttempts.get());
        }
    }

    @Test
    void rejectedRealExecutorSubmissionRunsNothingAndShutdownCompletesTheRetainedCleanup() throws Exception {
        try (Ec2Harness h = new Ec2Harness(false, false)) {
            h.executor.shutdown();
            assertTrue(h.executor.awaitTermination(5, TimeUnit.SECONDS));

            assertThrows(RejectedExecutionException.class, h::terminate);
            // EC2 holds no firewall reservation, so a reset is admitted; nothing was released yet.
            h.firewall.checkReset();
            h.firewall.retireDnsOrigins();
            assertEquals("shutting-down", h.instance.getState().getName());
            assertEquals(0, h.callbacks.get());
            assertEquals(0, h.workloadAttempts.get());
            assertEquals(0, h.helperAttempts.get());
            verify(h.ports, never()).release(h.sshPort);

            h.ec2.terminateForShutdown(h.instance);
            h.assertEc2Cleanup();
            assertEquals(1, h.workloadAttempts.get());
            assertEquals(1, h.helperAttempts.get());
            assertEquals(1, h.callbacks.get(), "the retained original callback runs once");
        }
    }

    @Test
    void repeatedTerminateInstancesUsesTheCompletedRealManagerWithoutReopeningItsStoredInstance() throws Exception {
        try (Ec2Harness h = new Ec2Harness(false, false)) {
            EmulatorConfig config = mock(EmulatorConfig.class);
            EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
            EmulatorConfig.Ec2ServiceConfig ec2Config = mock(EmulatorConfig.Ec2ServiceConfig.class);
            when(config.defaultAccountId()).thenReturn(ACCOUNT);
            when(config.services()).thenReturn(services);
            when(services.ec2()).thenReturn(ec2Config);
            when(ec2Config.mock()).thenReturn(false);
            AccountAwareStorageBackend<Instance> instances = AccountAwareStorageBackend.inMemory(ACCOUNT);
            String key = REGION + "::" + h.instance.getInstanceId();
            instances.put(key, h.instance);
            Ec2Service service = new Ec2Service(config, h.ec2, h.forwarding, mock(AmiImageResolver.class),
                    mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(),
                    new InMemoryStorageFactory(ACCOUNT).withStore("ec2-instances.json", instances));

            service.terminateInstances(REGION, List.of(h.instance.getInstanceId()));
            h.drain();
            assertEquals("terminated", h.instance.getState().getName());
            long completedAt = h.instance.getTerminatedAt();
            service.terminateInstances(REGION, List.of(h.instance.getInstanceId()));
            service.terminateInstances(REGION, List.of(h.instance.getInstanceId()));
            h.drain();
            h.firewall.retireDnsOrigins();

            assertSame(h.instance, instances.get(key).orElseThrow());
            assertEquals("terminated", h.instance.getState().getName());
            assertEquals(completedAt, h.instance.getTerminatedAt());
            assertEquals(1, h.workloadAttempts.get());
            assertEquals(1, h.helperAttempts.get());
            h.assertEc2Cleanup();
        }
    }

    private static final class Harness implements AutoCloseable {
        private final String id = UUID.randomUUID().toString();
        private final String eni = "eni-" + id;
        private final String helper = "helper-" + id;
        private final String workload = "workload-" + id;
        private final boolean failFirstHelper;
        private final IllegalStateException helperFailure = new IllegalStateException("controlled helper removal");
        private final AtomicInteger helperAttempts = new AtomicInteger();
        private final List<String> events = new CopyOnWriteArrayList<>();
        private final DockerClient docker = mock(DockerClient.class);
        private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        private final Ec2Service ec2Service = mock(Ec2Service.class);
        private final SecurityGroupFirewallManager firewall;
        private final EcsContainerManager ecs;
        private final EcsTask task;
        private volatile boolean workloadGone;
        private volatile boolean helperGone;

        private Harness(boolean failFirstHelper) {
            this.failFirstHelper = failFirstHelper;
            when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
            ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
            when(docker.listContainersCmd()).thenReturn(listing);
            when(listing.exec()).thenReturn(List.of());
            RemoveContainerCmd removal = mock(RemoveContainerCmd.class, RETURNS_SELF);
            when(docker.removeContainerCmd(workload)).thenReturn(removal);
            doAnswer(ignored -> {
                workloadGone = true;
                events.add("workload-removed");
                return null;
            }).when(removal).exec();
            firewall = SecurityGroupDnsFixture.manager(docker, config, lifecycle, null);
            doAnswer(ignored -> {
                int attempt = helperAttempts.incrementAndGet();
                events.add("helper-attempt-" + attempt + ":" + helper);
                if (this.failFirstHelper && attempt == 1) {
                    events.add("helper-removal-failed");
                    throw helperFailure;
                }
                helperGone = true;
                events.add("helper-removed");
                return null;
            }).when(lifecycle).removeIfExistsStrict(helper);
            firewall.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, "vpc-" + id, eni,
                    "10.0.1.10", "172.18.0.2", Set.of(), List.of()), helper, Map.of());
            assertTrue(firewall.vpcForClient("172.18.0.2").isPresent(), "real registration must be admitted");

            task = new EcsTask();
            task.setTaskArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task/cluster/" + id);
            task.setLastStatus("STOPPED");
            task.setDesiredStatus("STOPPED");
            task.setNetworkInterfaceId(eni);
            task.setAttachmentStatus("ATTACHED");
            task.setPrivateIpAddress("10.0.1.10");
            task.setContainers(List.of());
            doAnswer(ignored -> {
                events.add("eni-hold-released");
                return null;
            }).when(ec2Service).releaseNetworkInterfaceFromService(REGION, eni);
            doAnswer(ignored -> {
                events.add("eni-deleted");
                return null;
            }).when(ec2Service).deleteNetworkInterface(REGION, eni);
            when(ec2Service.captureNetworkInterfaceCleanupForService(task, REGION, eni)).thenReturn(() -> {
                ec2Service.releaseNetworkInterfaceFromService(REGION, eni);
                ec2Service.deleteNetworkInterface(REGION, eni);
            });
            ecs = new EcsContainerManager(mock(ContainerBuilder.class), lifecycle,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                    new RegionResolver(REGION, ACCOUNT), mock(LaunchedContainerAwsEnv.class),
                    mock(SsmService.class), mock(SecretsManagerService.class), mock(S3Service.class),
                    mock(EcrRegistryManager.class), mock(HostVolumePolicy.class), ec2Service, firewall,
                    mock(EcsTaskRoleCredentials.class), mock(EcsCredentialsProxy.class), new EcsTaskLinkLocalAddresses());
            // Explicit mocked-peripheral precondition for direct releaseTaskNetwork, not a stopTask execution.
            docker.removeContainerCmd(workload).withForce(true).exec();
        }

        private void assertEcsCleanup() {
            assertAll("A released attachment has a completed exact ENI cleanup",
                    () -> assertEquals("DELETED", task.getAttachmentStatus()),
                    () -> verify(ec2Service, times(1)).releaseNetworkInterfaceFromService(REGION, eni),
                    () -> verify(ec2Service, times(1)).deleteNetworkInterface(REGION, eni));
        }

        @Override
        public void close() {
            firewall.stopDnsOriginObserver();
        }
    }

    /** A protected EC2 instance whose firewall registration and namespace helper are real firewall state. */
    private static final class Ec2Harness implements AutoCloseable {
        private final String id = UUID.randomUUID().toString();
        private final String eni = "eni-" + id;
        private final String helper = "helper-" + id;
        private final String workload = "workload-" + id;
        private final String vpc = "vpc-" + id;
        private final String subnet = "subnet-" + id;
        private final String bridgeIp = "172.18.0.2";
        private final String imdsIp = "172.19.0.2";
        private final String privateIp = "10.0.1.10";
        private final int sshPort = 22117;
        private final boolean failFirstHelper;
        private final boolean failWorkload;
        private final AtomicInteger helperAttempts = new AtomicInteger();
        private final AtomicInteger workloadAttempts = new AtomicInteger();
        private final AtomicInteger callbacks = new AtomicInteger();
        private final List<String> events = new CopyOnWriteArrayList<>();
        private final DockerClient docker = mock(DockerClient.class);
        private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        private final PortAllocator ports = mock(PortAllocator.class);
        private final Ec2MetadataServer metadata = mock(Ec2MetadataServer.class);
        private final Ec2PortForwardManager forwarding = mock(Ec2PortForwardManager.class);
        private final VpcNetworkManager vpcNetworks = mock(VpcNetworkManager.class);
        private final ExecutorService executor = Executors.newSingleThreadExecutor();
        private final Instance instance = new Instance();
        private final SecurityGroupFirewallManager firewall;
        private final Ec2ContainerManager ec2;
        private volatile boolean workloadGone;
        private volatile boolean helperGone;

        private Ec2Harness(boolean failFirstHelper, boolean failWorkload) {
            this.failFirstHelper = failFirstHelper;
            this.failWorkload = failWorkload;
            when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
            ListContainersCmd listing = mock(ListContainersCmd.class, RETURNS_SELF);
            when(docker.listContainersCmd()).thenReturn(listing);
            when(listing.exec()).thenReturn(List.of());
            // The workload is inspected for an owned namespace; the firewall owns this one's helper.
            InspectContainerCmd inspect = mock(InspectContainerCmd.class);
            when(docker.inspectContainerCmd(workload)).thenReturn(inspect);
            when(inspect.exec()).thenReturn(mock(InspectContainerResponse.class));
            RemoveContainerCmd removal = mock(RemoveContainerCmd.class, RETURNS_SELF);
            when(docker.removeContainerCmd(workload)).thenReturn(removal);
            doAnswer(ignored -> {
                workloadAttempts.incrementAndGet();
                if (this.failWorkload) {
                    events.add("workload-removal-failed");
                    throw new DockerException("controlled workload removal", 500);
                }
                workloadGone = true;
                events.add("workload-removed");
                return null;
            }).when(removal).exec();
            firewall = SecurityGroupDnsFixture.manager(docker, config, lifecycle, null);
            doAnswer(ignored -> {
                int attempt = helperAttempts.incrementAndGet();
                events.add("helper-attempt-" + attempt);
                if (this.failFirstHelper && attempt == 1) {
                    events.add("helper-removal-failed");
                    throw new IllegalStateException("controlled helper removal");
                }
                helperGone = true;
                events.add("helper-removed");
                return null;
            }).when(lifecycle).removeIfExistsStrict(helper);
            firewall.register(new SecurityGroupNftCompiler.Endpoint(ACCOUNT, REGION, vpc, eni,
                    privateIp, bridgeIp, Set.of(), List.of()), helper, Map.of());
            assertTrue(firewall.vpcForClient(bridgeIp).isPresent(), "real registration must be admitted");

            instance.setInstanceId("i-" + id);
            instance.setOwnerId(ACCOUNT);
            instance.setRegion(REGION);
            instance.setState(InstanceState.running());
            instance.setDockerContainerId(workload);
            instance.setContainerBridgeIp(bridgeIp);
            instance.setImdsSourceIp(imdsIp);
            instance.setSshHostPort(sshPort);
            instance.setVpcId(vpc);
            instance.setSubnetId(subnet);
            instance.setPrivateIpAddress(privateIp);
            InstanceNetworkInterface network = new InstanceNetworkInterface();
            network.setNetworkInterfaceId(eni);
            instance.setNetworkInterfaces(new ArrayList<>(List.of(network)));
            ec2 = new Ec2ContainerManager(mock(ContainerBuilder.class), lifecycle,
                    mock(ContainerLogStreamer.class), mock(ContainerDetector.class), mock(DockerHostResolver.class),
                    docker, ports, config, metadata, forwarding, new RegionResolver(REGION, ACCOUNT),
                    mock(ContainerNetworkReachability.class), vpcNetworks, mock(ContainerReachableEndpoint.class),
                    firewall, executor, Duration.ofMinutes(5));
        }

        private void terminate() {
            ec2.terminate(instance, () -> {
                callbacks.incrementAndGet();
                events.add("workload-gone-callback");
            });
        }

        /** The manager's executor is single-threaded, so a later task runs after the termination attempt. */
        private void drain() throws Exception {
            executor.submit(() -> { }).get(10, TimeUnit.SECONDS);
        }

        /** The owner's own retry runs on its backoff timer, about a second after a failed attempt. */
        private void awaitUntil(BooleanSupplier condition) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!condition.getAsBoolean()) {
                assertTrue(System.nanoTime() < deadline, "condition not reached: " + events);
                Thread.sleep(20);
            }
        }

        private void assertEc2Cleanup() {
            assertAll("A confirmed-gone instance completes its exact captured cleanup once",
                    () -> assertEquals("terminated", instance.getState().getName()),
                    () -> assertTrue(instance.getTerminatedAt() > 0),
                    () -> assertTrue(helperGone),
                    () -> verify(ports, times(1)).release(sshPort),
                    () -> verify(metadata, times(1)).unregisterContainer(bridgeIp, instance),
                    () -> verify(metadata, times(1)).unregisterContainer(imdsIp, instance),
                    () -> verify(metadata, times(1)).unregisterInstance(instance),
                    () -> verify(vpcNetworks, times(1)).releasePrivateIp(ACCOUNT, REGION, subnet, privateIp),
                    () -> verify(forwarding, times(1)).unpublishAll(instance));
        }

        @Override
        public void close() {
            try {
                ec2.stop(Duration.ofSeconds(5));
            } finally {
                firewall.stopDnsOriginObserver();
            }
        }
    }
}
