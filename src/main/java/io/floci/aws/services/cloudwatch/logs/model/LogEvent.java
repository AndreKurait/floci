package io.floci.aws.services.cloudwatch.logs.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LogEvent {

    private String eventId;
    private long timestamp;
    /** The event's text, in which the data the policies of its log group protect is masked. */
    private String message;
    /** The text as it was sent, for a reader who may unmask it; null where nothing of it is masked. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String unmaskedMessage;
    private String transformedMessage;
    private String transformationError;
    private long ingestionTime;
    /**
     * Monotonically increasing ingestion sequence number, used to preserve ingestion
     * order as a tie-breaker when multiple events share the same millisecond timestamp.
     * Matches CloudWatch Logs, which returns same-timestamp events in ingestion order.
     */
    private long sequence;
    /**
     * The KMS key the event was encrypted with as it was stored, which it stays encrypted with after the log group's
     * key is changed or disassociated; null for CloudWatch Logs' own encryption, and for an event stored before Floci
     * recorded it.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String kmsKeyId;

    public LogEvent() {}

    public String getEventId() { return eventId; }
    public void setEventId(String eventId) { this.eventId = eventId; }

    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }

    public String getMessage() { return message; }
    public void setMessage(String message) { this.message = message; }

    public String getUnmaskedMessage() { return unmaskedMessage; }
    public void setUnmaskedMessage(String unmaskedMessage) { this.unmaskedMessage = unmaskedMessage; }

    /** The event's text with nothing masked. */
    public String messageAsSent() {
        return unmaskedMessage == null ? message : unmaskedMessage;
    }

    public String getTransformedMessage() { return transformedMessage; }
    public void setTransformedMessage(String transformedMessage) { this.transformedMessage = transformedMessage; }

    public String getTransformationError() { return transformationError; }
    public void setTransformationError(String transformationError) { this.transformationError = transformationError; }

    public String messageForFilter(boolean transformed) {
        if (!transformed) {
            return message;
        }
        if (transformationError != null) {
            return null;
        }
        return transformedMessage == null ? message : transformedMessage;
    }

    public long getIngestionTime() { return ingestionTime; }
    public void setIngestionTime(long ingestionTime) { this.ingestionTime = ingestionTime; }

    public long getSequence() { return sequence; }
    public void setSequence(long sequence) { this.sequence = sequence; }

    public String getKmsKeyId() { return kmsKeyId; }
    public void setKmsKeyId(String kmsKeyId) { this.kmsKeyId = kmsKeyId; }
}
