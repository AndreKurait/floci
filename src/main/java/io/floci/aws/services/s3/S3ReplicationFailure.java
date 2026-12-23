package io.floci.aws.services.s3;

/**
 * Why an object was not replicated. {@code reason} is one of the failure reasons S3 gives in an
 * {@code s3:Replication:OperationFailedReplication} event, which the S3 user guide lists under "Receiving replication
 * failure events with Amazon S3 Event Notifications".
 */
final class S3ReplicationFailure extends RuntimeException {

    private final String reason;

    S3ReplicationFailure(String reason, String message) {
        super(message, null, false, false);
        this.reason = reason;
    }

    String reason() {
        return reason;
    }
}
