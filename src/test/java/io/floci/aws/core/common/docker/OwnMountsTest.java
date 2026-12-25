package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Volume;
import io.floci.core.docker.ContainerDetector;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OwnMountsTest {

    private final DockerClient docker = mock(DockerClient.class, RETURNS_DEEP_STUBS);
    private final ContainerDetector detector = mock(ContainerDetector.class);
    private final CurrentContainerNetworkResolver self = mock(CurrentContainerNetworkResolver.class);
    private final OwnMounts mounts = new OwnMounts(docker, detector, self);

    @Test
    void aDirectoryIsWhereItsNearestMountHasIt() {
        when(detector.isRunningInContainer()).thenReturn(true);
        when(self.resolveContainerId()).thenReturn(Optional.of("floci"));
        List<InspectContainerResponse.Mount> own = List.of(mount("/docker/volumes/data/_data", "/app/data"),
                mount("/docker/volumes/kept/_data", "/app/data/packages"));
        when(docker.inspectContainerCmd("floci").exec().getMounts()).thenReturn(own);

        assertEquals(Optional.of("/docker/volumes/kept/_data/1/abc"), mounts.onHost(Path.of("/app/data/packages/1/abc")));
        assertEquals(Optional.of("/docker/volumes/data/_data/packages-2"), mounts.onHost(Path.of("/app/data/packages-2")));
        assertEquals(Optional.empty(), mounts.onHost(Path.of("/app/elsewhere")));
    }

    @Test
    void aFlociOnTheHostHasThePathsOfTheHost() {
        assertEquals(Optional.of("/srv/packages/abc"), mounts.onHost(Path.of("/srv/packages/abc")));
    }

    private static InspectContainerResponse.Mount mount(String source, String destination) {
        InspectContainerResponse.Mount mount = mock(InspectContainerResponse.Mount.class);
        when(mount.getSource()).thenReturn(source);
        when(mount.getDestination()).thenReturn(new Volume(destination));
        return mount;
    }
}
