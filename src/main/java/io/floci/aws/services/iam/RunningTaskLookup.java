package io.floci.aws.services.iam;

import java.util.Optional;

/**
 * Finds the ECS task a task-role session was issued to, for {@link IssuedSessionVerifier}. Implemented by ECS, which
 * alone knows its tasks' state, so IAM never depends on it directly.
 */
public interface RunningTaskLookup {

    /**
     * The task {@code taskArn} while it runs as the role {@code roleArn}: from its launch, unless it is told to stop
     * before it runs, until ECS begins to stop its containers. Empty for every other ARN, such as that of a CodeBuild
     * build, whose sessions are issued as a task's are.
     */
    Optional<RunningTask> runningTask(String taskArn, String roleArn);

    /** @param serviceArn the ARN of the ECS service that launched the task, null for a task of no service */
    record RunningTask(String serviceArn) {
    }
}
