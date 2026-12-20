package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CurrentContainerNetworkResolverTest {

    @Test
    void resolveContainerAddresses_givesFlocisAddressOnEveryNetworkItIsOn() {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("floci_default", network("172.19.0.2"));
        networks.put("rds-net", network("172.30.0.5"));
        networks.put("host", network(""));
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(client.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        assertEquals(Map.of("floci_default", "172.19.0.2", "rds-net", "172.30.0.5"),
                resolver.resolveContainerAddresses());
        networks.remove("rds-net");
        networks.put("floci-vpc-1", network("10.200.0.2"));
        assertEquals(Map.of("floci_default", "172.19.0.2", "floci-vpc-1", "10.200.0.2"),
                resolver.resolveContainerAddresses());
    }

    @Test
    void resolveContainerAddresses_failsWhenDockerCannotInspectFlocisContainer() {
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        when(client.inspectContainerCmd("floci-container")).thenReturn(command);
        RuntimeException unreachable = new RuntimeException("Docker is unreachable");
        when(command.exec()).thenThrow(unreachable);
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        IllegalStateException failure = assertThrows(IllegalStateException.class, resolver::resolveContainerAddresses);
        assertSame(unreachable, failure.getCause());
    }

    @Test
    void membershipChanged_runsEachListenerUntilItIsRemoved() {
        CurrentContainerNetworkResolver resolver =
                new CurrentContainerNetworkResolver(mock(DockerClient.class), mock(ContainerDetector.class));
        AtomicInteger calls = new AtomicInteger();
        Runnable failing = () -> {
            throw new IllegalStateException("listener failed");
        };
        Runnable counting = calls::incrementAndGet;
        resolver.onMembershipChange(failing);
        resolver.onMembershipChange(counting);

        resolver.membershipChanged();
        resolver.removeMembershipListener(counting);
        resolver.membershipChanged();

        assertEquals(1, calls.get(), "a failing listener does not keep the next from running");
    }

    @ParameterizedTest
    @ValueSource(strings = {"services-network", "services-network-id"})
    void configuredNetworkWinsOverFirstAttachedNetwork(String selection) {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of(selection));
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> attached = networks(
                "egress-network", "172.25.0.2", "services-network", "172.26.0.2");
        when(attached.get("services-network").getNetworkID()).thenReturn("services-network-id");
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(attached);
        when(inspect.getHostConfig().getNetworkMode()).thenReturn("egress-network");
        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, detector, config);

        assertEquals(Optional.of("services-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.26.0.2"), resolver.resolveContainerIp());
        verify(command, times(1)).exec();
    }

    @ParameterizedTest
    @ValueSource(strings = {"services-network", "services-network-id", "bridge", "default"})
    void creationNetworkRemainsSelectedAfterVpcAttachment(String selection) {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        String networkName = "bridge".equals(selection) || "default".equals(selection) ? "bridge" : "services-network";
        Map<String, ContainerNetwork> attached = networks(
                "managed-vpc-network", "10.86.0.2", networkName, "172.26.0.2");
        when(attached.get(networkName).getNetworkID()).thenReturn("services-network-id");
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(attached);
        when(inspect.getHostConfig().getNetworkMode()).thenReturn(selection);
        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, detector);

        assertEquals(Optional.of(networkName), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.26.0.2"), resolver.resolveContainerIp());
        verify(command, times(1)).exec();
    }

    @Test
    void missingConfiguredNetworkDoesNotSelectAnotherAttachment() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("missing-network"));
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        Map<String, ContainerNetwork> attached =
                networks("egress-network", "172.25.0.2", "other-network", "172.26.0.2");
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(attached);
        CurrentContainerNetworkResolver resolver =
                new TestResolver(dockerClient, detector, config);

        assertTrue(resolver.resolveContainerIp().isEmpty());
        assertTrue(resolver.resolveNetworkName().isEmpty());
    }

    @Test
    void aFailedInspectionIsNotKept() {
        DockerClient dockerClient = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.docker().network()).thenReturn(Optional.of("services-network"));
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        Map<String, ContainerNetwork> attached = networks(
                "egress-network", "172.25.0.2", "services-network", "172.26.0.2");
        when(dockerClient.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenThrow(new RuntimeException("Docker is unreachable")).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(attached);
        CurrentContainerNetworkResolver resolver = new TestResolver(dockerClient, detector, config);

        assertTrue(resolver.resolveNetworkName().isEmpty());
        assertEquals(Optional.of("services-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.26.0.2"), resolver.resolveContainerIp());
        verify(command, times(2)).exec();
    }

    @Test
    void resolveListenerAddresses_leavesOutTheBackendNetworksByNameAndById() {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("floci_default", network("172.19.0.2"));
        networks.put("floci-aws-backend-dsql", network("172.31.0.2"));
        ContainerNetwork renamed = network("172.32.0.2");
        when(renamed.getNetworkID()).thenReturn("backend-cache-id");
        networks.put("renamed-backend", renamed);
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        attached(client, networks, "floci_default");
        ListNetworksCmd list = backendNetworks(client, backend("floci-aws-backend-dsql", "backend-dsql-id"),
                backend("floci-aws-backend-elasticache", "backend-cache-id"));
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        assertEquals(Map.of("floci_default", "172.19.0.2"), resolver.resolveListenerAddresses());
        assertEquals(3, resolver.resolveContainerAddresses().size(), "every address, for callers that are not listeners");
        verify(list).withFilter("label", List.of(ContainerStorageHelper.COMPONENT_LABEL + "=" + BackendNetworks.COMPONENT));
    }

    @Test
    void resolveListenerAddresses_failsWhenTheBackendNetworksCannotBeListed() {
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        attached(client, networks("floci_default", "172.19.0.2", "floci-aws-backend-dsql", "172.31.0.2"),
                "floci_default");
        RuntimeException unreachable = new RuntimeException("Docker is unreachable");
        when(client.listNetworksCmd()).thenThrow(unreachable);
        CurrentContainerNetworkResolver resolver = new TestResolver(client, detector);

        IllegalStateException failure = assertThrows(IllegalStateException.class, resolver::resolveListenerAddresses);
        assertSame(unreachable, failure.getCause());
    }

    @Test
    void aBackendNetworkIsNeverTheNetworkSpawnedContainersAreGivenWhenTheCreationNetworkIsGone() {
        DockerClient client = mock(DockerClient.class);
        ContainerDetector detector = mock(ContainerDetector.class);
        when(detector.isRunningInContainer()).thenReturn(true);
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("floci-aws-backend-dsql", network("172.31.0.2"));
        networks.put("zeta-network", network("172.26.0.2"));
        networks.put("alpha-network", network("172.25.0.2"));
        attached(client, networks, "removed-network");
        backendNetworks(client, backend("floci-aws-backend-dsql", "backend-dsql-id"));
        TestResolver resolver = new TestResolver(client, detector);
        resolver.core = "floci-aws-backend-dsql";

        assertEquals(Optional.of("alpha-network"), resolver.resolveNetworkName());
        assertEquals(Optional.of("172.25.0.2"), resolver.resolveContainerIp());
    }

    private static void attached(DockerClient client, Map<String, ContainerNetwork> networks, String creationNetwork) {
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse inspect = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(client.inspectContainerCmd("floci-container")).thenReturn(command);
        when(command.exec()).thenReturn(inspect);
        when(inspect.getNetworkSettings().getNetworks()).thenReturn(networks);
        when(inspect.getHostConfig().getNetworkMode()).thenReturn(creationNetwork);
    }

    private static ListNetworksCmd backendNetworks(DockerClient client, Network... networks) {
        ListNetworksCmd list = mock(ListNetworksCmd.class, RETURNS_SELF);
        when(list.exec()).thenReturn(List.of(networks));
        when(client.listNetworksCmd()).thenReturn(list);
        return list;
    }

    private static Network backend(String name, String id) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getId()).thenReturn(id);
        return network;
    }

    private static Map<String, ContainerNetwork> networks(String firstName, String firstIp,
                                                          String secondName, String secondIp) {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put(firstName, network(firstIp));
        networks.put(secondName, network(secondIp));
        return networks;
    }

    private static ContainerNetwork network(String address) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(address);
        return network;
    }

    private static class TestResolver extends CurrentContainerNetworkResolver {
        private String core;

        TestResolver(DockerClient client, ContainerDetector detector) {
            super(client, detector);
        }

        TestResolver(DockerClient client, ContainerDetector detector, EmulatorConfig config) {
            super(client, detector, config);
        }

        @Override
        protected String currentContainerId() {
            return "floci-container";
        }

        @Override
        protected Optional<String> coreNetworkName() {
            return core != null ? Optional.of(core) : super.coreNetworkName();
        }
    }
}
