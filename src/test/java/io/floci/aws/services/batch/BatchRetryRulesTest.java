package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.model.BatchRetryStrategy;
import io.floci.aws.services.batch.model.BatchRunResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BatchRetryRulesTest {

    private static final BatchRunResult EXITED = new BatchRunResult(143, null, "log", 1L, 2L, false,
            "Essential container in task exited");

    @ParameterizedTest
    @CsvSource({
            "143, true", "14*, true", "*, true", "14, false", "43, false", "1*3, false",
    })
    void anExitCodeMatchesAsAWholeOrByItsStart(String pattern, boolean matches) {
        assertEquals(!matches, BatchRetryRules.retries(strategy(exit("onExitCode", pattern)), EXITED));
    }

    @Test
    void anAttemptWithoutAReasonMatchesAnyReasonOnly() {
        assertFalse(BatchRetryRules.retries(strategy(exit("onReason", "*")), EXITED));
        assertTrue(BatchRetryRules.retries(strategy(exit("onReason", "OutOfMemoryError*")), EXITED));
    }

    @Test
    void everyConditionOfAnEntryHasToMatch() {
        assertFalse(BatchRetryRules.retries(strategy(Map.of("onExitCode", "143", "onStatusReason", "Essential*",
                "action", "exit")), EXITED));
        assertTrue(BatchRetryRules.retries(strategy(Map.of("onExitCode", "143", "onStatusReason", "Task*",
                "action", "exit")), EXITED));
    }

    @Test
    void theFirstEntryThatMatchesDecides() {
        Map<String, Object> retry = Map.of("onExitCode", "14*", "action", "Retry");

        assertTrue(BatchRetryRules.retries(strategy(retry, exit("onReason", "*")), EXITED));
        assertFalse(BatchRetryRules.retries(strategy(exit("onReason", "*"), retry), EXITED));
    }

    @Test
    void anAttemptNoEntryMatchesIsRetried() {
        assertTrue(BatchRetryRules.retries(null, EXITED));
        assertTrue(BatchRetryRules.retries(strategy(), EXITED));
        assertTrue(BatchRetryRules.retries(strategy(exit("onExitCode", "1")), EXITED));
    }

    @Test
    void conditionsBatchDoesNotTakeAreRefused() {
        assertDoesNotThrow(() -> BatchRetryRules.validate(strategy(exit("onReason", "a".repeat(512)))));
        assertRefused(strategy(exit("onReason", "a".repeat(513))));
        assertRefused(strategy(Map.of("onExitCode", 1, "action", "EXIT")));
        assertRefused(strategy(Map.of("onExitCode", "1")));
        assertRefused(strategy(Map.of("onExitCode", "1", "action", "STOP")));
        BatchRetryStrategy tooMany = strategy();
        tooMany.setEvaluateOnExit(Collections.nCopies(11, exit("onExitCode", "1")));
        assertRefused(tooMany);
        BatchRetryStrategy withoutAttempts = strategy(exit("onExitCode", "1"));
        withoutAttempts.setAttempts(null);
        assertRefused(withoutAttempts);
    }

    private static void assertRefused(BatchRetryStrategy strategy) {
        AwsException refused = assertThrows(AwsException.class, () -> BatchRetryRules.validate(strategy));
        assertEquals("ClientException", refused.getErrorCode());
    }

    private static Map<String, Object> exit(String condition, String pattern) {
        return Map.of(condition, pattern, "action", "EXIT");
    }

    @SafeVarargs
    private static BatchRetryStrategy strategy(Map<String, Object>... conditions) {
        BatchRetryStrategy strategy = new BatchRetryStrategy();
        strategy.setAttempts(3);
        strategy.setEvaluateOnExit(List.of(conditions));
        return strategy;
    }
}
