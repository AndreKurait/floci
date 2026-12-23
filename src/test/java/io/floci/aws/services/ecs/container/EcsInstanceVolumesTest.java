package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval;
import io.floci.aws.services.ec2.model.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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

/** The directories of an EC2 instance as volumes of its tasks. */
class EcsInstanceVolumesTest {

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
    private final CopyArchiveToContainerCmd copyIn = mock(CopyArchiveToContainerCmd.class, RETURNS_SELF);
    private final List<String> copied = new ArrayList<>();
    private final Instance instance = new Instance();
    private final EcsInstanceDockerSocket dockerSockets = mock(EcsInstanceDockerSocket.class);
    private EcsInstanceVolumes volumes;

    @BeforeEach
    void setUp() {
        when(containers.getDockerClient()).thenReturn(docker);
        when(containers.removeOwnedVolumeOutcome(anyString())).thenReturn(VolumeRemoval.REMOVED);
        when(docker.copyArchiveFromContainerCmd(eq("guest"), anyString()).exec())
                .thenAnswer(call -> new ByteArrayInputStream("tar".getBytes(StandardCharsets.UTF_8)));
        when(docker.copyArchiveToContainerCmd(any())).thenReturn(copyIn);
        when(copyIn.withTarInputStream(any())).thenAnswer(call -> {
            copied.add(new String(call.<InputStream>getArgument(0).readAllBytes(), StandardCharsets.UTF_8));
            return copyIn;
        });
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(docker.createContainerCmd(any())).thenReturn(create);
        when(create.exec()).thenReturn(mock(CreateContainerResponse.class));
        instance.setInstanceId("i-1");
        instance.setDockerContainerId("guest");
        volumes = new EcsInstanceVolumes(containers, dockerSockets, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    }

    /** What a shell of the guest says the asked path is. */
    private void guestHas(String kind) {
        ContainerExecStubs.completeEveryExec(docker, "guest", 0L, kind + "\n", "");
    }

    private Mount mount(String taskArn, String path) {
        return volumes.mount(instance, taskArn, path, "/in/task", true, Map.of("owner", "me"));
    }

    @Test
    void theTasksOfAnInstanceShareADirectoryThatIsCopiedOnce() {
        guestHas("directory");

        Mount first = mount("task-1", "/etc/app/");
        Mount second = mount("task-2", "/etc/app");
        Mount other = mount("task-1", "/etc/pki");

        assertEquals(first.getSource(), second.getSource());
        assertNotEquals(first.getSource(), other.getSource());
        assertEquals("/in/task", first.getTarget());
        assertTrue(first.getReadOnly());
        assertTrue(first.getVolumeOptions().getNoCopy(), "an empty directory stays empty");
        assertEquals(List.of("tar", "tar"), copied);
        verify(copyIn, times(2)).withCopyUIDGID(true);
        verify(containers).ensureOwnedVolume(first.getSource(), Map.of("owner", "me"));
    }

    @Test
    void aDirectoryTheInstanceDoesNotHaveIsEmptyAndAFileIsRefused() {
        guestHas("");
        Mount missing = mount("task-1", "/opt/shared");
        verify(containers).ensureOwnedVolume(missing.getSource(), Map.of("owner", "me"));
        assertEquals(List.of(), copied);

        guestHas("file");
        AwsException refused = assertThrows(AwsException.class, () -> mount("task-1", "/etc/hosts"));
        assertTrue(refused.getMessage().contains("/etc/hosts is a file on container instance i-1"), refused.getMessage());
    }

    @Test
    void whatIsNoDirectoryOfFilesIsRefusedBeforeAnythingIsMade() {
        for (String path : List.of("/proc", "/sys/fs/cgroup/", "/dev/shm")) {
            AwsException refused = assertThrows(AwsException.class, () -> mount("task-1", path));
            assertTrue(refused.getMessage().contains(path + " is no directory of files on container instance i-1"), refused.getMessage());
        }
        verify(containers, never()).ensureOwnedVolume(anyString(), any());
    }

    @Test
    void theVolumesGoWithTheInstanceOnceItsLastTaskHasEnded() {
        guestHas("directory");
        String volume = mount("task-1", "/etc/app").getSource();
        mount("task-2", "/etc/app");
        volumes.taskEnded("task-1");
        volumes.taskEnded("task-2");
        verify(containers, never()).removeOwnedVolumeOutcome(anyString());

        mount("task-3", "/etc/app");
        volumes.instanceTerminated("i-1");
        verify(containers, never()).removeOwnedVolumeOutcome(anyString());

        when(containers.removeOwnedVolumeOutcome(volume)).thenReturn(VolumeRemoval.FAILED, VolumeRemoval.REMOVED);
        volumes.taskEnded("task-3");
        volumes.taskEnded("task-of-another-instance");
        volumes.taskEnded("task-of-another-instance");
        verify(containers, times(2)).removeOwnedVolumeOutcome(volume);
    }

    @Test
    void theTasksOfAnInstanceShareItsDockerSocket() {
        EcsInstanceDockerSocket.Open socket = new EcsInstanceDockerSocket.Open("volume", "relay", "view");
        when(dockerSockets.open("i-1", Map.of("owner", "me"))).thenReturn(socket);
        when(dockerSockets.path(socket)).thenReturn("/docker/volumes/volume/_data/docker.sock");
        when(dockerSockets.close(socket)).thenReturn(false, true);

        Mount first = mount("task-1", "/var/run/docker.sock");
        mount("task-2", "/run/docker.sock");

        assertEquals(MountType.BIND, first.getType());
        assertEquals("/docker/volumes/volume/_data/docker.sock", first.getSource());
        verify(dockerSockets).open("i-1", Map.of("owner", "me"));
        volumes.taskEnded("task-1");
        volumes.instanceTerminated("i-1");
        verify(dockerSockets, never()).close(socket);
        volumes.taskEnded("task-2");
        volumes.taskEnded("task-of-another-instance");
        volumes.taskEnded("task-of-another-instance");
        verify(dockerSockets, times(2)).close(socket);
    }

    @Test
    void noVolumeOutlivesFloci() {
        guestHas("directory");
        String volume = mount("task-1", "/etc/app").getSource();
        volumes.taskEnded("task-1");

        volumes.allInstancesGone();

        verify(containers).removeOwnedVolumeOutcome(volume);
        guestHas("directory");
        assertNotEquals(volume, mount("task-2", "/etc/app").getSource(), "a volume left behind is not taken up again");
    }

    @ParameterizedTest
    @CsvSource({"/etc/ecs/, true", "/var/log/../lib/app, true", "/, false", "/proc, false", "/proc/1/ns, false", "/sys/fs/cgroup, false",
            "/dev, false", "/devices, true", "/var/run/docker.sock, true"})
    void whatIsNoViewOfTheKernelIsTheInstances(String path, boolean held) {
        assertEquals(held, EcsInstanceVolumes.holds(path));
    }
}
