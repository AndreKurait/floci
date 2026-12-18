package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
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
    }
}
