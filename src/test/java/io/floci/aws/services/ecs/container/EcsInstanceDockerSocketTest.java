package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;
import io.floci.aws.core.common.docker.DockerHostResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The relay behind an EC2 instance's Docker socket: it is there while the socket is open, and nothing of it afterwards. */
class EcsInstanceDockerSocketTest {

    private static final Map<String, String> LABELS = Map.of("owner", "me");

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final ContainerCredentialsEndpoint server = mock(ContainerCredentialsEndpoint.class);
    private final EcsInstanceDockerView view = mock(EcsInstanceDockerView.class);
    private final EcsInstanceDockerSocket sockets = new EcsInstanceDockerSocket(docker, builder, containers,
            mock(DockerHostResolver.class), server, view, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

    @BeforeEach
    void setUp() {
        ContainerBuilder.Builder relay = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(builder.newContainer(any())).thenReturn(relay);
        when(containers.createAndStart(any())).thenReturn(new ContainerInfo("relay", Map.of()));
        when(containers.removeOwnedVolumeOutcome(anyString())).thenReturn(VolumeRemoval.REMOVED);
    }

    @Test
    void aSocketAnswersForItsInstanceUntilItIsClosed() {
        ContainerExecStubs.completeEveryExec(docker, "relay", 0L, "OK", "");

        EcsInstanceDockerSocket.Open socket = sockets.open("i-1", LABELS);

        verify(server).startServer();
        verify(view).open(socket.viewId(), "i-1");
        verify(containers).ensureOwnedVolume(socket.volume(), LABELS);
        verify(containers, never()).removeIfExists(anyString());

        when(containers.removeOwnedVolumeOutcome(socket.volume())).thenReturn(VolumeRemoval.FAILED, VolumeRemoval.REMOVED);
        assertFalse(sockets.close(socket), "the volume is still there");
        assertTrue(sockets.close(socket));
        verify(view, times(2)).close(socket.viewId());
    }

    @Test
    void aSocketThatDoesNotAnswerIsTakenAway() {
        ContainerExecStubs.completeEveryExec(docker, "relay", 1L, "", "curl: (7) Failed to connect");

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> sockets.open("i-1", LABELS));

        assertEquals("Floci does not answer on the Docker socket of container instance i-1: curl: (7) Failed to connect",
                failure.getMessage());
        ArgumentCaptor<String> opened = ArgumentCaptor.captor();
        verify(view).open(opened.capture(), eq("i-1"));
        verify(view).close(opened.getValue());
        verify(containers).removeIfExists("relay");
        verify(containers).removeOwnedVolumeOutcome(anyString());
    }
}
