package io.floci.aws.services.cloudformation.model;

import java.time.Instant;

/**
 * One row of DescribeEvents: an event of {@code operation}, or where {@code progress} is null the start of it or, where
 * {@code end}, its end.
 */
public record OperationEvent(StackOperation operation, boolean end, StackEvent progress) {

    public static OperationEvent started(StackOperation operation) {
        return new OperationEvent(operation, false, null);
    }

    public static OperationEvent ended(StackOperation operation) {
        return new OperationEvent(operation, true, null);
    }

    public static OperationEvent of(StackOperation operation, StackEvent progress) {
        return new OperationEvent(operation, false, progress);
    }

    public String eventId() {
        return progress != null ? progress.getEventId() : end ? operation.getEndEventId() : operation.getStartEventId();
    }

    public Instant timestamp() {
        return progress != null ? progress.getTimestamp() : end ? operation.getEndTime() : operation.getStartTime();
    }

    /** Whether {@code FailedEvents} keeps the row: a resource or the stack failed; the end of a failed operation is none. */
    public boolean failure() {
        return progress != null && progress.getResourceStatus() != null
                && progress.getResourceStatus().endsWith("_FAILED");
    }
}
