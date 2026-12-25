package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.StreamType;
import io.floci.core.docker.ContainerExec;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs a command in a container for a readiness loop: within what is left of the loop's budget, which can be less
 * than the whole second {@link ContainerExec} counts in, and with the exec's id, so that the loop can wait for a
 * command that ran out of time to end before it runs the next one.
 */
public final class TimedExec {

    private static final Logger LOG = Logger.getLogger(TimedExec.class);

    private TimedExec() {
    }

    /**
     * Runs {@code cmd}, writing its stdout and stderr to the given streams, which may be the same one. The returned
     * {@code stdout} is empty and its {@code stderr} holds only the timeout note.
     */
    public static ContainerExec.Result run(DockerClient dockerClient, String containerId, String[] cmd,
                                           Duration timeout, OutputStream stdout, OutputStream stderr) {
        return run(dockerClient, containerId, cmd, List.of(), timeout, stdout, stderr, execId -> { });
    }

    /**
     * As {@link #run(DockerClient, String, String[], Duration, OutputStream, OutputStream)}, with {@code env} for
     * this command alone, handing the exec's id to {@code created} once Docker has created it, before it starts. A
     * caller whose command timed out, and so was left running, can then ask {@link #isRunning} whether it has ended.
     */
    public static ContainerExec.Result run(DockerClient dockerClient, String containerId, String[] cmd,
                                           List<String> env, Duration timeout, OutputStream stdout,
                                           OutputStream stderr, Consumer<String> created) {
        ExecCreateCmd create = dockerClient.execCreateCmd(containerId)
                .withCmd(cmd)
                .withAttachStdout(true)
                .withAttachStderr(true);
        if (!env.isEmpty()) {
            create.withEnv(env);
        }
        String execId = create.exec().getId();
        created.accept(execId);

        ResultCallback.Adapter<Frame> callback = new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                byte[] payload = frame.getPayload();
                if (payload == null) {
                    return;
                }
                try {
                    if (frame.getStreamType() == StreamType.STDERR) {
                        stderr.write(payload);
                    } else {
                        stdout.write(payload);
                    }
                } catch (IOException e) {
                    LOG.warnv(e, "Failed to capture output of container exec {0}", execId);
                }
            }
        };
        dockerClient.execStartCmd(execId).exec(callback);

        try {
            // docker-java closes the attach stream on completion, timeout, or interruption.
            if (!callback.awaitCompletion(timeout.toNanos(), TimeUnit.NANOSECONDS)) {
                String budget = timeout.getNano() == 0 ? timeout.toSeconds() + "s" : timeout.toString();
                return new ContainerExec.Result(-1, "", "Timed out after " + budget, true);
            }
            Long exitCode = dockerClient.inspectExecCmd(execId).exec().getExitCodeLong();
            return new ContainerExec.Result(exitCode != null ? exitCode : -1, "", "", false);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted running a command in container " + containerId, e);
        }
    }

    /**
     * Whether exec {@code execId} is still running. One Docker no longer knows, because it or its container is
     * gone, has ended. A failed inspection propagates: the caller cannot tell, so it must not assume either.
     */
    public static boolean isRunning(DockerClient dockerClient, String execId) {
        try {
            return Boolean.TRUE.equals(dockerClient.inspectExecCmd(execId).exec().isRunning());
        } catch (NotFoundException gone) {
            return false;
        }
    }
}
