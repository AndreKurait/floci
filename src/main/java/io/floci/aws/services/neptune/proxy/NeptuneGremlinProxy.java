package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.ListenBacklog;
import io.floci.aws.core.common.ProxyAcceptLoop;
import io.floci.aws.core.common.docker.ConnectionAdmission;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;

/**
 * The proxy for a single Neptune DB cluster's data-plane endpoint, in front of its backend, which authenticates no one.
 *
 * <p>For a Gremlin cluster, WebSocket over port 8182, each request goes through {@link GremlinRequestGuard} on the
 * way, by way of {@link GremlinWebSocketRelay}: the backend's Gremlin Server would otherwise run a client's Groovy as
 * code, which could reach another cluster's backend on the network they share. For a Neo4j cluster, Bolt, whose
 * backend runs no code for a client, the bytes are relayed as they come. Neither checks the SigV4 credentials a
 * client may send.
 *
 * <p>Uses Java virtual threads for non-blocking I/O.
 */
public class NeptuneGremlinProxy {
    static final long RELAY_JOIN_TIMEOUT_MILLIS = 1_000;

    private static final Logger LOG = Logger.getLogger(NeptuneGremlinProxy.class);

    private final String clusterId;
    private final String backendHost;
    private final int backendPort;
    /** The check of each Gremlin request, or {@code null} where bytes are relayed as they come. */
    private final GremlinRequestGuard guard;
    /** The cluster's IAM database authentication as each connection opens; {@code null} once the cluster is gone. */
    private final Supplier<NeptuneAccess> access;
    /** What checks a signed connection; {@code null} where none can be, so a cluster with IAM on admits none. */
    private final NeptuneDataAccess dataAccess;

    private volatile boolean running;
    /** One listening socket per address, each with its own accept loop. */
    private List<ServerSocket> serverSockets = List.of();
    private List<Thread> acceptThreads = List.of();
    /** Which accepted connections go on; every one unless a start says otherwise. */
    private volatile ConnectionAdmission admission = ConnectionAdmission.ALL;

    /** A proxy that relays bytes as they come, as for a Neo4j cluster's Bolt. */
    public NeptuneGremlinProxy(String clusterId, String backendHost, int backendPort) {
        this(clusterId, backendHost, backendPort, false);
    }

    /**
     * A proxy that, with {@code checksGremlin}, passes on only the Gremlin requests {@link GremlinRequestGuard}
     * admits.
     */
    public NeptuneGremlinProxy(String clusterId, String backendHost, int backendPort, boolean checksGremlin) {
        this(clusterId, backendHost, backendPort, checksGremlin, NeptuneAccess::open, null);
    }

    /**
     * As {@link #NeptuneGremlinProxy(String, String, int, boolean)}, each connection let in only as {@code access},
     * read as it opens, says: signed, and checked by {@code dataAccess}, for a cluster with IAM database
     * authentication on.
     */
    public NeptuneGremlinProxy(String clusterId, String backendHost, int backendPort, boolean checksGremlin,
                               Supplier<NeptuneAccess> access, NeptuneDataAccess dataAccess) {
        this.clusterId = clusterId;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
        this.guard = checksGremlin ? new GremlinRequestGuard() : null;
        this.access = access;
        this.dataAccess = dataAccess;
    }

    /** Starts on loopback, for a proxy started outside its manager, as in tests. */
    public void start(int proxyPort) throws IOException {
        start(proxyPort, List.of(InetAddress.getLoopbackAddress()));
    }

    /**
     * {@link #start(int, List)}, admitting only the connections {@code admission} admits: on the Docker bridge side,
     * those from a Docker network or this host.
     */
    public void start(int proxyPort, List<InetAddress> bindAddresses, ConnectionAdmission admission)
            throws IOException {
        this.admission = admission;
        start(proxyPort, bindAddresses);
    }

    /**
     * Starts on each of the given local addresses, one socket and accept loop apiece; a null element is
     * loopback. A bind that fails closes the sockets already bound.
     */
    public void start(int proxyPort, List<InetAddress> bindAddresses) throws IOException {
        List<ServerSocket> bound = new ArrayList<>();
        try {
            for (InetAddress bindAddress : bindAddresses) {
                bound.add(listenSocket(proxyPort, ListenBacklog.ACCEPT,
                        bindAddress == null ? InetAddress.getLoopbackAddress() : bindAddress));
            }
        } catch (IOException | RuntimeException e) {
            for (ServerSocket socket : bound) {
                try {
                    socket.close();
                } catch (IOException ignored) {
                    // discarded after a failed start; nothing else holds it
                }
            }
            throw e;
        }
        serverSockets = List.copyOf(bound);
        running = true;
        acceptThreads = serverSockets.stream().map(socket -> Thread.ofVirtual()
                .name("neptune-proxy-accept-" + clusterId).unstarted(() -> acceptLoop(socket))).toList();
        acceptThreads.forEach(Thread::start);
        LOG.infov("Neptune Gremlin proxy started for cluster {0} on port {1} → {2}:{3}",
                clusterId, String.valueOf(proxyPort), backendHost, String.valueOf(backendPort));
    }

    /**
     * Opens the listening socket. A seam so a test can pin the accept backlog: a bound
     * {@code ServerSocket} does not report the backlog it was created with.
     */
    ServerSocket listenSocket(int proxyPort, int backlog, InetAddress bindAddress) throws IOException {
        return ListenBacklog.acceptSocket(proxyPort, backlog, bindAddress);
    }

