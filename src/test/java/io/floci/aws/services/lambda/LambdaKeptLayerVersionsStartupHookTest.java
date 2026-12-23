package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupOrder;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LambdaKeptLayerVersionsStartupHookTest {

    private final LambdaLayerService layers = mock(LambdaLayerService.class);

    private LambdaKeptLayerVersionsStartupHook hook(boolean lambdaEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().lambda().enabled()).thenReturn(lambdaEnabled);
        return new LambdaKeptLayerVersionsStartupHook(config, layers);
    }

    @Test
    void runsAfterTheStorageLoad() {
        assertTrue(hook(true).startupOrder() > StartupOrder.STORAGE_LOAD);
    }

    @Test
    void letsGoOfTheVersionsNoFunctionHasWhileLambdaIsEnabled() {
        hook(true).onStartup();

        verify(layers).releaseUnheldVersions(null);
    }

    @Test
    void doesNothingWhileLambdaIsDisabled() {
        hook(false).onStartup();

        verify(layers, never()).releaseUnheldVersions(null);
    }

    @Test
    void aFailureDoesNotKeepTheEmulatorFromStarting() {
        doThrow(new IllegalStateException("broken record")).when(layers).releaseUnheldVersions(null);

        assertDoesNotThrow(() -> hook(true).onStartup());
    }
}
