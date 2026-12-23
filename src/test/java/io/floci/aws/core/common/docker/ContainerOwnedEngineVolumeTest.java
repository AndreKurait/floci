package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An engine's data volume is mounted only when this Floci created it: Floci's own labels, and no other
 * deployment's owner. A volume from before owner labels carries none and is still mounted, so data survives
 * an upgrade; a user's volume, or another Floci's, under the same name is refused and kept. Removal follows the
 * same rule: only this Floci's volume goes, by its name, after its labels are read.
 */
class ContainerOwnedEngineVolumeTest {

    private static final String NAME = "floci-aws-dsql-cluster1";
    private static final String OWNER = "4566";

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
    private final CreateVolumeCmd create = mock(CreateVolumeCmd.class, RETURNS_SELF);
    private final RemoveVolumeCmd remove = mock(RemoveVolumeCmd.class);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
            mock(ImageCacheService.class), mock(ContainerDetector.class), config);

    @BeforeEach
    void configureUnscopedFloci() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.port()).thenReturn(Integer.parseInt(OWNER));
        when(docker.inspectVolumeCmd(NAME)).thenReturn(inspect);
        when(docker.createVolumeCmd()).thenReturn(create);
        when(docker.removeVolumeCmd(NAME)).thenReturn(remove);
    }

    @Test
    void aMissingVolumeIsCreatedWithTheOwnerLabelAndItsStoredLabelsAreChecked() {
        InspectVolumeResponse created = volume(flociLabels(OWNER));
        doThrow(new NotFoundException("missing")).doReturn(created).when(inspect).exec();

        manager.ensureOwnedVolume(NAME, Map.of(FlociLabels.SERVICE, "dsql"));

        verify(create).withName(NAME);
        verify(create).withLabels(argThat(labels -> OWNER.equals(labels.get(FlociLabels.OWNER))
                && "dsql".equals(labels.get(FlociLabels.SERVICE))
                && "true".equals(labels.get(FlociLabels.MANAGED))));
        verify(create).exec();
    }

    @Test
    void thisFlocisVolumeIsMountedWithoutMutation() {
        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();

        manager.ensureOwnedVolume(NAME, Map.of());

        verify(docker, never()).createVolumeCmd();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void aVolumeFromBeforeOwnerLabelsIsStillMounted() {
        doReturn(volume(flociLabels(null))).when(inspect).exec();

        manager.ensureOwnedVolume(NAME, Map.of());

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void aUsersVolumeUnderTheNameIsRefusedAndKept() {
        doReturn(volume(Map.of("com.example.team", "payments"))).when(inspect).exec();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> manager.ensureOwnedVolume(NAME, Map.of()));

        assertTrue(error.getMessage().contains(NAME), error.getMessage());
        verify(docker, never()).createVolumeCmd();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void anotherFlocisVolumeIsRefusedAndKept() {
        doReturn(volume(flociLabels("4567"))).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureOwnedVolume(NAME, Map.of()));

        verify(docker, never()).createVolumeCmd();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void thisFlocisVolumeIsRemoved() {
        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();

        manager.removeOwnedVolumeStrict(NAME);

        verify(remove).exec();
    }

    @Test
    void aVolumeFromBeforeOwnerLabelsIsRemoved() {
        doReturn(volume(flociLabels(null))).when(inspect).exec();

        manager.removeOwnedVolumeStrict(NAME);

        verify(remove).exec();
    }

    @Test
    void aMissingVolumeIsAlreadyGone() {
        doThrow(new NotFoundException("missing")).when(inspect).exec();

        manager.removeOwnedVolumeStrict(NAME);

        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void aUsersVolumeUnderTheNameIsNotRemovedAndTheRemovalFails() {
        doReturn(volume(Map.of("com.example.team", "payments"))).when(inspect).exec();

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> manager.removeOwnedVolumeStrict(NAME));

        assertTrue(error.getMessage().contains(NAME), error.getMessage());
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void anotherFlocisVolumeIsNotRemoved() {
        doReturn(volume(flociLabels("4567"))).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.removeOwnedVolumeStrict(NAME));

        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void aVolumeWhoseLabelsCannotBeReadIsNotRemoved() {
        doThrow(new IllegalStateException("daemon went away")).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.removeOwnedVolumeStrict(NAME));

        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void theLenientRemovalReportsAVolumeItKeptAsNotGone() {
        doReturn(volume(flociLabels("4567"))).when(inspect).exec();

        assertFalse(manager.removeOwnedVolume(NAME));

        verify(docker, never()).removeVolumeCmd(anyString());
        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();
        assertTrue(manager.removeOwnedVolume(NAME));
        verify(remove).exec();
    }

    @Test
    void theOutcomeSaysWhetherAKeptVolumeIsForeignOrADockerFailureWorthRetrying() {
        doReturn(volume(flociLabels("4567"))).when(inspect).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.KEPT_FOREIGN, manager.removeOwnedVolumeOutcome(NAME));
        doReturn(volume(Map.of("com.example.team", "payments"))).when(inspect).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.KEPT_FOREIGN, manager.removeOwnedVolumeOutcome(NAME));
        verify(docker, never()).removeVolumeCmd(anyString());

        doThrow(new IllegalStateException("daemon went away")).when(inspect).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.FAILED, manager.removeOwnedVolumeOutcome(NAME));

        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();
        doThrow(new IllegalStateException("volume is in use")).when(remove).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.FAILED, manager.removeOwnedVolumeOutcome(NAME));
    }

    @Test
    void theOutcomeIsRemovedForAnOwnedVolumeAndForOneAlreadyGone() {
        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.REMOVED, manager.removeOwnedVolumeOutcome(NAME));
        verify(remove).exec();

        doThrow(new NotFoundException("missing")).when(inspect).exec();
        assertEquals(ContainerLifecycleManager.VolumeRemoval.REMOVED, manager.removeOwnedVolumeOutcome(NAME));
    }

    /** Floci's own default labels for an unscoped deployment, with {@code owner} when not null. */
    private static Map<String, String> flociLabels(String owner) {
        Map<String, String> labels = new LinkedHashMap<>(FlociLabels.defaultLabels("aws", ""));
        if (owner != null) {
            labels.put(FlociLabels.OWNER, owner);
        }
        return labels;
    }

    private static InspectVolumeResponse volume(Map<String, String> labels) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(NAME);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }
}
