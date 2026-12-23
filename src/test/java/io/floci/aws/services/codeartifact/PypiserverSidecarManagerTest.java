package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.PerKeyContainerPool;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Checks that the manager implements {@link ContainerTeardown} and stops tracked containers on
 * reset, nuke, and shutdown after their in-flight requests complete. Containers are seeded into
 * the pool by reflection, so these tests need no Docker daemon.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PypiserverSidecarManagerTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);

    @Test
    void implementsContainerTeardownSoStateResetAndNukeCanFindIt() {
        assertInstanceOf(ContainerTeardown.class, manager());
    }

    @Test
    void stopManagedContainersStopsEveryContainerThePoolIsTracking() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", "http://127.0.0.1:1");
        seedPooledContainer(manager, "pypi-repo-2", "tracked-pypiserver-2", "http://127.0.0.1:1");

        manager.stopManagedContainers();

        verify(lifecycleManager).stopAndRemoveStrict("tracked-pypiserver-1", null);
        verify(lifecycleManager).stopAndRemoveStrict("tracked-pypiserver-2", null);
    }

    @Test
    void releaseDefersContainerStopUntilAnInFlightUseEnds() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", "http://127.0.0.1:1");
        PypiserverSidecarClient client = new PypiserverSidecarClient(manager, JacksonConfig.jsonMapper());
        client.registerRepository("pypi-repo-1");
        client.beginUse("pypi-repo-1");

        try {
            client.release("pypi-repo-1");
            verifyNoInteractions(lifecycleManager);
        } finally {
            client.endUse("pypi-repo-1");
        }

        verify(lifecycleManager).stopAndRemoveStrict("tracked-pypiserver-1", null);
    }

    /**
     * pypi-server installs no SIGTERM handler, so without an init process as PID 1 it ignores the
     * stop request and every stop waits out the whole timeout. The start is failed right after the
     * create, so the test needs neither Docker nor a health endpoint.
     */
    @Test
    void containerRunsUnderAnInitProcessSoAStopEndsItAtOnce() {
        EmulatorConfig deepConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(deepConfig.services().codeartifact().pypiImage()).thenReturn("pypiserver/pypiserver:v2.4.2");
        when(deepConfig.docker().network()).thenReturn(Optional.empty());
        when(deepConfig.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(deepConfig.docker().logMaxSize()).thenReturn("10m");
        when(deepConfig.docker().logMaxFile()).thenReturn("3");
        ContainerBuilder realBuilder = new ContainerBuilder(
                deepConfig, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        when(lifecycleManager.startCreated(any(), any())).thenThrow(new IllegalStateException("no Docker here"));
        PypiserverSidecarManager manager = new PypiserverSidecarManager(realBuilder, lifecycleManager, deepConfig,
                new CodeArtifactContainerRuns(lifecycleManager, deepConfig).containers(), mock(BackendNetworks.class));

        assertThrows(IllegalStateException.class, () -> manager.ensureReady("pypi-repo-1", "http://localhost:4566"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertTrue(spec.getValue().init());
    }

    @Test
    void stopManagedContainersIsANoOpWhenNothingWasEverStarted() {
        PypiserverSidecarManager manager = manager();

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    private PypiserverSidecarManager manager() {
        return new PypiserverSidecarManager(containerBuilder, lifecycleManager, config,
                new CodeArtifactContainerRuns(lifecycleManager, config).containers(), mock(BackendNetworks.class));
    }

    @SuppressWarnings("unchecked")
    private static void seedPooledContainer(PypiserverSidecarManager manager, String key, String containerId,
                                              String url) throws Exception {
        Field poolField = PypiserverSidecarManager.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        PerKeyContainerPool pool = (PerKeyContainerPool) poolField.get(manager);

        Field containersField = PerKeyContainerPool.class.getDeclaredField("containers");
        containersField.setAccessible(true);
        ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer> containers =
                (ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer>) containersField.get(pool);
        containers.put(key, new PerKeyContainerPool.StartedContainer(containerId, url));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void containerSpecCarriesOnlyConfiguredLimits(boolean bounded) {
        EmulatorConfig deepConfig = limitedConfig(bounded ? Optional.of(512) : Optional.empty(),
                bounded ? Optional.of(512) : Optional.empty());
        when(lifecycleManager.startCreated(any(), any())).thenThrow(new IllegalStateException("no Docker here"));
        PypiserverSidecarManager manager = realManager(deepConfig);

        assertThrows(IllegalStateException.class, () -> manager.ensureReady("pypi-repo-1", "http://localhost:4566"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(bounded ? Long.valueOf(512L * 1024 * 1024) : null, spec.getValue().memoryBytes());
        assertEquals(bounded ? Long.valueOf(500_000_000L) : null, spec.getValue().nanoCpus());
        assertEquals(List.of(8080), spec.getValue().loopbackPortBindings());
        assertTrue(spec.getValue().init());
        assertTrue(spec.getValue().env().contains("GUNICORN_CMD_ARGS=--workers 2 --worker-class gevent --timeout 0"));
        assertEquals("gunicorn", spec.getValue().cmd().get(spec.getValue().cmd().indexOf("--server") + 1));
    }

    @ParameterizedTest
    @CsvSource({"pypi-container-memory-mb,0", "pypi-container-memory-mb,-1",
            "pypi-container-cpu-units,0", "pypi-container-cpu-units,-1"})
    void invalidLimitCannotRemoveLeftoversOrCreateAContainer(String property, int limit) {
        EmulatorConfig deepConfig = property.endsWith("memory-mb")
                ? limitedConfig(Optional.of(limit), Optional.empty())
                : limitedConfig(Optional.empty(), Optional.of(limit));
        PypiserverSidecarManager manager = realManager(deepConfig);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> manager.ensureReady("pypi-repo-1", "http://localhost:4566"));

        assertTrue(failure.getMessage().contains("floci.services.codeartifact." + property));
        // No leftover reconcile (it lists containers through the lifecycle manager) and no create.
        verifyNoInteractions(lifecycleManager);
    }

    private EmulatorConfig limitedConfig(Optional<Integer> memoryMb, Optional<Integer> cpuUnits) {
        EmulatorConfig deepConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(deepConfig.services().codeartifact().pypiImage()).thenReturn("pypiserver/pypiserver:v2.4.2");
        when(deepConfig.services().codeartifact().pypiContainerMemoryMb()).thenReturn(memoryMb);
        when(deepConfig.services().codeartifact().pypiContainerCpuUnits()).thenReturn(cpuUnits);
        when(deepConfig.docker().network()).thenReturn(Optional.empty());
        when(deepConfig.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(deepConfig.docker().logMaxSize()).thenReturn("10m");
        when(deepConfig.docker().logMaxFile()).thenReturn("3");
        return deepConfig;
    }

    private PypiserverSidecarManager realManager(EmulatorConfig deepConfig) {
        ContainerBuilder realBuilder = new ContainerBuilder(
                deepConfig, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        return new PypiserverSidecarManager(realBuilder, lifecycleManager, deepConfig,
                new CodeArtifactContainerRuns(lifecycleManager, deepConfig).containers(), mock(BackendNetworks.class));
    }
}
