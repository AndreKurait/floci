package io.floci.aws.services.msk.iam;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.ServerCertificateRenewal;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A client's connection to the listener over TLS, with a stand-in for the broker that notes all that reaches it. */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@Timeout(60)
class MskIamListenerTest {

    private static final AwsArnUtils.Arn CLUSTER = AwsArnUtils.parse("arn:aws:kafka:us-east-1:000000000000"
            + ":cluster/orders/11111111-2222-3333-4444-555555555555-1");
    private static final String BROKER = "b-1.orders.abc123.c1.kafka.us-east-1.amazonaws.com";
    private static final String SECOND = "b-2.orders.abc123.c1.kafka.us-east-1.amazonaws.com";
    private static final MskIamListeners.Place LOOPBACK = new MskIamListeners.Place("127.0.0.1", "127.0.0.1",
            List.of());
    private static final int TLS_ALERT = 21;
    private static final KafkaSchema HANDSHAKE = KafkaSchema.of("ErrorCode:int16 Mechanisms:string[]");
    private static final KafkaSchema AUTHENTICATED = KafkaSchema.of(
            "ErrorCode:int16 ErrorMessage:string? AuthBytes:bytes SessionLifetimeMs:int64");

    @TempDir
    Path directory;

    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private FlociCertificateAuthority authority;
    private Broker broker;
    private MskIamListener listener;

    @BeforeEach
    void listen() throws Exception {
        authority = FlociCertificateAuthority.loadOrCreate(directory);
        broker = new Broker();
        listener = listener(LOOPBACK, Duration.ofSeconds(30));
    }

    @AfterEach
    void close() throws IOException {
        listener.close();
        broker.close();
    }

    // Catches: a client that signs in not served, or sent on to a listener of the broker's own, which checks nobody.
    @Test
    void aClientThatSignsInIsServedByTheBrokerUnderTheIamAddress() throws Exception {
        for (String mechanism : MskIamToken.MECHANISMS) {
            try (Client client = new Client(BROKER)) {
                Map<Integer, int[]> versions = client.versions(0);
                assertArrayEquals(new int[] {4, 8}, versions.get(KafkaApi.METADATA.key()), "both take these");
                assertArrayEquals(new int[] {0, 1}, versions.get(MskIamConnection.SASL_HANDSHAKE), "for librdkafka");
                assertArrayEquals(new int[] {0, 7}, versions.get(KafkaApi.PRODUCE.key()), "for librdkafka");
                assertNull(versions.get(KafkaApi.FETCH.key()), "the broker takes only versions Floci does not");
                assertNull(versions.get(29), "one the broker takes, and Floci has no check for");

                Map<String, Object> signedIn = client.signIn(mechanism);

                assertEquals((short) 0, signedIn.get("ErrorCode"), mechanism);
                assertEquals(0L, signedIn.get("SessionLifetimeMs"));
                Map<String, Object> metadata = client.metadata();
                assertEquals(List.of(Map.of("NodeId", 1, "Host", BROKER, "Port", 9098, "Rack", "az1")),
                        metadata.get("Brokers"));
                assertEquals("00030008" + "00000007" + "000161" + "00000001" + "00066f7264657273" + "000000",
                        broker.next(), "as Kafka writes it, with the client's own name and number");
            }
        }
    }

    // Catches: a client that found the listener by another broker's name, or by one that is not the cluster's, told
    // that name is good.
    @Test
    void theCertificateNamesTheClustersBrokers() throws Exception {
        try (Client client = new Client(SECOND)) {
            assertNotNull(client.versions(0));
        }
        assertThrows(IOException.class, () -> new Client("b-1.stock.def456.c1.kafka.us-east-1.amazonaws.com"));
    }

    // Catches: a client answered in plain text, for which the aws:SecureTransport its policies are read with is untrue.
    @Test
    void aClientThatDoesNotUseTlsIsNotAnswered() throws Exception {
        try (Socket plain = new Socket("127.0.0.1", listener.port())) {
            plain.setSoTimeout(20_000);
            ByteArrayOutputStream versions = new ByteArrayOutputStream();
            versions.writeBytes(HexFormat.of().parseHex("0012" + "0000" + "00000007" + "0001" + "61"));
            MskIamConnection.writeMessage(plain.getOutputStream(), versions);

            int first;
            try {
                first = plain.getInputStream().read();
            } catch (SocketException e) {
                first = -1;
            }

            assertTrue(first == -1 || first == TLS_ALERT, "Kafka's answer starts with its length, not " + first);
        }
    }

