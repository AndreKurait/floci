package io.floci.aws.services.floci.duck;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testutil.SharedDaemon;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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

class FlociDuckManagerTest {

    @Test
    void configuredUrlDoesNotStartAContainer() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.of("http://duck.example.test"));
        ContainerBuilder builder = mock(ContainerBuilder.class);
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        FlociDuckManager manager = new FlociDuckManager(
                builder, lifecycle, mock(ContainerDetector.class), config);

        assertEquals("http://duck.example.test", manager.ensureReady());
        verifyNoInteractions(builder, lifecycle);
    }

    @Test
    void stopManagedContainersStopsAndForgetsTheManagedContainerOnce() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        FlociDuckManager manager = new FlociDuckManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerDetector.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        setField(manager, "resolvedUrl", "http://127.0.0.1:1");
        setField(manager, "containerId", "running-duck");

        manager.stopManagedContainers();
        manager.stopManagedContainers();

        verify(lifecycle, times(1)).stopAndRemoveStrict("running-duck", null);
        assertNull(getField(manager, "resolvedUrl"));
        assertNull(getField(manager, "containerId"));
    }

    @Test
    void stopManagedContainersKeepsTheIdAndDropsTheUrlWhenDockerCouldNotRemoveIt() throws Exception {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        FlociDuckManager manager = new FlociDuckManager(mock(ContainerBuilder.class), lifecycle,
                mock(ContainerDetector.class), mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        setField(manager, "resolvedUrl", "http://127.0.0.1:1");
        setField(manager, "containerId", "stuck-duck");
        doThrow(new IllegalStateException("still running")).when(lifecycle).stopAndRemoveStrict("stuck-duck", null);

        assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        assertEquals("stuck-duck", getField(manager, "containerId"));
        assertNull(getField(manager, "resolvedUrl"), "ensureReady returns a cached URL without probing it");
    }

    @Test
    void stopManagedContainersLeavesAPreConfiguredUrlAlone() throws Exception {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.of("http://duck.example.test"));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        FlociDuckManager manager = new FlociDuckManager(
                mock(ContainerBuilder.class), lifecycle, mock(ContainerDetector.class), config);
        manager.ensureReady();

        manager.stopManagedContainers();

        assertEquals("http://duck.example.test", getField(manager, "resolvedUrl"));
        verifyNoInteractions(lifecycle);
    }

    @Test
    void aConfiguredUrlWithoutASchemeIsUnavailableRatherThanAnError() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.of("duck-host"));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        FlociDuckManager manager = new FlociDuckManager(
                mock(ContainerBuilder.class), lifecycle, mock(ContainerDetector.class), config);

        assertFalse(manager.isAvailable());
        verifyNoInteractions(lifecycle);
    }

    @Test
    void containerUsesInitAndKeepsTheBackendPortOnLoopback() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.empty());
        when(config.services().duck().defaultImage()).thenReturn("duck-test-image");
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        ContainerBuilder builder = new ContainerBuilder(
                config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        IllegalStateException unavailable = new IllegalStateException("no Docker in this unit test");
        when(lifecycle.createAndStart(any())).thenThrow(unavailable);
        FlociDuckManager manager = new FlociDuckManager(
                builder, lifecycle, mock(ContainerDetector.class), config);

        assertSame(unavailable, assertThrows(IllegalStateException.class, manager::ensureReady));

        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).createAndStart(spec.capture());
        assertTrue(spec.getValue().init());
        assertEquals(0, spec.getValue().portBindings().get(3000));
        assertEquals(List.of(3000), spec.getValue().loopbackPortBindings());
        assertEquals("duck", spec.getValue().labels().get(ContainerStorageHelper.SERVICE_LABEL),
                "the sidecar's service names it in floci.docker.service-memory-mb");
        assertEquals(ContainerStorageHelper.ownerIdentity(config),
                spec.getValue().labels().get(ContainerStorageHelper.OWNER_LABEL),
                "the next start removes a left over container by its owner");
    }

    // Catches: two Flocis on one Docker daemon removing each other's floci-duck at every start.
    @Test
    void aStartFailsOnAnotherFlocisContainerAndLeavesItAlone() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient docker = SharedDaemon.holdingAnotherFlocis("floci-aws-duck", "duck");
        FlociDuckManager manager = new FlociDuckManager(mock(ContainerBuilder.class), SharedDaemon.lifecycleOn(docker),
                mock(ContainerDetector.class), config);

        SharedDaemon.assertRefusesToStart(docker, "floci-aws-duck", manager::ensureReady);
    }

    // Catches: the first start after an update failing until the user removes the floci-duck the version before left.
    @ParameterizedTest
    @ValueSource(strings = {"floci-aws-duck", "floci-duck"})
    void aStartReplacesTheContainerFromBeforeOwnerLabels(String name) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        DockerClient docker = SharedDaemon.holding(name, Map.of(ContainerStorageHelper.SERVICE_LABEL, "duck"));
        ContainerBuilder builder = mock(ContainerBuilder.class);
        when(builder.newContainer(any())).thenThrow(new IllegalStateException("the name is free"));
        FlociDuckManager manager = new FlociDuckManager(builder, SharedDaemon.lifecycleOn(docker),
                mock(ContainerDetector.class), config);

        assertThrows(IllegalStateException.class, manager::ensureReady);

        verify(docker).removeContainerCmd(SharedDaemon.HELD_ID);
    }

    /** The container holds no S3 credential of its own; each request names the one its S3 calls sign with. */
    @Test
    void theContainerHoldsNoS3CredentialOfItsOwn() {
        List<String> env = startedEnv("duck-secret");

        assertFalse(env.stream().anyMatch(entry -> entry.startsWith("FLOCI_DUCK_S3_ACCESS_KEY=")
                || entry.startsWith("FLOCI_DUCK_S3_SECRET_KEY=")), env.toString());
        assertTrue(env.stream().anyMatch(entry -> entry.startsWith("FLOCI_DUCK_S3_REGION=")), env.toString());
    }

    @Test
    void containerGetsTheConfiguredToken() {
        assertTrue(startedEnv("duck-secret").contains("FLOCI_DUCK_TOKEN=duck-secret"));
    }

    /**
     * With no token set, the container Floci starts still requires one, the token Floci mints for the process:
     * floci-duck's API takes SQL and S3 credentials of the caller's choosing, so nothing but Floci may call it.
     */
    @Test
    void aContainerStartedWithNoTokenSetRequiresOneFlociMintsForTheProcess() {
        EmulatorConfig config = containerConfig(null);
        FlociDuckManager manager = startedManager(config);
        String token = manager.token().orElseThrow();
        List<String> env = startedSpec(config, manager).env();

        assertTrue(env.contains("FLOCI_DUCK_TOKEN=" + token), env.toString());
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"), "32 bytes as base64url: " + token.length());
        // The same token for the process, and another one for another process.
        assertEquals(token, manager.token().orElseThrow());
        assertNotEquals(token, startedManager(containerConfig(null)).token().orElseThrow());
    }

    /** A floci-duck at a configured URL that the operator started without a token is sent none, as before. */
    @Test
    void aConfiguredUrlWithNoTokenIsSentNone() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.of("http://duck.example.test"));
        when(config.services().duck().token()).thenReturn(Optional.empty());
        FlociDuckManager manager = new FlociDuckManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(ContainerDetector.class), config);

        assertEquals(Optional.empty(), manager.token());
        when(config.services().duck().token()).thenReturn(Optional.of("shared-secret"));
        assertEquals(Optional.of("shared-secret"), manager.token());
    }

    @Test
    void aBlankOrUnsendableTokenStopsTheStartWithoutQuotingIt() {
        for (String token : List.of(" ", "\t", "duck secret", "duck-secret\r\nX-Injected: 1", "duck-sécret")) {
            EmulatorConfig config = containerConfig(token);
            ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
            FlociDuckManager manager = new FlociDuckManager(new ContainerBuilder(
                    config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class)),
                    lifecycle, mock(ContainerDetector.class), config);

            IllegalStateException refused = assertThrows(IllegalStateException.class, manager::ensureReady);
            assertTrue(refused.getMessage().contains("floci.services.duck.token"), refused.getMessage());
            if (!token.isBlank()) {
                assertFalse(refused.getMessage().contains(token.strip()), refused.getMessage());
            }
            assertTrue(refused.getCause() == null);
            verifyNoInteractions(lifecycle);
        }
    }

    private static EmulatorConfig containerConfig(String token) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().duck().url()).thenReturn(Optional.empty());
        when(config.services().duck().defaultImage()).thenReturn("duck-test-image");
        when(config.services().duck().token()).thenReturn(Optional.ofNullable(token));
        when(config.docker().network()).thenReturn(Optional.empty());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(config.docker().logMaxSize()).thenReturn("10m");
        when(config.docker().logMaxFile()).thenReturn("3");
        return config;
    }

    private static List<String> startedEnv(String token) {
        EmulatorConfig config = containerConfig(token);
        return startedSpec(config, startedManager(config)).env();
    }

    /** A manager whose container start fails after its spec is built, there being no Docker in this unit test. */
    private static FlociDuckManager startedManager(EmulatorConfig config) {
        ContainerBuilder builder = new ContainerBuilder(
                config, mock(DockerHostResolver.class), mock(EmbeddedDnsServer.class));
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.createAndStart(any())).thenThrow(new IllegalStateException("no Docker in this unit test"));
        return new FlociDuckManager(builder, lifecycle, mock(ContainerDetector.class), config);
    }

    /** The spec {@code manager}'s first start builds. */
    private static ContainerSpec startedSpec(EmulatorConfig config, FlociDuckManager manager) {
        assertThrows(IllegalStateException.class, manager::ensureReady);
        ContainerLifecycleManager lifecycle = (ContainerLifecycleManager) readField(manager, "lifecycleManager");
        ArgumentCaptor<ContainerSpec> spec = ArgumentCaptor.forClass(ContainerSpec.class);
        verify(lifecycle).createAndStart(spec.capture());
        return spec.getValue();
    }

    private static Object readField(Object target, String name) {
        try {
            return getField(target, name);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
