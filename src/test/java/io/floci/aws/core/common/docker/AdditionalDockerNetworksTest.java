package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Network;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdditionalDockerNetworksTest {

    private final DockerClient docker = mock(DockerClient.class);
    private final ConnectToNetworkCmd connect = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
    private final Map<String, Network> networks = new HashMap<>();

    @BeforeEach
    void setUp() {
        InspectContainerCmd command = mock(InspectContainerCmd.class);
        InspectContainerResponse container = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(docker.inspectContainerCmd("function-id")).thenReturn(command);
        when(command.exec()).thenReturn(container);
        when(container.getConfig().getLabels()).thenReturn(Map.of("io.floci.service", "lambda"));
        ContainerNetwork primary = endpoint("primary-id");
        when(container.getNetworkSettings().getNetworks()).thenReturn(Map.of("primary", primary));
        when(docker.inspectNetworkCmd()).thenAnswer(call -> {
            InspectNetworkCmd inspect = mock(InspectNetworkCmd.class);
            String[] requested = new String[1];
            when(inspect.withNetworkId(anyString())).thenAnswer(named -> {
                requested[0] = named.getArgument(0);
                return inspect;
            });
            when(inspect.exec()).thenAnswer(run -> networks.get(requested[0]));
            return inspect;
        });
        when(docker.connectToNetworkCmd()).thenReturn(connect);
        network("extra-network", Map.of());
        network("adnt-backend-dsql", Map.of(ContainerStorageHelper.COMPONENT_LABEL, BackendNetworks.COMPONENT,
                ContainerStorageHelper.SERVICE_LABEL, "dsql"));
    }

    @Test
    void aFunctionJoinsAnOrdinaryFurtherNetwork() {
        AdditionalDockerNetworks.attach(docker, "function-id", List.of("extra-network"));

        verify(connect).withNetworkId("extra-network-id");
        verify(connect).exec();
    }

    @Test
    void aFunctionIsRefusedABackendNetworkBeforeJoiningAnyNetwork() {
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> AdditionalDockerNetworks.attach(docker, "function-id",
                        List.of("extra-network", "adnt-backend-dsql")));

        assertTrue(refusal.getMessage().contains("adnt-backend-dsql"), refusal.getMessage());
        verify(connect, never()).exec();
    }

    private void network(String name, Map<String, String> labels) {
        Network network = mock(Network.class);
        when(network.getName()).thenReturn(name);
        when(network.getId()).thenReturn(name + "-id");
        when(network.getLabels()).thenReturn(labels);
        networks.put(name, network);
    }

    private static ContainerNetwork endpoint(String id) {
        ContainerNetwork endpoint = mock(ContainerNetwork.class);
        when(endpoint.getNetworkID()).thenReturn(id);
        return endpoint;
    }
}