    // Catches: anything of a client's reaching the broker before the client signed in.
    @Test
    void nothingReachesTheBrokerBeforeTheClientSignedIn() throws Exception {
        try (Client client = new Client(BROKER)) {
            client.send(KafkaApi.METADATA.key(), 8, "00000000" + "000000");
            assertTrue(client.isClosed());
        }
        try (Client client = new Client(BROKER)) {
            assertEquals((short) 0, client.handshake("AWS_MSK_IAM").get("ErrorCode"));
            client.send(KafkaApi.PRODUCE.key(), 8, "ffff" + "0000" + "00000000" + "00000000");
            assertTrue(client.isClosed(), "a mechanism chosen is no sign-in");
        }
        try (Client client = new Client(BROKER)) {
            client.send(MskIamConnection.SASL_AUTHENTICATE, 1, "00000000");
            assertTrue(client.isClosed(), "a sign-in without a mechanism");
        }
        try (Client client = new Client(BROKER)) {
            client.send(MskIamConnection.SASL_HANDSHAKE, 0, "000b" + "4157535f4d534b5f49414d");
            assertTrue(client.isClosed(), "a handshake that sends its sign-in outside Kafka's requests");
        }
        assertEquals(0, broker.connections.size());
    }

    // Catches: a client whose sign-in is refused kept connected, to try again without end.
    @Test
    void aRefusedClientIsToldAndDisconnected() throws Exception {
        when(enforcement.signedCallerRefusal(anyString(), eq("kafka-cluster:Connect"), anyString(), anyMap()))
                .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn", null, "no")));
        try (Client client = new Client(BROKER)) {
            Map<String, Object> refused = client.signIn("AWS_MSK_IAM");

            assertEquals((short) 58, refused.get("ErrorCode"), "SASL_AUTHENTICATION_FAILED");
            assertTrue(refused.get("ErrorMessage").toString().endsWith("Access denied"), refused.toString());
            assertTrue(client.isClosed());
        }
        try (Client client = new Client(BROKER)) {
            Map<String, Object> unknown = client.handshake("SCRAM-SHA-512");
            assertEquals((short) 33, unknown.get("ErrorCode"), "UNSUPPORTED_SASL_MECHANISM");
            assertEquals(List.of("AWS_MSK_IAM", "OAUTHBEARER"), unknown.get("Mechanisms"));
            assertTrue(client.isClosed());
        }
        assertEquals(0, broker.connections.size());
    }

    // Catches: a signed-in client that fills Floci's memory with one request that names a great many topics.
    @Test
    void aRequestThatListsTooMuchEndsTheConnection() throws Exception {
        try (Client client = new Client(BROKER)) {
            client.signIn("AWS_MSK_IAM");
            int topics = MskIamConnection.MAX_REQUEST_ENTRIES + 1;
            client.send(KafkaApi.METADATA.key(), 8, "%08x".formatted(topics) + "0000".repeat(topics) + "000000");
            assertTrue(client.isClosed());
        }
        assertNull(broker.requests.poll());
    }

    // Catches: a request Floci cannot read whole, so did not check whole, passed on.
    @Test
    void aRequestThatIsNotUnderstoodEndsTheConnection() throws Exception {
        Map<String, Object[]> requests = Map.of(
                "a type there is no check for", new Object[] {29, 1, "00"},
                "a version in the second encoding", new Object[] {KafkaApi.METADATA.key(), 9, "0100"},
                "bytes after the last field", new Object[] {KafkaApi.METADATA.key(), 8, "00000000" + "00000000"},
                "a field cut short", new Object[] {KafkaApi.METADATA.key(), 8, "00000001" + "0006"},
                "a second sign-in", new Object[] {MskIamConnection.SASL_HANDSHAKE, 1, "00054f41555448"});
        for (Map.Entry<String, Object[]> request : requests.entrySet()) {
            try (Client client = new Client(BROKER)) {
                client.signIn("AWS_MSK_IAM");
                client.send((int) request.getValue()[0], (int) request.getValue()[1], (String) request.getValue()[2]);
                assertTrue(client.isClosed(), request.getKey());
            }
        }
        assertNull(broker.requests.poll(), "the broker got none of them");
    }

