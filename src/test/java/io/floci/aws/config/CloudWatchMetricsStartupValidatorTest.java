package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.quarkus.runtime.StartupEvent;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.TLS_CONFIG)
class CloudWatchMetricsStartupValidatorTest {

    @ParameterizedTest
    @ValueSource(ints = {0, -1})
    void aRetentionOfNoDayStopsTheStart(int days) {
        CloudWatchMetricsStartupValidator validator = validator(days);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> validator.onStart(new StartupEvent()));

        assertEquals("floci.services.cloudwatchmetrics.retention-days must be at least 1", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 455, 3_650})
    void aRetentionOfADayOrMoreIsTaken(int days) {
        assertDoesNotThrow(() -> validator(days).onStart(new StartupEvent()));
    }

    private static CloudWatchMetricsStartupValidator validator(int days) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudwatchmetrics().retentionDays()).thenReturn(days);
        return new CloudWatchMetricsStartupValidator(config);
    }
}
