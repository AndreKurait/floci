package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.AwsException;

/**
 * A launch that the function's file system refused, so nothing of the function runs. It carries the error {@code Invoke}
 * lists for that: "The Lambda function couldn't mount the configured file system due to a permission or configuration
 * issue."
 */
public class FileSystemMountException extends AwsException {

    public FileSystemMountException(String accessPointArn, String reason) {
        super("EFSMountFailureException", "The function couldn't mount the Amazon EFS file system with access point "
                + accessPointArn + ". " + reason, 403);
    }

    /** The refusal {@code failure} is or was caused by; null when it holds none. */
    public static FileSystemMountException findIn(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof FileSystemMountException refused) {
                return refused;
            }
        }
        return null;
    }
}
