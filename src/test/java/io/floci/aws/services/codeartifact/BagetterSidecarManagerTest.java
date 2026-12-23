package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.BackendNetworks;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.PerKeyContainerPool;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Checks teardown wiring and use leases without a Docker daemon. Containers are seeded directly
 * into the pool; the manager must defer deletion while a request is active and retain failed
 * removal for a later teardown retry.
 */
class BagetterSidecarManagerTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);

    @Test
    void implementsContainerTeardownSoStateResetAndNukeCanFindIt() {
        assertInstanceOf(ContainerTeardown.class, manager());
    }

    @Test
    void stopManagedContainersStopsEveryContainerThePoolIsTracking() throws Exception {
        BagetterSidecarManager manager = manager();
        seedPooledContainer(manager, "nuget-repo-1", "tracked-bagetter-1", "http://127.0.0.1:1");
        seedPooledContainer(manager, "nuget-repo-2", "tracked-bagetter-2", "http://127.0.0.1:1");

        manager.stopManagedContainers();

        verify(lifecycleManager).stopAndRemoveStrict("tracked-bagetter-1", null);
        verify(lifecycleManager).stopAndRemoveStrict("tracked-bagetter-2", null);
    }

    @Test
    void stopManagedContainersIsANoOpWhenNothingWasEverStarted() {
        BagetterSidecarManager manager = manager();

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void releaseWaitsForTheLastNugetRequestBeforeStoppingItsContainer() throws Exception {
        BagetterSidecarManager manager = manager();
        seedPooledContainer(manager, "nuget-repo-1", "tracked-bagetter-1", "http://127.0.0.1:1");
        RepositorySidecarManager client = new BagetterSidecarClient(manager, JacksonConfig.jsonMapper(),
                HttpClient.newHttpClient());
        client.registerRepository("nuget-repo-1");
        client.beginUse("nuget-repo-1");

        client.release("nuget-repo-1");
        verifyNoInteractions(lifecycleManager);
        assertThrows(IllegalStateException.class, () -> client.beginUse("nuget-repo-1"));

        client.endUse("nuget-repo-1");
        verify(lifecycleManager).stopAndRemoveStrict("tracked-bagetter-1", null);
    }

    @Test
    void failedRemovalRemainsRetryableAfterTheLastUse() throws Exception {
        BagetterSidecarManager manager = manager();
        seedPooledContainer(manager, "nuget-repo-1", "tracked-bagetter-1", "http://127.0.0.1:1");
        manager.registerRepository("nuget-repo-1");
        manager.beginUse("nuget-repo-1");
        manager.release("nuget-repo-1");
        doThrow(new IllegalStateException("Docker unavailable")).doNothing().when(lifecycleManager)
                .stopAndRemoveStrict("tracked-bagetter-1", null);

        assertDoesNotThrow(() -> manager.endUse("nuget-repo-1"));
        assertTrue(manager.isRunning("nuget-repo-1"));
        assertThrows(IllegalStateException.class, () -> manager.beginUse("nuget-repo-1"));
        assertThrows(IllegalStateException.class, () -> manager.endUse("nuget-repo-1"));

        manager.stopManagedContainers();
        assertFalse(manager.isRunning("nuget-repo-1"));
        verify(lifecycleManager, times(2)).stopAndRemoveStrict("tracked-bagetter-1", null);
    }

    @Test
    void teardownKeepsAnActiveUseUntilTheRequestFinishes() throws Exception {
        BagetterSidecarManager manager = manager();
        seedPooledContainer(manager, "nuget-repo-1", "tracked-bagetter-1", "http://127.0.0.1:1");
        manager.registerRepository("nuget-repo-1");
        manager.beginUse("nuget-repo-1");

        manager.stopManagedContainers();
        verifyNoInteractions(lifecycleManager);
        assertThrows(IllegalStateException.class, () -> manager.beginUse("nuget-repo-1"));

        manager.endUse("nuget-repo-1");
        verify(lifecycleManager).stopAndRemoveStrict("tracked-bagetter-1", null);
    }

    /** The nuget container carries a memory and CPU bound only when one is configured (as npm's and pypi's do). */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void containerSpecCarriesOnlyConfiguredLimits(boolean bounded) {
        EmulatorConfig deepConfig = limitedConfig(bounded ? Optional.of(512) : Optional.empty(),
                bounded ? Optional.of(512) : Optional.empty());
        when(lifecycleManager.create(any(ContainerSpec.class))).thenThrow(new IllegalStateException("no Docker here"));
        BagetterSidecarManager manager = realManager(deepConfig);

        assertThrows(IllegalStateException.class, () -> manager.ensureReady("nuget-repo-1", "http://nuget.invalid"));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycleManager).create(spec.capture());
        assertEquals(bounded ? Long.valueOf(512L * 1024 * 1024) : null, spec.getValue().memoryBytes());
        assertEquals(bounded ? Long.valueOf(500_000_000L) : null, spec.getValue().nanoCpus());
        assertEquals(List.of(8080), spec.getValue().loopbackPortBindings());
    }

    @ParameterizedTest
    @CsvSource({"nuget-container-memory-mb,0", "nuget-container-memory-mb,-1",
            "nuget-container-cpu-units,0", "nuget-container-cpu-units,-1"})
    void invalidLimitCannotRemoveLeftoversOrCreateAContainer(String property, int limit) {
        EmulatorConfig deepConfig = property.endsWith("memory-mb")
                ? limitedConfig(Optional.of(limit), Optional.empty())
                : limitedConfig(Optional.empty(), Optional.of(limit));
        BagetterSidecarManager manager = realManager(deepConfig);

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> manager.ensureReady("nuget-repo-1", "http://nuget.invalid"));

        assertTrue(failure.getMessage().contains("floci.services.codeartifact." + property));
        verifyNoInteractions(lifecycleManager);
    }

    private EmulatorConfig limitedConfig(Optional<Integer> memoryMb, Optional<Integer> cpuUnits) {
        EmulatorConfig deepConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(deepConfig.services().codeartifact().nugetImage()).thenReturn("bagetter/bagetter:1.6.5");
        when(deepConfig.services().codeartifact().nugetContainerMemoryMb()).thenReturn(memoryMb);
        when(deepConfig.services().codeartifact().nugetContainerCpuUnits()).thenReturn(cpuUnits);
        when(deepConfig.docker().network()).thenReturn(Optional.empty());
        when(deepConfig.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(deepConfig.docker().logMaxSize()).thenReturn("10m");
        when(deepConfig.docker().logMaxFile()).thenReturn("3");
        return deepConfig;
    }

    private BagetterSidecarManager realManager(EmulatorConfig deepConfig) {
        ContainerBuilder realBuilder = new ContainerBuilder(
                deepConfig, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        return new BagetterSidecarManager(realBuilder, lifecycleManager, deepConfig,
                new CodeArtifactContainerRuns(lifecycleManager, deepConfig).containers(), mock(BackendNetworks.class));
    }

    private BagetterSidecarManager manager() {
        return new BagetterSidecarManager(containerBuilder, lifecycleManager, config,
                new CodeArtifactContainerRuns(lifecycleManager, config).containers(), mock(BackendNetworks.class));
    }

    @SuppressWarnings("unchecked")
    private static void seedPooledContainer(BagetterSidecarManager manager, String key, String containerId,
                                              String url) throws Exception {
        Field poolField = BagetterSidecarManager.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        PerKeyContainerPool pool = (PerKeyContainerPool) poolField.get(manager);

        Field containersField = PerKeyContainerPool.class.getDeclaredField("containers");
        containersField.setAccessible(true);
        ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer> containers =
                (ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer>) containersField.get(pool);
        containers.put(key, new PerKeyContainerPool.StartedContainer(containerId, url));
    }
}
