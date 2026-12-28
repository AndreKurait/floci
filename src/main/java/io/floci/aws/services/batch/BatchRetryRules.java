package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.model.BatchRetryStrategy;
import io.floci.aws.services.batch.model.BatchRunResult;

import java.util.List;
import java.util.Map;

/**
 * The {@code evaluateOnExit} conditions of a retry strategy, which say of a failed attempt whether another follows. The
 * first condition that matches decides, and "if none of the listed conditions match, then the job is retried".
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/APIReference/API_EvaluateOnExit.html">AWS's page</a>
 */
final class BatchRetryRules {

    private static final int MAX_CONDITIONS = 10;
    private static final int MAX_PATTERN = 512;
    private static final String EXIT = "EXIT";
    private static final String RETRY = "RETRY";
    private static final String ON_EXIT_CODE = "onExitCode";
    private static final String ON_REASON = "onReason";
    private static final String ON_STATUS_REASON = "onStatusReason";

    private BatchRetryRules() {
    }

    /** @throws AwsException when the strategy has conditions AWS Batch does not take */
    static void validate(BatchRetryStrategy strategy) {
        List<Map<String, Object>> conditions = strategy.getEvaluateOnExit();
        if (conditions.isEmpty()) {
            return;
        }
        if (strategy.getAttempts() == null) {
            throw client("retryStrategy.attempts is required with evaluateOnExit.");
        }
        if (conditions.size() > MAX_CONDITIONS) {
            throw client("retryStrategy.evaluateOnExit can have at most " + MAX_CONDITIONS + " conditions.");
        }
        for (Map<String, Object> condition : conditions) {
            if (!is(condition, RETRY) && !is(condition, EXIT)) {
                throw client("retryStrategy.evaluateOnExit action must be RETRY or EXIT.");
            }
            for (String member : List.of(ON_EXIT_CODE, ON_REASON, ON_STATUS_REASON)) {
                Object pattern = condition.get(member);
                if (pattern != null && !(pattern instanceof String text && text.length() <= MAX_PATTERN)) {
                    throw client("retryStrategy.evaluateOnExit " + member + " must be a string of at most "
                            + MAX_PATTERN + " characters.");
                }
            }
        }
    }

    /** Whether the strategy has another attempt follow one that failed with {@code result}, if any is left. */
    static boolean retries(BatchRetryStrategy strategy, BatchRunResult result) {
        if (strategy == null) {
            return true;
        }
        for (Map<String, Object> condition : strategy.getEvaluateOnExit()) {
            if (matches(condition, ON_EXIT_CODE, String.valueOf(result.exitCode()))
                    && matches(condition, ON_REASON, result.reason())
                    && matches(condition, ON_STATUS_REASON, result.statusReason())) {
                return !is(condition, EXIT);
            }
        }
        return true;
    }

    /** "The values aren't case sensitive." */
    private static boolean is(Map<String, Object> condition, String action) {
        return condition.get("action") instanceof String named && action.equalsIgnoreCase(named);
    }

    /**
     * Whether the value matches the condition's pattern, which "can optionally end with an asterisk (*) so that only
     * the start of the string needs to be an exact match"; one the condition does not give matches everything. An
     * attempt without a reason matches {@code *}, with which AWS's example exits "for any reason".
     */
    private static boolean matches(Map<String, Object> condition, String member, String value) {
        if (!(condition.get(member) instanceof String pattern)) {
            return true;
        }
        String actual = value == null ? "" : value;
        return pattern.endsWith("*") ? actual.startsWith(pattern.substring(0, pattern.length() - 1))
                : actual.equals(pattern);
    }

    private static AwsException client(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
