package io.floci.aws.services.lambda.launcher;

import com.github.dockerjava.api.exception.InternalServerErrorException;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.DockerUnavailableException;

import java.net.BindException;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.regex.Pattern;

/**
 * An environment that the machine under Floci could not start, whatever the function is: on AWS a fault of Lambda's own
 * hosts. It carries the error {@code Invoke} lists for that, "The Lambda service encountered an internal error", which
 * callers retry, where they take an init error for the function's. Only the causes below count. Any other one may be
 * the function's and stays an init error.
 */
public class HostStartFailure extends AwsException {

    /** The container runtime lost systemd while it made the container's cgroup, or waited for it in vain. */
    private static final List<Pattern> RUNTIME_FAULTS = List.of(
            Pattern.compile("runc create failed: .*unable to apply cgroup configuration: unable to start unit .*"
                    + ": (Remote peer disconnected|Timeout waiting for systemd to create )", Pattern.DOTALL),
            Pattern.compile("runc create failed: .*unable to set unit properties: Remote peer disconnected",
                    Pattern.DOTALL));

    public HostStartFailure(String message) {
        super("ServiceException", message, 500);
    }

    /** Whether the host, and not the function, is why {@code failure} ended a start in Docker. */
    public static boolean isCauseOf(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause() == cause ? null : cause.getCause()) {
            if (cause instanceof LambdaInitException) {
                return false;
            }
            String message = cause.getMessage();
            if (isUnreachable(cause) || cause instanceof InternalServerErrorException && message != null
                    && RUNTIME_FAULTS.stream().anyMatch(fault -> fault.matcher(message).find())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code cause} says that Docker did not take the connection, or that Floci no longer asks it because of
     * such failures. An address or port that Floci could not bind for the Runtime API is a socket error, too, but not one
     * of Docker.
     */
    public static boolean isUnreachable(Throwable cause) {
        return cause instanceof SocketException && !(cause instanceof BindException)
                || cause instanceof UnknownHostException || cause instanceof DockerUnavailableException;
    }
}
