package io.floci.aws.services.lambda.launcher;

/**
 * A launch that failed and left its container behind, because removing that container failed too. The container
 * still owns its namespace and Runtime API port, so a caller must not retry the launch: a second attempt would start
 * a duplicate environment beside the one that was kept. The cause is the launch failure.
 */
public class RetainedLaunchException extends IllegalStateException {

    public RetainedLaunchException(RuntimeException cause) {
        super(cause.getMessage(), cause);
    }
}
