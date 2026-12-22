package io.floci.aws.services.codeartifact;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.RemoveContainerCmd;
import com.github.dockerjava.api.command.StopContainerCmd;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ReposiliteSidecarManagerTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig.CodeArtifactServiceConfig codeArtifact = mock(EmulatorConfig.CodeArtifactServiceConfig.class);
    private final EmulatorConfig config = config(codeArtifact);
    private HttpServer fakeSidecar;

    @AfterEach
    void stopFakeSidecar() {
        if (fakeSidecar != null) {
            fakeSidecar.stop(0);
        }
    }

    @Test
    void configuredUrlSkipsContainerManagementAndUsesTheConfiguredToken() throws IOException {
        String url = startFakeSidecar(200, "{\"status\":\"UP\"}");
        when(codeArtifact.mavenUrl()).thenReturn(Optional.of(url));
        when(codeArtifact.mavenToken()).thenReturn(Optional.of("alice:s3cr3t"));

        ReposiliteSidecarManager manager = manager();

        assertEquals(url, manager.ensureReady());
        assertThat(manager.basicAuthHeader(), equalTo("Basic " + Base64.getEncoder()
                .encodeToString("alice:s3cr3t".getBytes(StandardCharsets.UTF_8))));
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void configuredUrlWithoutAMatchingTokenFailsFast() {
        when(codeArtifact.mavenUrl()).thenReturn(Optional.of("http://reposilite.internal:8080"));
        when(codeArtifact.mavenToken()).thenReturn(Optional.empty());

        ReposiliteSidecarManager manager = manager();

        IllegalStateException e = assertThrows(IllegalStateException.class, manager::ensureReady);
        assertThat(e.getMessage(), equalTo(ReposiliteSidecarManager.URL_ENV
                + " is set but the matching token property (name:secret) is missing or malformed."));
    }

    @Test
    void staleManagedEndpointIsDiscardedAndFallsBackToTheConfiguredUrl() throws Exception {
        String freshUrl = startFakeSidecar(200, "{\"status\":\"UP\"}");
        when(codeArtifact.mavenUrl()).thenReturn(Optional.of(freshUrl));
        when(codeArtifact.mavenToken()).thenReturn(Optional.of("alice:s3cr3t"));
        ReposiliteSidecarManager manager = manager();
        setField(manager, "resolvedUrl", "http://127.0.0.1:1");
        setField(manager, "containerId", "stale-reposilite");

        assertEquals(freshUrl, manager.ensureReady());

        verify(lifecycleManager).stopAndRemove("stale-reposilite", null);
        assertNull(getField(manager, "containerId"));
        verifyNoInteractions(containerBuilder);
    }

    @Test
    void isStartedIsFalseForAManagedContainerThatWasNeverStartedAndNeverStartsOneItself() {
        when(codeArtifact.mavenUrl()).thenReturn(Optional.empty());
        ReposiliteSidecarManager manager = manager();

        assertFalse(manager.isStarted());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void isStartedIsTrueForAConfiguredUrlEvenBeforeThisProcessEverResolvesIt() {
        // A managed container keeps no volume, so "never started" really does mean "nothing to
        // release." An external, pre-configured instance's lifecycle is independent of this
        // process: it may already hold real data from an earlier Floci run, so this process not
        // having resolved it yet must not be read the same way.
        when(codeArtifact.mavenUrl()).thenReturn(Optional.of("http://reposilite.internal:8080"));
        ReposiliteSidecarManager manager = manager();

        assertTrue(manager.isStarted());
        verifyNoInteractions(containerBuilder, lifecycleManager);
    }

    @Test
    void stopManagedContainersStopsAndForgetsTheManagedContainer() throws Exception {
        ReposiliteSidecarManager manager = manager();
        setField(manager, "containerId", "running-reposilite");

        manager.stopManagedContainers();

        verify(lifecycleManager).stopAndRemoveStrict("running-reposilite", null);
    }

    @Test
    void stopManagedContainersIsANoOpWhenNothingWasEverStarted() {
        ReposiliteSidecarManager manager = manager();

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void successfulStopPreventsUnusedRepositoryReleaseFromContactingTheRemovedSidecar() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeSidecar.createContext("/", exchange -> {
            requests.incrementAndGet();
            byte[] response = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(response);
            }
        });
        fakeSidecar.start();
        when(codeArtifact.mavenUrl()).thenReturn(Optional.empty());
        ReposiliteSidecarManager manager = manager();
        setField(manager, "containerId", "removed-reposilite");
        setField(manager, "resolvedUrl", "http://127.0.0.1:" + fakeSidecar.getAddress().getPort());
        ReposiliteSidecarClient client = new ReposiliteSidecarClient(manager, JacksonConfig.jsonMapper());

        manager.stopManagedContainers();
        client.releaseRepository("unused-maven-repository");

        assertEquals(0, requests.get());
        assertFalse(manager.isStarted());
        assertNull(getField(manager, "containerId"));
        assertNull(getField(manager, "resolvedUrl"));
        verifyNoInteractions(containerBuilder);
    }

    @Test
    void successfulStopIsIdempotent() throws Exception {
        ReposiliteSidecarManager manager = manager();
        setField(manager, "containerId", "removed-reposilite");
        setField(manager, "resolvedUrl", "http://127.0.0.1:1");

        manager.stopManagedContainers();
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).stopAndRemoveStrict("removed-reposilite", null);
    }

    @Test
    void failedStopRetainsTheManagedEndpointForCleanupRetry() throws Exception {
        DockerClient docker = mock(DockerClient.class);
        ContainerLifecycleManager lifecycle = new ContainerLifecycleManager(docker, docker, null, null, null);
        StopContainerCmd stop = mock(StopContainerCmd.class);
        when(docker.stopContainerCmd("retained-reposilite")).thenReturn(stop);
        when(stop.withTimeout(5)).thenReturn(stop);
        RemoveContainerCmd remove = mock(RemoveContainerCmd.class);
        when(docker.removeContainerCmd("retained-reposilite")).thenReturn(remove);
        when(remove.withForce(true)).thenReturn(remove);
        ReposiliteSidecarManager manager = new ReposiliteSidecarManager(
                containerBuilder, lifecycle, config, "unused-managed-secret", mock(BackendNetworks.class));
        setField(manager, "containerId", "retained-reposilite");
        setField(manager, "resolvedUrl", "http://127.0.0.1:1");
        IllegalStateException failure = new IllegalStateException("cleanup failed");
        doThrow(failure).doNothing().when(remove).exec();

        assertEquals(failure, assertThrows(IllegalStateException.class, manager::stopManagedContainers).getCause());
        assertEquals("retained-reposilite", getField(manager, "containerId"));
        assertEquals("http://127.0.0.1:1", getField(manager, "resolvedUrl"));
        assertTrue(manager.isStarted());
        manager.stopManagedContainers();
        verify(remove, times(2)).exec();
        assertFalse(manager.isStarted());
        assertNull(getField(manager, "containerId"));
    }

    @Test
    void stoppingManagedContainersPreservesAnExternalEndpoint() throws Exception {
        String url = startFakeSidecar(200, "{\"status\":\"UP\"}");
        when(codeArtifact.mavenUrl()).thenReturn(Optional.of(url));
        when(codeArtifact.mavenToken()).thenReturn(Optional.of("alice:s3cr3t"));
        ReposiliteSidecarManager manager = manager();
        assertEquals(url, manager.ensureReady());

        manager.stopManagedContainers();

        assertTrue(manager.isStarted());
        assertEquals(url, manager.ensureReady());
        verifyNoInteractions(lifecycleManager, containerBuilder);
    }

    /**
     * The managed Reposilite container is published on loopback only, as Verdaccio, pypiserver and BaGetter are: it
     * trusts its own bootstrap token alone, so an every-interface binding would expose it to anyone who can reach
     * the host. It carries the CodeArtifact service, owner and run labels, so its deployment can be told from another's.
     */
    @Test
    void managedContainerIsLoopbackOnlyAndCarriesServiceOwnerAndRunLabels() {
        EmulatorConfig deepConfig = managedConfig("reposilite-ns");
        when(lifecycleManager.createAndStart(any(ContainerSpec.class))).thenThrow(new IllegalStateException("no Docker"));
        ReposiliteSidecarManager manager = realManager(deepConfig);

        assertThrows(IllegalStateException.class, manager::ensureReady);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(spec.capture());
        assertEquals(List.of(8080), spec.getValue().loopbackPortBindings());
        Map<String, String> labels = spec.getValue().labels();
        assertEquals("codeartifact", labels.get(ContainerStorageHelper.SERVICE_LABEL));
        assertEquals(ContainerStorageHelper.ownerIdentity(deepConfig), labels.get(ContainerStorageHelper.OWNER_LABEL));
        assertTrue(labels.containsKey("io.floci.codeartifact.run"), labels.toString());
    }

    /**
     * Reposilite joins CodeArtifact's backend network, or the network its docker-network key names, as the network's
     * member, chosen only once a stale container under the fixed name is gone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"", "ops-network"})
    void managedContainerJoinsCodeArtifactsBackendNetworkUnlessTheKeyNamesAnother(String configured) {
        Optional<String> key = configured.isEmpty() ? Optional.empty() : Optional.of(configured);
        String expected = configured.isEmpty() ? "floci-aws-reposilite-ns-backend-codeartifact" : configured;
        EmulatorConfig deepConfig = managedConfig("reposilite-ns");
        when(deepConfig.services().codeartifact().dockerNetwork()).thenReturn(key);
        when(lifecycleManager.createAndStart(any(ContainerSpec.class))).thenThrow(new IllegalStateException("no Docker"));
        BackendNetworks networks = mock(BackendNetworks.class);
        when(networks.network("codeartifact", key)).thenReturn(expected);
        ContainerBuilder realBuilder = new ContainerBuilder(
                deepConfig, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        ReposiliteSidecarManager manager = new ReposiliteSidecarManager(realBuilder, lifecycleManager, deepConfig,
                "unused-managed-secret", networks);

        assertThrows(IllegalStateException.class, manager::ensureReady);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        InOrder order = inOrder(lifecycleManager, networks);
        order.verify(lifecycleManager)
                .removeIfOwnedExistsStrict("floci-aws-reposilite-ns-reposilite", false, "reposilite-ns");
        order.verify(networks).network("codeartifact", key);
        order.verify(lifecycleManager).createAndStart(spec.capture());
        assertEquals(expected, spec.getValue().networkMode());
        assertEquals("codeartifact", spec.getValue().labels().get(BackendNetworks.MEMBER_LABEL));
    }

    /** The stale container under the fixed name is removed only after its namespace ownership is confirmed. */
    @Test
    void staleContainerIsRemovedOnlyWhenOwned() {
        EmulatorConfig deepConfig = managedConfig("reposilite-ns");
        when(lifecycleManager.createAndStart(any(ContainerSpec.class))).thenThrow(new IllegalStateException("no Docker"));
        ReposiliteSidecarManager manager = realManager(deepConfig);

        assertThrows(IllegalStateException.class, manager::ensureReady);

        verify(lifecycleManager).removeIfOwnedExistsStrict("floci-aws-reposilite-ns-reposilite", false, "reposilite-ns");
        verify(lifecycleManager, never()).removeIfExists(anyString());
        verify(lifecycleManager, never()).removeIfExistsStrict(anyString(), anyBoolean());
    }

    /** The managed container carries a memory and CPU bound only when one is configured, as the per-repository ones do. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void managedContainerCarriesOnlyConfiguredLimits(boolean bounded) {
        EmulatorConfig deepConfig = managedConfig("reposilite-ns");
        when(deepConfig.services().codeartifact().mavenContainerMemoryMb())
                .thenReturn(bounded ? Optional.of(512) : Optional.empty());
        when(deepConfig.services().codeartifact().mavenContainerCpuUnits())
                .thenReturn(bounded ? Optional.of(512) : Optional.empty());
        when(lifecycleManager.createAndStart(any(ContainerSpec.class))).thenThrow(new IllegalStateException("no Docker"));
        ReposiliteSidecarManager manager = realManager(deepConfig);

        assertThrows(IllegalStateException.class, manager::ensureReady);

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).createAndStart(spec.capture());
        assertEquals(bounded ? Long.valueOf(512L * 1024 * 1024) : null, spec.getValue().memoryBytes());
        assertEquals(bounded ? Long.valueOf(500_000_000L) : null, spec.getValue().nanoCpus());
    }

    @ParameterizedTest
    @CsvSource({"maven-container-memory-mb,0", "maven-container-memory-mb,-1",
            "maven-container-cpu-units,0", "maven-container-cpu-units,-1"})
    void invalidLimitCannotRemoveTheStaleContainerOrCreateOne(String property, int limit) {
        EmulatorConfig deepConfig = managedConfig("reposilite-ns");
        when(deepConfig.services().codeartifact().mavenContainerMemoryMb())
                .thenReturn(property.endsWith("memory-mb") ? Optional.of(limit) : Optional.empty());
        when(deepConfig.services().codeartifact().mavenContainerCpuUnits())
                .thenReturn(property.endsWith("cpu-units") ? Optional.of(limit) : Optional.empty());
        ReposiliteSidecarManager manager = realManager(deepConfig);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, manager::ensureReady);

        assertTrue(failure.getMessage().contains("floci.services.codeartifact." + property));
        verifyNoInteractions(lifecycleManager);
    }

    private EmulatorConfig managedConfig(String namespace) {
        EmulatorConfig deepConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(deepConfig.services().codeartifact().mavenUrl()).thenReturn(Optional.empty());
        when(deepConfig.services().codeartifact().mavenImage()).thenReturn("dzikoysk/reposilite:3.6.3");
        when(deepConfig.docker().network()).thenReturn(Optional.empty());
        when(deepConfig.docker().resourceNamespace()).thenReturn(Optional.of(namespace));
        when(deepConfig.docker().logMaxSize()).thenReturn("10m");
        when(deepConfig.docker().logMaxFile()).thenReturn("3");
        when(deepConfig.port()).thenReturn(4566);
        return deepConfig;
    }

    private ReposiliteSidecarManager realManager(EmulatorConfig deepConfig) {
        ContainerBuilder realBuilder = new ContainerBuilder(
                deepConfig, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        return new ReposiliteSidecarManager(realBuilder, lifecycleManager, deepConfig, "unused-managed-secret",
                mock(BackendNetworks.class));
    }

    private ReposiliteSidecarManager manager() {
        return new ReposiliteSidecarManager(containerBuilder, lifecycleManager, config, "unused-managed-secret",
                mock(BackendNetworks.class));
    }

    private static EmulatorConfig config(EmulatorConfig.CodeArtifactServiceConfig codeArtifact) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        when(config.services()).thenReturn(services);
        when(services.codeartifact()).thenReturn(codeArtifact);
        return config;
    }

    private String startFakeSidecar(int status, String healthBody) throws IOException {
        fakeSidecar = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        fakeSidecar.createContext("/api/status/health", exchange -> {
            byte[] bytes = healthBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        fakeSidecar.start();
        return "http://127.0.0.1:" + fakeSidecar.getAddress().getPort();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
