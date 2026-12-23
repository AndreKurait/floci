package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.KeyValuePair;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.TaskOverride;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The manager's half of task-role credentials: issuing them for a task that asks for a role,
 * standing the endpoint up on the task's network, pointing every container at the same relative
 * URI, giving each its own address so it can reach that endpoint, and letting all of it go when
 * the task does.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcsContainerManagerTaskRoleCredentialsTest {

    private static final String TASK_ARN = "arn:aws:ecs:us-east-1:000000000000:task/test-cluster/abc123";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/ecsTaskRole";
    private static final String OVERRIDE_ROLE_ARN = "arn:aws:iam::000000000000:role/scheduledTaskRole";
    private static final String EXECUTION_ROLE_ARN = "arn:aws:iam::000000000000:role/ecsTaskExecutionRole";
    private static final String ECS_TASKS = "ecs-tasks.amazonaws.com";
    private static final String NETWORK = "floci-ecs-net";
    private static final String RELATIVE_URI = "/v2/credentials/0b5f1a6e-8c21-4c2e-9a4c-2f0d2b6c7a10";

    private ContainerBuilder.Builder builder;
    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager launchLifecycle;
    private EcrRegistryManager launchRegistry;
    private RegionResolver launchRegions;
    private EmulatorConfig config;
    private EcsTaskRoleCredentials taskRoleCredentials;
    private EcsCredentialsProxy credentialsProxy;
    private EcsTaskLinkLocalAddresses linkLocalAddresses;
    private LaunchedContainerAwsEnv awsEnv;
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.of(NETWORK));

        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any())).thenReturn(new ContainerInfo("docker-id", Map.of()));

        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().taskRoleCredentials().enabled()).thenReturn(true);

        awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(anyString(), any(), any())).thenReturn(List.of(
                "AWS_REGION=us-east-1",
                "AWS_ACCESS_KEY_ID=test",
                "AWS_SECRET_ACCESS_KEY=test",
                "AWS_SESSION_TOKEN=baseline-token",
                "AWS_ENDPOINT_URL=http://localhost:4566"));
        EcrRegistryManager ecrRegistryManager = mock(EcrRegistryManager.class);
        when(ecrRegistryManager.rewriteImageUri(anyString())).thenAnswer(inv -> inv.getArgument(0));

        taskRoleCredentials = mock(EcsTaskRoleCredentials.class);
        when(taskRoleCredentials.issue(any(), any(), any(), any())).thenReturn(Optional.of(RELATIVE_URI));
        credentialsProxy = mock(EcsCredentialsProxy.class);
        linkLocalAddresses = new EcsTaskLinkLocalAddresses();

        launchLifecycle = lifecycleManager;
        launchRegistry = ecrRegistryManager;
        launchRegions = mock(RegionResolver.class);
        manager = managerIssuingWith(taskRoleCredentials);
    }

    private EcsContainerManager managerIssuingWith(EcsTaskRoleCredentials credentials) {
        return new EcsContainerManager(containerBuilder, launchLifecycle,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                launchRegions, awsEnv, mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), launchRegistry,
                mock(HostVolumePolicy.class), null, null,
                credentials, credentialsProxy, linkLocalAddresses);
    }

    @Test
    void pointsEveryContainerOfATaskAtOneCredentialUriOnItsOwnAddress() {
        manager.startTask(task(), taskDef(ROLE_ARN, "app", "sidecar"), null, "us-east-1");

        verify(credentialsProxy).ensureProxyOn(NETWORK);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder, times(2)).withEnv(env.capture());
        for (List<String> containerEnv : env.getAllValues()) {
            assertTrue(containerEnv.contains("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=" + RELATIVE_URI),
                    "every container gets the task's relative URI: " + containerEnv);
        }

        // One address per container, and no two the same: they have separate routing tables, and
        // Docker would happily accept a duplicate.
        ArgumentCaptor<String> addresses = ArgumentCaptor.forClass(String.class);
        verify(builder, times(2)).withLinkLocalIp(addresses.capture());
        assertEquals(2, addresses.getAllValues().stream().distinct().count(),
                "each container needs its own address: " + addresses.getAllValues());
    }

    /** Version 2 of the task metadata tells a task by its address alone, so two networks do not share one. */
    @Test
    void tasksOnTwoNetworksAreToldApartByTheirAddresses() {
        EcsTask other = task();
        other.setTaskArn("arn:aws:ecs:us-east-1:000000000000:task/test-cluster/def456");

        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        when(containerBuilder.resolveDockerNetwork(any())).thenReturn(Optional.of("floci-other-net"));
        manager.startTask(other, taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(credentialsProxy).ensureProxyOn(NETWORK);
        verify(credentialsProxy).ensureProxyOn("floci-other-net");
        ArgumentCaptor<String> addresses = ArgumentCaptor.forClass(String.class);
        verify(builder, times(2)).withLinkLocalIp(addresses.capture());
        assertEquals(List.of(Set.of(TASK_ARN), Set.of(other.getTaskArn())),
                addresses.getAllValues().stream().map(manager::tasksAt).toList());
    }

    @Test
    void dropsTheBaselineCredentialsThatWouldShadowTheRole() {
        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        List<String> containerEnv = env.getValue();

        // The SDK reads the environment before the container-credentials endpoint, so leaving
        // these in place would silently use Floci's own credentials and never the task role.
        assertTrue(containerEnv.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")), containerEnv.toString());
        assertTrue(containerEnv.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")), containerEnv.toString());
        assertTrue(containerEnv.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")), containerEnv.toString());
        // Everything else the task needs to reach Floci stays.
        assertTrue(containerEnv.contains("AWS_ENDPOINT_URL=http://localhost:4566"), containerEnv.toString());
        assertTrue(containerEnv.contains("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=" + RELATIVE_URI), containerEnv.toString());
    }

    @Test
    void keepsTheBaselineCredentialsForATaskWithNoRole() {
        manager.startTask(task(), taskDef(null, "app"), null, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        assertTrue(env.getValue().contains("AWS_ACCESS_KEY_ID=test"), env.getValue().toString());
    }

    // Catches: a task whose role the container credentials endpoint vends being told its containers get no AWS
    // credentials, as the log line would then say.
    @Test
    void tellsTheLauncherATasksRoleIsVended() {
        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(awsEnv).sdkBaselineEnv("us-east-1", Optional.empty(),
                LaunchedContainerAwsEnv.Launch.of("ECS").inAccount("000000000000").withRoleVended(true));
    }

    @Test
    void tellsTheLauncherATaskWithNoRoleHasNoneVended() {
        manager.startTask(task(), taskDef(null, "app"), null, "us-east-1");

        verify(awsEnv).sdkBaselineEnv("us-east-1", Optional.empty(),
                LaunchedContainerAwsEnv.Launch.of("ECS").inAccount("000000000000"));
    }

    @Test
    void pointsATaskWithRoleCredentialsAtItsMetadataOnTheEndpointAddress() {
        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        List<String> containerEnv = env.getValue();
        // The address the credentials come from, which a VPC-routed task reaches when Floci's own port is not routed.
        assertTrue(containerEnv.stream().anyMatch(e -> e.matches(
                "ECS_CONTAINER_METADATA_URI=http://169\\.254\\.170\\.2/v3/[0-9a-f]{32}")), containerEnv.toString());
        assertTrue(containerEnv.stream().anyMatch(e -> e.matches(
                "ECS_CONTAINER_METADATA_URI_V4=http://169\\.254\\.170\\.2/v4/[0-9a-f]{32}")), containerEnv.toString());
        String v3 = containerEnv.stream().filter(e -> e.startsWith("ECS_CONTAINER_METADATA_URI=")).findFirst()
                .orElseThrow();
        String v4 = containerEnv.stream().filter(e -> e.startsWith("ECS_CONTAINER_METADATA_URI_V4=")).findFirst()
                .orElseThrow();
        assertEquals(v3.substring(v3.lastIndexOf('/')), v4.substring(v4.lastIndexOf('/')),
                "both versions name the same container");
    }

    @Test
    void keepsCredentialsATaskSetsForItselfEvenWhenVendingARole() {
        TaskDefinition taskDef = taskDef(ROLE_ARN, "app");
        taskDef.getContainerDefinitions().getFirst().setEnvironment(
                List.of(new KeyValuePair("AWS_ACCESS_KEY_ID", "AKIAOWN")));

        manager.startTask(task(), taskDef, null, "us-east-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        // Only the baseline is dropped; a credential the task deliberately sets is its own call.
        assertTrue(env.getValue().contains("AWS_ACCESS_KEY_ID=AKIAOWN"), env.getValue().toString());
    }

    @Test
    void revokesCredentialsWhenTheProxyCannotBeStarted() {
        doThrow(new IllegalStateException("no route"))
                .when(credentialsProxy).ensureProxyOn(any());

        try {
            manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        } catch (RuntimeException expected) {
            // The proxy failure itself is not what this test is about.
        }

        // The session was registered before the proxy was asked for, and the task never starts,
        // so nothing else would ever revoke it.
        verify(taskRoleCredentials).revoke(TASK_ARN);
    }

    @Test
    void revokesCredentialsEvenWhenAContainerCouldNotBeRemoved() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        // Docker refuses the removal, so the task's containers never all come off.
        when(dockerClient.removeContainerCmd("docker-id")).thenThrow(new IllegalStateException("in use"));
        EcsContainerManager stopping = new EcsContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), mock(LaunchedContainerAwsEnv.class), mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), mock(EcrRegistryManager.class),
                mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);

        stopping.stopTaskAndCollectExitCodes(new EcsTaskHandle(TASK_ARN, Map.of("app", "docker-id"), Map.of()));

        // A stopping task must not keep usable credentials just because cleanup is unfinished:
        // the retry that would release them depends on a handle this path may not retain.
        verify(taskRoleCredentials).revoke(TASK_ARN);
    }

    @Test
    void revokesCredentialsWhenPreflightFailsBeforeAnyContainerExists() {
        EcrRegistryManager failingRegistry = mock(EcrRegistryManager.class);
        when(failingRegistry.rewriteImageUri(anyString())).thenThrow(new IllegalStateException("registry down"));
        EcsContainerManager failing = new EcsContainerManager(containerBuilder,
                mock(ContainerLifecycleManager.class), mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, mock(RegionResolver.class),
                baselineAwsEnv(), mock(SsmService.class), mock(SecretsManagerService.class),
                mock(S3Service.class), failingRegistry, mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);

        try {
            failing.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        } catch (RuntimeException expected) {
            // The preflight failure itself is not what this test is about.
        }

        // Issued before the preflight ran, and the caller only marks the task STOPPED, so
        // nothing else would ever take these back.
        verify(taskRoleCredentials).revoke(TASK_ARN);
    }

    @Test
    void keepsAddressesReservedWhenAContainerCouldNotBeRemoved() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        DockerClient dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.removeContainerCmd("docker-id")).thenThrow(new IllegalStateException("in use"));
        EcsContainerManager stopping = new EcsContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), baselineAwsEnv(), mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), mock(EcrRegistryManager.class),
                mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);
        String held = linkLocalAddresses.allocate(TASK_ARN);

        stopping.stopTaskAndCollectExitCodes(new EcsTaskHandle(TASK_ARN, Map.of("app", "docker-id"), Map.of()));

        // That container may still be attached holding this address, so the next task must not
        // be handed the same one, even though the credentials are already revoked.
        assertNotEquals(held, linkLocalAddresses.allocate("arn:aws:ecs:us-east-1:000000000000:task/c/next"));
        verify(taskRoleCredentials).revoke(TASK_ARN);
    }

    @Test
    void keepsAddressesReservedWhenCleanupCannotRemoveAContainer() {
        ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(lifecycleManager.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any())).thenReturn(new ContainerInfo("docker-id", Map.of()));
        // The reconciler's cleanup path is the other way a task's containers come off, and Docker
        // can refuse a removal here just as it can on the stop path.
        doThrow(new IllegalStateException("in use"))
                .when(lifecycleManager).stopAndRemoveStrict(eq("docker-id"), any(), eq(5), eq(true), any());
        EcsContainerManager stopping = new EcsContainerManager(containerBuilder, lifecycleManager,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), baselineAwsEnv(), mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), rewritingRegistry(),
                mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);
        EcsTaskHandle handle = stopping.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        stopping.cleanupStoppedTask(handle);

        verify(taskRoleCredentials).revoke(TASK_ARN);
        // That container may still be attached holding the address it was given, so the next task
        // must not be handed the same one.
        assertNotEquals("169.254.170.1",
                linkLocalAddresses.allocate("arn:aws:ecs:us-east-1:000000000000:task/c/next"));
    }

    @Test
    void keepsAddressesReservedWhenAFailedLaunchCannotRemoveAContainer() {
        ContainerLifecycleManager failing = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(failing.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(failing.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        // The first container starts and the second does not, so the launch unwinds with one
        // container already up and holding an address.
        when(failing.createAndStartEphemeral(any(), any()))
                .thenReturn(new ContainerInfo("docker-id", Map.of()))
                .thenThrow(new IllegalStateException("no daemon"));
        doThrow(new IllegalStateException("in use"))
                .when(failing).stopAndRemoveStrict(eq("docker-id"), any(), eq(5), eq(true), any());
        EcsContainerManager failingManager = new EcsContainerManager(containerBuilder, failing,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), baselineAwsEnv(), mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), rewritingRegistry(),
                mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);

        try {
            failingManager.startTask(task(), taskDef(ROLE_ARN, "app", "sidecar"), null, "us-east-1");
        } catch (RuntimeException expected) {
            // The launch failure itself is not what this test is about.
        }

        verify(taskRoleCredentials).revoke(TASK_ARN);
        assertNotEquals("169.254.170.1",
                linkLocalAddresses.allocate("arn:aws:ecs:us-east-1:000000000000:task/c/next"));
    }

    @Test
    void issuesCredentialsForTheRoleTheOverridesName() {
        manager.startTask(taskOverridingRole(OVERRIDE_ROLE_ARN), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(OVERRIDE_ROLE_ARN), any(), any());
    }

    @Test
    void issuesCredentialsForTheOverrideRoleWhenTheDefinitionHasNone() {
        manager.startTask(taskOverridingRole(OVERRIDE_ROLE_ARN), taskDef(null, "app"), null, "us-east-1");

        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(OVERRIDE_ROLE_ARN), any(), any());
        verify(credentialsProxy).ensureProxyOn(NETWORK);
    }

    @Test
    void issuesCredentialsForTheDefinitionRoleWhenTheOverridesNameNone() {
        manager.startTask(taskOverridingRole(null), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(ROLE_ARN), any(), any());
    }

    @Test
    void issuesNothingForATaskWithNoRole() {
        manager.startTask(task(), taskDef(null, "app"), null, "us-east-1");

        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
        verify(credentialsProxy, never()).ensureProxyOn(any());
        verify(builder, never()).withLinkLocalIp(any());
    }

    @Test
    void issuesNothingWhenTheFeatureIsDisabled() {
        when(config.services().ecs().taskRoleCredentials().enabled()).thenReturn(false);

        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
        verify(credentialsProxy, never()).ensureProxyOn(any());
    }

    @Test
    void startsNoProxyAndPublishesNoUriWhenTheRoleCannotBeResolved() {
        when(taskRoleCredentials.issue(any(), any(), any(), any())).thenReturn(Optional.empty());

        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        // Issuing failed, so there is nothing to reach: no proxy, no address, no env var.
        verify(credentialsProxy, never()).ensureProxyOn(any());
        verify(builder, never()).withLinkLocalIp(any());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        assertTrue(env.getValue().stream().noneMatch(e -> e.startsWith("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI")),
                env.getValue().toString());
    }

    @Test
    void revokesCredentialsAndFreesAddressesWhenTheTaskStops() {
        EcsTaskHandle handle = manager.startTask(task(), taskDef(ROLE_ARN, "app", "sidecar"), null, "us-east-1");

        manager.cleanupStoppedTask(handle);

        verify(taskRoleCredentials).revoke(TASK_ARN);
        // The two addresses that task held are back in the pool, so the next task gets them.
        String reused = linkLocalAddresses.allocate("arn:aws:ecs:us-east-1:000000000000:task/c/next");
        assertEquals("169.254.170.1", reused);
    }

    @Test
    void revokesCredentialsWhenTheLaunchFailsPartWayThrough() {
        ContainerLifecycleManager failing = mock(ContainerLifecycleManager.class);
        // Its confirmed removal goes through the strict removal each test stubs.
        when(failing.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenCallRealMethod();
        when(failing.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(failing.createAndStartEphemeral(any(), any())).thenThrow(new IllegalStateException("no daemon"));
        EcsContainerManager failingManager = new EcsContainerManager(containerBuilder, failing,
                mock(ContainerLogStreamer.class), mock(ContainerDetector.class), config,
                mock(RegionResolver.class), mock(LaunchedContainerAwsEnv.class), mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), rewritingRegistry(),
                mock(HostVolumePolicy.class), null, null,
                taskRoleCredentials, credentialsProxy, linkLocalAddresses);

        try {
            failingManager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        } catch (RuntimeException expected) {
            // The launch failure itself is not what this test is about.
        }

        verify(taskRoleCredentials).revoke(TASK_ARN);
        assertEquals("169.254.170.1", linkLocalAddresses.allocate("arn:aws:ecs:us-east-1:000000000000:task/c/next"));
    }

    @Test
    void stopsALaunchWhoseTaskRoleCannotBeAssumed() {
        ServiceRoleAuthorizer roles = enforcingRoles();
        when(roles.refusal(eq(ROLE_ARN), any(), any(), any(), any()))
                .thenReturn(Optional.of("The role " + ROLE_ARN + " does not trust " + ECS_TASKS + "."));

        AwsException stopped = assertThrows(AwsException.class,
                () -> manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1"));

        // The launch's failure answers this as the task's stopped reason.
        assertEquals("ResourceInitializationError", stopped.getErrorCode());
        assertTrue(stopped.getMessage().contains("IAM trust relationship has been misconfigured or changed"),
                stopped.getMessage());
        assertTrue(stopped.getMessage().contains("does not trust " + ECS_TASKS), stopped.getMessage());
        // No session of that role exists to leak: nothing is issued, served or started.
        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
        verify(credentialsProxy, never()).ensureProxyOn(any());
        verify(builder, never()).withEnv(any());
    }

    @Test
    void asksWhetherTheRoleTrustsEcsTasksForTheTask() {
        ServiceRoleAuthorizer roles = enforcingRoles();

        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");

        verify(roles).refusal(ROLE_ARN, "000000000000", ECS_TASKS, TASK_ARN, List.of());
        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(ROLE_ARN), any(), any());
    }

    @Test
    void asksTheRoleAnOverrideNamesAndNotTheOneItReplaces() {
        ServiceRoleAuthorizer roles = enforcingRoles();
        when(roles.refusal(eq(OVERRIDE_ROLE_ARN), any(), any(), any(), any()))
                .thenReturn(Optional.of("The role " + OVERRIDE_ROLE_ARN + " does not trust " + ECS_TASKS + "."));

        assertThrows(AwsException.class, () -> manager.startTask(
                taskOverridingRole(OVERRIDE_ROLE_ARN), taskDef(ROLE_ARN, "app"), null, "us-east-1"));

        verify(roles).refusal(eq(OVERRIDE_ROLE_ARN), any(), any(), any(), any());
        verify(roles, never()).refusal(eq(ROLE_ARN), any(), any(), any(), any());
        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
    }

    @Test
    void stopsALaunchWhoseExecutionRoleCannotBeAssumedBeforeIssuingTheTaskRole() {
        ServiceRoleAuthorizer roles = enforcingRoles();
        when(roles.refusal(eq(EXECUTION_ROLE_ARN), any(), any(), any(), any()))
                .thenReturn(Optional.of("The role " + EXECUTION_ROLE_ARN + " does not trust " + ECS_TASKS + "."));
        TaskDefinition taskDef = taskDef(ROLE_ARN, "app");
        taskDef.setExecutionRoleArn(EXECUTION_ROLE_ARN);

        AwsException stopped = assertThrows(AwsException.class,
                () -> manager.startTask(task(), taskDef, null, "us-east-1"));

        assertEquals("ResourceInitializationError", stopped.getErrorCode());
        assertTrue(stopped.getMessage().contains("task execution role"), stopped.getMessage());
        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
        verify(builder, never()).withEnv(any());
    }

    @Test
    void launchesATaskWhoseExecutionRoleTrustsEcsTasks() {
        ServiceRoleAuthorizer roles = enforcingRoles();
        TaskDefinition taskDef = taskDef(ROLE_ARN, "app");
        taskDef.setExecutionRoleArn(EXECUTION_ROLE_ARN);

        manager.startTask(task(), taskDef, null, "us-east-1");

        verify(roles).refusal(EXECUTION_ROLE_ARN, "000000000000", ECS_TASKS, TASK_ARN, List.of());
        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(ROLE_ARN), any(), any());
    }

    @Test
    void asksNothingAboutARoleWhenEnforcementIsOff() {
        ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
        manager.useRoleTrust(new EcsRoleTrust(roles));
        TaskDefinition taskDef = taskDef(ROLE_ARN, "app");
        taskDef.setExecutionRoleArn(EXECUTION_ROLE_ARN);

        manager.startTask(task(), taskDef, null, "us-east-1");

        verifyNoInteractions(roles);
        verify(taskRoleCredentials).issue(eq(TASK_ARN), eq(ROLE_ARN), any(), any());
    }

    @Test
    void asksNothingForATaskWithNoRoleWhenEnforcementIsOn() {
        ServiceRoleAuthorizer roles = enforcingRoles();

        manager.startTask(task(), taskDef(null, "app"), null, "us-east-1");

        verifyNoInteractions(roles);
    }

    @Test
    void refusesALaunchWhenNothingCanDecideTheRoleUnderEnforcement() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        manager.useRoleTrust(null);

        AwsException stopped = assertThrows(AwsException.class,
                () -> manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1"));

        assertEquals("ResourceInitializationError", stopped.getErrorCode());
        verify(taskRoleCredentials, never()).issue(any(), any(), any(), any());
    }

    // Catches: a role whose trust was removed after the task started still minting the task's next session.
    @Test
    void aRoleThatStopsTrustingEcsTasksGetsNoNewSessionWhenTheTasksCredentialsRenew() {
        EcsTaskRoleCredentials sessions = realSessionsOfTheRole();
        manager = managerIssuingWith(sessions);
        ServiceRoleAuthorizer roles = enforcingRoles();
        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        Instant started = Instant.now();
        String path = sessions.issue(TASK_ARN, ROLE_ARN, "000000000000", started).orElseThrow();
        SessionCredential first = sessions.resolveByPath(path, started).orElseThrow();
        when(roles.refusal(eq(ROLE_ARN), any(), any(), any(), any()))
                .thenReturn(Optional.of("The role " + ROLE_ARN + " does not trust " + ECS_TASKS + "."));

        SessionCredential kept = sessions.resolveByPath(path, started.plusSeconds(570)).orElseThrow();

        assertEquals(first.getAccessKeyId(), kept.getAccessKeyId());
        verify(roles, times(2)).refusal(ROLE_ARN, "000000000000", ECS_TASKS, TASK_ARN, List.of());
        assertTrue(sessions.resolveByPath(path, started.plusSeconds(601)).isEmpty());
    }

    // Guard, passes without the renewal check too: a role that still trusts ECS tasks renews.
    @Test
    void aRoleThatStillTrustsEcsTasksRenewsTheTasksSession() {
        EcsTaskRoleCredentials sessions = realSessionsOfTheRole();
        manager = managerIssuingWith(sessions);
        enforcingRoles();
        manager.startTask(task(), taskDef(ROLE_ARN, "app"), null, "us-east-1");
        Instant started = Instant.now();
        String path = sessions.issue(TASK_ARN, ROLE_ARN, "000000000000", started).orElseThrow();
        SessionCredential first = sessions.resolveByPath(path, started).orElseThrow();

        SessionCredential renewed = sessions.resolveByPath(path, started.plusSeconds(570)).orElseThrow();

        assertNotEquals(first.getAccessKeyId(), renewed.getAccessKeyId());
    }

    /** The sessions of the task role as ECS mints them, with a short TTL so a renewal falls due within the test. */
    private EcsTaskRoleCredentials realSessionsOfTheRole() {
        IamRole role = new IamRole();
        role.setRoleId("AROAEXAMPLEROLEID");
        role.setArn(ROLE_ARN);
        IamService iam = mock(IamService.class);
        when(iam.findRole("000000000000", "ecsTaskRole")).thenReturn(Optional.of(role));
        when(launchRegions.getAccountId()).thenReturn("000000000000");
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(600L);
        return new EcsTaskRoleCredentials(iam, config);
    }

    private ServiceRoleAuthorizer enforcingRoles() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        ServiceRoleAuthorizer roles = mock(ServiceRoleAuthorizer.class);
        manager.useRoleTrust(new EcsRoleTrust(roles));
        return roles;
    }

    private LaunchedContainerAwsEnv baselineAwsEnv() {
        LaunchedContainerAwsEnv env = mock(LaunchedContainerAwsEnv.class);
        when(env.sdkBaselineEnv(anyString(), any(), any())).thenReturn(List.of("AWS_ACCESS_KEY_ID=test"));
        return env;
    }

    private EcrRegistryManager rewritingRegistry() {
        EcrRegistryManager registry = mock(EcrRegistryManager.class);
        when(registry.rewriteImageUri(anyString())).thenAnswer(inv -> inv.getArgument(0));
        return registry;
    }

    private static EcsTask task() {
        EcsTask task = new EcsTask();
        task.setTaskArn(TASK_ARN);
        return task;
    }

    private static EcsTask taskOverridingRole(String roleArn) {
        TaskOverride overrides = new TaskOverride();
        overrides.setTaskRoleArn(roleArn);
        EcsTask task = task();
        task.setOverrides(overrides);
        return task;
    }

    private static TaskDefinition taskDef(String roleArn, String... containerNames) {
        TaskDefinition taskDef = new TaskDefinition();
        taskDef.setFamily("test-family");
        taskDef.setTaskRoleArn(roleArn);
        taskDef.setContainerDefinitions(Arrays.stream(containerNames).map(name -> {
            ContainerDefinition def = new ContainerDefinition();
            def.setName(name);
            def.setImage(name + ":latest");
            return def;
        }).toList());
        return taskDef;
    }
}
