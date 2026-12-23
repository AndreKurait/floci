package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A Neo4j cluster's proxy with IAM database authentication on, between a Bolt client by hand and a stand-in server. */
@ResourceLock(ParallelLocks.PORTS)
class BoltIamRelayTest {

    private static final byte[] HANDSHAKE = {0x60, 0x60, (byte) 0xB0, 0x17, 0, 4, 4, 5, 0, 0, 1, (byte) 0xFF,
            0, 0, 0, 4, 0, 0, 0, 0};
    private static final byte[] AGREED = {0, 0, 4, 5};

    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private FakeBoltServer server;
    private NeptuneGremlinProxy proxy;
    private int port;

    BoltIamRelayTest() {
        when(enforcement.signedCallerRefusal(anyString(), anyString(), anyString(), anyMap()))
                .thenReturn(Optional.empty());
    }

    @AfterEach
    void stop() throws IOException {
        proxy.stop();
        server.close();
    }

    @Test
    void aSignedLogonReachesTheServerWithoutItsTokenAndQueriesFollow() throws Exception {
        start("1.3.2.1");
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            assertArrayEquals(AGREED, client.getInputStream().readNBytes(4));
            send(client, hello(Map.of("user_agent", "test/1")), logon(token("/opencypher")), run());

            Map<String, Object> hello = BoltIamRelay.PackStream.singleMapField(server.message());
            assertEquals(Map.of("user_agent", "test/1"), hello);
            Map<String, Object> logon = BoltIamRelay.PackStream.singleMapField(server.message());
            assertEquals(Map.of("scheme", "none"), logon, "the token's principal, credentials and realm stay here");
            assertNotNull(server.message(), "the query goes on once signed in");
        }
        byte[] handshake = server.handshake();
        assertArrayEquals(new byte[4], Arrays.copyOfRange(handshake, 8, 12), "the manifest proposal is left out");
    }

    @Test
    void aBadSignatureWithAPipelinedQueryIsRefusedAndTheServerReceivesNothing() throws Exception {
        start("1.3.2.1");
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            client.getInputStream().readNBytes(4);
            Map<String, Object> bad = new LinkedHashMap<>(token("/opencypher"));
            String credentials = (String) bad.get("credentials");
            bad.put("credentials", credentials.replaceAll("Signature=[0-9a-f]+", "Signature=" + "0".repeat(64)));
            send(client, hello(Map.of("user_agent", "test/1")), logon(bad), run());

            String failure = failure(client);
            assertTrue(failure.contains("Neo.ClientError.Security.Unauthorized"), failure);
            assertFalse(failure.contains("Signature="), "the refusal names no credential");
            assertEquals(-1, client.getInputStream().read(), "then the connection closes");
        }
        assertNull(server.message(), "the server received nothing after the handshake");
    }

    @Test
    void aBolt50HelloCarryingItsTokenIsCheckedAndReachesTheServerAsNone() throws Exception {
        start("1.3.2.1");
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            client.getInputStream().readNBytes(4);
            Map<String, Object> fields = new LinkedHashMap<>(token("/opencypher"));
            fields.put("user_agent", "test/1");
            send(client, hello(fields));

            assertEquals(Map.of("user_agent", "test/1", "scheme", "none"),
                    BoltIamRelay.PackStream.singleMapField(server.message()));
        }
    }

    @Test
    void anUnsignedOrOtherwiseSignedSignInIsRefused() throws Exception {
        for (String path : List.of("none", "/other", "/")) {
            start("1.3.2.1");
            Map<String, Object> token = "none".equals(path) ? Map.of("scheme", "none") : token(path);
            try (Socket client = connect()) {
                send(client, HANDSHAKE);
                client.getInputStream().readNBytes(4);
                send(client, hello(Map.of()), logon(token));

                assertTrue(failure(client).contains("Unauthorized"), String.valueOf(token.get("credentials")));
            }
            stop();
        }
        start("1.3.2.1");
        assertSignsIn(token("/openCypher"), "the 1.2.0.0 release note's spelling");
        stop();
        start("1.1.1.0");
        assertSignsIn(token("/"), "an engine before 1.2.0.0 signs the root");
    }

    @Test
    void afterALogoffOnlyALogonGoesOn() throws Exception {
        start("1.3.2.1");
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            client.getInputStream().readNBytes(4);
            send(client, hello(Map.of()), logon(token("/opencypher")));
            server.message();
            server.message();

            send(client, BoltIamRelay.PackStream.chunked(new byte[] {(byte) 0xB0, BoltIamRelay.LOGOFF}), run());

            assertNotNull(server.message(), "the LOGOFF goes on");
            assertTrue(failure(client).contains("Unauthorized"));
        }
        assertNull(server.message(), "the query after it does not");
    }

    @Test
    void aMessageThatIsNotWellFormedIsRefused() throws Exception {
        start("1.3.2.1");
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            client.getInputStream().readNBytes(4);
            send(client, BoltIamRelay.PackStream.chunked(new byte[] {(byte) 0xB1, 0x01, (byte) 0xB2, 0x00}));

            assertTrue(failure(client).contains("Unauthorized"));
        }
        assertNull(server.message());
    }

    @Test
    void aRefusalReachesTheClientEveryTimeBeforeItsConnectionEnds() throws Exception {
        // The backend's connection is closed as the client is refused, which must not end the client's first.
        start("1.3.2.1");
        for (int attempt = 0; attempt < 50; attempt++) {
            try (Socket client = connect()) {
                send(client, HANDSHAKE);
                client.getInputStream().readNBytes(4);
                send(client, BoltIamRelay.PackStream.chunked(new byte[] {(byte) 0xB1, 0x01, (byte) 0xB2, 0x00}));

                assertTrue(failure(client).contains("Unauthorized"), "attempt " + attempt);
                assertEquals(-1, client.getInputStream().read(), "then the connection ends, attempt " + attempt);
            }
        }
    }

    private void assertSignsIn(Map<String, Object> token, String why) throws Exception {
        try (Socket client = connect()) {
            send(client, HANDSHAKE);
            client.getInputStream().readNBytes(4);
            send(client, hello(Map.of()), logon(token));
            assertNotNull(server.message(), why);
            assertEquals(Map.of("scheme", "none"), BoltIamRelay.PackStream.singleMapField(server.message()), why);
        }
    }

    private void start(String engine) throws Exception {
        server = new FakeBoltServer();
        port = FreePorts.startOnApplicationPort(chosen -> {
            NeptuneAccess access = new NeptuneAccess(true, "000000000000", "us-east-1", "cluster-ABC", engine,
                    Set.of("localhost"), chosen);
            proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), false, () -> access,
                    new NeptuneDataAccess(iamService, enforcement));
            proxy.start(chosen);
            return chosen;
        });
    }

    /** A basic token whose credentials are the headers of a {@code GET} of {@code path}, signed as Neptune's are. */
    private Map<String, Object> token(String path) {
        Map<String, String> credentials = new LinkedHashMap<>(new NeptuneTestSigner().sign("GET",
                "localhost:" + port, path, null));
        credentials.put("HttpMethod", "GET");
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("scheme", "basic");
        token.put("principal", "username");
        token.put("credentials", JacksonConfig.jsonMapper().writeValueAsString(credentials));
        token.put("realm", "realm");
        return token;
    }

    private static byte[] hello(Map<String, Object> fields) {
        return BoltIamRelay.PackStream.message(BoltIamRelay.HELLO, fields);
    }

    private static byte[] logon(Map<String, Object> token) {
        return BoltIamRelay.PackStream.message(BoltIamRelay.LOGON, token);
    }

    /** {@code RUN "RETURN 1" {} {}}. */
    private static byte[] run() {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.writeBytes(new byte[] {(byte) 0xB3, 0x10, (byte) 0x88});
        message.writeBytes("RETURN 1".getBytes(StandardCharsets.UTF_8));
        message.writeBytes(new byte[] {(byte) 0xA0, (byte) 0xA0});
        return BoltIamRelay.PackStream.chunked(message.toByteArray());
    }

    private Socket connect() throws IOException {
        Socket client = new Socket("127.0.0.1", port);
        client.setSoTimeout(10_000);
        return client;
    }

    private static void send(Socket client, byte[]... parts) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        client.getOutputStream().write(all.toByteArray());
        client.getOutputStream().flush();
    }

    /** A Bolt {@code FAILURE} the proxy answered with, as text. */
    private static String failure(Socket client) throws IOException {
        byte[] reply = client.getInputStream().readNBytes(2);
        assertEquals(2, reply.length, "a reply before the connection ended");
        int size = ((reply[0] & 0xFF) << 8) | (reply[1] & 0xFF);
        byte[] message = client.getInputStream().readNBytes(size);
        client.getInputStream().readNBytes(2);
        assertEquals((byte) 0x7F, message[1], "a FAILURE");
        return new String(message, StandardCharsets.UTF_8);
    }

    /** Agrees Bolt 5.4 with any handshake, then records each message it gets, its chunks as sent. */
    private static final class FakeBoltServer implements AutoCloseable {
        private final ServerSocket socket = new ServerSocket(0);
        private final BlockingQueue<byte[]> handshakes = new ArrayBlockingQueue<>(8);
        private final BlockingQueue<byte[]> messages = new ArrayBlockingQueue<>(16);

        FakeBoltServer() throws IOException {
            Thread.ofVirtual().start(this::serve);
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket accepted = socket.accept()) {
                    InputStream in = accepted.getInputStream();
                    byte[] handshake = in.readNBytes(20);
                    if (handshake.length < 20) {
                        continue;
                    }
                    handshakes.offer(handshake);
                    accepted.getOutputStream().write(AGREED);
                    ByteArrayOutputStream message = new ByteArrayOutputStream();
                    while (true) {
                        byte[] header = in.readNBytes(2);
                        if (header.length < 2) {
                            break;
                        }
                        int size = ((header[0] & 0xFF) << 8) | (header[1] & 0xFF);
                        message.writeBytes(header);
                        if (size == 0) {
                            messages.add(message.toByteArray());
                            message.reset();
                            continue;
                        }
                        message.writeBytes(in.readNBytes(size));
                    }
                } catch (IOException closed) {
                    // The proxy or the test ended the connection.
                }
            }
        }

        byte[] handshake() throws InterruptedException {
            return handshakes.poll(5, TimeUnit.SECONDS);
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
