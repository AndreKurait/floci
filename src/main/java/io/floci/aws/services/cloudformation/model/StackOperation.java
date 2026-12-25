package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.UUID;

/**
 * One operation of a stack, or the creation of one change set, as DescribeEvents and {@code LastOperations} name it.
 * It ends on the operation's worker thread while requests read it: the end time is written last, so a reader that
 * finds the operation ended also finds how.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class StackOperation {
    public static final String IN_PROGRESS = "IN_PROGRESS";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";

    private String operationId;
    private String operationType;
    private String startEventId;
    private Instant startTime;
    private String status = IN_PROGRESS;
    private String endEventId;
    private volatile Instant endTime;

    public static StackOperation begin(String operationType, Instant startTime) {
        StackOperation operation = new StackOperation();
        operation.operationId = UUID.randomUUID().toString();
        operation.operationType = operationType;
        operation.startEventId = UUID.randomUUID().toString();
        operation.startTime = startTime;
        return operation;
    }

    public void end(boolean succeeded, Instant at) {
        status = succeeded ? SUCCEEDED : FAILED;
        endEventId = UUID.randomUUID().toString();
        endTime = at;
    }

    public boolean running() { return endTime == null; }

    public String getOperationId() { return operationId; }
    public void setOperationId(String operationId) { this.operationId = operationId; }
    public String getOperationType() { return operationType; }
    public void setOperationType(String operationType) { this.operationType = operationType; }
    public String getStartEventId() { return startEventId; }
    public void setStartEventId(String startEventId) { this.startEventId = startEventId; }
    public Instant getStartTime() { return startTime; }
    public void setStartTime(Instant startTime) { this.startTime = startTime; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getEndEventId() { return endEventId; }
    public void setEndEventId(String endEventId) { this.endEventId = endEventId; }
    public Instant getEndTime() { return endTime; }
    public void setEndTime(Instant endTime) { this.endTime = endTime; }
}
