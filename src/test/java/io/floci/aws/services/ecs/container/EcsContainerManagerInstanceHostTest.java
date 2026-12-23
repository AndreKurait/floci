package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Mount;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2MetadataServer;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.MountPoint;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.ecs.model.Volume;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What a task placed on one of Floci's EC2 instances takes from it: its network in {@code host} mode, and its directories. */
class EcsContainerManagerInstanceHostTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String INSTANCE_ID = "i-0abc000000000001";

    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final SecurityGroupFirewallManager firewall = mock(SecurityGroupFirewallManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Ec2MetadataServer imds = mock(Ec2MetadataServer.class);
    private final HostVolumePolicy dockerHostPolicy = mock(HostVolumePolicy.class);
    private final EcsInstanceVolumes volumes = mock(EcsInstanceVolumes.class);
    private final EcsTaskRoleCredentials roles = mock(EcsTaskRoleCredentials.class);
    private final EcsCredentialsProxy proxy = mock(EcsCredentialsProxy.class);
    private final Instance instance = new Instance();
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        ContainerBuilder containers = mock(ContainerBuilder.class);
        when(containers.newContainer(anyString())).thenReturn(builder);
        when(containers.resolveImage(anyString())).thenAnswer(call -> call.getArgument(0));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.resolveImageForLaunch(any(), any(), any())).thenAnswer(call -> new LaunchImage(call.getArgument(0), null));
        when(lifecycle.createAndStartEphemeral(any(), any())).thenReturn(new ContainerInfo("task-container", Map.of()));
        when(lifecycle.createAndStartEphemeral(any(), any(), any())).thenReturn(new ContainerInfo("task-container", Map.of()));
        when(lifecycle.getDockerClient()).thenReturn(mock(DockerClient.class, RETURNS_DEEP_STUBS));
        when(lifecycle.stopAndConfirmRemoved(any(), any(), anyInt(), anyBoolean(), any())).thenReturn(true);
        when(config.services().ecs().taskRoleCredentials().enabled()).thenReturn(true);
        when(config.services().ecs().taskRoleCredentials().port()).thenReturn(4599);
        when(config.services().ecs().additionalDockerNetworks()).thenReturn(Optional.empty());
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any(), any())).thenReturn(List.of());
        when(awsEnv.flociEndpoint()).thenReturn("http://floci:4566");
        EcrRegistryManager ecr = mock(EcrRegistryManager.class);
        when(ecr.rewriteImageUri(anyString())).thenAnswer(call -> call.getArgument(0));
        manager = new EcsContainerManager(containers, lifecycle, mock(ContainerLogStreamer.class),
                mock(ContainerDetector.class), config, regions, awsEnv, mock(SsmService.class),
                mock(SecretsManagerService.class), mock(S3Service.class), ecr, dockerHostPolicy, ec2,
                firewall, roles, proxy, new EcsTaskLinkLocalAddresses());
        manager.instanceMetadataServer = imds;
        manager.instanceVolumes = volumes;

        instance.setInstanceId(INSTANCE_ID);
        instance.setState(InstanceState.running());
        instance.setDockerContainerId("guest");
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, INSTANCE_ID)).thenReturn(Optional.of(instance));
        when(ec2.networkNamespaceOf(instance)).thenReturn(Optional.of(
                new SecurityGroupFirewallManager.Namespace("helper", "10.0.0.5", null, "10.0.0.2")));
    }

    private static EcsTask task() {
        EcsTask task = new EcsTask();
        task.setTaskArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task/blue/0123456789abcdef0123456789abcdef");
        task.setClusterArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":cluster/blue");
        task.setLaunchType(LaunchType.EC2);
        task.setEc2InstanceId(INSTANCE_ID);
        return task;
    }

    private static TaskDefinition definition(NetworkMode mode) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:1");
        app.setPortMappings(List.of(new PortMapping(8081, 0, "tcp")));
        TaskDefinition definition = new TaskDefinition();
        definition.setFamily("app");
        definition.setRevision(1);
        definition.setTaskDefinitionArn("arn:aws:ecs:" + REGION + ":" + ACCOUNT + ":task-definition/app:1");
        definition.setNetworkMode(mode);
        definition.setContainerDefinitions(List.of(app));
        return definition;
    }

    private List<String> environment() {
        ArgumentCaptor<List<String>> environment = ArgumentCaptor.captor();
        verify(builder).withEnv(environment.capture());
        return environment.getValue();
    }

    @Test
    void aHostTaskJoinsTheNetworkOfItsInstanceAndPublishesNothingItself() {
        EcsTask task = task();

        manager.startTask(task, definition(NetworkMode.host), List.of(), REGION);

        verify(builder).withNetworkMode("container:helper");
        verify(builder, never()).withPortBinding(anyInt(), anyInt());
        verify(builder, never()).withDynamicPort(anyInt());
        assertTrue(task.isOnInstanceNetwork());
        assertEquals(List.of(new NetworkBinding("0.0.0.0", 8081, 8081, "tcp")),
                task.getContainers().getFirst().getNetworkBindings());
        // The instance's metadata answers it as it does the instance.
        assertTrue(environment().stream().noneMatch(variable -> variable.startsWith("AWS_EC2_METADATA_SERVICE_ENDPOINT=")));
        verifyNoInteractions(imds);
    }

    @Test
    void itsRolesCredentialsAnswerOnTheInstancesNetwork() {
        when(roles.issue(any(), eq("arn:aws:iam::" + ACCOUNT + ":role/app"), eq(ACCOUNT), any()))
                .thenReturn(Optional.of("/v2/credentials/secret-path"));
        when(ec2.flociHostFor(instance)).thenReturn("10.0.0.2");
        when(ec2.runInInstanceNetworkNamespace(eq(instance), anyString(), anyInt()))
                .thenReturn(Optional.of(new ContainerExec.Result(0, "", "", false)));
        TaskDefinition definition = definition(NetworkMode.host);
        definition.setTaskRoleArn("arn:aws:iam::" + ACCOUNT + ":role/app");

        manager.startTask(task(), definition, List.of(), REGION);

        verify(ec2).runInInstanceNetworkNamespace(eq(instance),
                eq(EcsCredentialsEndpointRouting.serverCommands("10.0.0.2", 4599)), anyInt());
        assertTrue(environment().contains("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=/v2/credentials/secret-path"));
        verify(builder, never()).withLinkLocalIp(anyString());
        verifyNoInteractions(proxy);
    }

    /** Its containers run behind the instance's security groups, so none of them may change the firewall. */
    @Test
    void aHostTaskCannotOpenItsInstancesFirewall() {
        when(firewall.enabled()).thenReturn(true);
        manager.startTask(task(), definition(NetworkMode.host), List.of(), REGION);
        verify(builder).withLabels(Map.of(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL, "true"));

        when(config.services().ecs().allowPrivilegedContainers()).thenReturn(true);
        TaskDefinition privileged = definition(NetworkMode.host);
        privileged.getContainerDefinitions().getFirst().setPrivileged(true);
        AwsException refused = assertThrows(AwsException.class,
                () -> manager.startTask(task(), privileged, List.of(), REGION));
        assertTrue(refused.getMessage().contains("a host task on an EC2 instance runs one only while"), refused.getMessage());
    }

    @Test
    void aBridgeTaskKeepsANetworkOfItsOwn() {
        EcsTask task = task();

        manager.startTask(task, definition(NetworkMode.bridge), List.of(), REGION);

        verify(builder, never()).withNetworkMode(anyString());
        assertFalse(task.isOnInstanceNetwork());
    }

    @Test
    void aHostTaskRunsAsBeforeWhereTheInstanceHasNoNetworkToJoin() {
        when(ec2.networkNamespaceOf(instance)).thenReturn(Optional.empty());
        EcsTask task = task();
        manager.startTask(task, definition(NetworkMode.host), List.of(), REGION);
        assertFalse(task.isOnInstanceNetwork());

        instance.setState(InstanceState.stopped());
        EcsTask onStopped = task();
        manager.startTask(onStopped, definition(NetworkMode.host), List.of(), REGION);
        assertFalse(onStopped.isOnInstanceNetwork());

        verify(builder, never()).withNetworkMode(anyString());
    }

    @Test
    void aHostVolumeIsTheInstancesDirectoryInEveryNetworkMode() {
        Mount mount = new Mount().withSource("volume");
        when(volumes.mount(eq(instance), eq(task().getTaskArn()), eq("/etc/app/"), eq("/app"), eq(true), anyMap())).thenReturn(mount);
        // The Docker host's own directories stay closed: nothing of the task comes from there.
        doThrow(new AwsException("InvalidParameterException", "refused", 400)).when(dockerHostPolicy).validate(anyString());
        TaskDefinition definition = definition(NetworkMode.bridge);
        definition.setVolumes(List.of(new Volume("config", "/etc/app/", null, null)));
        definition.getContainerDefinitions().getFirst().setMountPoints(List.of(new MountPoint("config", "/app", true)));

        EcsTaskHandle handle = manager.startTask(task(), definition, List.of(), REGION);

        verify(builder).withMount(mount);
        manager.cleanupStoppedTask(handle);
        verify(volumes).taskEnded(task().getTaskArn());
    }

    @Test
    void theDockerHostsOwnStateIsNoDirectoryOfAnInstance() {
        TaskDefinition definition = definition(NetworkMode.host);
        definition.setVolumes(List.of(new Volume("proc", "/proc/", null, null)));
        definition.getContainerDefinitions().getFirst().setMountPoints(List.of(new MountPoint("proc", "/host/proc", true)));

        manager.startTask(task(), definition, List.of(), REGION);

        verify(dockerHostPolicy).validate("/proc/");
        verify(builder).withReadOnlyBind("/proc/", "/host/proc");
    }
}
