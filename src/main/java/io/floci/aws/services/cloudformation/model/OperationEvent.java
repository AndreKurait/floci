package io.floci.aws.services.cloudformation.model;

import java.time.Instant;

/**
 * One row of DescribeEvents: an event of {@code operation}, or what its validation found, or where both are null the
 * start of it or, where {@code end}, its end.
 */
public record OperationEvent(StackOperation operation, boolean end, StackEvent progress, ValidationFinding finding) {

    public static OperationEvent started(StackOperation operation) {
        return new OperationEvent(operation, false, null, null);
    }

    public static OperationEvent ended(StackOperation operation) {
        return new OperationEvent(operation, true, null, null);
    }

    public static OperationEvent of(StackOperation operation, StackEvent progress) {
        return new OperationEvent(operation, false, progress, null);
    }

    public static OperationEvent of(StackOperation operation, ValidationFinding finding) {
        return new OperationEvent(operation, false, null, finding);
    }

    public String eventId() {
        if (finding != null) {
            return finding.eventId();
        }
        return progress != null ? progress.getEventId() : end ? operation.getEndEventId() : operation.getStartEventId();
    }

    public Instant timestamp() {
        if (finding != null) {
            return finding.timestamp();
        }
        return progress != null ? progress.getTimestamp() : end ? operation.getEndTime() : operation.getStartTime();
    }

    /** Whether {@code FailedEvents} keeps the row: a resource, the stack or a validation failed; no operation's end. */
    public boolean failure() {
        return finding != null || progress != null && progress.getResourceStatus() != null
                && progress.getResourceStatus().endsWith("_FAILED");
    }
}
