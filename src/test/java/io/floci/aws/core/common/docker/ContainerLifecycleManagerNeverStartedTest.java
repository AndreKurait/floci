package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What teardown does with the containers Floci created and never started, and that a cleanup runs on a cancelled
 * launch's interrupted thread: a launch cancelled at shutdown can leave a {@code created} container no service holds a
 * handle for, which teardown must remove and nothing else of a service's must go.
 */
class ContainerLifecycleManagerNeverStartedTest {

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
    private final RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
    private ContainerLifecycleManager manager;

    @BeforeEach
    void setUp() {
        when(config.port()).thenReturn(4566);
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(docker.listContainersCmd()).thenReturn(list);
        when(docker.removeContainerCmd(anyString())).thenReturn(remove);
        manager = new ContainerLifecycleManager(docker, docker, mock(ImageCacheService.class),
                mock(ContainerDetector.class), config);
    }

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    private static Container container(String id, Map<String, String> labels) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(id);
        when(container.getLabels()).thenReturn(labels);
        return container;
    }

    @Test
    void teardownRemovesTheCreatedContainersOfThisFlociAndNoOtherOnes() {
        Container mine = container("mine", Map.of("floci", "true", ContainerStorageHelper.OWNER_LABEL, "4566"));
        Container legacy = container("legacy", Map.of("floci", "true", "floci_owner_port", "4566"));
        Container other = container("other", Map.of("floci", "true", ContainerStorageHelper.OWNER_LABEL, "4567"));
        Container user = container("user", Map.of("purpose", "mine"));
        Container unlabelled = container("bare", null);
        when(list.exec()).thenReturn(List.of(mine, legacy, other, user, unlabelled));

        manager.stopManagedContainers();

        verify(list).withStatusFilter(List.of("created"));
        verify(docker).removeContainerCmd("mine");
        verify(docker).removeContainerCmd("legacy");
        verify(docker, never()).removeContainerCmd("other");
        verify(docker, never()).removeContainerCmd("user");
        verify(docker, never()).removeContainerCmd("bare");
        verify(remove, times(2)).withForce(true);
    }

    @Test
    void aRemovalDockerRefusesDoesNotStopTheRest() {
        Container first = container("first", Map.of("floci", "true", ContainerStorageHelper.OWNER_LABEL, "4566"));
        Container second = container("second", Map.of("floci", "true", ContainerStorageHelper.OWNER_LABEL, "4566"));
        when(list.exec()).thenReturn(List.of(first, second));
        RemoveContainerCmd refusing = mock(RemoveContainerCmd.class, RETURNS_SELF);
        doThrow(new InternalServerErrorException("busy")).when(refusing).exec();
        when(docker.removeContainerCmd(eq("first"))).thenReturn(refusing);

        manager.stopManagedContainers();

        verify(docker).removeContainerCmd("second");
    }

    @Test
    void aListingDockerRefusesRemovesNothingAndDoesNotThrow() {
        when(list.exec()).thenThrow(new InternalServerErrorException("down"));

        manager.stopManagedContainers();

        verify(docker, never()).removeContainerCmd(anyString());
    }

    @Test
    void anInterruptedThreadRunsTheCallAndKeepsItsInterrupt() {
        AtomicBoolean interruptedInside = new AtomicBoolean(true);
        Thread.currentThread().interrupt();

        ContainerLifecycleManager.uninterrupted(() -> interruptedInside.set(Thread.currentThread().isInterrupted()));

        assertFalse(interruptedInside.get(), "the call runs with the flag cleared, as a Docker call needs");
        assertTrue(Thread.currentThread().isInterrupted(), "and the thread is still interrupted after");
    }

    @Test
    void aThreadNotInterruptedStaysSo() {
        ContainerLifecycleManager.uninterrupted(() -> { });

        assertFalse(Thread.currentThread().isInterrupted());
    }
}
