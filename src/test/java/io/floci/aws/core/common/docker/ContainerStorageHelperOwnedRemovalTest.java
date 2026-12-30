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
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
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

    /** A record from the files of a state directory names its volume; one this run created names no directory. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRunInMemoryRemovesItsOwnVolumeAndKeepsThatOfAStateDirectory(boolean strict) {
        Map<String, String> seeded = labels(OWNER);
        seeded.put(ContainerStorageHelper.STATE_LABEL, "0a1b2c3d");
        doReturn(volume(seeded)).when(inspect).exec();
        remove(strict);
        verify(docker, never()).removeVolumeCmd(anyString());

        doReturn(volume(labels(OWNER))).when(inspect).exec();
        remove(strict);
        verify(remove).exec();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRunInMemoryKeepsAVolumeWhoseLabelsDockerDoesNotSay(boolean strict) {
        InspectVolumeResponse own = volume(labels(OWNER));
        doThrow(new IllegalStateException("no answer")).doReturn(own).when(inspect).exec();

        if (strict) {
            assertThrows(IllegalStateException.class, () -> remove(true));
        } else {
            remove(false);
        }

        verify(docker, never()).removeVolumeCmd(anyString());
    }

    /** A state directory that was moved has a new ID, and its records name the volumes that carry the old one. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRunOnAStateDirectoryRemovesAVolumeItsRecordNames(boolean strict) {
        when(config.storage().mode()).thenReturn("persistent");
        when(config.storage().pruneVolumesOnDelete()).thenReturn(true);
        Map<String, String> before = labels(OWNER);
        before.put(ContainerStorageHelper.STATE_LABEL, "0a1b2c3d");
        doReturn(volume(before)).when(inspect).exec();

        remove(strict);

        verify(remove).exec();
    }

    private void remove(boolean strict) {
        remove(strict, config, manager, NAME);
    }

    private static void remove(boolean strict, EmulatorConfig config, ContainerLifecycleManager manager, String name) {
        if (strict) {
            ContainerStorageHelper.removeOwnedNamedVolumeStrict(config, manager, name);
        } else {
            ContainerStorageHelper.removeOwnedNamedVolume(config, manager, name);
        }
    }

    /** A volume that an earlier version of Floci created names no state directory, and a seed file can name it. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRunOnSeedFilesRemovesWhatItMadeAndKeepsWhatStoodBefore(boolean strict, @TempDir Path directory) {
        Map<String, Map<String, String>> volumes = new HashMap<>(Map.of("before", labels(OWNER)));
        DockerClient daemon = StateDirectories.docker(volumes);
        EmulatorConfig seeded = StateDirectories.startOnSeedFiles(directory, Integer.parseInt(OWNER), daemon);
        ContainerLifecycleManager lifecycle = new ContainerLifecycleManager(daemon, daemon,
                mock(ImageCacheService.class), mock(ContainerDetector.class), seeded);
        volumes.put("made", labels(OWNER));

        remove(strict, seeded, lifecycle, "before");
        remove(strict, seeded, lifecycle, "made");

        assertEquals(Set.of("before"), volumes.keySet());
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
