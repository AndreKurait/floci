package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.AttachContainerCmd;
import com.github.dockerjava.api.command.ConnectToNetworkCmd;
import com.github.dockerjava.api.command.CopyArchiveFromContainerCmd;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.github.dockerjava.api.command.VersionCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.AccessMode;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.Network;
import com.github.dockerjava.api.model.NetworkSettings;
import com.github.dockerjava.api.model.StreamType;
import com.github.dockerjava.api.model.Version;
import com.github.dockerjava.api.model.VersionComponent;
import com.github.dockerjava.api.model.VersionPlatform;
import com.github.dockerjava.api.model.WaitContainerCondition;
import com.github.dockerjava.api.model.WaitResponse;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import com.github.dockerjava.transport.DockerHttpClient;
import com.google.common.net.UrlEscapers;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerEngineDetector;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.core.common.docker.DockerHostResolver;
import io.floci.aws.core.common.docker.ImageCacheService;
import io.floci.aws.core.common.docker.NamedSubnetVpcs;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsContainerLogSink;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.common.container.WorkloadEndpointEnvironment;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.efs.EfsService;
import io.floci.aws.services.efs.model.AccessPointDescription;
import io.floci.aws.services.efs.model.CreationInfo;
import io.floci.aws.services.efs.model.PosixUser;
import io.floci.aws.services.efs.model.RootDirectory;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.LambdaConcurrencyLimiter;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.LambdaLayerFixtures;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.LambdaTargetResolver;
import io.floci.aws.services.lambda.WarmPool;
import io.floci.aws.services.lambda.launcher.ExtensionShutdownWait.ExtensionExec;
import io.floci.aws.services.lambda.model.LambdaFileSystemConfig;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.LockWaits;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.ThreadStates;
import io.floci.core.docker.ContainerDetector;
import io.smallrye.config.EnvConfigSource;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval.FAILED;
import static io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval.KEPT_FOREIGN;
import static io.floci.aws.core.common.docker.ContainerLifecycleManager.VolumeRemoval.REMOVED;
import static io.floci.aws.testing.DockerDaemonVersionFixtures.stubDaemonVersion;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@ResourceLock(ParallelLocks.CONFIG_MAPPING)
class ContainerLauncherTest {

    private static final Duration PATIENT_EXTENSION_BUDGET = Duration.ofMinutes(10);
    /** The resolver Floci's embedded DNS listens on, or a protected namespace's resolver file names. */
    private static final String FLOCI_RESOLVER = "172.29.0.2";
    /** Fails a stop that waits for extensions it must not wait for, well before that budget. */
    private static final Duration HANG_GUARD = Duration.ofSeconds(20);

    @Mock ContainerLifecycleManager lifecycleManager;
    @Mock ContainerLogStreamer logStreamer;
    @Mock ImageResolver imageResolver;
    @Mock RuntimeApiServerFactory runtimeApiServerFactory;
    @Mock DockerHostResolver dockerHostResolver;
    @Mock EmulatorConfig config;
    @Mock EcrRegistryManager ecrRegistryManager;
    @Mock EmbeddedDnsServer embeddedDnsServer;
    @Mock RuntimeApiServer runtimeApiServer;
    @Mock DockerClient dockerClient;
    @Mock DockerClient streamingDockerClient;
    @Mock DockerHttpClient dockerHttp;
    @Mock DockerExitEvents exitEvents;
    @Mock LambdaExecutionRoleCredentials executionRoleCredentials;
    @Mock LambdaLayerService layerService;
    @Mock Ec2Service ec2Service;
    @Mock LambdaVpcNetworkManager vpcNetworkManager;
    @Mock EfsService efsService;

    @TempDir
    Path tempDir;

    ContainerLauncher launcher;
    RegionResolver regionResolver = new RegionResolver("us-east-1", "000000000000");

    /** The timeline the launcher under test measures elapsed time on; it moves only when a test advances it. */
    private final TestTime time = TestTime.create();
    private static final Duration VOLUME_GRACE = Duration.ofMillis(ContainerLauncher.VOLUME_CLEANUP_GRACE_MS);
    private static final Duration ONE_TICK = Duration.ofNanos(1);
    /** Collects remote paths passed to withRemotePath across all copy mocks. */
    final List<String> capturedRemotePaths = new ArrayList<>();
    String capturedRuntimeBootstrap;
    final Map<String, String> capturedLayerFiles = new LinkedHashMap<>();
    Closeable exitTransport;
    RequestContext codeVolumeCaller;

    @BeforeEach
    void setUp() {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        EmulatorConfig.StorageConfig storage = mock(EmulatorConfig.StorageConfig.class);
        EmulatorConfig.EfsSharingConfig efs = mock(EmulatorConfig.EfsSharingConfig.class);
        EmulatorConfig.NetworkConfig network = mock(EmulatorConfig.NetworkConfig.class);
        EmulatorConfig.VpcRoutingConfig routing = mock(EmulatorConfig.VpcRoutingConfig.class);

        when(config.services()).thenReturn(services);
        lenient().when(config.network()).thenReturn(network);
        lenient().when(network.vpcRouting()).thenReturn(routing);
        lenient().when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        when(services.lambda()).thenReturn(lambda);
        lenient().when(lambda.reconcileContainersOnStartup()).thenReturn(true);
        lenient().when(services.iam()).thenReturn(iam);
        lenient().when(iam.lambdaIdentityVerificationEnabled()).thenReturn(false);
        lenient().when(lambda.dockerNetwork()).thenReturn(Optional.empty());
        lenient().when(lambda.extraHosts()).thenReturn(Optional.empty());
        lenient().when(lambda.awsConfigPath()).thenReturn(Optional.empty());
        // The hot-reload directories the tests below mount, checked again at every launch.
        EmulatorConfig.LambdaServiceConfig.HotReload hotReload = mock(EmulatorConfig.LambdaServiceConfig.HotReload.class);
        lenient().when(lambda.hotReload()).thenReturn(hotReload);
        lenient().when(hotReload.enabled()).thenReturn(true);
        lenient().when(hotReload.allowedPaths()).thenReturn(Optional.of(List.of("/home/ci/code", tempDir.toString())));
        when(config.docker()).thenReturn(docker);
        lenient().when(docker.logMaxSize()).thenReturn("10m");
        lenient().when(docker.logMaxFile()).thenReturn("3");
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4566");
        lenient().when(config.port()).thenReturn(4566);
        lenient().when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
        lenient().when(config.defaultRegion()).thenReturn("us-east-1");
        lenient().when(config.defaultAccountId()).thenReturn("000000000000");
        lenient().when(config.hostname()).thenReturn(Optional.empty());
        // The large-code path resolves a code-volume completion marker under the storage persistent path.
        lenient().when(config.storage()).thenReturn(storage);
        lenient().when(storage.persistentPath()).thenReturn(tempDir.toString());
        lenient().when(storage.efs()).thenReturn(efs);
        lenient().when(efs.ownerUid()).thenReturn(OptionalInt.empty());
        lenient().when(efs.ownerGid()).thenReturn(OptionalInt.empty());
        lenient().when(efs.rootPermissions()).thenReturn(Optional.empty());
        lenient().when(efs.initImage()).thenReturn("busybox:stable");
        lenient().when(efs.mountUser()).thenReturn(Optional.empty());
        lenient().when(efs.mountGroupAdd()).thenReturn(OptionalInt.empty());

        lenient().when(embeddedDnsServer.getServerIp()).thenReturn(Optional.empty());
        // Default: pass images through unchanged, matching the real EcrRegistryManager's
        // behavior for non-ECR-shaped images. Individual ECR-rewrite tests override this.
        lenient().when(ecrRegistryManager.rewriteImageUri(any()))
                .thenAnswer(inv -> inv.getArgument(0));

        launcher = newLauncher(imageResolver);
        lenient().when(lifecycleManager.tryVolumeLabels(anyString())).thenReturn(Optional.of(Map.of()));

        when(runtimeApiServerFactory.create()).thenReturn(runtimeApiServer);
        when(runtimeApiServer.getPort()).thenReturn(9000);
        lenient().when(runtimeApiServer.stop()).thenReturn(CompletableFuture.completedFuture(null));
        // stop() quiesces then close()s; the unregister assertions below run past that call.
        lenient().when(runtimeApiServer.close()).thenReturn(CompletableFuture.completedFuture(null));
        when(dockerHostResolver.resolve()).thenReturn("127.0.0.1");
        lenient().when(executionRoleCredentials.forFunction(any())).thenReturn(Optional.empty());
        lenient().when(vpcNetworkManager.prepare(any(), anyString(), anyString(), anyInt(), any()))
                .thenReturn(Optional.empty());

        // lenient: the failure-path test (populate fails before any container is created) never
        // reaches these, but every success-path test does — they must not trip strict-stubs.
        lenient().when(lifecycleManager.create(any())).thenReturn("container-123");
        lenient().when(lifecycleManager.create(any(), anyString())).thenReturn("container-123");
        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager.ContainerInfo("container-123", Map.of());
        lenient().when(lifecycleManager.startCreated(eq("container-123"), any())).thenReturn(info);
        lenient().when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        workingDirectory("");
        ListContainersCmd inventory = mock(ListContainersCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.listContainersCmd()).thenReturn(inventory);
        lenient().when(inventory.exec()).thenReturn(List.of());
        exitTransport = mock(Closeable.class);
        WaitContainerCmd wait = mock(WaitContainerCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        lenient().when(streamingDockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        lenient().when(wait.exec(any())).thenAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            callback.onStart(exitTransport);
            return callback;
        });
        lenient().when(logStreamer.attachBeforeStartForAccount(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(mock(Closeable.class));

        // Stub the Docker copy chain so code and bootstrap archive copies
        // don't throw when the mock DockerClient is used. Each invocation
        // returns a fresh mock that drains the tar InputStream on exec() to
        // prevent the background PipedOutputStream writer thread from blocking
        // when the pipe buffer fills.
        capturedRemotePaths.clear();
        capturedRuntimeBootstrap = null;
        capturedLayerFiles.clear();
        lenient().when(dockerClient.copyArchiveToContainerCmd(any())).thenAnswer(inv -> {
            CopyArchiveToContainerCmd cmd = mock(CopyArchiveToContainerCmd.class);
            final InputStream[] captured = {null};
            String[] remote = {null};
            when(cmd.withRemotePath(any())).thenAnswer(pathInv -> {
                capturedRemotePaths.add(pathInv.getArgument(0));
                remote[0] = pathInv.getArgument(0);
                return cmd;
            });
            when(cmd.withTarInputStream(any())).thenAnswer(streamInv -> {
                captured[0] = streamInv.getArgument(0);
                return cmd;
            });
            doAnswer(execInv -> {
                if (captured[0] != null) {
                    if ("/var/runtime".equals(remote[0])) {
                        try (TarArchiveInputStream tar = new TarArchiveInputStream(captured[0])) {
                            assertEquals("bootstrap", tar.getNextEntry().getName());
                            capturedRuntimeBootstrap = new String(tar.readAllBytes(), StandardCharsets.UTF_8);
                        }
                        return null;
                    }
                    if ("/opt".equals(remote[0])) {
                        try (TarArchiveInputStream tar = new TarArchiveInputStream(captured[0])) {
                            TarArchiveEntry entry;
                            while ((entry = tar.getNextEntry()) != null) {
                                if (!entry.isDirectory()) {
                                    capturedLayerFiles.put(entry.getName(),
                                            new String(tar.readAllBytes(), StandardCharsets.UTF_8));
                                }
                            }
                        }
                        return null;
                    }
                    try { captured[0].transferTo(OutputStream.nullOutputStream()); }
                    catch (Exception ignored) {}
                }
                return null;
            }).when(cmd).exec();
            return cmd;
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"000000000000", "123456789012"})
    void backgroundColdStartCopiesOnlyTheFunctionsOwnedLayer(String account) throws Exception {
        String defaultAccount = "000000000000";
        String owner = "123456789012";
        String region = "eu-west-1";
        LambdaLayerVersion defaultLayer = LambdaLayerFixtures.layer(defaultAccount, region, "shared", 1);
        LambdaLayerVersion ownerLayer = LambdaLayerFixtures.layer(owner, region, "shared", 1);
        Map<String, LambdaLayerVersion> ownedLayers = Map.of(defaultAccount, defaultLayer, owner, ownerLayer);
        for (Map.Entry<String, LambdaLayerVersion> entry : ownedLayers.entrySet()) {
            Path layerPath = Files.createDirectory(tempDir.resolve(entry.getKey()));
            Files.writeString(layerPath.resolve("owner.txt"), entry.getKey());
            entry.getValue().setCodeLocalPath(layerPath.toString());
        }
        LambdaLayerService layers = LambdaLayerFixtures.accountScopedService(
                defaultAccount, region, Map.of(defaultAccount, defaultLayer, owner, ownerLayer));
        ContainerReachableEndpoint endpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher backgroundLauncher = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer),
                lifecycleManager, streamingDockerClient, dockerHttp, logStreamer, imageResolver, runtimeApiServerFactory,
                dockerHostResolver, config, regionResolver, ecrRegistryManager, layers,
                new LaunchedContainerAwsEnv(endpoint), executionRoleCredentials, ec2Service, efsService,
                mock(DockerExitEvents.class));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("background-layer");
        fn.setFunctionArn("arn:aws:lambda:" + region + ":" + account + ":function:background-layer");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setHotReloadHostPath(tempDir.toString());
        fn.setLayers(List.of((defaultAccount.equals(account) ? defaultLayer : ownerLayer).getLayerVersionArn()));

        ContainerHandle handle = CompletableFuture.supplyAsync(() -> backgroundLauncher.launch(fn))
                .get(10, TimeUnit.SECONDS);
        try {
            assertEquals(Map.of("owner.txt", account), capturedLayerFiles);
        } finally {
            backgroundLauncher.stop(handle);
        }
    }

    /**
     * Captures every {@link ContainerSpec} passed to {@code lifecycleManager.create(...)} and
     * returns the REAL Lambda container's spec.
     *
     * <p>Small code (below {@link ContainerLauncher#CODE_VOLUME_MIN_BYTES}, the case for these
     * tempdir-backed tests) is copied directly into {@code /var/task} on the real container, so
     * {@code create} is called exactly once. Large code is instead served from a read-only named
     * volume populated by a throwaway helper container (also via {@code create}), so {@code create}
     * is called twice: the helper first, then the real container. The real container is the one that
     * mounts {@code /var/task} read-only from the volume, so we identify it by that mount when
     * present, otherwise fall back to the last (only) {@code create}.
     */
    private ContainerSpec captureRealContainerSpec() {
        ArgumentCaptor<ContainerSpec> specCaptor = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, atLeastOnce()).create(specCaptor.capture());
        List<ContainerSpec> specs = specCaptor.getAllValues();
        // The real container (volume path) mounts /var/task read-only; the helper mounts it read-write.
        return specs.stream()
                .filter(s -> s.mounts() != null && s.mounts().stream()
                        .anyMatch(m -> "/var/task".equals(m.getTarget()) && Boolean.TRUE.equals(m.getReadOnly())))
                .reduce((first, second) -> second)   // last match, defensively
                // Fall back to the last create() (the real container) for the direct-copy path.
                .orElseGet(() -> specs.get(specs.size() - 1));
    }

