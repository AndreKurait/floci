package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudFormationRecoveryHookTest {

    @ParameterizedTest
    @CsvSource({"persistent, true, 1", "hybrid, true, 1", "wal, true, 1", "memory, true, 0", "persistent, false, 0"})
    void theServiceStartsWhereItMayHaveStoredStacks(String mode, boolean enabled, int starts) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().enabled()).thenReturn(enabled);
        when(config.storage().mode()).thenReturn(mode);
        CloudFormationService service = mock(CloudFormationService.class);

        new CloudFormationRecoveryHook(config, service).onHttpStarted();

        verify(service, times(starts)).start();
    }
}
