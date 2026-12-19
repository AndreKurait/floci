package io.floci.aws.services.elbv2;

import io.floci.aws.testing.ParallelLocks;
import io.netty.channel.ConnectTimeoutException;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.ProxyOptions;
import io.vertx.core.net.ProxyType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a managed ALB answers when its target connection fails behind the namespace's SOCKS proxy. On AWS, a
 * connection the security group silently drops is a 504 after the ALB's ~10 s connect timeout, and a refused one is
 * a 502. The fake SOCKS5 proxy below stands in for dante: it accepts the greeting
 * and either never answers the CONNECT (a dropped SYN behind it) or answers "connection refused".
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ElbV2BackendFailureStatusTest {

    private Vertx vertx;
    private ServerSocket proxy;
    private final List<Socket> held = new ArrayList<>();

    @BeforeEach
    void start() throws IOException {
        vertx = Vertx.vertx();
        proxy = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    @AfterEach
    void stop() throws Exception {
        for (Socket socket : held) {
            socket.close();
        }
        proxy.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aSocksConnectThatIsNeverAnsweredIsAGatewayTimeout() throws Exception {
        serveSocks(null);

        Throwable failure = requestThroughProxy();

        assertEquals(504, ElbV2DataPlane.backendFailureStatus(failure), String.valueOf(failure));
    }

    @Test
    void aTargetTheProxyReportsRefusedIsABadGateway() throws Exception {
        serveSocks((byte) 0x05);

        Throwable failure = requestThroughProxy();

        assertEquals(502, ElbV2DataPlane.backendFailureStatus(failure), String.valueOf(failure));
    }

    @Test
    void directTimeoutsStayGatewayTimeoutsAndOtherFailuresBadGateways() {
        assertEquals(504, ElbV2DataPlane.backendFailureStatus(new ConnectTimeoutException("connect timed out")));
        assertEquals(504, ElbV2DataPlane.backendFailureStatus(
                new IllegalStateException(new SocketTimeoutException("read timed out"))));
        assertEquals(502, ElbV2DataPlane.backendFailureStatus(new ConnectException("Connection refused")));
        assertEquals(502, ElbV2DataPlane.backendFailureStatus(new IOException("reset")));
    }

    @Test
    void theManagedProxyPinsTheAlbConnectTimeoutAndDanteMatchesIt() {
        assertEquals(Duration.ofSeconds(10),
                new ElbV2VpcNetworkManager.BackendProxy("172.18.0.3").vertxProxy().getConnectTimeout());
        String config = ElbV2VpcNetworkManager.proxyConfiguration("172.18.0.2", "172.18.0.3", "10.0.1.10");
        assertEquals(1, config.split("timeout.connect: 10\n", -1).length - 1);
    }

    /** One SOCKS5 connection: no-auth greeting, then the CONNECT reply {@code rep}, or none at all when null. */
    private void serveSocks(Byte rep) {
        CompletableFuture.runAsync(() -> {
            try {
                Socket socket = proxy.accept();
                synchronized (held) {
                    held.add(socket);
                }
                DataInputStream in = new DataInputStream(socket.getInputStream());
                OutputStream out = socket.getOutputStream();
                in.readUnsignedByte();
                in.readFully(new byte[in.readUnsignedByte()]);
                out.write(new byte[] {0x05, 0x00});
                out.flush();
                readConnectRequest(in);
                if (rep != null) {
                    out.write(new byte[] {0x05, rep, 0x00, 0x01, 0, 0, 0, 0, 0, 0});
                    out.flush();
                }
            } catch (IOException expected) {
                // The test closes the proxy when it is done; a closed socket ends this fake.
            }
        });
    }

    private static void readConnectRequest(DataInputStream in) throws IOException {
        in.readFully(new byte[3]);
        int type = in.readUnsignedByte();
        int length = switch (type) {
            case 0x01 -> 4;
            case 0x04 -> 16;
            case 0x03 -> in.readUnsignedByte();
            default -> throw new IOException("Unexpected SOCKS address type " + type);
        };
        in.readFully(new byte[length + 2]);
    }

    /** A request through the fake proxy with a short handshake timeout, so the test does not wait the real 10 s. */
    private Throwable requestThroughProxy() throws Exception {
        HttpClient client = vertx.createHttpClient(new HttpClientOptions().setConnectTimeout(5_000));
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.GET).setHost("10.255.255.1").setPort(80)
                .setURI("/").setProxyOptions(new ProxyOptions().setType(ProxyType.SOCKS5).setHost("127.0.0.1")
                        .setPort(proxy.getLocalPort()).setConnectTimeout(Duration.ofMillis(500)));
        CompletableFuture<Throwable> failure = new CompletableFuture<>();
        client.request(options).onSuccess(request -> failure.completeExceptionally(
                new AssertionError("The proxy should not have connected"))).onFailure(failure::complete);
        try {
            return failure.get(10, TimeUnit.SECONDS);
        } finally {
            client.close();
        }
    }

    /** The page and headers AWS serves with that 504. */
    @Test
    void theGatewayTimeoutIsTheLoadBalancersOwnPage() throws Exception {
        HttpServer server = vertx.createHttpServer()
                .requestHandler(request -> ElbV2DataPlane.endGatewayTimeout(request.response()))
                .listen(0, InetAddress.getLoopbackAddress().getHostAddress())
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        HttpURLConnection connection = (HttpURLConnection) URI.create("http://"
                + InetAddress.getLoopbackAddress().getHostAddress() + ":" + server.actualPort() + "/")
                .toURL().openConnection();
        try {
            assertEquals(504, connection.getResponseCode());
            assertEquals("awselb/2.0", connection.getHeaderField("Server"));
            assertEquals("text/html", connection.getHeaderField("Content-Type"));
            try (InputStream body = connection.getErrorStream()) {
                assertEquals("<html>\r\n<head><title>504 Gateway Time-out</title></head>\r\n<body>\r\n"
                        + "<center><h1>504 Gateway Time-out</h1></center>\r\n</body>\r\n</html>\r\n",
                        new String(body.readAllBytes(), StandardCharsets.UTF_8));
            }
        } finally {
            connection.disconnect();
            server.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
