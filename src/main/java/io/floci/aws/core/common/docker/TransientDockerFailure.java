package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.InternalServerErrorException;

import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

/** Which Docker failures a second attempt can cure: a server error, a conflict, or a timeout. */
public final class TransientDockerFailure {

    private TransientDockerFailure() {
    }

    /** Whether {@code failure} or one of its causes is a Docker server error, a conflict, or a timeout. */
    public static boolean in(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof InternalServerErrorException || cause instanceof ConflictException
                    || cause instanceof TimeoutException || cause instanceof SocketTimeoutException) {
                return true;
            }
            String message = cause.getMessage();
            if (cause.getClass() == RuntimeException.class && message != null && message.startsWith("exec timed out")) {
                return true;
            }
        }
        return false;
    }
}
