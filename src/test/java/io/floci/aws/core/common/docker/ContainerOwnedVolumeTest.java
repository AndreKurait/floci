package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.DockerException;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerOwnedVolumeTest {

    private static final String NAMESPACE = "owned-volume-test";
    private static final String NAME = "floci-aws-owned-volume-test-eks-cluster";

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
    private final CreateVolumeCmd create = mock(CreateVolumeCmd.class, RETURNS_SELF);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
            mock(ImageCacheService.class), mock(ContainerDetector.class), config);

    @BeforeEach
    void configureNamespaceAndOwnedVolume() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of(NAMESPACE));
        when(docker.inspectVolumeCmd(NAME)).thenReturn(inspect);
        when(docker.createVolumeCmd()).thenReturn(create);
        doReturn(volume(NAME, Map.of(FlociLabels.RESOURCE_NAMESPACE, NAMESPACE))).when(inspect).exec();
    }

    @Test
    void missingManagedVolumeIsLabelledAndItsStoredOwnershipIsVerified() {
        InspectVolumeResponse owned = volume(NAME, Map.of(FlociLabels.RESOURCE_NAMESPACE, NAMESPACE));
        doThrow(new NotFoundException("missing")).doReturn(owned).when(inspect).exec();

        manager.ensureVolume(NAME);

        verify(create).withName(NAME);
        verify(create).withLabels(argThat(labels -> NAMESPACE.equals(labels.get(FlociLabels.RESOURCE_NAMESPACE))
                && "true".equals(labels.get(FlociLabels.MANAGED))));
        verify(create).exec();
        verify(inspect, times(2)).exec();
    }

    @Test
    void ownedExistingVolumeIsReusedWithoutMutation() {
        manager.ensureVolume(NAME);

        verify(inspect).exec();
        verify(docker, never()).createVolumeCmd();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void foreignNamespaceIsRefusedWithoutRetaggingOrDeleting() {
        doReturn(volume(NAME, Map.of(FlociLabels.RESOURCE_NAMESPACE, "another-run"))).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(docker, never()).createVolumeCmd();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void missingNamespaceMetadataIsRefused() {
        doReturn(volume(NAME, Map.of())).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void nullOwnershipMetadataIsRefused() {
        doReturn(volume(NAME, null)).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void anotherReportedVolumeNameIsRefused() {
        doReturn(volume("another-volume", Map.of(FlociLabels.RESOURCE_NAMESPACE, NAMESPACE))).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void aConcurrentForeignCreateIsRefusedAfterTheRealCreate() {
        InspectVolumeResponse foreign = volume(NAME, Map.of(FlociLabels.RESOURCE_NAMESPACE, "another-run"));
        doThrow(new NotFoundException("missing")).doReturn(foreign).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(create).exec();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void newlyCreatedVolumeWithoutOwnershipIsRefused() {
        InspectVolumeResponse unowned = volume(NAME, Map.of());
        doThrow(new NotFoundException("missing")).doReturn(unowned).when(inspect).exec();

        assertThrows(IllegalStateException.class, () -> manager.ensureVolume(NAME));

        verify(create).exec();
        verify(docker, never()).removeVolumeCmd(anyString());
    }

    @Test
    void anInspectionFailureDoesNotMeanTheVolumeIsAbsent() {
        DockerException failure = new DockerException("daemon unavailable", 500);
        doThrow(failure).when(inspect).exec();

        assertSame(failure, assertThrows(DockerException.class, () -> manager.ensureVolume(NAME)));

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void aCreationFailurePropagatesWithoutAnotherProbe() {
        DockerException failure = new DockerException("creation refused", 500);
        doThrow(new NotFoundException("missing")).when(inspect).exec();
        doThrow(failure).when(create).exec();

        assertSame(failure, assertThrows(DockerException.class, () -> manager.ensureVolume(NAME)));

        verify(inspect).exec();
    }

    @Test
    void aPostCreateProbeFailureDoesNotAuthorizeTheMount() {
        DockerException failure = new DockerException("daemon unavailable", 500);
        doThrow(new NotFoundException("missing")).doThrow(failure).when(inspect).exec();

        assertSame(failure, assertThrows(DockerException.class, () -> manager.ensureVolume(NAME)));

        verify(create).exec();
    }

    @Test
    void suppliedLabelsCannotReplaceTheConfiguredNamespace() {
        assertThrows(IllegalArgumentException.class, () -> manager.ensureVolume(NAME,
                Map.of(FlociLabels.RESOURCE_NAMESPACE, "another-run")));

        verify(docker, never()).inspectVolumeCmd(anyString());
        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void unscopedExistingVolumeKeepsItsLegacyOwnershipRules() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        doReturn(volume(NAME, Map.of())).when(inspect).exec();

        manager.ensureVolume(NAME);

        verify(docker, never()).createVolumeCmd();
    }

    @Test
    void unscopedMissingVolumeRetainsItsOriginalLabelsAndProbeCount() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        doThrow(new NotFoundException("missing")).when(inspect).exec();

        manager.ensureVolume(NAME);

        verify(create).withLabels(argThat(labels -> !labels.containsKey(FlociLabels.RESOURCE_NAMESPACE)
                && "true".equals(labels.get(FlociLabels.MANAGED))));
        verify(inspect).exec();
    }

    @Test
    void explicitlyUnmanagedVolumeRemainsOutsideNamespaceAdoption() {
        doReturn(volume(NAME, Map.of())).when(inspect).exec();

        manager.ensureUnmanagedVolume(NAME);

        verify(docker, never()).createVolumeCmd();
        verify(create, never()).withLabels(any());
    }

    private static InspectVolumeResponse volume(String name, Map<String, String> labels) {
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(labels);
        return volume;
    }
}
