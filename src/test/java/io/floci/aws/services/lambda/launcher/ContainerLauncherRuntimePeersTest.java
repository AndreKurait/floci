package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.NetworkSettings;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The addresses a Lambda container's runtime connects to its Runtime API from, which its server is pinned to. */
class ContainerLauncherRuntimePeersTest {

    private final DockerClient docker = mock(DockerClient.class);

    @Test
    void aContainersAddressesOnEachOfItsNetworks() {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        networks.put("floci_default", network("172.18.0.5", null));
        networks.put("vpc-net", network("10.0.1.7", "fd00::7"));
        container("lambda", "bridge", networks);

        assertEquals(List.of("172.18.0.5", "10.0.1.7", "fd00::7"),
                ContainerLauncher.runtimePeers(docker, "lambda", false));
    }

    /** A VPC function shares its helper's namespace and connects from the helper's addresses. */
    @Test
    void aContainerInAnotherContainersNamespaceConnectsFromThatOnesAddresses() {
        container("lambda", "container:helper", Map.of());
        container("helper", "vpc-net", Map.of("vpc-net", network("10.0.1.9", null)));

        assertEquals(List.of("10.0.1.9"), ContainerLauncher.runtimePeers(docker, "lambda", false));
    }

    @Test
    void aContainerOnTheHostsNetworkConnectsFromLoopback() {
        container("lambda", "host", Map.of());

        assertEquals(List.of("127.0.0.1", "::1"), ContainerLauncher.runtimePeers(docker, "lambda", false));
    }

    /**
     * Docker Desktop's host proxy and a rootless engine's network deliver a container's connection to a natively
     * running Floci from loopback.
     */
    @Test
    void aDaemonThatDeliversThroughLoopbackAlsoAdmitsLoopback() {
        container("lambda", "bridge", Map.of("bridge", network("172.17.0.4", null)));

        assertEquals(List.of("172.17.0.4", "127.0.0.1", "::1"), ContainerLauncher.runtimePeers(docker, "lambda", true));
    }

    /** No address to pin is an error, which the launcher answers with loopback alone, never every address. */
    @Test
    void aContainerWithNoAddressCannotBePinned() {
        container("lambda", "bridge", Map.of("bridge", network(null, null)));

        assertThrows(IllegalStateException.class, () -> ContainerLauncher.runtimePeers(docker, "lambda", false));
    }

    /** A network endpoint with these addresses, as Docker reports a running container's. */
    private static ContainerNetwork network(String ipv4, String ipv6) {
        ContainerNetwork network = mock(ContainerNetwork.class);
        when(network.getIpAddress()).thenReturn(ipv4);
        when(network.getGlobalIPv6Address()).thenReturn(ipv6);
        return network;
    }

    private void container(String id, String networkMode, Map<String, ContainerNetwork> networks) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        NetworkSettings settings = mock(NetworkSettings.class);
        when(docker.inspectContainerCmd(id)).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(new HostConfig().withNetworkMode(networkMode));
        when(response.getNetworkSettings()).thenReturn(settings);
        when(settings.getNetworks()).thenReturn(networks);
    }
}
