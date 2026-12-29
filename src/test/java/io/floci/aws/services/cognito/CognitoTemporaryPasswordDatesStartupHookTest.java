package io.floci.aws.services.cognito;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.lifecycle.StartupOrder;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CognitoTemporaryPasswordDatesStartupHookTest {

    private final CognitoService cognito = mock(CognitoService.class);

    private CognitoTemporaryPasswordDatesStartupHook hook(boolean cognitoEnabled) {
        EmulatorConfig config = mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS);
        when(config.services().cognito().enabled()).thenReturn(cognitoEnabled);
        return new CognitoTemporaryPasswordDatesStartupHook(config, cognito);
    }

    @Test
    void runsAfterTheStorageLoad() {
        assertTrue(hook(true).startupOrder() > StartupOrder.STORAGE_LOAD);
    }

    @Test
    void datesThePasswordsWhileCognitoIsEnabled() {
        hook(true).onStartup();

        verify(cognito).dateOlderTemporaryPasswords();
    }

    @Test
    void doesNothingWhileCognitoIsDisabled() {
        hook(false).onStartup();

        verify(cognito, never()).dateOlderTemporaryPasswords();
    }

    @Test
    void aFailureDoesNotKeepTheEmulatorFromStarting() {
        when(cognito.dateOlderTemporaryPasswords()).thenThrow(new IllegalStateException("broken record"));

        assertDoesNotThrow(() -> hook(true).onStartup());
    }
}
