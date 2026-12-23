package io.floci.aws.testutil;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.IntSupplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Helpers for choosing ports and checking listener addresses in tests that bind their own servers. */
public final class FreePorts {

    static final int START_ATTEMPTS = 5;

    private static final int CANDIDATES = 100;

    private FreePorts() {
    }

    /**
     * Returns a port selected by an exclusive wildcard bind on the local interfaces, in the range of
     * {@link #applicationPort()}. A port the kernel picks for port 0 comes from its ephemeral range, which
     * the outgoing connections of every process on the machine also draw from, so a test that releases it and
     * binds it later can find it taken meanwhile. The range chosen from here is not used for those.
     */
    public static int anyInterfacePort() throws IOException {
        return applicationPort();
    }

    /**
     * Chooses a port below the default Linux and macOS ephemeral ranges, so automatic allocations
     * do not take it while a test application starts. Every candidate is probed exclusively.
     * Closing the probe does not reserve against another process explicitly binding this port.
     */
    public static int applicationPort() throws IOException {
        return applicationPort(FreePorts::candidate);
    }

    static int applicationPort(IntSupplier candidates) throws IOException {
        try (ServerSocket socket = reserveCandidate(candidates, null)) {
            return socket.getLocalPort();
        }
    }

    private static int candidate() {
        return ThreadLocalRandom.current().nextInt(20000, 30000);
    }

    /** Binds the first free candidate, of a fixed number tried, on {@code address}; null means every interface. */
    private static ServerSocket reserveCandidate(IntSupplier candidates, InetAddress address) throws IOException {
        for (int attempt = 0; attempt < CANDIDATES; attempt++) {
            try {
                return reservePort(new InetSocketAddress(address, candidates.getAsInt()));
            } catch (BindException expected) {
                // Another listener owns this candidate; try a different one, within a fixed bound.
            }
        }
        throw new BindException("No free test application port after " + CANDIDATES + " candidates");
    }

    /** Starts something on a port it binds for itself. */
    @FunctionalInterface
    public interface PortStarter<T> {
        T start(int port) throws Exception;
    }

    /**
     * Starts a server that binds its own port, on a port chosen by {@link #applicationPort()}, and chooses again when
     * the start fails. The port cannot be held for the server: its own bind would then fail, so it is free only until
     * another process takes it, as a second test JVM on this machine can between the choice and the bind. The ports
     * of other JVMs' sockets come from the ranges above this one. After five failed starts the first failure is thrown,
     * with the others attached to it.
     */
    public static <T> T startOnApplicationPort(PortStarter<T> starter) throws Exception {
        return startOnApplicationPort(FreePorts::candidate, starter);
    }

    static <T> T startOnApplicationPort(IntSupplier candidates, PortStarter<T> starter) throws Exception {
        Exception failure = null;
        for (int attempt = 0; attempt < START_ATTEMPTS; attempt++) {
            try {
                return starter.start(applicationPort(candidates));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (Exception failed) {
                if (failure == null) {
                    failure = failed;
                } else {
                    failure.addSuppressed(failed);
                }
            }
        }
        throw failure;
    }

    /**
     * Returns {@code count} distinct ports selected by binding on any local interface, in the range of
     * {@link #applicationPort()}.
     * Every exclusive socket stays open until all ports are chosen, so no port is returned twice. Calling
     * {@link #anyInterfacePort()} several times in a row can return the same port twice, and a
     * Vert.x instance then silently shares that port between its servers instead of failing the
     * second bind.
     */
    public static int[] anyInterfacePorts(int count) throws IOException {
        if (count < 1) {
            throw new IllegalArgumentException("count must be at least 1, was " + count);
        }
        List<ServerSocket> sockets = new ArrayList<>();
        try {
            int[] ports = new int[count];
            for (int i = 0; i < count; i++) {
                ServerSocket socket = reserveCandidate(FreePorts::candidate, null);
                sockets.add(socket);
                ports[i] = socket.getLocalPort();
            }
            return ports;
        } finally {
            closeAll(sockets);
        }
    }

    /**
     * Returns a port selected by binding to IPv4 loopback, for host-side Docker bindings, in the range of
     * {@link #applicationPort()}.
     * Docker Desktop needs this host port named explicitly: a daemon-picked host port is allocated
     * on the host side only, where the daemon that pushes and pulls cannot reach it.
     */
    public static int loopbackIpv4Port() throws IOException {
        try (ServerSocket socket = reserveCandidate(FreePorts::candidate, InetAddress.getByName("127.0.0.1"))) {
            return socket.getLocalPort();
        }
    }

    /** Holds a selected address until its caller has finished choosing ports. */
    static ServerSocket reservePort(InetSocketAddress address) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            // A reusable wildcard may coexist with an occupied concrete address on BSD hosts.
            socket.setReuseAddress(false);
            socket.bind(address);
            return socket;
        } catch (IOException failure) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    /** Waits up to ten seconds for a wildcard listener port to become available. */
    public static void assertPortAvailable(int port) {
        assertAddressAvailable(new InetSocketAddress(port));
    }

    /** Retries bind conflicts for up to ten seconds while the listener releases this address; a loaded host is slow. */
    public static void assertAddressAvailable(SocketAddress address) {
        await("release of listener " + address)
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(Duration.ofSeconds(10))
                .ignoreException(BindException.class)
                .untilAsserted(() -> probeAddress(address));
    }

    /** Requires a bind conflict when probing this port on the wildcard address. */
    public static void assertPortUnavailable(int port) {
        assertThrows(BindException.class, () -> probeAddress(new InetSocketAddress(port)));
    }

    private static void probeAddress(SocketAddress address) throws IOException {
        try (ServerSocket probe = new ServerSocket()) {
            bindReusable(probe, address);
        }
    }

    /** Binds a caller-owned socket with address reuse enabled. */
    public static void bindReusable(ServerSocket socket, SocketAddress address) throws IOException {
        socket.setReuseAddress(true);
        socket.bind(address);
    }

    private static void closeAll(List<ServerSocket> sockets) throws IOException {
        IOException failure = null;
        for (ServerSocket socket : sockets) {
            try {
                socket.close();
            } catch (IOException e) {
                if (failure == null) {
                    failure = e;
                } else {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
