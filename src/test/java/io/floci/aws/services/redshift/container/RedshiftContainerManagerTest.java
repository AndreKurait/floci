package io.floci.aws.services.redshift.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.ExecInput;
import io.floci.aws.services.redshift.RedshiftDbIdentityProvisioner;
import io.floci.aws.services.redshift.TempGroupGrantTracker;
import io.floci.aws.services.redshift.TempRolePasswordTracker;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.testutil.LogCapture;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftContainerManagerTest {

    @Test
    void pauseStopsButNeverRemovesTheDataBearingContainer() {
        // With nothing registered, pause looks the name up and stops only a container Floci created, by its ID.
        when(lifecycleManager.flociCreatedContainerId(eq("floci-aws-redshift-" + ACCOUNT_ID + "-warehouse"), any()))
                .thenReturn(Optional.of("cont-warehouse"));
        StopContainerCmd command = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd("cont-warehouse")).thenReturn(command);
        manager.pause(ACCOUNT_ID, "warehouse");
        verify(command).withTimeout(30);
        verify(command).exec();
        verify(dockerClient, never()).stopContainerCmd("floci-aws-redshift-" + ACCOUNT_ID + "-warehouse");
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
    }

    @Test
    void pauseNeverStopsAContainerFlociDidNotCreate() {
        when(lifecycleManager.flociCreatedContainerId(eq("floci-aws-redshift-" + ACCOUNT_ID + "-warehouse"), any()))
                .thenThrow(new IllegalStateException("name held by a container Floci did not create"));

        assertThrows(IllegalStateException.class, () -> manager.pause(ACCOUNT_ID, "warehouse"));

        verify(dockerClient, never()).stopContainerCmd(anyString());
    }

    @Test
    void pausePropagatesDockerFailure() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("cont-warehouse"));
        StopContainerCmd command = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd(anyString())).thenReturn(command);
        doThrow(new IllegalStateException("daemon unavailable")).when(command).exec();
        assertThrows(IllegalStateException.class, () -> manager.pause(ACCOUNT_ID, "warehouse"));
    }

    @Test
    void resumeNeverReplacesAMissingContainerWithAnEmptyDatabase() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.empty());
        assertThrows(AwsException.class, () -> manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev"));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void resumeAdoptsTheSameContainerAndRefreshesItsBackendEndpoint() {
        when(lifecycleManager.flociCreatedContainerId(eq("floci-aws-redshift-" + ACCOUNT_ID + "-warehouse"), any()))
                .thenReturn(Optional.of("original"));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("new-host", 5433))));

        RedshiftContainerHandle handle = manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev");

        assertEquals("original", handle.getContainerId());
        assertEquals("new-host", handle.getHost());
        assertEquals(5433, handle.getPort());
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    /** The container may be one in which an earlier version let everybody read the password hashes. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAdoptedContainerIsReadyOnceTheCatalogIsClosed(boolean resumed) {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("original"));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("localhost", 5433))));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "original", 0, "", "");

        if (resumed) {
            manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev");
        } else {
            manager.adoptOrStart(ACCOUNT_ID, "warehouse", "admin", "pass");
        }

        assertEquals(List.of("sh", "-c", RedshiftContainerManager.CATALOG_PRIVILEGES_SCRIPT, "sh", "admin", "dev"),
                commands.getLast());
    }

    @Test
    void aContainerWhoseCatalogStaysOpenIsNotReadyAndIsKept() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("original"));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("localhost", 5433))));
        // The first command waits for the server.
        ContainerExecStubs.completeEveryExec(dockerClient, "original", List.of(0L, 123L), "", "");

        assertThrows(IllegalStateException.class, () -> manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev"));

        manager.rollbackStartup(ACCOUNT_ID, "warehouse");
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"adopt", "readiness", "proxy"})
    void startupRollbackPreservesAdoptedDataAndExplicitStopStillRemovesIt(String failureStage) throws IOException {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-survivor";
        when(lifecycleManager.flociCreatedContainerId(eq(name), any())).thenReturn(Optional.of("cont-survivor"));
        Closeable stream = mock(Closeable.class);
        if ("adopt".equals(failureStage)) {
            when(lifecycleManager.adopt(eq("cont-survivor"), any(), any()))
                    .thenThrow(new IllegalStateException("adoption failed"));
            assertThrows(IllegalStateException.class,
                    () -> manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass"));
        } else {
            when(lifecycleManager.adopt(eq("cont-survivor"), any(), any())).thenReturn(
                    new ContainerInfo("cont-survivor", Map.of(5432, new EndpointInfo("localhost", 5432))));
            when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(stream);
            if ("readiness".equals(failureStage)) {
                when(dockerClient.execCreateCmd(anyString())).thenThrow(new IllegalStateException("not ready"));
                Thread.currentThread().interrupt();
                try {
                    assertThrows(IllegalStateException.class,
                            () -> manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass"));
                } finally {
                    Thread.interrupted();
                }
            } else {
                manager.adoptOrStart(ACCOUNT_ID, "survivor", "admin", "pass");
            }
        }

        manager.rollbackStartup(ACCOUNT_ID, "survivor");
        manager.rollbackStartup(ACCOUNT_ID, "survivor");

        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        assertTrue(manager.getContainer(ACCOUNT_ID, "survivor").isEmpty());
        if (!"adopt".equals(failureStage)) {
            verify(stream).close();
        }
        manager.stop(ACCOUNT_ID, "survivor");
        verify(lifecycleManager).removeIfExistsStrict("cont-survivor", true);
    }


    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerLogStreamer logStreamer;
    private ContainerDetector containerDetector;
    private EmulatorConfig config;
    private DockerClient dockerClient;
    private RedshiftContainerManager manager;

    @BeforeEach
    void setUp() {
        containerBuilder = mock(ContainerBuilder.class);
        // Echoes its input, so a test sees which network the manager asked to resolve.
        when(containerBuilder.resolveDockerNetwork(any())).thenAnswer(inv -> inv.<Optional<String>>getArgument(0).map(n -> "resolved:" + n));
        lifecycleManager = mock(ContainerLifecycleManager.class);
        logStreamer = mock(ContainerLogStreamer.class);
        containerDetector = mock(ContainerDetector.class);
        config = mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        dockerClient = mock(DockerClient.class);

        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(config.services().redshift().imageVersion()).thenReturn("postgres:16-alpine");
        when(config.services().redshift().dockerNetwork()).thenReturn(Optional.empty());
        when(config.defaultRegion()).thenReturn("us-east-1");

        // Default mock for execCreateCmd/execStartCmd/inspectExecCmd to make waitForReady succeed instantly
        ExecCreateCmd defaultCreateCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse defaultCreateResponse = mock(ExecCreateCmdResponse.class);
        when(defaultCreateResponse.getId()).thenReturn("exec-default");
        when(defaultCreateCmd.exec()).thenReturn(defaultCreateResponse);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(defaultCreateCmd);

        ExecStartCmd defaultStartCmd = mock(ExecStartCmd.class);
        when(defaultStartCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd(anyString())).thenReturn(defaultStartCmd);

        InspectExecCmd defaultInspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse defaultInspectResponse = mock(InspectExecResponse.class);
        when(defaultInspectResponse.getExitCodeLong()).thenReturn(0L);
        when(defaultInspectCmd.exec()).thenReturn(defaultInspectResponse);
        when(dockerClient.inspectExecCmd(anyString())).thenReturn(defaultInspectCmd);

        CopyArchiveToContainerCmd defaultCopyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(defaultCopyCmd);

        manager = new RedshiftContainerManager(
                containerBuilder,
                lifecycleManager,
                logStreamer,
                containerDetector,
                NOBODY_SIGNED_IN,
                config
        );
    }

    private static final String ACCOUNT_ID = "111111111111";
    private static final RedshiftDbIdentityProvisioner NOBODY_SIGNED_IN = new RedshiftDbIdentityProvisioner(
            new TempGroupGrantTracker(), new TempRolePasswordTracker());

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void backendSpecPreservesUnsetLimitsAndCarriesConfiguredQuotas(boolean bounded) {
        when(config.services().redshift().containerMemoryMb()).thenReturn(bounded ? Optional.of(512) : Optional.empty());
        when(config.services().redshift().containerCpuUnits()).thenReturn(bounded ? Optional.of(512) : Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        ContainerBuilder realBuilder = new ContainerBuilder(config, mock(DockerHostResolver.class), null);
        RedshiftContainerManager realManager = new RedshiftContainerManager(
                realBuilder, lifecycleManager, logStreamer, containerDetector, NOBODY_SIGNED_IN, config);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));

        realManager.start(ACCOUNT_ID, "warehouse", "admin", "pass");

        ArgumentCaptor<ContainerSpec> captured = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStartEphemeral(captured.capture());
        ContainerSpec spec = captured.getValue();
        assertEquals(bounded ? Long.valueOf(512L * 1024 * 1024) : null, spec.memoryBytes());
        assertEquals(bounded ? Long.valueOf(500_000_000L) : null, spec.nanoCpus());
        assertEquals(List.of(5432), spec.loopbackPortBindings());
        assertTrue(spec.mounts().isEmpty());
        assertTrue(spec.binds().isEmpty());
        assertEquals("redshift", spec.labels().get("io.floci.service"));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidMemoryLimitCannotStopAnExistingBackend(int limit) {
        when(config.services().redshift().containerMemoryMb()).thenReturn(Optional.of(limit));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> manager.start(ACCOUNT_ID, "warehouse", "admin", "pass"));

        assertTrue(failure.getMessage().contains("container-memory-mb"));
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void invalidCpuLimitCannotStopAnExistingBackend(int limit) {
        when(config.services().redshift().containerCpuUnits()).thenReturn(Optional.of(limit));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> manager.start(ACCOUNT_ID, "warehouse", "admin", "pass"));

        assertTrue(failure.getMessage().contains("container-cpu-units"));
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void takeSnapshotContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.takeSnapshot(ACCOUNT_ID, "non-existent-cluster", "admin", "dev", Path.of("dummy.sql")));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.restoreSnapshot(ACCOUNT_ID, "non-existent-cluster", "admin", "dev", Path.of("dummy.sql")));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void createSnapshotNullCluster() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.createSnapshot(ACCOUNT_ID, null, Path.of("dummy.sql")));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotNullCluster() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.restoreSnapshot(ACCOUNT_ID, (Cluster) null, Path.of("dummy.sql")));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    // Catches: a Redshift cluster's container without its io.floci.service label, which leaves it outside
    // floci.docker.service-max-containers.redshift and its InsufficientClusterCapacity error.
    @Test
    void theClusterContainerCarriesTheRedshiftServiceLabel() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        verify(specBuilder).withLabels(argThat(labels -> "redshift".equals(labels.get("io.floci.service"))
                && "test-cluster".equals(labels.get("io.floci.resource-id"))));
    }

    /** The owner label lets a later start remove this deployment's leftover, and only that, by its ID. */
    @Test
    void theClusterContainerCarriesThisDeploymentsOwnerLabel() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        verify(specBuilder).withLabels(argThat(labels ->
                ContainerStorageHelper.ownerIdentity(config).equals(labels.get("io.floci.owner"))));
    }

    @Test
    void startRefusesANameHeldByAContainerFlociDidNotCreate() {
        doThrow(new IllegalStateException("name held by a container Floci did not create")).when(lifecycleManager)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster"), eq(true), any());

        assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass"));

        verify(lifecycleManager, never()).createAndStartEphemeral(any());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster", true);
    }

    /** One that Floci could not start again still has the data, and one of another Floci is not the cluster's. */
    @Test
    void aContainerIsThereWhetherOrNotItIsHeldHere() {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        assertFalse(manager.hasContainer(ACCOUNT_ID, "test-cluster"));
        when(lifecycleManager.ownContainerId(eq(name), any())).thenReturn(Optional.of("left-id"));
        assertTrue(manager.hasContainer(ACCOUNT_ID, "test-cluster"));

        when(containerBuilder.newContainer(anyString()))
                .thenReturn(mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertFalse(manager.hasContainer(ACCOUNT_ID, "test-cluster"), "the one that is held has gone");
        when(lifecycleManager.ownContainerId(eq("cont-123"), any())).thenReturn(Optional.of("cont-123"));
        assertTrue(manager.hasContainer(ACCOUNT_ID, "test-cluster"));

        RedshiftContainerManager onSharedDaemon = new RedshiftContainerManager(containerBuilder,
                SharedDaemon.lifecycleOn(SharedDaemon.holdingAnotherFlocis(name, "redshift")), logStreamer,
                containerDetector, NOBODY_SIGNED_IN, config);
        assertFalse(onSharedDaemon.hasContainer(ACCOUNT_ID, "test-cluster"));
    }

    /** With no registered or adopted container, stop removes only a container this Floci created under the name. */
    @Test
    void stopWithNothingRegisteredRemovesOnlyAContainerFlociCreated() {
        when(lifecycleManager.ownContainerId(eq("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster"), any()))
                .thenReturn(Optional.of("left-id"));

        manager.stop(ACCOUNT_ID, "test-cluster");

        verify(lifecycleManager).removeIfExistsStrict("left-id", true);
        verify(lifecycleManager, times(1)).removeIfExistsStrict(anyString(), anyBoolean());
    }

    // Catches: a delete or a reset that another Floci's container under the cluster's name fails for good, or anything
    // that removes that container, such as the rollback of the refused start.
    @Test
    void anotherFlocisContainerUnderTheClustersNameStaysAndFailsOnlyAStart() {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        DockerClient docker = SharedDaemon.holdingAnotherFlocis(name, "redshift");
        RedshiftContainerManager onSharedDaemon = new RedshiftContainerManager(containerBuilder,
                SharedDaemon.lifecycleOn(docker), logStreamer, containerDetector, NOBODY_SIGNED_IN, config);

        SharedDaemon.assertLeavesAlone(docker, name, () -> onSharedDaemon.stop(ACCOUNT_ID, "test-cluster"));
        SharedDaemon.assertLeavesAlone(docker, name, () -> onSharedDaemon.stopForReset(ACCOUNT_ID, "test-cluster"));
        SharedDaemon.assertRefusesToStart(docker, name,
                () -> onSharedDaemon.start(ACCOUNT_ID, "test-cluster", "admin", "pass"));
        onSharedDaemon.rollbackStartup(ACCOUNT_ID, "test-cluster");
        verify(docker, never()).removeContainerCmd(anyString());
    }

    // Catches: a refused start, or its rollback, that takes the database another state directory keeps; and a delete
    // that leaves the container of a cluster on record, whose directory may have been copied since.
    @Test
    void whatAnotherStateDirectoryKeepsStaysAtAStartAndGoesWithItsRecord() {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        Map<String, String> left = Map.of(ContainerStorageHelper.SERVICE_LABEL, "redshift",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        Map<String, String> kept = new HashMap<>(left);
        kept.put(ContainerStorageHelper.STATE_LABEL, "0".repeat(32));
        DockerClient docker = SharedDaemon.holding(name, kept);
        RedshiftContainerManager onSharedDaemon = new RedshiftContainerManager(containerBuilder,
                SharedDaemon.lifecycleOn(docker), logStreamer, containerDetector, NOBODY_SIGNED_IN, config);

        SharedDaemon.assertRefusesToStart(docker, name,
                () -> onSharedDaemon.start(ACCOUNT_ID, "test-cluster", "admin", "pass"));
        onSharedDaemon.rollbackStartup(ACCOUNT_ID, "test-cluster");
        verify(docker, never()).removeContainerCmd(anyString());
        onSharedDaemon.stop(ACCOUNT_ID, "test-cluster");
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);

        DockerClient ownLeftover = SharedDaemon.holding(name, left);
        when(containerBuilder.newContainer(anyString())).thenThrow(new IllegalStateException("the name is free"));
        assertEquals("the name is free", assertThrows(IllegalStateException.class,
                () -> new RedshiftContainerManager(containerBuilder, SharedDaemon.lifecycleOn(ownLeftover), logStreamer,
                        containerDetector, NOBODY_SIGNED_IN, config)
                        .start(ACCOUNT_ID, "test-cluster", "admin", "pass")).getMessage());
        verify(ownLeftover).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    // Catches: a seeded container that is removed, a cluster's or a workgroup's; and one that this run made under the
    // name after the seeded one had gone, and that is kept.
    @ParameterizedTest
    @ValueSource(strings = {"warehouse", "serverless_us-east-1_reports"})
    void aSeededContainerIsKeptAndTheNextOneOfItsNameIsNot(String cluster) {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("seeded"));
        when(lifecycleManager.adopt(eq("seeded"), any(), any())).thenReturn(
                new ContainerInfo("seeded", Map.of(5432, new EndpointInfo("localhost", 6000))));
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd("seeded")).thenReturn(stop);
        manager.seeded(ACCOUNT_ID, cluster);
        manager.adoptOrStart(ACCOUNT_ID, cluster, "admin", "pass");

        manager.stop(ACCOUNT_ID, cluster);

        verify(stop).exec();
        assertEquals(Set.of(), manager.clusterIdentifiers(ACCOUNT_ID));
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("made", Map.of(5432, new EndpointInfo("localhost", 5432))));
        assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, cluster, "admin", "pass"));
        manager.rollbackStartup(ACCOUNT_ID, cluster);
        verify(lifecycleManager, never()).removeIfFlociCreatedExistsStrict(anyString(), anyBoolean(), any());

        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.empty());
        manager.start(ACCOUNT_ID, cluster, "admin", "pass");
        manager.stop(ACCOUNT_ID, cluster);

        verify(lifecycleManager).removeIfExistsStrict("made", true);
        verify(lifecycleManager, never()).removeIfExistsStrict("seeded", true);
    }

    // Catches: a seeded container that somebody has removed by hand, and that every delete and reset then asks for.
    @Test
    void aSeededContainerThatIsGoneIsNotHeldAnyMore() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("seeded"));
        when(lifecycleManager.adopt(eq("seeded"), any(), any())).thenReturn(
                new ContainerInfo("seeded", Map.of(5432, new EndpointInfo("localhost", 6000))));
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        when(dockerClient.stopContainerCmd("seeded")).thenReturn(stop);
        when(stop.exec()).thenThrow(new NotFoundException("No such container: seeded"));
        manager.seeded(ACCOUNT_ID, "warehouse");
        manager.adoptOrStart(ACCOUNT_ID, "warehouse", "admin", "pass");

        manager.stop(ACCOUNT_ID, "warehouse");

        assertEquals(Set.of(), manager.clusterIdentifiers(ACCOUNT_ID));
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.empty());
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("made", Map.of(5432, new EndpointInfo("localhost", 5432))));
        assertEquals("made", manager.start(ACCOUNT_ID, "warehouse", "admin", "pass").getContainerId());
    }

    // Catches: a recovery whose look at the cluster's container fails, as while Docker is busy, and whose rollback
    // finds the container a moment later and removes it with the only copy of the data.
    @Test
    void aContainerThatTheRecoveryCouldNotLookAtStays() {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        DockerClient docker = SharedDaemon.holding(name, Map.of(ContainerStorageHelper.SERVICE_LABEL, "redshift",
                ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)));
        InspectContainerCmd look = docker.inspectContainerCmd(name);
        when(docker.inspectContainerCmd(name)).thenThrow(new InternalServerErrorException("busy")).thenReturn(look);
        RedshiftContainerManager onSharedDaemon = new RedshiftContainerManager(containerBuilder,
                SharedDaemon.lifecycleOn(docker), logStreamer, containerDetector, NOBODY_SIGNED_IN, config);

        assertThrows(IllegalStateException.class,
                () -> onSharedDaemon.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass"));
        onSharedDaemon.rollbackStartup(ACCOUNT_ID, "test-cluster");

        verify(docker, never()).removeContainerCmd(anyString());
        assertTrue(onSharedDaemon.hasContainer(ACCOUNT_ID, "test-cluster"));
    }

    @Test
    void standaloneFlociPublishesThePostgresBackendOnlyOnLoopback() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        verify(specBuilder).withLoopbackPortBinding(5432, 0);
        verify(specBuilder, never()).withDynamicPort(5432);
    }

    @ParameterizedTest
    @ValueSource(strings = {"no file", "rw-r--r--", "rw-------"})
    void takeSnapshotSuccess(String before) throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals("cont-123", handle.getContainerId());
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());

        String users = "CREATE ROLE admin;\nCREATE ROLE \"caf\u00e9\";\n";
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "cont-123", 0,
                Base64.getMimeEncoder().encodeToString(users.getBytes(StandardCharsets.UTF_8)) + "\n", "");

        // mock copyArchiveFromContainerCmd
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class, Mockito.RETURNS_SELF);
        byte[] tarBytes = "-- PostgreSQL dump\nCREATE TABLE foo (id int);\n".getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
            TarArchiveEntry entry = new TarArchiveEntry("dump.sql");
            entry.setSize(tarBytes.length);
            tar.putArchiveEntry(entry);
            tar.write(tarBytes);
            tar.closeArchiveEntry();
        }
        when(copyCmd.exec()).thenReturn(new ByteArrayInputStream(bos.toByteArray()));
        when(dockerClient.copyArchiveFromContainerCmd("cont-123", "/tmp/dump.sql")).thenReturn(copyCmd);

        Path tempFile = Files.createTempFile("test-take-snapshot", ".sql");
        if (before.startsWith("rw")) {
            Files.writeString(tempFile, "a longer text than the dump that takes its place ".repeat(20));
            Files.setPosixFilePermissions(tempFile, PosixFilePermissions.fromString(before));
        } else {
            Files.delete(tempFile);
        }
        try {
            manager.takeSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev", tempFile);
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(tempFile)),
                    "a dump has the password hashes of the users");
            String dump = Files.readString(tempFile, StandardCharsets.ISO_8859_1);
            assertTrue(dump.endsWith("\n-- PostgreSQL dump\nCREATE TABLE foo (id int);\n"), dump);
            assertEquals(1, dump.lines().filter(line -> line.startsWith("-- Floci: ")).count());
            DumpedRoles dumped = DumpedRoles.of(dump, null);
            assertEquals("admin", dumped.superuser());
            assertEquals(users, new String(dumped.roles().getBytes(StandardCharsets.ISO_8859_1),
                    StandardCharsets.UTF_8));
            assertEquals("-- PostgreSQL dump\nCREATE TABLE foo (id int);\n", dumped.dump());
            assertEquals("pg_dump", commands.getFirst().getFirst());
            assertTrue(commands.getLast().get(2).contains("pg_dumpall"), commands.toString());
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    /** Without its users nobody could restore it as it was. */
    @Test
    void takeSnapshotFailsWhenTheUsersCannotBeDumped() {
        when(containerBuilder.newContainer(anyString()))
                .thenReturn(mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432))));
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        ContainerExecStubs.completeEveryExec(dockerClient, "cont-123", List.of(0L, 1L), "", "pg_dumpall: error: no");

        AwsException ex = assertThrows(AwsException.class, () ->
                manager.takeSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev", Path.of("dummy.sql")));

        assertEquals("InternalFailure", ex.getErrorCode());
        assertTrue(ex.getMessage().endsWith("pg_dumpall: error: no"), ex.getMessage());
        assertFalse(Files.exists(Path.of("dummy.sql")));
    }

    @Test
    void takeSnapshotFailureExitCode() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-fail");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            byte[] err = "pg_dump: error: connection failed".getBytes(StandardCharsets.UTF_8);
            adapter.onNext(new Frame(StreamType.STDERR, err));
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-fail")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(1L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-fail")).thenReturn(inspectCmd);

        AwsException ex = assertThrows(AwsException.class, () ->
                manager.takeSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",Path.of("dummy.sql")));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    @Test
    void restoreSnapshotEmptyDump() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Should return cleanly without touching dockerClient
        manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",Path.of("non-existent-dump.sql"));
        manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",(Path) null);
    }

    @Test
    void restoreSnapshotSuccess() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Mock copyArchiveToContainerCmd
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("cont-123")).thenReturn(copyCmd);

        // Mock docker exec for psql
        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-restore");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-restore")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-restore")).thenReturn(inspectCmd);

        Path tempFile = Files.createTempFile("test-restore-snapshot", ".sql");
        try {
            manager.restoreSnapshot(ACCOUNT_ID, "test-cluster", "admin", "dev",tempFile);
            verify(dockerClient, Mockito.times(2)).copyArchiveToContainerCmd("cont-123");
            verify(dockerClient, Mockito.times(4)).execCreateCmd("cont-123");
        } finally {
            Files.deleteIfExists(tempFile);
        }
    }

    @Test
    void stopRemovesContainer() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());

        clearInvocations(lifecycleManager);
        manager.stop(ACCOUNT_ID, "test-cluster");
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isEmpty());
        verify(lifecycleManager).removeIfExistsStrict("cont-123", true);
    }

    @Test
    void startRemovesStaleContainerBeforeCreating() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // A container left under the fixed name by an earlier run would make createAndStart fail with a name conflict
        // It goes only when this Floci created it, by its inspected ID, never by the name itself.
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).removeIfFlociCreatedExistsStrict(
                eq("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster"), eq(true), any());
        order.verify(lifecycleManager).createAndStartEphemeral(any());
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster", true);
        // A legacy-named container may still hold a cluster's data.
        verify(lifecycleManager, never()).removeIfExistsStrict("floci-redshift-" + ACCOUNT_ID + "-test-cluster", true);
    }

    @Test
    void startConfiguresMaxConnectionsByNodeTypeAndServerless() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=500"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "dc2-cluster", "admin", "pass", "dev", "dc2.large");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=500"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "dc2-8x-cluster", "admin", "pass", "dev", "dc2.8xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-cluster", "admin", "pass", "dev", "ra3.xlplus");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-4x-cluster", "admin", "pass", "dev", "ra3.4xlplus");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "ra3-16x-cluster", "admin", "pass", "dev", "ra3.16xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "rg-cluster", "admin", "pass", "dev", "rg.xlarge");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
        clearInvocations(specBuilder);

        manager.start(ACCOUNT_ID, "serverless_us-east-1_analytics-wg", "admin", "pass", "analytics", "serverless");
        verify(specBuilder).withCmd(List.of("postgres", "-c", "allow_system_table_mods=on", "-c", "max_connections=2000"));
    }

    @Test
    void maxConnectionsResolvesCorrectLimits() {
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", null));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", ""));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", "dc2.large"));
        assertEquals(500, RedshiftContainerManager.maxConnections("my-cluster", "ds2.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "dc2.8xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.xlplus"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.4xlplus"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.4xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "ra3.16xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "rg.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "rg2.xlarge"));
        assertEquals(2000, RedshiftContainerManager.maxConnections("my-cluster", "serverless"));
    }

    @Test
    void sameClusterIdentifierAcrossAccountsDoesNotCollide() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo infoA = new ContainerInfo("cont-account-a", Map.of(5432, new EndpointInfo("localhost", 5432)));
        ContainerInfo infoB = new ContainerInfo("cont-account-b", Map.of(5432, new EndpointInfo("localhost", 5433)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(infoA, infoB);

        String otherAccountId = "222222222222";
        manager.start(ACCOUNT_ID, "shared-id", "admin", "pass");
        manager.start(otherAccountId, "shared-id", "admin", "pass");

        // Both accounts keep their own running container despite the shared cluster identifier
        assertTrue(manager.getContainer(ACCOUNT_ID, "shared-id").isPresent());
        assertTrue(manager.getContainer(otherAccountId, "shared-id").isPresent());
        assertEquals("cont-account-a", manager.getContainer(ACCOUNT_ID, "shared-id").get().getContainerId());
        assertEquals("cont-account-b", manager.getContainer(otherAccountId, "shared-id").get().getContainerId());
    }

    @Test
    void adoptOrStartAdoptsExistingContainerInsteadOfRecreatingIt() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.flociCreatedContainerId(eq(containerName), any())).thenReturn(Optional.of("cont-existing"));
        ContainerInfo adopted = new ContainerInfo("cont-existing", Map.of(5432, new EndpointInfo("localhost", 6000)));
        when(config.services().redshift().dockerNetwork()).thenReturn(Optional.of("redshift-net"));
        when(lifecycleManager.adopt(eq("cont-existing"), any(), eq(Optional.of("resolved:redshift-net")))).thenReturn(adopted);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");

        assertEquals("cont-existing", handle.getContainerId());
        assertEquals(6000, handle.getPort());
        assertTrue(manager.getContainer(ACCOUNT_ID, "test-cluster").isPresent());
        // The surviving container retains its anonymous PostgreSQL volume. A replacement
        // would start with an empty volume, so adoption must preserve the container.
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
    }

    /**
     * Adoption starts, execs into and later removes the container: only one this Floci created is adopted. A
     * container whose labels say otherwise is refused and kept, never adopted, started or removed.
     */
    @Test
    void adoptOrStartRefusesAContainerFlociDidNotCreate() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.flociCreatedContainerId(eq(containerName), any()))
                .thenThrow(new IllegalStateException("name held by a container Floci did not create"));

        assertThrows(IllegalStateException.class, () -> manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass"));

        verify(lifecycleManager, never()).adopt(any(), any(), any());
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), eq(true));
        verify(lifecycleManager, never()).findByName(anyString());
    }

    @Test
    void resumeRefusesAContainerFlociDidNotCreate() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any()))
                .thenThrow(new IllegalStateException("name held by a container Floci did not create"));

        assertThrows(IllegalStateException.class, () -> manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev"));

        verify(lifecycleManager, never()).adopt(any(), any(), any());
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    /**
     * The adoption rule, as EKS restore has it: Floci's redshift service label, no other deployment's owner (a
     * node from before owner labels carries none and is still adopted), and this resource namespace when set.
     */
    @Test
    void adoptionAcceptsOnlyThisFlocisRedshiftContainers() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.flociCreatedContainerId(eq(containerName), any())).thenReturn(Optional.empty());
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-fresh", Map.of(5432, new EndpointInfo("localhost", 5432))));

        manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Predicate<Map<String, String>>> adoptable = ArgumentCaptor.forClass(Predicate.class);
        verify(lifecycleManager).flociCreatedContainerId(eq(containerName), adoptable.capture());
        String owner = ContainerStorageHelper.ownerIdentity(config);
        assertTrue(adoptable.getValue().test(Map.of("io.floci.service", "redshift")));
        assertTrue(adoptable.getValue().test(Map.of("io.floci.service", "redshift", "io.floci.owner", owner)));
        assertFalse(adoptable.getValue().test(Map.of()));
        assertFalse(adoptable.getValue().test(Map.of("com.example.team", "payments")));
        assertFalse(adoptable.getValue().test(Map.of("io.floci.service", "rds", "io.floci.owner", owner)));
        assertFalse(adoptable.getValue().test(Map.of("io.floci.service", "redshift", "io.floci.owner", owner + "9")));
    }

    /** What Floci 2.2.0 to 2.5.0 gave a cluster's container: the default labels alone. */
    private static final Map<String, String> LABELS_OF_2_5_0 = Map.of("floci", "true", "floci_emulator", "floci-aws");

    /** What looks for the container of a cluster on record. */
    private enum ByRecord {
        RECOVERY(manager -> manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass")),
        RESUME(manager -> manager.resume(ACCOUNT_ID, "test-cluster", "admin", "dev")),
        PAUSE(manager -> manager.pause(ACCOUNT_ID, "test-cluster")),
        LOOK(manager -> manager.hasContainer(ACCOUNT_ID, "test-cluster")),
        DELETE(manager -> manager.stop(ACCOUNT_ID, "test-cluster")),
        RESET(manager -> manager.stopForReset(ACCOUNT_ID, "test-cluster"));

        private final Consumer<RedshiftContainerManager> call;

        ByRecord(Consumer<RedshiftContainerManager> call) {
            this.call = call;
        }
    }

    // Catches: an upgrade after which a cluster's own container is another's: its data out of reach, or left behind by
    // a delete.
    @ParameterizedTest
    @EnumSource(ByRecord.class)
    void aRecordFindsTheContainerThatAnEarlierVersionMade(ByRecord look) {
        assertTrue(takes(look, LABELS_OF_2_5_0));
        assertTrue(takes(look, with(LABELS_OF_2_5_0, "io.floci.service", "redshift")), "2.6.0 to 2.8.0");

        assertFalse(takes(look, Map.of()));
        assertFalse(takes(look, Map.of("floci", "true")));
        assertFalse(takes(look, Map.of("floci", "true", "floci_emulator", "floci-gcp")));
        assertFalse(takes(look, with(LABELS_OF_2_5_0, "floci_namespace", "team-b")));
        assertFalse(takes(look, with(LABELS_OF_2_5_0, "io.floci.service", "rds")));
        assertFalse(takes(look, with(LABELS_OF_2_5_0, "io.floci.owner", "another-floci")));

        when(config.docker().resourceNamespace()).thenReturn(Optional.of("team-a"));
        assertTrue(takes(look, with(LABELS_OF_2_5_0, "floci_namespace", "team-a")));
        assertFalse(takes(look, with(LABELS_OF_2_5_0, "floci_namespace", "team-b")));
        assertFalse(takes(look, LABELS_OF_2_5_0));
    }

    private boolean takes(ByRecord look, Map<String, String> labels) {
        Answer<?> answer = ask ->
                fail(ask.<Predicate<Map<String, String>>>getArgument(1).test(labels) ? "taken" : "refused");
        doAnswer(answer).when(lifecycleManager).flociCreatedContainerId(anyString(), any());
        doAnswer(answer).when(lifecycleManager).ownContainerId(anyString(), any());
        return "taken".equals(assertThrows(AssertionError.class, () -> look.call.accept(manager)).getMessage());
    }

    private static Map<String, String> with(Map<String, String> labels, String key, String value) {
        Map<String, String> more = new HashMap<>(labels);
        more.put(key, value);
        return more;
    }

    // Catches: a new cluster that removes such a container, which no record names, so that it may be the only copy of
    // what another state directory has on record.
    @Test
    void aNewClusterTakesNoContainerThatAnEarlierVersionMade() {
        String name = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        DockerClient docker = SharedDaemon.holding(name, LABELS_OF_2_5_0);
        RedshiftContainerManager onSharedDaemon = new RedshiftContainerManager(containerBuilder,
                SharedDaemon.lifecycleOn(docker), logStreamer, containerDetector, NOBODY_SIGNED_IN, config);

        SharedDaemon.assertRefusesToStart(docker, name,
                () -> onSharedDaemon.start(ACCOUNT_ID, "test-cluster", "admin", "pass"));

        onSharedDaemon.stop(ACCOUNT_ID, "test-cluster");
        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    @Test
    void adoptOrStartFallsBackToStartWhenNoExistingContainer() {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.flociCreatedContainerId(eq(containerName), any())).thenReturn(Optional.empty());
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-fresh", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");

        assertEquals("cont-fresh", handle.getContainerId());
        verify(lifecycleManager, never()).adopt(any(), any(), any());
    }

    @Test
    void alterUserPasswordSuccess() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-alter");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-alter")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-alter")).thenReturn(inspectCmd);

        manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", "NewSecret1");

        verify(dockerClient, Mockito.times(4)).execCreateCmd("cont-123");
        // The statement reaches psql through the exec's environment: Docker records an exec's command line.
        List<List<String>> commandLines = Mockito.mockingDetails(createCmd).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("withCmd"))
                .map(invocation -> List.of((String[]) invocation.getRawArguments()[0]))
                .toList();
        assertTrue(commandLines.stream().flatMap(List::stream).noneMatch(part -> part.contains("NewSecret1")),
                commandLines.toString());
        assertEquals(List.of(ExecInput.command("psql", "-X", "-q", "-v", "ON_ERROR_STOP=1", "-U", "admin",
                "-d", "dev", "-f", "-")), commandLines.getLast());
        verify(createCmd).withEnv(List.of(ExecInput.environment("ALTER USER admin PASSWORD 'NewSecret1';"),
                PostgresSuperuserSession.ENVIRONMENT));
    }

    @Test
    void alterUserPasswordContainerNotFound() {
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "non-existent-cluster", "admin", "new-secret"));
        assertEquals("ClusterNotFound", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());
    }

    @Test
    void alterUserPasswordInvalidUsername() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Test SQL injection attempt with semicolon
        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "postgres; DROP TABLE some_table; --", "new-secret"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());

        // Test SQL injection attempt with space
        ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin user", "new-secret"));
        assertEquals("InvalidParameterValue", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void alterUserPasswordInvalidPassword() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        // Forbidden characters: ', ", \, / and @ (AWS ModifyCluster rejects the same set)
        for (String bad : new String[]{"Pass'word1", "Pass\"word1", "Pass\\word1", "Pass/word1", "Pass@word1"}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }

        // Too short (< 8) and too long (> 64)
        for (String bad : new String[]{"Ab1cde", "A1" + "a".repeat(63)}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }

        // Missing a required class: no uppercase, no lowercase, no digit
        for (String bad : new String[]{"lowercase1", "UPPERCASE1", "NoDigitsHere"}) {
            AwsException ex = assertThrows(AwsException.class, () ->
                    manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", bad));
            assertEquals("InvalidParameterValue", ex.getErrorCode());
            assertEquals(400, ex.getHttpStatus());
        }
    }

    @Test
    void alterUserPasswordExecFailure() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-123", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-fail");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-123")).thenReturn(createCmd);

        ExecStartCmd startCmd = mock(ExecStartCmd.class);
        when(startCmd.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback.Adapter<Frame> adapter = invocation.getArgument(0);
            byte[] err = "ERROR: role \"admin\" does not exist".getBytes(StandardCharsets.UTF_8);
            adapter.onNext(new Frame(StreamType.STDERR, err));
            adapter.onComplete();
            return adapter;
        });
        when(dockerClient.execStartCmd("exec-fail")).thenReturn(startCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(1L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-fail")).thenReturn(inspectCmd);

        AwsException ex = assertThrows(AwsException.class, () ->
                manager.alterUserPassword(ACCOUNT_ID, "test-cluster", "admin", "NewSecret1"));
        assertEquals("InternalFailure", ex.getErrorCode());
        assertEquals(500, ex.getHttpStatus());
    }

    @Test
    void startAttachesLogStreamerAndToleratesFailure() throws Exception {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        ContainerInfo info = new ContainerInfo("cont-stream", Map.of(5432, new EndpointInfo("localhost", 5432)));
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(info);
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled("cont-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster"))
                .thenReturn(stream);

        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals(stream, handle.getLogStream());
        verify(logStreamer).attachPolled("cont-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster");

        // When logStreamer throws, start still completes successfully
        doThrow(new RuntimeException("stream error"))
                .when(logStreamer).attachPolled(anyString(), anyString(), anyString(), anyString(), anyString());
        RedshiftContainerHandle handleTolerated = manager.start(ACCOUNT_ID, "test-cluster-2", "admin", "pass");
        assertNotNull(handleTolerated);
        assertNull(handleTolerated.getLogStream());
    }

    @Test
    void adoptOrStartAttachesLogStreamerAndToleratesFailure() throws Exception {
        String containerName = "floci-aws-redshift-" + ACCOUNT_ID + "-test-cluster";
        when(lifecycleManager.flociCreatedContainerId(eq(containerName), any())).thenReturn(Optional.of("cont-adopt-stream"));
        ContainerInfo adopted = new ContainerInfo("cont-adopt-stream", Map.of(5432, new EndpointInfo("localhost", 6000)));
        when(lifecycleManager.adopt(eq("cont-adopt-stream"), any(), eq(Optional.empty()))).thenReturn(adopted);
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled("cont-adopt-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster"))
                .thenReturn(stream);

        RedshiftContainerHandle handle = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handle);
        assertEquals(stream, handle.getLogStream());
        verify(logStreamer).attachPolled("cont-adopt-stream", "/floci/redshift", "test-cluster", "us-east-1", "redshift:test-cluster");

        // When logStreamer throws, adoptOrStart still completes successfully
        doThrow(new RuntimeException("stream error"))
                .when(logStreamer).attachPolled(anyString(), anyString(), anyString(), anyString(), anyString());
        RedshiftContainerHandle handleTolerated = manager.adoptOrStart(ACCOUNT_ID, "test-cluster", "admin", "pass");
        assertNotNull(handleTolerated);
        assertNull(handleTolerated.getLogStream());
    }

    @Test
    void bootstrapCatalogSuccess() {
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd("cont-bootstrap")).thenReturn(copyCmd);

        ExecCreateCmd createCmd = mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse createResponse = mock(ExecCreateCmdResponse.class);
        when(createResponse.getId()).thenReturn("exec-bootstrap");
        when(createCmd.exec()).thenReturn(createResponse);
        when(dockerClient.execCreateCmd("cont-bootstrap")).thenReturn(createCmd);

        InspectExecCmd inspectCmd = mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = mock(InspectExecResponse.class);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(dockerClient.inspectExecCmd("exec-bootstrap")).thenReturn(inspectCmd);

        manager.bootstrapCatalog("cont-bootstrap", "admin", "dev");

        verify(dockerClient).copyArchiveToContainerCmd("cont-bootstrap");
        verify(dockerClient, Mockito.times(2)).execCreateCmd("cont-bootstrap");
        verify(createCmd, Mockito.times(2)).withEnv(List.of(PostgresSuperuserSession.ENVIRONMENT));
    }

    @Test
    void bootstrapCatalogFailureDoesNotThrow() {
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(copyCmd.exec()).thenThrow(new RuntimeException("Docker copy error"));
        when(dockerClient.copyArchiveToContainerCmd("cont-bootstrap-fail")).thenReturn(copyCmd);

        // Must not bubble an exception that fails cluster startup
        Assertions.assertDoesNotThrow(() ->
                manager.bootstrapCatalog("cont-bootstrap-fail", "admin", "dev"));
    }

    @Test
    void stopFailureRetainsHandleForRetry() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        doThrow(new IllegalStateException("Docker removal failed"))
                .when(lifecycleManager).removeIfExistsStrict("cont-owned", true);
        assertThrows(IllegalStateException.class, () -> manager.stop(ACCOUNT_ID, "owned"));
        assertEquals(Optional.of(handle), manager.getContainer(ACCOUNT_ID, "owned"));
        assertEquals(Set.of("owned"), manager.clusterIdentifiers(ACCOUNT_ID));
        assertEquals(Set.of(), manager.clusterIdentifiers("222222222222"));
        assertEquals(Set.of(ACCOUNT_ID), manager.accountIds());
        doNothing().when(lifecycleManager).removeIfExistsStrict("cont-owned", true);
        manager.stop(ACCOUNT_ID, "owned");
        assertTrue(manager.getContainer(ACCOUNT_ID, "owned").isEmpty());
        assertEquals(Set.of(), manager.clusterIdentifiers(ACCOUNT_ID));
        assertEquals(Set.of(), manager.accountIds());
    }

    // Catches: a reset of every service failing for good over one stored cluster where there is no Docker.
    @Test
    void aResetWithoutDockerGivesUpOnlyAContainerThatIsNotHeldHere() {
        when(lifecycleManager.givesUpForReset(anyString(), eq(false))).thenReturn(true);

        manager.stopForReset(ACCOUNT_ID, "stored");

        verify(lifecycleManager, never()).ownContainerId(anyString(), any());

        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        doThrow(new IllegalStateException("Docker removal failed"))
                .when(lifecycleManager).removeIfExistsStrict("cont-owned", true);
        assertThrows(IllegalStateException.class, () -> manager.stopForReset(ACCOUNT_ID, "owned"));
    }

    @Test
    void aResetWithDockerLooksForAContainerThatIsNotHeldHere() {
        manager.stopForReset(ACCOUNT_ID, "stored");

        verify(lifecycleManager).ownContainerId(eq("floci-aws-redshift-" + ACCOUNT_ID + "-stored"), any());
    }

    @Test
    void successfulStopClosesOwnedLogStream() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);
        manager.stop(ACCOUNT_ID, "owned");
        verify(stream).close();
    }

    // Catches: the cluster's last log lines lost, since the forced removal leaves its polled log nothing to read.
    @Test
    void stopReadsThePolledLogBeforeTheRemoval() {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);

        manager.stop(ACCOUNT_ID, "owned");

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).readLogBeforeRemoval(stream);
        order.verify(lifecycleManager).removeIfExistsStrict("cont-owned", true);
    }

    @Test
    void staleRemovalFailurePreventsReplacementCreation() {
        doThrow(new IllegalStateException("Docker unavailable")).when(lifecycleManager)
                .removeIfFlociCreatedExistsStrict(eq("floci-aws-redshift-" + ACCOUNT_ID + "-owned"), eq(true), any());
        assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, "owned", "admin", "pass"));
        verify(lifecycleManager, never()).createAndStartEphemeral(any());
    }

    @Test
    void readinessFailureKeepsLogAndContainerOwnershipUntilRollback() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-unready", Map.of(5432, new EndpointInfo("localhost", 5432))));
        Closeable stream = mock(Closeable.class);
        when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(stream);
        when(dockerClient.execCreateCmd(anyString())).thenThrow(new IllegalStateException("not ready"));
        Thread.currentThread().interrupt();
        try {
            assertThrows(IllegalStateException.class, () -> manager.start(ACCOUNT_ID, "unready", "admin", "pass"));
        } finally {
            Thread.interrupted();
        }
        assertTrue(manager.getContainer(ACCOUNT_ID, "unready").isPresent());
        verify(stream, never()).close();
        manager.rollbackStartup(ACCOUNT_ID, "unready");
        verify(lifecycleManager).removeIfExistsStrict("cont-unready", true);
        verify(stream).close();
    }

    @Test
    void logCloseFailureRetainsHandleForRetryAfterContainerRemoval() throws IOException {
        ContainerBuilder.Builder specBuilder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(specBuilder);
        when(lifecycleManager.createAndStartEphemeral(any())).thenReturn(
                new ContainerInfo("cont-owned", Map.of(5432, new EndpointInfo("localhost", 5432))));
        RedshiftContainerHandle handle = manager.start(ACCOUNT_ID, "owned", "admin", "pass");
        Closeable stream = mock(Closeable.class);
        handle.setLogStream(stream);
        doThrow(new IllegalStateException("close failed")).doNothing().when(stream).close();
        assertThrows(IllegalStateException.class, () -> manager.stop(ACCOUNT_ID, "owned"));
        assertEquals(Optional.of(handle), manager.getContainer(ACCOUNT_ID, "owned"));
        manager.stop(ACCOUNT_ID, "owned");
        assertTrue(manager.getContainer(ACCOUNT_ID, "owned").isEmpty());
    }

    @Test
    void datePartMigrationSqlExtractsFunctionOnlyMigrationWithoutDrops() {
        String sql = RedshiftContainerManager.datePartMigrationSql();

        assertFalse(sql.isBlank());
        assertTrue(sql.contains("CREATE SCHEMA IF NOT EXISTS floci_internal;"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.unsupported_datepart(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.normalize_datepart(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.date_part_field(part text)"));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION floci_internal.redshift_date_part("));
        assertTrue(sql.contains("CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part("));
        assertFalse(sql.toUpperCase().contains("DROP "));
    }

    /** Before the catalog is closed, which looks at what the databases have. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anAdoptedContainerGetsPgdatePartInEveryDatabase(boolean resumed) {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("original"));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("localhost", 5433))));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, "original", 0, "", "");

        if (resumed) {
            manager.resume(ACCOUNT_ID, "warehouse", "admin", "analytics");
            verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        } else {
            manager.adoptOrStart(ACCOUNT_ID, "warehouse", "admin", "pass");
        }

        String database = resumed ? "analytics" : "dev";
        assertEquals(List.of(
                List.of("sh", "-c", RedshiftContainerManager.inEveryDatabase(
                        RedshiftContainerManager.datePartMigrationSql()), "sh", "admin", database),
                List.of("sh", "-c", RedshiftContainerManager.CATALOG_PRIVILEGES_SCRIPT, "sh", "admin", database)),
                commands.subList(commands.size() - 2, commands.size()));
    }

    @Test
    void aClusterWithoutPgdatePartComesUpWithAWarning() {
        when(lifecycleManager.flociCreatedContainerId(anyString(), any())).thenReturn(Optional.of("original"));
        when(lifecycleManager.adopt(eq("original"), eq(List.of(5432)), any())).thenReturn(
                new ContainerInfo("original", Map.of(5432, new EndpointInfo("localhost", 5433))));
        // The first command waits for the server, the second brings the functions.
        ContainerExecStubs.completeEveryExec(dockerClient, "original", List.of(0L, 123L, 0L), "",
                "ERROR:  permission denied\nin database analytics");

        List<String> logged = LogCapture.formattedFromThisThread(RedshiftContainerManager.class, () -> assertEquals(
                "original", manager.resume(ACCOUNT_ID, "warehouse", "admin", "dev").getContainerId()));

        assertTrue(logged.stream().anyMatch(line -> line.contains("pgdate_part migration in container original")
                && line.contains("in database analytics")), logged.toString());
    }
}
