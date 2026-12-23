package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerConfig;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GuestAgentExecTest {

    @Test
    void aGuestVmContainersCommandRunsThroughItsGuestAgentClient() {
        DockerClient docker = docker(Map.of(GuestAgentExec.LABEL, GuestAgentExec.QEMU_GUEST_AGENT));
        String[] command = {"ctr", "--namespace", "k8s.io", "tasks", "list"};

        assertTrue(GuestAgentExec.addressesGuest(docker, "vm"));
        assertArrayEquals(new String[]{GuestAgentExec.CLIENT, "--timeout", "25", "--",
                "ctr", "--namespace", "k8s.io", "tasks", "list"}, GuestAgentExec.forWorker(docker, "vm", command, 25));
    }

    @Test
    void aContainerWorkersCommandRunsAsItIs() {
        String[] command = {"sh", "-ec", "true"};
        for (Map<String, String> labels : List.<Map<String, String>>of(Map.of(), Map.of(GuestAgentExec.LABEL, "other"))) {
            DockerClient docker = docker(labels);
            assertFalse(GuestAgentExec.addressesGuest(docker, "vm"));
            assertSame(command, GuestAgentExec.forWorker(docker, "vm", command, 25));
        }
        assertFalse(GuestAgentExec.addressesGuest(docker(null), "vm"));
    }

    @Test
    void aGuestCommandNeedsAProgramAndATimeout() {
        assertThrows(IllegalArgumentException.class, () -> GuestAgentExec.inGuest(new String[0], 25));
        assertThrows(IllegalArgumentException.class, () -> GuestAgentExec.inGuest(new String[]{"true"}, 0));
    }

    private static DockerClient docker(Map<String, String> labels) {
        DockerClient docker = mock(DockerClient.class);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse response = mock(InspectContainerResponse.class);
        ContainerConfig config = mock(ContainerConfig.class);
        when(docker.inspectContainerCmd("vm")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(response);
        when(response.getConfig()).thenReturn(config);
        when(config.getLabels()).thenReturn(labels);
        return docker;
    }
}
