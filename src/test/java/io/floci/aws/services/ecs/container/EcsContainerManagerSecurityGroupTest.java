package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.LaunchImage;
import io.floci.aws.core.common.docker.VpcNetworkOwner;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.EndedShareFixture;
import io.floci.aws.services.ec2.SecurityGroupDnsFixture;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.net.VpcNetworkManager;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecs.model.AwsVpcConfiguration;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.FirelensConfiguration;
import io.floci.aws.services.ecs.model.LogConfiguration;
import io.floci.aws.services.ecs.model.NetworkMode;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.services.ecs.container.AwsvpcTaskFixtures.awsvpcTaskWithoutEni;
import static io.floci.aws.services.ecs.container.AwsvpcTaskFixtures.container;
import static io.floci.aws.services.ecs.container.AwsvpcTaskFixtures.taskDef;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression for the FireLens launch-loop rewrite dropping the awsvpc
 * security-group namespace join. prepareNetwork still creates the ENI;
 * this asserts the per-container loop actually joins it.
 */
class EcsContainerManagerSecurityGroupTest {

    private ContainerBuilder.Builder builder;
    private ContainerLifecycleManager lifecycleManager;
    private DockerClient dockerClient;
    private ContainerDetector containerDetector;
    private RegionResolver regionResolver;
    private Ec2Service ec2Service;
    private SecurityGroupFirewallManager firewallManager;
    private VpcNetworkManager vpcNetworks;
    private EmulatorConfig config;
    private EcsContainerManager manager;

    @BeforeEach
    void setUp() {
        builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(invocation -> invocation.getArgument(0));

        lifecycleManager = mock(ContainerLifecycleManager.class);
        when(lifecycleManager.resolveImageForLaunch(any(), any(), any()))
                .thenAnswer(invocation -> new LaunchImage(invocation.getArgument(0), null));
        when(lifecycleManager.createAndStartEphemeral(any(), any())).thenReturn(new ContainerInfo("docker-id", Map.of()));
        dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        containerDetector = mock(ContainerDetector.class);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
        when(awsEnv.sdkBaselineEnv(any(), any(), any())).thenReturn(List.of());
        EcrRegistryManager ecrRegistryManager = mock(EcrRegistryManager.class);
        when(ecrRegistryManager.rewriteImageUri(anyString())).thenAnswer(inv -> inv.getArgument(0));

        ec2Service = mock(Ec2Service.class);
        firewallManager = mock(SecurityGroupFirewallManager.class);
        vpcNetworks = mock(VpcNetworkManager.class);

        manager = new EcsContainerManager(
                containerBuilder, lifecycleManager, mock(ContainerLogStreamer.class),
                containerDetector, config, regionResolver, awsEnv,
                mock(SsmService.class), mock(SecretsManagerService.class), mock(S3Service.class),
                ecrRegistryManager, mock(HostVolumePolicy.class),
                ec2Service, firewallManager,
                mock(EcsTaskRoleCredentials.class), mock(EcsCredentialsProxy.class),
                new EcsTaskLinkLocalAddresses(), null, vpcNetworks);
    }

    private void protectedTaskNetwork() {
        protectedTaskNetwork(false);
    }

