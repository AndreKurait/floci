package io.floci.aws.core.common;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What one side of a tunnel sent before it closed reaches the other side, however slowly that one reads. */
@Timeout(30)
@ResourceLock(ParallelLocks.PORTS)
class WebSocketUpgradesRelayTest {

    /** Small, so that a side which does not read soon holds the tunnel back. */
    private static final int KERNEL_BUFFER = 65536;

    private final Vertx vertx = Vertx.vertx();
    private final CountDownLatch over = new CountDownLatch(1);
    private ServerSocket peer;

    @BeforeEach
    void listen() throws IOException {
        peer = new ServerSocket();
        peer.setReceiveBufferSize(KERNEL_BUFFER);
        peer.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
    }

    @AfterEach
    void close() throws IOException {
        peer.close();
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    // Catches: the end of what a client sent lost because it closed while the other side was not reading.
    @ParameterizedTest
    @ValueSource(ints = {1, 2_000_000, 2_500_000})
    void aSlowTargetGetsAllThatAClientSentBeforeItClosed(int size) throws Exception {
        byte[] sent = bytes(size);

        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), relayToPeer());
             Socket target = peer.accept()) {
            Thread writer = Thread.ofVirtual().start(() -> send(client, sent));

            assertArrayEquals(sent, readLate(target));
            writer.join();
        }
    }

    // Catches: the same for what a WebSocket's server sent, whose connection tells of its close in another way.
    @ParameterizedTest
    @ValueSource(ints = {1, 2_000_000, 2_500_000})
    void aSlowClientGetsAllThatAWebSocketServerSentBeforeItClosed(int size) throws Exception {
        int port = relayTo(this::upgrade);
        byte[] sent = bytes(size);

        try (Socket client = new Socket()) {
            client.setReceiveBufferSize(KERNEL_BUFFER);
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            try (Socket server = peer.accept()) {
                server.getInputStream().read(new byte[4096]);
                server.getOutputStream().write(("HTTP/1.1 101 Switching Protocols\r\nConnection: Upgrade\r\n"
                        + "Upgrade: websocket\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                Thread writer = Thread.ofVirtual().start(() -> send(server, sent));

                assertArrayEquals(sent, readLate(client));
                writer.join();
            }
        }
    }

    // Catches: a target never told that its client reset the connection, because what came before that still waits.
    @ParameterizedTest
    @ValueSource(ints = {1, 2_000_000})
    void aSlowTargetIsClosedOnceItsClientResetTheConnection(int size) throws Exception {
        byte[] sent = bytes(size);

        try (Socket client = new Socket(InetAddress.getLoopbackAddress(), relayToPeer());
             Socket target = peer.accept()) {
            Thread writer = Thread.ofVirtual().start(() -> {
                write(client, sent);
                reset(client);
            });
            byte[] arrived = readLate(target);
            writer.join();

            assertArrayEquals(Arrays.copyOf(sent, arrived.length), arrived);
        }
        assertTrue(over.await(10, TimeUnit.SECONDS));
    }

    // Catches: a tunnel kept for good because each side's rest waits for the other one, and both have left.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTunnelEndsWhenBothSidesLeaveWithoutReading(boolean reset) throws Exception {
        try (Socket client = new Socket()) {
            client.setReceiveBufferSize(KERNEL_BUFFER);
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), relayToPeer()));
            try (Socket target = peer.accept()) {
                Thread one = Thread.ofVirtual().start(() -> send(client, bytes(2_000_000)));
                Thread other = Thread.ofVirtual().start(() -> send(target, bytes(2_000_000)));
                one.join();
                other.join();
                client.setSoLinger(reset, 0);
                target.setSoLinger(reset, 0);
            }
        }

        assertTrue(over.await(10, TimeUnit.SECONDS));
    }

    private int relayToPeer() {
        NetClient targets = vertx.createNetClient(new NetClientOptions().setSendBufferSize(KERNEL_BUFFER));
        return relayTo(() -> targets.connect(peer.getLocalPort(), "127.0.0.1"));
    }

    /** The port of a proxy that joins each client with what {@code other} connects to. */
    private int relayTo(Supplier<Future<NetSocket>> other) {
        NetServer proxy = vertx.createNetServer(new NetServerOptions().setSendBufferSize(KERNEL_BUFFER))
                .connectHandler(client -> {
                    client.pause();
                    other.get().onSuccess(connected -> {
                        WebSocketUpgrades.splice(client, connected, over::countDown);
                        client.resume();
                    });
                });
        return proxy.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().join().actualPort();
    }

    private Future<NetSocket> upgrade() {
        return vertx.createHttpClient().request(new RequestOptions().setMethod(HttpMethod.GET).setHost("127.0.0.1")
                        .setPort(peer.getLocalPort())
                        .putHeader("Connection", "Upgrade").putHeader("Upgrade", "websocket"))
                .compose(HttpClientRequest::connect).map(HttpClientResponse::netSocket);
    }

    /** All that arrives at {@code socket}, read only once the tunnel had time to see that the sender has closed. */
    private byte[] readLate(Socket socket) throws Exception {
        over.await(500, TimeUnit.MILLISECONDS);
        return socket.getInputStream().readAllBytes();
    }

    private static byte[] bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return bytes;
    }

    private static void send(Socket socket, byte[] bytes) {
        write(socket, bytes);
        try {
            socket.shutdownOutput();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void write(Socket socket, byte[] bytes) {
        try {
            socket.getOutputStream().write(bytes);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void reset(Socket socket) {
        try {
            socket.setSoLinger(true, 0);
            socket.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
