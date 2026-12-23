package io.floci.aws.services.neptune.proxy;

import io.floci.aws.testing.ParallelLocks;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.apache.tinkerpop.gremlin.util.message.RequestMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A Gremlin cluster's proxy, between a client speaking WebSocket by hand and a stand-in for Gremlin Server. */
@ResourceLock(ParallelLocks.PORTS)
class GremlinWebSocketRelayTest {

    private static final String UPGRADE = "GET /gremlin HTTP/1.1\r\nHost: localhost:8182\r\nUpgrade: websocket\r\n"
            + "Connection: Upgrade\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n";
    private static final String SWITCHED = "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
            + "Connection: upgrade\r\nSec-WebSocket-Accept: s3pPLMBiTxaQ9kYGzzhZRbK+xOo=\r\n\r\n";

    private final GraphBinaryMessageSerializerV1 graphBinary = new GraphBinaryMessageSerializerV1();
    private FakeGremlinServer server;
    private NeptuneGremlinProxy proxy;
    private int proxyPort;

    @BeforeEach
    void start() throws IOException {
        server = new FakeGremlinServer(SWITCHED);
        proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), true);
        try (ServerSocket free = new ServerSocket(0)) {
            proxyPort = free.getLocalPort();
        }
        proxy.start(proxyPort);
    }

    @AfterEach
    void stop() throws IOException {
        proxy.stop();
        server.close();
    }

    @Test
    void anUpgradeToAnythingButWebSocketGetsA400AndReachesNoServer() throws Exception {
        try (Socket client = connect()) {
            send(client, UPGRADE.replace("Upgrade: websocket", "Upgrade: h2c") + "\r\n");

            assertTrue(head(client).startsWith("HTTP/1.1 400 "));
            assertEquals(-1, client.getInputStream().read());
        }
        assertEquals("", server.head(), "the server read nothing");
    }

    @Test
    void anUpgradeCarryingABodyGetsA400() throws Exception {
        try (Socket client = connect()) {
            send(client, UPGRADE + "Content-Length: 4\r\n\r\nbody");

            assertTrue(head(client).startsWith("HTTP/1.1 400 "));
        }
        assertEquals("", server.head());
    }

    @Test
    void theUpgradeReachesTheServerWithoutItsExtensionOffer() throws Exception {
        try (Socket client = connect()) {
            send(client, UPGRADE + "Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n\r\n");

            assertTrue(head(client).startsWith("HTTP/1.1 101 "));
            String forwarded = server.head();
            assertTrue(forwarded.startsWith("GET /gremlin HTTP/1.1\r\n"), forwarded);
            assertTrue(forwarded.contains("\r\nSec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"), forwarded);
            assertFalse(forwarded.toLowerCase().contains("sec-websocket-extensions"), forwarded);
        }
    }

    @Test
    void anAdmittedScriptReachesTheServerAsGremlinLangInAMaskedFrame() throws Exception {
        try (Socket client = upgraded()) {
            RequestMessage request = eval("g.V().count()");
            sendFrame(client, 0x82, message(request), true);

            byte[] received = server.nextMessage();
            assertNotNull(received, "the server got the request");
            RequestMessage forwarded = graphBinary.deserializeRequest(
                    Unpooled.wrappedBuffer(Arrays.copyOfRange(received, 1 + received[0], received.length)));
            assertEquals(request.getRequestId(), forwarded.getRequestId());
            assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
            assertTrue(server.lastFrameWasMasked(), "a server reads only masked frames from its clients");
        }
    }

    @Test
    void aRefusedScriptIsAnsweredOnTheSameConnectionWhichStaysOpen() throws Exception {
        try (Socket client = upgraded()) {
            RequestMessage refused = eval("'id'.execute().text");
            sendFrame(client, 0x82, message(refused), true);

            byte[] reply = readFrame(client.getInputStream());
            ResponseMessage response = graphBinary.deserializeResponse(Unpooled.wrappedBuffer(reply));
            assertEquals(refused.getRequestId(), response.getRequestId());
            assertEquals(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS, response.getStatus().getCode());
            assertNull(server.nextMessage(), "the server never saw it");

            sendFrame(client, 0x82, message(eval("g.V().count()")), true);
            assertNotNull(server.nextMessage(), "the next request still goes through");
        }
    }

    @Test
    void theServersFramesReachTheClientAsTheyCame() throws Exception {
        try (Socket client = upgraded()) {
            byte[] reply = "reply".getBytes(StandardCharsets.US_ASCII);
            server.send(new byte[] {(byte) 0x82, (byte) reply.length});
            server.send(reply);

            assertEquals("reply", new String(readFrame(client.getInputStream()), StandardCharsets.US_ASCII));
        }
    }

    @Test
    void aPingGoesThrough() throws Exception {
        try (Socket client = upgraded()) {
            sendFrame(client, 0x89, "hi".getBytes(StandardCharsets.US_ASCII), true);

            assertEquals("hi", new String(server.nextMessage(), StandardCharsets.US_ASCII));
        }
    }

    @Test
    void aCompressedFrameClosesTheConnection() throws Exception {
        assertClosesWithoutReachingTheServer(0xC2, true);
    }

    @Test
    void aFragmentedMessageClosesTheConnection() throws Exception {
        assertClosesWithoutReachingTheServer(0x02, true);
    }

    @Test
    void aGraphSonTextFrameIsCheckedAndStaysText() throws Exception {
        try (Socket client = upgraded()) {
            String admitted = "{\"requestId\":\"" + UUID.randomUUID() + "\",\"op\":\"eval\","
                    + "\"processor\":\"\",\"args\":{\"gremlin\":\"g.V().count()\","
                    + "\"language\":\"gremlin-groovy\"}}";
            sendFrame(client, 0x81, admitted.getBytes(StandardCharsets.UTF_8), true);

            RequestMessage forwarded = new GraphSONMessageSerializerV3().deserializeRequest(
                    new String(server.nextMessage(), StandardCharsets.UTF_8));
            assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
            assertEquals(0x1, server.lastOpcode(), "still a text frame");

            String refused = admitted.replace("g.V().count()", "'id'.execute().text");
            sendFrame(client, 0x81, refused.getBytes(StandardCharsets.UTF_8), true);
            InputStream in = client.getInputStream();
            assertEquals(0x81, in.read(), "the reply is text too");
            in.read();
            assertNull(server.nextMessage(), "the server never saw it");
        }
    }

    @Test
    void anUnmaskedFrameClosesTheConnection() throws Exception {
        assertClosesWithoutReachingTheServer(0x82, false);
    }

    @Test
    void aMessageInAFormatTheProxyDoesNotReadClosesTheConnection() throws Exception {
        try (Socket client = upgraded()) {
            byte[] type = "application/vnd.gremlin-v1.0+json".getBytes(StandardCharsets.US_ASCII);
            byte[] message = new byte[1 + type.length + 2];
            message[0] = (byte) type.length;
            System.arraycopy(type, 0, message, 1, type.length);
            sendFrame(client, 0x82, message, true);

            assertClosedWithPolicyViolation(client);
        }
        assertNull(server.nextMessage());
    }

    @Test
    void aServerThatRefusesTheUpgradeEndsTheConnection() throws Exception {
        server.close();
        server = new FakeGremlinServer("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n");
        proxy.stop();
        proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), true);
        try (ServerSocket free = new ServerSocket(0)) {
            proxyPort = free.getLocalPort();
        }
        proxy.start(proxyPort);
        try (Socket client = connect()) {
            send(client, UPGRADE + "\r\n");

            assertTrue(head(client).startsWith("HTTP/1.1 403 "));
            assertEquals(-1, client.getInputStream().read());
        }
        assertNull(server.nextMessage(), "no frame follows a refused upgrade");
    }

    private void assertClosesWithoutReachingTheServer(int first, boolean masked) throws Exception {
        try (Socket client = upgraded()) {
            sendFrame(client, first, message(eval("g.V().count()")), masked);

            assertClosedWithPolicyViolation(client);
        }
        assertNull(server.nextMessage(), "the server never saw it");
    }

    private static void assertClosedWithPolicyViolation(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        assertEquals(0x88, in.read(), "a close frame");
        int length = in.read();
        byte[] payload = in.readNBytes(length);
        assertEquals(1008, ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF), "policy violation");
        assertEquals(-1, in.read(), "then the connection ends");
    }

    private Socket upgraded() throws IOException, InterruptedException {
        Socket client = connect();
        send(client, UPGRADE + "\r\n");
        assertTrue(head(client).startsWith("HTTP/1.1 101 "));
        server.head();
        return client;
    }

    private Socket connect() throws IOException {
        Socket client = new Socket("127.0.0.1", proxyPort);
        client.setSoTimeout(5_000);
        return client;
    }

    private static void send(Socket client, String text) throws IOException {
        client.getOutputStream().write(text.getBytes(StandardCharsets.ISO_8859_1));
        client.getOutputStream().flush();
    }

    private static String head(Socket client) throws IOException {
        byte[] head = GremlinWebSocketRelay.readHead(client.getInputStream());
        return head == null ? "" : new String(head, StandardCharsets.ISO_8859_1);
    }

    private static void sendFrame(Socket client, int first, byte[] payload, boolean masked) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        if (masked) {
            GremlinWebSocketRelay.writeMasked(frame, first & 0x0F, payload);
        } else {
            GremlinWebSocketRelay.writeUnmasked(frame, first & 0x0F, payload);
        }
        byte[] bytes = frame.toByteArray();
        bytes[0] = (byte) first;
        OutputStream out = client.getOutputStream();
        out.write(bytes);
        out.flush();
    }

    private static byte[] readFrame(InputStream in) throws IOException {
        GremlinWebSocketRelay.Frame frame = GremlinWebSocketRelay.Frame.read(in, false);
        assertNotNull(frame, "a frame");
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        frame.copyPayload(in, payload);
        return payload.toByteArray();
    }

    private static RequestMessage eval(String script) {
        return RequestMessage.build("eval").addArg("gremlin", script).addArg("language", "gremlin-groovy")
                .addArg("bindings", Map.of()).create();
    }

    private byte[] message(RequestMessage request) throws Exception {
        ByteBuf encoded = graphBinary.serializeRequestAsBinary(request, UnpooledByteBufAllocator.DEFAULT);
        byte[] message = new byte[encoded.readableBytes()];
        encoded.readBytes(message);
        encoded.release();
        return message;
    }

    /** Answers one upgrade with {@code reply}, then collects the frames it gets, unmasked. */
    private static final class FakeGremlinServer implements AutoCloseable {
        private final ServerSocket socket = new ServerSocket(0);
        private final BlockingQueue<String> heads = new ArrayBlockingQueue<>(4);
        private final BlockingQueue<byte[]> messages = new ArrayBlockingQueue<>(16);
        private volatile boolean lastMasked;
        private volatile int lastOpcode;
        private volatile Socket connection;

        FakeGremlinServer(String reply) throws IOException {
            Thread.ofVirtual().start(() -> serve(reply));
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve(String reply) {
            try (Socket accepted = socket.accept()) {
                connection = accepted;
                InputStream in = accepted.getInputStream();
                byte[] head = GremlinWebSocketRelay.readHead(in);
                heads.add(head == null ? "" : new String(head, StandardCharsets.ISO_8859_1));
                if (head == null) {
                    return;
                }
                accepted.getOutputStream().write(reply.getBytes(StandardCharsets.ISO_8859_1));
                accepted.getOutputStream().flush();
                GremlinWebSocketRelay.Frame frame;
                while ((frame = GremlinWebSocketRelay.Frame.read(in, true)) != null) {
                    lastMasked = frame.masked();
                    lastOpcode = frame.opcode();
                    messages.add(frame.payload() == null ? new byte[0] : frame.unmasked());
                }
            } catch (IOException closed) {
                // The proxy or the test ended the connection.
            }
        }

        String head() throws InterruptedException {
            String head = heads.poll(5, TimeUnit.SECONDS);
            return head == null ? "" : head;
        }

        /** The next message, or {@code null} where none comes within a second. */
        byte[] nextMessage() throws InterruptedException {
            return messages.poll(1, TimeUnit.SECONDS);
        }

        boolean lastFrameWasMasked() {
            return lastMasked;
        }

        int lastOpcode() {
            return lastOpcode;
        }

        void send(byte[] bytes) throws IOException {
            connection.getOutputStream().write(bytes);
            connection.getOutputStream().flush();
        }

        @Override
        public void close() throws IOException {
            socket.close();
            Socket open = connection;
            if (open != null) {
                open.close();
            }
        }
    }
}
