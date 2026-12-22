package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A service's data volume goes with its resource only when the storage policy says so and this Floci created it: a
 * volume of the same name that is a user's, or another deployment's, is kept, and the policy is checked first.
 */
class ContainerStorageHelperOwnedRemovalTest {

    private static final String NAME = "floci-aws-rabbitmq-vol1";
    private static final String OWNER = "4566";

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
    private final RemoveVolumeCmd remove = mock(RemoveVolumeCmd.class);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
            mock(ImageCacheService.class), mock(ContainerDetector.class), config);

    @BeforeEach
    void configure() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.port()).thenReturn(Integer.parseInt(OWNER));
        when(config.storage().mode()).thenReturn("memory");
        when(docker.inspectVolumeCmd(NAME)).thenReturn(inspect);
        when(docker.removeVolumeCmd(NAME)).thenReturn(remove);
    }

    @Test
    void anOwnedVolumeIsRemovedUnderTheMemoryPolicy() {
        doReturn(volume(labels(OWNER))).when(inspect).exec();

        ContainerStorageHelper.removeOwnedNamedVolume(config, manager, NAME);

        verify(remove).exec();
    }

    @Test
    void aUsersVolumeAndAnotherFlocisVolumeAreKept() {
        doReturn(volume(Map.of("com.example.team", "payments"))).when(inspect).exec();
        ContainerStorageHelper.removeOwnedNamedVolume(config, manager, NAME);
        doReturn(volume(labels("4567"))).when(inspect).exec();
        ContainerStorageHelper.removeOwnedNamedVolume(config, manager, NAME);

        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void nothingIsInspectedOrRemovedWhenThePolicyKeepsVolumes() {
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().pruneVolumesOnDelete()).thenReturn(false);

        ContainerStorageHelper.removeOwnedNamedVolume(config, manager, NAME);

        verify(docker, never()).inspectVolumeCmd(anyString());
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    private static Map<String, String> labels(String owner) {
        Map<String, String> labels = new LinkedHashMap<>(FlociLabels.defaultLabels("aws", ""));
        labels.put(FlociLabels.OWNER, owner);
        return labels;
    }

    private static InspectVolumeResponse volume(Map<String, String> labels) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(NAME);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }
}
