package io.floci.aws.services.lambda.runtime;

/** Every port of the Lambda Runtime API range is taken, so no further Lambda container can start until one ends. */
public final class RuntimeApiPortsExhaustedException extends IllegalStateException {

    public RuntimeApiPortsExhaustedException(String message) {
        super(message);
    }

    /** Whether {@code failure} is this refusal or carries it as a cause; a failed launch can wrap it. */
    public static boolean isIn(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof RuntimeApiPortsExhaustedException) {
                return true;
            }
        }
        return false;
    }
}
