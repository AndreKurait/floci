package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.ListenBacklog;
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

/**
 * Transparent TCP proxy for a single Neptune DB cluster's Gremlin endpoint.
 *
 * <p>Neptune uses WebSocket over port 8182. The client (botocore) embeds SigV4 credentials
 * in the HTTP Upgrade headers. The backend TinkerPop Gremlin Server accepts plain WebSocket
 * without authentication, so we relay all bytes transparently without inspecting the payload.
 *
 * <p>Uses Java virtual threads for non-blocking I/O.
 */
public class NeptuneGremlinProxy {
    static final long RELAY_JOIN_TIMEOUT_MILLIS = 1_000;

    private static final Logger LOG = Logger.getLogger(NeptuneGremlinProxy.class);

    private final String clusterId;
    private final String backendHost;
    private final int backendPort;

    private volatile boolean running;
    /** One listening socket per address, each with its own accept loop. */
    private List<ServerSocket> serverSockets = List.of();
    /** Which accepted connections go on; every one unless a start says otherwise. */
    private volatile ConnectionAdmission admission = ConnectionAdmission.ALL;

    public NeptuneGremlinProxy(String clusterId, String backendHost, int backendPort) {
        this.clusterId = clusterId;
        this.backendHost = backendHost;
        this.backendPort = backendPort;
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
        for (ServerSocket socket : serverSockets) {
            Thread.ofVirtual().name("neptune-proxy-accept-" + clusterId).start(() -> acceptLoop(socket));
        }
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
    }

    private void acceptLoop(ServerSocket serverSocket) {
        while (running) {
            try {
                Socket client = serverSocket.accept();
                Thread.ofVirtual().name("neptune-proxy-conn-" + clusterId).start(() -> {
                    // On this connection's thread: a read of Docker's networks must not hold up accept.
                    if (admission.admits(client.getLocalAddress(), client.getInetAddress())) {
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
        try {
            client.setTcpNoDelay(true);
            Socket backend = new Socket(backendHost, backendPort);
            backend.setTcpNoDelay(true);
            bridge(client, backend);
        } catch (IOException e) {
            LOG.debugv("Failed to connect to Gremlin backend for cluster {0}: {1}",
                    clusterId, e.getMessage());
            closeQuietly(client);
        }
    }

    /**
     * Bidirectional byte relay. Relay threads are platform daemon threads; virtual threads
     * for I/O-bound work can stall WebSocket frame delivery under high concurrency.
     */
    private void bridge(Socket client, Socket backend) {
        CountDownLatch firstRelayDone = new CountDownLatch(1);
        Thread t1 = Thread.ofPlatform().daemon(true).name("neptune-relay-c2b-" + clusterId)
                .start(() -> {
                    try {
                        pipe(client, backend);
                    } finally {
                        firstRelayDone.countDown();
                    }
                });
        Thread t2 = Thread.ofPlatform().daemon(true).name("neptune-relay-b2c-" + clusterId)
                .start(() -> {
                    try {
                        pipe(backend, client);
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
