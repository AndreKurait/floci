package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import io.floci.core.docker.ContainerExec;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/**
 * Whether namespace helpers may have ended, asked in them. A busy Docker lists a container as running for a while after
 * its process has ended, but runs no command in it any more.
 */
public final class HelperProcess {

    private static final int ANSWER_SECONDS = 5;

    private HelperProcess() {}

    /**
     * Whether Docker runs no command in any of {@code helpers}. False as soon as one runs a command or leaves the
     * question open, and when all of them have not answered within one limit. It proves no end.
     */
    public static boolean mayHaveEnded(DockerClient docker, Collection<String> helpers) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(ANSWER_SECONDS);
        for (String helper : helpers) {
            int left = (int) TimeUnit.NANOSECONDS.toSeconds(deadline - System.nanoTime());
            if (left <= 0) {
                return false;
            }
            try {
                ContainerExec.Result answer = ContainerExec.run(docker, helper, new String[]{"true"}, left);
                if (answer.timedOut() || answer.exitCode() == 0) {
                    return false;
                }
            } catch (RuntimeException refused) {
                // Docker started no command in it.
            }
        }
        return System.nanoTime() < deadline;
    }

    /** Whether Docker runs a command in {@code helper} now. False also when it leaves the question open. */
    public static boolean runsCommands(DockerClient docker, String helper) {
        try {
            ContainerExec.Result answer = ContainerExec.run(docker, helper, new String[]{"true"}, ANSWER_SECONDS);
            return !answer.timedOut() && answer.exitCode() == 0;
        } catch (RuntimeException refused) {
            return false;
        }
    }
}
