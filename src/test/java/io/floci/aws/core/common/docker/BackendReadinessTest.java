package io.floci.aws.core.common.docker;

import io.floci.aws.testing.ParallelLocks;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class BackendReadinessTest {

    private static final Logger LOG = Logger.getLogger(BackendReadinessTest.class);

    private static final BackendReadiness.Probe ANSWERED = socket -> {
        socket.getOutputStream().write('?');
        socket.getOutputStream().flush();
        return socket.getInputStream().read() == '!';
    };

    @Test
    void aBackendThatAnswersIsReady() throws IOException {
        try (ServerSocket server = answeringServer()) {
            BackendReadiness.await("Test backend", "127.0.0.1", server.getLocalPort(), 10, ANSWERED, () -> false);
        }
    }

    @Test
    void anAnswerFromAnotherServerDoesNotCountOnceTheContainerHasExited() throws IOException {
        try (ServerSocket other = answeringServer()) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> BackendReadiness.await(
                    "Test backend", "127.0.0.1", other.getLocalPort(), 10, ANSWERED, () -> true));

            assertTrue(failure.getMessage().contains("Test backend exited before it was ready"),
                    failure.getMessage());
            assertTrue(failure.getMessage().contains("is not from its container"), failure.getMessage());
        }
    }

    @Test
    void aContainerThatExitedAndAnswersNothingFailsAtOnceNotAtTheDeadline() throws IOException {
        int closedPort;
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            closedPort = server.getLocalPort();
        }
        long started = System.currentTimeMillis();

        RuntimeException failure = assertThrows(RuntimeException.class, () -> BackendReadiness.await(
                "Test backend", "127.0.0.1", closedPort, 10, ANSWERED, () -> true));

        assertEquals("Test backend exited before it was ready", failure.getMessage());
        assertTrue(System.currentTimeMillis() - started < BackendReadiness.DEADLINE_MS);
    }

    @Test
    void aBackendThatNeverAnswersFailsAtTheDeadline() throws IOException {
        try (ServerSocket silent = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            RuntimeException failure = assertThrows(RuntimeException.class, () -> BackendReadiness.await(
                    "Test backend", "127.0.0.1", silent.getLocalPort(), 10, 300, socket -> false, () -> false));

            assertTrue(failure.getMessage().startsWith("Test backend did not become ready on 127.0.0.1:"),
                    failure.getMessage());
            assertTrue(failure.getMessage().endsWith("within 300ms"), failure.getMessage());
        }
    }

    @Test
    void aBackendThatAnswersOnlyOnItsSecondProbeIsReadyThen() throws IOException {
        AtomicInteger probes = new AtomicInteger();
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            BackendReadiness.await("Test backend", "127.0.0.1", server.getLocalPort(), 10,
                    socket -> probes.incrementAndGet() >= 2, () -> false);
        }

        assertEquals(2, probes.get());
    }

    @Test
    void theDaemonSaysAContainerHasExitedOnlyWhenItReportsItNotRunning() {
        ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
        when(lifecycle.probeContainer("gone")).thenReturn(ContainerLiveness.NOT_RUNNING);
        when(lifecycle.probeContainer("up")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycle.probeContainer("unknown")).thenReturn(ContainerLiveness.UNKNOWN);

        assertTrue(BackendReadiness.exitedCheck(lifecycle, "gone").getAsBoolean());
        assertFalse(BackendReadiness.exitedCheck(lifecycle, "up").getAsBoolean());
        assertFalse(BackendReadiness.exitedCheck(lifecycle, "unknown").getAsBoolean());
    }

    /** A loopback server that answers every connection's first byte with {@code !}. */
    private static ServerSocket answeringServer() throws IOException {
        ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread acceptor = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket socket = server.accept()) {
                    socket.getInputStream().read();
                    socket.getOutputStream().write("!".getBytes(StandardCharsets.UTF_8));
                    socket.getOutputStream().flush();
                } catch (IOException e) {
                    LOG.debugv(e, "The fake backend's connection ended");
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
        return server;
    }
}
