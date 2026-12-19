package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CreateVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import io.floci.aws.config.EmulatorConfig;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
 * LEGACY-15: an upstream Floci 1.5.14 to 1.6.0 labelled each RDS data volume {@code floci=true} alone and named it
 * {@code floci-rds-<6 hex>}. Upstream mounts any volume by name, so refusing one on a direct upgrade would lose data
 * upstream keeps. Such a volume is mounted and removed as this Floci's, only without a resource namespace, only under
 * that exact name, and only with no label but {@code floci=true} and the operator's own extra labels. Nothing is
 * stamped on it, and each use is logged once.
 */
class ContainerLegacy15VolumeTest {

    private static final String LEGACY = "floci-rds-a1b2c3";

    private final DockerClient docker = mock(DockerClient.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final CreateVolumeCmd create = mock(CreateVolumeCmd.class, RETURNS_SELF);
    private final ContainerLifecycleManager manager = new ContainerLifecycleManager(docker, docker,
            mock(ImageCacheService.class), mock(ContainerDetector.class), config);

    @BeforeEach
    void configureUnscopedFloci() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.port()).thenReturn(4566);
        when(docker.createVolumeCmd()).thenReturn(create);
    }

    @Test
    void aBareFlociVolumeUnderTheLegacyRdsNameIsMountedAndLoggedWithoutBeingStamped() {
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true"));

        List<String> logged = logged(() -> manager.ensureOwnedVolume(LEGACY, Map.of()));

        verify(docker, never()).createVolumeCmd();
        verify(remove, never()).exec();
        assertEquals(1, logged.size(), logged.toString());
        assertTrue(logged.get(0).contains(LEGACY) && logged.get(0).contains("LEGACY-15"), logged.get(0));
    }

    @Test
    void aBareFlociVolumeUnderTheLegacyRdsNameIsRemoved() {
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true"));

        List<String> logged = logged(() -> manager.removeOwnedVolumeStrict(LEGACY));

        verify(remove).exec();
        assertEquals(1, logged.size(), logged.toString());
    }

    @Test
    void theRetryingRemovalReportsALegacyVolumeRemovedNotKeptAsForeign() {
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true"));

        List<String> logged = logged(() -> assertEquals(ContainerLifecycleManager.VolumeRemoval.REMOVED,
                manager.removeOwnedVolumeOutcome(LEGACY)));

        verify(remove).exec();
        assertEquals(1, logged.size(), logged.toString());
        // The boolean form, built on the outcome, reports it gone too.
        RemoveVolumeCmd other = volume("floci-rds-d4e5f6", Map.of(FlociLabels.MANAGED, "true"));
        assertTrue(manager.removeOwnedVolume("floci-rds-d4e5f6"));
        verify(other).exec();
    }

    @Test
    void theRetryingRemovalStillKeepsALegacyShapedVolumeUnderANamespaceAsForeign() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("team-a"));
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true"));

        assertEquals(ContainerLifecycleManager.VolumeRemoval.KEPT_FOREIGN, manager.removeOwnedVolumeOutcome(LEGACY));

        verify(remove, never()).exec();
    }

    @Test
    void theOperatorsOwnExtraLabelsMayBeThereToo() {
        EmulatorConfig.DockerConfig.LabelEntry team = mock(EmulatorConfig.DockerConfig.LabelEntry.class);
        when(team.key()).thenReturn("com.example.team");
        when(team.value()).thenReturn("data");
        when(config.docker().extraLabels()).thenReturn(List.of(team));
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true", "com.example.team", "data"));

        manager.ensureOwnedVolume(LEGACY, Map.of());
        manager.removeOwnedVolumeStrict(LEGACY);

        verify(remove).exec();
    }

    @Test
    void withAResourceNamespaceTheLegacyVolumeIsRefusedForMountingAndRemoval() {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("team-a"));
        RemoveVolumeCmd remove = volume(LEGACY, Map.of(FlociLabels.MANAGED, "true"));

        assertThrows(IllegalStateException.class, () -> manager.ensureOwnedVolume(LEGACY, Map.of()));
        assertThrows(IllegalStateException.class, () -> manager.removeOwnedVolumeStrict(LEGACY));

        verify(remove, never()).exec();
    }

    @Test
    void anyOtherLabelIsRefused() {
        EmulatorConfig.DockerConfig.LabelEntry team = mock(EmulatorConfig.DockerConfig.LabelEntry.class);
        when(team.key()).thenReturn("com.example.team");
        when(team.value()).thenReturn("data");
        when(config.docker().extraLabels()).thenReturn(List.of(team));
        for (Map<String, String> labels : List.of(
                Map.of(FlociLabels.MANAGED, "true", "com.example.owner", "payments"),
                Map.of(FlociLabels.MANAGED, "true", "com.example.team", "other"),
                Map.of(FlociLabels.MANAGED, "true", FlociLabels.EMULATOR, "floci-gcp"),
                Map.of(FlociLabels.MANAGED, "false"),
                Map.of("com.example.team", "data"),
                Map.<String, String>of())) {
            RemoveVolumeCmd remove = volume(LEGACY, labels);

            assertThrows(IllegalStateException.class, () -> manager.ensureOwnedVolume(LEGACY, Map.of()), labels.toString());
            assertThrows(IllegalStateException.class, () -> manager.removeOwnedVolumeStrict(LEGACY), labels.toString());
            verify(remove, never()).exec();
        }
    }

    @Test
    void anyOtherNameIsRefused() {
        for (String name : List.of("floci-aws-rds-a1b2c3", "floci-rds-a1b2c", "floci-rds-a1b2c3d", "floci-rds-A1B2C3",
                "floci-docdb-a1b2c3", "floci-neptune-a1b2c3", "floci-rds-db1", "floci-rds-team-a-a1b2c3")) {
            RemoveVolumeCmd remove = volume(name, Map.of(FlociLabels.MANAGED, "true"));

            assertThrows(IllegalStateException.class, () -> manager.ensureOwnedVolume(name, Map.of()), name);
            assertThrows(IllegalStateException.class, () -> manager.removeOwnedVolumeStrict(name), name);
            verify(remove, never()).exec();
        }
    }

    @Test
    void thisFlocisOwnVolumeIsNotLoggedAsLegacy() {
        volume(LEGACY, FlociLabels.defaultLabels("aws", ""));

        assertEquals(List.of(), logged(() -> manager.ensureOwnedVolume(LEGACY, Map.of())));
    }

    /** Stubs an existing volume and returns its remove command. */
    private RemoveVolumeCmd volume(String name, Map<String, String> labels) {
        InspectVolumeCmd inspect = mock(InspectVolumeCmd.class);
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getName()).thenReturn(name);
        when(volume.getLabels()).thenReturn(labels);
        doReturn(volume).when(inspect).exec();
        when(docker.inspectVolumeCmd(name)).thenReturn(inspect);
        RemoveVolumeCmd remove = mock(RemoveVolumeCmd.class);
        when(docker.removeVolumeCmd(name)).thenReturn(remove);
        return remove;
    }

    /** The INFO lines naming LEGACY-15 that {@code action} logs. */
    private static List<String> logged(Runnable action) {
        List<String> lines = new ArrayList<>();
        Logger logger = Logger.getLogger(ContainerLifecycleManager.class.getName());
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                String line = record.getMessage() + " " + Arrays.toString(record.getParameters());
                if (line.contains("LEGACY-15")) {
                    lines.add(line);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            action.run();
        } finally {
            logger.removeHandler(handler);
        }
        return lines;
    }
}