    /** Gives the security group the task has. */
    private SecurityGroup protectedTaskNetwork(boolean ipv6) {
        when(firewallManager.enabled()).thenReturn(true);
        when(firewallManager.createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of())))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper-id", "172.20.0.5"));
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setVpcId("vpc-1");
        eni.setSubnetId("subnet-1");
        eni.setPrivateIpAddress("10.0.0.10");
        eni.setIpv6Addresses(ipv6 ? List.of("2600:1f18:abcd:ef01::1234") : List.of());
        eni.setGroups(List.of(new GroupIdentifier("sg-1", "default")));
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-1");
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any()))
                .thenReturn(List.of(group));
        return group;
    }

    @Test
    void attachedVpcAddressIsRuntimeStateOnly() throws Exception {
        Container container = new Container();
        container.setName("app");
        container.setAttachedVpcAddress("10.0.0.10");
        ObjectMapper mapper = JacksonConfig.jsonMapper();

        String json = mapper.writeValueAsString(container);

        assertFalse(mapper.readTree(json).has("attachedVpcAddress"));
        assertNull(mapper.readValue(json, Container.class).getAttachedVpcAddress());
        assertNull(mapper.readValue("{\"attachedVpcAddress\":\"10.0.0.10\"}", Container.class)
                .getAttachedVpcAddress());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void loadBalancerUsesTheActuallyAttachedVpcAddress(boolean inDocker) {
        protectedTaskNetwork();
        when(containerDetector.isRunningInContainer()).thenReturn(inDocker);
        when(vpcNetworks.enabled()).thenReturn(true);
        when(vpcNetworks.attach("000000000000", "us-east-1", "vpc-1", "subnet-1", "helper-id", "10.0.0.10", false))
                .thenReturn(Optional.of("native-vpc-network"));
        EcsTask task = awsvpcTaskWithoutEni();

        manager.startTask(task, awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        Container container = task.getContainers().getFirst();
        assertEquals("10.0.0.10", manager.resolveLoadBalancerHost(container));
    }

    @Test
    void controlPlaneEniWithoutVpcAttachmentKeepsHostRouting() {
        protectedTaskNetwork();
        EcsTask task = awsvpcTaskWithoutEni();
        manager.startTask(task, awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        assertEquals("10.0.0.10", task.getPrivateIpAddress());
        assertEquals("127.0.0.1", manager.resolveLoadBalancerHost(task.getContainers().getFirst()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeVpcAddressIsAttachedBeforeItsFirewallPolicyIsRegistered(boolean ipv6) {
        protectedTaskNetwork(ipv6);
        when(vpcNetworks.enabled()).thenReturn(true);
        when(vpcNetworks.attach("000000000000", "us-east-1", "vpc-1", "subnet-1", "helper-id", "10.0.0.10", ipv6))
                .thenReturn(Optional.of("native-vpc-network"));

        EcsTask task = awsvpcTaskWithoutEni();
        manager.startTask(task, awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        ArgumentCaptor<SecurityGroupNftCompiler.Endpoint> endpoint =
                ArgumentCaptor.forClass(SecurityGroupNftCompiler.Endpoint.class);
        InOrder order = inOrder(vpcNetworks, firewallManager, lifecycleManager);
        order.verify(vpcNetworks).attach("000000000000", "us-east-1", "vpc-1", "subnet-1", "helper-id", "10.0.0.10", ipv6);
        order.verify(firewallManager).register(endpoint.capture(), eq("helper-id"), any());
        order.verify(lifecycleManager).createAndStartEphemeral(any(), any());
        assertEquals("10.0.0.10", endpoint.getValue().logicalAddress());
        assertEquals("172.20.0.5", endpoint.getValue().transportAddress());
        assertEquals(Set.of("10.0.0.10"), endpoint.getValue().additionalTransportAddresses());
        assertEquals(Set.of("sg-1"), endpoint.getValue().groupIds());
        assertEquals("10.0.0.10", task.getPrivateIpAddress());
        verify(builder).withNetworkMode("container:helper-id");
    }

    @Test
    void absentNativeAttachmentStopsBeforeRegisteringOrLaunchingWorkloads() {
        protectedTaskNetwork();
        when(vpcNetworks.enabled()).thenReturn(true);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1"));

        assertEquals("Protected ECS namespace could not attach to its VPC", failure.getMessage());
        verify(firewallManager, never()).register(any(), any(), any());
        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
        verify(lifecycleManager).removeIfExists("helper-id");
        verify(ec2Service).releaseNetworkInterfaceFromService("us-east-1", "eni-1");
        verify(ec2Service).deleteNetworkInterface("us-east-1", "eni-1");
    }

    @Test
    void nativeAttachmentFailureKeepsItsCauseAndReleasesTheUnstartedTask() {
        protectedTaskNetwork();
        IllegalStateException denied = new IllegalStateException("Native subnet attachment failed");
        when(vpcNetworks.attach("000000000000", "us-east-1", "vpc-1", "subnet-1", "helper-id", "10.0.0.10", false))
                .thenThrow(denied);

        assertSame(denied, assertThrows(IllegalStateException.class,
                () -> manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1")));

        verify(firewallManager, never()).register(any(), any(), any());
        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
        verify(lifecycleManager).removeIfExists("helper-id");
        verify(ec2Service).deleteNetworkInterface("us-east-1", "eni-1");
    }

    @Test
    void legacyVpcModeKeepsTheTransportAddressWithoutClaimingANativeAttachment() {
        protectedTaskNetwork();

        manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        ArgumentCaptor<SecurityGroupNftCompiler.Endpoint> endpoint =
                ArgumentCaptor.forClass(SecurityGroupNftCompiler.Endpoint.class);
        verify(firewallManager).register(endpoint.capture(), eq("helper-id"), any());
        assertEquals("172.20.0.5", endpoint.getValue().transportAddress());
        assertEquals(Set.of(), endpoint.getValue().additionalTransportAddresses());
        verify(builder).withNetworkMode("container:helper-id");
    }

    @Test
    void aSecurityGroupMayNameAPrefixListWhoseShareHasEnded() {
        SecurityGroup group = protectedTaskNetwork(false);
        EndedShareFixture.nameTheList(ec2Service, "000000000000", "us-east-1", group);

        manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        verify(firewallManager).register(any(), eq("helper-id"), eq(EndedShareFixture.RANGES));
        verify(lifecycleManager).createAndStartEphemeral(any(), any());
    }

    @Test
    void operatorHostsEntriesGoOnTheNamespaceItsContainersRead() {
        // In container network mode Docker takes no hosts entries on the workload itself.
        when(config.services().ecs().dockerFlags())
                .thenReturn(Optional.of("--add-host host.docker.internal:10.9.0.2"));
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(firewallManager.enabled()).thenReturn(true);
        when(firewallManager.createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of())))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper-id", "10.0.0.5"));
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setVpcId("vpc-1");
        eni.setPrivateIpAddress("10.0.0.10");
        eni.setGroups(List.of(new GroupIdentifier("sg-1", "default")));
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);
        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-1");
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any())).thenReturn(List.of(sg));

        manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        verify(firewallManager).createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                eq(List.of("host.docker.internal:10.9.0.2")), eq(true), eq(List.of()), eq(List.of()));
    }

    @Test
    void awsvpcTaskWithFirewallJoinsHelperNamespaceAndSkipsHostPorts() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(firewallManager.enabled()).thenReturn(true);
        when(firewallManager.createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of())))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper-id", "10.0.0.5"));

        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setVpcId("vpc-1");
        eni.setPrivateIpAddress("10.0.0.10");
        eni.setGroups(List.of(new GroupIdentifier("sg-1", "default")));
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);

        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-1");
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any()))
                .thenReturn(List.of(sg));

        EcsTaskHandle handle = manager.startTask(awsvpcTaskWithoutEni(), taskDef(null, container("app", 80)),
                List.of(), "us-east-1");

        verify(builder).withNetworkMode("container:helper-id");
        verify(builder).withLabels(Map.of("io.floci.security-group.workload", "true"));
        verify(builder, never()).withPortBinding(anyInt(), anyInt());
        verify(builder, never()).withDynamicPort(anyInt());
        verify(builder, never()).withExposedPort(anyInt());
        // Port bindings come off the helper, whose namespace holds them; the workload container
        // shares that namespace and publishes none, and is inspected only for its launch clock.
        verify(dockerClient).inspectContainerCmd("helper-id");
        verify(dockerClient, times(1)).inspectContainerCmd("docker-id");
        verify(firewallManager).register(any(), eq("helper-id"), any());
        // The task's containers read the helper's hosts file: no entry ECS would not add. IPv6 stays on with no
        // IPv6 ENI address, so eth0 keeps the link-local address an ECS task has.
        verify(firewallManager).createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), eq(true), eq(List.of()), eq(List.of()));
        assertEquals("eni-1", handle.getNetworkInterfaceId());
        assertEquals("us-east-1", handle.getRegion());
    }

    @Test
    void disabledFirewallDoesNotJoinNamespace() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(firewallManager.enabled()).thenReturn(false);

        manager.startTask(awsvpcTaskWithoutEni(), taskDef(null, container("app", 80)),
                List.of(), "us-east-1");

        verify(builder, never()).withNetworkMode(anyString());
        verify(builder, never()).withLabels(Map.of("io.floci.security-group.workload", "true"));
        verify(ec2Service, never()).createNetworkInterface(any(), any(), any(), any(), any(), any(), any());
        verify(builder).withPortBinding(80, 0, "127.0.0.1");
    }

    // Catches: a privileged container launched into a namespace whose firewall it could change, as Docker drops none
    // of its capabilities, though the operator allows privileged containers.
    @Test
    void aPrivilegedContainerIsRefusedWhereItsTasksSecurityGroupsAreEnforced() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(config.services().ecs().allowPrivilegedContainers()).thenReturn(true);
        protectedTaskNetwork();
        ContainerDefinition privileged = container("app", 80);
        privileged.setPrivileged(true);
        TaskDefinition definition = taskDef(null, container("sidecar", 0), privileged);

        AwsException refused = assertThrows(AwsException.class,
                () -> manager.refusePrivilegedUnlessAllowed(definition));
        assertThrows(AwsException.class,
                () -> manager.startTask(awsvpcTaskWithoutEni(), definition, List.of(), "us-east-1"));

        assertTrue(refused.getMessage().contains("Container app is privileged")
                && refused.getMessage().contains("security groups cannot bind a privileged container")
                && refused.getMessage().contains("FLOCI_NETWORK_SECURITY_GROUP_ENFORCEMENT_ENABLED"),
                refused.getMessage());
        verify(ec2Service, never()).createNetworkInterface(any(), any(), any(), any(), any(), any(), any());
        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
        verify(builder, never()).withPrivileged(true);
    }

    // Catches: the operator's --privileged applied to every container of a task whose security groups are enforced.
    @Test
    void theOperatorsPrivilegedFlagIsRefusedWhereATasksSecurityGroupsAreEnforced() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(config.services().ecs().dockerFlags()).thenReturn(Optional.of("--privileged"));
        protectedTaskNetwork();

        AwsException refused = assertThrows(AwsException.class, () -> manager.startTask(awsvpcTaskWithoutEni(),
                taskDef(null, container("app", 80)), List.of(), "us-east-1"));

        assertTrue(refused.getMessage().contains("FLOCI_SERVICES_ECS_DOCKER_FLAGS carries --privileged")
                && refused.getMessage().contains("security groups cannot bind a privileged container"),
                refused.getMessage());
        verify(ec2Service, never()).createNetworkInterface(any(), any(), any(), any(), any(), any(), any());
        verify(lifecycleManager, never()).createAndStartEphemeral(any(), any());
    }

    // Control: without security-group enforcement, or outside awsvpc, a privileged container still runs as before.
    @Test
    void aPrivilegedContainerStillRunsWhereNoSecurityGroupIsEnforced() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(config.services().ecs().allowPrivilegedContainers()).thenReturn(true);
        when(config.services().ecs().dockerFlags()).thenReturn(Optional.of("--privileged"));
        ContainerDefinition privileged = container("app", 80);
        privileged.setPrivileged(true);
        TaskDefinition bridge = taskDef(null, privileged);
        bridge.setNetworkMode(NetworkMode.bridge);

        when(firewallManager.enabled()).thenReturn(false);
        manager.startTask(awsvpcTaskWithoutEni(), taskDef(null, privileged), List.of(), "us-east-1");
        when(firewallManager.enabled()).thenReturn(true);
        manager.refusePrivilegedUnlessAllowed(bridge);

        verify(builder, atLeastOnce()).withPrivileged(true);
        verify(lifecycleManager).createAndStartEphemeral(any(), any());
    }

    @Test
    void stopTaskUnregistersEniAndReleasingTheTaskNetworkDeletesIt() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(firewallManager.enabled()).thenReturn(true);
        when(firewallManager.createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of())))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper-id", "10.0.0.5"));

        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setVpcId("vpc-1");
        eni.setPrivateIpAddress("10.0.0.10");
        eni.setGroups(List.of(new GroupIdentifier("sg-1", "default")));
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);
        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-1");
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any()))
                .thenReturn(List.of(sg));

        DockerClient stopClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient, dockerClient, stopClient);

        EcsTask task = awsvpcTaskWithoutEni();
        EcsTaskHandle handle = manager.startTask(task, taskDef(null, container("app", 0)),
                List.of(), "us-east-1");
        manager.stopTaskAndCollectExitCodes(handle);

        // Stopping the containers tears down their firewall registration, but the ENI belongs to
        // the task: it lives until the task itself is released.
        verify(firewallManager, atLeastOnce()).unregister("eni-1");
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());

        // The task's captured cleanup runs in a real firewall manager; EC2's captured release is the mock's.
        SecurityGroupFirewallManager cleanupOwner = SecurityGroupDnsFixture.rawManager(mock(DockerClient.class),
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class), mock(EmulatorConfig.class),
                mock(EmbeddedDnsServer.class));
        when(ec2Service.captureNetworkInterfaceCleanupForService(task, "us-east-1", "eni-1"))
                .thenReturn(() -> {
                    ec2Service.releaseNetworkInterfaceFromService("us-east-1", "eni-1");
                    ec2Service.deleteNetworkInterface("us-east-1", "eni-1");
                });
        doAnswer(invocation -> {
            cleanupOwner.runOwnerCleanup(invocation.getArgument(0), invocation.getArgument(1),
                    invocation.getArgument(2), invocation.getArgument(3));
            return null;
        }).when(firewallManager).runOwnerCleanup(eq(task), eq("eni-1"), any(), any());
        manager.releaseTaskNetwork(task, "us-east-1");
        verify(ec2Service).deleteNetworkInterface("us-east-1", "eni-1");
        assertEquals("DELETED", task.getAttachmentStatus());
    }

    @Test
    void policyRetirementCanStillWriteToTheHelperNamespace() {
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", Map.of(), Map.of(), null, "eni-1", "us-east-1");
        AtomicBoolean helperExists = new AtomicBoolean(true);
        doAnswer(invocation -> {
            helperExists.set(false);
            return null;
        }).when(firewallManager).removeNamespaceStrict("eni-1");
        doAnswer(invocation -> {
            assertTrue(helperExists.get(), "Policy retirement needs the helper until its writers finish");
            return null;
        }).when(firewallManager).unregister("eni-1");

        assertTrue(manager.stopTaskAndCollectExitCodes(handle).isEmpty());

        assertFalse(helperExists.get());
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());
    }

    @Test
    void failedPolicyRetirementKeepsTheNamespaceForRetry() {
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", Map.of(), Map.of(), null, "eni-1", "us-east-1");
        doThrow(new IllegalStateException("Policy writer not drained")).doNothing()
                .when(firewallManager).unregister("eni-1");

        assertThrows(IllegalStateException.class, () -> manager.stopTaskAndCollectExitCodes(handle));
        verify(firewallManager, never()).removeNamespaceStrict("eni-1");
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());

        assertTrue(manager.stopTaskAndCollectExitCodes(handle).isEmpty());

        verify(firewallManager).removeNamespaceStrict("eni-1");
    }

    @Test
    void reconcilerPolicyRetirementCanStillWriteToTheHelperNamespace() {
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", Map.of(), Map.of(), null, "eni-1", "us-east-1");
        AtomicBoolean helperExists = new AtomicBoolean(true);
        doAnswer(invocation -> {
            helperExists.set(false);
            return null;
        }).when(firewallManager).removeNamespaceStrict("eni-1");
        doAnswer(invocation -> {
            assertTrue(helperExists.get(), "Policy retirement needs the helper until its writers finish");
            return null;
        }).when(firewallManager).unregister("eni-1");

        manager.cleanupStoppedTask(handle);

        assertFalse(helperExists.get());
        assertFalse(handle.isNamespaceHelperPending());
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());
    }

    @Test
    void reconcilerFailedPolicyRetirementRetainsCleanupForRetry() {
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", Map.of(), Map.of(), null, "eni-1", "us-east-1");
        doThrow(new IllegalStateException("Policy writer not drained")).doNothing()
                .when(firewallManager).unregister("eni-1");

        manager.cleanupStoppedTask(handle);

        assertTrue(handle.isNamespaceHelperPending());
        verify(firewallManager, never()).removeNamespaceStrict("eni-1");
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());

        manager.cleanupStoppedTask(handle);

        assertFalse(handle.isNamespaceHelperPending());
        verify(firewallManager).removeNamespaceStrict("eni-1");
        verify(firewallManager, times(2)).unregister("eni-1");
    }

    @Test
    void reconcilerFailedHelperRemovalRetainsCleanupForRetry() {
        EcsTaskHandle handle = new EcsTaskHandle("task-arn", Map.of(), Map.of(), null, "eni-1", "us-east-1");
        doThrow(new IllegalStateException("Helper still running")).doNothing()
                .when(firewallManager).removeNamespaceStrict("eni-1");

        manager.cleanupStoppedTask(handle);

        assertTrue(handle.isNamespaceHelperPending());
        verify(ec2Service, never()).deleteNetworkInterface(any(), any());

        manager.cleanupStoppedTask(handle);

        assertFalse(handle.isNamespaceHelperPending());
        verify(firewallManager, times(2)).removeNamespaceStrict("eni-1");
        verify(firewallManager, times(2)).unregister("eni-1");
    }

    @Test
    void firelensRouterAndAppBothJoinTheHelperNamespace() {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        when(firewallManager.enabled()).thenReturn(true);
        when(firewallManager.createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of())))
                .thenReturn(new SecurityGroupFirewallManager.Namespace("helper-id", "10.0.0.5"));

        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setVpcId("vpc-1");
        eni.setPrivateIpAddress("10.0.0.10");
        eni.setGroups(List.of(new GroupIdentifier("sg-1", "default")));
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);
        SecurityGroup sg = new SecurityGroup();
        sg.setGroupId("sg-1");
        when(ec2Service.describeSecurityGroups(any(), eq(List.of("sg-1")), any(), any()))
                .thenReturn(List.of(sg));

        when(lifecycleManager.create(any(), any())).thenReturn("router-id");
        when(lifecycleManager.startCreated(anyString(), any()))
                .thenReturn(new ContainerInfo("router-id", Map.of()));
        InspectVolumeCmd inspectVolumeCmd = mock(InspectVolumeCmd.class);
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(dockerClient.inspectVolumeCmd(anyString())).thenReturn(inspectVolumeCmd);
        when(inspectVolumeCmd.exec()).thenReturn(volume);
        when(volume.getMountpoint()).thenReturn("/var/lib/docker/volumes/floci-ecs-firelens-abc123/_data");
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("router-id")).thenReturn(copyCmd);

        ContainerDefinition router = new ContainerDefinition();
        router.setName("log_router");
        router.setImage("amazon/aws-for-fluent-bit:stable");
        router.setFirelensConfiguration(new FirelensConfiguration(
                "fluentbit", Map.of()));
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:latest");
        app.setLogConfiguration(new LogConfiguration(
                "awsfirelens", Map.of("Name", "cloudwatch"), null));

        TaskDefinition taskDef = new TaskDefinition();
        taskDef.setFamily("firelens-family");
        taskDef.setRevision(1);
        taskDef.setNetworkMode(NetworkMode.awsvpc);
        taskDef.setContainerDefinitions(List.of(app, router));

        manager.startTask(awsvpcTaskWithoutEni(), taskDef, List.of(), "us-east-1");

        verify(builder, times(2)).withNetworkMode("container:helper-id");
        verify(builder, times(2)).withLabels(Map.of("io.floci.security-group.workload", "true"));

        verify(firewallManager).createNamespace(eq("ecs"), eq("abc123"), any(), any(), any(), any(), any(), any(),
                any(), anyBoolean(), any(), eq(List.of()));
        verify(lifecycleManager).create(any(), any());
        verify(lifecycleManager).startCreated(eq("router-id"), any());
        verify(lifecycleManager).createAndStartEphemeral(any(), any());
    }

    // Catches: a task in a VPC taken for one in none, which every VPC's private listeners admit.
    @Test
    void anAwsvpcTasksContainersSayWhichVpcItsInterfaceIsIn() {
        protectedTaskNetwork();
        Subnet subnet = new Subnet();
        subnet.setVpcId("vpc-1");
        when(ec2Service.describeSubnets("us-east-1", List.of("subnet-1"), Map.of())).thenReturn(List.of(subnet));
        manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1");
        verify(builder).inVpc(new VpcNetworkOwner("000000000000", "us-east-1", "vpc-1"));
        verify(builder, never()).inNoVpc();
    }

    @Test
    void anAwsvpcTaskWhoseVpcCannotBeToldSaysSo() {
        protectedTaskNetwork();
        NetworkInterface eni = new NetworkInterface();
        eni.setNetworkInterfaceId("eni-1");
        eni.setSubnetId("subnet-1");
        eni.setPrivateIpAddress("10.0.0.10");
        when(ec2Service.createNetworkInterface(any(), eq("subnet-1"), any(), any(), any(), any(), any()))
                .thenReturn(eni);

        manager.startTask(awsvpcTaskWithoutEni(), awsvpcTaskDef(List.of()), List.of(), "us-east-1");

        verify(builder).inVpc(VpcNetworkOwner.UNKNOWN);
        verify(builder, never()).inNoVpc();
    }

    private static TaskDefinition awsvpcTaskDef(List<PortMapping> ports) {
        ContainerDefinition app = new ContainerDefinition();
        app.setName("app");
        app.setImage("app:latest");
        app.setPortMappings(ports);
        TaskDefinition taskDef = new TaskDefinition();
        taskDef.setFamily("test-family");
        taskDef.setNetworkMode(NetworkMode.awsvpc);
        taskDef.setContainerDefinitions(List.of(app));
        return taskDef;
    }

}
