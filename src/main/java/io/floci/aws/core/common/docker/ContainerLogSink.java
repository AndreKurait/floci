package io.floci.aws.core.common.docker;

import java.util.List;

/**
 * Where {@link ContainerLogStreamer} sends container log lines: a store of named log groups, each holding
 * named log streams of timestamped events, kept per account and region. The emulator that owns the
 * store provides the one implementation.
 *
 * <p>A null {@code accountId} means the account of the current request.
 */
public interface ContainerLogSink {

    /**
     * One log line as the streamer read it.
     *
     * @param timestamp when the streamer read the line, in milliseconds since the epoch
     * @param message the line, without its line ending
     */
    record Event(long timestamp, String message) {
    }

    /**
     * Whose permissions a workload's output is written with: a role of {@code accountId} that the workload's service
     * assumes.
     *
     * @param accountId the workload's account, which owns the role and the log groups
     * @param roleArn the role's ARN, null or blank when the workload has none
     * @param servicePrincipal the service principal that assumes the role
     * @param sourceArn the workload's ARN, the role's trust policy's {@code aws:SourceArn}
     */
    record Writer(String accountId, String roleArn, String servicePrincipal, String sourceArn) {
    }

    /**
     * This store as {@code writer} reaches it. Under IAM enforcement each call then needs what the same request made
     * directly by the role would, and throws when the role may not make it. A group or stream that exists needs nothing
     * to be created. A stream that could not be created is asked for again with the next events for it, which then may be
     * written: its log group, or the role's right to create it, can come after the workload's start.
     * A null {@code accountId} means the writer's.
     */
    ContainerLogSink writingAs(Writer writer);

    /**
     * As {@link #writingAs}, for a workload of {@code accountId} that writes its output with its own credentials: the
     * session of its role that {@code accessKeyId} names, with the session policies it is scoped by. Under IAM
     * enforcement a null or ended session may do nothing.
     */
    ContainerLogSink writingAsSession(String accountId, String accessKeyId);

    /**
     * Creates the log group if it does not exist yet. Returns normally when it already exists, or when the
     * store refuses the request as an error of its own; throws for any other failure.
     */
    default void ensureGroup(String accountId, String logGroup, String region) {
        ensureGroup(accountId, logGroup, null, region);
    }

    /**
     * As above, the group being encrypted with the KMS key {@code kmsKeyArn} names from then on, also when it exists
     * already. When null, a new group is encrypted with the store's own key, and an existing one keeps its key.
     */
    void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region);

    /**
     * Creates the log stream in the log group if it does not exist yet. Returns normally when it already
     * exists, or when the store refuses the request as an error of its own; throws for any other failure.
     */
    void ensureStream(String accountId, String logGroup, String logStream, String region);

    /**
     * Appends the events, in order, to the log stream.
     */
    void putEvents(String accountId, String logGroup, String logStream, List<Event> events, String region);
}
