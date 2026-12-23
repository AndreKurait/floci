package io.floci.aws.testutil;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.StandardProtocolFamily;
import java.net.StandardSocketOptions;
import java.nio.channels.ServerSocketChannel;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

@ResourceLock(ParallelLocks.PORTS)
class FreePortsTest {

    @Test
    void applicationPortAvoidsDefaultEphemeralRanges() throws Exception {
        int port = FreePorts.applicationPort();

        assertTrue(port >= 20000 && port < 30000,
                "Application port must stay outside the default Linux and macOS ephemeral ranges: " + port);
    }

    @Test
    void anyInterfacePortAvoidsDefaultEphemeralRanges() throws Exception {
        for (int i = 0; i < 32; i++) {
            int port = FreePorts.anyInterfacePort();

            assertTrue(port >= 20000 && port < 30000,
                    "A port a test releases and binds later must stay outside the ephemeral ranges: " + port);
        }
    }

    @Test
    void anyInterfacePortsAvoidDefaultEphemeralRanges() throws Exception {
        for (int port : FreePorts.anyInterfacePorts(32)) {
            assertTrue(port >= 20000 && port < 30000,
                    "A port a test releases and binds later must stay outside the ephemeral ranges: " + port);
        }
    }

    @Test
    void loopbackIpv4PortAvoidsDefaultEphemeralRanges() throws Exception {
        for (int i = 0; i < 32; i++) {
            int port = FreePorts.loopbackIpv4Port();

            assertTrue(port >= 20000 && port < 30000,
                    "A port a test releases and binds later must stay outside the ephemeral ranges: " + port);
        }
    }

    @Test
    void applicationPortSkipsAnOccupiedNativeIpv4Listener() throws Exception {
        try (ServerSocketChannel occupied = ServerSocketChannel.open(StandardProtocolFamily.INET)) {
            occupied.setOption(StandardSocketOptions.SO_REUSEADDR, true);
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            int occupiedPort = ((InetSocketAddress) occupied.getLocalAddress()).getPort();
            int availablePort = FreePorts.anyInterfacePort();
            AtomicInteger attempts = new AtomicInteger();

            int chosen = FreePorts.applicationPort(
                    () -> attempts.getAndIncrement() == 0 ? occupiedPort : availablePort);

            assertEquals(availablePort, chosen);
            assertEquals(2, attempts.get());
            try (ServerSocket rebound = FreePorts.reservePort(new InetSocketAddress(chosen))) {
                assertEquals(chosen, rebound.getLocalPort());
            }
        }
    }

    @Test
    void applicationPortStopsWhenEveryCandidateIsOccupied() throws Exception {
        try (ServerSocket occupied = FreePorts.reservePort(new InetSocketAddress(0))) {
            AtomicInteger attempts = new AtomicInteger();

            assertThrows(BindException.class, () -> FreePorts.applicationPort(() -> {
                attempts.incrementAndGet();
                return occupied.getLocalPort();
            }));

            assertEquals(100, attempts.get());
        }
    }

    @Test
    void startOnApplicationPortChoosesAgainWhenAnotherProcessTakesThePortFirst() throws Exception {
        int[] candidates = FreePorts.anyInterfacePorts(2);
        AtomicInteger next = new AtomicInteger();
        AtomicInteger starts = new AtomicInteger();

        ServerSocket started = FreePorts.startOnApplicationPort(() -> candidates[next.getAndIncrement() % 2], port -> {
            if (starts.getAndIncrement() == 0) {
                // Another process binds the chosen port after its choice and before the server's own bind.
                try (ServerSocket thief = FreePorts.reservePort(new InetSocketAddress(port))) {
                    return FreePorts.reservePort(new InetSocketAddress(port));
                }
            }
            return FreePorts.reservePort(new InetSocketAddress(port));
        });

        try (started) {
            assertEquals(candidates[1], started.getLocalPort());
            assertEquals(2, starts.get());
        }
    }

    @Test
    void startOnApplicationPortThrowsTheFirstFailureWithTheOthersAttached() {
        AtomicInteger starts = new AtomicInteger();

        BindException failure = assertThrows(BindException.class,
                () -> FreePorts.<Object>startOnApplicationPort(port -> {
                    throw new BindException("start " + starts.incrementAndGet());
                }));

        assertEquals("start 1", failure.getMessage());
        assertEquals(FreePorts.START_ATTEMPTS, starts.get());
        assertEquals(FreePorts.START_ATTEMPTS - 1, failure.getSuppressed().length);
    }

    @Test
    void startOnApplicationPortStopsAtOnceWhenInterrupted() {
        AtomicInteger starts = new AtomicInteger();

        assertThrows(InterruptedException.class, () -> FreePorts.<Object>startOnApplicationPort(port -> {
            starts.incrementAndGet();
            throw new InterruptedException("stopped");
        }));

        assertTrue(Thread.interrupted(), "the interrupt was swallowed");
        assertEquals(1, starts.get());
    }

    @Test
    void anyInterfacePorts_returnsDistinctPorts() throws Exception {
        int[] ports = FreePorts.anyInterfacePorts(32);

        assertEquals(32, ports.length);
        assertEquals(32, Arrays.stream(ports).distinct().count());
    }

    @Test
    void anyInterfacePorts_releasesEveryPort() throws Exception {
        for (int port : FreePorts.anyInterfacePorts(4)) {
            try (ServerSocket socket = new ServerSocket(port)) {
                assertEquals(port, socket.getLocalPort());
            }
        }
    }

    @Test
    void anyInterfacePorts_rejectsCountBelowOne() {
        assertThrows(IllegalArgumentException.class, () -> FreePorts.anyInterfacePorts(0));
    }

    @Test
    void wildcardReservationRejectsAnOccupiedLoopbackPort() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(true);
            occupied.bind(new InetSocketAddress("127.0.0.1", 0));
            assertThrows(BindException.class, () -> {
                try (ServerSocket unexpected = FreePorts.reservePort(new InetSocketAddress(occupied.getLocalPort()))) {
                    fail("A wildcard probe accepted occupied port " + unexpected.getLocalPort());
                }
            });
        }
    }

    @Test
    void loopbackReservationRejectsAnOccupiedWildcardPort() throws Exception {
        try (ServerSocket occupied = new ServerSocket()) {
            occupied.setReuseAddress(true);
            occupied.bind(new InetSocketAddress(0));
            assertThrows(BindException.class, () -> {
                try (ServerSocket unexpected = FreePorts.reservePort(
                        new InetSocketAddress("127.0.0.1", occupied.getLocalPort()))) {
                    fail("A loopback probe accepted occupied port " + unexpected.getLocalPort());
                }
            });
        }
    }
}