    /**
     * Waits for a relay direction to end, for at most {@code timeoutMillis}. A seam so a test can
     * hold the wait on a controlled timeline instead of sitting it out.
     */
    void joinRelay(Thread relay, long timeoutMillis) throws InterruptedException {
        relay.join(timeoutMillis);
    }

    public void stop() {
        running = false;
        for (ServerSocket serverSocket : serverSockets) {
            try {
                serverSocket.close();
            } catch (IOException e) {
                LOG.warnv("Error closing proxy server socket for cluster {0}: {1}", clusterId, e.getMessage());
            }
        }
        try {
            for (Thread accepting : acceptThreads) {
                ProxyAcceptLoop.awaitExit(accepting, ProxyAcceptLoop.DEFAULT_STOP_TIMEOUT,
                        "Neptune Gremlin proxy", "cluster " + clusterId);
            }
        } catch (IllegalStateException e) {
            LOG.warnv(e, "Error stopping Neptune Gremlin proxy for cluster {0}", clusterId);
        }
    }

    private void acceptLoop(ServerSocket serverSocket) {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                Thread.ofVirtual().name("neptune-proxy-conn-" + clusterId).start(() -> {
                    // On this connection's thread: a read of Docker's networks must not hold up accept.
                    if (admission.admits(client.getLocalAddress(), client.getLocalPort(), client.getInetAddress())) {
                        relay(client);
                    } else {
                        closeQuietly(client);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    LOG.warnv("Accept error for cluster {0}: {1}", clusterId, e.getMessage());
                }
            }
        }
    }

    private void relay(Socket client) {
        Socket backend = null;
        try {
            NeptuneAccess current = access.get();
            if (current == null) {
                // The cluster is gone, or its record could not be read: nothing to let a connection in as.
                closeQuietly(client);
                return;
            }
            NeptuneConnectionGate gate = new NeptuneConnectionGate(clusterId, current, dataAccess,
                    client.getInetAddress().getHostAddress());
            client.setTcpNoDelay(true);
            backend = new Socket(backendHost, backendPort);
            backend.setTcpNoDelay(true);
            Socket server = backend;
            if (guard == null && gate.open()) {
                bridge(client, server, () -> pipe(client, server), () -> pipe(server, client));
                return;
            }
            if (guard == null) {
                // Bolt with IAM database authentication on: its sign-in is checked before anything goes on.
                BoltIamRelay bolt = new BoltIamRelay(clusterId, gate, client, server);
                client.setSoTimeout(GremlinWebSocketRelay.HANDSHAKE_TIMEOUT_MILLIS);
                boolean agreed = bolt.handshake();
                client.setSoTimeout(0);
                if (!agreed) {
                    closeQuietly(client);
                    closeQuietly(server);
                    return;
                }
                bridge(client, server, () -> relayFrames(bolt::clientToBackend, server),
                        () -> relayFrames(bolt::backendToClient, client));
                return;
            }
            GremlinWebSocketRelay webSocket = new GremlinWebSocketRelay(clusterId, guard, gate, client, server);
            if (!webSocket.handshake()) {
                webSocket.end();
                return;
            }
            bridge(client, server, () -> relayFrames(webSocket::clientToBackend, server),
                    () -> relayFrames(webSocket::backendToClient, client));
        } catch (IOException e) {
            LOG.debugv("Failed to relay to the backend for cluster {0}: {1}", clusterId, e.getMessage());
            closeQuietly(client);
            if (backend != null) {
                closeQuietly(backend);
            }
        }
    }

    /** One direction of a Gremlin connection, then the end of what it sends {@code to}. */
    private static void relayFrames(FrameRelay direction, Socket to) {
        try {
            direction.run();
        } catch (IOException ignored) {
            // Normal when either side closes the connection
        } finally {
            shutdownOutput(to);
        }
    }

    /** One direction of {@link GremlinWebSocketRelay}. */
    @FunctionalInterface
    private interface FrameRelay {
        void run() throws IOException;
    }

    /**
     * Bidirectional byte relay. Relay threads are platform daemon threads; virtual threads
     * for I/O-bound work can stall WebSocket frame delivery under high concurrency.
     */
    private void bridge(Socket client, Socket backend, Runnable clientToBackend, Runnable backendToClient) {
        CountDownLatch firstRelayDone = new CountDownLatch(1);
        Thread t1 = Thread.ofPlatform().daemon(true).name("neptune-relay-c2b-" + clusterId)
                .start(() -> {
                    try {
                        clientToBackend.run();
                    } finally {
                        firstRelayDone.countDown();
                    }
                });
        Thread t2 = Thread.ofPlatform().daemon(true).name("neptune-relay-b2c-" + clusterId)
                .start(() -> {
                    try {
                        backendToClient.run();
                    } finally {
                        firstRelayDone.countDown();
                    }
                });
        try {
            firstRelayDone.await();
            joinRelay(t1, RELAY_JOIN_TIMEOUT_MILLIS);
            joinRelay(t2, RELAY_JOIN_TIMEOUT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            closeQuietly(client);
            closeQuietly(backend);
        }
    }

    private static void pipe(Socket from, Socket to) {
        byte[] buf = new byte[8192];
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException ignored) {
            // Normal when either side closes the connection
        } finally {
            shutdownOutput(to);
        }
    }

    private static void shutdownOutput(Socket s) {
        try {
            s.shutdownOutput();
        } catch (IOException ignored) {
            // The bridge closes both sockets after both relay directions finish.
        }
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // The peer may already have closed the socket.
        }
    }
}
