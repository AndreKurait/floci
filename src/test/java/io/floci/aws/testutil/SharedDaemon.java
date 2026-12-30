package io.floci.aws.testutil;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.core.docker.ContainerDetector;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** A fake Docker daemon with one container, {@value #HELD_ID}, for tests of whose containers Floci removes. */
public final class SharedDaemon {

    public static final String HELD_ID = "held-id";

    private SharedDaemon() {
    }

    /** A daemon whose one container has {@code name} and {@code labels}. */
    public static DockerClient holding(String name, Map<String, String> labels) {
        DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        lenient().when(docker.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        lenient().when(docker.inspectVolumeCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        InspectContainerCmd probe = mock(InspectContainerCmd.class);
        InspectContainerResponse held = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        lenient().when(held.getId()).thenReturn(HELD_ID);
        lenient().when(held.getConfig().getLabels()).thenReturn(labels);
        lenient().when(docker.inspectContainerCmd(name)).thenReturn(probe);
        lenient().when(docker.inspectContainerCmd(HELD_ID)).thenReturn(probe);
        AtomicBoolean removed = new AtomicBoolean();
        lenient().when(probe.exec()).thenAnswer(inspection -> {
            if (removed.get()) {
                throw new NotFoundException("removed");
            }
            return held;
        });
        RemoveContainerCmd removal = mock(RemoveContainerCmd.class, RETURNS_SELF);
        lenient().when(docker.removeContainerCmd(HELD_ID)).thenReturn(removal);
        lenient().when(removal.exec()).thenAnswer(done -> {
            removed.set(true);
            return null;
        });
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

    /** Has the mock {@code lifecycle} ask {@code docker} whose container a name is, as a real one does. */
    public static void asks(ContainerLifecycleManager lifecycle, DockerClient docker) {
        ContainerLifecycleManager real = lifecycleOn(docker);
        doAnswer(removal -> {
            real.removeIfFlociCreatedExistsStrict(removal.getArgument(0), true, removal.getArgument(2));
            return null;
        }).when(lifecycle).removeIfFlociCreatedExistsStrict(anyString(), eq(true), any());
        lenient().when(lifecycle.ownContainerId(anyString(), any())).thenAnswer(
                look -> real.ownContainerId(look.getArgument(0), look.getArgument(1)));
    }

    /** Runs {@code start}, which must fail because another's container has {@code name}, and leave that container. */
    public static void assertRefusesToStart(DockerClient docker, String name, Runnable start) {
        List<Throwable> causes = Stream.<Throwable>iterate(assertThrows(RuntimeException.class, start::run),
                cause -> cause != null, Throwable::getCause).toList();
        assertTrue(causes.stream().map(Throwable::getMessage).anyMatch(message -> message != null
                && message.contains(name + ": name held by a container Floci did not create")), causes::toString);
        verify(docker, never()).stopContainerCmd(anyString());
        verify(docker, never()).removeContainerCmd(anyString());
        verify(docker, never()).createContainerCmd(anyString());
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
