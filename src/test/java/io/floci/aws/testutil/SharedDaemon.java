package io.floci.aws.testutil;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.core.docker.ContainerDetector;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A fake Docker daemon that knows one container, {@value #HELD_ID}, for tests of whose containers Floci removes. */
public final class SharedDaemon {

    public static final String HELD_ID = "held-id";

    private SharedDaemon() {
    }

    /** A daemon whose one container has {@code name} and {@code labels}. */
    public static DockerClient holding(String name, Map<String, String> labels) {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        when(docker.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        when(docker.inspectVolumeCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        InspectContainerCmd probe = mock(InspectContainerCmd.class);
        InspectContainerResponse held = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(held.getId()).thenReturn(HELD_ID);
        when(held.getConfig().getLabels()).thenReturn(labels);
        when(docker.inspectContainerCmd(name)).thenReturn(probe);
        when(probe.exec()).thenReturn(held);
        return docker;
    }

    /** As {@link #holding}, where another Floci runs the container for {@code service}. */
    public static DockerClient holdingAnotherFlocis(String name, String service) {
        return holding(name, Map.of(ContainerStorageHelper.SERVICE_LABEL, service,
                ContainerStorageHelper.OWNER_LABEL, "another-floci"));
    }

    public static ContainerLifecycleManager lifecycleOn(DockerClient docker) {
        return new ContainerLifecycleManager(docker, docker, mock(ImageCacheService.class),
                mock(ContainerDetector.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    }

    /** Runs {@code removal}, which must end without an error, leave the container {@code name} and say so once. */
    public static void assertLeavesAlone(DockerClient docker, String name, Runnable removal) {
        List<String> left = LogCapture.formattedFromThisThread(ContainerLifecycleManager.class, removal).stream()
                .filter(line -> line.contains("container")).toList();
        assertEquals(1, left.size(), left::toString);
        assertTrue(left.getFirst().startsWith("Left the container " + name + " alone."), left.getFirst());
        verify(docker, never()).stopContainerCmd(anyString());
        verify(docker, never()).removeContainerCmd(anyString());
    }
}
