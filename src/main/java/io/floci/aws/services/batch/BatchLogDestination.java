package io.floci.aws.services.batch;

import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchJob;

import java.util.Map;
import java.util.Optional;

/**
 * Where the output of a job's container goes in CloudWatch Logs. "By default, AWS Batch enables the awslogs log
 * driver", whose options name another log group and Region than AWS Batch's own and the job's, and a prefix for the log
 * stream.
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/userguide/using_awslogs.html">AWS's page</a>
 */
record BatchLogDestination(String group, String stream, String region) {

    /** AWS Batch's own log group, which its service role creates. */
    static final String BATCH_GROUP = "/aws/batch/job";

    private static final String AWSLOGS = "awslogs";

    /**
     * The destination of {@code container}'s output; empty when it has another log driver, which sends none there.
     *
     * @param stream the log stream of a container without a stream prefix
     * @param task what the log stream of one with a prefix ends in: {@code prefix-name/default/ecs-task-id}
     */
    static Optional<BatchLogDestination> of(BatchJob job, BatchContainerProperties container, String stream,
                                            String task) {
        Map<String, Object> configuration = container == null || container.getLogConfiguration() == null ? Map.of()
                : container.getLogConfiguration();
        String driver = text(configuration, "logDriver");
        if (driver != null && !AWSLOGS.equals(driver)) {
            return Optional.empty();
        }
        Map<?, ?> options = configuration.get("options") instanceof Map<?, ?> given ? given : Map.of();
        String group = text(options, "awslogs-group");
        String region = text(options, "awslogs-region");
        String prefix = text(options, "awslogs-stream-prefix");
        return Optional.of(new BatchLogDestination(group == null ? BATCH_GROUP : group,
                prefix == null ? stream : prefix + "/default/" + task, region == null ? job.getRegion() : region));
    }

    private static String text(Map<?, ?> values, String member) {
        return values.get(member) instanceof String text && !text.isBlank() ? text : null;
    }
}
