package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.apache.tinkerpop.gremlin.util.message.RequestMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * IAM database authentication at a Gremlin cluster's proxy, between a client speaking WebSocket and HTTP by hand and
 * a stand-in for Gremlin Server that records what reaches it.
 */
@ResourceLock(ParallelLocks.PORTS)
class GremlinIamRelayTest {

    private static final String SWITCHED = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
            + "Connection: upgrade\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n";
    private static final String OK = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n{}";

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final GraphBinaryMessageSerializerV1 graphBinary = new GraphBinaryMessageSerializerV1();
    private FakeServer server;
    private NeptuneGremlinProxy proxy;
    private int port;

    GremlinIamRelayTest() {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @AfterEach
    void stop() throws IOException {
        if (proxy != null) {
            proxy.stop();
        }
        if (server != null) {
            server.close();
        }
    }

    @Test
    void anUnsignedUpgradeIsRefusedAndReachesNoServer() throws Exception {
        start("1.3.2.1", true);
        try (Socket client = connect()) {
            send(client, upgrade(Map.of("Host", "localhost:" + port)));

            String response = readAll(client);
            assertTrue(response.startsWith("HTTP/1.1 403 Forbidden\r\n"), response);
            assertTrue(response.contains("\"code\":\"AccessDeniedException\""), response);
            assertTrue(response.contains("Missing Authentication Token"), response);
        }
        assertEquals("", server.head(), "the server read nothing");
    }

    @Test
    void aSignedUpgradeReachesTheServerWithoutItsCredentials() throws Exception {
        start("1.3.2.1", true);
        try (Socket client = connect()) {
            send(client, upgrade(new NeptuneTestSigner().sign("GET", "localhost:" + port, "/gremlin", null)));

            assertTrue(head(client).startsWith("HTTP/1.1 101 "));
            String forwarded = server.head().toLowerCase();
            assertFalse(forwarded.contains("authorization:"), forwarded);
            assertFalse(forwarded.contains("x-amz-"), forwarded);
        }
    }

    @Test
    void aQueryThePolicyRefusesIsAnswered403OnTheSameConnectionAndOthersGoThrough() throws Exception {
        when(enforcement.signedCallerRefusal(anyString(), eq(NeptuneDataAccess.WRITE), anyString(), anyMap()))
                .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn:aws:iam::000000000000:user/u",
                        null, "User: arn:aws:iam::000000000000:user/u is not authorized to perform:"
                        + " neptune-db:WriteDataViaQuery")));
        start("1.3.2.1", true);
        try (Socket client = connect()) {
            send(client, upgrade(new NeptuneTestSigner().sign("GET", "localhost:" + port, "/gremlin", null)));
            assertTrue(head(client).startsWith("HTTP/1.1 101 "));
            server.head();

            RequestMessage write = eval("g.addV('person')");
            sendFrame(client, message(write));
            ResponseMessage reply = graphBinary.deserializeResponse(Unpooled.wrappedBuffer(readFrame(client)));
            assertEquals(write.getRequestId(), reply.getRequestId());
            assertEquals(ResponseStatusCode.FORBIDDEN, reply.getStatus().getCode());
            assertTrue(reply.getStatus().getMessage().contains("neptune-db:WriteDataViaQuery"),
                    reply.getStatus().getMessage());
            assertNull(server.message(), "the server never saw the write");

            sendFrame(client, message(eval("g.V().count()")));
            assertNotNull(server.message(), "a read still goes through");
        }
    }

    @Test
    void anEngineBefore120AuthorizesTheConnectionByConnect() throws Exception {
        when(enforcement.signedCallerRefusal(anyString(), eq(NeptuneDataAccess.CONNECT), anyString(), anyMap()))
                .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn", null,
                        "not authorized to perform: neptune-db:connect")));
        start("1.1.1.0", true);
        try (Socket client = connect()) {
            send(client, upgrade(new NeptuneTestSigner().sign("GET", "localhost:" + port, "/gremlin", null)));

            String response = readAll(client);
            assertTrue(response.startsWith("HTTP/1.1 403 "), response);
            assertTrue(response.contains("neptune-db:connect"), response);
        }
    }

    @Test
    void overHttpAnUnsignedOrAlteredRequestIsRefusedAndASignedOneGoesOn() throws Exception {
        start("1.3.2.1", true);
        byte[] body = "{\"gremlin\":\"g.V().count()\"}".getBytes(StandardCharsets.UTF_8);

        String unsigned = exchange(post(Map.of("Host", "localhost:" + port), body));
        assertTrue(unsigned.startsWith("HTTP/1.1 403 "), unsigned);
        Map<String, String> signed = new NeptuneTestSigner().sign("POST", "localhost:" + port, "/gremlin", body);
        String altered = exchange(post(signed, "{\"gremlin\":\"g.V().drop()\"}".getBytes(StandardCharsets.UTF_8)));
        assertTrue(altered.startsWith("HTTP/1.1 403 "), altered);
        assertEquals("", server.head(), "neither reached the server");

        String admitted = exchange(post(signed, body));
        assertTrue(admitted.startsWith("HTTP/1.1 200 OK"), admitted);
        String forwarded = server.head();
        assertTrue(forwarded.startsWith("POST /gremlin HTTP/1.1"), forwarded);
        assertFalse(forwarded.toLowerCase().contains("authorization:"), forwarded);
    }

    @Test
    void aClusterWithoutIamAuthenticationIsOpenAsBefore() throws Exception {
        start("1.3.2.1", false);
        try (Socket client = connect()) {
            send(client, upgrade(Map.of("Host", "localhost:" + port)));

            assertTrue(head(client).startsWith("HTTP/1.1 101 "));
        }
    }

    @Test
    void withNothingToCheckWithAClusterWithIamOnLetsNoOneIn() throws Exception {
        server = new FakeServer();
        proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), true, () -> access("1.3.2.1", true),
                null);
        startProxy();
        try (Socket client = connect()) {
            send(client, upgrade(new NeptuneTestSigner().sign("GET", "localhost:" + port, "/gremlin", null)));

            assertTrue(readAll(client).startsWith("HTTP/1.1 403 "));
        }
    }

    private void start(String engine, boolean iam) throws Exception {
        server = new FakeServer();
        proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), true, () -> access(engine, iam),
                new NeptuneDataAccess(iamService, enforcement));
        startProxy();
    }

    private void startProxy() throws Exception {
        port = FreePorts.startOnApplicationPort(chosen -> {
            port = chosen;
            proxy.start(chosen);
            return chosen;
        });
    }

    private NeptuneAccess access(String engine, boolean iam) {
        return new NeptuneAccess(iam, "000000000000", "us-east-1", "cluster-ABC", engine, Set.of("localhost"), port);
    }

    private static String upgrade(Map<String, String> headers) {
        StringBuilder head = new StringBuilder("GET /gremlin HTTP/1.1\r\n");
        headers.forEach((name, value) -> head.append(name).append(": ").append(value).append("\r\n"));
        return head.append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n\r\n").toString();
    }

    private static String post(Map<String, String> headers, byte[] body) {
        StringBuilder head = new StringBuilder("POST /gremlin HTTP/1.1\r\n");
        headers.forEach((name, value) -> {
            if (!"content-length".equalsIgnoreCase(name) && !"content-type".equalsIgnoreCase(name)) {
                head.append(name).append(": ").append(value).append("\r\n");
            }
        });
        return head.append("Content-Type: application/json\r\nContent-Length: ").append(body.length)
                .append("\r\n\r\n").append(new String(body, StandardCharsets.UTF_8)).toString();
    }

    private RequestMessage eval(String script) {
        return RequestMessage.build("eval").addArg("gremlin", script).addArg("bindings", Map.of()).create();
    }

    private byte[] message(RequestMessage request) throws Exception {
        ByteBuf encoded = graphBinary.serializeRequestAsBinary(request, UnpooledByteBufAllocator.DEFAULT);
        byte[] message = new byte[encoded.readableBytes()];
        encoded.readBytes(message);
        encoded.release();
        return message;
    }

    private String exchange(String request) throws IOException {
        try (Socket client = connect()) {
            send(client, request);
            return readAll(client);
        }
    }

    private Socket connect() throws IOException {
        Socket client = new Socket("127.0.0.1", port);
        client.setSoTimeout(10_000);
        return client;
    }

    private static void send(Socket client, String text) throws IOException {
        client.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        client.getOutputStream().flush();
    }

    private static void sendFrame(Socket client, byte[] payload) throws IOException {
        GremlinWebSocketRelay.writeMasked(client.getOutputStream(), 0x2, payload);
        client.getOutputStream().flush();
    }

    private static byte[] readFrame(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        GremlinWebSocketRelay.Frame frame = GremlinWebSocketRelay.Frame.read(in, false);
        assertNotNull(frame, "a frame");
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        frame.copyPayload(in, payload);
        return payload.toByteArray();
    }

    private static String head(Socket client) throws IOException {
        byte[] head = GremlinWebSocketRelay.readHead(client.getInputStream());
        return head == null ? "" : new String(head, StandardCharsets.ISO_8859_1);
    }

    private static String readAll(Socket client) throws IOException {
        return new String(client.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    /** Answers an upgrade with 101 and then records each frame's payload, and an HTTP request with 200. */
    private static final class FakeServer implements AutoCloseable {
        private final ServerSocket socket = new ServerSocket(0);
        private final BlockingQueue<String> heads = new ArrayBlockingQueue<>(16);
        private final BlockingQueue<byte[]> messages = new ArrayBlockingQueue<>(16);

        FakeServer() throws IOException {
            Thread.ofVirtual().start(this::serve);
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket accepted = socket.accept()) {
                    InputStream in = accepted.getInputStream();
                    byte[] head = GremlinWebSocketRelay.readHead(in);
                    if (head == null) {
                        continue;
                    }
                    String text = new String(head, StandardCharsets.ISO_8859_1);
                    heads.add(text);
                    if (!GremlinWebSocketRelay.asksToUpgrade(head)) {
                        accepted.getOutputStream().write(OK.getBytes(StandardCharsets.ISO_8859_1));
                        continue;
                    }
                    accepted.getOutputStream().write(SWITCHED.getBytes(StandardCharsets.ISO_8859_1));
                    GremlinWebSocketRelay.Frame frame;
                    while ((frame = GremlinWebSocketRelay.Frame.read(in, true)) != null) {
                        messages.add(frame.unmasked());
                    }
                } catch (IOException closed) {
                    // The proxy or the test ended the connection.
                }
            }
        }

        String head() throws InterruptedException {
            String head = heads.poll(1, TimeUnit.SECONDS);
            return head == null ? "" : head;
        }

        byte[] message() throws InterruptedException {
            return messages.poll(1, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
