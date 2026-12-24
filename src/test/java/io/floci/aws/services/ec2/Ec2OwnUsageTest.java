package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The helper behind the usage that instances see: there is one for all of them, as long as one runs. */
class Ec2OwnUsageTest {

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerBuilder builder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final Ec2OwnUsage usage = new Ec2OwnUsage(docker, builder, containers,
            mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    private final CatalogInstanceType small = new CatalogInstanceType();

    @BeforeEach
    void setUp() {
        small.vcpu = 2;
        small.memoryMib = 256;
        ContainerBuilder.Builder helper = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(builder.newContainer(any())).thenReturn(helper);
        when(containers.createAndStart(any())).thenReturn(new ContainerInfo("helper", Map.of()));
        when(containers.isContainerRunning("helper")).thenReturn(true);
        when(containers.ownContainerId(anyString(), any())).thenReturn(Optional.empty());
        when(docker.inspectVolumeCmd(anyString()).exec().getMountpoint()).thenReturn("/volumes/usage/_data");
        ContainerExecStubs.completeEveryExec(docker, "helper", 0L, "48 194726464\n", "");
    }

    @Test
    void oneHelperGivesEveryInstanceItsFiles() {
        assertEquals(Map.of("/volumes/usage/_data/i-1/stat", "/proc/stat",
                "/volumes/usage/_data/i-1/loadavg", "/proc/loadavg",
                "/volumes/usage/_data/i-1/meminfo", "/proc/meminfo",
                "/volumes/usage/_data/i-1/swaps", "/proc/swaps"), usage.files("i-1", small, null, 0));
        assertEquals(4, usage.files("i-2", null, null, 0).size());
        verify(containers).createAndStart(any());

        when(containers.isContainerRunning("helper")).thenReturn(false);
        usage.resume();
        verify(containers, times(2)).createAndStart(any());
    }

    @Test
    void whereItDoesNotWorkInstancesSeeTheDockerHostsUsageAsBefore() {
        when(containers.createAndStart(any())).thenThrow(new IllegalStateException("Docker is busy"))
                .thenReturn(new ContainerInfo("helper", Map.of()));
        ContainerExecStubs.completeEveryExec(docker, "helper", 1L, "", "No cgroup v2");

        assertEquals(Map.of(), usage.files("i-1", small, null, 0));
        assertEquals(Map.of(), usage.files("i-2", small, null, 0));
        assertEquals(Map.of(), usage.files("i-3", small, null, 0));

        // Once more after a fault of Docker's, but not on a host that cannot do it.
        verify(containers, times(2)).createAndStart(any());
        verify(containers).removeIfExists("helper");
    }

    @Test
    void itEndsWithTheLastInstance() {
        usage.files("i-1", small, null, 0);
        usage.files("i-2", small, null, 0);
        when(containers.ownContainerId(anyString(), any())).thenReturn(Optional.of("helper"));

        ContainerExecStubs.completeEveryExec(docker, "helper", 0L, "i-2\n", "");
        usage.forget("i-1");
        verify(containers, never()).removeIfExists(anyString());

        ContainerExecStubs.completeEveryExec(docker, "helper", 0L, "", "");
        usage.forget("i-2");
        verify(containers).removeIfExists("helper");
        verify(containers).removeOwnedVolumeOutcome(anyString());
    }

    @Test
    void whenFlociStopsItStaysWithAnInstanceThatRuns() {
        usage.files("i-1", small, null, 0);
        when(containers.ownContainerId(anyString(), any())).thenReturn(Optional.of("helper"));

        instances(container("i-1", "running"), container("volume-helper", "running"));
        usage.stopManagedContainers();
        verify(containers, never()).removeIfExists(anyString());

        // One that is stopped can start again, and Docker then needs its files.
        instances(container("i-1", "exited"));
        usage.stopManagedContainers();
        verify(containers).removeIfExists("helper");
        verify(containers, never()).removeOwnedVolumeOutcome(anyString());

        usage.resume();
        instances();
        usage.stopManagedContainers();
        verify(containers).removeOwnedVolumeOutcome(anyString());
    }

    @Test
    void afterARestartOfFlociItGoesOnForInstancesThatStillRun() {
        instances();
        usage.reconcile();
        verify(containers, never()).createAndStart(any());

        instances(container("i-1", "running"));
        usage.reconcile();
        verify(containers).createAndStart(any());
    }

    @Test
    void aShutdownDropsAllFilesAtOnce() {
        usage.files("i-1", small, null, 0);
        clearInvocations(docker);
        usage.beginShutdown();
        usage.forget("i-1");
        verify(docker, never()).execCreateCmd(anyString());
    }

    private void instances(Container... found) {
        when(docker.listContainersCmd().withShowAll(true).withLabelFilter(anyMap()).exec()).thenReturn(List.of(found));
    }

    private static Container container(String resource, String state) {
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(resource);
        when(container.getState()).thenReturn(state);
        when(container.getLabels()).thenReturn(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, resource));
        return container;
    }
}
