package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StartContainerCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A shared volume that holds an engine's data (a Flink application's savepoints) is chowned only after it is known to
 * be this Floci's: a volume of another owner, or one with no Floci labels, under the name is refused and kept, and the
 * helper container that would change its root never runs.
 */
class ContainerOwnedSharedVolumeTest {

    private static final String NAME = "floci-aws-flink-savepoints-app1";
    private static final String OWNER = "4566";

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
    private final ImageCacheService images = mock(ImageCacheService.class);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker, images,
            mock(ContainerDetector.class), config);

    @BeforeEach
    void configureUnscopedFloci() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.port()).thenReturn(Integer.parseInt(OWNER));
        when(docker.inspectVolumeCmd(NAME)).thenReturn(inspect);
        when(images.ensureImageExists("busybox:stable")).thenReturn("sha256:busybox");
    }

    @Test
    void aVolumeOfAnotherOwnerIsRefusedAndItsRootIsNeverChowned() {
        doReturn(volume(flociLabels("4567"))).when(inspect).exec();

        ForeignVolumeException refused = assertThrows(ForeignVolumeException.class,
                () -> manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999),
                        Optional.empty(), "busybox:stable"));

        assertFalse(refused.unlabelled(), "another Floci's volume is not one a remedy may move");
        verify(docker, never()).createContainerCmd(any());
        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void aVolumeWithNoFlociLabelsIsRefusedAndItsRootIsNeverChowned() {
        doReturn(volume(Map.of("com.example.team", "payments"))).when(inspect).exec();

        ForeignVolumeException refused = assertThrows(ForeignVolumeException.class,
                () -> manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999),
                        Optional.empty(), "busybox:stable"));

        assertTrue(refused.unlabelled(), "a volume with no Floci label at all can be relabelled by copying");
        verify(docker, never()).createContainerCmd(any());
    }

    @Test
    void aVolumeWithOnlyAReservedOrAliasLabelIsNotUnlabelled() {
        for (Map<String, String> labels : List.<Map<String, String>>of(
                Map.of("floci_owner_port", "4567"), Map.of("floci_namespace", "team-a"),
                Map.of(FlociLabels.OWNER, "4567"), Map.of(FlociLabels.EMULATOR, "floci-gcp"))) {
            doReturn(volume(labels)).when(inspect).exec();

            ForeignVolumeException refused = assertThrows(ForeignVolumeException.class,
                    () -> manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999),
                            Optional.empty(), "busybox:stable"), labels.toString());

            assertFalse(refused.unlabelled(), labels.toString());
        }
        verify(docker, never()).createContainerCmd(any());
    }

    @Test
    void aFailedInspectIsNotAForeignVolumeAndNothingIsChowned() {
        doThrow(new IllegalStateException("daemon unreachable")).when(inspect).exec();

        IllegalStateException failed = assertThrows(IllegalStateException.class,
                () -> manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999),
                        Optional.empty(), "busybox:stable"));

        assertFalse(failed instanceof ForeignVolumeException, "a failed look is not a foreign volume");
        verify(docker, never()).createContainerCmd(any());
    }

    @Test
    void anAnswerForAnotherNameIsRefusedAsNotUnlabelled() {
        InspectVolumeResponse other = mock(InspectVolumeResponse.class);
        when(other.getName()).thenReturn("another-volume");
        when(other.getLabels()).thenReturn(Map.of());
        doReturn(other).when(inspect).exec();

        ForeignVolumeException refused = assertThrows(ForeignVolumeException.class,
                () -> manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999),
                        Optional.empty(), "busybox:stable"));

        assertFalse(refused.unlabelled());
        verify(docker, never()).createContainerCmd(any());
    }

    @Test
    void thisFlocisVolumeIsChownedOnce() {
        doReturn(volume(flociLabels(OWNER))).when(inspect).exec();
        CreateContainerCmd create = helperContainer();

        manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999), Optional.empty(),
                "busybox:stable");
        manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999), Optional.empty(),
                "busybox:stable");

        verify(create).withCmd("sh", "-c", "chown 9999:9999 /floci-shared-volume && true");
        verify(docker).createContainerCmd("sha256:busybox");
    }

    @Test
    void aMissingVolumeIsCreatedWithTheOwnerLabelThenChowned() {
        InspectVolumeResponse created = volume(flociLabels(OWNER));
        doThrow(new NotFoundException("missing")).doThrow(new NotFoundException("missing")).doReturn(created)
                .when(inspect).exec();
        CreateVolumeCmd createVolume = mock(CreateVolumeCmd.class, RETURNS_SELF);
        when(docker.createVolumeCmd()).thenReturn(createVolume);
        CreateContainerCmd create = helperContainer();

        manager.ensureOwnedSharedVolume(NAME, OptionalInt.of(9999), OptionalInt.of(9999), Optional.empty(),
                "busybox:stable");

        verify(createVolume).withName(NAME);
        verify(createVolume).withLabels(argThat(
                labels -> OWNER.equals(labels.get(FlociLabels.OWNER))));
        verify(create).withCmd("sh", "-c", "chown 9999:9999 /floci-shared-volume && true");
    }

    private CreateContainerCmd helperContainer() {
        CreateContainerCmd create = mock(CreateContainerCmd.class, RETURNS_SELF);
        when(docker.createContainerCmd("sha256:busybox")).thenReturn(create);
        CreateContainerResponse response = mock(CreateContainerResponse.class);
        when(response.getId()).thenReturn("helper-id");
        when(create.exec()).thenReturn(response);
        when(docker.startContainerCmd("helper-id")).thenReturn(mock(StartContainerCmd.class));
        WaitContainerCmd wait = mock(WaitContainerCmd.class);
        WaitContainerResultCallback waited = mock(WaitContainerResultCallback.class);
        when(docker.waitContainerCmd("helper-id")).thenReturn(wait);
        when(wait.exec(any(WaitContainerResultCallback.class))).thenReturn(waited);
        when(waited.awaitStatusCode(anyLong(), any())).thenReturn(0);
        when(docker.removeContainerCmd("helper-id")).thenReturn(mock(RemoveContainerCmd.class, RETURNS_SELF));
        return create;
    }

    private static Map<String, String> flociLabels(String owner) {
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
