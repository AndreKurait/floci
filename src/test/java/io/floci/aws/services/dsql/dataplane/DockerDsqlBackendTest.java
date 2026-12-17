package io.floci.aws.services.dsql.dataplane;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.dsql.model.DsqlCluster;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Docker-backed DSQL database removes, by its ID, only a container this Floci created. */
class DockerDsqlBackendTest {

    private static final String NAME = "floci-aws-dsql-abcdefghijklmnopqrstuvwxyz";

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private DockerDsqlBackend backend;

    @BeforeEach
    void setUp() {
        when(config.services().dsql().image()).thenReturn("postgres:16-alpine");
        when(config.services().dsql().dockerNetwork()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.storage().hostPersistentPath()).thenReturn(null);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(builder.build()).thenReturn(new ContainerSpec("postgres:16-alpine"));
        backend = new DockerDsqlBackend(containerBuilder, lifecycle, mock(ContainerDetector.class), config);
    }

    @Test
    void stopRemovesOnlyAContainerFlociCreatedUnderTheName() {
        backend.stop(cluster(), false);

        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(NAME), eq(true), any());
        verify(lifecycle, never()).removeIfExistsStrict(NAME);
        verify(lifecycle, never()).removeIfExistsStrict(eq(NAME), anyBoolean());
    }

    @Test
    void droppingDataRemovesTheVolumeOnlyWhenThisFlociCreatedIt() {
        when(config.storage().mode()).thenReturn("memory");

        backend.stop(cluster(), true);

        verify(lifecycle).removeOwnedVolumeStrict(NAME);
        verify(lifecycle, never()).removeVolumeStrict(anyString());
    }

    @Test
    void aStartThatFailsRemovesTheContainerItCreatedByItsId() {
        when(lifecycle.create(any())).thenReturn("cid-dsql");
        when(lifecycle.startCreated(eq("cid-dsql"), any())).thenThrow(new IllegalStateException("start failed"));

        assertThrows(IllegalStateException.class, () -> backend.start(cluster()));

        verify(lifecycle).removeIfFlociCreatedExistsStrict(eq(NAME), eq(true), any());
        verify(lifecycle).removeIfExistsStrict("cid-dsql", true);
        verify(lifecycle, never()).removeIfExistsStrict(NAME);
        verify(lifecycle, never()).removeIfExistsStrict(eq(NAME), anyBoolean());
    }

    @Test
    void aStartRefusesANameHeldByAContainerFlociDidNotCreate() {
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycle)
                .removeIfFlociCreatedExistsStrict(eq(NAME), eq(true), any());

        assertThrows(IllegalStateException.class, () -> backend.start(cluster()));

        verify(lifecycle, never()).create(any());
        verify(lifecycle, never()).removeIfExistsStrict(NAME);
        verify(lifecycle, never()).removeIfExistsStrict(eq(NAME), anyBoolean());
    }

    @Test
    void theContainerCarriesTheOwnerAndThisRunsLabelButItsVolumeKeepsItsIdentityLabels() {
        when(lifecycle.create(any())).thenReturn("cid-dsql");
        when(lifecycle.startCreated(eq("cid-dsql"), any())).thenThrow(new IllegalStateException("start failed"));

        assertThrows(IllegalStateException.class, () -> backend.start(cluster()));

        verify(builder).withLabels(argThat(labels ->
                ContainerStorageHelper.ownerIdentity(config).equals(labels.get("io.floci.owner"))
                        && "dsql".equals(labels.get("io.floci.service"))
                        && labels.get("io.floci.dsql.run") != null && !labels.get("io.floci.dsql.run").isBlank()));
        // The data volume outlives runs: it keeps exactly the identity labels it always had.
        verify(lifecycle).ensureOwnedVolume(NAME, ContainerStorageHelper.resourceIdentityLabels(
                "dsql", "abcdefghijklmnopqrstuvwxyz", "111122223333", "eu-west-1"));
        verify(lifecycle, never()).ensureVolume(anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void configuredLimitsAreCarriedAndUnsetOnesKeepTheDaemonDefault(boolean bounded) {
        when(config.services().dsql().containerMemoryMb()).thenReturn(bounded ? Optional.of(384) : Optional.empty());
        when(config.services().dsql().containerCpuUnits()).thenReturn(bounded ? Optional.of(256) : Optional.empty());
        when(lifecycle.create(any())).thenThrow(new IllegalStateException("stop once the spec is built"));

        assertThrows(IllegalStateException.class, () -> backend.start(cluster()));

        if (bounded) {
            verify(builder).withMemoryMb(384);
            verify(builder).withCpuUnits(256);
        } else {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aNonPositiveLimitFailsBeforeAnythingIsRemovedOrCreated(int limit) {
        when(config.services().dsql().containerMemoryMb()).thenReturn(Optional.of(limit));
        when(config.services().dsql().containerCpuUnits()).thenReturn(Optional.empty());

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> backend.start(cluster()));

        assertTrue(failure.getMessage().contains("container-memory-mb"), failure.getMessage());
        verify(lifecycle, never()).removeIfFlociCreatedExistsStrict(anyString(), anyBoolean(), any());
        verify(lifecycle, never()).create(any());
    }

    private static DsqlCluster cluster() {
        DsqlCluster cluster = new DsqlCluster();
        cluster.setIdentifier("abcdefghijklmnopqrstuvwxyz");
        cluster.setArn("arn:aws:dsql:eu-west-1:111122223333:cluster/abcdefghijklmnopqrstuvwxyz");
        cluster.setAccountId("111122223333");
        cluster.setRegion("eu-west-1");
        return cluster;
    }
}
