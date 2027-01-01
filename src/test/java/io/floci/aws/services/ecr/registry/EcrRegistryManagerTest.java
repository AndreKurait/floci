package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.DockerClientException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerMount;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import com.github.dockerjava.api.model.ContainerPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.ContainerPresence;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.HostBlindPortAllocator;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.StateDirectories;
import io.floci.aws.testing.ManualClock;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerDetector;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.bouncycastle.crypto.generators.OpenBSDBCrypt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link EcrRegistryManager} startup behavior. Uses a real
 * {@link PortAllocator} that skips the host probe ({@link HostBlindPortAllocator}) and a mocked Docker layer so the
 * failure path can be exercised without a Docker daemon or free host ports.
 */
@ResourceLock(ParallelLocks.PORTS)
class EcrRegistryManagerTest {

    private static final int BASE_PORT = 6100;
    private static final int MAX_PORT = 6101; // pool of exactly two ports
    private static final String REGISTRY_NAME = "floci-aws-test-ecr-registry";
    private static final String REGISTRY_VOLUME = "floci-aws-ecr-registry-data";
    private static final String AWS_ECR_IMAGE = "123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1";

    private PortAllocator portAllocator;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerLogStreamer logStreamer;
    private ContainerDetector containerDetector;
    private CurrentContainerNetworkResolver currentContainerNetworkResolver;
    private EmulatorConfig config;
    private EmulatorConfig.DockerConfig docker;
    private EmulatorConfig.EcrServiceConfig ecr;
    private EmulatorConfig.StorageConfig storage;
    private ContainerBuilder containerBuilder;
    private ContainerBuilder.Builder builder;
    private DockerClient dockerClient;
    private InspectImageCmd inspectImage;
    private RegionResolver regionResolver;
    private BackendNetworks backendNetworks;
    private CopyArchiveToContainerCmd copyArchive;
    /** The settings a registry this Floci set up authenticates with. */
    private static final String[] AUTHENTICATING_ENV = {
            "REGISTRY_AUTH=htpasswd", "REGISTRY_AUTH_HTPASSWD_PATH=/auth/htpasswd"};
    private EcrRegistryManager manager;
    /** Whether the running registry still answers this Floci's credential, for {@link RegistryHttpClient#ready()}. */
    private boolean takesTheCredential = true;
    private static final String BACKEND_NETWORK = "floci-aws-test-backend-ecr";

    @BeforeEach
    void setUp() {
        portAllocator = new HostBlindPortAllocator();

        containerBuilder = Mockito.mock(ContainerBuilder.class);
        builder = Mockito.mock(ContainerBuilder.Builder.class, Mockito.RETURNS_SELF);
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        when(containerBuilder.resolveImage(anyString())).thenAnswer(inv -> inv.getArgument(0));
        // Echoes its input, so a test sees which network the manager asked to resolve.
        when(containerBuilder.resolveDockerNetwork(any())).thenAnswer(inv -> inv.<Optional<String>>getArgument(0).map(n -> "resolved:" + n));
        when(builder.build()).thenReturn(new ContainerSpec("test-image"));

        lifecycleManager = Mockito.mock(ContainerLifecycleManager.class);
        when(lifecycleManager.findByName(anyString())).thenReturn(Optional.empty());
        when(lifecycleManager.presenceOf(anyString())).thenReturn(ContainerPresence.RUNNING);
        dockerClient = Mockito.mock(DockerClient.class);
        inspectImage = Mockito.mock(InspectImageCmd.class);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImage);
        Mockito.doThrow(new NotFoundException("No such image")).when(inspectImage).exec();
        registryRunsInit(true);
        copyArchive = Mockito.mock(CopyArchiveToContainerCmd.class, Mockito.RETURNS_SELF);
        when(dockerClient.copyArchiveToContainerCmd(anyString())).thenReturn(copyArchive);
        when(lifecycleManager.stop(anyString(), anyInt())).thenReturn(true);

        logStreamer = Mockito.mock(ContainerLogStreamer.class);
        when(logStreamer.generateLogStreamName(anyString())).thenReturn("registry-log-stream");
        containerDetector = Mockito.mock(ContainerDetector.class);
        currentContainerNetworkResolver = Mockito.mock(CurrentContainerNetworkResolver.class);
        regionResolver = Mockito.spy(new RegionResolver("us-east-1", "000000000000"));

        config = Mockito.mock(EmulatorConfig.class);
        ecr = Mockito.mock(EmulatorConfig.EcrServiceConfig.class);
        docker = Mockito.mock(EmulatorConfig.DockerConfig.class);
        storage = Mockito.mock(EmulatorConfig.StorageConfig.class);
        when(config.services()).thenReturn(Mockito.mock(EmulatorConfig.ServicesConfig.class));
        when(config.services().ecr()).thenReturn(ecr);
        when(config.services().iam()).thenReturn(Mockito.mock(EmulatorConfig.IamServiceConfig.class));
        when(config.port()).thenReturn(4566);
        when(config.docker()).thenReturn(docker);
        when(config.storage()).thenReturn(storage);
        when(docker.resourceNamespace()).thenReturn(Optional.empty());
        // Empty host-persistent-path selects named-volume mode (no host bind-mount logic).
        when(storage.hostPersistentPath()).thenReturn("");
        when(storage.mode()).thenReturn("persistent");
        when(ecr.registryContainerName()).thenReturn(REGISTRY_NAME);
        when(ecr.registryImage()).thenReturn("registry:2");
        when(ecr.registryBasePort()).thenReturn(BASE_PORT);
        when(ecr.registryMaxPort()).thenReturn(MAX_PORT);
        when(ecr.dockerNetwork()).thenReturn(Optional.empty());
        when(ecr.preferLocalImages()).thenReturn(true);
        when(ecr.enabled()).thenReturn(true);

