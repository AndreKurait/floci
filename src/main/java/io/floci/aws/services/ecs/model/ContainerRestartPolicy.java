package io.floci.aws.services.ecs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Duration;
import java.util.List;

/**
 * The {@code restartPolicy} of an ECS container definition:
 * {@code {"enabled": ..., "ignoredExitCodes": [...], "restartAttemptPeriod": ...}}.
 *
 * <p>With an enabled one, a container that exits is started again while its task keeps running.
 */
@RegisterForReflection
public record ContainerRestartPolicy(boolean enabled, List<Integer> ignoredExitCodes, Integer restartAttemptPeriod) {

    public static final int MIN_ATTEMPT_PERIOD_SECONDS = 60;
    public static final int MAX_ATTEMPT_PERIOD_SECONDS = 1800;
    public static final int MAX_IGNORED_EXIT_CODES = 50;
    private static final int DEFAULT_ATTEMPT_PERIOD_SECONDS = 300;

    /** Whether a container is started again that exited with {@code exitCode} after running for {@code ran} since its last start. */
    public boolean restarts(int exitCode, Duration ran) {
        int period = restartAttemptPeriod == null ? DEFAULT_ATTEMPT_PERIOD_SECONDS : restartAttemptPeriod;
        return enabled && (ignoredExitCodes == null || !ignoredExitCodes.contains(exitCode))
                && ran.compareTo(Duration.ofSeconds(period)) >= 0;
    }
}
