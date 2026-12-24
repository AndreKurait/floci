package io.floci.aws.core.common.docker;

import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.function.BooleanSupplier;

/**
 * Waits for the server in a backend container Floci has just started to answer, and counts only the answer of that
 * container.
 *
 * <p>A container that exited before Floci read its port binding has no host port of its own, and the endpoint it is
 * given instead is the server's default port on localhost, where another backend of the same kind may be listening.
 * Its answer says nothing about the container that was started, so the wait asks the daemon whether that container
 * has exited, when a probe is answered as well as when it is not, and fails once it has. A container that is running,
 * or whose state cannot be told, is trusted as before.
 */
public final class BackendReadiness {

    /** How long a backend gets to answer before the wait gives up. */
    public static final int DEADLINE_MS = 60_000;

    /** How long one connect or read of a probe may take. */
    public static final int PROBE_TIMEOUT_MS = 2_000;

    private static final Logger LOG = Logger.getLogger(BackendReadiness.class);

    /** Asks the server behind one connected socket whether it is ready; an {@link IOException} counts as not ready. */
    @FunctionalInterface
    public interface Probe {
        boolean ready(Socket socket) throws IOException;
    }

    private BackendReadiness() {
    }

    /** Whether the daemon reports the container as no longer running; a probe that fails does not say so. */
    public static BooleanSupplier exitedCheck(ContainerLifecycleManager lifecycleManager, String containerId) {
        return () -> lifecycleManager.probeContainer(containerId) == ContainerLiveness.NOT_RUNNING;
    }

    /**
     * Probes {@code host:port} until {@code probe} says the server is ready.
     *
     * @param backend what is waited for, as it reads in a message: "Memcached backend for cluster c1"
     * @param retryMs how long to wait between two probes
     * @param exited tells that the container has exited, which ends the wait with a failure
     * @throws RuntimeException when the container has exited, the wait is interrupted or the deadline passes
     */
    public static void await(String backend, String host, int port, int retryMs, Probe probe, BooleanSupplier exited) {
        await(backend, host, port, retryMs, DEADLINE_MS, probe, exited);
    }

    static void await(String backend, String host, int port, int retryMs, int deadlineMs, Probe probe,
                      BooleanSupplier exited) {
        long deadline = System.currentTimeMillis() + deadlineMs;
        int attempt = 0;
        while (System.currentTimeMillis() < deadline) {
            attempt++;
            if (answered(backend, host, port, attempt, probe)) {
                if (exited.getAsBoolean()) {
                    throw new RuntimeException(backend + " exited before it was ready: the reply from " + host + ":"
                            + port + " is not from its container");
                }
                if (attempt > 1) {
                    LOG.infov("{0} ready after {1} probe attempt(s)", backend, attempt);
                }
                return;
            }
            if (exited.getAsBoolean()) {
                throw new RuntimeException(backend + " exited before it was ready");
            }
            try {
                Thread.sleep(retryMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted while waiting for " + backend, interrupted);
            }
        }
        throw new RuntimeException(backend + " did not become ready on " + host + ":" + port + " within "
                + deadlineMs + "ms");
    }

    private static boolean answered(String backend, String host, int port, int attempt, Probe probe) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), PROBE_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(PROBE_TIMEOUT_MS);
            return probe.ready(socket);
        } catch (IOException e) {
            if (LOG.isDebugEnabled()) {
                LOG.debugv("{0} probe attempt {1}: {2}", backend, attempt, e.getMessage());
            }
            return false;
        }
    }
}