    // Catches: a refusal that ends the connection where Kafka answers it, or an answer that is not the request's.
    @Test
    void aRefusedRequestIsAnsweredAndTheConnectionGoesOn() throws Exception {
        when(enforcement.signedCallerRefusal(anyString(), eq("kafka-cluster:AlterGroup"), anyString(), anyMap()))
                .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn", null, "no")));
        try (Client client = new Client(BROKER)) {
            client.signIn("AWS_MSK_IAM");
            client.send(KafkaApi.HEARTBEAT.key(), 3, "000167" + "00000001" + "00016d" + "ffff");
            assertEquals("00000000" + "001e", client.receive(), "GROUP_AUTHORIZATION_FAILED");
            assertNull(broker.requests.poll());
            assertNotNull(client.metadata());
        }
    }

    // Catches: a client that lost only the action to connect served for as long as it keeps its connection.
    @Test
    void aClientThatMayNoLongerConnectIsDisconnected() throws Exception {
        try (Client client = new Client(BROKER)) {
            client.signIn("AWS_MSK_IAM");
            assertNotNull(client.metadata());
            assertNotNull(broker.next());
            when(enforcement.signedCallerRefusal(anyString(), eq("kafka-cluster:Connect"), anyString(), anyMap()))
                    .thenReturn(Optional.of(new IamEnforcementFilter.CallerRefusal("arn", null, "no")));

            client.send(KafkaApi.METADATA.key(), 8, "00000000" + "000000");

            assertTrue(client.isClosed());
            assertNull(broker.requests.poll(), "the broker got no more of it");
        }
    }

    // Catches: a client that does not understand the versions Floci answers in, as Kafka 4's ask for in the newest.
    @Test
    void theVersionsAreAnsweredInTheVersionTheClientAskedFor() throws Exception {
        try (Client client = new Client(BROKER)) {
            Map<Integer, int[]> plain = client.versions(0);
            for (int version = 1; version <= 4; version++) {
                Map<Integer, int[]> versions = client.versions(version);
                assertEquals(plain.keySet(), versions.keySet(), "version " + version);
                plain.forEach((api, range) -> assertArrayEquals(range, versions.get(api), "request " + api));
            }
            client.send(MskIamConnection.API_VERSIONS, 99, "00");
            assertEquals("0023" + "00000001" + "0012" + "0000" + "0004", client.receive(),
                    "UNSUPPORTED_VERSION in the oldest version, with the ones there are");
        }
    }

    // Catches: a connection held open by a client that never signs in, or does so one byte at a time.
    @Test
    void aClientHasSoLongToSignIn() throws Exception {
        try (MskIamListenerCloser brief = new MskIamListenerCloser(listener(LOOPBACK, Duration.ofMillis(300)));
                Client client = new Client(BROKER, brief.listener().port());
                Socket silent = new Socket("127.0.0.1", brief.listener().port())) {
            assertTrue(client.isClosed(), "after its TLS handshake");
            silent.setSoTimeout(20_000);
            assertEquals(-1, silent.getInputStream().read(), "before it");
        }
        try (MskIamListenerCloser brief = new MskIamListenerCloser(listener(LOOPBACK, Duration.ofSeconds(2)));
                Client client = new Client(BROKER, brief.listener().port())) {
            client.signIn("AWS_MSK_IAM");
            Thread.sleep(2500);
            assertNotNull(client.metadata(), "a client that signed in stays");
        }
    }

