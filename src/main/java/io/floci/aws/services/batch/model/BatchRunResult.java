package io.floci.aws.services.batch.model;

/**
 * How an attempt ended: {@code statusReason} is why the attempt did, and {@code reason} what there is to say of its
 * container.
 */
public record BatchRunResult(
        int exitCode,
        String reason,
        String logStreamName,
        long startedAt,
        long stoppedAt,
        boolean timedOut,
        String statusReason
) {
    /** An attempt that ended for the reason of its container. */
    public BatchRunResult(int exitCode, String reason, String logStreamName, long startedAt, long stoppedAt,
                          boolean timedOut) {
        this(exitCode, reason, logStreamName, startedAt, stoppedAt, timedOut, reason);
    }
}
