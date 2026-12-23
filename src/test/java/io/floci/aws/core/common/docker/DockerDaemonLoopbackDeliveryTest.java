package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.model.Info;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Which daemons deliver a container's connection to this host through loopback rather than from its own address. */
class DockerDaemonLoopbackDeliveryTest {

    @Test
    void dockerDesktopDelivers() {
        assertTrue(DockerDaemon.deliversThroughLoopback(daemon("Docker Desktop", List.of("name=seccomp,profile=builtin"))));
    }

    @Test
    void aRootlessEngineDelivers() {
        assertTrue(DockerDaemon.deliversThroughLoopback(daemon("Ubuntu 24.04 LTS",
                List.of("name=seccomp,profile=builtin", "name=rootless", "name=cgroupns"))));
    }

    @Test
    void aRootfulEngineOnLinuxDoesNot() {
        assertFalse(DockerDaemon.deliversThroughLoopback(daemon("Ubuntu 24.04 LTS",
                List.of("name=seccomp,profile=builtin", "name=cgroupns"))));
    }

    /** A daemon that cannot be asked is taken as one that does not, so loopback is not added to a pin. */
    @Test
    void aDaemonThatCannotBeAskedDoesNot() {
        DockerClient docker = mock(DockerClient.class);
        when(docker.infoCmd()).thenThrow(new IllegalStateException("unreachable"));

        assertFalse(DockerDaemon.deliversThroughLoopback(docker));
    }

    private static DockerClient daemon(String operatingSystem, List<String> securityOptions) {
        DockerClient docker = mock(DockerClient.class);
        InfoCmd info = mock(InfoCmd.class);
        Info response = mock(Info.class);
        when(docker.infoCmd()).thenReturn(info);
        when(info.exec()).thenReturn(response);
        when(response.getOperatingSystem()).thenReturn(operatingSystem);
        when(response.getSecurityOptions()).thenReturn(securityOptions);
        return docker;
    }
}