        // ECR's backend network, or the network the key names; its port is exposed only on it when Floci runs in a
        // container, as BackendNetworks decides.
        backendNetworks = Mockito.mock(BackendNetworks.class);
        when(backendNetworks.networkName("ecr")).thenReturn(BACKEND_NETWORK);
        // No global network is pinned here: the service's own key is the only pin.
        when(backendNetworks.pinnedNetwork(any())).thenAnswer(inv -> inv.getArgument(0));
        when(backendNetworks.network(eq("ecr"), any())).thenAnswer(
                inv -> inv.<Optional<String>>getArgument(1).orElse(BACKEND_NETWORK));
        when(backendNetworks.exposesOnlyToItsNetwork()).thenAnswer(inv -> containerDetector.isRunningInContainer());
        manager = Mockito.spy(new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, currentContainerNetworkResolver, portAllocator, config, regionResolver,
                backendNetworks));
        Mockito.doAnswer(invocation -> {
            RegistryHttpClient client = Mockito.spy((RegistryHttpClient) invocation.callRealMethod());
            Mockito.doReturn(true).when(client).ready(any(Duration.class));
            Mockito.doAnswer(asked -> takesTheCredential).when(client).ready();
            return client;
        }).when(manager).httpClient();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void startupWaitsForRegistryWithoutReconciliation(boolean adopt) throws Exception {
        configureStartup(adopt);
        RegistryHttpClient registry = Mockito.mock(RegistryHttpClient.class);
        Mockito.doReturn(registry).when(manager).httpClient();
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch ready = new CountDownLatch(1);
        AtomicInteger probes = new AtomicInteger();
        when(registry.ready(any(Duration.class))).thenAnswer(invocation -> {
            if (probes.getAndIncrement() == 0) {
                return false;
            }
            waiting.countDown();
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            return true;
        });
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> startup = executor.submit(manager::ensureStarted);
            try {
                assertTrue(waiting.await(2, TimeUnit.SECONDS),
                        "Startup must keep checking an unready registry even without a reconciliation hook");
                assertFalse(startup.isDone());
                assertFalse(manager.isStarted(), "An unready registry must not be published as started");
                ready.countDown();
                startup.get(2, TimeUnit.SECONDS);
                assertTrue(manager.isStarted());
            } finally {
                ready.countDown();
                startup.cancel(true);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void readinessTimeoutCanRecoverTheSameContainer(boolean adopt) {
        configureStartup(adopt);
        RegistryHttpClient registry = Mockito.mock(RegistryHttpClient.class);
        Mockito.doReturn(registry).when(manager).httpClient();
        when(registry.ready(any(Duration.class))).thenAnswer(invocation -> {
            Duration timeout = invocation.getArgument(0);
            assertTrue(timeout.isPositive() && timeout.compareTo(Duration.ofSeconds(1)) <= 0);
            return false;
        });

        RuntimeException error = assertThrows(RuntimeException.class, manager::ensureStarted);
        assertTrue(error.getMessage().contains("did not become ready within 10 seconds"));
        assertFalse(manager.isStarted());

        configureStartup(true);
        when(registry.ready(any(Duration.class))).thenReturn(true);
        manager.ensureStarted();
        assertTrue(manager.isStarted());
        verify(lifecycleManager, times(adopt ? 0 : 1)).createAndStart(any(), any(Consumer.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptedStartupPreservesCancellationAndOwnedCleanup(boolean adopt) {
        configureStartup(adopt);
        RegistryHttpClient registry = Mockito.mock(RegistryHttpClient.class);
        Mockito.doReturn(registry).when(manager).httpClient();
        when(registry.ready(any(Duration.class))).thenAnswer(invocation -> {
            Thread.currentThread().interrupt();
            return false;
        });

        try {
            RuntimeException error = assertThrows(RuntimeException.class, manager::ensureStarted);
            assertTrue(error.getMessage().contains("Interrupted while waiting"));
            assertTrue(Thread.currentThread().isInterrupted());
            assertFalse(manager.isStarted());
        } finally {
            Thread.interrupted();
        }
        manager.shutdown();
        verify(lifecycleManager).stopAndRemove(eq("startup-registry"), any());
    }

    private void configureStartup(boolean adopt) {
        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager.ContainerInfo("startup-registry", Map.of());
        if (adopt) {
            Container container = Mockito.mock(Container.class);
            when(container.getId()).thenReturn(info.containerId());
            when(container.getPorts()).thenReturn(new ContainerPort[] {
                    new ContainerPort().withPrivatePort(5000).withPublicPort(BASE_PORT)
                            .withType("tcp").withIp("127.0.0.1")});
            when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(container));
            when(lifecycleManager.adopt(info.containerId(), List.of(5000), Optional.of(BACKEND_NETWORK))).thenReturn(info);
        } else {
            when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(info);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ensureStartedWaitsForRegistryHttpWhenStartingOrAdopting(boolean adopt) {
        ContainerLifecycleManager.ContainerInfo info =
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of());
        if (adopt) {
            Container existing = Mockito.mock(Container.class);
            when(existing.getId()).thenReturn("container-id");
            when(existing.getPorts()).thenReturn(new ContainerPort[] {
                    new ContainerPort().withIp("127.0.0.1").withPrivatePort(5000).withPublicPort(BASE_PORT)
            });
            when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
            when(lifecycleManager.adopt("container-id", List.of(5000), Optional.of(BACKEND_NETWORK))).thenReturn(info);
        } else {
            when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(info);
        }

        RegistryHttpClient client = registryClient();
        manager.ensureStarted();

        verify(client).ready(any(Duration.class));
        manager.ensureStarted();
        verify(client).ready(any(Duration.class));
    }

    @Test
    void ensureStartedRetriesReadinessAfterHealthCheckFails() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        RegistryHttpClient client = registryClient();
        when(client.ready(any(Duration.class)))
                .thenThrow(new IllegalStateException("Registry is not healthy"))
                .thenReturn(true);

        assertFalse(manager.tryEnsureStarted());
        assertTrue(manager.tryEnsureStarted());

        verify(client, times(2)).ready(any(Duration.class));
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void ensureStartedReconcilesOnlyAfterHttpReadiness() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        List<String> events = new ArrayList<>();
        RegistryHttpClient client = Mockito.mock(RegistryHttpClient.class);
        when(client.baseUrl()).thenReturn("http://localhost:" + BASE_PORT);
        when(client.catalogStrict()).thenAnswer(invocation -> {
            events.add("catalog");
            return List.of("repository");
        });
        Mockito.doReturn(client).when(manager).httpClient();
        when(client.ready(any(Duration.class))).thenAnswer(invocation -> {
            events.add("healthy");
            return true;
        });
        manager.setReconcileHook(repositories -> {
            assertEquals(List.of("repository"), repositories);
            events.add("reconciled");
        });

        manager.ensureStarted();

        assertEquals(List.of("healthy", "catalog", "reconciled"), events);
    }

    @Test
    void aCatalogTheRegistryFailedToGiveIsReadAgainRatherThanTakenAsEmpty() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        RegistryHttpClient client = registryClient();
        when(client.catalogStrict())
                .thenThrow(new IOException("Registry catalog returned 500"))
                .thenReturn(List.of("legacy/service"));
        List<List<String>> reconciled = new ArrayList<>();
        manager.setReconcileHook(reconciled::add);

        manager.ensureStarted();

        assertFalse(manager.isCatalogReconciled());
        assertTrue(reconciled.isEmpty());

        manager.ensureCatalogReconciled();
        manager.ensureCatalogReconciled();

        assertTrue(manager.isCatalogReconciled());
        assertEquals(List.of(List.of("legacy/service")), reconciled);
        verify(client, times(2)).catalogStrict();
    }

    @Test
    void aFailedCatalogRetryWaitsBeforeTheNextRead() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        ManualClock clock = new ManualClock(Instant.parse("2026-11-21T00:00:00Z"));
        manager.setClock(clock);
        RegistryHttpClient client = registryClient();
        when(client.catalogStrict()).thenThrow(new IOException("Registry catalog returned 500"));
        manager.setReconcileHook(repositories -> { });

        manager.ensureStarted();
        manager.ensureCatalogReconciled();
        clock.advance(Duration.ofMillis(EcrRegistryManager.RECONCILE_RETRY_MILLIS - 1));
        manager.ensureCatalogReconciled();

        verify(client, times(2)).catalogStrict();

        clock.advance(Duration.ofMillis(1));
        manager.ensureCatalogReconciled();

        verify(client, times(3)).catalogStrict();
        assertFalse(manager.isCatalogReconciled());
    }

    @Test
    void aCatalogRetryWaitsForTheRegistryToStart() throws Exception {
        RegistryHttpClient client = registryClient();
        manager.setReconcileHook(repositories -> { });

        manager.ensureCatalogReconciled();

        verify(client, never()).catalogStrict();
        assertFalse(manager.isCatalogReconciled());
    }

    @Test
    void aRecoveredRegistryHasItsCatalogReadAgain() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("first-container", Map.of()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("second-container", Map.of()));
        RegistryHttpClient client = registryClient();
        when(client.catalogStrict()).thenReturn(List.of()).thenReturn(List.of("restored/service"));
        List<List<String>> reconciled = new ArrayList<>();
        manager.setReconcileHook(reconciled::add);

        manager.ensureStarted();
        when(lifecycleManager.presenceOf("first-container")).thenReturn(ContainerPresence.ABSENT);
        manager.ensureStarted();

        assertTrue(manager.isCatalogReconciled());
        assertEquals(List.of(List.of(), List.of("restored/service")), reconciled);
    }

    /** A registry client the manager uses in place of HTTP, answering the health check at once. */
    private RegistryHttpClient registryClient() {
        RegistryHttpClient client = Mockito.mock(RegistryHttpClient.class);
        when(client.ready(any(Duration.class))).thenReturn(true);
        when(client.baseUrl()).thenReturn("http://localhost:" + BASE_PORT);
        Mockito.doReturn(client).when(manager).httpClient();
        return client;
    }

    @Test
    void ensureStartedLabelsContainerWithResourceIdentity() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(builder).withLabels(Map.of(
                "io.floci", "aws",
                "io.floci.service", "ecr",
                "io.floci.account", "000000000000",
                "io.floci.region", "us-east-1",
                "io.floci.owner", "4566",
                BackendNetworks.MEMBER_LABEL, "ecr"));
    }

    @Test
    void ensureStartedDoesNotBlockWhenAlreadyRunning() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(lifecycleManager.presenceOf("container-id")).thenReturn(ContainerPresence.RUNNING);
        manager.ensureStarted();
        assertTrue(manager.isStarted());

        CountDownLatch lockAcquired = new CountDownLatch(1);
        CountDownLatch finishLock = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            synchronized (manager) {
                lockAcquired.countDown();
                try {
                    finishLock.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
        });
        holder.start();
        assertTrue(lockAcquired.await(2, TimeUnit.SECONDS));

        try {
            CompletableFuture<Void> call = CompletableFuture.runAsync(() -> manager.ensureStarted());
            call.get(2, TimeUnit.SECONDS);
        } finally {
            finishLock.countDown();
            holder.join();
        }
    }

    @Test
    void ensureStartedBindsTheBackingRegistryToLoopbackOnly() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(builder).withLoopbackPortBinding(eq(5000), anyInt());
    }

    /**
     * Only Floci dials the registry, so it joins ECR's backend network, never the network workloads share: natively
     * with the loopback publish Floci reaches it through.
     */
    @Test
    void theRegistryJoinsEcrsBackendNetworkAsItsMember() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(backendNetworks).network("ecr", Optional.empty());
        verify(builder).withNetworkMode(BACKEND_NETWORK);
        verify(builder, never()).withDockerNetwork(any());
        verify(builder).withLoopbackPortBinding(eq(5000), anyInt());
    }

    /** With Floci in a container, the registry publishes no port: Floci reaches it at its address on the network. */
    @Test
    void insideDockerTheRegistryPublishesNoPort() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(new ContainerLifecycleManager.ContainerInfo(
                "container-id", Map.of(5000, new ContainerLifecycleManager.EndpointInfo("172.30.0.2", 5000))));

        manager.ensureStarted();

        verify(builder).withNetworkMode(BACKEND_NETWORK);
        verify(builder).withExposedPort(5000);
        verify(builder, never()).withLoopbackPortBinding(anyInt(), anyInt());
        assertEquals("http://172.30.0.2:5000", manager.httpClient().baseUrl());
    }

    /** {@code floci.services.ecr.docker-network} still places the registry, as an operator's override. */
    @Test
    void theKeyPlacesTheRegistryOnTheNetworkItNames() {
        when(ecr.dockerNetwork()).thenReturn(Optional.of("net-b"));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(backendNetworks).network("ecr", Optional.of("net-b"));
        verify(builder).withNetworkMode("net-b");
    }

    @Test
    void ensureStarted_releasesPortWhenDockerStartFails_soPoolIsNotExhausted() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("Cannot connect to the Docker daemon"));

        // Far more attempts than the two-port pool. Every attempt must surface the
        // real Docker failure. If the reserved port were leaked on failure, the pool
        // would exhaust after two attempts and later calls would instead fail with
        // "No free port available" — the symptom this test guards against.
        for (int attempt = 0; attempt < 6; attempt++) {
            RuntimeException ex = assertThrows(RuntimeException.class, manager::ensureStarted);
            assertTrue(ex.getMessage().contains("Failed to start ECR backing registry container"),
                    "attempt " + attempt + " should surface the Docker failure, got: " + ex.getMessage());
            assertFalse(ex.getMessage().contains("No free port available"),
                    "port pool leaked on attempt " + attempt + ": " + ex.getMessage());
        }
        // Only a host-port collision moves on to the next port; any other failure is not retried.
        verify(lifecycleManager, times(6)).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void ensureStarted_triesTheNextPortWhenDockerReportsTheChosenPortInUse() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("Bind for 127.0.0.1:6100 failed: port is already allocated"))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        assertEquals(MAX_PORT, manager.effectivePort());
        verify(builder).withLoopbackPortBinding(5000, BASE_PORT);
        verify(builder).withLoopbackPortBinding(5000, MAX_PORT);
        assertEquals(BASE_PORT, portAllocator.allocate(BASE_PORT, MAX_PORT), "the refused port must be released");
    }

    @Test
    void ensureStarted_namesTheRefusedPortsWhenEveryPortInTheRangeIsInUse() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("listen tcp4 127.0.0.1:6100: bind: address already in use"));

        RuntimeException ex = assertThrows(RuntimeException.class, manager::ensureStarted);

        assertTrue(ex.getMessage().contains("[6100, 6101]") && ex.getMessage().contains("6100-6101"),
                ex.getMessage());
        verify(lifecycleManager, times(2)).createAndStart(any(), any(Consumer.class));
        assertFalse(manager.isStarted());
        assertEquals(BASE_PORT, portAllocator.allocate(BASE_PORT, MAX_PORT), "refused ports must be released");
        assertEquals(MAX_PORT, portAllocator.allocate(BASE_PORT, MAX_PORT), "refused ports must be released");
    }

    @Test
    void tryEnsureStarted_reportsFailureInsteadOfThrowingWhenDockerIsUnreachable() {
        // Floci running inside Docker without a mounted daemon socket. The control plane
        // must keep working, so the failure is reported rather than propagated.
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("Cannot connect to the Docker daemon"));

        for (int attempt = 0; attempt < 6; attempt++) {
            assertFalse(manager.tryEnsureStarted(), "attempt " + attempt + " should report unavailable");
        }
        assertFalse(manager.isStarted());
        assertEquals("no Docker daemon is reachable from Floci", manager.unavailableReason());
    }

    @Test
    void tryEnsureStarted_namesTheImageAndTheCauseWhenDockerAnswersButTheRegistryDoesNotStart() {
        when(lifecycleManager.isDockerReachable()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("dial tcp: connect: network is unreachable"));

        assertFalse(manager.tryEnsureStarted());

        assertEquals("Failed to start ECR backing registry container from image registry:2: "
                + "dial tcp: connect: network is unreachable", manager.unavailableReason());
    }

    @Test
    void tryEnsureStarted_ecrDisabled_reportsUnavailableWithoutCreatingTheContainer() {
        when(ecr.enabled()).thenReturn(false);

        assertFalse(manager.tryEnsureStarted());

        assertFalse(manager.isStarted());
        verify(lifecycleManager, never()).findByName(anyString());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void ensureStarted_ecrDisabled_refusesWithoutCreatingTheContainer() {
        when(ecr.enabled()).thenReturn(false);

        assertThrows(IllegalStateException.class, () -> manager.ensureStarted());

        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_ecrDisabled_returnsAwsEcrUriUnchangedWithoutStartingRegistry() {
        when(ecr.enabled()).thenReturn(false);

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals(AWS_ECR_IMAGE, rewritten);
        verify(lifecycleManager, never()).findByName(anyString());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void tryEnsureStarted_reportsSuccessOnceTheRegistryStarts() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        assertTrue(manager.tryEnsureStarted());
        assertTrue(manager.isStarted());
    }

    @Test
    void tryEnsureStarted_recreatesRegistryWhenStartedContainerDisappears() throws Exception {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("first-container", Map.of()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("second-container", Map.of()));
        Closeable firstLogStream = Mockito.mock(Closeable.class);
        Closeable secondLogStream = Mockito.mock(Closeable.class);
        when(logStreamer.attachPolled(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(firstLogStream, secondLogStream);

        assertTrue(manager.tryEnsureStarted());
        when(lifecycleManager.presenceOf("first-container")).thenReturn(ContainerPresence.ABSENT);

        assertTrue(manager.tryEnsureStarted());

        verify(lifecycleManager, Mockito.times(2)).createAndStart(any(), any(Consumer.class));
        verify(builder, Mockito.times(2)).withLoopbackPortBinding(5000, BASE_PORT);
        verify(firstLogStream).close();
    }

    @Test
    void ensureStarted_restartsStoppedRegistryByAdoptingIt() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();

        // Floci in a container with no configured network: the registry was created on ECR's backend network, where
        // it publishes no port.
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("container-id");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {new ContainerPort().withPrivatePort(5000)});
        when(existing.getNetworkSettings()).thenReturn(
                new ContainerNetworkSettings().withNetworks(Map.of(BACKEND_NETWORK, new ContainerNetwork())));
        when(lifecycleManager.presenceOf("container-id")).thenReturn(ContainerPresence.STOPPED);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.adopt("container-id", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).adopt("container-id", List.of(5000), Optional.of(BACKEND_NETWORK));
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
        assertTrue(manager.isStarted());
    }

    @Test
    void ensureStartedCreatesTheRegistryWithAnInit() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(builder).withInit();
    }

    @Test
    void ensureStarted_recreatesARunningRegistryThatHasNoInit() {
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("old-id");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withIp("127.0.0.1").withPrivatePort(5000).withPublicPort(BASE_PORT)
        });
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        registryRunsInit(false);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).stopAndRemove("old-id", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(builder).withInit();
        assertTrue(manager.isStarted());
    }

    private void registryRunsInit(boolean init) {
        InspectContainerCmd inspectContainer = Mockito.mock(InspectContainerCmd.class);
        InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainer);
        when(inspectContainer.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(new HostConfig().withInit(init));
        when(response.getConfig()).thenReturn(new ContainerConfig().withEnv(AUTHENTICATING_ENV));
    }

    @Test
    void ensureStarted_doesNotReplaceRegistryWhenContainerPresenceIsUnknown() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();
        when(lifecycleManager.presenceOf("container-id")).thenReturn(ContainerPresence.UNKNOWN);

        manager.ensureStarted();

        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
        verify(lifecycleManager).findByName(REGISTRY_NAME);
        assertTrue(manager.isStarted());
    }

    @Test
    void httpClient_usesRegistryContainerDnsWhenRunningInsideDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);

        assertEquals("http://" + REGISTRY_NAME + ":5000", manager.httpClient().baseUrl());
    }

    @Test
    void httpClient_usesTheStartedRegistrysAddressInsideDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(containerAt("container-id", "172.18.0.3"));

        manager.ensureStarted();

        assertEquals("http://172.18.0.3:5000", manager.httpClient().baseUrl());
    }

    @Test
    void httpClient_followsTheRegistryWhenDeletingTheLastRepositoryReplacesIt() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                containerAt("old-container", "172.18.0.3"), containerAt("new-container", "172.18.0.9"));
        manager.ensureStarted();

        manager.pruneStorage();
        assertEquals("http://" + REGISTRY_NAME + ":5000", manager.httpClient().baseUrl());

        manager.ensureStarted();
        assertEquals("http://172.18.0.9:5000", manager.httpClient().baseUrl());
    }

    @Test
    void httpClient_forgetsTheAddressOfARegistryThatDisappeared() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                containerAt("old-container", "172.18.0.3"), containerAt("new-container", "172.18.0.9"));
        manager.ensureStarted();
        when(lifecycleManager.presenceOf("old-container")).thenReturn(ContainerPresence.ABSENT);

        manager.ensureStarted();

        assertEquals("http://172.18.0.9:5000", manager.httpClient().baseUrl());
    }

    @Test
    void httpClient_isOneClientWhoseConnectionsAreReusedWhileTheEndpointStaysTheSame() {
        // Every call building its own java.net.http.HttpClient left one idle keep-alive connection per call: dozens
        // within a second of a push, which exhausted a bounded relay in front of the registry.
        List<RegistryHttpClient> real = recordRealClients();

        manager.httpClient();
        manager.httpClient();
        manager.httpClient();

        assertEquals(3, real.size());
        assertSame(real.get(0), real.get(1));
        assertSame(real.get(0), real.get(2));
    }

    @Test
    void httpClient_isANewClientOnlyWhenTheRegistryEndpointChanges() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                containerAt("old-container", "172.18.0.3"), containerAt("new-container", "172.18.0.9"));
        List<RegistryHttpClient> real = recordRealClients();
        manager.ensureStarted();
        manager.httpClient();
        RegistryHttpClient old = real.get(real.size() - 1);
        manager.httpClient();
        assertSame(old, real.get(real.size() - 1));

        manager.pruneStorage();
        manager.ensureStarted();
        manager.httpClient();
        RegistryHttpClient replaced = real.get(real.size() - 1);

        assertNotSame(old, replaced);
        assertEquals("http://172.18.0.9:5000", replaced.baseUrl());
        manager.httpClient();
        assertSame(replaced, real.get(real.size() - 1));
    }

    @Test
    void httpClient_isANewClientWhenTheRegistryIsReplacedAtTheSameAddress() {
        // A reused address (Docker's IPAM inside a container, the same localhost:port outside one) must not hand the
        // new registry a client whose pooled keep-alives still lead to the removed container.
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                containerAt("old-container", "172.18.0.3"), containerAt("new-container", "172.18.0.3"));
        List<RegistryHttpClient> real = recordRealClients();
        manager.ensureStarted();
        manager.httpClient();
        RegistryHttpClient old = real.get(real.size() - 1);

        manager.pruneStorage();
        manager.ensureStarted();
        manager.httpClient();
        RegistryHttpClient replaced = real.get(real.size() - 1);

        assertEquals(old.baseUrl(), replaced.baseUrl());
        assertNotSame(old, replaced);
        manager.httpClient();
        assertSame(replaced, real.get(real.size() - 1));
    }

    /** The clients the real httpClient() returns, behind setUp's ping-stubbed spy of each. */
    private List<RegistryHttpClient> recordRealClients() {
        List<RegistryHttpClient> real = new ArrayList<>();
        Mockito.doAnswer(invocation -> {
            RegistryHttpClient client = (RegistryHttpClient) invocation.callRealMethod();
            real.add(client);
            RegistryHttpClient spied = Mockito.spy(client);
            Mockito.doReturn(true).when(spied).ready(any(Duration.class));
            return spied;
        }).when(manager).httpClient();
        return real;
    }

    private static ContainerLifecycleManager.ContainerInfo containerAt(String containerId, String ip) {
        return new ContainerLifecycleManager.ContainerInfo(containerId,
                Map.of(5000, new ContainerLifecycleManager.EndpointInfo(ip, 5000)));
    }

    @Test
    void freshlyCreatedRegistryStreamsItsCompleteLog() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(logStreamer).attachPolled(eq("container-id"), eq("/aws/ecr/registry"), any(), eq("us-east-1"), eq("ecr:registry"));
        verify(logStreamer, never()).attachPolledFromNow(any(), any(), any(), any(), any());
    }

    @Test
    void adoptedRegistryStreamsOnlyNewLinesInsteadOfReplayingItsHistory() {
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("0123456789abcdef");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withIp("127.0.0.1").withPrivatePort(5000).withPublicPort(BASE_PORT + 1)
        });
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef",
                        Map.of(5000, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 5000)),
                        Map.of(5000, BASE_PORT + 1)));

        manager.ensureStarted();

        verify(logStreamer).attachPolledFromNow(eq("0123456789abcdef"), eq("/aws/ecr/registry"), any(), eq("us-east-1"), eq("ecr:registry"));
        verify(logStreamer, never()).attachPolled(any(), any(), any(), any(), any());
    }

    @Test
    void anAdoptedRegistryInsideDockerIsReachedAtItsNetworkAddressWithNoHostPort() {
        // In container mode the registry publishes nothing; httpClient() uses its address on the network.
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        Container existing = survivorOn(BACKEND_NETWORK, false);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef",
                        Map.of(5000, new ContainerLifecycleManager.EndpointInfo("172.17.0.5", 5000))));

        manager.ensureStarted();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        assertEquals("http://172.17.0.5:5000", manager.httpClient().baseUrl());
        assertEquals("http://000000000000.dkr.ecr.us-east-1.localhost:4566", manager.getProxyEndpoint());
    }

    @Test
    void adoptKeepsConfiguredPortWhenNoPublishedBindingExists() {
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("0123456789abcdef");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withIp("127.0.0.1").withPrivatePort(5000).withPublicPort(BASE_PORT)
        });
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        assertEquals(BASE_PORT, manager.effectivePort());
    }

    @Test
    void legacyPublicBackingRegistryIsRecreatedWithLoopbackBinding() {
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("0123456789abcdef");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withIp("0.0.0.0").withPrivatePort(5000).withPublicPort(BASE_PORT)
        });
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(existing));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(builder).withLoopbackPortBinding(eq(5000), anyInt());
    }

    /**
     * The registry authenticates every request with a password only this process holds: it is told so in its
     * environment, and its htpasswd entry, which holds only the password's bcrypt hash, is copied in before it starts.
     */
    @Test
    void theRegistryTakesOnlyACredentialThisProcessHolds() throws Exception {
        ArgumentCaptor<Consumer<String>> beforeStart = ArgumentCaptor.forClass(Consumer.class);
        when(lifecycleManager.createAndStart(any(), beforeStart.capture())).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        ArgumentCaptor<List<String>> env = ArgumentCaptor.forClass(List.class);
        verify(builder).withEnv(env.capture());
        assertTrue(env.getValue().containsAll(List.of("REGISTRY_AUTH=htpasswd",
                "REGISTRY_AUTH_HTPASSWD_PATH=/auth/htpasswd")), env.getValue().toString());
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        beforeStart.getValue().accept("container-id");
        verify(dockerClient).copyArchiveToContainerCmd("container-id");
        verify(copyArchive).withRemotePath("/");
        String entry = htpasswdCopied();
        String secret = secretOf(manager.httpClient().authorization().orElseThrow());
        assertTrue(entry.startsWith("floci:$2y$"), entry);
        assertFalse(entry.contains(secret), "the htpasswd entry holds the password itself");
        assertTrue(OpenBSDBCrypt.checkPassword(entry.substring("floci:".length()).strip(), secret.toCharArray()));
    }

    @Test
    void eachProcessMintsACredentialOfItsOwn() {
        EcrRegistryManager other = new EcrRegistryManager(containerBuilder, lifecycleManager, logStreamer,
                containerDetector, currentContainerNetworkResolver, portAllocator, config, regionResolver,
                backendNetworks);

        assertNotEquals(manager.httpClient().authorization(), other.httpClient().authorization());
    }

    /** A survivor's credential went with the process that minted it: it is given this one's before it is adopted. */
    @Test
    void aSurvivorIsGivenThisProcessesCredentialBeforeItIsAdopted() {
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        InOrder order = Mockito.inOrder(lifecycleManager, dockerClient);
        order.verify(lifecycleManager).stop(eq("0123456789abcdef"), anyInt());
        order.verify(dockerClient).copyArchiveToContainerCmd("0123456789abcdef");
        order.verify(lifecycleManager).adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK));
        assertTrue(manager.isStarted());
    }

    /** A survivor that cannot be given this process's credential is never used: no request would authenticate. */
    @Test
    void aSurvivorThatCannotBeGivenTheCredentialIsNotAdopted() {
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.stop(anyString(), anyInt())).thenReturn(false);

        assertThrows(RuntimeException.class, manager::ensureStarted);

        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
        assertFalse(manager.isStarted());
    }

    /** A survivor from before the registry authenticated is recreated with authentication, keeping its data. */
    @Test
    void aSurvivorThatDoesNotAuthenticateIsRecreated() {
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        InspectContainerCmd inspectContainer = Mockito.mock(InspectContainerCmd.class);
        InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainer);
        when(inspectContainer.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(new HostConfig().withInit(true));
        when(response.getConfig()).thenReturn(new ContainerConfig().withEnv(new String[] {"REGISTRY_HTTP_RELATIVEURLS=true"}));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(builder).withNamedVolume(anyString(), eq("/var/lib/registry"));
        assertTrue(manager.isStarted());
    }

    /**
     * A registry that takes the credential but also answers a request without it, as an image that ignores the
     * authentication settings would, ends the wait at once and is not used.
     */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRegistryThatAnswersWithoutTheCredentialIsNotUsed(boolean adopt) {
        configureStartup(adopt);
        RegistryHttpClient registry = Mockito.mock(RegistryHttpClient.class);
        Mockito.doReturn(registry).when(manager).httpClient();
        when(registry.ready(any(Duration.class))).thenThrow(new IllegalStateException("answers without its credential"));
        long started = System.nanoTime();

        assertThrows(RuntimeException.class, manager::ensureStarted);

        assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "the wait for it ends at once");
        assertFalse(manager.isStarted());
        verify(registry, times(1)).ready(any(Duration.class));
    }

    /** The htpasswd file of the tar copied into the registry, as text, after the directory it goes in. */
    private String htpasswdCopied() throws IOException {
        ArgumentCaptor<InputStream> tar = ArgumentCaptor.forClass(InputStream.class);
        verify(copyArchive).withTarInputStream(tar.capture());
        try (TarArchiveInputStream entries = new TarArchiveInputStream(tar.getValue())) {
            TarArchiveEntry directory = entries.getNextEntry();
            assertEquals("auth/", directory.getName());
            assertTrue(directory.isDirectory());
            TarArchiveEntry entry = entries.getNextEntry();
            assertEquals("auth/htpasswd", entry.getName());
            assertEquals(0444, entry.getMode() & 0777);
            return new String(entries.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /** The password in a Basic {@code Authorization} value. */
    private static String secretOf(String authorization) {
        String pair = new String(Base64.getDecoder().decode(authorization.substring("Basic ".length())),
                StandardCharsets.UTF_8);
        assertTrue(pair.startsWith("floci:"), pair);
        return pair.substring("floci:".length());
    }

    @Test
    void theRegistryVolumeIsEnsuredAsOwned() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).ensureOwnedVolume(anyString(), eq(Map.of()));
        verify(lifecycleManager, never()).ensureVolume(anyString());
    }

    @Test
    void aGivenVolumeIsMountedAsItIsAndNeverRemoved() {
        when(ecr.registryVolume()).thenReturn(Optional.of("shared-images"));
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();
        manager.pruneStorage();

        verify(builder).withNamedVolume("shared-images", "/var/lib/registry");
        verify(lifecycleManager, never()).ensureOwnedVolume(anyString(), any());
        verify(lifecycleManager).stopAndRemove("container-id", null);
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
    }

    @Test
    void noRepositoryIsTakenOverFromAGivenVolume() {
        when(ecr.registryVolume()).thenReturn(Optional.of("shared-images"));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        List<List<String>> takenOver = new ArrayList<>();
        manager.setReconcileHook(takenOver::add);

        manager.ensureStarted();

        assertEquals(List.of(List.of()), takenOver);
        assertTrue(manager.isCatalogReconciled(), "a name nobody created is unknown, not one that may still be read");
    }

    @ParameterizedTest
    @CsvSource({"shared-images,true", "floci-aws-ecr-registry-data,false"})
    void aSurvivorIsAdoptedOnlyWithTheGivenVolume(String mounted, boolean adopted) {
        when(ecr.registryVolume()).thenReturn(Optional.of("shared-images"));
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(survivor.getMounts()).thenReturn(List.of(
                new ContainerMount().withName(mounted).withDestination("/var/lib/registry")));
        labelVolume("floci-aws-ecr-registry-data", null);
        labelVolume("shared-images", "io.floci.owner=4567");
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt(anyString(), any(), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, times(adopted ? 1 : 0)).adopt(eq("0123456789abcdef"), any(), any());
        verify(lifecycleManager, times(adopted ? 0 : 1)).stopAndRemove("0123456789abcdef", null);
        verify(builder, times(adopted ? 0 : 1)).withNamedVolume("shared-images", "/var/lib/registry");
    }

    /**
     * Two Flocis with no resource namespace name the registry alike on one Docker. The labels are those of the
     * registry and of its data volume, which had an owner label first.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "io.floci.owner=4567, io.floci.owner=4567",
            "io.floci.owner=4567, none",
            "io.floci.service=ecr, io.floci.owner=4567",
            "none, io.floci.owner=4567"})
    void anotherFlocisRegistryIsLeftAsItIsAndFailsTheStart(String registry, String volume) {
        Container survivor = labelledSurvivor(registry, volume);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.isDockerReachable()).thenReturn(true);

        RuntimeException refused = assertThrows(RuntimeException.class, manager::ensureStarted);

        assertTrue(refused.getMessage().contains("floci.docker.resource-namespace"), refused.getMessage());
        assertFalse(manager.tryEnsureStarted());
        assertEquals(refused.getMessage(), manager.unavailableReason());
        manager.pruneStorage();
        verify(lifecycleManager, never()).stop(anyString(), anyInt());
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    /** Releases up to 1.6.0 gave the registry no label and its volume {@code floci=true} alone. */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "io.floci.owner=4566, io.floci.owner=4566",
            "io.floci.service=ecr, io.floci.owner=4566",
            "io.floci.service=ecr, floci_emulator=floci-aws",
            "none, floci=true",
            "none, none"})
    void aRegistryThatNamesNoOtherFlociIsAdopted(String registry, String volume) {
        Container survivor = labelledSurvivor(registry, volume);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        assertTrue(manager.isStarted());
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
    }

    @Test
    void aRegistryWhoseVolumeIsGoneIsAdopted() {
        Container survivor = labelledSurvivor(null, null);
        InspectVolumeCmd gone = Mockito.mock(InspectVolumeCmd.class);
        when(gone.exec()).thenThrow(new NotFoundException("no such volume"));
        when(dockerClient.inspectVolumeCmd("floci-aws-ecr-registry-data")).thenReturn(gone);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        assertTrue(manager.isStarted());
    }

    /** A registry on its named volume, each with the one label {@code key=value}, or with no labels at all. */
    private Container labelledSurvivor(String registry, String volume) {
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(survivor.getLabels()).thenReturn(label(registry));
        when(survivor.getMounts()).thenReturn(List.of(new ContainerMount().withName("floci-aws-ecr-registry-data")
                .withDestination("/var/lib/registry")));
        labelVolume("floci-aws-ecr-registry-data", volume);
        return survivor;
    }

    private void labelVolume(String name, String label) {
        InspectVolumeCmd inspect = Mockito.mock(InspectVolumeCmd.class);
        InspectVolumeResponse response = Mockito.mock(InspectVolumeResponse.class);
        when(response.getLabels()).thenReturn(label(label));
        when(inspect.exec()).thenReturn(response);
        when(dockerClient.inspectVolumeCmd(name)).thenReturn(inspect);
    }

    private static Map<String, String> label(String label) {
        return label == null ? null : Map.of(label.split("=")[0], label.split("=")[1]);
    }

    @Test
    void aRegistryVolumeThatIsNotThisFlocisIsNeverMounted() {
        doThrow(new IllegalStateException("held by a volume Floci did not create"))
                .when(lifecycleManager).ensureOwnedVolume(anyString(), any());

        assertThrows(RuntimeException.class, manager::ensureStarted);

        verify(builder, never()).withNamedVolume(anyString(), anyString());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        assertFalse(manager.isStarted());
    }

    /**
     * A registry an earlier Floci left on the network workloads share, Floci's own in a container: it is recreated on
     * ECR's backend network, on the same volume, and publishes no port there.
     */
    @Test
    void aSurvivorOnTheSharedNetworkIsRecreatedOnEcrsBackendNetworkKeepingItsVolume() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        Container survivor = survivorOn("floci_net", false);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(builder).withNetworkMode(BACKEND_NETWORK);
        verify(builder).withExposedPort(5000);
        verify(builder, never()).withLoopbackPortBinding(anyInt(), anyInt());
        verify(builder).withNamedVolume(anyString(), eq("/var/lib/registry"));
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
        assertTrue(manager.isStarted());
    }

    /** Natively too: a registry left on Docker's default bridge moves to ECR's backend network, keeping its publish. */
    @Test
    void aSurvivorOnTheDefaultBridgeIsRecreatedOnEcrsBackendNetworkWhenFlociRunsOnTheHost() {
        Container survivor = loopbackSurvivorOn("bridge");
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(builder).withNetworkMode(BACKEND_NETWORK);
        verify(builder).withLoopbackPortBinding(eq(5000), anyInt());
        assertTrue(manager.isStarted());
    }

    @Test
    void aSurvivorOnEcrsBackendNetworkIsAdopted() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        Container survivor = survivorOn(BACKEND_NETWORK, false);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of(BACKEND_NETWORK)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        assertTrue(manager.isStarted());
    }

    /**
     * A survivor still publishing its port, from Floci running natively or an earlier Floci, is recreated without the
     * publish once Floci runs in a container, even on the backend network: a start never adopts it as it is, and the
     * next start then adopts the recreated one rather than recreating it again.
     */
    @Test
    void aSurvivorThatPublishesItsPortIsRecreatedWithoutItInsideDocker() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(builder).withExposedPort(5000);
        verify(builder, never()).withLoopbackPortBinding(anyInt(), anyInt());
    }

    @Test
    void aSurvivorOnTheNetworkTheKeyNamesIsAdoptedWhenFlociRunsOnTheHost() {
        Container survivor = loopbackSurvivorOn("net-b");
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        when(ecr.dockerNetwork()).thenReturn(Optional.of("net-b"));
        when(lifecycleManager.adopt("0123456789abcdef", List.of(5000), Optional.of("net-b")))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        assertTrue(manager.isStarted());
    }

    /** A registry on {@code network}, publishing its port on the host's loopback when {@code published}. */
    private static Container survivorOn(String network, boolean published) {
        if (published) {
            return loopbackSurvivorOn(network);
        }
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("0123456789abcdef");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {new ContainerPort().withPrivatePort(5000)});
        when(existing.getNetworkSettings()).thenReturn(
                new ContainerNetworkSettings().withNetworks(Map.of(network, new ContainerNetwork())));
        return existing;
    }

    private static Container loopbackSurvivorOn(String network) {
        Container existing = Mockito.mock(Container.class);
        when(existing.getId()).thenReturn("0123456789abcdef");
        when(existing.getPorts()).thenReturn(new ContainerPort[] {
                new ContainerPort().withIp("127.0.0.1").withPrivatePort(5000).withPublicPort(BASE_PORT)
        });
        when(existing.getNetworkSettings()).thenReturn(
                new ContainerNetworkSettings().withNetworks(Map.of(network, new ContainerNetwork())));
        return existing;
    }

    @Test
    void httpClient_usesNamespacedRegistryContainerDnsWhenConfigured() {
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        when(docker.resourceNamespace()).thenReturn(Optional.of("run/one"));

        assertEquals("http://floci-aws-run-one-test-ecr-registry:5000", manager.httpClient().baseUrl());
    }

    @Test
    void rewriteImageUri_matchesAChinaEcrUri_rewritesToLocalRegistry() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri("123456789012.dkr.ecr.cn-north-1.amazonaws.com.cn/backend-user:1");

        assertEquals("localhost:4566/123456789012/cn-north-1/backend-user:1", rewritten);
    }

    @Test
    void rewriteImageUri_matchesAwsEcrUri_rewritesToLocalRegistryAndStartsIt() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", rewritten);
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
    }

    @ParameterizedTest
    @CsvSource({
            "hostname, false, false, 000000000000.dkr.ecr.us-east-1.localhost:4566/app, http://000000000000.dkr.ecr.us-east-1.localhost:4566",
            "hostname, true, false, 000000000000.dkr.ecr.us-east-1.localhost:4566/app, http://000000000000.dkr.ecr.us-east-1.localhost:4566",
            "hostname, false, true, 000000000000.dkr.ecr.us-east-1.localhost:4566/app, http://000000000000.dkr.ecr.us-east-1.localhost:4566",
            "hostname, true, true, 000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566/app, https://000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566",
            "path, false, false, localhost:4566/000000000000/us-east-1/app, http://localhost:4566",
            "path, true, false, localhost:4566/000000000000/us-east-1/app, http://localhost:4566",
            "path, false, true, localhost:4566/000000000000/us-east-1/app, http://localhost:4566",
            "path, true, true, localhost.floci.io:4566/000000000000/us-east-1/app, https://localhost.floci.io:4566"
    })
    void advertisedUrisRequireBothTlsAndOptIn(String style, boolean globalTls, boolean tlsUris,
                                             String repositoryUri, String proxyEndpoint) {
        EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(globalTls);
        when(ecr.uriStyle()).thenReturn(style);
        when(ecr.tlsUri()).thenReturn(tlsUris);

        assertEquals(repositoryUri, manager.getRepositoryUri("000000000000", "us-east-1", "app"));
        assertEquals(proxyEndpoint, manager.getProxyEndpoint());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
    }

    @ParameterizedTest
    @CsvSource({
            "hostname, localhost:4566/123456789012/us-east-1/backend-user:1",
            "path, localhost:4566/123456789012/us-east-1/backend-user:1"
    })
    void automaticImageRewritesKeepLoopbackWhenTlsUrisAreAdvertised(String style, String expectedImage) {
        EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(true);
        when(ecr.uriStyle()).thenReturn(style);
        when(ecr.tlsUri()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        assertTrue(manager.getRepositoryUri("123456789012", "us-east-1", "backend-user")
                .contains("localhost.floci.io:"));
        assertEquals(expectedImage, manager.rewriteImageUri(AWS_ECR_IMAGE));
    }

    @ParameterizedTest
    @CsvSource({
            "false, http://000000000000.dkr.ecr.eu-central-1.localhost:4566",
            "true, https://000000000000.dkr.ecr.eu-central-1.localhost.floci.io:4566"
    })
    void getProxyEndpoint_nonDefaultRequestRegion_followsTheRequestRegion(boolean tlsUris,
                                                                         String proxyEndpoint) {
        EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsUris);
        when(ecr.uriStyle()).thenReturn("hostname");
        when(ecr.tlsUri()).thenReturn(tlsUris);
        Mockito.doReturn("eu-central-1").when(regionResolver).getRegion();

        // A docker login target that named another region than the push target would be unusable.
        assertEquals(proxyEndpoint, manager.getProxyEndpoint());
        assertTrue(manager.getRepositoryUri("000000000000", "eu-central-1", "app")
                .startsWith(proxyEndpoint.substring(proxyEndpoint.indexOf("://") + 3) + "/"));
        verify(regionResolver, never()).getDefaultRegion();
    }

    @ParameterizedTest
    @CsvSource({
            "hostname, false, 000000000000.dkr.ecr.us-east-1.localhost:54321/app, http://000000000000.dkr.ecr.us-east-1.localhost:54321",
            "path, false, localhost:54321/000000000000/us-east-1/app, http://localhost:54321",
            "hostname, true, 000000000000.dkr.ecr.us-east-1.localhost.floci.io:54321/app, https://000000000000.dkr.ecr.us-east-1.localhost.floci.io:54321",
            "path, true, localhost.floci.io:54321/000000000000/us-east-1/app, https://localhost.floci.io:54321"
    })
    void advertisedUrisUseTheHostPortTheFlociContainerPublishes(String style, boolean tlsUris,
                                                                String repositoryUri, String proxyEndpoint) {
        EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsUris);
        when(ecr.uriStyle()).thenReturn(style);
        when(ecr.tlsUri()).thenReturn(tlsUris);
        // docker run -p 54321:4566: the Docker daemon logs in, pushes and pulls through the host port.
        when(currentContainerNetworkResolver.resolvePublishedPort(4566)).thenReturn(OptionalInt.of(54321));

        assertEquals(repositoryUri, manager.getRepositoryUri("000000000000", "us-east-1", "app"));
        assertEquals(proxyEndpoint, manager.getProxyEndpoint());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
    }

    @ParameterizedTest
    @CsvSource({
            "hostname, localhost:54321/123456789012/us-east-1/backend-user:1",
            "path, localhost:54321/123456789012/us-east-1/backend-user:1"
    })
    void rewriteImageUri_flociPublishedOnAnotherHostPort_pointsTheDaemonAtThePublishedPort(String style,
                                                                                         String expectedImage) {
        when(ecr.uriStyle()).thenReturn(style);
        when(currentContainerNetworkResolver.resolvePublishedPort(4566)).thenReturn(OptionalInt.of(54321));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        assertEquals(expectedImage, manager.rewriteImageUri(AWS_ECR_IMAGE));
    }

    @ParameterizedTest
    @CsvSource({
            "hostname, false",
            "path, false",
            "hostname, true",
            "path, true"
    })
    void rewriteImageUri_dockerDesktop_pointsTheDaemonAtTheHostnameItProxiesToTheHost(String style,
                                                                                       boolean tlsUris) {
        EmulatorConfig.TlsConfig tls = Mockito.mock(EmulatorConfig.TlsConfig.class);
        when(config.tls()).thenReturn(tls);
        when(tls.enabled()).thenReturn(tlsUris);
        when(ecr.uriStyle()).thenReturn(style);
        when(ecr.tlsUri()).thenReturn(tlsUris);
        when(currentContainerNetworkResolver.resolvePublishedPort(4566)).thenReturn(OptionalInt.of(54321));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        dockerOperatingSystem("Docker Desktop");

        // Desktop's daemon dials localhost inside its VM, where a host port Docker chose is not bound.
        assertEquals("123456789012.dkr.ecr.us-east-1.localhost:54321/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
    }

    @Test
    void rewriteImageUri_linuxDaemon_keepsLocalhost() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        dockerOperatingSystem("Ubuntu 24.04.1 LTS");

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
    }

    @Test
    void rewriteImageUri_daemonInfoFails_keepsLocalhostAndAsksAgain() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        InfoCmd infoCmd = Mockito.mock(InfoCmd.class);
        Info info = Mockito.mock(Info.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenThrow(new DockerClientException("daemon unavailable")).thenReturn(info);
        when(info.getOperatingSystem()).thenReturn("Docker Desktop");

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
        assertEquals("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
    }

    @Test
    void rewriteImageUri_dockerDesktop_asksTheDaemonOnce() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        dockerOperatingSystem("Docker Desktop");

        manager.rewriteImageUri(AWS_ECR_IMAGE);
        assertEquals("123456789012.dkr.ecr.us-east-1.localhost:4566/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));

        verify(dockerClient, times(1)).infoCmd();
    }

    private void dockerOperatingSystem(String operatingSystem) {
        InfoCmd infoCmd = Mockito.mock(InfoCmd.class);
        Info info = Mockito.mock(Info.class);
        when(dockerClient.infoCmd()).thenReturn(infoCmd);
        when(infoCmd.exec()).thenReturn(info);
        when(info.getOperatingSystem()).thenReturn(operatingSystem);
    }

    @Test
    void advertisedUrisKeepFlociPortWhenItIsNotPublishedFromAContainer() {
        when(config.port()).thenReturn(4577);
        when(currentContainerNetworkResolver.resolvePublishedPort(4577)).thenReturn(OptionalInt.empty());
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        assertEquals("000000000000.dkr.ecr.us-east-1.localhost:4577/app",
                manager.getRepositoryUri("000000000000", "us-east-1", "app"));
        assertEquals("http://000000000000.dkr.ecr.us-east-1.localhost:4577", manager.getProxyEndpoint());
        assertEquals("localhost:4577/123456789012/us-east-1/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
        verify(currentContainerNetworkResolver, Mockito.atLeastOnce()).resolvePublishedPort(4577);
    }

    @Test
    void tlsUriOptInDoesNotReplaceTheLegacyEcrTlsSetting() {
        when(ecr.tlsEnabled()).thenReturn(true);

        assertEquals("http://" + REGISTRY_NAME + ":5000", manager.internalEndpoint());
        assertEquals("000000000000.dkr.ecr.us-east-1.localhost:4566/app",
                manager.getRepositoryUri("000000000000", "us-east-1", "app"));
        assertEquals("https://000000000000.dkr.ecr.us-east-1.localhost:4566", manager.getProxyEndpoint());
    }

    @Test
    void rewriteImageUri_pathStyleConfig_usesPathStyleUri() {
        when(ecr.uriStyle()).thenReturn("path");
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri("123456789012.dkr.ecr.us-east-1.amazonaws.com/backend-user:1");

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", rewritten);
    }

    @Test
    void rewriteImageUri_nonEcrImage_passesThroughWithoutStartingRegistry() {
        String rewritten = manager.rewriteImageUri("nginx:latest");

        assertEquals("nginx:latest", rewritten);
        verify(lifecycleManager, Mockito.never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_nullImage_returnsNull() {
        assertNull(manager.rewriteImageUri(null));
    }

    @Test
    void rewriteImageUri_imagePresentOnDaemon_returnsUnchangedWithoutStartingRegistry() {
        Mockito.doReturn(new InspectImageResponse()).when(inspectImage).exec();

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals(AWS_ECR_IMAGE, rewritten);
        verify(dockerClient).inspectImageCmd(AWS_ECR_IMAGE);
        verify(lifecycleManager, Mockito.never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_ofADeployedImage_takesItsDigestUnlessTheLocalImageIsPreferred() {
        String deployed = AWS_ECR_IMAGE.replaceFirst(":[^:/]+$", "@sha256:" + "ab".repeat(32));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(config.services().iam().enforcementEnabled()).thenReturn(true);

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user@sha256:" + "ab".repeat(32),
                manager.rewriteImageUri(AWS_ECR_IMAGE, deployed));
        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", manager.rewriteImageUri(AWS_ECR_IMAGE, null));

        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        Mockito.doReturn(new InspectImageResponse()).when(inspectImage).exec();
        assertEquals(AWS_ECR_IMAGE, manager.rewriteImageUri(AWS_ECR_IMAGE, deployed));
    }

    @Test
    void rewriteImageUri_ofADeployedImage_keepsTheTagWhileFlocisEcrIsOff() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.services().ecr().enabled()).thenReturn(false);

        assertEquals(AWS_ECR_IMAGE, manager.rewriteImageUri(AWS_ECR_IMAGE,
                AWS_ECR_IMAGE.replaceFirst(":[^:/]+$", "@sha256:" + "ab".repeat(32))));
        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void rewriteImageUri_enforcedPullOfLocallyPresentAwsReferenceStillUsesEmulatorRegistry() {
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Mockito.doReturn(new InspectImageResponse()).when(inspectImage).exec();
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1",
                manager.rewriteImageUri(AWS_ECR_IMAGE));
        verify(dockerClient, never()).inspectImageCmd(AWS_ECR_IMAGE);
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_imagePresentOnDaemon_preferLocalImagesOff_rewritesWithoutInspecting() {
        when(ecr.preferLocalImages()).thenReturn(false);
        Mockito.doReturn(new InspectImageResponse()).when(inspectImage).exec();
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", rewritten);
        verify(dockerClient, Mockito.never()).inspectImageCmd(anyString());
    }

    @Test
    void rewriteImageUri_imageRegistryBaseConfigured_inspectsResolvedReference() {
        String mirrored = "ghcr.io/floci-io/mirror/" + AWS_ECR_IMAGE;
        when(containerBuilder.resolveImage(AWS_ECR_IMAGE)).thenReturn(mirrored);
        Mockito.doReturn(new InspectImageResponse()).when(inspectImage).exec();

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals(AWS_ECR_IMAGE, rewritten);
        verify(dockerClient).inspectImageCmd(mirrored);
        verify(dockerClient, Mockito.never()).inspectImageCmd(AWS_ECR_IMAGE);
        verify(lifecycleManager, Mockito.never()).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_imageRegistryBaseConfigured_unprefixedLocalImageDoesNotCount() {
        String mirrored = "ghcr.io/floci-io/mirror/" + AWS_ECR_IMAGE;
        when(containerBuilder.resolveImage(AWS_ECR_IMAGE)).thenReturn(mirrored);
        InspectImageCmd inspectUnprefixed = Mockito.mock(InspectImageCmd.class);
        Mockito.doReturn(new InspectImageResponse()).when(inspectUnprefixed).exec();
        when(dockerClient.inspectImageCmd(AWS_ECR_IMAGE)).thenReturn(inspectUnprefixed);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", rewritten);
        verify(dockerClient).inspectImageCmd(mirrored);
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void rewriteImageUri_daemonInspectFails_rewritesToLocalRegistry() {
        Mockito.doThrow(new DockerClientException("daemon unavailable")).when(inspectImage).exec();
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        String rewritten = manager.rewriteImageUri(AWS_ECR_IMAGE);

        assertEquals("localhost:4566/123456789012/us-east-1/backend-user:1", rewritten);
        verify(lifecycleManager).createAndStart(any(), any(Consumer.class));
    }

    @Test
    void pruneStorageRemovesTheRegistryAndVolumeWhenConfigured() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.tryVolumePresent("floci-aws-ecr-registry-data")).thenReturn(Optional.of(false));
        when(lifecycleManager.tryVolumeLabels("floci-aws-ecr-registry-data")).thenReturn(Optional.of(Map.of()));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();

        manager.pruneStorage();

        verify(lifecycleManager).stopAndRemove(Mockito.eq("container-id"), Mockito.isNull());
        verify(lifecycleManager).removeOwnedVolume("floci-aws-ecr-registry-data");
    }

    @Test
    void pruneStorageRetainsTheRegistryWhenVolumePruningIsDisabled() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();

        manager.pruneStorage();

        verify(lifecycleManager, Mockito.never()).stopAndRemove(anyString(), Mockito.isNull());
        verify(lifecycleManager, Mockito.never()).removeOwnedVolume(anyString());
    }

    @Test
    void shutdownRemovesTheRegistryVolumeWhenItIsNotRetained() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.tryVolumePresent("floci-aws-ecr-registry-data")).thenReturn(Optional.of(false));
        when(lifecycleManager.tryVolumeLabels("floci-aws-ecr-registry-data")).thenReturn(Optional.of(Map.of()));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();

        manager.shutdown();

        verify(lifecycleManager).stopAndRemove(Mockito.eq("container-id"), Mockito.isNull());
        verify(lifecycleManager).removeOwnedVolume("floci-aws-ecr-registry-data");
    }

    // Catches: a run without a state directory that takes the images of the one that has this port otherwise with it.
    @Test
    void shutdownLeavesTheRegistryVolumeOfAnotherStateDirectory() {
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(lifecycleManager.tryVolumeLabels("floci-aws-ecr-registry-data")).thenReturn(
                Optional.of(Map.of(ContainerStorageHelper.STATE_LABEL, "0".repeat(32))));
        manager.ensureStarted();

        manager.shutdown();

        verify(lifecycleManager).stopAndRemove(Mockito.eq("container-id"), Mockito.isNull());
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
    }

    // Catches: a removal that takes the images with it which another Floci pushed into a volume without a state label.
    @ParameterizedTest
    @CsvSource({"memory, false", "persistent, true"})
    void aRegistryVolumeWithoutAStateLabelGoesOnlyWhenThisRunMadeIt(String mode, boolean pruneVolumes) {
        when(storage.mode()).thenReturn(mode);
        when(storage.pruneVolumesOnDelete()).thenReturn(pruneVolumes);
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(lifecycleManager.tryVolumeLabels(REGISTRY_VOLUME)).thenReturn(Optional.of(Map.of()));

        // A registry that never ran here says nothing about who has images in the volume.
        manager.shutdown();
        manager.pruneStorage();
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());

        when(lifecycleManager.tryVolumePresent(REGISTRY_VOLUME)).thenReturn(Optional.of(false));
        manager.ensureStarted();
        manager.pruneStorage();
        verify(lifecycleManager).removeOwnedVolume(REGISTRY_VOLUME);

        // Another Floci has made it since, or Docker does not say.
        for (Optional<Boolean> present : List.of(Optional.of(true), Optional.<Boolean>empty())) {
            when(lifecycleManager.tryVolumePresent(REGISTRY_VOLUME)).thenReturn(present);
            manager.ensureStarted();
            manager.pruneStorage();
            manager.shutdown();
        }
        verify(lifecycleManager, times(3)).ensureOwnedVolume(REGISTRY_VOLUME, Map.of());
        verify(lifecycleManager).removeOwnedVolume(REGISTRY_VOLUME);
    }

    // Catches: a volume that this run made and that stays because its first registry did not get its port.
    @Test
    void aRegistryVolumeOfThisRunGoesAlsoWhenItsRegistryTookASecondPort() {
        memoryRunThatMakesItsVolume();
        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenThrow(new RuntimeException("Bind for 127.0.0.1:6100 failed: port is already allocated"))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();
        verify(lifecycleManager, times(2)).ensureOwnedVolume(REGISTRY_VOLUME, Map.of());

        manager.pruneStorage();

        verify(lifecycleManager).removeOwnedVolume(REGISTRY_VOLUME);
    }

    // Catches: a removal that takes the images with it which another Floci pushed through the registry of this run.
    @Test
    void aRegistryVolumeOfThisRunStaysOnceAnotherFlociTookItsRegistry() {
        memoryRunThatMakesItsVolume();
        manager.ensureStarted();
        takesTheCredential = false;

        manager.pruneStorage();
        manager.shutdown();

        verify(lifecycleManager).stopAndRemove(Mockito.eq("container-id"), Mockito.isNull());
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
    }

    // Catches: a removal that takes the images with it which another Floci pushed while this run had no registry.
    @Test
    void aRegistryVolumeOfThisRunStaysOnceItsRegistryWasGone() {
        memoryRunThatMakesItsVolume();
        manager.ensureStarted();
        when(lifecycleManager.presenceOf("container-id")).thenReturn(
                ContainerLifecycleManager.ContainerPresence.ABSENT);
        manager.ensureStarted();
        verify(lifecycleManager, times(2)).ensureOwnedVolume(REGISTRY_VOLUME, Map.of());

        manager.pruneStorage();

        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
    }

    // Catches: pruning that takes the images of another Floci with the volume that this state directory made.
    @Test
    void aRegistryVolumeOfThisStateDirectoryStaysWhileAnotherFlociHasItsRegistry(@TempDir Path directory) {
        StateDirectories.start(directory, null, 4566, StateDirectories.docker(new HashMap<>()));
        when(storage.persistentPath()).thenReturn(directory.toString());
        when(storage.pruneVolumesOnDelete()).thenReturn(true);
        Map<String, String> labels = FlociOwnership.labels(config);
        assertTrue(labels.containsKey(ContainerStorageHelper.STATE_LABEL));
        when(lifecycleManager.tryVolumeLabels(REGISTRY_VOLUME)).thenReturn(Optional.of(labels));
        when(lifecycleManager.tryVolumePresent(REGISTRY_VOLUME)).thenReturn(Optional.of(true));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        manager.ensureStarted();
        takesTheCredential = false;
        manager.pruneStorage();
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());

        takesTheCredential = true;
        manager.ensureStarted();
        manager.pruneStorage();

        verify(lifecycleManager).removeOwnedVolume(REGISTRY_VOLUME);
    }

    // Catches: a stop with ECR in memory that removes the images which ECR's records in the same directory name.
    @Test
    void aRegistryVolumeOfRecordsInTheDirectoryStaysWhileEcrIsInMemory(@TempDir Path directory) {
        DockerClient marks = StateDirectories.docker(new HashMap<>());
        StateDirectories.start(directory, null, 4566, marks);
        when(storage.persistentPath()).thenReturn(directory.toString());
        Map<String, String> onRecord = FlociOwnership.labels(config);
        assertTrue(onRecord.containsKey(ContainerStorageHelper.STATE_LABEL));
        StateDirectories.startMixed(directory, 4566, "memory", Map.of("ec2", "persistent"), marks);
        memoryRunThatMakesItsVolume();
        when(lifecycleManager.tryVolumeLabels(REGISTRY_VOLUME)).thenReturn(Optional.of(onRecord));
        manager.ensureStarted();

        manager.pruneStorage();
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());

        Map<String, String> ours = FlociOwnership.labels(config);
        memoryRunThatMakesItsVolume();
        when(lifecycleManager.tryVolumeLabels(REGISTRY_VOLUME)).thenReturn(Optional.of(ours));
        manager.ensureStarted();
        manager.pruneStorage();
        verify(lifecycleManager).removeOwnedVolume(REGISTRY_VOLUME);
    }

    private void memoryRunThatMakesItsVolume() {
        when(storage.mode()).thenReturn("memory");
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(lifecycleManager.tryVolumeLabels(REGISTRY_VOLUME)).thenReturn(Optional.of(Map.of()));
        when(lifecycleManager.tryVolumePresent(REGISTRY_VOLUME)).thenReturn(Optional.of(false), Optional.of(true));
    }

    @Test
    void deleteRepositoryStorageBoundsCleanupAndPreservesNestedRepositories() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        ExecCreateCmd execCreate = Mockito.mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse exec = Mockito.mock(ExecCreateCmdResponse.class);
        when(exec.getId()).thenReturn("exec-id");
        when(execCreate.exec()).thenReturn(exec);
        when(dockerClient.execCreateCmd("container-id")).thenReturn(execCreate);
        ExecStartCmd execStart = Mockito.mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd("exec-id")).thenReturn(execStart);
        InspectExecCmd inspect = Mockito.mock(InspectExecCmd.class);
        InspectExecResponse result = Mockito.mock(InspectExecResponse.class);
        when(result.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(result);
        when(dockerClient.inspectExecCmd("exec-id")).thenReturn(inspect);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);

        manager.deleteRepositoryStorage("000000000000", "us-east-1", "team/app");

        verify(execCreate).withCmd("timeout", "-k", "1", "10", "rm", "-rf",
                "/var/lib/registry/docker/registry/v2/repositories/000000000000/us-east-1/team/app/_layers",
                "/var/lib/registry/docker/registry/v2/repositories/000000000000/us-east-1/team/app/_manifests",
                "/var/lib/registry/docker/registry/v2/repositories/000000000000/us-east-1/team/app/_uploads");
    }

    /** The registry's API lists tags only; untagged manifests are read from the revision links of its storage. */
    @Test
    void heldManifestDigestsAreReadFromTheRevisionLinks() {
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        String revisions = "/var/lib/registry/docker/registry/v2/repositories/000000000000/us-east-1/team/app"
                + "/_manifests/revisions/sha256";
        String first = "a".repeat(64);
        String second = "0123456789abcdef".repeat(4);
        DockerClient dockerClient = Mockito.mock(DockerClient.class);
        ExecCreateCmd execCreate = Mockito.mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse exec = Mockito.mock(ExecCreateCmdResponse.class);
        when(exec.getId()).thenReturn("exec-id");
        when(execCreate.exec()).thenReturn(exec);
        when(dockerClient.execCreateCmd("container-id")).thenReturn(execCreate);
        ExecStartCmd execStart = Mockito.mock(ExecStartCmd.class);
        when(execStart.exec(any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            ResultCallback<Frame> callback = invocation.getArgument(0);
            callback.onNext(new Frame(StreamType.STDOUT, (revisions + "/" + first + "/link\n" + revisions + "/"
                    + second + "/link\n" + revisions + "/not-a-digest/link\n").getBytes(StandardCharsets.UTF_8)));
            callback.onComplete();
            return callback;
        });
        when(dockerClient.execStartCmd("exec-id")).thenReturn(execStart);
        InspectExecCmd inspect = Mockito.mock(InspectExecCmd.class);
        InspectExecResponse result = Mockito.mock(InspectExecResponse.class);
        when(result.getExitCodeLong()).thenReturn(0L);
        when(inspect.exec()).thenReturn(result);
        when(dockerClient.inspectExecCmd("exec-id")).thenReturn(inspect);
        when(lifecycleManager.getDockerClient()).thenReturn(dockerClient);
        manager.ensureStarted();

        assertEquals(Set.of("sha256:" + first, "sha256:" + second),
                manager.heldManifestDigests("000000000000/us-east-1/team/app"));
        verify(execCreate).withCmd("timeout", "-k", "1", "10", "sh", "-c", "[ -d '" + revisions + "' ] || exit 0; "
                + "find '" + revisions + "' -mindepth 2 -maxdepth 2 -name link");
    }

    @Test
    @SuppressWarnings("unchecked")
    void runGarbageCollectTimeoutWithExecStillRunningKeepsAdmissionClosed() throws Exception {
        ManualClock clock = new ManualClock(Instant.now());
        manager.setClock(clock);
        manager.setSleeper(millis -> clock.advance(Duration.ofMillis(millis)));

        when(lifecycleManager.createAndStart(any(), any(Consumer.class)))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));
        when(lifecycleManager.presenceOf("container-id")).thenReturn(ContainerPresence.RUNNING);
        manager.ensureStarted();

        ExecCreateCmd execCreateCmd = Mockito.mock(ExecCreateCmd.class, Mockito.RETURNS_SELF);
        ExecCreateCmdResponse execResponse = Mockito.mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd("container-id")).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execResponse);
        when(execResponse.getId()).thenReturn("gc-exec-1");
        ExecStartCmd execStartCmd = Mockito.mock(ExecStartCmd.class, Mockito.RETURNS_SELF);
        // The collection's output holds its connection for minutes, so it streams on the streaming client.
        DockerClient streamingDockerClient = Mockito.mock(DockerClient.class);
        when(lifecycleManager.getStreamingDockerClient()).thenReturn(streamingDockerClient);
        when(streamingDockerClient.execStartCmd("gc-exec-1")).thenReturn(execStartCmd);
        ResultCallback.Adapter<Frame> execCallback = Mockito.mock(ResultCallback.Adapter.class);
        when(execStartCmd.exec(any())).thenReturn(execCallback);
        when(execCallback.awaitCompletion(anyLong(), any())).thenReturn(false);
        InspectExecCmd inspectCmd = Mockito.mock(InspectExecCmd.class);
        InspectExecResponse inspectResponse = Mockito.mock(InspectExecResponse.class);
        when(dockerClient.inspectExecCmd("gc-exec-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(inspectResponse.getExitCodeLong()).thenReturn(null);

        assertThrows(RuntimeException.class, () -> manager.runGarbageCollect(1));
        assertTrue(manager.isGarbageCollecting());
        assertFalse(manager.tryAcquireWriteAdmission());

        when(inspectResponse.getExitCodeLong()).thenReturn(0L);
        manager.confirmExecTerminated("gc-exec-1");
        assertFalse(manager.isGarbageCollecting());
        assertTrue(manager.tryAcquireWriteAdmission());
    }

    @ParameterizedTest
    @CsvSource({
            "123456789012.dkr.ecr.eu-west-1.amazonaws.com/spark/custom:7.5.0, eu-west-1",
            "123456789012.dkr.ecr.cn-north-1.amazonaws.com.cn/spark/custom:7.5.0, cn-north-1",
            "000000000000.dkr.ecr.us-east-1.localhost:4566/spark/custom:7.5.0, us-east-1",
            "000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566/spark/custom:7.5.0, us-east-1",
            "localhost:4566/000000000000/us-west-2/spark/custom:7.5.0, us-west-2",
            "localhost.floci.io:4566/000000000000/us-west-2/spark/custom:7.5.0, us-west-2",
            "127.0.0.1:4566/000000000000/us-west-2/spark/custom:7.5.0, us-west-2",
            "[::1]:4566/000000000000/us-west-2/spark/custom:7.5.0, us-west-2",
            "123456789012.dkr.ecr.eu-west-1.amazonaws.com:443/spark/custom:7.5.0, eu-west-1",
            "127.4.5.6:4566/000000000000/us-west-2/spark/custom:7.5.0, us-west-2",
            "000000000000.dkr.ecr.us-east-1.localhost/spark/custom:7.5.0, us-east-1",
            "000000000000.dkr.ecr.us-east-1.localhost.floci.io/spark/custom:7.5.0, us-east-1"
    })
    void anImageInAnEcrRepositoryHasItsRepositorysRegion(String image, String region) {
        assertEquals(Optional.of(region), EcrRegistryManager.imageRegion(image));
    }

    @Test
    void anImageOutsideEcrHasNoRegion() {
        for (String image : List.of("public.ecr.aws/emr-serverless/spark/emr-7.5.0:latest", "python:3.12",
                "localhost:5000/spark/custom:7.5.0", "registry.internal/123456789012/us-east-1/spark:7.5.0",
                "123456789012.dkr.ecr.us-east-1.registry.internal/spark/custom:7.5.0",
                "123456789012.dkr.ecr.us-east-1.amazonaws.com.example.com/spark/custom:7.5.0")) {
            assertEquals(Optional.empty(), EcrRegistryManager.imageRegion(image), image);
        }
        assertEquals(Optional.empty(), EcrRegistryManager.imageRegion(null));
    }

    @Test
    void anImageInAnEcrRepositoryNamesItsRepositoryAndTheTagOrDigestItAsksFor() {
        String digest = "sha256:" + "d".repeat(64);
        assertEquals(Optional.of(new EcrRegistryManager.EcrImage("123456789012", "us-east-1", "spark/custom", "7.5.0",
                null)), EcrRegistryManager.ecrImage("123456789012.dkr.ecr.us-east-1.amazonaws.com/spark/custom:7.5.0"));
        assertEquals(Optional.of(new EcrRegistryManager.EcrImage("000000000000", "us-west-2", "spark", null, digest)),
                EcrRegistryManager.ecrImage("localhost:4566/000000000000/us-west-2/spark@" + digest));
        // Neither a tag nor a digest asks for latest.
        assertEquals(Optional.of(new EcrRegistryManager.EcrImage("000000000000", "eu-west-1", "spark", "latest",
                null)), EcrRegistryManager.ecrImage("000000000000.dkr.ecr.eu-west-1.localhost:4566/spark"));
        assertEquals(Optional.empty(), EcrRegistryManager.ecrImage("python:3.12"));
    }

    /** Docker accepts a registry host in more than one spelling; each names the same host, so each is ECR. */
    @ParameterizedTest
    @ValueSource(strings = {
            "LOCALHOST:4566/000000000000/us-west-2/spark:1",
            "localhost.:4566/000000000000/us-west-2/spark:1",
            "127.0.0.1.:4566/000000000000/us-west-2/spark:1",
            "[0:0:0:0:0:0:0:1]:4566/000000000000/us-west-2/spark:1",
            "[0000:0000:0000:0000:0000:0000:0000:0001]:4566/000000000000/us-west-2/spark:1",
            "[::0001]:4566/000000000000/us-west-2/spark:1",
            "[::1]:4566/000000000000/us-west-2/spark:1",
            "[::ffff:7f00:1]:4566/000000000000/us-west-2/spark:1",
            "000000000000.DKR.ECR.US-WEST-2.AMAZONAWS.COM/spark:1",
            "000000000000.dkr.ecr.us-west-2.amazonaws.com./spark:1"})
    void anyDockerSpellingOfAnEcrRegistryHostIsClassifiedAsEcr(String image) {
        assertEquals(Optional.of(new EcrRegistryManager.EcrImage("000000000000", "us-west-2", "spark", "1", null)),
                EcrRegistryManager.ecrImage(image), image);
        assertEquals(Optional.of("us-west-2"), EcrRegistryManager.imageRegion(image), image);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "localhost.evil.example:4566/000000000000/us-west-2/spark:1",
            "[::2]:4566/000000000000/us-west-2/spark:1",
            "[0:0:0:0:0:0:0:2]:4566/000000000000/us-west-2/spark:1",
            "[::ffff:10.0.0.1]:4566/000000000000/us-west-2/spark:1",
            "[not-an-address]:4566/000000000000/us-west-2/spark:1",
            "[cafe.babe]:4566/000000000000/us-west-2/spark:1",
            "[bad.beef.de]/000000000000/us-west-2/spark:1",
            "[dead]:4566/000000000000/us-west-2/spark:1",
            "128.0.0.1:4566/000000000000/us-west-2/spark:1",
            "evil.example/000000000000.dkr.ecr.us-west-2.amazonaws.com/spark:1"})
    void aHostThatOnlyLooksLikeALoopbackOrAwsRegistryStaysOutsideEcr(String image) {
        assertEquals(Optional.empty(), EcrRegistryManager.ecrImage(image), image);
        assertEquals(Optional.empty(), EcrRegistryManager.imageRegion(image), image);
    }

    @Test
    void aServedHostIsMatchedInItsCanonicalSpellingToo() {
        EmulatorConfig served = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(served.port()).thenReturn(4566);
        when(served.hostname()).thenReturn(Optional.of("Floci."));

        assertEquals(Optional.of("us-east-1"),
                EcrRegistryManager.imageRegion("FLOCI.:4566/123456789012/us-east-1/spark:1", served));
        assertEquals(Optional.of("us-east-1"),
                EcrRegistryManager.imageRegion("floci:4566/123456789012/us-east-1/spark:1", served));
        assertEquals(Optional.empty(),
                EcrRegistryManager.imageRegion("floci.evil:4566/123456789012/us-east-1/spark:1", served));
    }

    /**
     * A path-style reference counts as ECR on a host Floci itself serves under: its base URL (with that URL's port or
     * floci.port), floci.hostname and the Docker host override, each with floci.port. The same layout on any other
     * host, or on a served host at another port, stays outside ECR.
     */
    @Test
    void pathStyleReferencesAreEcrOnlyOnHostsFlociServes() {
        EmulatorConfig served = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(served.port()).thenReturn(4566);
        when(served.baseUrl()).thenReturn("https://registry.internal:8443");
        when(served.hostname()).thenReturn(Optional.of("floci"));
        when(served.docker().hostOverride()).thenReturn(Optional.of("172.17.0.1"));

        for (String image : List.of("registry.internal:8443/123456789012/us-east-1/spark:7.5.0",
                "registry.internal:4566/123456789012/us-east-1/spark:7.5.0",
                "floci:4566/123456789012/us-east-1/spark:7.5.0", "FLOCI:4566/123456789012/us-east-1/spark:7.5.0",
                "172.17.0.1:4566/123456789012/us-east-1/spark:7.5.0")) {
            assertEquals(Optional.of(new EcrRegistryManager.EcrImage("123456789012", "us-east-1", "spark", "7.5.0",
                    null)), EcrRegistryManager.ecrImage(image, served), image);
            assertEquals(Optional.of("us-east-1"), EcrRegistryManager.imageRegion(image, served), image);
            assertEquals(Optional.empty(), EcrRegistryManager.ecrImage(image), image);
        }
        for (String image : List.of("registry.internal/123456789012/us-east-1/spark:7.5.0",
                "registry.internal:5000/123456789012/us-east-1/spark:7.5.0",
                "floci:5000/123456789012/us-east-1/spark:7.5.0",
                "registry.example.com/123456789012/us-east-1/spark:7.5.0",
                "123456789012/us-east-1/spark:7.5.0")) {
            assertEquals(Optional.empty(), EcrRegistryManager.ecrImage(image, served), image);
            assertEquals(Optional.empty(), EcrRegistryManager.imageRegion(image, served), image);
        }
        // Loopback, AWS and Floci's account hosts need no configuration.
        assertEquals(Optional.of("us-west-2"),
                EcrRegistryManager.imageRegion("127.0.0.1:4566/000000000000/us-west-2/spark", null));
    }
    @ParameterizedTest
    @CsvSource({"us-east-1,amazonaws.com", "cn-north-1,amazonaws.com.cn", "us-gov-west-1,amazonaws.com"})
    void nativeRegistryAddressesMatchAuthorizationAndPartition(String region, String suffix) {
        when(ecr.nativeUri()).thenReturn(true);
        when(ecr.uriStyle()).thenReturn("path");
        String host = "123456789012.dkr.ecr." + region + "." + suffix;
        assertEquals(host + "/team/image", manager.getRepositoryUri("123456789012", region, "team/image"));
        assertEquals("https://" + host, manager.getProxyEndpoint("123456789012", region));
        verify(lifecycleManager, never()).getDockerClient();
    }

    @Test
    void explicitRegistryAuthorizationPreservesDefaultLocalEndpointStyle() {
        assertEquals("http://123456789012.dkr.ecr.eu-west-1.localhost:4566",
                manager.getProxyEndpoint("123456789012", "eu-west-1"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void registrySpecCarriesOnlyConfiguredLimits(boolean bounded) {
        when(ecr.registryMemoryMb()).thenReturn(bounded ? Optional.of(512) : Optional.empty());
        when(ecr.registryCpuUnits()).thenReturn(bounded ? Optional.of(1024) : Optional.empty());
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(builder, times(bounded ? 1 : 0)).withMemoryMb(512);
        verify(builder, times(bounded ? 1 : 0)).withCpuUnits(1024);
        if (!bounded) {
            verify(builder, never()).withMemoryMb(anyInt());
            verify(builder, never()).withCpuUnits(anyInt());
        }
        verify(builder).withNamedVolume(anyString(), eq("/var/lib/registry"));
        assertTrue(manager.isStarted());
    }

    @ParameterizedTest
    @CsvSource({"registry-memory-mb,0", "registry-memory-mb,-1", "registry-cpu-units,0", "registry-cpu-units,-1"})
    void invalidRegistryLimitCannotStopOrReplaceASurvivor(String property, int limit) {
        if (property.equals("registry-memory-mb")) {
            when(ecr.registryMemoryMb()).thenReturn(Optional.of(limit));
        } else {
            when(ecr.registryCpuUnits()).thenReturn(Optional.of(limit));
        }
        // Without init this survivor would otherwise be stopped and replaced.
        // Built first: stubbing the survivor inside an unfinished when(...) is a Mockito error.
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        registryRunsInit(false);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, manager::ensureStarted);

        assertTrue(failure.getMessage().contains("floci.services.ecr." + property));
        verify(lifecycleManager, never()).findByName(anyString());
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        assertFalse(manager.isStarted());
    }

    @Test
    void survivorIsAdoptedAsBeforeWhenNoLimitIsConfigured() {
        // Built first: stubbing the survivor inside an unfinished when(...) is a Mockito error.
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        registryHostConfig(new HostConfig().withInit(true).withMemory(256L * 1024 * 1024));
        when(lifecycleManager.adopt(anyString(), any(), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).adopt(eq("0123456789abcdef"), eq(List.of(5000)), any());
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        verify(dockerClient, never()).infoCmd();
        assertTrue(manager.isStarted());
    }

    @Test
    void survivorCarryingTheConfiguredLimitsIsAdopted() {
        when(ecr.registryMemoryMb()).thenReturn(Optional.of(512));
        when(ecr.registryCpuUnits()).thenReturn(Optional.of(16384));
        when(lifecycleManager.createdNanoCpus(16_000_000_000L)).thenReturn(Optional.of(4_000_000_000L));
        // Built first: stubbing the survivor inside an unfinished when(...) is a Mockito error.
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        // Sixteen CPUs asked for on a four-CPU daemon: the survivor was created with the clamped quota.
        registryHostConfig(new HostConfig().withInit(true).withMemory(512L * 1024 * 1024).withNanoCPUs(4_000_000_000L));
        when(lifecycleManager.adopt(anyString(), any(), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).adopt(eq("0123456789abcdef"), eq(List.of(5000)), any());
        verify(lifecycleManager, never()).stopAndRemove(anyString(), any());
        verify(lifecycleManager, never()).createAndStart(any(), any(Consumer.class));
        assertTrue(manager.isStarted());
    }

    @ParameterizedTest
    @CsvSource({
            "512, , 268435456, 0",          // memory configured, survivor smaller
            "512, , 0, 0",                  // memory configured, survivor unbounded
            ", 1024, 0, 2000000000",        // CPU configured, survivor larger
            ", 1024, 0, 0"                  // CPU configured, survivor unbounded
    })
    void survivorWithoutTheConfiguredLimitsIsRecreatedKeepingItsVolume(Integer memoryMb, Integer cpuUnits,
                                                                    long survivorMemory, long survivorNanoCpus) {
        when(ecr.registryMemoryMb()).thenReturn(Optional.ofNullable(memoryMb));
        when(ecr.registryCpuUnits()).thenReturn(Optional.ofNullable(cpuUnits));
        when(lifecycleManager.createdNanoCpus(anyLong())).thenAnswer(call -> Optional.of(call.<Long>getArgument(0)));
        // Built first: stubbing the survivor inside an unfinished when(...) is a Mockito error.
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        registryHostConfig(new HostConfig().withInit(true).withMemory(survivorMemory).withNanoCPUs(survivorNanoCpus));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager).stopAndRemove("0123456789abcdef", null);
        verify(lifecycleManager, never()).adopt(anyString(), any(), any());
        verify(builder).withNamedVolume(anyString(), eq("/var/lib/registry"));
        verify(lifecycleManager, never()).removeOwnedVolume(anyString());
        if (memoryMb != null) {
            verify(builder).withMemoryMb(memoryMb);
        }
        if (cpuUnits != null) {
            verify(builder).withCpuUnits(cpuUnits);
        }
        assertTrue(manager.isStarted());
    }

    private void registryHostConfig(HostConfig hostConfig) {
        InspectContainerCmd inspectContainer = Mockito.mock(InspectContainerCmd.class);
        InspectContainerResponse response = Mockito.mock(InspectContainerResponse.class);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainer);
        when(inspectContainer.exec()).thenReturn(response);
        when(response.getHostConfig()).thenReturn(hostConfig);
        when(response.getConfig()).thenReturn(new ContainerConfig().withEnv(AUTHENTICATING_ENV));
    }

    /**
     * While the daemon's CPU count cannot be read, a survivor at or below the configured quota (it may
     * be the clamped one) is kept, so a transient /info failure never recreates the registry. One that is unbounded
     * or above the quota provably differs and is recreated.
     */
    @ParameterizedTest
    @CsvSource({"4000000000, true", "16000000000, true", "0, false", "32000000000, false"})
    void anUnreadableDaemonCpuCountRecreatesOnlyAProvablyDifferentSurvivor(long survivorNanoCpus, boolean adopted) {
        when(ecr.registryCpuUnits()).thenReturn(Optional.of(16384));
        when(lifecycleManager.createdNanoCpus(16_000_000_000L)).thenReturn(Optional.empty());
        Container survivor = loopbackSurvivorOn(BACKEND_NETWORK);
        when(lifecycleManager.findByName(REGISTRY_NAME)).thenReturn(Optional.of(survivor));
        registryHostConfig(new HostConfig().withInit(true).withNanoCPUs(survivorNanoCpus));
        when(lifecycleManager.adopt(anyString(), any(), any()))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo("0123456789abcdef", Map.of()));
        when(lifecycleManager.createAndStart(any(), any(Consumer.class))).thenReturn(
                new ContainerLifecycleManager.ContainerInfo("container-id", Map.of()));

        manager.ensureStarted();

        verify(lifecycleManager, times(adopted ? 1 : 0)).adopt(eq("0123456789abcdef"), eq(List.of(5000)), any());
        verify(lifecycleManager, times(adopted ? 0 : 1)).stopAndRemove("0123456789abcdef", null);
        verify(dockerClient, never()).infoCmd();
        assertTrue(manager.isStarted());
    }

}
