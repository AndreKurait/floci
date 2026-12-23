package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.LambdaEnvironmentKeyAuthorizer;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The check of a function's environment key stands in front of every start of an environment. */
class EnvironmentKeyCheckedLauncherTest {

    private final LambdaRuntimeLauncher delegate = mock(LambdaRuntimeLauncher.class);
    private final LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
    private final LambdaRuntimeLauncher launcher = new EnvironmentKeyCheckedLauncher(delegate, keys);
    private final LambdaFunction function = new LambdaFunction();

    private static ContainerHandle environment(String id) {
        return new ContainerHandle(id, "orders", mock(RuntimeApiServer.class), ContainerState.COLD);
    }

    private void keyRefused() {
        when(keys.invocationRefusal(function)).thenReturn(Optional.of(new AwsException("KMSDisabledException",
                "Lambda was unable to decrypt the environment variables because the KMS key used is disabled.", 502)));
    }

    @Test
    void launchStartsNothingWhileTheKeyIsRefused() {
        keyRefused();

        assertThatThrownBy(() -> launcher.launch(function))
                .isInstanceOfSatisfying(EnvironmentKeyRefusedException.class, refused -> {
                    assertThat(refused.getErrorCode()).isEqualTo("KMSDisabledException");
                    assertThat(refused.getHttpStatus()).isEqualTo(502);
                    assertThat(refused.getMessage()).contains("disabled");
                });
        verifyNoInteractions(delegate);
    }

    @Test
    void launchProvisionedStartsNothingWhileTheKeyIsRefused() {
        keyRefused();

        assertThatThrownBy(() -> launcher.launchProvisioned(function))
                .isInstanceOf(EnvironmentKeyRefusedException.class);
        verify(delegate, never()).launchProvisioned(any());
    }

    @Test
    void launchStartsTheEnvironmentOnceTheKeyIsUsable() {
        ContainerHandle started = environment("started");
        when(keys.invocationRefusal(function)).thenReturn(Optional.empty());
        when(delegate.launch(function)).thenReturn(started);

        assertThat(launcher.launch(function)).isSameAs(started);
    }

    @Test
    void launchProvisionedStartsTheEnvironmentOnceTheKeyIsUsable() {
        ContainerHandle started = environment("started");
        when(keys.invocationRefusal(function)).thenReturn(Optional.empty());
        when(delegate.launchProvisioned(function)).thenReturn(started);

        assertThat(launcher.launchProvisioned(function)).isSameAs(started);
    }

    @Test
    void theKeyIsAskedAtEveryStart() {
        ContainerHandle started = environment("started");
        when(keys.invocationRefusal(function))
                .thenReturn(Optional.of(new AwsException("KMSInvalidStateException", "pending deletion", 502)),
                        Optional.empty());
        when(delegate.launch(function)).thenReturn(started);

        assertThatThrownBy(() -> launcher.launch(function)).isInstanceOf(EnvironmentKeyRefusedException.class);
        assertThat(launcher.launch(function)).isSameAs(started);
    }

    @Test
    void whatIsNotAStartGoesStraightToTheLauncher() {
        ContainerHandle handle = environment("handle");
        List<LambdaFunction> deleted = List.of(function);
        when(delegate.supportsProvisionedConcurrency()).thenReturn(true);
        when(delegate.givesNetworkInterface(function)).thenReturn(true);
        when(delegate.isAlive(handle)).thenReturn(true);

        assertThat(launcher.supportsProvisionedConcurrency()).isTrue();
        assertThat(launcher.givesNetworkInterface(function)).isTrue();
        assertThat(launcher.isAlive(handle)).isTrue();
        launcher.stop(handle);
        launcher.retireFunctionCode(deleted);

        verify(delegate).stop(handle);
        verify(delegate).retireFunctionCode(deleted);
        verifyNoInteractions(keys);
    }

    @Test
    void anExceptionOfTheRefusalIsFoundInItsCauseChain() {
        EnvironmentKeyRefusedException refused =
                new EnvironmentKeyRefusedException(new AwsException("KMSNotFoundException", "gone", 502));
        RuntimeException wrapper = new RuntimeException("start failed", new IllegalStateException("outer", refused));

        assertThat(EnvironmentKeyRefusedException.findIn(wrapper)).isSameAs(refused);
        assertThat(EnvironmentKeyRefusedException.findIn(new RuntimeException("other"))).isNull();
    }
}
