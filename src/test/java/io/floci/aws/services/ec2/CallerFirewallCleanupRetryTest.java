package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Real ECS caller and real firewall cleanup control; Docker and EC2 are mocks. Ported from fork commit
 * 7d00f3de86: its ECS cases. Its EC2 cases are not ported, because the tip's EC2 termination retains and
 * retries its own captured cleanup (Ec2ContainerManager's TerminationCleanup), not the firewall's.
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
}
