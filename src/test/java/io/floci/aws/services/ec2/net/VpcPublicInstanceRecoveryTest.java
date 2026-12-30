package io.floci.aws.services.ec2.net;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkCmd;
import com.github.dockerjava.api.command.CreateNetworkResponse;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.ListedContainers;
import io.floci.aws.services.ec2.SecurityGroupNftCompiler;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.NetworkInterfaceListResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VpcPublicInstanceRecoveryTest {
    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String PUBLIC_IP = "172.18.0.3";
    private static final String TRANSPORT = "public-transport-id";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private final EmulatorConfig config = StateDirectories.config();
    private final Ec2Service ec2 = mock(Ec2Service.class, RETURNS_DEEP_STUBS);
    private final VpcNetworkManager vpcs = mock(VpcNetworkManager.class);
    private final DockerClient docker = ListedContainers.of(mock(DockerClient.class, RETURNS_DEEP_STUBS));
    private final ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
    private final Map<String, ContainerNetwork> attachments = new LinkedHashMap<>();
    private final SecurityGroupNftCompiler.Endpoint identity = new SecurityGroupNftCompiler.Endpoint(
            ACCOUNT, REGION, "vpc", "eni", "10.0.1.10", "10.0.1.10",
            Set.of("sg"), List.of(), List.of(), false, Set.of("10.0.1.10"));
    private final VpcRoutingManager manager = spy(new VpcRoutingManager(
            config, ec2, vpcs, docker, mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
            JSON, mock(ContainerReachableEndpoint.class)));

    @BeforeEach
    void prepareRetainedNamespace() {
        when(config.network().vpcRouting().enabled()).thenReturn(true);
        when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        when(config.network().securityGroupEnforcement().enabled()).thenReturn(true);
        when(config.services().ec2().awsFaithfulPrivateIp()).thenReturn(true);
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("public-recovery"));
        when(vpcs.enabled()).thenReturn(true);
        NetworkInterface eni = new NetworkInterface();
        eni.setVpcId("vpc");
        eni.setSubnetId("subnet");
        eni.setPrivateIpAddress("10.0.1.10");
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of("eni"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(eni), null));
        when(ec2.describeNatGateways(REGION, List.of(), Map.of())).thenReturn(List.of());
        attachments.put("control", attachment("internal-id", PUBLIC_IP));
        attachments.put("vpc", attachment("vpc-id", "10.0.1.10"));
        when(docker.inspectContainerCmd("helper").exec().getNetworkSettings().getNetworks()).thenReturn(attachments);
        Network internal = mock(Network.class);
        when(internal.getInternal()).thenReturn(true);
        when(docker.inspectNetworkCmd().withNetworkId("internal-id").exec()).thenReturn(internal);
        Network transport = mock(Network.class);
        when(transport.getId()).thenReturn(TRANSPORT);
        String owner = ContainerStorageHelper.ownerIdentity(config);
        when(transport.getLabels()).thenReturn(Map.of(
                ContainerStorageHelper.OWNER_LABEL, owner,
                ContainerStorageHelper.COMPONENT_LABEL, "vpc-public-transport"));
        when(transport.getOptions()).thenReturn(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"));
        String name = ContainerStorageHelper.resourceName(config, "vpc-public-transport", null, "network");
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenReturn(transport);
        when(docker.inspectNetworkCmd().withNetworkId(TRANSPORT).exec()).thenReturn(transport);
        when(docker.connectToNetworkCmd()).thenReturn(connect);
        doAnswer(invocation -> {
            if (attachments.values().stream().anyMatch(network -> TRANSPORT.equals(network.getNetworkID()))) {
                throw new DockerException("endpoint already exists in network", 403);
            }
            attachments.put("public-transport", attachment(TRANSPORT, "172.19.0.3"));
            return null;
        }).when(connect).exec();
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(created.getId()).thenReturn("helper-exec");
        when(create.exec()).thenReturn(created);
        when(docker.execCreateCmd("helper")).thenReturn(create);
        when(docker.inspectExecCmd("helper-exec").exec().getExitCodeLong()).thenReturn(0L);
        when(docker.execStartCmd("helper-exec").exec(any())).thenAnswer(invocation -> {
            ResultCallback.Adapter<Frame> callback = invocation.getArgument(0);
            String output = """
                    [{"ifname":"eth0","addr_info":[{"local":"172.18.0.3"}]},
                     {"ifname":"eth1","addr_info":[{"local":"10.0.1.10"}]},
                     {"ifname":"eth2","addr_info":[{"local":"172.19.0.3"}]}]
                    """;
            callback.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
        doNothing().when(manager).reconcile();
        doNothing().when(manager).routeArrivals();
        manager.register(identity, "helper", List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"public-transport", TRANSPORT})
    void freshManagerReusesTheRetainedTransportByNetworkId(String name) {
        attachments.put(name, attachment(TRANSPORT, "172.19.0.3"));

        assertDoesNotThrow(() -> manager.attachPublicInstance(identity, "helper", PUBLIC_IP));

        verifyNoInteractions(connect);
        verify(manager).routeArrivals();
        verify(manager).reconcile();
    }

    @Test
    void missingTransportConnectsOnceAcrossRepeatedAdmission() {
        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);
        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);

        verify(connect).withNetworkId(TRANSPORT);
        verify(connect).withContainerId("helper");
        verify(connect).exec();
        verify(manager).routeArrivals();
        verify(manager, times(2)).reconcile();
    }

    @Test
    void registeringTheRetainedNamespacePreservesItsPublishedIdentity() {
        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);
        assertEquals(Set.of(PUBLIC_IP), manager.publicInstanceAddresses());
        manager.register(identity, "helper", List.of("172.18.0.1"));
        assertEquals(Set.of(PUBLIC_IP), manager.publicInstanceAddresses());
        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);
        verify(connect, times(1)).exec();
    }

    @Test
    void changedSubnetCannotInheritTheRetainedPublicAttachment() {
        manager.others = repeat -> { }; // the test looks at what the failed pass leaves
        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);
        NetworkInterface changed = new NetworkInterface();
        changed.setVpcId("vpc");
        changed.setSubnetId("different-subnet");
        changed.setPrivateIpAddress("10.0.1.10");
        when(ec2.describeNetworkInterfaces(ACCOUNT, REGION, List.of("eni"), Map.of()))
                .thenReturn(new NetworkInterfaceListResult(List.of(changed), null));

        assertThrows(IllegalStateException.class, () -> manager.register(identity, "helper", List.of()));
        assertEquals(Set.of(PUBLIC_IP), manager.publicInstanceAddresses());
        verify(connect, times(1)).exec();
    }

    @Test
    void forbiddenFreshConnectionStillFails() {
        DockerException denied = new DockerException("permission denied", 403);
        doThrow(denied).when(connect).exec();

        assertSame(denied, assertThrows(DockerException.class,
                () -> manager.attachPublicInstance(identity, "helper", PUBLIC_IP)));

        verify(connect).exec();
        verify(docker, never()).disconnectFromNetworkCmd();
    }

    @Test
    void transportRangeContainingTheInstanceAddressIsRefusedBeforeDockerFailsTheAttachment() {
        // Docker's default pools can hand the transport network a range that holds an address programmed in the
        // helper outside Docker (the default VPC's 172.31.0.0/16 is the practical case); Docker then fails the
        // attachment with an opaque conflicting-route error.
        Network overlapping = mock(Network.class);
        when(overlapping.getId()).thenReturn(TRANSPORT);
        Map<String, String> transportLabels = docker.inspectNetworkCmd().withNetworkId(TRANSPORT).exec().getLabels();
        when(overlapping.getLabels()).thenReturn(transportLabels);
        when(overlapping.getOptions()).thenReturn(Map.of("com.docker.network.bridge.enable_ip_masquerade", "false"));
        when(overlapping.getIpam()).thenReturn(new Network.Ipam()
                .withConfig(new Network.Ipam.Config().withSubnet("10.0.0.0/16")));
        when(docker.inspectNetworkCmd().withNetworkId(TRANSPORT).exec()).thenReturn(overlapping);
        String name = ContainerStorageHelper.resourceName(config, "vpc-public-transport", null, "network");
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenReturn(overlapping);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> manager.attachPublicInstance(identity, "helper", PUBLIC_IP));

        assertTrue(refused.getMessage().contains("10.0.0.0/16") && refused.getMessage().contains("10.0.1.10"),
                refused.getMessage());
        verify(connect, never()).exec();
    }

    @Test
    void aNewTransportNetworkIsCreatedOnAReservedRangeNotLeftToDockersPools() {
        CreateNetworkCmd create = absentTransport(false);

        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);

        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(create).withIpam(ipam.capture());
        assertEquals("198.18.0.0/16", ipam.getValue().getConfig().get(0).getSubnet());
    }

    @Test
    void aNewTransportNetworkCarriesTheLabelsOfEverythingFlociCreates() {
        EmulatorConfig.DockerConfig.LabelEntry extra = mock(EmulatorConfig.DockerConfig.LabelEntry.class);
        when(extra.key()).thenReturn("com.example.run");
        when(extra.value()).thenReturn("nightly");
        when(config.docker().extraLabels()).thenReturn(List.of(extra));
        CreateNetworkCmd create = absentTransport(false);

        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);

        ArgumentCaptor<Map<String, String>> labels = ArgumentCaptor.captor();
        verify(create).withLabels(labels.capture());
        assertTrue(labels.getValue().entrySet().containsAll(Map.of(
                "com.example.run", "nightly",
                "floci_namespace", "public-recovery",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                ContainerStorageHelper.COMPONENT_LABEL, "vpc-public-transport").entrySet()), labels.getValue().toString());
    }

    @Test
    void whenAReservedRangeIsTakenTheNextIsTriedAndDockerChoosesOnlyAsALastResort() {
        CreateNetworkCmd create = absentTransport(true);

        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);

        ArgumentCaptor<Network.Ipam> ipam = ArgumentCaptor.forClass(Network.Ipam.class);
        verify(create, times(2)).withIpam(ipam.capture());
        assertEquals("198.19.0.0/16", ipam.getAllValues().get(1).getConfig().get(0).getSubnet());
    }

    @Test
    void concurrentAdmissionsCreateTheTransportAndConnectTheHelperOnce() throws Exception {
        CreateNetworkCmd create = absentTransport(false);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> admissions = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                admissions.add(pool.submit(() -> {
                    start.await();
                    manager.attachPublicInstance(identity, "helper", PUBLIC_IP);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> admission : admissions) {
                admission.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        verify(create, times(1)).exec();
        verify(connect, times(1)).exec();
    }

    @Test
    void whenBothReservedRangesAreTakenDockerChoosesAndTheAssignedRangeIsInspected() {
        String name = ContainerStorageHelper.resourceName(config, "vpc-public-transport", null, "network");
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenThrow(new NotFoundException("absent"));
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        CreateNetworkResponse created = mock(CreateNetworkResponse.class);
        when(created.getId()).thenReturn(TRANSPORT);
        when(create.exec()).thenThrow(new DockerException("Pool overlaps with other one on this address space", 403))
                .thenThrow(new DockerException("Pool overlaps with other one on this address space", 403))
                .thenReturn(created);
        when(docker.createNetworkCmd()).thenReturn(create);

        manager.attachPublicInstance(identity, "helper", PUBLIC_IP);

        verify(create, times(3)).exec();
        verify(create, times(2)).withIpam(any());
        verify(docker.inspectNetworkCmd(), atLeastOnce()).withNetworkId(TRANSPORT);
    }

    /** No transport network exists yet; creating it answers TRANSPORT, after one pool overlap if {@code overlapFirst}. */
    private CreateNetworkCmd absentTransport(boolean overlapFirst) {
        String name = ContainerStorageHelper.resourceName(config, "vpc-public-transport", null, "network");
        when(docker.inspectNetworkCmd().withNetworkId(name).exec()).thenThrow(new NotFoundException("absent"));
        CreateNetworkCmd create = mock(CreateNetworkCmd.class, RETURNS_SELF);
        CreateNetworkResponse created = mock(CreateNetworkResponse.class);
        when(created.getId()).thenReturn(TRANSPORT);
        if (overlapFirst) {
            when(create.exec()).thenThrow(new DockerException("Pool overlaps with other one on this address space", 403))
                    .thenReturn(created);
        } else {
            when(create.exec()).thenReturn(created);
        }
        when(docker.createNetworkCmd()).thenReturn(create);
        return create;
    }

    private static ContainerNetwork attachment(String id, String address) {
        return JSON.convertValue(Map.of("NetworkID", id, "IPAddress", address), ContainerNetwork.class);
    }
}