    // Catches: a connection taken from outside the network the cluster's relays are on.
    @Test
    void aConnectionFromElsewhereIsNotTaken() throws Exception {
        MskIamListeners.Place relays = new MskIamListeners.Place("127.0.0.1", "127.0.0.1", List.of("10.9.0.0/16"));
        try (MskIamListenerCloser other = new MskIamListenerCloser(listener(relays, Duration.ofSeconds(30)));
                Socket socket = new Socket("127.0.0.1", other.listener().port())) {
            socket.setSoTimeout(20_000);
            assertEquals(-1, socket.getInputStream().read());
        }
        assertTrue(new MskIamListeners.Place("10.9.0.2", "10.9.0.2", List.of("10.9.0.0/16"))
                .admits(InetAddress.getByName("10.9.0.7")));
    }

    // Catches: clients still served once the cluster's relays stop, as when its broker is replaced.
    @Test
    void closingTheListenerEndsItsConnections() throws Exception {
        try (Client client = new Client(BROKER)) {
            client.signIn("AWS_MSK_IAM");
            client.metadata();

            listener.close();

            assertTrue(client.isClosed());
            assertThrows(IOException.class, () -> new Client(BROKER));
        }
    }

    private MskIamListener listener(MskIamListeners.Place place, Duration signInTime) throws Exception {
        return new MskIamListener(CLUSTER, new MskIamListeners.Cluster(CLUSTER.toString(), List.of(BROKER, SECOND),
                new MskIamListeners.Broker("127.0.0.1", broker.port())), place,
                new MskIamAccess(mock(IamService.class), enforcement, new ObjectMapper()),
                new ServerCertificateRenewal(authority, new CertificateGenerator(), Clock.systemUTC()), signInTime);
    }

    private record MskIamListenerCloser(MskIamListener listener) implements Closeable {
        @Override
        public void close() {
            listener.close();
        }
    }

    private static String hex(ByteArrayOutputStream bytes) {
        return HexFormat.of().formatHex(bytes.toByteArray());
    }

    /** A Kafka client that writes what it is told, as {@code a} with the correlation ID 7. */
    private final class Client implements Closeable {

        private final SSLSocket socket;
        private final DataInputStream in;

        Client(String host) throws Exception {
            this(host, listener.port());
        }

        Client(String host, int port) throws Exception {
            KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            trusted.setCertificateEntry("floci", authority.certificate());
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trusted);
            SSLContext tls = SSLContext.getInstance("TLS");
            tls.init(null, trust.getTrustManagers(), null);
            Socket plain = new Socket("127.0.0.1", port);
            plain.setSoTimeout(20_000);
            socket = (SSLSocket) tls.getSocketFactory().createSocket(plain, host, port, true);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            socket.setSSLParameters(parameters);
            try {
                socket.startHandshake();
            } catch (IOException e) {
                plain.close();
                throw e;
            }
            in = new DataInputStream(socket.getInputStream());
        }

        void send(int api, int version, String body) throws IOException {
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            KafkaSchema.writeNumber(api, 2, request);
            KafkaSchema.writeNumber(version, 2, request);
            KafkaSchema.writeNumber(7, 4, request);
            KafkaSchema.writeText("a", true, request);
            request.writeBytes(HexFormat.of().parseHex(body));
            MskIamConnection.writeMessage(socket.getOutputStream(), request);
        }

        private ByteBuffer receiveBytes() throws IOException {
            ByteBuffer response = MskIamConnection.readMessage(in, 1 << 20);
            assertEquals(7, response.getInt());
            return response.slice();
        }

        /** The next response, after its correlation ID. */
        String receive() throws IOException {
            ByteBuffer response = receiveBytes();
            byte[] bytes = new byte[response.remaining()];
            response.get(bytes);
            return HexFormat.of().formatHex(bytes);
        }

        /** Whether the listener ends the connection without another answer. */
        boolean isClosed() {
            try {
                return in.read() == -1;
            } catch (IOException e) {
                return !(e instanceof SocketTimeoutException);
            }
        }

