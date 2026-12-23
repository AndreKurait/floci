package io.floci.aws.services.lambda.launcher;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.core.common.docker.DockerExitEvents;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.lambda.LambdaLayerService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServerFactory;
import io.floci.core.docker.DockerHostResolver;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tests for the configurable Lambda container/code-volume name prefix
 * ({@code floci.services.lambda.container-name-prefix}). Plain {@code mock()} rather than the
 * Mockito extension, for the same strict-stubbing reason as
 * {@link ContainerLauncherVolumeNamingTest}.
 */
class ContainerLauncherNamePrefixTest {

    @Test
    void fallsBackToThisEmulatorsPrefixWhenUnsetOrBlank() {
        assertEquals("floci-aws", ContainerLauncher.resolveContainerNamePrefix(config(null)));
        assertEquals("floci-aws", ContainerLauncher.resolveContainerNamePrefix(config("   ")));
    }

    @Test
    void usesConfiguredPrefixWhenDockerSafe() {
        assertEquals("acme", ContainerLauncher.resolveContainerNamePrefix(config("acme")));
        assertEquals("acme_v1.0", ContainerLauncher.resolveContainerNamePrefix(config(" acme_v1.0 ")));
    }

    @Test
    void fallsBackToThisEmulatorsPrefixWhenNotDockerSafe() {
        // Docker names must start alphanumeric and allow only [A-Za-z0-9_.-] after that.
        assertEquals("floci-aws", ContainerLauncher.resolveContainerNamePrefix(config("-leading-dash")));
        assertEquals("floci-aws", ContainerLauncher.resolveContainerNamePrefix(config("has space")));
        assertEquals("floci-aws", ContainerLauncher.resolveContainerNamePrefix(config("has:colon")));
    }

    @Test
    void codeVolumeNamesCarryThePrefixAndTheNamespace() {
        assertEquals("floci-aws-code-", ContainerLauncher.codeVolumeNamePrefix(config(null, null)));
        assertEquals("floci-aws-code-", ContainerLauncher.codeVolumeNamePrefix(config(null, "  ")));
        assertEquals("acme-code-", ContainerLauncher.codeVolumeNamePrefix(config("acme", null)));
        assertEquals("floci-aws-ci1-code-", ContainerLauncher.codeVolumeNamePrefix(config(null, "ci1")));
        assertEquals("acme-ci1-code-", ContainerLauncher.codeVolumeNamePrefix(config("acme", "ci1")));
    }

    @Test
    void theCopyHelpersNameCarriesTheNamespace() {
        assertEquals("floci-aws-ci1-codevol-orders-", copyHelperNamePrefix(config(null, "ci1")));
        assertEquals("floci-aws-codevol-orders-", copyHelperNamePrefix(config(null, null)));
    }

    /** Runs populateCodeVolume up to the helper's spec, and returns the helper's name without its random id. */
    private static String copyHelperNamePrefix(EmulatorConfig config) {
        ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, Answers.RETURNS_SELF);
        when(containerBuilder.newContainer("img")).thenReturn(builder);
        when(builder.build()).thenThrow(new IllegalStateException("stop before Docker"));
        ContainerLauncher launcher = new ContainerLauncher(containerBuilder, mock(ContainerLifecycleManager.class),
                null, null, mock(ContainerLogStreamer.class), mock(ImageResolver.class),
                mock(RuntimeApiServerFactory.class), mock(DockerHostResolver.class), config,
                new RegionResolver("us-east-1", "000000000000"), mock(EcrRegistryManager.class),
                mock(LambdaLayerService.class), mock(LaunchedContainerAwsEnv.class),
                mock(LambdaExecutionRoleCredentials.class), null, null, mock(DockerExitEvents.class));
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("orders");

        assertThrows(IllegalStateException.class, () -> launcher.populateCodeVolume("vol", fn, "img", "tree"));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(builder).withName(name.capture());
        assertTrue(name.getValue().matches(".*-[0-9a-f]{8}"), name.getValue());
        return name.getValue().substring(0, name.getValue().length() - 8);
    }

    private static EmulatorConfig config(String prefix) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.containerNamePrefix()).thenReturn(Optional.ofNullable(prefix));
        return config;
    }

    private static EmulatorConfig config(String prefix, String namespace) {
        EmulatorConfig config = config(prefix);
        EmulatorConfig.DockerConfig docker = mock(EmulatorConfig.DockerConfig.class);
        when(config.docker()).thenReturn(docker);
        when(docker.resourceNamespace()).thenReturn(Optional.ofNullable(namespace));
        return config;
    }
}