    private String captureRealContainerPlatform() {
        ArgumentCaptor<String> platformCaptor = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, atLeastOnce()).create(any(ContainerSpec.class), platformCaptor.capture());
        List<String> platforms = platformCaptor.getAllValues();
        return platforms.get(platforms.size() - 1);
    }

    @Test
    void sharedExitEventsAreRegisteredBeforeStartAndRetiredWithoutPerContainerWaits() {
        when(exitEvents.enabled()).thenReturn(true);

        ContainerHandle handle = launcher.launch(imageFunction());

        InOrder order = inOrder(exitEvents, logStreamer, lifecycleManager);
        order.verify(exitEvents).register(eq("container-123"), any());
        order.verify(logStreamer).attachBeforeStartForAccount(any(), any(), any(), any(), any(), any(), any());
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(streamingDockerClient, never()).waitContainerCmd(anyString());
        launcher.stop(handle);
        verify(exitEvents).unregister("container-123");
    }

    @Test
    void failedStartUnregistersSharedExitEventsBeforeReleasingTheRuntime() {
        when(exitEvents.enabled()).thenReturn(true);
        when(lifecycleManager.startCreated(eq("container-123"), any()))
                .thenThrow(new IllegalStateException("Start refused"));

        assertThrows(IllegalStateException.class, () -> launcher.launch(imageFunction()));

        InOrder order = inOrder(runtimeApiServer, exitEvents, runtimeApiServerFactory);
        order.verify(runtimeApiServer).quiesce();
        order.verify(exitEvents).unregister("container-123");
        order.verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(streamingDockerClient, never()).waitContainerCmd(anyString());
    }

    @Test
    void failedLaunchRemovalRetainsTheRuntimePortUntilTheWorkloadIsGone() {
        IllegalStateException startFailure = new IllegalStateException("Start refused");
        IllegalStateException removalFailure = new IllegalStateException("Removal refused");
        when(lifecycleManager.startCreated(eq("container-123"), any())).thenThrow(startFailure);
        doThrow(removalFailure).when(lifecycleManager)
                .stopAndRemoveStrict(eq("container-123"), any(Closeable.class));

        RetainedLaunchException failure = assertThrows(RetainedLaunchException.class,
                () -> launcher.launch(imageFunction()));

        assertSame(startFailure, failure.getCause());
        assertEquals(startFailure.getMessage(), failure.getMessage());
        assertEquals(List.of(removalFailure), Arrays.asList(startFailure.getSuppressed()));
        verify(runtimeApiServer).quiesce();
        verify(runtimeApiServer, never()).stop();
        verify(runtimeApiServer, never()).close();
        verify(runtimeApiServerFactory, never()).release(any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void fastRuntimeExitKeepsItsFinalOutputAndExitStatusBeforeDaemonRemoval(boolean exitBeforeOutput) {
        CloudWatchLogsService logs = mock(CloudWatchLogsService.class);
        ContainerLogStreamer actualStreamer = new ContainerLogStreamer(dockerClient, new CloudWatchLogsContainerLogSink(logs));
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        LaunchedContainerAwsEnv awsEnv = new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
        launcher = new ContainerLauncher(builder, lifecycleManager, actualStreamer, imageResolver,
                runtimeApiServerFactory, dockerHostResolver, config, ecrRegistryManager,
                layerService, awsEnv, executionRoleCredentials);
        AtomicReference<ResultCallback<Frame>> output = new AtomicReference<>();
        AtomicReference<WaitContainerResultCallback> exit = new AtomicReference<>();
        AttachContainerCmd attach = mock(AttachContainerCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.attachContainerCmd("container-123")).thenReturn(attach);
        lenient().when(attach.exec(any())).thenAnswer(call -> {
            ResultCallback<Frame> callback = call.getArgument(0);
            output.set(callback);
            callback.onStart(mock(Closeable.class));
            return callback;
        });
        WaitContainerCmd wait = mock(WaitContainerCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        lenient().when(streamingDockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        lenient().when(wait.exec(any())).thenAnswer(call -> {
            WaitContainerResultCallback callback = call.getArgument(0);
            exit.set(callback);
            callback.onStart(mock(Closeable.class));
            return callback;
        });
        when(lifecycleManager.startCreated(eq("container-123"), any())).thenAnswer(call -> {
            assertNotNull(output.get(), "Output must be attached before the process can emit and disappear");
            assertNotNull(exit.get(), "The exit waiter must be registered before a fast process can disappear");
            WaitResponse response = mock(WaitResponse.class);
            when(response.getStatusCode()).thenReturn(17);
            if (exitBeforeOutput) {
                exit.get().onNext(response);
                exit.get().onComplete();
            }
            output.get().onNext(new Frame(StreamType.STDOUT, "final-".getBytes(StandardCharsets.UTF_8)));
            output.get().onNext(new Frame(StreamType.STDOUT, "tail".getBytes(StandardCharsets.UTF_8)));
            output.get().onComplete();
            if (!exitBeforeOutput) {
                exit.get().onNext(response);
                exit.get().onComplete();
            }
            return new ContainerLifecycleManager.ContainerInfo("container-123", Map.of());
        });
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("fast-exit");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");
        function.setAccountId("111111111111");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:fast-exit");

        ContainerHandle handle = launcher.launch(function);

        assertNotNull(handle.getLogStream());
        verify(attach).withLogs(false);
        verify(wait).withCondition(WaitContainerCondition.NEXT_EXIT);
        verify(runtimeApiServer).handleRuntimeProcessExited(17);
        verify(logs).putLogEventsForAccount(eq("111111111111"), anyString(), anyString(),
                argThat(events -> events.size() == 1 && "final-tail".equals(events.getFirst().get("message"))),
                eq("us-east-1"));
        // Once before the start, for the working directory, and once after it, for the addresses the runtime
        // connects from, which its Runtime API server is pinned to.
        verify(dockerClient, times(2)).inspectContainerCmd("container-123");
        InOrder launchOrder = inOrder(dockerClient, lifecycleManager);
        launchOrder.verify(dockerClient).inspectContainerCmd("container-123");
        launchOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());
        launchOrder.verify(dockerClient).inspectContainerCmd("container-123");
        // This container reports no address, so its server answers loopback alone, never every address.
        verify(runtimeApiServer).pinLoopbackOnly();
        verify(runtimeApiServer, never()).pinPeers(any());
    }

    @Test
    void cloudWatchDestinationExistsBeforeTheRuntimeStarts() {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("early-output");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");

        launcher.launch(function);

        InOrder order = inOrder(logStreamer, lifecycleManager);
        order.verify(logStreamer).ensureLogGroupAndStreamForAccount(any(), anyString(), anyString(), any());
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void userDockerLabelsCannotReplaceTheLambdaRuntimeIdentity() {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--label io.floci.service=ec2 --label io.floci.account=222222222222 --label example=control"));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("runtime-identity");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");
        function.setAccountId("111111111111");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:runtime-identity");

        launcher.launch(function);

        Map<String, String> labels = captureRealContainerSpec().labels();
        assertEquals("lambda", labels.get("io.floci.service"));
        assertEquals("111111111111", labels.get("io.floci.account"));
        assertEquals("runtime-identity", labels.get("io.floci.resource-id"));
        assertEquals("control", labels.get("example"));
    }

    // Catches: a function in a VPC taken for one in none, whose container may be on Floci's shared network alone.
    @ParameterizedTest
    @CsvSource(nullValues = "unset", value = {"unset, unset, none",
            "unset, subnet-1, 111111111111/us-east-1/vpc-of-subnet-1", "vpc-1, subnet-1, 111111111111/us-east-1/vpc-1"})
    void aFunctionsContainerSaysWhichVpcTheFunctionIsIn(String vpcId, String subnetId, String told) {
        launcher = new ContainerLauncher(
                NamedSubnetVpcs.tell(new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer)),
                lifecycleManager, logStreamer, imageResolver, runtimeApiServerFactory, dockerHostResolver, config,
                ecrRegistryManager, layerService, new LaunchedContainerAwsEnv(new ContainerReachableEndpoint(config,
                        dockerHostResolver, embeddedDnsServer, null, 4566)), executionRoleCredentials);
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("placed");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");
        function.setAccountId("111111111111");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:placed");
        function.setVpcId(vpcId);
        if (subnetId != null) {
            function.setVpcConfig(Map.of("SubnetIds", List.of(subnetId), "SecurityGroupIds", List.of()));
        }

        launcher.launch(function);

        assertEquals(told, NamedSubnetVpcs.of(captureRealContainerSpec()));
    }

    @Test
    void missingExitRegistrationNeverStartsTheCapturedContainer() {
        when(streamingDockerClient.waitContainerCmd("container-123"))
                .thenThrow(new NotFoundException("Captured container is missing"));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("missing-wait");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(runtimeApiServer, never()).handleRuntimeProcessExited(anyInt());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedNamespaceReadinessStopsBothColdAndProvisionedContainersBeforePoolAdmission(boolean provisioned) {
        when(config.services().lambda().containerReadinessCommand()).thenReturn(Optional.of("probe"));
        when(config.services().lambda().containerReadinessTimeoutSeconds()).thenReturn(10);
        LambdaFunction function = imageFunction();
        when(config.services().iam().lambdaIdentityVerificationEnabled()).thenReturn(true);
        when(executionRoleCredentials.forFunction(function)).thenReturn(
                Optional.of(new SessionCreds("ASIAEXAMPLE", "example-secret", "example-token")));
        InspectContainerCmd container = mock(InspectContainerCmd.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectContainerCmd("container-123")).thenReturn(container);
        when(container.exec().getState().getStartedAt()).thenReturn("current-start");
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd("container-123")).thenReturn(create);
        when(create.exec()).thenReturn(created);
        when(created.getId()).thenReturn("probe-exec");
        ExecStartCmd start = mock(ExecStartCmd.class, RETURNS_SELF);
        when(dockerClient.execStartCmd("probe-exec")).thenReturn(start);
        when(start.exec(any())).thenAnswer(call -> {
            verify(lifecycleManager).startCreated(eq("container-123"), any());
            verify(executionRoleCredentials).bindStartedContainer(
                    function, "ASIAEXAMPLE", "container-123", "current-start");
            ResultCallback<Frame> callback = call.getArgument(0);
            callback.onStart(mock(Closeable.class));
            callback.onComplete();
            return callback;
        });
        InspectExecCmd inspect = mock(InspectExecCmd.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectExecCmd("probe-exec")).thenReturn(inspect);
        when(inspect.exec().getExitCodeLong()).thenReturn(127L);
        assertThrows(IllegalStateException.class, () -> {
            if (provisioned) {
                launcher.launchProvisioned(function);
            } else {
                launcher.launch(function);
            }
        });
        verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any());
        verify(runtimeApiServer).quiesce();
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(dockerClient, never()).copyArchiveFromContainerCmd("container-123", "/opt/extensions");
    }

    /**
     * A function with the AppConfig agent layer has its relay started once its container runs, before the readiness
     * probe; a launch that then fails stops the relay with the container, so neither the relay container nor the
     * token it is served under outlives the failed launch.
     */
    @Test
    void aLaunchThatFailsAfterTheAppConfigAgentRelayStartedStopsTheRelay() {
        when(config.services().lambda().containerReadinessCommand()).thenReturn(Optional.of("probe"));
        when(config.services().lambda().containerReadinessTimeoutSeconds()).thenReturn(10);
        LambdaFunction function = imageFunction();
        function.setLayers(List.of("arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356"));
        AppConfigAgentRelay relays = mock(AppConfigAgentRelay.class);
        AppConfigAgentRelay.Relay relay = new AppConfigAgentRelay.Relay("relay-1", "token-1");
        when(relays.start(eq("container-123"), any(), any(), any(), any(), any(), any(), any())).thenReturn(relay);
        launcher.appConfigAgentRelay = relays;
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        ExecCreateCmdResponse created = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd("container-123")).thenReturn(create);
        when(create.exec()).thenReturn(created);
        when(created.getId()).thenReturn("probe-exec");
        ExecStartCmd start = mock(ExecStartCmd.class, RETURNS_SELF);
        when(dockerClient.execStartCmd("probe-exec")).thenReturn(start);
        when(start.exec(any())).thenAnswer(call -> {
            verify(relays).start(eq("container-123"), any(), any(), any(), any(), any(), any(), any());
            ResultCallback<Frame> callback = call.getArgument(0);
            callback.onStart(mock(Closeable.class));
            callback.onComplete();
            return callback;
        });
        InspectExecCmd inspect = mock(InspectExecCmd.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectExecCmd("probe-exec")).thenReturn(inspect);
        when(inspect.exec().getExitCodeLong()).thenReturn(127L);

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        verify(relays).stop(relay);
        verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any());
    }

    /**
     * The AppConfig agent's relay reaches Floci by the transport the function's SDK gets: over HTTPS with TLS on, so the
     * function's agent token never crosses the Docker network in cleartext, and over plain HTTP with TLS off.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theAppConfigAgentRelayReachesFlociByTheSdksTransport(boolean tls) {
        when(config.tls().enabled()).thenReturn(tls);
        when(config.services().lambda().containerReadinessCommand()).thenReturn(Optional.of("probe"));
        when(config.services().lambda().containerReadinessTimeoutSeconds()).thenReturn(10);
        LambdaFunction function = imageFunction();
        function.setLayers(List.of("arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356"));
        AppConfigAgentRelay relays = mock(AppConfigAgentRelay.class);
        launcher.appConfigAgentRelay = relays;
        ExecCreateCmd create = mock(ExecCreateCmd.class, RETURNS_SELF);
        when(dockerClient.execCreateCmd("container-123")).thenReturn(create);
        when(create.exec()).thenThrow(new IllegalStateException("readiness probe unavailable"));

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        ArgumentCaptor<String> endpoint = ArgumentCaptor.forClass(String.class);
        verify(relays).start(eq("container-123"), any(), any(), any(), any(), any(), endpoint.capture(), any());
        assertTrue(endpoint.getValue().startsWith(tls ? "https://" : "http://"), endpoint.getValue());
    }

    /** In a protected VPC namespace Floci's own address is out of reach, so the relay calls AppConfig as the function does. */
    @ParameterizedTest
    @CsvSource({"10.0.0.2, https://appconfigdata.us-east-1.amazonaws.com", ", https://"})
    void inAVpcTheAppConfigAgentRelayCallsTheAwsNameWhenFlociResolvesIt(String resolver, String expected) {
        when(config.tls().enabled()).thenReturn(true);
        lenient().when(config.network().vpcRouting().enabled()).thenReturn(true);
        lenient().when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        LambdaVpcNetworkManager.Attachment network = protectedNetwork(resolver);
        LambdaFunction function = imageFunction();
        function.setLayers(List.of("arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356"));
        AppConfigAgentRelay relays = mock(AppConfigAgentRelay.class);
        launcher.appConfigAgentRelay = relays;

        launcher.launch(function);

        ArgumentCaptor<String> endpoint = ArgumentCaptor.forClass(String.class);
        verify(relays).start(eq("container-123"), eq(network.helperId()), any(), any(), any(), any(), endpoint.capture(), any());
        assertTrue(endpoint.getValue().startsWith(expected), endpoint.getValue());
        assertEquals(resolver != null, endpoint.getValue().contains("amazonaws.com"), endpoint.getValue());
    }

    @Test
    void failedOutputReadinessCancelsThePrearmedWatcherWithoutStarting() throws Exception {
        when(logStreamer.attachBeforeStartForAccount(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("Output attachment is not healthy"));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("failed-attachment");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(exitTransport).close();
        verify(runtimeApiServer).quiesce();
        verify(runtimeApiServer, never()).handleRuntimeProcessExited(anyInt());
    }

    @Test
    void failedStartRetiresTheCapturedOutputAndWaitHandles() throws Exception {
        Closeable output = mock(Closeable.class);
        when(logStreamer.attachBeforeStartForAccount(any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(output);
        when(lifecycleManager.startCreated(eq("container-123"), any()))
                .thenThrow(new IllegalStateException("Start refused"));
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("failed-start");
        function.setPackageType("Image");
        function.setImageUri("example-runtime:1");

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        verify(lifecycleManager).stopAndRemoveStrict("container-123", output);
        verify(exitTransport).close();
        verify(runtimeApiServer).quiesce();
    }

    /** Returns the read-only {@code /var/task} volume mount on the spec, or null if absent. */
    private static Mount varTaskVolumeMount(ContainerSpec spec) {
        if (spec.mounts() == null) {
            return null;
        }
        return spec.mounts().stream()
                .filter(m -> m.getType() == MountType.VOLUME && "/var/task".equals(m.getTarget()))
                .findFirst()
                .orElse(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"$LATEST", "1", "7"})
    void launchExposesTheExecutingVersion(String version) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("version-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setVersion(version);

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=" + version),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @Test
    void launchPreventsAnEnvironmentOverrideOfTheExecutingVersion() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("version-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setVersion("7");
        fn.setEnvironment(Map.of("AWS_LAMBDA_FUNCTION_VERSION", "user-override"));

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=7"),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @ParameterizedTest
    @CsvSource({"JSON, DEBUG, DEBUG", "JSON, , INFO", "Text, , "})
    void launchPassesTheLoggingConfigToTheRuntime(String logFormat, String level, String runtimeLevel) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("logging-config-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("python3.13");
        fn.setHandler("fn.handler");
        fn.setLogFormat(logFormat);
        fn.setApplicationLogLevel(level);

        launcher.launch(fn);

        List<String> expected = new ArrayList<>(List.of("AWS_LAMBDA_LOG_FORMAT=" + logFormat));
        if (runtimeLevel != null) {
            expected.add("AWS_LAMBDA_LOG_LEVEL=" + runtimeLevel);
        }
        assertEquals(expected,
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_LOG_FORMAT=")
                                || value.startsWith("AWS_LAMBDA_LOG_LEVEL="))
                        .toList());
    }

    /**
     * A function's container gets no raw sockets, as AWS Lambda gives a function none, so it cannot forge another
     * container's address to its Runtime API server.
     */
    @Test
    void launchGivesTheFunctionsContainerNoRawSockets() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("raw-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");

        launcher.launch(fn);

        assertTrue(captureRealContainerSpec().linuxOptions().capDrop().contains("NET_RAW"));
    }

    @Test
    void launchLimitsMemoryAndSwapTogetherToTheDeclaredMemorySize() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("memory-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setMemorySize(256);

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(256L * 1024 * 1024, spec.memoryBytes());
        assertNull(spec.nanoCpus());
        assertEquals(256L * 1024 * 1024, spec.linuxOptions().memorySwapBytes(),
                "memory plus swap equal to the memory limit: no swap");
    }

    @Test
    void launchLimitsMemoryAndSwapTogetherToLambdasDefaultWhereNoneIsDeclared() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("default-memory-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(128L * 1024 * 1024, spec.memoryBytes());
        assertEquals(128L * 1024 * 1024, spec.linuxOptions().memorySwapBytes(),
                "memory plus swap equal to the memory limit: no swap");
    }

    @ParameterizedTest
    @CsvSource({", 72357263", "1536, 868287167", "1769, 1000000000", "10240, 5788581119"})
    void launchScalesCpuQuotaWithFunctionMemory(Integer memorySize, long expectedNanoCpus) {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("cpu-fn");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        if (memorySize != null) {
            fn.setMemorySize(memorySize);
        }

        launcher.launch(fn);

        assertEquals(expectedNanoCpus, captureRealContainerSpec().nanoCpus());
    }

    @Test
    void launchSkipsCpuQuotaForLegacyMemoryBelowTheSupportedRange() {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("legacy-memory");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setMemorySize(16);

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertNull(spec.nanoCpus());
        assertEquals(16L * 1024 * 1024, spec.memoryBytes());
    }

    @Test
    void launchSkipsCpuQuotaWhenDockerCannotSupplyIt() {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.scaleCpuWithMemory()).thenReturn(true);
        when(lifecycleManager.cpuQuotaUnavailable()).thenReturn(true);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-cpu-quota");
        fn.setHotReloadHostPath("/home/ci/code");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");

        launcher.launch(fn);

        assertNull(captureRealContainerSpec().nanoCpus());
    }

    @Test
    void launchFunction_hotReloadMountsTheHostDirectoryReadOnlyAtVarTask() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("hot-reload-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setHotReloadHostPath("/home/ci/code");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(1, spec.binds().stream()
                .filter(b -> "/home/ci/code".equals(b.getPath()) && "/var/task".equals(b.getVolume().getPath()))
                .count());
        assertEquals(AccessMode.ro, spec.binds().stream()
                .filter(b -> "/var/task".equals(b.getVolume().getPath()))
                .findFirst().orElseThrow().getAccessMode());
    }

    @Test
    void launchFunction_usesArm64DockerPlatformWhenArchitectureHonouringIsEnabled() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("arm64-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("arm64-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("arm64"));

        launcher.launch(fn);

        assertEquals("linux/arm64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_usesAmd64DockerPlatformForX86Architecture() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("x86-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("x86-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("x86_64"));

        launcher.launch(fn);

        assertEquals("linux/amd64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_usesAmd64DockerPlatformWhenArchitectureIsOmitted() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("default-architecture-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("default-architecture-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals("linux/amd64", captureRealContainerPlatform());
    }

    @Test
    void launchFunction_keepsDaemonDefaultPlatformWhenArchitectureHonouringIsDisabled() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("native-platform-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("native-platform-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(List.of("arm64"));

        launcher.launch(fn);

        captureRealContainerSpec();
        verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver) {
        return newLauncher(selectedResolver, null);
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver,
                                          CurrentContainerNetworkResolver networkResolver) {
        return newLauncher(selectedResolver, networkResolver,
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver,
                                          CurrentContainerNetworkResolver networkResolver,
                                          ContainerReachableEndpoint endpoint) {
        return newLauncher(selectedResolver, networkResolver, new LaunchedContainerAwsEnv(endpoint));
    }

    private ContainerLauncher newLauncher(ImageResolver selectedResolver,
                                          CurrentContainerNetworkResolver networkResolver,
                                          LaunchedContainerAwsEnv awsEnv) {
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer,
                networkResolver, new ContainerEngineDetector(dockerClient));
        return new ContainerLauncher(builder, lifecycleManager, streamingDockerClient, dockerHttp, logStreamer, selectedResolver,
                runtimeApiServerFactory, dockerHostResolver, config, regionResolver, ecrRegistryManager,
                layerService, awsEnv,
                executionRoleCredentials, ec2Service, exitEvents,
                codeVolumeFunctionStore(), vpcNetworkManager, null, time::nanoTime, efsService);
    }

    /**
     * A launcher whose extension shutdown budget is long enough that it cannot run out during a
     * test: a stop that waits when it should not then hangs instead of passing two seconds late.
     */
    private ContainerLauncher patientLauncher(LongSupplier nanoClock) {
        ContainerReachableEndpoint endpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer,
                null, new ContainerEngineDetector(dockerClient));
        return new ContainerLauncher(builder, lifecycleManager, streamingDockerClient, dockerHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, new LaunchedContainerAwsEnv(endpoint),
                executionRoleCredentials, ec2Service, exitEvents,
                codeVolumeFunctionStore(), vpcNetworkManager, null, nanoClock, efsService, PATIENT_EXTENSION_BUDGET);
    }

    @Test
    void protectedNetworkIsReleasedAfterItsWorkload() throws Exception {
        LambdaVpcNetworkManager.Attachment attachment = protectedNetwork();
        LambdaFunction function = protectedFunction();
        function.setVpcId("vpc-protected");
        function.setVpcConfig(Map.of("SubnetIds", List.of("subnet-protected")));
        ContainerHandle handle = launcher.launch(function);
        verify(ec2Service, never()).allocateVpcPrivateIp(anyString(), anyString(), anyString());
        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("container:sg-helper", spec.networkMode());
        assertEquals("true", spec.labels().get(ContainerStorageHelper.SECURITY_GROUP_WORKLOAD_LABEL));

        launcher.stop(handle);

        InOrder order = inOrder(lifecycleManager, vpcNetworkManager, runtimeApiServer);
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(), eq(1));
        order.verify(vpcNetworkManager).release(attachment);
        order.verify(runtimeApiServer).close();
    }

    @ParameterizedTest
    @CsvSource({
            "true, true, true, false",
            "false, true, true, true",
            "true, false, true, true",
            "true, true, false, true"
    })
    void sdkEndpointOverrideFollowsThePreparedVpc(boolean attached, boolean routed, boolean publicApis,
                                                 boolean override) throws Exception {
        if (attached) {
            protectedNetwork();
        }
        lenient().when(config.network().vpcRouting().enabled()).thenReturn(routed);
        lenient().when(config.network().vpcRouting().publicAwsApi()).thenReturn(publicApis);

        launcher.launch(protectedFunction());

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(override, spec.env().stream().anyMatch(value -> value.startsWith("AWS_ENDPOINT_URL=")));
        assertTrue(spec.env().contains("AWS_REGION=us-east-1"));
        assertTrue(spec.env().stream().anyMatch(value -> value.startsWith("AWS_LAMBDA_RUNTIME_API=")));
    }

    @Test
    void routedVpcPreservesAnExplicitFunctionEndpoint() throws Exception {
        protectedNetwork();
        lenient().when(config.network().vpcRouting().enabled()).thenReturn(true);
        lenient().when(config.network().vpcRouting().publicAwsApi()).thenReturn(true);
        LambdaFunction function = protectedFunction();
        function.setEnvironment(Map.of("AWS_ENDPOINT_URL", "https://explicit.example"));

        launcher.launch(function);

        assertTrue(captureRealContainerSpec().env().contains("AWS_ENDPOINT_URL=https://explicit.example"));
    }

    @Test
    void spoofedAwsNamesKeepTheEndpointOfAFunctionWithoutFlocisResolver() throws Exception {
        spoofAwsEndpoints();

        // No embedded DNS server listens, so the function would resolve the real AWS names elsewhere.
        launcher.launch(protectedFunction());

        assertHasFlociEndpoint(captureRealContainerSpec().env());
    }

    @Test
    void spoofedAwsNamesKeepTheEndpointOfAFunctionWhoseNamespaceHasNoFlociResolver() throws Exception {
        spoofAwsEndpoints();
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_RESOLVER));
        protectedNetwork(null);

        launcher.launch(protectedFunction());

        assertHasFlociEndpoint(captureRealContainerSpec().env());
    }

    @Test
    void spoofedAwsNamesKeepTheEndpointOfAFunctionGivenTheHostsCredentials() throws Exception {
        spoofAwsEndpoints();
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_RESOLVER));
        LaunchedContainerAwsEnv awsEnv = spy(new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566)));
        doReturn(true).when(awsEnv).forwardsHostCredentials(any(), any(), any());
        launcher = newLauncher(imageResolver, null, awsEnv);

        launcher.launch(protectedFunction());

        assertHasFlociEndpoint(captureRealContainerSpec().env());
        verify(awsEnv).forwardsHostCredentials(Optional.empty(), Optional.empty(), "111111111111");
    }

    @Test
    void spoofedAwsNamesKeepTheEndpointOfAFunctionWithTheHostsMountedAwsConfig() throws Exception {
        spoofAwsEndpoints();
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_RESOLVER));
        when(config.services().lambda().awsConfigPath()).thenReturn(Optional.of(tempDir.toString()));

        launcher.launch(protectedFunction());

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_CONFIG_FILE=/opt/aws-config/config"), env.toString());
        assertHasFlociEndpoint(env);
    }

    @Test
    void spoofedAwsNamesLeaveAFunctionFlociResolvesForWithoutFlocisEndpointButWithItsOwn() throws Exception {
        spoofAwsEndpoints();
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_RESOLVER));
        LambdaFunction function = protectedFunction();
        function.setEnvironment(Map.of("AWS_ENDPOINT_URL_S3", "https://own-s3.example.test"));

        launcher.launch(function);

        List<String> env = captureRealContainerSpec().env();
        assertFalse(env.stream().filter(value -> !value.startsWith("AWS_ENDPOINT_URL_S3="))
                .anyMatch(WorkloadEndpointEnvironment::isEndpointVariable), env.toString());
        assertTrue(env.contains("AWS_ENDPOINT_URL_S3=https://own-s3.example.test"), env.toString());
        // The function's placeholder keys name its account, and are no use to AWS.
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=111111111111"), env.toString());
    }

    @Test
    void spoofedAwsNamesLeaveAFunctionInANamespaceWithFlocisResolverWithoutFlocisEndpoint() throws Exception {
        spoofAwsEndpoints();
        protectedNetwork(FLOCI_RESOLVER);

        launcher.launch(protectedFunction());

        List<String> env = captureRealContainerSpec().env();
        assertFalse(env.stream().anyMatch(WorkloadEndpointEnvironment::isEndpointVariable), env.toString());
    }

    @ParameterizedTest
    @CsvSource({"floci-net, false", "other-net, true"})
    void spoofedAwsNamesKeepTheEndpointOfAFunctionOnANetworkFlocisResolverIsNotOn(String network, boolean kept)
            throws Exception {
        spoofAwsEndpoints();
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of(FLOCI_RESOLVER));
        // Floci listens on its own address on floci-net, which Docker isolates from every other network.
        CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
        when(networkResolver.resolveNetworkName()).thenReturn(Optional.of("floci-net"));
        when(config.services().lambda().dockerNetwork()).thenReturn(Optional.of(network));
        Network dockerNetwork = mock(Network.class);
        lenient().when(dockerNetwork.getInternal()).thenReturn(false);
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class, RETURNS_SELF);
        lenient().when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        lenient().when(inspectNetwork.exec()).thenReturn(dockerNetwork);

        newLauncher(imageResolver, networkResolver).launch(protectedFunction());

        List<String> env = captureRealContainerSpec().env();
        assertEquals(kept, env.stream().anyMatch(value -> value.startsWith("AWS_ENDPOINT_URL=")), env.toString());
    }

    /** Lenient: a launch that finds no Floci resolver never asks. */
    private void spoofAwsEndpoints() {
        EmulatorConfig.DnsConfig dns = mock(EmulatorConfig.DnsConfig.class);
        lenient().when(config.dns()).thenReturn(dns);
        lenient().when(dns.spoofAwsEndpoints()).thenReturn(true);
    }

    private static void assertHasFlociEndpoint(List<String> env) {
        assertTrue(env.stream().anyMatch(value -> value.startsWith("AWS_ENDPOINT_URL=")), env.toString());
        assertTrue(env.stream().anyMatch(value -> value.startsWith("FLOCI_ENDPOINT=")), env.toString());
    }

    @Test
    void failedProtectedContainerRemovalKeepsNetworkAndRuntimeLease() throws Exception {
        protectedNetwork();
        ContainerHandle handle = launcher.launch(protectedFunction());
        doThrow(new IllegalStateException("Docker removal failed"))
                .when(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(), eq(1));

        assertThrows(IllegalStateException.class, () -> launcher.stop(handle));

        verify(vpcNetworkManager, never()).release(any());
        verify(runtimeApiServer, never()).close();
        verify(runtimeApiServerFactory, never()).release(any());
    }

    @Test
    void failedLaunchReleasesItsPreparedNetwork() throws Exception {
        LambdaVpcNetworkManager.Attachment attachment = protectedNetwork();
        when(lifecycleManager.create(any())).thenThrow(new IllegalStateException("Docker create failed"));
        LambdaFunction function = protectedFunction();

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        verify(vpcNetworkManager).release(attachment);
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void protectedNetworkDoesNotAlsoJoinTheOrdinaryVpcNetwork() throws Exception {
        protectedNetwork();
        LambdaFunction function = protectedFunction();
        function.setVpcId("vpc-protected");
        function.setVpcConfig(Map.of("SubnetIds", List.of("subnet-protected"),
                "SecurityGroupIds", List.of("sg-protected")));

        launcher.launch(function);

        assertEquals("container:sg-helper", captureRealContainerSpec().networkMode());
        verify(ec2Service, never()).allocateVpcPrivateIp(anyString(), anyString(), anyString());
        verify(ec2Service, never()).attachContainerToVpc(anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void failedDnsOnlyLaunchKeepsExistingRemovalBudget() throws Exception {
        when(config.services().lambda().dockerNetwork()).thenReturn(Optional.of("dns-isolated"));
        when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("192.0.2.53"));
        Network network = mock(Network.class);
        when(network.getInternal()).thenReturn(true);
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        when(inspectNetwork.exec()).thenReturn(network);
        InspectVolumeCmd inspectVolume = mock(InspectVolumeCmd.class, RETURNS_DEEP_STUBS);
        when(dockerClient.inspectVolumeCmd(anyString())).thenReturn(inspectVolume);
        when(inspectVolume.exec().getMountpoint()).thenReturn("/daemon/volumes/resolver");
        doThrow(new IllegalStateException("Docker start failed"))
                .when(lifecycleManager).startCreated(eq("container-123"), any());
        LambdaFunction function = protectedFunction();

        assertThrows(IllegalStateException.class, () -> launcher.launch(function));

        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any());
        order.verify(lifecycleManager).removeIfExistsStrict("container-123", true);
        order.verify(lifecycleManager).removeVolumeStrict(anyString());
        verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), eq(1));
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    private LambdaVpcNetworkManager.Attachment protectedNetwork() {
        return protectedNetwork(FLOCI_RESOLVER);
    }

    /** A protected namespace whose resolver file names {@code resolver}, or none. */
    private LambdaVpcNetworkManager.Attachment protectedNetwork(String resolver) {
        LambdaVpcNetworkManager.Attachment attachment = new LambdaVpcNetworkManager.Attachment(
                "111111111111", "us-east-1", "eni-protected", "sg-helper", resolver);
        when(vpcNetworkManager.prepare(any(), anyString(), anyString(), anyInt(), any()))
                .thenReturn(Optional.of(attachment));
        return attachment;
    }

    private LambdaFunction protectedFunction() throws IOException {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("protected-function");
        function.setFunctionArn("arn:aws:lambda:us-east-1:111111111111:function:protected-function");
        function.setRuntime("nodejs20.x");
        function.setHandler("index.handler");
        function.setCodeLocalPath(Files.createDirectory(tempDir.resolve("protected-code")).toString());
        return function;
    }

    private void stubSelectedDaemonVersion(String platformName, List<VersionComponent> components) {
        VersionCmd versionCmd = mock(VersionCmd.class);
        Version version = mock(Version.class);
        when(dockerClient.versionCmd()).thenReturn(versionCmd);
        when(versionCmd.exec()).thenReturn(version);
        when(version.getPlatform()).thenReturn(new VersionPlatform().withName(platformName));
        when(version.getComponents()).thenReturn(components);
    }

    @ParameterizedTest
    @CsvSource({
            "arm64, true, , linux/arm64, arm64",
            "x86_64, true, , linux/amd64, amd64",
            ", true, , linux/amd64, amd64",
            "arm64, false, , , fallback",
            "arm64, true, --platform linux/amd64, linux/amd64, amd64",
            "x86_64, false, --platform linux/arm64, linux/arm64, arm64"
    })
    void launchFunction_selectsRuntimePinForEffectiveContainerPlatform(
            String architecture, boolean honourArchitecture, String flags,
            String expectedPlatform, String expectedImage) throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        lenient().when(lambda.honourArchitectures()).thenReturn(honourArchitecture);
        when(lambda.dockerFlags()).thenReturn(Optional.ofNullable(flags));
        when(lambda.runtimeImages()).thenReturn(Map.of(
                "nodejs20.x", "registry.example/node:fallback",
                "nodejs20.x.linux.amd64", "registry.example/node:amd64",
                "nodejs20.x.linux.arm64", "registry.example/node:arm64"));
        launcher = newLauncher(new ImageResolver(config));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("runtime-pin-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("runtime-pin-code")).toString());
        if (architecture != null) {
            fn.setArchitectures(List.of(architecture));
        }

        launcher.launch(fn);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        if (expectedPlatform == null) {
            verify(lifecycleManager).create(spec.capture());
            verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
        } else {
            verify(lifecycleManager).create(spec.capture(), eq(expectedPlatform));
        }
        assertEquals("registry.example/node:" + expectedImage, spec.getValue().image());
    }

    @ParameterizedTest
    @MethodSource("invalidPersistedArchitectures")
    void launchFunction_rejectsInvalidPersistedArchitecturesBeforeCreatingContainer(
            List<String> architectures) throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.honourArchitectures()).thenReturn(true);
        Path codePath = Files.createDirectory(tempDir.resolve("legacy-invalid-architecture-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("legacy-invalid-architecture-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setArchitectures(architectures);

        IllegalStateException exception = assertThrows(IllegalStateException.class,
                () -> launcher.launch(fn));

        assertEquals("Invalid persisted architectures " + architectures
                + " for function 'legacy-invalid-architecture-fn'", exception.getMessage());
        verify(lifecycleManager, never()).create(any(ContainerSpec.class));
        verify(lifecycleManager, never()).create(any(ContainerSpec.class), anyString());
        assertSame(architectures, fn.getArchitectures());
    }

    private static Stream<List<String>> invalidPersistedArchitectures() {
        return Stream.of(
                List.of(),
                List.of("riscv64"),
                List.of("arm64", "x86_64"));
    }

    @ParameterizedTest
    @CsvSource({"arm64, ", "x86_64, --platform linux/arm64"})
    void launchFunction_usesArm64DockerPlatformForCodeVolumeHelper(String architecture, String flags)
            throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        lenient().when(lambda.honourArchitectures()).thenReturn(true);
        when(lambda.dockerFlags()).thenReturn(Optional.ofNullable(flags));
        Path codePath = Files.createDirectory(tempDir.resolve("large-arm64-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("large-arm64-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("large-arm64-code-sha");
        fn.setArchitectures(List.of(architecture));

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
        });

        ArgumentCaptor<String> platformCaptor = ArgumentCaptor.forClass(String.class);
        verify(lifecycleManager, times(2)).create(any(ContainerSpec.class), platformCaptor.capture());
        assertTrue(platformCaptor.getAllValues().stream()
                .allMatch("linux/arm64"::equals));
        ArgumentCaptor<ContainerSpec> specs = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager, times(2)).create(specs.capture(), anyString());
        for (ContainerSpec spec : specs.getAllValues()) {
            assertEquals("4566", spec.labels().get("io.floci.owner"));
            assertEquals("lambda", spec.labels().get("io.floci.service"));
            assertNotNull(spec.labels().get("io.floci.lambda.run"));
        }
        assertEquals(specs.getAllValues().getFirst().labels().get("io.floci.lambda.run"),
                specs.getAllValues().getLast().labels().get("io.floci.lambda.run"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void coldStartRetriesAFailedStartupSweepOnlyWhenEnabled(boolean enabled) throws Exception {
        when(config.services().lambda().reconcileContainersOnStartup()).thenReturn(enabled);
        ListContainersCmd inventory = dockerClient.listContainersCmd();
        lenient().when(inventory.exec()).thenThrow(new IllegalStateException("daemon unavailable"))
                .thenReturn(List.of());
        launcher.removeLeftoverContainers();

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("retry-cleanup");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("code")).toString());
        launcher.launch(fn);
        launcher.removeLeftoverContainers();

        verify(inventory, times(enabled ? 3 : 0)).exec();
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "--label io.floci.owner=foreign --label io.floci.lambda.run=forged --label io.floci.service=ecs"})
    void launchFunction_labelsContainerWithResourceIdentity(String flags) throws Exception {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(flags));
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("standard-fn");
        fn.setFunctionArn("arn:aws:lambda:us-west-2:222222222222:function:standard-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("4566", spec.labels().get("io.floci.owner"));
        assertNotNull(spec.labels().get("io.floci.lambda.run"));
        assertNotEquals("forged", spec.labels().get("io.floci.lambda.run"));
        assertEquals(Map.of(
                "io.floci", "aws",
                "io.floci.service", "lambda",
                "io.floci.resource-id", "standard-fn",
                "io.floci.account", "222222222222",
                "io.floci.region", "us-west-2",
                "io.floci.owner", "4566",
                "io.floci.vpc", "none",
                "io.floci.lambda.run", spec.labels().get("io.floci.lambda.run")),
                spec.labels());
    }

    @ParameterizedTest
    @CsvSource({"java21, true", "java8.al2, true", "java17, true", "nodejs20.x, false", "python3.13, false",
            "provided.al2023, false"})
    void launchFunction_hasTheJvmsOfAJavaRuntimeTrustFlocisCa(String runtime, boolean javaTrustStore)
            throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("runtime-fn");
        fn.setRuntime(runtime);
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertEquals(javaTrustStore, captureRealContainerSpec().javaTrustStore());
        assertTrue(captureRealContainerSpec().init(), "Runtime must receive normal Unix shutdown signals");
    }

    @ParameterizedTest
    @CsvSource({"python3.12, true", "nodejs22.x, true", "java21, true", "ruby3.3, true", "dotnet8, true",
            "provided.al2023, false", "provided.al2, false"})
    void launchFunction_namesFlociOverHttpsUnderTlsForAManagedRuntime(String runtime, boolean https)
            throws Exception {
        TlsCertificateManager certificates = enableTlsServing();

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(presigningFunction(runtime));

        ContainerSpec spec = captureRealContainerSpec();
        // The fork's configured transport applies to the baseline, including custom runtimes.
        // Managed runtimes additionally retain upstream's certificate-checked endpoint metadata.
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=https://127.0.0.1:4566"));
        assertEquals(https ? "https://127.0.0.1:4566" : null, spec.httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsAContainerImageOnFlociOverHttpUnderTls() {
        TlsCertificateManager certificates = enableTlsServing();

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(imageFunction());

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsFlociOverHttpWhenTheCertificateDoesNotNameItsHost() throws Exception {
        TlsCertificateManager certificates = enableTlsServing();
        when(certificates.serves("127.0.0.1")).thenReturn(false);

        newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                embeddedDnsServer, certificates, 4566)).launch(presigningFunction("python3.12"));

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    @Test
    void launchFunction_keepsFlociOverHttpWithTlsOff() throws Exception {
        launcher.launch(presigningFunction("python3.12"));

        assertNull(captureRealContainerSpec().httpsFlociEndpoint());
    }

    // A zip function on runtime, with an empty code directory: one whose SDK presigns URLs naming Floci.
    private LambdaFunction presigningFunction(String runtime) throws IOException {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("presigning-fn");
        fn.setRuntime(runtime);
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        return fn;
    }

    // TLS on, Floci on port 4566, under a certificate that names every host.
    private TlsCertificateManager enableTlsServing() {
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        lenient().when(tls.enabled()).thenReturn(true);
        lenient().when(config.tls()).thenReturn(tls);
        lenient().when(config.port()).thenReturn(4566);
        TlsCertificateManager certificates = mock(TlsCertificateManager.class);
        lenient().when(certificates.serves(anyString())).thenReturn(true);
        return certificates;
    }

    @Test
    void launchFunction_hasTheJvmsOfAContainerImageTrustFlocisCa() {
        launcher.launch(imageFunction());

        assertTrue(captureRealContainerSpec().javaTrustStore());
        assertTrue(captureRealContainerSpec().init(), "Custom images also need signal forwarding and reaping");
    }

    @ParameterizedTest
    @CsvSource({
            "/var/lang/lib/security/cacerts, false",
            "/var/lang/lib/security, false",
            "/etc/pki/ca-trust/extracted/java/cacerts, false",
            "/etc/pki/ca-trust/extracted/java, false",
            "/var/lang/lib/security/cacerts.backup, true",
            "/VAR/lang/lib/security, true",
            "/var/lang/lib/../lib/security, false",
            "/var/lang//lib/security/, false",
            "/var/lang/lib/security/../other, true",
            "/opt/cacerts, true"
    })
    void launchFunction_keepsAnExplicitlyMountedRuntimeTrustStore(String destination, boolean injectStore)
            throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--volume /host/trust:" + destination + ":ro"));
        when(imageResolver.resolve(eq("java21"), any())).thenReturn("public.ecr.aws/lambda/java:21");
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("mounted-trust");
        fn.setRuntime("java21");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setEnvironment(Map.of("JAVA_TOOL_OPTIONS", "-Dapplication.option=kept"));

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals(injectStore, spec.javaTrustStore());
        assertTrue(spec.env().contains("JAVA_TOOL_OPTIONS=-Dapplication.option=kept"));
        assertTrue(spec.binds().stream().anyMatch(bind -> bind.getVolume().getPath().equals(destination)
                && bind.getAccessMode() == AccessMode.ro));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void launchFunction_keepsAutomaticTrustForCustomJavaRuntimeImages(boolean platformOverride) throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.dockerFlags()).thenReturn(Optional.of(
                "--platform linux/arm64 --volume /host/trust:/var/lang/lib/security/cacerts:ro"));
        when(lambda.runtimeImages()).thenReturn(Map.of(
                platformOverride ? "java21.linux.arm64" : "java21", "registry.example/custom-java:21"));
        launcher = newLauncher(new ImageResolver(config));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("custom-java-mounted-trust");
        fn.setRuntime("java21");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("custom-java-code")).toString());

        launcher.launch(fn);

        ArgumentCaptor<ContainerSpec> captured = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(captured.capture(), eq("linux/arm64"));
        assertEquals("registry.example/custom-java:21", captured.getValue().image());
        assertTrue(captured.getValue().javaTrustStore());
    }

    @Test
    void launchFunction_createsWithoutBindMountsOrVolume_forSmallCode() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("standard-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        // Small code is copied directly into /var/task (the fast path), NOT bind-mounted...
        assertTrue(spec.binds().isEmpty(), "Function should NOT have bind mounts");
        // ...and NOT served from a named volume (that's reserved for large code).
        assertNull(varTaskVolumeMount(spec), "small code should NOT mount /var/task from a volume");
        // The code is tar-copied straight into /var/task on the real container.
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be copied directly into /var/task");
    }

    @Test
    void launchFunction_inPodmanComposeBridgeUsesFlociIpWithoutHostGateway() {
        CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
        when(networkResolver.resolveNetworkName()).thenReturn(Optional.of("podman_compose_default"));
        when(dockerHostResolver.resolve()).thenReturn("10.89.0.5");
        lenient().when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of("db.internal:10.0.0.5")));
        stubDaemonVersion(dockerClient, "linux/amd64/fedora-42",
                List.of(new VersionComponent().withName("Podman Engine")));

        newLauncher(imageResolver, networkResolver).launch(imageFunction());

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("podman_compose_default", spec.networkMode());
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=10.89.0.5:9000"));
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://10.89.0.5:4566"));
        assertEquals(List.of("db.internal:10.0.0.5"), spec.extraHosts());
    }

    @Test
    void launchFunction_inNativeLinuxDockerBridgeKeepsHostAliasWithFlociIpCallback() {
        CurrentContainerNetworkResolver networkResolver = mock(CurrentContainerNetworkResolver.class);
        when(networkResolver.resolveNetworkName()).thenReturn(Optional.of("docker_compose_default"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.5");
        lenient().when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());
        LambdaFunction fn = imageFunction();
        fn.setEnvironment(Map.of("HOST_SERVICE_URL", "http://host.docker.internal:8080"));

        newLauncher(imageResolver, networkResolver).launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("docker_compose_default", spec.networkMode());
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=172.18.0.5:9000"));
        assertTrue(spec.env().contains("HOST_SERVICE_URL=http://host.docker.internal:8080"));
        assertTrue(spec.extraHosts().contains("host.docker.internal:host-gateway"));
    }

    @Test
    void launchFunction_onNativeLinuxDockerAddsHostGatewayForCallback() {
        when(dockerHostResolver.resolve()).thenReturn("host.docker.internal");
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());

        launcher.launch(imageFunction());

        ContainerSpec spec = captureRealContainerSpec();
        assertTrue(spec.env().contains("AWS_LAMBDA_RUNTIME_API=host.docker.internal:9000"));
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://host.docker.internal:4566"));
        assertEquals(List.of("host.docker.internal:host-gateway"), spec.extraHosts());
    }

    @Test
    void launchFunction_prefersHostAliasFromDockerFlags() {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--add-host host.docker.internal:192.0.2.10"));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);

        launcher.launch(imageFunction());

        assertEquals(List.of("host.docker.internal:192.0.2.10"), captureRealContainerSpec().extraHosts());
        verify(dockerClient, never()).versionCmd();
    }

    @Test
    void launchFunction_prefersHostAliasFromExtraHosts() {
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of(
                "host.docker.internal:192.0.2.11", "db.internal:192.0.2.12")));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);

        launcher.launch(imageFunction());

        assertEquals(List.of("host.docker.internal:192.0.2.11", "db.internal:192.0.2.12"),
                captureRealContainerSpec().extraHosts());
        verify(dockerClient, never()).versionCmd();
    }

    @Test
    void launchFunction_ignoresEmptyHostAliasFromExtraHosts() {
        when(config.services().lambda().extraHosts()).thenReturn(Optional.of(List.of("host.docker.internal:")));
        when(dockerHostResolver.isLinuxHost()).thenReturn(true);
        stubDaemonVersion(dockerClient, "Docker Engine - Community", List.of());

        launcher.launch(imageFunction());

        assertEquals(List.of("host.docker.internal:host-gateway"), captureRealContainerSpec().extraHosts());
        verify(dockerClient, times(1)).versionCmd();
    }

    @Test
    void launchFunction_appliesConfiguredDockerFlagsToRealContainer() throws Exception {
        InspectNetworkCmd inspectNetwork = mock(InspectNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectNetwork);
        Network network = mock(Network.class);
        when(network.getInternal()).thenReturn(false);
        when(inspectNetwork.exec()).thenReturn(network);
        lenient().when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(dockerHostResolver.resolve()).thenReturn("172.18.0.9");
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--env NODE_EXTRA_CA_CERTS=/opt/certs/root.pem "
                        + "--volume /tmp/certs:/opt/certs:ro --add-host api.local:host-gateway "
                        + "--tmpfs /tmp:rw,exec,size=512m --tmpfs /scratch --storage-opt size=1g "
                        + "--dns 1.1.1.1 --label purpose=debug --network lambda-net "
                        + "--user 1000:1000 --privileged --publish 127.0.0.1:5050:5050"));
        Path codePath = Files.createDirectory(tempDir.resolve("flags-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("flags-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertTrue(spec.env().contains("NODE_EXTRA_CA_CERTS=/opt/certs/root.pem"));
        assertEquals(Map.of("/tmp", "rw,exec,size=512m", "/scratch", ""), spec.linuxOptions().tmpfs());
        assertEquals(Map.of("size", "1g"), spec.linuxOptions().storageOpts());
        assertEquals("lambda-net", spec.networkMode());
        assertEquals("1000:1000", spec.user());
        assertTrue(spec.privileged());
        assertEquals(Map.of(5050, 5050), spec.portBindings());
        assertEquals(List.of(5050), spec.loopbackPortBindings());
        assertTrue(spec.extraHosts().contains("api.local:host-gateway"));
        assertEquals(List.of("1.1.1.1"), spec.dnsServers());
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://172.18.0.9:4566"));
        assertEquals("debug", spec.labels().get("purpose"));
        assertEquals("/opt/certs", spec.binds().getFirst().getVolume().getPath());
        assertEquals("/tmp/certs", spec.binds().getFirst().getPath());
    }

    @Test
    void launchFunction_usesEmbeddedDnsEndpointWithoutExplicitResolvers() throws Exception {
        when(embeddedDnsServer.getServerIp()).thenReturn(Optional.of("172.18.0.4"));
        when(config.dns()).thenReturn(mock(EmulatorConfig.DnsConfig.class));
        Path codePath = Files.createDirectory(tempDir.resolve("embedded-dns-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("embedded-dns-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        assertEquals("172.18.0.4", spec.dnsServers().getFirst());
        assertTrue(spec.env().contains("AWS_ENDPOINT_URL=http://localhost.floci.io:4566"));
    }

    @Test
    void launchFunction_rejectsBlankTmpfsTarget() {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of("--tmpfs :size=512m"));

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> launcher.launch(imageFunction()));

        assertTrue(exception.getMessage().contains("tmpfs target"));
    }

    @Test
    void launchFunction_rejectsPublishedPortBoundToUnsupportedHostAddress() throws Exception {
        when(config.services().lambda().dockerFlags()).thenReturn(Optional.of(
                "--publish 192.0.2.10:5050:5050"));
        Path codePath = Files.createDirectory(tempDir.resolve("unsupported-publish-address-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("unsupported-publish-address-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> launcher.launch(fn));

        assertTrue(exception.getMessage().contains("127.0.0.1"));
    }

    @Test
    void launchFunction_mountsConfiguredFileSystemVolume() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("efs-code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("efs-fn");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:efs-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(
                "arn:aws:elasticfilesystem:us-east-1:000000000000:access-point/fsap-0123456789abcdef0",
                "/mnt/shared")));

        launcher.launch(fn);

        String expectedVolumeName = "floci-aws-efs-fsap-0123456789abcdef0-"
                + "9d6eafd2aec94d4518a004f005725b4b3c673c1506436bb7368cfd5450fc0810";
        verify(lifecycleManager).ensureSharedVolume(expectedVolumeName,
                OptionalInt.empty(), OptionalInt.empty(), Optional.empty(), "busybox:stable");
        Mount mount = captureRealContainerSpec().mounts().stream()
                .filter(candidate -> "/mnt/shared".equals(candidate.getTarget()))
                .findFirst()
                .orElseThrow();
        assertEquals(MountType.VOLUME, mount.getType());
        assertEquals(expectedVolumeName, mount.getSource());
        assertTrue(!Boolean.TRUE.equals(mount.getReadOnly()));
    }

    @Test
    void backgroundLaunchAppliesAccessPointOwnershipFromOwningAccount() throws Exception {
        String accessPointId = "fsap-0123456789abcdef0";
        String owner = "123456789012";
        String accessPointArn = "arn:aws:elasticfilesystem:us-west-2:" + owner + ":access-point/" + accessPointId;
        CreationInfo creationInfo = new CreationInfo();
        creationInfo.setOwnerUid(1000L);
        creationInfo.setOwnerGid(1001L);
        creationInfo.setPermissions("2775");
        RootDirectory rootDirectory = new RootDirectory();
        rootDirectory.setCreationInfo(creationInfo);
        PosixUser posixUser = new PosixUser();
        posixUser.setUid(1000L);
        posixUser.setGid(1001L);
        posixUser.setSecondaryGids(List.of(1002L, 1003L));
        AccessPointDescription accessPoint = new AccessPointDescription();
        accessPoint.setAccessPointId(accessPointId);
        accessPoint.setAccessPointArn(accessPointArn);
        accessPoint.setRootDirectory(rootDirectory);
        accessPoint.setPosixUser(posixUser);
        AccountAwareStorageBackend<AccessPointDescription> accessPoints =
                AccountAwareStorageBackend.inMemory("000000000000");
        accessPoints.putForAccount(owner, "us-west-2::" + accessPointId, accessPoint);
        EfsService storedEfs = new EfsService(new InMemoryStorageFactory("000000000000")
                .withStore("efs-accesspoints.json", accessPoints), regionResolver, mock(Ec2Service.class));
        when(efsService.findAccessPointByArn(accessPointArn))
                .thenAnswer(call -> storedEfs.findAccessPointByArn(call.getArgument(0)));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("efs-posix-fn");
        fn.setFunctionArn("arn:aws:lambda:us-west-2:" + owner + ":function:efs-posix-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("efs-posix-code")).toString());
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(accessPointArn, "/mnt/shared")));

        ContainerHandle handle = CompletableFuture.supplyAsync(() -> launcher.launch(fn)).get(10, TimeUnit.SECONDS);

        try {
            String volumeName = "floci-aws-" + ContainerLauncher.efsVolumeToken(accessPointArn);
            verify(lifecycleManager).ensureAccessPointVolume(volumeName, 1000L, 1001L, "2775", "busybox:stable");
            ContainerSpec spec = captureRealContainerSpec();
            Mount accessPointMount = spec.mounts().stream()
                    .filter(mount -> "/mnt/shared".equals(mount.getTarget()))
                    .findFirst()
                    .orElseThrow();
            assertEquals(Boolean.TRUE, accessPointMount.getVolumeOptions().getNoCopy());
            assertEquals(List.of("1001", "1002", "1003"), spec.groupAdd());
            assertNull(spec.user());
        } finally {
            launcher.stop(handle);
        }
    }

    @Test
    void launchFunction_createsBeforeCopyAndStartsAfter() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("code"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("order-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        // Small code takes the direct-copy path: the real container is created, its code is
        // tar-copied straight into /var/task, and only then is it started. No populate helper.
        //   create(real) -> copy /var/task (real) -> start(real).
        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).create(any());
        inOrder.verify(dockerClient).copyArchiveToContainerCmd("container-123");
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());

        // The code is copied to /var/task on the real container (no helper populate for small code).
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be tar-copied directly to /var/task");
        assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "/var/task should be copied exactly once (the direct per-container copy)");

        // No populate helper is created/discarded for small code.
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());

        // createAndStart must NOT be called — Lambda uses the split path
        verify(lifecycleManager, never()).createAndStart(any());
        verify(dockerClient, never()).connectToNetworkCmd();
    }

    @Test
    void additionalNetworksAreConnectedBeforeTheFunctionStarts() {
        LambdaFunction fn = networkFunction();
        SmallRyeConfig mapped = new SmallRyeConfigBuilder()
                .withSources(new EnvConfigSource(Map.of(
                        "FLOCI_SERVICES_LAMBDA_ADDITIONAL_DOCKER_NETWORKS",
                        "primary-net,metadata-net,peer-net"), 300))
                .withMapping(EmulatorConfig.class)
                .build();
        when(config.services().lambda().dockerNetwork()).thenReturn(Optional.of("primary-net"));
        when(config.services().lambda().additionalDockerNetworks())
                .thenReturn(mapped.getConfigMapping(EmulatorConfig.class).services().lambda().additionalDockerNetworks());
        stubNetworkLookups("primary-net", "", Map.of(
                "primary-net", "primary-id", "metadata-net", "metadata-id", "peer-net", "peer-id"));
        ConnectToNetworkCmd metadata = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        ConnectToNetworkCmd peer = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.connectToNetworkCmd()).thenReturn(metadata, peer);

        launcher.launch(fn);

        assertEquals("primary-net", captureRealContainerSpec().networkMode());
        InOrder order = inOrder(lifecycleManager, metadata, peer);
        order.verify(lifecycleManager).create(any());
        order.verify(metadata).withNetworkId("metadata-id");
        order.verify(metadata).withContainerId("container-123");
        order.verify(metadata).exec();
        order.verify(peer).withNetworkId("peer-id");
        order.verify(peer).withContainerId("container-123");
        order.verify(peer).exec();
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(dockerClient, times(2)).connectToNetworkCmd();
        ArgumentCaptor<ContainerNetwork> endpoint = ArgumentCaptor.forClass(ContainerNetwork.class);
        verify(metadata).withContainerNetwork(endpoint.capture());
        assertEquals(-1, new ObjectMapper().valueToTree(endpoint.getValue()).path("GwPriority").asInt());
    }

    @Test
    void additionalNetworkAliasesDoNotReconnectThePrimaryOrDuplicateAnEndpoint() {
        when(config.services().lambda().additionalDockerNetworks())
                .thenReturn(Optional.of(List.of("primary-id", "metadata-net", "metadata-id")));
        stubNetworkLookups("primary-net", "primary-id", Map.of(
                "primary-id", "primary-id", "metadata-net", "metadata-id", "metadata-id", "metadata-id"));
        ConnectToNetworkCmd metadata = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.connectToNetworkCmd()).thenReturn(metadata);

        launcher.launch(networkFunction());

        verify(dockerClient, times(1)).connectToNetworkCmd();
        verify(metadata).withNetworkId("metadata-id");
        verify(metadata).exec();
        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void missingNetworkLookupReleasesTheCreatedContainer() {
        when(config.services().lambda().additionalDockerNetworks())
                .thenReturn(Optional.of(List.of("missing-net")));
        stubNetworkLookups("primary-net", "primary-id", Map.of());

        assertThrows(NotFoundException.class, () -> launcher.launch(networkFunction()));

        verify(dockerClient, never()).connectToNetworkCmd();
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void absentAdditionalNetworksPreserveTheDefaultLaunch() {
        SmallRyeConfig mapped = new SmallRyeConfigBuilder()
                .withSources(new EnvConfigSource(Map.of(), 300))
                .withMapping(EmulatorConfig.class)
                .build();
        Optional<List<String>> networks = mapped.getConfigMapping(EmulatorConfig.class)
                .services().lambda().additionalDockerNetworks();
        assertTrue(networks.isEmpty());
        when(config.services().lambda().additionalDockerNetworks()).thenReturn(networks);

        launcher.launch(networkFunction());

        verify(lifecycleManager).create(any());
        verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(dockerClient, never()).connectToNetworkCmd();
    }

    @Test
    void failedAdditionalNetworkAttachmentReleasesTheContainerAndRoleSession() {
        LambdaFunction fn = networkFunction();
        when(config.services().lambda().additionalDockerNetworks())
                .thenReturn(Optional.of(List.of("metadata-net", "missing-net")));
        stubNetworkLookups("primary-net", "primary-id", Map.of(
                "metadata-net", "metadata-id", "missing-net", "missing-id"));
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIANETWORKFAIL", "role-secret", "role-token")));
        ConnectToNetworkCmd metadata = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        ConnectToNetworkCmd missing = mock(ConnectToNetworkCmd.class, RETURNS_SELF);
        when(dockerClient.connectToNetworkCmd()).thenReturn(metadata, missing);
        doThrow(new IllegalStateException("network disappeared")).when(missing).exec();

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> launcher.launch(fn));

        assertEquals("network disappeared", failure.getMessage());
        verify(metadata).exec();
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(executionRoleCredentials).unregister("222233334444", "ASIANETWORKFAIL");
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @ParameterizedTest
    @MethodSource("invalidAdditionalNetworks")
    void invalidAdditionalNetworksFailBeforeContainerCreation(List<String> networks) {
        when(config.services().lambda().additionalDockerNetworks()).thenReturn(Optional.of(networks));

        assertThrows(IllegalArgumentException.class, () -> launcher.launch(networkFunction()));

        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(dockerClient, never()).connectToNetworkCmd();
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    private static Stream<List<String>> invalidAdditionalNetworks() {
        return Stream.of(List.of(""), List.of("same", "same"), List.of("../outside"), List.of("two names"));
    }

    private void stubNetworkLookups(String primaryName, String primaryId, Map<String, String> ids) {
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        InspectContainerResponse container = mock(InspectContainerResponse.class);
        NetworkSettings settings = mock(NetworkSettings.class);
        when(dockerClient.inspectContainerCmd("container-123")).thenReturn(inspect);
        when(inspect.exec()).thenReturn(container);
        when(container.getNetworkSettings()).thenReturn(settings);
        lenient().when(container.getConfig()).thenReturn(new ContainerConfig().withWorkingDir(""));
        when(settings.getNetworks()).thenReturn(Map.of(
                primaryName, new ContainerNetwork().withNetworkID(primaryId)));
        InspectNetworkCmd networkLookup = mock(InspectNetworkCmd.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(networkLookup);
        AtomicReference<String> requested = new AtomicReference<>();
        when(networkLookup.withNetworkId(anyString())).thenAnswer(call -> {
            requested.set(call.getArgument(0));
            return networkLookup;
        });
        Map<String, Network> resolved = new LinkedHashMap<>();
        ids.forEach((name, id) -> {
            Network network = mock(Network.class);
            when(network.getId()).thenReturn(id);
            resolved.put(name, network);
        });
        when(networkLookup.exec()).thenAnswer(call -> {
            Network network = resolved.get(requested.get());
            if (network == null) {
                throw new NotFoundException("Network not found");
            }
            return network;
        });
    }

    private static LambdaFunction networkFunction() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("network-function");
        fn.setAccountId("222233334444");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:222233334444:function:network-function");
        fn.setPackageType("Image");
        fn.setImageUri("unit-lambda:latest");
        return fn;
    }

    @Test
    void launchFunction_imageWorkingDirectoryLambdasUserCannotEnter_failsInitWithoutStarting() throws Exception {
        workingDirectory("/home/nonroot");
        directoryMode("/home", 0755);
        directoryMode("/home/nonroot", 0700);

        LambdaInitException error = assertThrows(LambdaInitException.class, () -> launcher.launch(imageFunction()));

        assertEquals("Runtime.InvalidEntrypoint", error.errorType());
        verify(lifecycleManager, never()).startCreated(any(), any());
    }

    @Test
    void launchFunction_imageWorkingDirectoryEveryoneCanEnter_starts() throws Exception {
        workingDirectory("/srv/app");
        directoryMode("/srv", 0755);
        directoryMode("/srv/app", 0755);

        launcher.launch(imageFunction());

        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void launchFunction_imageWorkingDirectoryOnAMountedFileSystem_starts() throws Exception {
        workingDirectory("/mnt/efs/app");
        directoryMode("/mnt", 0755);
        directoryMode("/mnt/efs", 0700);
        LambdaFunction fn = imageFunction();
        fn.setFileSystemConfigs(List.of(new LambdaFileSystemConfig(
                "arn:aws:elasticfilesystem:us-east-1:222233334444:access-point/fsap-0123456789abcdef0",
                "/mnt/efs")));

        launcher.launch(fn);

        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    private void workingDirectory(String workingDir) {
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        lenient().when(containerConfig.getWorkingDir()).thenReturn(workingDir);
        InspectContainerResponse inspected = mock(InspectContainerResponse.class);
        lenient().when(inspected.getConfig()).thenReturn(containerConfig);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        lenient().when(inspect.exec()).thenReturn(inspected);
        lenient().when(dockerClient.inspectContainerCmd("container-123")).thenReturn(inspect);
    }

    private void directoryMode(String path, int mode) {
        lenient().when(dockerHttp.execute(argThat(request -> request != null
                        && ("/containers/container-123/archive?path="
                                + UrlEscapers.urlFormParameterEscaper().escape(path)).equals(request.path()))))
                .thenReturn(statResponse(1 << 31 | mode));
    }

    /** The stat answer Docker's {@code HEAD /containers/{id}/archive} sends in its header. */
    private static DockerHttpClient.Response statResponse(int goMode) {
        String stat = Base64.getEncoder().encodeToString(
                ("{\"mode\":" + goMode + ",\"linkTarget\":\"\"}").getBytes(StandardCharsets.UTF_8));
        return new DockerHttpClient.Response() {
            @Override
            public int getStatusCode() {
                return 200;
            }

            @Override
            public Map<String, List<String>> getHeaders() {
                return Map.of("X-Docker-Container-Path-Stat", List.of(stat));
            }

            @Override
            public InputStream getBody() {
                return InputStream.nullInputStream();
            }

            @Override
            public void close() {
            }
        };
    }

    private static LambdaFunction imageFunction() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-function");
        fn.setAccountId("222233334444");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:222233334444:function:image-function");
        fn.setPackageType("Image");
        fn.setImageUri("unit-lambda:latest");
        return fn;
    }

    @Test
    void launchFunction_injectsDefaultAwsCredentials() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-defaults"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("creds-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")),
                "AWS_ACCESS_KEY_ID should be injected when awsConfigPath is absent");
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")),
                "AWS_SECRET_ACCESS_KEY should be injected when awsConfigPath is absent");
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")),
                "AWS_SESSION_TOKEN should be injected when awsConfigPath is absent");
        assertFalse(env.contains("AWS_EC2_METADATA_DISABLED=true"),
                "with IAM enforcement off the SDK is not kept from instance metadata");
    }

    @Test
    void launchFunction_underIamEnforcementGetsNoPlaceholderKeysAndNoInstanceMetadata() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-enforced"));
        enforceIam();
        launcher = newLauncher(new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), config));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("creds-enforced-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")));
        assertTrue(env.contains("AWS_EC2_METADATA_DISABLED=true"));
    }

    @Test
    void launchFunction_underIamEnforcementARoleSessionIsKeptAndNotCutOffFromItsOwnCredentials() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-enforced-role"));
        enforceIam();
        launcher = newLauncher(new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566), config));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("creds-enforced-role-fn");
        fn.setAccountId("000000000000");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAROLEKEY", "role-secret", "role-token")));

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAROLEKEY"));
        assertFalse(env.contains("AWS_EC2_METADATA_DISABLED=true"));
    }

    private void enforceIam() {
        EmulatorConfig.IamServiceConfig iam = mock(EmulatorConfig.IamServiceConfig.class);
        // Lenient: a launch that holds a role session never reads the switch, which is what that test shows.
        lenient().when(iam.enforcementEnabled()).thenReturn(true);
        lenient().when(config.services().iam()).thenReturn(iam);
    }

    private ContainerLauncher newLauncher(LaunchedContainerAwsEnv awsEnv) {
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer,
                null, new ContainerEngineDetector(dockerClient));
        return new ContainerLauncher(builder, lifecycleManager, streamingDockerClient, dockerHttp, logStreamer,
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager, layerService, awsEnv, executionRoleCredentials, ec2Service, efsService,
                mock(DockerExitEvents.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"$LATEST", "1", "7"})
    void onDemandLaunchUsesTheSelectedVersion(String version) {
        LambdaFunction fn = imageFunction();
        fn.setVersion(version);
        fn.setEnvironment(Map.of("AWS_LAMBDA_FUNCTION_VERSION", "user-override"));

        launcher.launch(fn);

        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=" + version),
                captureRealContainerSpec().env().stream()
                        .filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
    }

    @Test
    void provisionedLaunchUsesTheImmutableVersionAndPlatformInitializationType() throws Exception {
        stubExtensionDiscovery("example-extension");
        when(logStreamer.execLogCallbackForAccount(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(new ResultCallback.Adapter<>());
        LambdaFunction fn = imageFunction();
        fn.setVersion("7");
        fn.setEnvironment(Map.of("AWS_LAMBDA_INITIALIZATION_TYPE", "on-demand",
                "AWS_LAMBDA_FUNCTION_VERSION", "$LATEST"));
        launcher.launchProvisioned(fn);
        List<String> env = captureRealContainerSpec().env();
        assertEquals(List.of("AWS_LAMBDA_FUNCTION_VERSION=7"),
                env.stream().filter(value -> value.startsWith("AWS_LAMBDA_FUNCTION_VERSION=")).toList());
        assertEquals(List.of("AWS_LAMBDA_INITIALIZATION_TYPE=provisioned-concurrency"),
                env.stream().filter(value -> value.startsWith("AWS_LAMBDA_INITIALIZATION_TYPE=")).toList());
        verify(runtimeApiServer).expectExtensions(1);
        verify(runtimeApiServer, never()).awaitExtensionsReady(anyLong());
        verify(runtimeApiServer, never()).enqueue(any());
    }

    @Test
    void provisionedLaunchRefusesFailedExtensionDiscoveryAndCleansTheCreatedRuntime() {
        LambdaFunction fn = imageFunction();
        fn.setVersion("1");
        CopyArchiveFromContainerCmd archive = mock(CopyArchiveFromContainerCmd.class);
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions")).thenReturn(archive);
        when(archive.exec()).thenThrow(new IllegalStateException("controlled archive failure"));
        assertThrows(RuntimeException.class, () -> launcher.launchProvisioned(fn));
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(runtimeApiServer, never()).expectExtensions(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisionedLaunchCopiesTheStoredAccountsLayerWithoutAmbientLookup(boolean legacyAccount) throws Exception {
        LambdaFunction fn = imageFunction();
        fn.setAccountId(legacyAccount ? null : "123456789012");
        fn.setFunctionArn("arn:aws:lambda:eu-west-1:123456789012:function:layer-function");
        fn.setVersion("1");
        String arn = "arn:aws:lambda:eu-west-1:123456789012:layer:owned:1";
        fn.setLayers(List.of(arn));
        Path layerPath = Files.createDirectory(tempDir.resolve("owned-layer"));
        Files.writeString(layerPath.resolve("dependency.txt"), "owned");
        LambdaLayerVersion layer = new LambdaLayerVersion();
        layer.setCodeLocalPath(layerPath.toString());
        when(layerService.resolveLayerByArnForAccount(arn, "123456789012", "eu-west-1")).thenReturn(layer);
        stubExtensionDiscovery();

        launcher.launchProvisioned(fn);

        assertTrue(capturedRemotePaths.contains("/opt"));
        verify(layerService, never()).resolveLayerByArn(anyString());
        verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(runtimeApiServer).expectExtensions(0);
    }

    @ParameterizedTest
    @MethodSource("unavailableLayerPaths")
    void provisionedLaunchRefusesMissingLayerInputsAndCleansBeforeStart(String pathKind) throws Exception {
        LambdaFunction fn = imageFunction();
        fn.setAccountId("123456789012");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:123456789012:function:missing-layer");
        fn.setVersion("1");
        String arn = "arn:aws:lambda:us-east-1:123456789012:layer:missing:1";
        fn.setLayers(List.of(arn));
        if (!"unresolved".equals(pathKind)) {
            LambdaLayerVersion layer = new LambdaLayerVersion();
            if ("absent".equals(pathKind)) {
                layer.setCodeLocalPath(tempDir.resolve("absent").toString());
            } else if ("regular-file".equals(pathKind)) {
                layer.setCodeLocalPath(Files.writeString(tempDir.resolve("not-a-directory"), "data").toString());
            }
            when(layerService.resolveLayerByArnForAccount(eq(arn), eq("123456789012"), anyString()))
                    .thenReturn(layer);
        }
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> launcher.launchProvisioned(fn));
        assertTrue(error.getMessage().startsWith("Configured layer is unavailable for provisioned initialization:"));
        verify(lifecycleManager, never()).startCreated(anyString(), any());
        verify(lifecycleManager).stopAndRemoveStrict("container-123", null);
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(runtimeApiServer, never()).expectExtensions(anyInt());
        verify(runtimeApiServer, never()).enqueue(any());
    }

    /** A layer AWS publishes has no content in Floci: Lambda Insights needs none, and a relay serves the AppConfig agent. */
    @ParameterizedTest
    @CsvSource({"arn:aws:lambda:us-east-1:027255383542:layer:AWS-AppConfig-Extension:356, 1",
            "arn:aws:lambda:us-east-1:580247275435:layer:LambdaInsightsExtension:66, 0"})
    void provisionedLaunchTakesALayerThatAwsPublishes(String layer, int relaysStarted) throws Exception {
        LambdaFunction fn = imageFunction();
        fn.setAccountId("123456789012");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:123456789012:function:with-aws-layer");
        fn.setVersion("1");
        fn.setLayers(List.of(layer));
        AppConfigAgentRelay relays = mock(AppConfigAgentRelay.class);
        launcher.appConfigAgentRelay = relays;
        stubExtensionDiscovery();

        launcher.launchProvisioned(fn);

        verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(relays, times(relaysStarted)).start(eq("container-123"), any(), any(), any(), any(), any(), any(), any());
        verify(layerService, never()).resolveLayerByArnForAccount(anyString(), anyString(), anyString());
    }

    private static Stream<String> unavailableLayerPaths() {
        return Stream.of("unresolved", "null-path", "absent", "regular-file");
    }

    @Test
    void ordinaryLaunchRetainsItsUnresolvedLayerBehavior() {
        LambdaFunction fn = imageFunction();
        String arn = "arn:aws:lambda:us-east-1:123456789012:layer:missing:1";
        fn.setLayers(List.of(arn));
        launcher.launch(fn);
        verify(layerService).resolveLayerByArnForAccount(arn, "222233334444", "us-east-1");
        verify(layerService, never()).resolveLayerByArn(anyString());
        verify(lifecycleManager).startCreated(eq("container-123"), any());
    }

    @Test
    void launchFunction_injectsOwningAccountAsAccessKeyAndFallsBackForTheRest() throws Exception {
        // The access key identifies the container's owning account to AccountResolver, so it is
        // the function's resolved account (here the configured default, since this function has
        // no ARN to derive one from) rather than the literal "test" placeholder. The secret and
        // session token carry no account identity, so they still come from the host env or fall
        // back to "test"; System.getenv can't be controlled here, so both are accepted.
        Path codePath = Files.createDirectory(tempDir.resolve("creds-fallback"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("fallback-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        String accessKey = env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).findFirst().orElse("");
        String secretKey = env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).findFirst().orElse("");
        String sessionToken = env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).findFirst().orElse("");

        // The owning account wins outright — including over a host env var, which describes the
        // Floci server process and not the container it launched.
        String expectedSk = System.getenv("AWS_SECRET_ACCESS_KEY") != null ? System.getenv("AWS_SECRET_ACCESS_KEY") : "test";
        String expectedSt = System.getenv("AWS_SESSION_TOKEN") != null ? System.getenv("AWS_SESSION_TOKEN") : "test";

        assertEquals("AWS_ACCESS_KEY_ID=000000000000", accessKey);
        assertEquals("AWS_SECRET_ACCESS_KEY=" + expectedSk, secretKey);
        assertEquals("AWS_SESSION_TOKEN=" + expectedSt, sessionToken);
    }

    @Test
    void launchFunction_partialUserCredentialEnvironmentDoesNotSplitOwnerAccountTuple() throws Exception {
        // A Lambda with no execution role falls onto the owner-account placeholder tuple. If the
        // function's own Environment config defines only AWS_ACCESS_KEY_ID (no matching secret or
        // session token), that partial value must not leak in and override just the access key —
        // it would pair the user's key with the owner-account's "test" secret/token, a tuple
        // nothing can verify. The injection must be all-or-nothing: since the function does not
        // define the full triad, none of its credential vars should reach the container.
        Path codePath = Files.createDirectory(tempDir.resolve("creds-partial"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("partial-creds-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:us-east-1:111122223333:function:partial-creds-fn");
        fn.setEnvironment(Map.of("AWS_ACCESS_KEY_ID", "user-partial-key"));

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count(),
                "the owner-account access key must not be joined by a second, user-supplied one");
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=111122223333"),
                "the owner-account access key must win when the function's own triad is incomplete");
        assertTrue(env.stream().noneMatch("AWS_ACCESS_KEY_ID=user-partial-key"::equals),
                "a partial user-supplied access key must never override the owner-account baseline");
    }

    @Test
    void launchFunction_writesToTheLogGroupLoggingConfigNames() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("custom-log-group"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("custom-logs-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:custom-logs-fn");
        fn.setLogGroup("/shared/app-logs");

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_LAMBDA_LOG_GROUP_NAME=/shared/app-logs"));
        String stream = env.stream()
                .filter(e -> e.startsWith("AWS_LAMBDA_LOG_STREAM_NAME="))
                .findFirst().orElseThrow()
                .substring("AWS_LAMBDA_LOG_STREAM_NAME=".length());
        assertTrue(stream.matches("\\d{4}/\\d{2}/\\d{2}/custom-logs-fn\\[\\$LATEST][0-9a-f]{8}"), stream);
        verify(logStreamer).ensureLogGroupAndStreamForAccount(
                eq("000000000000"), eq("/shared/app-logs"), eq(stream), eq("us-east-1"));
        verify(logStreamer).attachBeforeStartForAccount(
                eq("000000000000"), eq("container-123"), eq("/shared/app-logs"), eq(stream),
                eq("us-east-1"), eq("lambda:custom-logs-fn"), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void launchFunction_endpointUsesConfiguredTransportAndContainerPort(boolean tlsEnabled) throws Exception {
        // docker run -p 4811:4566 -e FLOCI_BASE_URL=http://localhost:4811: 4811 exists only on the
        // host. The function container reaches Floci over the Docker network, where it listens on
        // quarkus.http.port (4566, set in setUp), so that is the port AWS_ENDPOINT_URL must carry.
        Path codePath = Files.createDirectory(tempDir.resolve("endpoint-port"));
        // lenient: the fixed code never reads base-url here; the stub sets up the mismatch.
        lenient().when(config.baseUrl()).thenReturn("http://localhost:4811");
        if (tlsEnabled) {
            TlsCertificateManager certificates = enableTlsServing();
            launcher = newLauncher(imageResolver, null, new ContainerReachableEndpoint(config, dockerHostResolver,
                    embeddedDnsServer, certificates, 4566));
        } else {
            when(config.tls().enabled()).thenReturn(false);
        }

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("endpoint-port-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        String scheme = tlsEnabled ? "https" : "http";
        assertTrue(env.contains("AWS_ENDPOINT_URL=" + scheme + "://127.0.0.1:4566"), env.toString());
    }

    @Test
    void launchFunction_injectsConfiguredDefaultRegionWhenArnMissing() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("region-default"));
        regionResolver = new RegionResolver("eu-central-1", "000000000000");
        launcher = newLauncher(imageResolver);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("region-default-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-central-1"));
        assertTrue(env.contains("AWS_REGION=eu-central-1"));
    }

    @Test
    void launchFunction_injectsFunctionArnRegionForAwsSdkSigning() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("region-arn"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("region-arn-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setFunctionArn("arn:aws:lambda:eu-west-2:000000000000:function:region-arn-fn");

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-west-2"));
        assertTrue(env.contains("AWS_REGION=eu-west-2"));
        verify(logStreamer).attachBeforeStartForAccount(
                eq("000000000000"), eq("container-123"), any(), any(),
                eq("eu-west-2"), eq("lambda:region-arn-fn"), any());
    }

    /**
     * An execution role Lambda cannot assume, as under IAM enforcement for a role deleted after the function was
     * created, fails the launch with the refusal before any container is created, so no fallback credentials reach one.
     */
    @Test
    void launchFunction_anExecutionRoleLambdaCannotAssumeStartsNoContainer() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("refused-role"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("refused-role-fn");
        fn.setAccountId("000000000000");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenThrow(new AwsException("InvalidParameterValueException",
                "The role defined for the function cannot be assumed by Lambda.", 400));

        AwsException refused = assertThrows(AwsException.class, () -> launcher.launch(fn));

        assertEquals("InvalidParameterValueException", refused.getErrorCode());
        verify(lifecycleManager, never()).create(any());
    }

    @Test
    void launchFunction_executionRoleCredentialsOverrideUserCredentialEnvironment() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("creds-override"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("override-fn");
        fn.setAccountId("000000000000");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setEnvironment(Map.of(
                "AWS_ACCESS_KEY_ID", "user-key",
                "AWS_SECRET_ACCESS_KEY", "user-secret",
                "AWS_SESSION_TOKEN", "user-token"));
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAROLEKEY", "role-secret", "role-token")));

        launcher.launch(fn);

        List<String> env = captureRealContainerSpec().env();
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAROLEKEY"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=role-secret"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=role-token"));
        assertTrue(env.stream().noneMatch("AWS_ACCESS_KEY_ID=user-key"::equals));
        assertTrue(env.stream().noneMatch("AWS_SECRET_ACCESS_KEY=user-secret"::equals));
        assertTrue(env.stream().noneMatch("AWS_SESSION_TOKEN=user-token"::equals));
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).count(),
                "execution-role session token should appear exactly once");
    }

    @Test
    void launchImageFunction_rewritesAwsEcrUriUsingRegistryManagerHostnameStyle() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        when(ecrRegistryManager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1"))
                .thenReturn("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        verify(ecrRegistryManager).rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");
        assertEquals("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1",
                spec.image());
    }

    @Test
    void launchImageFunction_rewritesAwsEcrUriUsingRegistryManagerPathStyle() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("image-path-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        when(ecrRegistryManager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1"))
                .thenReturn("localhost:4566/123456789012/us-east-1/backend-user:1");

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();
        verify(ecrRegistryManager).rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");
        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1",
                spec.image());
    }

    @Test
    void enforcedEcrImagePassesItsCredentialToContainerCreation() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        LambdaImagePullService pulls = mock(LambdaImagePullService.class);
        AuthConfig credentials = new AuthConfig().withRegistryAddress("localhost:4566")
                .withUsername("AWS").withPassword("per-pull");
        Supplier<AuthConfig> credentialSource = () -> credentials;
        doAnswer(invocation -> {
            Function<Supplier<AuthConfig>, String> create = invocation.getArgument(2);
            return create.apply(credentialSource);
        }).when(pulls).pull(any(), anyString(), any());
        when(lifecycleManager.createWithCredentials(any(), any(), eq(credentialSource))).thenReturn("container-123");
        ContainerReachableEndpoint endpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher authorized = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager,
                logStreamer, imageResolver, runtimeApiServerFactory, dockerHostResolver,
                config, ecrRegistryManager, layerService, new LaunchedContainerAwsEnv(endpoint),
                executionRoleCredentials, codeVolumeFunctionStore(), null, pulls);
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("image");
        function.setPackageType("Image");
        function.setImageUri("localhost:4566/111111111111/us-east-1/image:latest");
        try {
            authorized.launch(function);
            verify(pulls).pull(eq(function), eq(function.getImageUri()), any());
            verify(lifecycleManager).createWithCredentials(any(), any(), eq(credentialSource));
            verify(lifecycleManager, never()).create(any());
            verify(lifecycleManager, never()).create(any(), anyString());
        } finally {
            authorized.shutdown();
        }
    }

    @Test
    void enforcedEcrDenialReleasesRuntimeApiAndCreatesNoUncredentialedContainer() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        LambdaImagePullService pulls = mock(LambdaImagePullService.class);
        doThrow(new AwsException("DENIED", "Image pull denied", 403))
                .when(pulls).pull(any(), anyString(), any());
        ContainerReachableEndpoint endpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher authorized = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer), lifecycleManager,
                logStreamer, imageResolver, runtimeApiServerFactory, dockerHostResolver,
                config, ecrRegistryManager, layerService, new LaunchedContainerAwsEnv(endpoint),
                executionRoleCredentials, codeVolumeFunctionStore(), null, pulls);
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName("image");
        function.setPackageType("Image");
        function.setImageUri("localhost:4566/111111111111/us-east-1/image:latest");
        try {
            assertThrows(RuntimeException.class, () -> authorized.launch(function));
            verify(runtimeApiServer).stop();
            verify(lifecycleManager, never()).create(any());
            verify(lifecycleManager, never()).create(any(), anyString());
            verify(lifecycleManager, never()).create(any(), any(), any());
        } finally {
            authorized.shutdown();
        }
    }

    @Test
    void launchProvidedRuntime_delegatesToOriginalBootstrapBeforeStart() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("provided-code"));
        Files.writeString(codePath.resolve("bootstrap"), "#!/bin/sh\necho hello");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("provided-fn");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        // The critical invariant preserved from #466: the REAL container must be created before its
        // code and bootstrap are copied, and started only after. Small code takes the direct-copy
        // path, so everything happens on the one real container (no populate helper).
        //
        // Ordering:
        //   real: create -> copy /var/task + install runtime delegate -> start
        // (two copyArchiveToContainerCmd calls on the real container: code, then bootstrap).
        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).create(any());
        inOrder.verify(dockerClient, atLeastOnce()).copyArchiveToContainerCmd("container-123");
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());

        // Small code is copied directly to /var/task; bootstrap is copied to /var/runtime — both on
        // the one real container.
        assertTrue(capturedRemotePaths.contains("/var/task"),
                "small code should be tar-copied directly to /var/task");
        assertTrue(capturedRemotePaths.contains("/var/runtime"),
                "runtime delegate should be copied to /var/runtime on the real container");
        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertEquals("#!/bin/sh\necho hello", Files.readString(codePath.resolve("bootstrap")));

        // No populate helper for small code.
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        verify(lifecycleManager, never()).createAndStart(any());
    }

    @Test
    void launchProvidedRuntimeWithoutPackageBootstrapStillInstallsLayerFallback() throws Exception {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("layer-runtime");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve("without-bootstrap")).toString());

        launcher.launch(fn);

        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertTrue(capturedRemotePaths.contains("/var/task"));
    }

    @Test
    void launchHotReloadProvidedRuntimeInstallsDelegateWithoutCopyingPackage() throws Exception {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("hot-runtime");
        fn.setRuntime("provided.al2023");
        fn.setHandler("bootstrap");
        fn.setHotReloadHostPath(Files.createDirectory(tempDir.resolve("hot-runtime")).toString());

        launcher.launch(fn);

        assertEquals(ProvidedRuntimeBootstrap.SCRIPT, capturedRuntimeBootstrap);
        assertFalse(capturedRemotePaths.contains("/var/task"));
    }

    @Test
    void launchFunction_awsConfigPath_bindsAndSkipsCredentials() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.awsConfigPath()).thenReturn(Optional.of("/home/user/.aws"));

        Path codePath = Files.createDirectory(tempDir.resolve("creds-mount"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("mount-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        ContainerSpec spec = captureRealContainerSpec();

        // Should bind-mount to /opt/aws-config (read-only)
        assertTrue(spec.binds().stream()
                        .anyMatch(b -> b.getPath().equals("/home/user/.aws")
                                && b.getVolume().getPath().equals("/opt/aws-config")
                                && b.getAccessMode() == AccessMode.ro),
                "awsConfigPath should be bind-mounted read-only to /opt/aws-config");

        // Should set explicit file paths for SDK discovery
        List<String> env = spec.env();
        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"),
                "AWS_SHARED_CREDENTIALS_FILE should point to mounted path");
        assertTrue(env.contains("AWS_CONFIG_FILE=/opt/aws-config/config"),
                "AWS_CONFIG_FILE should point to mounted path");

        // Should NOT inject credential env vars
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")),
                "AWS_ACCESS_KEY_ID should not be injected when awsConfigPath is set");
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")),
                "AWS_SECRET_ACCESS_KEY should not be injected when awsConfigPath is set");
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")),
                "AWS_SESSION_TOKEN should not be injected when awsConfigPath is set");
        verify(executionRoleCredentials, never()).forFunction(any());
    }

    @Test
    void resolverRemovalFailureDoesNotLeakRuntimeApiPort() {
        ContainerHandle handle = launcher.launch(imageFunction());
        handle.setDnsResolverVolume("owned-resolver");
        doThrow(new IllegalStateException("volume removal failed"))
                .when(lifecycleManager).removeVolumeStrict("owned-resolver");

        assertThrows(IllegalStateException.class, () -> launcher.stop(handle));

        InOrder order = inOrder(lifecycleManager, runtimeApiServer, runtimeApiServerFactory);
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(), eq(1));
        order.verify(runtimeApiServer).close();
        order.verify(runtimeApiServerFactory).release(runtimeApiServer);
        order.verify(lifecycleManager).removeVolumeStrict("owned-resolver");
        doNothing().when(lifecycleManager).removeVolumeStrict("owned-resolver");
        launcher.stop(handle);
        launcher.stop(handle);
        verify(runtimeApiServerFactory, times(1)).release(runtimeApiServer);
        verify(runtimeApiServer, times(1)).close();
        verify(lifecycleManager, times(2)).removeVolumeStrict("owned-resolver");
        assertNull(handle.getDnsResolverVolume());
    }

    @Test
    void stopUnregistersExecutionRoleSession() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-stop"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-stop-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIASTOPSESSION", "role-secret", "role-token")));

        ContainerHandle handle = launcher.launch(fn);
        launcher.stop(handle);

        verify(executionRoleCredentials).unregister("222233334444", "ASIASTOPSESSION");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopUnregistersExecutionRoleSessionWhenDaemonRemovesTheRuntime(boolean removalInProgress) throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-daemon-removal"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-daemon-removal-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIADAEMONREMOVAL", "role-secret", "role-token")));
        ContainerHandle handle = launcher.launch(fn);
        ContainerLifecycleManager actualLifecycle = new ContainerLifecycleManager(
                dockerClient, mock(ImageCacheService.class), mock(ContainerDetector.class), config);
        StopContainerCmd stop = mock(StopContainerCmd.class, RETURNS_SELF);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class, RETURNS_SELF);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(dockerClient.stopContainerCmd(handle.getContainerId())).thenReturn(stop);
        when(dockerClient.removeContainerCmd(handle.getContainerId())).thenReturn(remove);
        doThrow(new ConflictException("removal already in progress")).when(remove).exec();
        lenient().when(dockerClient.inspectContainerCmd(handle.getContainerId())).thenReturn(inspect);
        if (removalInProgress) {
            InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
            when(response.getState().getRunning()).thenReturn(false);
            when(inspect.exec()).thenReturn(response).thenThrow(new NotFoundException("daemon removed runtime"));
            WaitContainerCmd wait = mock(WaitContainerCmd.class, RETURNS_SELF);
            when(dockerClient.waitContainerCmd(handle.getContainerId())).thenReturn(wait);
            when(wait.exec(any(WaitContainerResultCallback.class))).thenAnswer(call -> {
                WaitContainerResultCallback callback = call.getArgument(0);
                callback.onComplete();
                return callback;
            });
        } else {
            when(inspect.exec()).thenThrow(new NotFoundException("daemon removed runtime"));
        }
        doAnswer(call -> {
            actualLifecycle.stopAndRemoveStrict(call.getArgument(0), call.getArgument(1), call.getArgument(2));
            return null;
        }).when(lifecycleManager).stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(), 1);

        assertDoesNotThrow(() -> launcher.stop(handle));

        verify(runtimeApiServer).close();
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        verify(executionRoleCredentials).unregister("222233334444", "ASIADAEMONREMOVAL");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopRevokesCredentialsOnFailureAndRetainsRuntimeUntilRemovalSucceeds(boolean extensions) throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-stop-retry"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-stop-retry-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIARETRYSESSION", "role-secret", "role-token")));
        if (extensions) {
            // A running extension subscribed to SHUTDOWN: it ends once the quiesce notifies it, and
            // the stop then goes on to remove the container. The retry must not wait for it again.
            List<ResultCallback<Frame>> extensionOutputs = new ArrayList<>();
            stubExtensionDiscovery("shutdown");
            when(logStreamer.execLogCallbackForAccount(anyString(), anyString(), anyString(), anyString(),
                    anyString())).thenAnswer(invocation -> new ResultCallback.Adapter<Frame>() { });
            when(streamingDockerClient.execStartCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                    .thenAnswer(invocation -> {
                        ExecStartCmd start = mock(ExecStartCmd.class);
                        when(start.exec(any())).thenAnswer(startInvocation -> {
                            ResultCallback<Frame> callback = startInvocation.getArgument(0);
                            extensionOutputs.add(callback);
                            return callback;
                        });
                        return start;
                    });
            when(runtimeApiServer.extensionShutdownSubscriptions()).thenReturn(Map.of("shutdown", true));
            doAnswer(invocation -> {
                extensionOutputs.forEach(ResultCallback::onComplete);
                return null;
            }).when(runtimeApiServer).quiesce();
        }
        ContainerHandle handle = launcher.launch(fn);
        int timeout = 1;
        IllegalStateException failure = new IllegalStateException("Docker removal failed");
        doThrow(failure).doNothing().when(lifecycleManager)
                .stopAndRemoveStrict("container-123", handle.getLogStream(), timeout);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> launcher.stop(handle)));

        verify(runtimeApiServer).quiesce();
        verify(runtimeApiServer, never()).close();
        verify(runtimeApiServerFactory, never()).release(runtimeApiServer);
        verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");

        launcher.stop(handle);

        InOrder order = inOrder(lifecycleManager, runtimeApiServer, runtimeApiServerFactory,
                executionRoleCredentials);
        order.verify(runtimeApiServer).quiesce();
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), timeout);
        order.verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");
        order.verify(runtimeApiServer).quiesce();
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), timeout);
        order.verify(executionRoleCredentials).unregister("222233334444", "ASIARETRYSESSION");

        order.verify(runtimeApiServer).close();
        order.verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void failedSessionRetirementPreservesTheOriginalRemovalFailureAndRuntimeOwnership() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-retirement-failure"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-retirement-failure-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIARETIREMENTFAIL", "role-secret", "role-token")));
        ContainerHandle handle = launcher.launch(fn);
        IllegalStateException removalFailure = new IllegalStateException("Docker removal failed");
        IllegalStateException retirementFailure = new IllegalStateException("Session storage unavailable");
        doThrow(removalFailure).when(lifecycleManager)
                .stopAndRemoveStrict(handle.getContainerId(), handle.getLogStream(), 1);
        doThrow(retirementFailure).when(executionRoleCredentials)
                .unregister("222233334444", "ASIARETIREMENTFAIL");

        assertSame(removalFailure, assertThrows(IllegalStateException.class, () -> launcher.stop(handle)));
        assertEquals(List.of(retirementFailure), Arrays.asList(removalFailure.getSuppressed()));
        verify(runtimeApiServer, never()).close();
        verify(runtimeApiServerFactory, never()).release(runtimeApiServer);
    }

    @Test
    void launchFailureUnregistersExecutionRoleSession() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-failure"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-failure-fn");
        fn.setAccountId("222233334444");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAFAILEDSESSION", "role-secret", "role-token")));
        doThrow(new RuntimeException("create failed")).when(lifecycleManager).create(any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(executionRoleCredentials).unregister("222233334444", "ASIAFAILEDSESSION");
    }

    @Test
    void vpcFunctionJoinsItsVpcNetworkBeforeStartAndReturnsTheAddressAfterRemoval() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-join-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.20"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.20"))
                .thenReturn(Optional.of("floci-vpc-1"));

        ContainerHandle handle = launcher.launch(fn);
        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
        launcher.stop(handle);

        InOrder order = inOrder(ec2Service, lifecycleManager);
        order.verify(ec2Service).allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a");
        order.verify(ec2Service).attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.20");
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(Closeable.class), eq(1));
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.20");
    }

    @Test
    void vpcFunctionKeepsItsAddressUntilARetriedRemovalSucceeds() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-retry-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.23"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.23"))
                .thenReturn(Optional.of("floci-vpc-1"));
        ContainerHandle handle = launcher.launch(fn);
        doThrow(new RuntimeException("removal failed")).doNothing()
                .when(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(Closeable.class), eq(1));

        assertThrows(RuntimeException.class, () -> launcher.stop(handle));
        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());

        launcher.stop(handle);
        verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.23");
    }

    @Test
    void vpcFunctionReturnsTheAddressOnceAFailedLaunchRemovesItsContainer() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-launch-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.21"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.21"))
                .thenReturn(Optional.of("floci-vpc-1"));
        doThrow(new RuntimeException("start failed")).when(lifecycleManager).startCreated(eq("container-123"), any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        InOrder order = inOrder(lifecycleManager, ec2Service);
        order.verify(lifecycleManager).stopAndRemoveStrict(eq("container-123"), any(Closeable.class));
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.21");
    }

    @Test
    void vpcFunctionKeepsTheAddressWhenAFailedLaunchCannotRemoveItsContainer() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-launch-removal-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.24"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.24"))
                .thenReturn(Optional.of("floci-vpc-1"));
        doThrow(new RuntimeException("start failed")).when(lifecycleManager).startCreated(eq("container-123"), any());
        doThrow(new IllegalStateException("removal failed"))
                .when(lifecycleManager).stopAndRemoveStrict("container-123", null);

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(ec2Service, never()).releaseVpcPrivateIp(any(), any(), any(), any());
    }

    @Test
    void vpcFunctionReturnsTheAddressAtOnceWhenItCannotJoinTheNetwork() throws Exception {
        LambdaFunction fn = vpcFunction("vpc-attach-failure-fn");
        when(ec2Service.allocateVpcPrivateIp("000000000000", "us-east-1", "subnet-a")).thenReturn(Optional.of("172.31.0.22"));
        when(ec2Service.attachContainerToVpc("000000000000", "us-east-1", "vpc-1", "subnet-a", "container-123", "172.31.0.22"))
                .thenReturn(Optional.empty());

        ContainerHandle handle = launcher.launch(fn);
        launcher.stop(handle);

        InOrder order = inOrder(ec2Service, lifecycleManager);
        order.verify(ec2Service).releaseVpcPrivateIp("000000000000", "us-east-1", "subnet-a", "172.31.0.22");
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        verify(ec2Service, times(1)).releaseVpcPrivateIp(any(), any(), any(), any());
    }

    @Test
    void vpcFunctionLeasesItsAddressInTheFunctionsAccountOutsideARequest() throws Exception {
        // A provisioned or cross-account launch has no caller scope of the function's owner, so the
        // owner's account is named on every call: its VPC network is the account's own.
        LambdaFunction fn = vpcFunction("vpc-account-fn");
        fn.setFunctionArn("arn:aws:lambda:eu-west-1:222233334444:function:vpc-account-fn");
        when(ec2Service.allocateVpcPrivateIp("222233334444", "eu-west-1", "subnet-a"))
                .thenReturn(Optional.of("172.31.0.25"));
        when(ec2Service.attachContainerToVpc("222233334444", "eu-west-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.25")).thenReturn(Optional.of("floci-vpc-1"));

        launcher.stop(launcher.launch(fn));

        verify(ec2Service).attachContainerToVpc("222233334444", "eu-west-1", "vpc-1", "subnet-a", "container-123",
                "172.31.0.25");
        verify(ec2Service).releaseVpcPrivateIp("222233334444", "eu-west-1", "subnet-a", "172.31.0.25");
    }

    @Test
    void functionWithoutVpcConfigNeverCallsEc2() throws Exception {
        LambdaFunction fn = vpcFunction("no-vpc-fn");
        fn.setVpcId(null);
        fn.setVpcConfig(null);

        launcher.stop(launcher.launch(fn));

        verifyNoInteractions(ec2Service);
    }

    private LambdaFunction vpcFunction(String name) throws IOException {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(Files.createDirectory(tempDir.resolve(name)).toString());
        fn.setVpcId("vpc-1");
        fn.setVpcConfig(Map.of("SubnetIds", List.of("subnet-a", "subnet-b"), "SecurityGroupIds", List.of("sg-1")));
        return fn;
    }

    @Test
    void publishedVersionUnregistersUnderTheAccountItRegisteredWith() throws Exception {
        // A published version has no accountId, so both the handle stamp and the revoke must take
        // the account from the function ARN. Reading the field directly revokes under null and
        // leaks a live, non-expiring session for the life of the process.
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-version"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-version-fn");
        fn.setVersion("1");
        fn.setFunctionArn(
                "arn:aws:lambda:us-east-1:222233334444:function:role-session-version-fn:1");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAVERSIONSESSION", "role-secret", "role-token")));

        ContainerHandle handle = launcher.launch(fn);
        assertEquals("222233334444", handle.getExecutionRoleSessionAccountId());

        launcher.stop(handle);

        verify(executionRoleCredentials).unregister("222233334444", "ASIAVERSIONSESSION");
    }

    @Test
    void publishedVersionLaunchFailureUnregistersUnderTheArnAccount() throws Exception {
        // The launch-failure path recomputes the account rather than reading it back off a handle
        // (there is no handle yet), so it needs the same ARN fallback. Reading the field here
        // revokes under null and leaks the session that forFunction just registered.
        Path codePath = Files.createDirectory(tempDir.resolve("role-session-version-failure"));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("role-session-version-failure-fn");
        fn.setVersion("2");
        fn.setFunctionArn(
                "arn:aws:lambda:us-east-1:222233334444:function:role-session-version-failure-fn:2");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        when(executionRoleCredentials.forFunction(fn)).thenReturn(Optional.of(
                new SessionCreds("ASIAVERSIONFAILURE", "role-secret", "role-token")));
        doThrow(new RuntimeException("create failed")).when(lifecycleManager).create(any());

        assertThrows(RuntimeException.class, () -> launcher.launch(fn));

        verify(executionRoleCredentials).unregister("222233334444", "ASIAVERSIONFAILURE");
    }

    @Test
    void launchFunction_appliesConfiguredExtraHosts_skippingMalformedEntries() throws Exception {
        EmulatorConfig.LambdaServiceConfig lambda = config.services().lambda();
        when(lambda.extraHosts()).thenReturn(Optional.of(List.of(
                "localhost:host-gateway", "db.internal:10.0.0.5",
                "v6.internal:2001:db8::1", "v6end.internal:fd00::",
                "malformed", ":9.9.9.9", "trailing:")));

        Path codePath = Files.createDirectory(tempDir.resolve("extra-hosts"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("extra-hosts-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        List<String> extraHosts = captureRealContainerSpec().extraHosts();
        assertTrue(extraHosts.contains("localhost:host-gateway"),
                "configured hostname:host-gateway entry should be applied");
        assertTrue(extraHosts.contains("db.internal:10.0.0.5"),
                "configured hostname:ip entry should be applied");
        assertTrue(extraHosts.contains("v6.internal:2001:db8::1"),
                "IPv6 addresses (containing colons) must survive the hostname/ip split");
        assertTrue(extraHosts.contains("v6end.internal:fd00::"),
                "IPv6 addresses ending in :: must not be classified as missing an ip");
        assertEquals(4, extraHosts.size(),
                "entries without a hostname and an ip must be skipped, not passed to Docker");
    }

    @Test
    void launchFunction_noExtraHostsByDefault() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("no-extra-hosts"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extra-hosts-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertTrue(captureRealContainerSpec().extraHosts().isEmpty(),
                "no extra hosts when the config is unset (non-Linux host in this test)");
    }

    @Test
    void launchFunction_noAwsConfigPath_noBindMount() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("no-aws-config"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-mount-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());

        launcher.launch(fn);

        assertTrue(captureRealContainerSpec().binds().stream()
                        .noneMatch(b -> b.getVolume().getPath().equals("/opt/aws-config")),
                "no .aws bind mount when awsConfigPath is absent");
    }

    @Test
    void launchFunction_copiesLargeCodeIntoTheContainer_whenItsVolumeNameIsHeldByAForeignVolume() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("foreign-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("foreign-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("foreign-fn-sha-v1");
        when(lifecycleManager.create(any())).thenReturn("container-123");
        doThrow(new IllegalStateException("held by a volume Floci did not create"))
                .when(lifecycleManager).ensureOwnedVolume(any(), any());

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
        });

        ContainerSpec spec = captureRealContainerSpec();
        // Nothing is mounted from the foreign volume and no helper ever mounts it read-write: the one container
        // is created, and the code is copied into it as small code is.
        assertNull(varTaskVolumeMount(spec), "the foreign volume must not be mounted at /var/task");
        verify(lifecycleManager, times(1)).create(any());
        assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "/var/task is copied once, into the function's own container");
        verify(lifecycleManager, never()).stopAndRemove(any(), any(), anyInt());
    }

    @Test
    void launchFunction_usesReadOnlyVolume_forLargeCode() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("large-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("large-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("large-fn-sha-v1");
        when(lifecycleManager.create(any())).thenReturn("helper-123", "container-123");

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
        });

        ContainerSpec spec = captureRealContainerSpec();
        // The real container mounts /var/task read-only from the code volume...
        Mount codeMount = varTaskVolumeMount(spec);
        assertNotNull(codeMount, "large code: /var/task should be a named-volume mount");
        assertEquals(MountType.VOLUME, codeMount.getType(), "/var/task should be a volume mount");
        assertTrue(Boolean.TRUE.equals(codeMount.getReadOnly()), "/var/task volume should be read-only");
        assertTrue(spec.binds().isEmpty(), "large code: real container should have NO bind mounts");

        // ...and /var/task is populated ONCE via a helper container (create -> start -> copy ->
        // stopAndRemove), not copied onto the real container. The volume is populated exactly once.
        assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "/var/task should be copied exactly once (into the populate helper)");
        // Two creates: the helper + the real container. The helper is discarded.
        verify(lifecycleManager, times(2)).create(any());
        verify(lifecycleManager, atLeastOnce()).ensureOwnedVolume(any(), any());
        verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        InOrder order = inOrder(lifecycleManager);
        order.verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        order.verify(lifecycleManager).create(any());
        order.verify(lifecycleManager).startCreated(eq("container-123"), any());
        // A superseded code-version volume is never deleted synchronously within a single launch
        // (see the cleanupSupersededVolumes tests below for the deferred sweep; this fn has no
        // prior volume to supersede, since it's the fn's first deploy here).
        verify(lifecycleManager, never()).removeOwnedVolumeOutcome(any());
    }

    @Test
    void launchFunction_failedCodeCopyImmediatelyRemovesOnlyItsHelper() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("failed-code-copy"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("copy-failure");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("copy-failure-sha");
        when(lifecycleManager.create(any())).thenReturn("helper-123");
        doThrow(new IllegalStateException("fixture copy failed"))
                .when(dockerClient).copyArchiveToContainerCmd("helper-123");

        withLoweredCodeVolumeThreshold(() -> {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> launcher.launch(fn));
            assertTrue(failure.getMessage().contains("fixture copy failed"));
        });

        InOrder order = inOrder(lifecycleManager, dockerClient);
        order.verify(lifecycleManager).startCreated(eq("helper-123"), any());
        order.verify(dockerClient).copyArchiveToContainerCmd("helper-123");
        order.verify(lifecycleManager).stopAndRemove("helper-123", null, 0);
        verify(lifecycleManager, times(1)).create(any());
        verify(lifecycleManager, never()).stopAndRemoveStrict(any(), any());
        verify(lifecycleManager, never()).removeOwnedVolumeOutcome(any());
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        assertFalse(Files.exists(tempDir.resolve("lambda-codevol-markers")
                .resolve(ContainerLauncher.codeVolumeName(fn))));
    }

    /**
     * Under a daemon stall the helper's create can be accepted while its response is lost, so
     * create() throws while the helper exists. populateCodeVolume removed a helper only
     * when create() returned an id, so the helper stayed in Created state, and every later shutdown
     * then kept the Floci parent for cleanup. The helper's name is unique to this populate, so a
     * create that throws must still remove that name.
     */
    @Test
    void launchFunction_helperCreateThatThrowsStillRemovesTheHelperByName() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("helper-create-failure"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("helper-create-failure");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("helper-create-failure-sha");
        when(lifecycleManager.create(any())).thenThrow(new ConflictException(
                "The container name is already in use by its own lost-response create"));

        withLoweredCodeVolumeThreshold(() -> assertThrows(RuntimeException.class, () -> launcher.launch(fn)));

        ArgumentCaptor<ContainerSpec> helper = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(helper.capture());
        assertTrue(helper.getValue().name().contains("codevol-helper-create-failure-"), helper.getValue().name());
        verify(lifecycleManager).removeIfExistsStrict(helper.getValue().name());
        verify(lifecycleManager, never()).startCreated(any(), any());
        verify(runtimeApiServerFactory).release(runtimeApiServer);
    }

    @Test
    void launchFunction_releasesRuntimeApiServer_whenCodeVolumePopulateFails() throws Exception {
        // Regression for the runtime-api port leak: the volume path allocates a runtime-api server
        // up front (before the code-volume populate). If the populate then fails — the exact
        // cold-start-burst scenario this PR targets, where the Docker daemon rejects the helper work
        // under load — the launch must STILL release that port. Otherwise every failed attempt leaks
        // one port and the pool eventually exhausts, so launches keep failing after the daemon recovers.
        Path codePath = Files.createDirectory(tempDir.resolve("leak-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("leak-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("leak-fn-sha-v1");

        // The code-volume populate fails (daemon under load), before any container is created.
        doThrow(new RuntimeException("docker daemon busy")).when(lifecycleManager).ensureOwnedVolume(any(), any());

        withLoweredCodeVolumeThreshold(() -> {
            assertThrows(RuntimeException.class, () -> launcher.launch(fn));
        });

        // The runtime-api port allocated before the populate is released on this failure path...
        verify(runtimeApiServerFactory).release(runtimeApiServer);
        // ...and we bailed before creating or starting any container (nothing to reap).
        verify(lifecycleManager, never()).create(any());
        verify(lifecycleManager, never()).startCreated(any(), any());
    }

    @Test
    void launchFunction_reprovisionsCodeVolume_whenDockerHasNoRecordOfIt() throws Exception {
        // Regression for #2164: the "populated" bookkeeping is only ever an in-memory cache of
        // Docker's state, so a volume removed out of band (manual `docker volume rm`, or a stale
        // in-memory flag left over from a process restart racing a prune) must not be trusted.
        Path codePath = Files.createDirectory(tempDir.resolve("revalidate-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("revalidate-fn");
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(codePath.toString());
        fn.setCodeSha256("revalidate-fn-sha-v1");

        // Docker never reports this volume as existing, simulating it being gone every time
        // ensureCodeVolume checks, regardless of what the in-memory flag says.
        when(lifecycleManager.volumeExists(anyString())).thenReturn(false);

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            launcher.launch(fn);
        });

        // Populated twice, once per launch, because the bookkeeping alone is never trusted.
        assertEquals(2, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                "each launch should repopulate since Docker never confirms the volume exists");
    }

    @Test
    void ordinaryFunctionDeletionRetiresItsUnusedCurrentCodeVolume() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("deleted-code-cache", "$LATEST", "deleted-cache-sha");
        store.save("us-east-1", fn);
        lenient().when(lifecycleManager.tryVolumeLabels(anyString())).thenReturn(Optional.of(Map.of()));
        lenient().when(lifecycleManager.removeOwnedVolumeOutcome(anyString())).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(ContainerLauncher.codeVolumeName(config, fn));
            assertTrue(store.get("us-east-1", fn.getFunctionName()).isEmpty());
        });
    }

    @Test
    void ordinaryVersionDeletionRetiresOnlyItsUnusedCodeVolume() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction latest = codeVolumeFunction("deleted-version-cache", "$LATEST", "latest-cache-sha");
        LambdaFunction version = codeVolumeFunction("deleted-version-cache", "1", "version-cache-sha");
        store.save("us-east-1", latest);
        store.save("us-east-1", version);
        lenient().when(lifecycleManager.tryVolumeLabels(anyString())).thenReturn(Optional.of(Map.of()));
        lenient().when(lifecycleManager.removeOwnedVolumeOutcome(anyString())).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(version);
            normalDeleteService(store).deleteFunction("us-east-1", version.getFunctionName(), "1");
            verify(lifecycleManager).removeOwnedVolumeOutcome(ContainerLauncher.codeVolumeName(config, version));
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(ContainerLauncher.codeVolumeName(config, latest));
            assertTrue(store.get("us-east-1", latest.getFunctionName()).isPresent());
        });
    }

    @ParameterizedTest
    @CsvSource({"111111111111,us-east-1", "000000000000,eu-west-1"})
    void deletionPreservesUninvokedSharedCodeInAnotherAccountOrRegion(String account, String region) throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction deleted = codeVolumeFunction("shared-code-cache", "$LATEST", "shared-cache-sha");
        LambdaFunction remaining = codeVolumeFunction("shared-code-cache", "$LATEST", "shared-cache-sha");
        remaining.setAccountId(account);
        remaining.setFunctionArn("arn:aws:lambda:" + region + ":" + account + ":function:shared-code-cache");
        store.save("us-east-1", deleted);
        store.saveForAccount(account, region, remaining);
        String volume = ContainerLauncher.codeVolumeName(config, deleted);
        assertEquals(volume, ContainerLauncher.codeVolumeName(config, remaining));
        when(lifecycleManager.volumeExists(volume)).thenReturn(true);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(deleted);
            normalDeleteService(store).deleteFunction("us-east-1", deleted.getFunctionName());
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            assertTrue(store.getForAccount(account, region, remaining.getFunctionName()).isPresent());

            codeVolumeCaller.setAccountId(account);
            launcher.launch(remaining);
            assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                    "the uninvoked function's shared code remains populated");
            normalDeleteService(store).deleteFunction(region, remaining.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @Test
    void versionDeletionPreservesSharedCodeUntilTheRemainingLatestFunctionIsDeleted() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction latest = codeVolumeFunction("shared-version-cache", "$LATEST", "shared-version-sha");
        LambdaFunction version = codeVolumeFunction("shared-version-cache", "1", "shared-version-sha");
        store.save("us-east-1", latest);
        store.save("us-east-1", version);
        String volume = ContainerLauncher.codeVolumeName(config, version);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(version);
            normalDeleteService(store).deleteFunction("us-east-1", version.getFunctionName(), "1");
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            assertTrue(store.get("us-east-1", latest.getFunctionName()).isPresent());
            normalDeleteService(store).deleteFunction("us-east-1", latest.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedVolumeRetirementKeepsPopulatedCodeForARecreatedFunctionAndRetriesDeletion(
            boolean transportFailure) throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("retry-deleted-cache", "$LATEST", "retry-deleted-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.volumeExists(volume)).thenReturn(true);
        if (transportFailure) {
            when(lifecycleManager.removeOwnedVolumeOutcome(volume))
                    .thenThrow(new RuntimeException(new IOException("volume transport unavailable")))
                    .thenReturn(REMOVED);
        } else {
            when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(FAILED, REMOVED);
        }
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            assertDoesNotThrow(() -> normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName()));
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);

            store.save("us-east-1", fn);
            launcher.launch(fn);
            assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                    "a refused removal must retain the populated cache");
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager, times(2)).removeOwnedVolumeOutcome(volume);
        });
    }

    @Test
    void aCodeVolumeAnotherOwnerHoldsIsKeptAndItsRetirementIsNotRetried() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("foreign-held-cache", "$LATEST", "foreign-held-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(KEPT_FOREIGN);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);

            launcher.cleanupSupersededVolumes();
            launcher.cleanupSupersededVolumes();

            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volume);
            verify(lifecycleManager, never()).removeVolume(anyString());
        });
    }

    @Test
    void aCodeVolumeAnotherOwnerHoldsIsNotReusedAsFunctionCodeByALaterLaunchOfTheSameCode() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("foreign-reuse-cache", "$LATEST", "foreign-reuse-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(KEPT_FOREIGN);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            Path marker = tempDir.resolve("lambda-codevol-markers").resolve(volume);
            assertTrue(Files.isRegularFile(marker));
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);

            // The completion marker vouched for the volume Floci populated; the volume now there is another owner's.
            assertFalse(Files.exists(marker));
            useInjectedLauncher(store);
            when(lifecycleManager.tryVolumePresent(volume)).thenReturn(Optional.of(true));
            store.save("us-east-1", fn);
            launcher.launch(fn);
            assertEquals(2, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                    "the later launch populates the volume itself, and does not take the foreign one for its code");
        });
    }

    @Test
    void cachedLaunchForADeletedFunctionDoesNotCancelItsVolumeRetirementRetry() throws Exception {
        LambdaFunctionStore store = codeVolumeFunctionStore();
        useTimelineLauncher(store);
        LambdaFunction fn = codeVolumeFunction("stale-deleted-cache", "$LATEST", "stale-deleted-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.volumeExists(volume)).thenReturn(true);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(FAILED, REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            ContainerHandle original = launcher.launch(fn);
            launcher.stop(original);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            assertTrue(store.get("us-east-1", fn.getFunctionName()).isEmpty());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);

            ContainerHandle stale = launcher.launch(fn);
            assertEquals(1, capturedRemotePaths.stream().filter("/var/task"::equals).count(),
                    "the captured old function must take the cached-volume path");
            assertEquals(0, launcher.inFlightCount(volume));
            launcher.stop(stale);

            // The refused removal requeued the volume for one full grace period.
            time.advance(VOLUME_GRACE.minus(ONE_TICK));
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volume);

            time.advance(ONE_TICK);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(2)).removeOwnedVolumeOutcome(volume);
        });
    }

    @Test
    void volumeRetirementWaitsForReadableNamespaceOwnershipAndRetriesLater() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("unreadable-deleted-cache", "$LATEST", "unreadable-cache-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.tryVolumeLabels(volume)).thenReturn(Optional.empty(), Optional.of(Map.of()));
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @Test
    void transientLabelFailureDoesNotAbortLogicalDeletionOrOtherQueuedCleanup() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction first = codeVolumeFunction("failed-label-cache", "$LATEST", "failed-label-sha");
        LambdaFunction second = codeVolumeFunction("healthy-label-cache", "$LATEST", "healthy-label-sha");
        store.save("us-east-1", first);
        store.save("us-east-1", second);
        String firstVolume = ContainerLauncher.codeVolumeName(config, first);
        String secondVolume = ContainerLauncher.codeVolumeName(config, second);
        when(lifecycleManager.tryVolumeLabels(firstVolume))
                .thenThrow(new RuntimeException(new IOException("label transport unavailable")));
        when(lifecycleManager.removeOwnedVolumeOutcome(anyString())).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(first);
            launcher.launch(second);
            LambdaService service = normalDeleteService(store);
            assertDoesNotThrow(() -> service.deleteFunction("us-east-1", first.getFunctionName()));
            assertTrue(store.get("us-east-1", first.getFunctionName()).isEmpty());
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(firstVolume);

            assertDoesNotThrow(() -> service.deleteFunction("us-east-1", second.getFunctionName()));
            verify(lifecycleManager).removeOwnedVolumeOutcome(secondVolume);
            doReturn(Optional.of(Map.of())).when(lifecycleManager).tryVolumeLabels(firstVolume);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager).removeOwnedVolumeOutcome(firstVolume);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"transport", "unknown", "existing"})
    void failedInitialVolumeDiscoveryRetainsTheCapturedDeletionCandidateForRetry(String outcome) throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("failed-discovery-cache", "$LATEST", "failed-discovery-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            useInjectedLauncher(store);
            Files.delete(tempDir.resolve("lambda-codevol-markers").resolve(volume));
            if ("transport".equals(outcome)) {
                when(lifecycleManager.tryVolumeLabels(volume))
                        .thenThrow(new RuntimeException(new IOException("initial volume inspection unavailable")));
            } else {
                when(lifecycleManager.tryVolumeLabels(volume)).thenReturn(Optional.empty());
                when(lifecycleManager.tryVolumePresent(volume))
                        .thenReturn("existing".equals(outcome) ? Optional.of(true) : Optional.empty());
            }
            assertDoesNotThrow(() -> normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName()));
            assertTrue(store.get("us-east-1", fn.getFunctionName()).isEmpty());
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            doReturn(Optional.of(Map.of())).when(lifecycleManager).tryVolumeLabels(volume);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmedAbsenceRetiresOnlyThePendingRecordForAnUninvokedFunction(boolean initiallyUnknown) throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction warm = codeVolumeFunction("warm-cache-fixture", "$LATEST", "warm-cache-sha");
        LambdaFunction fn = codeVolumeFunction("uninvoked-absent-cache", "$LATEST", "uninvoked-cache-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(warm);
            when(lifecycleManager.tryVolumeLabels(volume)).thenReturn(Optional.empty());
            when(lifecycleManager.tryVolumePresent(volume)).thenReturn(initiallyUnknown
                    ? Optional.empty() : Optional.of(false));
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            lenient().doReturn(Optional.of(false)).when(lifecycleManager).tryVolumePresent(volume);
            launcher.cleanupSupersededVolumes();
            lenient().doReturn(Optional.of(Map.of())).when(lifecycleManager).tryVolumeLabels(volume);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            assertTrue(store.get("us-east-1", fn.getFunctionName()).isEmpty());
        });
    }

    @Test
    void codeVolumeLifecycleAsksForItsOwnVolumesAndNeverListsEveryVolumeOnTheDaemon() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("own-volume-cache", "$LATEST", "own-volume-sha");
        LambdaFunction uninvoked = codeVolumeFunction("own-volume-uninvoked", "$LATEST", "own-volume-uninvoked-sha");
        store.save("us-east-1", fn);
        store.save("us-east-1", uninvoked);
        String uninvokedVolume = ContainerLauncher.codeVolumeName(config, uninvoked);
        lenient().when(lifecycleManager.tryVolumeLabels(anyString())).thenReturn(Optional.of(Map.of()));
        when(lifecycleManager.tryVolumeLabels(uninvokedVolume)).thenReturn(Optional.empty());
        lenient().when(lifecycleManager.removeOwnedVolumeOutcome(anyString())).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            // Populating writes the completion marker and prunes orphan markers.
            launcher.launch(fn);
            // After a restart the persisted marker is checked against its volume.
            useInjectedLauncher(store);
            launcher.launch(fn);
            // A function that never ran has no volume: its absence is confirmed at retirement and at the sweep.
            LambdaService service = normalDeleteService(store);
            service.deleteFunction("us-east-1", uninvoked.getFunctionName());
            service.deleteFunction("us-east-1", fn.getFunctionName());
            launcher.cleanupSupersededVolumes();
            // Docker's volume list holds every volume on the daemon, other tenants' too: a scoped daemon refuses it.
            verify(dockerClient, never()).listVolumesCmd();
            verify(lifecycleManager, atLeastOnce()).tryVolumePresent(uninvokedVolume);
        });
    }

    @Test
    void legacyLauncherWithoutAFunctionStoreConservativelyRetainsDeletedCode() throws Exception {
        LambdaFunctionStore store = codeVolumeFunctionStore();
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        LaunchedContainerAwsEnv awsEnv = new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
        launcher = new ContainerLauncher(builder, lifecycleManager, logStreamer, imageResolver,
                runtimeApiServerFactory, dockerHostResolver, config, ecrRegistryManager,
                layerService, awsEnv, executionRoleCredentials);
        LambdaFunction fn = codeVolumeFunction("legacy-deleted-cache", "$LATEST", "legacy-cache-sha");
        store.save("us-east-1", fn);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(anyString());
        });
    }

    @Test
    void retirementRetainsRetryOwnershipWhenTheLiveFunctionViewIsUnavailable() throws Exception {
        LambdaFunctionStore store = mock(LambdaFunctionStore.class);
        useInjectedLauncher(store);
        LambdaFunction fn = codeVolumeFunction("unreadable-reference-cache", "$LATEST", "reference-cache-sha");
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(store.listAll()).thenThrow(new IllegalStateException("metadata unavailable")).thenReturn(List.of());
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            launcher.retireFunctionCode(List.of(fn));
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volume);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @Test
    void ordinaryDeletionAfterLauncherRestartRetiresThePersistedCodeVolume() throws Exception {
        LambdaFunctionStore store = injectedCodeVolumeStore();
        LambdaFunction fn = codeVolumeFunction("restart-deleted-cache", "$LATEST", "restart-cache-sha");
        store.save("us-east-1", fn);
        String volume = ContainerLauncher.codeVolumeName(config, fn);
        when(lifecycleManager.removeOwnedVolumeOutcome(volume)).thenReturn(REMOVED);
        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(fn);
            assertTrue(Files.isRegularFile(tempDir.resolve("lambda-codevol-markers").resolve(volume)));
            useInjectedLauncher(store);
            normalDeleteService(store).deleteFunction("us-east-1", fn.getFunctionName());
            verify(lifecycleManager).removeOwnedVolumeOutcome(volume);
        });
    }

    @SuppressWarnings("unchecked")
    /** A code-volume function store, with the launcher rebuilt over it. */
    private LambdaFunctionStore injectedCodeVolumeStore() throws ReflectiveOperationException {
        LambdaFunctionStore store = codeVolumeFunctionStore();
        useInjectedLauncher(store);
        return store;
    }

    private LambdaFunctionStore codeVolumeFunctionStore() {
        codeVolumeCaller = new RequestContext();
        codeVolumeCaller.setAccountId("000000000000");
        Instance<RequestContext> context = mock(Instance.class);
        lenient().when(context.get()).thenReturn(codeVolumeCaller);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenReturn(new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, "000000000000"));
        return new LambdaFunctionStore(factory);
    }

    private LambdaFunction codeVolumeFunction(String name, String version, String sha) throws IOException {
        Path code = Files.createDirectories(tempDir.resolve(name + "-" + version));
        Files.write(code.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setAccountId("000000000000");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:" + name
                + ("$LATEST".equals(version) ? "" : ":" + version));
        fn.setVersion(version);
        fn.setRuntime("nodejs20.x");
        fn.setHandler("index.handler");
        fn.setCodeLocalPath(code.toString());
        fn.setCodeSha256(sha);
        return fn;
    }

    private void useInjectedLauncher(LambdaFunctionStore store) throws ReflectiveOperationException {
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        LaunchedContainerAwsEnv awsEnv = new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
        Map<Class<?>, Object> dependencies = Map.ofEntries(
                Map.entry(ContainerBuilder.class, builder),
                Map.entry(DockerClient.class, streamingDockerClient),
                Map.entry(DockerHttpClient.class, dockerHttp),
                Map.entry(RegionResolver.class, regionResolver),
                Map.entry(Ec2Service.class, ec2Service),
                Map.entry(DockerExitEvents.class, mock(DockerExitEvents.class)),
                Map.entry(LambdaVpcNetworkManager.class, vpcNetworkManager),
                Map.entry(ContainerLifecycleManager.class, lifecycleManager),
                Map.entry(ContainerLogStreamer.class, logStreamer),
                Map.entry(ImageResolver.class, imageResolver),
                Map.entry(RuntimeApiServerFactory.class, runtimeApiServerFactory),
                Map.entry(io.floci.core.docker.DockerHostResolver.class, dockerHostResolver),
                Map.entry(EmulatorConfig.class, config),
                Map.entry(EcrRegistryManager.class, ecrRegistryManager),
                Map.entry(LambdaLayerService.class, layerService),
                Map.entry(LaunchedContainerAwsEnv.class, awsEnv),
                Map.entry(LambdaExecutionRoleCredentials.class, executionRoleCredentials),
                Map.entry(LambdaFunctionStore.class, store));
        Constructor<?> injected = Arrays.stream(ContainerLauncher.class.getConstructors())
                .filter(constructor -> constructor.isAnnotationPresent(Inject.class))
                .findFirst().orElseThrow();
        Object[] arguments = Arrays.stream(injected.getParameterTypes()).map(dependencies::get).toArray();
        launcher = (ContainerLauncher) injected.newInstance(arguments);
    }

    /** The collaborators of {@link #useInjectedLauncher}, with elapsed time read from {@link #time}. */
    private void useTimelineLauncher(LambdaFunctionStore store) {
        ContainerBuilder builder = new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer);
        LaunchedContainerAwsEnv awsEnv = new LaunchedContainerAwsEnv(
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566));
        launcher = new ContainerLauncher(builder, lifecycleManager, logStreamer, imageResolver,
                runtimeApiServerFactory, dockerHostResolver, config, ecrRegistryManager, layerService, awsEnv,
                executionRoleCredentials, store, null, time::nanoTime);
    }

    private LambdaService normalDeleteService(LambdaFunctionStore store) {
        lenient().when(config.services().lambda().containerDrainTimeoutSeconds()).thenReturn(15);
        WarmPool pool = new WarmPool(launcher, config, Clock.systemUTC());
        return new LambdaService(store, null, new LambdaConcurrencyLimiter(config), pool,
                new CodeStore(tempDir.resolve("code-store")), new ZipExtractor(), null,
                new RegionResolver("us-east-1", "000000000000"), null, null,
                new LambdaTargetResolver(store, null), null, null, null, null, null,
                null, null, null, null, null, new ObjectMapper(), null);
    }

    @Test
    void cleanupSupersededVolumes_removesPreviousVersionVolume_onceGracePeriodElapses() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("cleanup-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB
        // No volumeExists stub needed: v1 and v2 are each a first-ever population of their own
        // distinct volume name, so populatedCodeVolumes.contains(volName) is false both times
        // ensureCodeVolume checks it, short-circuiting the volumeExists call away entirely.

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("cleanup-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("cleanup-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("cleanup-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("cleanup-fn-sha-v2");
        String volumeV2 = ContainerLauncher.codeVolumeName(v2);

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(v1);
            launcher.launch(v2);

            // The v1 volume is superseded but not yet cleaned up: the grace period hasn't elapsed.
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);

            // One tick short of the grace period is still too early.
            time.advance(VOLUME_GRACE.minus(ONE_TICK));
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);

            // At the instant the grace period has elapsed, the sweep removes exactly the
            // superseded v1 volume, not the current v2 one.
            time.advance(ONE_TICK);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volumeV1);
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV2);
        });
    }

    @Test
    void rollingBackToAPreviousCodeVersion_rescuesItsVolumeFromCleanup() throws Exception {
        // A rollback resolves v1's already populated volume. Persist each live code change so the
        // sweep must protect the rolled-back reference while retiring the now-unreferenced v2.
        LambdaFunctionStore store = codeVolumeFunctionStore();
        useTimelineLauncher(store);
        Path codePath = Files.createDirectory(tempDir.resolve("rollback-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("rollback-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("rollback-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("rollback-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("rollback-fn-sha-v2");
        String volumeV2 = ContainerLauncher.codeVolumeName(v2);

        // Needed for the rollback launch below: v1's volume is already populated by then, so its
        // fast path actually evaluates volumeExists instead of short-circuiting past it.
        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        withLoweredCodeVolumeThreshold(() -> {
            store.save("us-east-1", v1);
            launcher.launch(v1);
            store.save("us-east-1", v2);
            launcher.launch(v2);
            store.save("us-east-1", v1);
            launcher.launch(v1); // roll back

            time.advance(VOLUME_GRACE);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);
            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volumeV2);
        });
    }

    /**
     * The sweep works from this process's own map of names, so a name it tracked can belong to
     * another resource namespace sharing the daemon: that volume is left alone, not requeued.
     */
    @Test
    void cleanupSupersededVolumes_leavesAVolumeOfAnotherResourceNamespaceAlone() throws Exception {
        Path codePath = Files.createDirectory(tempDir.resolve("cleanup-ns-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]);
        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("cleanup-ns-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("cleanup-ns-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);
        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("cleanup-ns-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("cleanup-ns-fn-sha-v2");
        when(lifecycleManager.tryVolumeLabels(volumeV1))
                .thenReturn(Optional.of(Map.of("floci_namespace", "someone-else")));

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(v1);
            launcher.launch(v2);
            time.advance(VOLUME_GRACE);

            launcher.cleanupSupersededVolumes();
            time.advance(VOLUME_GRACE);
            launcher.cleanupSupersededVolumes();

            verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);
            verify(lifecycleManager, times(1)).tryVolumeLabels(volumeV1);
        });
    }

    @Test
    void cleanupSupersededVolumes_retriesOnALaterSweep_whenTheVolumeIsStillInUse() throws Exception {
        // Regression: removeOwnedVolumeOutcome() silently no-ops when Docker refuses because the volume is
        // still in use (e.g. a slow-draining in-flight container outliving the grace period). The
        // pending-cleanup entry must not be discarded in that case, or the volume is orphaned until
        // someone manually runs `docker volume prune`- the exact problem this fix exists to avoid.
        Path codePath = Files.createDirectory(tempDir.resolve("retry-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("retry-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("retry-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("retry-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("retry-fn-sha-v2");

        // v1's volume persists (still in use) no matter how many times removal is attempted.
        when(lifecycleManager.removeOwnedVolumeOutcome(volumeV1)).thenReturn(FAILED);

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(v1);
            launcher.launch(v2);

            time.advance(VOLUME_GRACE);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volumeV1);

            // The refused removal starts a fresh grace period: one tick short of it, no retry yet.
            time.advance(VOLUME_GRACE.minus(ONE_TICK));
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volumeV1);

            // A later sweep must still retry it, not have silently dropped it after the first
            // no-op'd attempt.
            time.advance(ONE_TICK);
            launcher.cleanupSupersededVolumes();
            verify(lifecycleManager, times(2)).removeOwnedVolumeOutcome(volumeV1);
        });
    }

    @Test
    void cleanupAndAConcurrentRollback_areMutuallyExclusiveForTheSameVolume() throws Exception {
        // Regression: without a shared per-volume lock, a sweep that has already claimed a
        // superseded volume (removed its pending-cleanup entry) could race a concurrent rollback
        // that resolves the same volume name, marks it current, and hands it to a new container -
        // while the sweep proceeds to actually delete it underneath that launch. Proving this
        // requires real concurrency: this test forces cleanupSupersededVolumes to block mid-deletion
        // (still holding the volume's lock) and asserts a concurrent rollback blocks too, rather than
        // racing past it.
        Path codePath = Files.createDirectory(tempDir.resolve("race-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("race-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("race-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("race-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("race-fn-sha-v2");

        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        CountDownLatch cleanupHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseCleanup = new CountDownLatch(1);
        doAnswer(inv -> {
            cleanupHoldingLock.countDown();
            // Blocks here while still holding volumeV1's per-volume lock, simulating a slow delete.
            assertTrue(releaseCleanup.await(5, TimeUnit.SECONDS),
                    "test did not release cleanup in time");
            return FAILED;
        }).when(lifecycleManager).removeOwnedVolumeOutcome(volumeV1);

        withLoweredCodeVolumeThreshold(() -> {
            try {
                launcher.launch(v1);
                launcher.launch(v2);
                time.advance(VOLUME_GRACE);

                Thread cleanupThread = new Thread(launcher::cleanupSupersededVolumes);
                cleanupThread.start();
                assertTrue(cleanupHoldingLock.await(5, TimeUnit.SECONDS),
                        "cleanup never reached removeVolume");

                AtomicBoolean rollbackReturned =
                        new AtomicBoolean(false);
                Thread rollbackThread = new Thread(() -> {
                    launcher.launch(v1);
                    rollbackReturned.set(true);
                });
                rollbackThread.start();

                // The rollback must stop behind the lock cleanup holds; if the lock weren't shared it
                // would run to the end instead, which fails here.
                LockWaits.awaitBlockedBehind(rollbackThread, cleanupThread);
                assertFalse(rollbackReturned.get(),
                        "rollback must block while cleanup holds the volume's lock, not race past it");

                releaseCleanup.countDown();
                cleanupThread.join(5000);
                rollbackThread.join(5000);
                assertTrue(rollbackReturned.get(), "rollback should complete once cleanup releases the lock");
            } finally {
                releaseCleanup.countDown();
            }
        });
    }

    @Test
    void cleanupSkipsAVolumeStillInFlight_evenPastItsGracePeriod() throws Exception {
        // Regression: a launch that has resolved its code volume (ensureCodeVolume returned, its
        // per-volume lock released) but hasn't yet reached lifecycleManager.create() has no real
        // Docker container-to-volume reference for removeVolume's own in-use check to protect - and
        // create() itself has no proven upper bound (observed ~80s under daemon load, longer than
        // the default 60s grace period). This forces a second launch of v1 to block right before
        // create() while a redeploy to v2 supersedes its volume and the grace period is made to
        // elapse instantly, then asserts cleanup does NOT delete v1's volume while that launch is
        // still in flight - only once it completes and releases its reference.
        Path codePath = Files.createDirectory(tempDir.resolve("inflight-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("inflight-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("inflight-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("inflight-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("inflight-fn-sha-v2");

        // Needed for the delayed re-launch below: v1's volume is already populated by then, so its
        // fast path actually evaluates volumeExists instead of short-circuiting past it.
        when(lifecycleManager.volumeExists(volumeV1)).thenReturn(true);

        withLoweredCodeVolumeThreshold(() -> {
            CountDownLatch releaseLaunch = new CountDownLatch(1);
            try {

                // Pre-populate v1's volume with an ordinary launch, before installing the create()
                // blocking stub below - otherwise that stub would catch populateCodeVolume's own
                // helper-container create() call instead of the real container's.
                launcher.launch(v1);

                CountDownLatch launchReachedCreate = new CountDownLatch(1);
                AtomicBoolean blockedOnce = new AtomicBoolean(false);
                doAnswer(inv -> {
                    if (blockedOnce.compareAndSet(false, true)) {
                        // Only the delayed re-launch of v1 (the first caller after this stub is
                        // installed) blocks here; v2's later launch below must not, or the test would
                        // deadlock itself waiting on its own main thread to release the latch.
                        launchReachedCreate.countDown();
                        assertTrue(releaseLaunch.await(5, TimeUnit.SECONDS),
                                "test did not release the delayed launch in time");
                    }
                    return "container-123";
                }).when(lifecycleManager).create(any());

                Thread launchThread = new Thread(() -> launcher.launch(v1));
                launchThread.start();
                assertTrue(launchReachedCreate.await(5, TimeUnit.SECONDS),
                        "v1's delayed re-launch never reached create()");

                assertEquals(1, launcher.inFlightCount(volumeV1),
                        "ensureCodeVolume must mark the volume in-flight before create() confirms it");

                // A redeploy resolves v2 and supersedes v1's volume while v1's own launch is still stuck.
                launcher.launch(v2);
                time.advance(VOLUME_GRACE); // the grace period has elapsed

                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);

                // Let the delayed launch finish; it releases its in-flight reference on success.
                releaseLaunch.countDown();
                launchThread.join(5000);
                assertEquals(0, launcher.inFlightCount(volumeV1),
                        "in-flight count must be released once create() succeeds");

                // The in-flight skip requeued the volume, so it gets a fresh grace period first.
                time.advance(VOLUME_GRACE.minus(ONE_TICK));
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, never()).removeOwnedVolumeOutcome(volumeV1);

                // Nothing is in flight anymore, so the sweep after that is free to actually delete it.
                time.advance(ONE_TICK);
                launcher.cleanupSupersededVolumes();
                verify(lifecycleManager, times(1)).removeOwnedVolumeOutcome(volumeV1);
            } finally {
                releaseLaunch.countDown();
            }
        });
    }

    @Test
    void concurrentRedeploysOfTheSameFunction_serializeTheCurrentVolumeTransition() throws Exception {
        // Regression: functionCurrentVolume/volumesPendingCleanup reconciliation ran under the
        // per-volume lock only, but two code versions of the same function resolve to two different
        // volume names and so hold two different per-volume locks - meaning that reconciliation
        // could interleave across a rapid back-to-back redeploy (v2 then v3), leaving the actually-
        // current v3 volume mistakenly queued for cleanup while stale v2 stayed recorded as current.
        // The three statements involved (remove pending-cleanup entry, swap in the new current
        // volume, queue whatever was displaced) are plain map operations with no interception point
        // inside them, so forcing that exact interleaving isn't reliably doable in a test. This
        // instead verifies the fix's actual mechanism directly - a concurrent launch for a second
        // code version of the same function must block on the same per-function lock object while
        // another is still transitioning - the same style cleanupAndAConcurrentRollback... already
        // uses to prove the per-volume lock.
        Path codePath = Files.createDirectory(tempDir.resolve("xfn-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("xfn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("xfn-sha-v1");

        withLoweredCodeVolumeThreshold(() -> {

            Object functionLock = launcher.functionVolumeTransitionLockFor("xfn");
            CountDownLatch testHoldingLock = new CountDownLatch(1);
            CountDownLatch releaseLock = new CountDownLatch(1);
            Thread holderThread = new Thread(() -> {
                synchronized (functionLock) {
                    testHoldingLock.countDown();
                    try {
                        assertTrue(releaseLock.await(5, TimeUnit.SECONDS),
                                "test did not release the function lock in time");
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });
            holderThread.start();
            assertTrue(testHoldingLock.await(5, TimeUnit.SECONDS),
                    "test thread never acquired the function lock");

            AtomicBoolean launchReturned = new AtomicBoolean(false);
            Thread launchThread = new Thread(() -> {
                launcher.launch(v1);
                launchReturned.set(true);
            });
            launchThread.start();

            // The launch must stop behind the holder of the function lock; if the transition weren't
            // guarded by this same lock it would run to the end instead, which fails here.
            LockWaits.awaitBlockedBehind(launchThread, holderThread);
            assertFalse(launchReturned.get(),
                    "launch must block on the function lock while another holder has it, not race past it");

            releaseLock.countDown();
            holderThread.join(5000);
            launchThread.join(5000);
            assertTrue(launchReturned.get(), "launch should complete once the function lock is released");
        });
    }

    @Test
    void codeVolumeLocks_isNeverPruned_evenAfterCleanupDeletesTheVolume() throws Exception {
        // Regression: pruning a volume's lock entry while a waiter still held a reference to the
        // removed entry's lock object let a third caller's computeIfAbsent create a *different* lock
        // object for the same volume name, so the waiter (once granted the old lock) and that third
        // caller (holding the new one) could run their supposedly mutually-exclusive sections
        // concurrently - defeating the whole point. The actual JVM interleaving needed to trigger
        // that is timing-dependent and not reliably forceable in a test, so this instead verifies the
        // fix's real invariant directly: the lock entry must survive a full populate-then-delete
        // cycle unchanged, which is what actually guarantees computeIfAbsent always returns the same
        // object for a given volume name for the life of the process.
        Path codePath = Files.createDirectory(tempDir.resolve("lock-persist-code"));
        Files.write(codePath.resolve("bundle.bin"), new byte[8 * 1024]); // 8 KiB

        LambdaFunction v1 = new LambdaFunction();
        v1.setFunctionName("lock-persist-fn");
        v1.setRuntime("nodejs20.x");
        v1.setHandler("index.handler");
        v1.setCodeLocalPath(codePath.toString());
        v1.setCodeSha256("lock-persist-fn-sha-v1");
        String volumeV1 = ContainerLauncher.codeVolumeName(v1);

        LambdaFunction v2 = new LambdaFunction();
        v2.setFunctionName("lock-persist-fn");
        v2.setRuntime("nodejs20.x");
        v2.setHandler("index.handler");
        v2.setCodeLocalPath(codePath.toString());
        v2.setCodeSha256("lock-persist-fn-sha-v2");

        withLoweredCodeVolumeThreshold(() -> {
            launcher.launch(v1);
            assertTrue(launcher.hasCodeVolumeLock(volumeV1), "lock must exist right after populate");

            launcher.launch(v2); // supersedes v1's volume, queues it for cleanup
            time.advance(VOLUME_GRACE);
            launcher.cleanupSupersededVolumes(); // deletes v1's volume for real
            verify(lifecycleManager).removeOwnedVolumeOutcome(volumeV1);

            assertTrue(launcher.hasCodeVolumeLock(volumeV1),
                    "lock must still exist even after the volume itself was deleted - "
                            + "pruning it here is exactly the bug this test guards against");
        });
    }

    /** Builds a tar archive matching what {@code docker cp}/{@code copyArchiveFromContainerCmd}
     *  returns for a directory: the directory itself as a leading entry, then each name as a direct
     *  child, executable. */
    private static byte[] tarOf(String... binaryNames) throws IOException {
        LinkedHashMap<String, Boolean> entries = new LinkedHashMap<>();
        for (String name : binaryNames) {
            entries.put(name, true);
        }
        return tarOfRaw(entries);
    }

    /** Like {@link #tarOf}, but lets each entry's executable bit be controlled individually
     *  (name -> executable), so filtering logic (non-executable files, nested paths) can be
     *  exercised. Names containing "/" are written as-is (not prefixed), to model entries nested
     *  more than one level below the extensions directory. */
    private static byte[] tarOfRaw(Map<String, Boolean> nameToExecutable) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(bos)) {
            TarArchiveEntry dir = new TarArchiveEntry("extensions/");
            tar.putArchiveEntry(dir);
            tar.closeArchiveEntry();
            for (Map.Entry<String, Boolean> e : nameToExecutable.entrySet()) {
                TarArchiveEntry entry = new TarArchiveEntry("extensions/" + e.getKey());
                entry.setMode(e.getValue() ? 0100755 : 0100644); // executable vs. non-executable regular file
                entry.setSize(0);
                tar.putArchiveEntry(entry);
                tar.closeArchiveEntry();
            }
        }
        return bos.toByteArray();
    }

    /** Stubs container-123's /opt/extensions listing (via the Docker archive API, not exec) to
     *  return the given binary names, and stubs exec of each resulting /opt/extensions/<name> path
     *  to succeed immediately. */
    @Test
    void launchTracksSubscribedExecCompletionAndStopRetainsRuntimeGrace() throws Exception {
        List<ExecCreateCmd> launches = stubExtensionDiscovery("shutdown", "invoke-only");
        List<ResultCallback<Frame>> callbacks = new ArrayList<>();
        when(logStreamer.execLogCallbackForAccount(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> new ResultCallback.Adapter<Frame>() { });
        when(streamingDockerClient.execStartCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        ResultCallback<Frame> callback = startInvocation.getArgument(0);
                        callbacks.add(callback);
                        return callback;
                    });
                    return start;
                });
        when(runtimeApiServer.extensionShutdownSubscriptions())
                .thenReturn(Map.of("shutdown", true, "invoke-only", false));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("shutdown-order");
        fn.setPackageType("Image");
        fn.setImageUri("example:latest");
        ContainerHandle handle = launcher.launch(fn);
        ExtensionShutdownWait wait = handle.extensionShutdownWait(execId -> false);
        assertFalse(wait.isComplete());
        callbacks.get(capturedLaunchPaths(launches).indexOf("/opt/extensions/shutdown")).onComplete();
        assertTrue(wait.isComplete(), "INVOKE-only exec must not hold shutdown open");

        launcher.stop(handle);

        InOrder order = inOrder(runtimeApiServer, lifecycleManager);
        order.verify(runtimeApiServer).quiesce();
        order.verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
        order.verify(runtimeApiServer).close();
    }

    @Test
    void stopRestoresInterruptAfterCompletingCleanup() {
        ContainerHandle handle = launcher.launch(imageFunction());
        doAnswer(invocation -> {
            assertFalse(Thread.currentThread().isInterrupted(), "Daemon cleanup must be allowed to run");
            return null;
        }).when(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
        Thread.currentThread().interrupt();
        try {
            launcher.stop(handle);
            assertTrue(Thread.currentThread().isInterrupted());
            verify(runtimeApiServer).close();
            verify(runtimeApiServerFactory).release(runtimeApiServer);
        } finally {
            Thread.interrupted();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopWaitsForSubscribedExitAndAllowsInterruptDuringTheWait(boolean interrupt) throws Exception {
        // The real two seconds could run out while a loaded machine stalls this thread.
        ContainerLauncher patient = patientLauncher(System::nanoTime);
        ContainerHandle handle = patient.launch(imageFunction());
        CompletableFuture<Void> exit = new CompletableFuture<>();
        handle.setExtensionExecs(Map.of("shutdown", new ExtensionExec("exec-shutdown", exit)));
        CountDownLatch selectingExits = new CountDownLatch(1);
        when(runtimeApiServer.extensionShutdownSubscriptions()).thenAnswer(invocation -> {
            selectingExits.countDown();
            return Map.of("shutdown", true);
        });
        doAnswer(invocation -> {
            assertFalse(Thread.currentThread().isInterrupted());
            return null;
        }).when(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
        AtomicReference<Thread> worker = new AtomicReference<>();
        try (ExecutorService cleanup = Executors.newSingleThreadExecutor()) {
            Future<Boolean> stopped = cleanup.submit(() -> {
                worker.set(Thread.currentThread());
                patient.stop(handle);
                return Thread.currentThread().isInterrupted();
            });
            try {
                assertTrue(selectingExits.await(5, TimeUnit.SECONDS));
                await().atMost(5, TimeUnit.SECONDS).until(() ->
                        stopped.isDone() || worker.get().getState() == Thread.State.TIMED_WAITING);
                assertFalse(stopped.isDone(), "A subscribed exec must hold cleanup until exit or interruption");
                verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt());
                if (interrupt) {
                    worker.get().interrupt();
                } else {
                    exit.complete(null);
                }
                assertEquals(interrupt, stopped.get(5, TimeUnit.SECONDS));
                verify(runtimeApiServer).close();
            } finally {
                exit.complete(null);
            }
        }
    }

    static Stream<Arguments> extensionsWithoutAShutdownSubscription() {
        return Stream.of(
                Arguments.of("no extension", Map.of(), List.of()),
                Arguments.of("INVOKE only or no events", Map.of("extension", false), List.of("extension")),
                Arguments.of("never registered", Map.of(), List.of("extension")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("extensionsWithoutAShutdownSubscription")
    void stopDoesNotWaitWithoutAShutdownSubscribedExtension(
            String name, Map<String, Boolean> subscriptions, List<String> running) {
        ContainerLauncher patient = patientLauncher(System::nanoTime);
        ContainerHandle handle = patient.launch(imageFunction());
        Map<String, ExtensionExec> execs = new HashMap<>();
        running.forEach(extension -> execs.put(extension,
                new ExtensionExec("exec-" + extension, new CompletableFuture<>())));
        handle.setExtensionExecs(execs);
        when(runtimeApiServer.extensionShutdownSubscriptions()).thenReturn(subscriptions);

        // None of these processes ever exits, so a stop that waited for one would hang here.
        assertTimeoutPreemptively(HANG_GUARD, () -> patient.stop(handle));

        verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
        verify(dockerClient, never()).inspectExecCmd(anyString());
    }

    @Test
    void cleanupRetryAfterTheExtensionDeadlineDoesNotWaitAgain() {
        AtomicLong now = new AtomicLong();
        ContainerLauncher patient = patientLauncher(now::get);
        ContainerHandle handle = patient.launch(imageFunction());
        handle.setExtensionExecs(Map.of("shutdown", new ExtensionExec("exec-shutdown", new CompletableFuture<>())));
        when(runtimeApiServer.extensionShutdownSubscriptions()).thenReturn(Map.of("shutdown", true));
        // The first stop uses up the budget; the clock stands still afterwards.
        doAnswer(invocation -> {
            now.addAndGet(PATIENT_EXTENSION_BUDGET.toNanos());
            return null;
        }).doNothing().when(runtimeApiServer).quiesce();
        IllegalStateException failure = new IllegalStateException("Docker removal failed");
        doThrow(failure).doNothing().when(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> patient.stop(handle)));
        // The extension never exits: a retry that started a new deadline would wait out a whole budget.
        assertTimeoutPreemptively(HANG_GUARD, () -> patient.stop(handle));

        verify(lifecycleManager, times(2)).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
        verify(runtimeApiServer).close();
    }

    /**
     * A start that fails on the client may still have started the process in the daemon. Its
     * entry is kept, and a stop asks the daemon about it: it waits while the process runs and
     * stops waiting once it does not, rather than assuming either.
     */
    @Test
    void failedExtensionExecStartIsKeptAndResolvedByInspectingTheExec() throws Exception {
        stubExtensionDiscovery("shutdown");
        when(streamingDockerClient.execStartCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenThrow(new IllegalStateException("connection reset"));
                    return start;
                });
        when(runtimeApiServer.extensionShutdownSubscriptions()).thenReturn(Map.of("shutdown", true));
        AtomicBoolean running = new AtomicBoolean(true);
        InspectExecResponse exec = mock(InspectExecResponse.class);
        when(exec.isRunning()).thenAnswer(invocation -> running.get());
        stubExecInspection(exec);
        stubContainerRunning(true);
        ContainerLauncher patient = patientLauncher(System::nanoTime);
        ContainerHandle handle = patient.launch(imageFunction());

        try (ExecutorService cleanup = Executors.newSingleThreadExecutor()) {
            Future<?> stopped = cleanup.submit(() -> patient.stop(handle));
            try {
                verify(exec, timeout(5000).atLeast(2)).isRunning();
                assertFalse(stopped.isDone(), "A process the daemon reports as running keeps its grace");
                verify(lifecycleManager, never()).stopAndRemoveStrict(anyString(), any(), anyInt());
            } finally {
                running.set(false);
            }
            stopped.get(5, TimeUnit.SECONDS);
        }
        verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
    }

    @Test
    void failedExtensionExecStartFailsAProvisionedLaunch() throws Exception {
        stubExtensionDiscovery("shutdown");
        IllegalStateException failure = new IllegalStateException("connection reset");
        when(streamingDockerClient.execStartCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenThrow(failure);
                    return start;
                });

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> launcher.launchProvisioned(imageFunction()));

        assertSame(failure, thrown.getCause());
    }

    /**
     * docker-java reports a failed read of an exec stream as {@code onError} followed by
     * {@code onComplete}, so the stream never completes normally. The stop must then learn from
     * the daemon that the process is gone instead of waiting out the budget.
     */
    @ParameterizedTest
    @ValueSource(strings = {"exec exited", "exec forgotten", "container stopped", "container removed"})
    void stopAsksTheDaemonAboutAnExtensionWhoseOutputStreamFailed(String daemonState) throws Exception {
        stubExtensionDiscovery("shutdown");
        List<ResultCallback<Frame>> callbacks = new ArrayList<>();
        when(logStreamer.execLogCallbackForAccount(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenAnswer(invocation -> new ResultCallback.Adapter<Frame>() { });
        when(streamingDockerClient.execStartCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        ResultCallback<Frame> callback = startInvocation.getArgument(0);
                        callbacks.add(callback);
                        return callback;
                    });
                    return start;
                });
        when(runtimeApiServer.extensionShutdownSubscriptions()).thenReturn(Map.of("shutdown", true));
        ContainerLauncher patient = patientLauncher(System::nanoTime);
        ContainerHandle handle = patient.launch(imageFunction());
        callbacks.getFirst().onError(new IOException("stream reset"));
        callbacks.getFirst().onComplete();
        InspectExecResponse exec = mock(InspectExecResponse.class);
        switch (daemonState) {
            case "exec exited" -> {
                when(exec.isRunning()).thenReturn(false);
                stubExecInspection(exec);
            }
            case "exec forgotten" -> stubExecInspection(new NotFoundException("no such exec"));
            case "container stopped" -> {
                when(exec.isRunning()).thenReturn(true);
                stubExecInspection(exec);
                stubContainerRunning(false);
            }
            default -> {
                stubExecInspection(new IllegalStateException("daemon error"));
                InspectContainerCmd inspect = mock(InspectContainerCmd.class);
                when(inspect.exec()).thenThrow(new NotFoundException("no such container"));
                when(dockerClient.inspectContainerCmd("container-123")).thenReturn(inspect);
            }
        }

        assertTimeoutPreemptively(HANG_GUARD, () -> patient.stop(handle));

        verify(lifecycleManager).stopAndRemoveStrict("container-123", handle.getLogStream(), 1);
    }

    /** Stubs the inspection of a launched extension exec to return a response or throw. */
    private void stubExecInspection(Object outcome) {
        InspectExecCmd inspect = mock(InspectExecCmd.class);
        if (outcome instanceof RuntimeException failure) {
            when(inspect.exec()).thenThrow(failure);
        } else {
            when(inspect.exec()).thenReturn((InspectExecResponse) outcome);
        }
        when(dockerClient.inspectExecCmd(argThat(id -> id != null && id.startsWith("exec-launch-"))))
                .thenReturn(inspect);
    }

    private void stubContainerRunning(boolean running) {
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(running);
        InspectContainerResponse container = mock(InspectContainerResponse.class);
        when(container.getState()).thenReturn(state);
        lenient().when(container.getConfig()).thenReturn(mock(ContainerConfig.class));
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(container);
        when(dockerClient.inspectContainerCmd("container-123")).thenReturn(inspect);
    }

    private List<ExecCreateCmd> stubExtensionDiscovery(String... binaryNames) throws IOException {
        return stubExtensionDiscoveryFromTar(tarOf(binaryNames));
    }

    /** Same as {@link #stubExtensionDiscovery}, but takes a caller-built tar so tests can exercise
     *  {@code listExtensionBinaries}' entry filtering (non-executable files, nested paths) rather
     *  than only the convenience all-executable-direct-children shape. Returns the {@code ExecCreateCmd}
     *  mock for each launched binary, in launch order — pass it to {@link #capturedLaunchPaths} after
     *  calling {@code launch()} to assert on exactly which discovered names were (and weren't) launched. */
    private List<ExecCreateCmd> stubExtensionDiscoveryFromTar(byte[] tar) {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenReturn(new ByteArrayInputStream(tar));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        List<ExecCreateCmd> launchCmds = new ArrayList<>();
        lenient().when(dockerClient.execCreateCmd("container-123"))
                .thenAnswer(invocation -> {
                    ExecCreateCmd launchCmd = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
                    ExecCreateCmdResponse launchResponse = mock(ExecCreateCmdResponse.class);
                    when(launchResponse.getId()).thenReturn("exec-launch-" + UUID.randomUUID());
                    when(launchCmd.exec()).thenReturn(launchResponse);
                    launchCmds.add(launchCmd);
                    return launchCmd;
                });
        lenient().when(streamingDockerClient.execStartCmd(launchedExecId()))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        @SuppressWarnings("unchecked")
                        ResultCallback<Frame> cb = startInvocation.getArgument(0);
                        cb.onComplete();
                        return cb;
                    });
                    return start;
                });
        // launcher.launch(fn) populates this list after this method returns.
        return launchCmds;
    }

    /** Matches the id of an exec {@link #stubExtensionDiscoveryFromTar} created for an extension launch. */
    private static String launchedExecId() {
        return argThat(id -> id != null && id.startsWith("exec-launch-"));
    }

    /** Overrides the default exec-start stub so the callback the launcher supplies is driven with a
     *  real STDOUT {@link Frame} carrying {@code output}, exercising the frame-to-CloudWatch path
     *  rather than only completing the callback. */
    private void stubExecStartEmittingFrame(String output) {
        lenient().when(streamingDockerClient.execStartCmd(launchedExecId()))
                .thenAnswer(invocation -> {
                    ExecStartCmd start = mock(ExecStartCmd.class);
                    when(start.exec(any())).thenAnswer(startInvocation -> {
                        @SuppressWarnings("unchecked")
                        ResultCallback<Frame> cb = startInvocation.getArgument(0);
                        cb.onNext(new Frame(StreamType.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
                        cb.onComplete();
                        return cb;
                    });
                    return start;
                });
    }

    /** Extracts the single command-line argument each mock in {@code launchCmds} was called with
     *  via {@code withCmd(String...)}, in call order — the {@code /opt/extensions/<name>} path
     *  each discovered extension binary was launched with. */
    private static List<String> capturedLaunchPaths(List<ExecCreateCmd> launchCmds) {
        List<String> paths = new ArrayList<>();
        for (ExecCreateCmd cmd : launchCmds) {
            ArgumentCaptor<String[]> captor = ArgumentCaptor.forClass(String[].class);
            verify(cmd).withCmd(captor.capture());
            paths.add(captor.getValue()[0]);
        }
        return paths;
    }

    @Test
    void launchFunction_discoversAndLaunchesExtensionBinaries() throws Exception {
        stubExtensionDiscovery("lambda-adapter");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("with-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        // The extension binary was discovered via the archive API and execed by its full
        // /opt/extensions path, after the container was started (real AWS starts extensions once
        // the container is up, alongside the runtime).
        verify(dockerClient).copyArchiveFromContainerCmd("container-123", "/opt/extensions");
        verify(dockerClient, atLeastOnce()).execCreateCmd(eq("container-123"));

        InOrder inOrder = inOrder(lifecycleManager, dockerClient);
        inOrder.verify(lifecycleManager).startCreated(eq("container-123"), any());
        inOrder.verify(dockerClient).copyArchiveFromContainerCmd("container-123", "/opt/extensions");
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
    }

    // Catches: the extension exec or the exit watch running on the control-plane client, where
    // each warm container would hold a lease for its whole lifetime and starve short Docker calls.
    @Test
    void launchFunction_holdsExtensionAndExitStreamsOnTheStreamingClient() throws Exception {
        stubExtensionDiscovery("lambda-adapter");
        WaitContainerCmd wait = mock(WaitContainerCmd.class, RETURNS_SELF);
        when(streamingDockerClient.waitContainerCmd("container-123")).thenReturn(wait);
        when(wait.exec(any())).thenAnswer(invocation -> {
            WaitContainerResultCallback callback = invocation.getArgument(0);
            callback.onStart(exitTransport);
            return callback;
        });

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("streaming-pool-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        verify(streamingDockerClient).execStartCmd(launchedExecId());
        verify(streamingDockerClient).waitContainerCmd("container-123");
        verify(dockerClient, never()).execStartCmd(anyString());
        verify(dockerClient, never()).waitContainerCmd(anyString());
    }

    /**
     * Extension stdout/stderr must reach the function's CloudWatch log group. `docker logs` — and
     * therefore ContainerLogStreamer.attach(), which uses logContainerCmd — only covers the
     * container's PID 1 output, so an exec's stream never reaches the container log. Without
     * explicit forwarding an observability extension's output is dropped entirely.
     *
     * <p>Uses a real ContainerLogStreamer over a mocked CloudWatchLogsService so the assertion
     * covers the actual frame-to-log-event path rather than just that a mock was called.
     */
    @Test
    void launchFunction_forwardsExtensionOutputToCloudWatchLogs() throws Exception {
        CloudWatchLogsService cloudWatchLogs = mock(CloudWatchLogsService.class);
        AttachContainerCmd attach = mock(AttachContainerCmd.class, RETURNS_SELF);
        when(streamingDockerClient.attachContainerCmd("container-123")).thenReturn(attach);
        when(attach.exec(any())).thenAnswer(call -> {
            ResultCallback<Frame> callback = call.getArgument(0);
            callback.onStart(mock(Closeable.class));
            return callback;
        });
        ContainerReachableEndpoint reachableEndpoint =
                new ContainerReachableEndpoint(config, dockerHostResolver, embeddedDnsServer, null, 4566);
        ContainerLauncher launcherWithRealStreamer = new ContainerLauncher(
                new ContainerBuilder(config, dockerHostResolver, embeddedDnsServer),
                lifecycleManager,
                streamingDockerClient,
                dockerHttp,
                new ContainerLogStreamer(streamingDockerClient, new CloudWatchLogsContainerLogSink(cloudWatchLogs)),
                imageResolver, runtimeApiServerFactory, dockerHostResolver, config, regionResolver,
                ecrRegistryManager,
                mock(LambdaLayerService.class),
                new LaunchedContainerAwsEnv(reachableEndpoint),
                executionRoleCredentials, ec2Service, efsService, mock(DockerExitEvents.class));

        stubExtensionDiscovery("otel-collector");
        // Feed a real stdout frame through whatever callback the launcher hands to execStartCmd.
        stubExecStartEmittingFrame("extension started on :8080\n");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("observability-fn");
        fn.setPackageType("Image");
        fn.setFunctionArn("arn:aws:lambda:us-east-1:555555555555:function:observability-fn");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcherWithRealStreamer.launch(fn);

        // The frame became a CloudWatch log event in the function owner's log group even though
        // the launcher is not running inside an HTTP request scope.
        ArgumentCaptor<List<Map<String, Object>>> events = ArgumentCaptor.forClass(List.class);
        verify(cloudWatchLogs, atLeastOnce()).putLogEventsForAccount(
                eq("555555555555"), eq("/aws/lambda/observability-fn"), anyString(),
                events.capture(), anyString());
        assertTrue(events.getAllValues().stream()
                        .flatMap(List::stream)
                        .anyMatch(e -> "extension started on :8080".equals(e.get("message"))),
                "extension stdout must be forwarded to the function's CloudWatch log group");
    }

    /**
     * The log group and stream must exist before extensions are launched: they can log immediately,
     * and putLogEvents against a missing stream is swallowed at debug level — silently losing
     * exactly the early startup output this forwarding exists to capture.
     */
    @Test
    void launchFunction_createsLogGroupBeforeLaunchingExtensions() throws Exception {
        stubExtensionDiscovery("lambda-adapter");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("ordering-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        InOrder inOrder = inOrder(logStreamer, dockerClient);
        inOrder.verify(logStreamer).ensureLogGroupAndStreamForAccount(
                eq("000000000000"), eq("/aws/lambda/ordering-fn"), anyString(), anyString());
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
    }

    /**
     * The init-readiness barrier abanna asked for on PR #1773: extension processes are started as
     * detached execs, so without waiting the caller could enqueue the first invocation before an
     * extension was ready for it and the adapter would silently miss that invoke. The launch must
     * arm the barrier with the discovered binary count *before* starting any exec (so a
     * fast-starting extension can't become ready before there is a latch to count it down), and
     * must not return until the extensions are init-ready.
     */
    @Test
    void launchFunction_waitsForExtensionsToBecomeReadyBeforeReturning() throws Exception {
        stubExtensionDiscovery("lambda-adapter", "otel-collector");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("barrier-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        // Readiness is delayed: awaitExtensionsReady only reports success once the launching thread
        // has been seen held up on it, standing in for extension processes that take a moment to
        // start up and poll for their first event. A launch that returned without waiting reaches
        // the assertion below with readiness still outstanding.
        Thread launching = Thread.currentThread();
        AtomicBoolean readinessComplete = new AtomicBoolean(false);
        when(runtimeApiServer.awaitExtensionsReady(anyLong())).thenAnswer(inv -> {
            CountDownLatch launchHeldUp = new CountDownLatch(1);
            Thread watcher = new Thread(() -> {
                ThreadStates.awaitParkedOrDone(launching);
                launchHeldUp.countDown();
            });
            watcher.setDaemon(true);
            watcher.start();
            assertTrue(launchHeldUp.await(10, TimeUnit.SECONDS), "launch was never seen waiting on readiness");
            readinessComplete.set(true);
            return true;
        });

        launcher.launch(fn);

        assertTrue(readinessComplete.get(),
                "launch() must not return before the extensions are init-ready");

        // The barrier is armed with the number of binaries actually discovered, and armed before
        // any extension process is started.
        verify(runtimeApiServer).expectExtensions(2);
        InOrder inOrder = inOrder(runtimeApiServer, dockerClient);
        inOrder.verify(runtimeApiServer).expectExtensions(2);
        inOrder.verify(dockerClient, atLeastOnce()).execCreateCmd("container-123");
        inOrder.verify(runtimeApiServer).awaitExtensionsReady(anyLong());
    }

    /**
     * A slow or crashed extension must degrade to "invocations run without it", not fail the whole
     * function launch — the same outcome as before the barrier existed.
     */
    @Test
    void launchFunction_extensionReadinessTimeout_doesNotFailLaunch() throws Exception {
        stubExtensionDiscovery("never-registers");

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("timeout-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        when(runtimeApiServer.awaitExtensionsReady(anyLong())).thenReturn(false);

        ContainerHandle handle = launcher.launch(fn);

        assertNotNull(handle, "a readiness timeout must not fail the launch");
        assertEquals("container-123", handle.getContainerId());
    }

    /**
     * The common case — no /opt/extensions directory — must not wait at all: the barrier is armed
     * with zero and the launch proceeds immediately.
     */
    @Test
    void launchFunction_noExtensions_armsBarrierWithZeroAndDoesNotBlock() throws Exception {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenThrow(new NotFoundException("no such directory"));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        verify(runtimeApiServer).expectExtensions(0);
    }

    @Test
    void launchFunction_noExtensionsDirectory_doesNotFailLaunch() throws Exception {
        CopyArchiveFromContainerCmd copyCmd = mock(CopyArchiveFromContainerCmd.class);
        when(copyCmd.exec()).thenThrow(new NotFoundException("no such directory"));
        when(dockerClient.copyArchiveFromContainerCmd("container-123", "/opt/extensions"))
                .thenReturn(copyCmd);

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("no-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        // The discovery probe still runs (best-effort), but nothing beyond it — no extension
        // binary path is ever execed since the directory doesn't exist.
        verify(dockerClient, never()).execCreateCmd("container-123");
    }

    @Test
    void launchFunction_extensionDiscovery_filtersNonExecutableAndNestedEntries() throws Exception {
        LinkedHashMap<String, Boolean> entries = new LinkedHashMap<>();
        entries.put("lambda-adapter", true);           // direct child, executable: launched
        entries.put("README.md", false);                // direct child, not executable: skipped
        entries.put("nested/inner-binary", true);        // nested (not a direct child): skipped
        List<ExecCreateCmd> launchCmds = stubExtensionDiscoveryFromTar(tarOfRaw(entries));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("mixed-extensions-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        assertEquals(List.of("/opt/extensions/lambda-adapter"), capturedLaunchPaths(launchCmds),
                "only the direct, executable entry should be launched");
    }

    @Test
    void launchFunction_multipleExtensionBinaries_allDiscoveredAndLaunched() throws Exception {
        List<ExecCreateCmd> launchCmds = stubExtensionDiscoveryFromTar(tarOf("lambda-adapter", "otel-collector"));

        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("multi-extension-fn");
        fn.setPackageType("Image");
        fn.setImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/repo:latest");

        launcher.launch(fn);

        assertEquals(List.of("/opt/extensions/lambda-adapter", "/opt/extensions/otel-collector"),
                capturedLaunchPaths(launchCmds));
    }
    private static void withLoweredCodeVolumeThreshold(ThrowingRunnable action) throws Exception {
        long original = ContainerLauncher.CODE_VOLUME_MIN_BYTES;
        try {
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = 4 * 1024;
            action.run();
        } finally {
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = original;
        }
    }

    @FunctionalInterface
    private interface ThrowingRunnable {
        void run() throws Exception;
    }
}