        Map<Integer, int[]> versions(int version) throws IOException {
            // From version 3 the request names the client's software, and ends in its tags.
            send(MskIamConnection.API_VERSIONS, version, version < 3 ? "" : "00" + "0261" + "0231" + "00");
            ByteBuffer response = receiveBytes();
            assertEquals(0, response.getShort());
            int count = version < 3 ? response.getInt() : response.get() - 1;
            Map<Integer, int[]> versions = new HashMap<>();
            for (int i = 0; i < count; i++) {
                versions.put((int) response.getShort(), new int[] {response.getShort(), response.getShort()});
                assertEquals(0, version < 3 ? 0 : response.get(), "no tags");
            }
            assertEquals(0, version < 1 ? 0 : response.getInt(), "no throttling");
            assertEquals(0, version < 3 ? 0 : response.get(), "no tags");
            assertEquals(0, response.remaining());
            return versions;
        }

        Map<String, Object> handshake(String mechanism) throws IOException {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            KafkaSchema.writeText(mechanism, false, body);
            send(MskIamConnection.SASL_HANDSHAKE, 1, hex(body));
            return HANDSHAKE.read(receiveBytes(), 1);
        }

        /** Signs in with the local test key. */
        Map<String, Object> signIn(String mechanism) throws IOException {
            assertEquals((short) 0, handshake(mechanism).get("ErrorCode"));
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            MskIamTestSigner signer = new MskIamTestSigner();
            KafkaSchema.of("AuthBytes:bytes").write(Map.of("AuthBytes", MskIamToken.AWS_MSK_IAM.equals(mechanism)
                    ? signer.awsMskIam(BROKER) : signer.oauthBearer()), 0, body);
            send(MskIamConnection.SASL_AUTHENTICATE, 1, hex(body));
            return AUTHENTICATED.read(receiveBytes(), 1);
        }

        Map<String, Object> metadata() throws IOException {
            send(KafkaApi.METADATA.key(), 8, "00000001" + "00066f7264657273" + "000000");
            return KafkaApi.METADATA.response().read(receiveBytes(), 8);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    /** Answers the versions, and metadata that names its own address. */
    private static final class Broker implements Closeable {

        private final ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        /** Every connection, and every request but those for the versions, in hexadecimal. */
        private final BlockingQueue<Socket> connections = new LinkedBlockingQueue<>();
        private final BlockingQueue<String> requests = new LinkedBlockingQueue<>();

        Broker() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try {
                        Socket client = socket.accept();
                        connections.add(client);
                        Thread.ofVirtual().start(() -> serve(client));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        private void serve(Socket client) {
            try (client) {
                DataInputStream in = new DataInputStream(client.getInputStream());
                while (true) {
                    ByteBuffer request = MskIamConnection.readMessage(in, 1 << 20);
                    int api = request.getShort(0);
                    ByteArrayOutputStream response = new ByteArrayOutputStream();
                    KafkaSchema.writeNumber(request.getInt(4), 4, response);
                    if (api == MskIamConnection.API_VERSIONS) {
                        KafkaSchema.of("ErrorCode:int16 ApiKeys[ Key:int16 Oldest:int16 Newest:int16 ]")
                                .write(Map.of("ApiKeys", List.of(
                                        Map.of("Key", KafkaApi.METADATA.key(), "Oldest", 0, "Newest", 12),
                                        Map.of("Key", KafkaApi.PRODUCE.key(), "Oldest", 0, "Newest", 7),
                                        Map.of("Key", KafkaApi.HEARTBEAT.key(), "Oldest", 0, "Newest", 2),
                                        Map.of("Key", KafkaApi.FETCH.key(), "Oldest", 12, "Newest", 16),
                                        Map.of("Key", 29, "Oldest", 0, "Newest", 3))), 0, response);
                    } else {
                        requests.add(HexFormat.of().formatHex(request.array()));
                        KafkaApi.METADATA.response().write(Map.of("Brokers", List.of(Map.of("NodeId", 1, "Host",
                                "floci-aws-msk-x", "Port", 9092, "Rack", "az1"))), 8, response);
                    }
                    MskIamConnection.writeMessage(client.getOutputStream(), response);
                }
            } catch (IOException e) {
                // The listener closed its connection.
                assertNotNull(e);
            }
        }

        int port() {
            return socket.getLocalPort();
        }

        String next() throws InterruptedException {
            return requests.poll(20, TimeUnit.SECONDS);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
