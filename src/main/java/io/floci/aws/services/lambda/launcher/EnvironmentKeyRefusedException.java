package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.AwsException;

/**
 * A launch the function's environment key refused: Lambda could not decrypt its environment variables, so it starts
 * nothing that would run the function's init code. It carries the error {@code Invoke} answers with for that state, so a
 * caller that waits for the environment passes it on as it is.
 */
public class EnvironmentKeyRefusedException extends AwsException {

    public EnvironmentKeyRefusedException(AwsException refusal) {
        super(refusal.getErrorCode(), refusal.getMessage(), refusal.getHttpStatus());
    }

    /** The refusal {@code failure} is or was caused by; null when it holds none. */
    public static EnvironmentKeyRefusedException findIn(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof EnvironmentKeyRefusedException refused) {
                return refused;
            }
        }
        return null;
    }
}
