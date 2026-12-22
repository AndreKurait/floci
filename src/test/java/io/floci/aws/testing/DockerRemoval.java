package io.floci.aws.testing;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;

/**
 * Removes the containers a test created and waits until Docker no longer knows them. A single force-remove can take
 * longer than a test's Docker transport allows a response: on 2026-12-22 one took over the 10 seconds of the packet
 * test's transport, and the {@code SocketTimeoutException} in its {@code finally} block failed a test whose body had
 * passed. The daemon goes on removing the container after the client has given up, so a removal that fails or times
 * out is asked again until the container is gone, or the limit passes.
 */
public final class DockerRemoval {

    /** Longer than the 10 seconds a loaded daemon needed once to force-remove one container. */
    public static final Duration LIMIT = Duration.ofSeconds(30);

    private static final Duration PAUSE = Duration.ofMillis(250);
    private static final Logger LOG = Logger.getLogger(DockerRemoval.class);

    /** A try-with-resources cleanup whose {@code close()} throws no checked exception. */
    public interface Cleanup extends AutoCloseable {
        @Override
        void close();
    }

    private DockerRemoval() {
    }

    /**
     * A cleanup for a test's {@code try} that removes every container in {@code ids}, last created first, once the
     * test is over. It reads the list when it closes, so containers added while the test runs are removed too. A
     * failure to remove one does not keep the others from being removed. Closed by try-with-resources, a failure
     * of the cleanup is added as suppressed to the test's own failure instead of replacing it.
     */
    public static Cleanup ofContainers(DockerClient docker, List<String> ids) {
        return ofContainers(docker, ids, LIMIT, PAUSE);
    }

    /** Force-removes a container and returns once Docker no longer knows it, at most {@link #LIMIT} later. */
    public static void removeAndAwaitGone(DockerClient docker, String id) {
        removeAndAwaitGone(docker, id, LIMIT, PAUSE);
    }

    static Cleanup ofContainers(DockerClient docker, List<String> ids, Duration limit, Duration pause) {
        return () -> removeAll(docker, ids, limit, pause);
    }

    static void removeAndAwaitGone(DockerClient docker, String id, Duration limit, Duration pause) {
        long deadline = System.nanoTime() + limit.toNanos();
        RuntimeException last = null;
        while (true) {
            try {
                docker.removeContainerCmd(id).withForce(true).withRemoveVolumes(true).exec();
            } catch (NotFoundException gone) {
                return;
            } catch (RuntimeException failed) {
                // A removal that timed out or conflicts with one in progress may still finish: look at the container.
                last = failed;
                LOG.warnv("Removing container {0} failed, asking Docker whether it is gone: {1}", id, failed.toString());
            }
            try {
                docker.inspectContainerCmd(id).exec();
            } catch (NotFoundException gone) {
                return;
            } catch (RuntimeException failed) {
                last = failed;
            }
            if (System.nanoTime() - deadline >= 0) {
                throw new IllegalStateException("Container " + id + " was not removed within " + limit.toSeconds()
                        + " seconds", last);
            }
            sleep(id, pause, last);
        }
    }

    private static void removeAll(DockerClient docker, List<String> ids, Duration limit, Duration pause) {
        RuntimeException failure = null;
        for (String id : ids.reversed()) {
            try {
                removeAndAwaitGone(docker, id, limit, pause);
            } catch (RuntimeException failed) {
                if (failure == null) {
                    failure = failed;
                } else {
                    failure.addSuppressed(failed);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private static void sleep(String id, Duration pause, RuntimeException last) {
        try {
            Thread.sleep(pause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for container " + id + " to be removed", last);
        }
    }
}
