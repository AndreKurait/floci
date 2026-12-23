package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Answers.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * LEGACY-15 for the engines whose data volumes an upstream Floci 1.5.14 to 1.6.0 labelled {@code floci=true} alone, by
 * the names its ContainerStorageHelper gave them (named-volume storage, #743, and Amazon MQ's control plane, #1642):
 * {@code floci-<service>-<volumeId>} with a 6-hex id, the resource's own name for a record older than the id (OpenSearch
 * and MSK), and the registry's one fixed volume. The shapes of other engines, and this Floci's own names, stay refused.
 */
class ContainerLegacy15EngineVolumesTest {

    private static final Map<String, String> BARE = Map.of(FlociLabels.MANAGED, "true");

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);

    @BeforeEach
    void configureUnscopedFloci() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.port()).thenReturn(4566);
    }

    @ParameterizedTest
    @ValueSource(strings = {"floci-opensearch-a1b2c3", "floci-opensearch-orders", "floci-opensearch-my-domain-2",
            "floci-msk-a1b2c3", "floci-msk-orders", "floci-msk-My.Cluster_1",
            "floci-amazonmq-a1b2c3", "floci-ecr-registry-data"})
    void theVolumeAnUpstreamFloci15To16GaveAnEngineIsAccepted(String name) {
        assertTrue(ContainerStorageHelper.legacy15Volume(config, name, BARE), name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"floci-amazonmq-b-1234", "floci-amazonmq-A1B2C3", "floci-amazonmq-a1b2c",
            "floci-opensearch-ab", "floci-opensearch-Orders", "floci-opensearch-1orders",
            "floci-msk-", "floci-msk--x", "floci-ecr-registry-data-2", "floci-ecr-registry",
            "floci-aws-opensearch-a1b2c3", "floci-aws-msk-a1b2c3", "floci-aws-amazonmq-a1b2c3",
            "floci-aws-ecr-registry-data", "floci-timestream-influxdb-a1b2c3d4e5", "floci-flink-a1b2c3"})
    void aNameOutsideTheirShapesIsRefused(String name) {
        assertFalse(ContainerStorageHelper.legacy15Volume(config, name, BARE), name);
    }

    @Test
    void anEngineRowStillNeedsTheBareLabelsAndNoNamespace() {
        assertFalse(ContainerStorageHelper.legacy15Volume(config, "floci-ecr-registry-data", Map.of()));
        assertFalse(ContainerStorageHelper.legacy15Volume(config, "floci-msk-a1b2c3",
                Map.of(FlociLabels.MANAGED, "true", "com.example.owner", "payments")));
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("team-a"));
        assertFalse(ContainerStorageHelper.legacy15Volume(config, "floci-opensearch-a1b2c3", BARE));
    }

    @Test
    void aBareLabelledRegistryVolumeOfThatReleaseIsMountedNotRefused() {
        DockerClient docker = mock(DockerClient.class);
        CreateVolumeCmd create = mock(CreateVolumeCmd.class, RETURNS_SELF);
        when(docker.createVolumeCmd()).thenReturn(create);
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn("floci-ecr-registry-data");
        when(volume.getLabels()).thenReturn(BARE);
        doReturn(volume).when(inspect).exec();
        when(docker.inspectVolumeCmd("floci-ecr-registry-data")).thenReturn(inspect);
        ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
                mock(ImageCacheService.class), mock(ContainerDetector.class), config);

        manager.ensureOwnedVolume("floci-ecr-registry-data", Map.of());

        verify(docker, never()).createVolumeCmd();
        when(volume.getLabels()).thenReturn(Map.of());
        assertThrows(IllegalStateException.class,
                () -> manager.ensureOwnedVolume("floci-ecr-registry-data", Map.of()));
    }
}
