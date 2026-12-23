package io.floci.aws.services.msk.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Answer;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Close;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Forward;
import io.floci.aws.services.msk.iam.KafkaRequestGate.Permissions;
import io.floci.aws.services.msk.iam.KafkaSchema.MalformedMessageException;
import org.jboss.logging.Logger;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * One client's connection to an MSK cluster's IAM listener, inside its TLS. Until the client has signed in it gets no
 * further than Kafka's version and SASL requests, and the broker is not connected. After that its requests are
 * handled one at a time and in order, as a Kafka broker handles those of one connection: each is read whole, decided
 * by {@link KafkaRequestGate}, and written anew for the broker from what was read, so the broker gets exactly what was
 * checked. A request that is not one of {@link KafkaApi}, or not what that says, ends the connection.
 */
final class MskIamConnection {

    private static final Logger LOG = Logger.getLogger(MskIamConnection.class);

    static final int API_VERSIONS = 18;
    static final int SASL_HANDSHAKE = 17;
    static final int SASL_AUTHENTICATE = 36;
    private static final int NEWEST_API_VERSIONS = 4;
    /** The first version in Kafka's second encoding, which the request for the versions alone is answered in. */
    private static final int FLEXIBLE_API_VERSIONS = 3;
    private static final int NEWEST_SASL_AUTHENTICATE = 1;
    private static final short UNSUPPORTED_SASL_MECHANISM = 33;
    private static final short UNSUPPORTED_VERSION = 35;
    private static final short SASL_AUTHENTICATION_FAILED = 58;
    /** A sign-in message with a long session token is a few kilobytes. */
    static final int MAX_SIGN_IN_BYTES = 64 * 1024;
    /** Kafka's default {@code socket.request.max.bytes}. */
    private static final int MAX_REQUEST_BYTES = 100 * 1024 * 1024;
    /** Topics, partitions and whatever else a request lists, together: many times what an MSK broker holds. */
    static final int MAX_REQUEST_ENTRIES = 100_000;

    private static final KafkaSchema HANDSHAKE_REQUEST = KafkaSchema.of("Mechanism:string");
    private static final KafkaSchema HANDSHAKE_RESPONSE = KafkaSchema.of("ErrorCode:int16 Mechanisms:string[]");
    private static final KafkaSchema AUTHENTICATE_REQUEST = KafkaSchema.of("AuthBytes:bytes");
    private static final KafkaSchema AUTHENTICATE_RESPONSE = KafkaSchema.of(
            "ErrorCode:int16 ErrorMessage:string? AuthBytes:bytes SessionLifetimeMs@1+:int64");

    /** What a connection needs to know of the cluster it is to. */
    interface Cluster {

        AwsArnUtils.Arn arn();

        /** The broker's name and port as clients connect to it. */
        String advertisedHost();

        int advertisedPort();

        /** The permissions of the client that signs in with {@code message}, or empty when it is refused. */
        Optional<Permissions> signIn(String mechanism, ByteBuffer message);

        /** The versions the broker itself takes of each request, oldest and newest, by its key. */
        Map<Integer, int[]> brokerVersions() throws IOException;

        Socket connectToBroker() throws IOException;
    }

    private final Socket client;
    private final Cluster cluster;
    private final Runnable signedIn;
    private String mechanism;
    private Permissions permissions;
    private KafkaRequestGate gate;

    /**
     * @param client   the connection, its TLS already up
     * @param signedIn called once the client has signed in
     */
    MskIamConnection(Socket client, Cluster cluster, Runnable signedIn) {
        this.client = client;
        this.cluster = cluster;
        this.signedIn = signedIn;
    }

    /** Serves the client until it closes the connection or is refused. */
    void serve() throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(client.getInputStream()));
        OutputStream out = client.getOutputStream();
        try {
            while (gate == null) {
                if (!signIn(readMessage(in, MAX_SIGN_IN_BYTES), out)) {
                    return;
                }
            }
            signedIn.run();
            try (Socket broker = cluster.connectToBroker()) {
                DataInputStream fromBroker = new DataInputStream(new BufferedInputStream(broker.getInputStream()));
                while (relay(readMessage(in, MAX_REQUEST_BYTES), out, fromBroker, broker.getOutputStream())) {
                    // Each request is done with before the next is read.
                }
            }
        } catch (EOFException e) {
            LOG.tracev("A connection to {0} ended", cluster.arn());
        } catch (MalformedMessageException e) {
            LOG.debugv("A connection to {0} is closed: {1}", cluster.arn(), e.getMessage());
        }
    }

    /** Handles a request sent before the client has signed in; false when the connection ends with it. */
    private boolean signIn(ByteBuffer message, OutputStream out) throws IOException {
        int api = number(message, 2);
        int version = number(message, 2);
        int correlationId = number(message, 4);
        if (api == API_VERSIONS) {
            answerVersions(version, correlationId, out);
            return true;
        }
        readClientId(message);
        if (api == SASL_HANDSHAKE && version == 1 && mechanism == null) {
            String asked = (String) HANDSHAKE_REQUEST.read(message, version).get("Mechanism");
            boolean known = MskIamToken.MECHANISMS.contains(asked);
            send(out, correlationId, HANDSHAKE_RESPONSE, version, Map.of(
                    "ErrorCode", known ? (short) 0 : UNSUPPORTED_SASL_MECHANISM, "Mechanisms", MskIamToken.MECHANISMS));
            mechanism = known ? asked : null;
            return known;
        }
        if (api == SASL_AUTHENTICATE && version >= 0 && version <= NEWEST_SASL_AUTHENTICATE && mechanism != null) {
            ByteBuffer token = (ByteBuffer) AUTHENTICATE_REQUEST.read(message, version).get("AuthBytes");
            return authenticate(token, version, correlationId, out);
        }
        LOG.debugv("A connection to {0} is closed: it sent request {1}, version {2}, before it signed in",
                cluster.arn(), api, version);
        return false;
    }

    private boolean authenticate(ByteBuffer token, int version, int correlationId, OutputStream out)
            throws IOException {
        String requestId = UUID.randomUUID().toString();
        Optional<Permissions> granted = cluster.signIn(mechanism, token);
        if (granted.isEmpty()) {
            send(out, correlationId, AUTHENTICATE_RESPONSE, version, Map.of("ErrorCode", SASL_AUTHENTICATION_FAILED,
                    "ErrorMessage", "[" + requestId + "]: Access denied"));
            return false;
        }
        // OAUTHBEARER's success is an empty message. A session has no end of its own: the key and its policies are
        // asked for again with every request.
        byte[] answer = MskIamToken.AWS_MSK_IAM.equals(mechanism)
                ? ("{\"version\":\"" + MskIamToken.VERSION + "\",\"request-id\":\"" + requestId + "\"}")
                        .getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        send(out, correlationId, AUTHENTICATE_RESPONSE, version, Map.of("AuthBytes", ByteBuffer.wrap(answer)));
        permissions = granted.get();
        gate = new KafkaRequestGate(permissions, cluster.advertisedHost(), cluster.advertisedPort());
        return true;
    }

    /** Handles a signed-in client's request; false when the connection ends with it. */
    private boolean relay(ByteBuffer message, OutputStream out, DataInputStream fromBroker, OutputStream toBroker)
            throws IOException {
        int key = number(message, 2);
        int version = number(message, 2);
        int correlationId = number(message, 4);
        if (!permissions.allows(KafkaPermission.CONNECT)) {
            LOG.debugv("A connection to {0} is closed: the client may no longer connect", cluster.arn());
            return false;
        }
        if (key == API_VERSIONS) {
            answerVersions(version, correlationId, out);
            return true;
        }
        KafkaApi api = KafkaApi.of(key).filter(known -> known.takes(version)).orElseThrow(() ->
                new MalformedMessageException("request " + key + ", version " + version + ", is not one it takes"));
        String clientId = readClientId(message);
        switch (gate.decide(api, version, api.request().read(message, version, MAX_REQUEST_ENTRIES))) {
            case Answer answer -> send(out, correlationId, api.response(), version, answer.response());
            case Close close -> {
                LOG.debugv("A connection to {0} is closed: {1}", cluster.arn(), close.reason());
                return false;
            }
            case Forward forward -> {
                ByteArrayOutputStream request = new ByteArrayOutputStream();
                KafkaSchema.writeNumber(key, 2, request);
                KafkaSchema.writeNumber(version, 2, request);
                KafkaSchema.writeNumber(correlationId, 4, request);
                KafkaSchema.writeText(clientId, true, request);
                api.request().write(forward.request(), version, request);
                writeMessage(toBroker, request);
                if (forward.answered()) {
                    passResponse(api, version, correlationId, forward.edit(), fromBroker, out);
                }
            }
        }
        return true;
    }

    private static void passResponse(KafkaApi api, int version, int correlationId,
                                     UnaryOperator<Map<String, Object>> edit, DataInputStream fromBroker,
                                     OutputStream out) throws IOException {
        ByteBuffer response = readMessage(fromBroker, Integer.MAX_VALUE);
        if (number(response, 4) != correlationId) {
            throw new MalformedMessageException("the broker answered another request");
        }
        if (edit != null) {
            send(out, correlationId, api.response(), version, edit.apply(api.response().read(response, version)));
            return;
        }
        ByteArrayOutputStream unchanged = new ByteArrayOutputStream(response.limit());
        unchanged.write(response.array(), 0, response.limit());
        writeMessage(out, unchanged);
    }

    /**
     * The requests a client may send, each in the versions both Floci and the broker take. Two are said to start at
     * version 0 for librdkafka, which many clients are built on and which sends neither in that version: it signs in
     * only where it sees that of the SASL handshake, and compresses only where it sees that of a produce request, as
     * Kafka's own brokers say for it too (KAFKA-18659).
     */
    private void answerVersions(int version, int correlationId, OutputStream out) throws IOException {
        Map<Integer, int[]> versions = new HashMap<>(Map.of(API_VERSIONS, new int[] {0, NEWEST_API_VERSIONS}));
        boolean known = version >= 0 && version <= NEWEST_API_VERSIONS;
        if (known) {
            versions.put(SASL_HANDSHAKE, new int[] {0, 1});
            versions.put(SASL_AUTHENTICATE, new int[] {0, NEWEST_SASL_AUTHENTICATE});
            Map<Integer, int[]> brokers = cluster.brokerVersions();
            for (KafkaApi api : KafkaApi.values()) {
                int[] taken = brokers.get(api.key());
                if (taken != null && Math.max(taken[0], api.oldest()) <= Math.min(taken[1], api.newest())) {
                    versions.put(api.key(), new int[] {api == KafkaApi.PRODUCE ? 0 : Math.max(taken[0], api.oldest()),
                            Math.min(taken[1], api.newest())});
                }
            }
        }
        // As KIP-511 has it, a version that is not known is answered in the oldest one.
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        KafkaSchema.writeNumber(correlationId, 4, response);
        KafkaSchema.writeNumber(known ? 0 : UNSUPPORTED_VERSION, 2, response);
        boolean flexible = known && version >= FLEXIBLE_API_VERSIONS;
        // The flexible encoding counts an array one higher, in seven bits a byte, and ends a structure with its tags.
        KafkaSchema.writeNumber(flexible ? versions.size() + 1 : versions.size(), flexible ? 1 : 4, response);
        versions.forEach((key, range) -> {
            KafkaSchema.writeNumber(key, 2, response);
            KafkaSchema.writeNumber(range[0], 2, response);
            KafkaSchema.writeNumber(range[1], 2, response);
            if (flexible) {
                response.write(0);
            }
        });
        if (known && version >= 1) {
            KafkaSchema.writeNumber(0, 4, response);
        }
        if (flexible) {
            response.write(0);
        }
        writeMessage(out, response);
    }

    private static void send(OutputStream out, int correlationId, KafkaSchema schema, int version,
                             Map<String, Object> response) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        KafkaSchema.writeNumber(correlationId, 4, message);
        schema.write(response, version, message);
        writeMessage(out, message);
    }

    static void writeMessage(OutputStream out, ByteArrayOutputStream message) throws IOException {
        ByteArrayOutputStream size = new ByteArrayOutputStream(4);
        KafkaSchema.writeNumber(message.size(), 4, size);
        out.write(size.toByteArray());
        message.writeTo(out);
        out.flush();
    }

    /** The next message, whole. Its size is what the sender says, so no memory is set aside for it up front. */
    static ByteBuffer readMessage(DataInputStream in, int maxBytes) throws IOException {
        int size = in.readInt();
        if (size < 0 || size > maxBytes) {
            throw new MalformedMessageException("a message of " + size + " bytes is not taken");
        }
        byte[] message = in.readNBytes(size);
        if (message.length < size) {
            throw new EOFException();
        }
        return ByteBuffer.wrap(message);
    }

    private static int number(ByteBuffer message, int size) {
        if (message.remaining() < size) {
            throw new MalformedMessageException("the message ends inside its header");
        }
        return size == 2 ? message.getShort() : message.getInt();
    }

    private static String readClientId(ByteBuffer message) {
        int length = number(message, 2);
        if (length == -1) {
            return null;
        }
        if (length < 0 || length > message.remaining()) {
            throw new MalformedMessageException("the client's name does not fit");
        }
        byte[] name = new byte[length];
        message.get(name);
        return new String(name, StandardCharsets.UTF_8);
    }

    /**
     * Asks the broker behind {@code broker} which versions it takes of each request, oldest and newest, by the
     * request's key.
     */
    static Map<Integer, int[]> askVersions(Socket broker) throws IOException {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        KafkaSchema.writeNumber(API_VERSIONS, 2, request);
        KafkaSchema.writeNumber(0, 2, request);
        KafkaSchema.writeNumber(0, 4, request);
        KafkaSchema.writeText("floci", true, request);
        writeMessage(broker.getOutputStream(), request);
        ByteBuffer response = readMessage(new DataInputStream(broker.getInputStream()), MAX_SIGN_IN_BYTES);
        number(response, 4);
        Map<String, Object> read = KafkaSchema.of("ErrorCode:int16 ApiKeys[ ApiKey:int16 MinVersion:int16 "
                + "MaxVersion:int16 ]").read(response, 0);
        if ((Short) read.get("ErrorCode") != 0) {
            throw new IOException("The broker answered error " + read.get("ErrorCode") + " when asked its versions");
        }
        Map<Integer, int[]> versions = new HashMap<>();
        for (Object entry : (List<?>) read.get("ApiKeys")) {
            Map<?, ?> api = (Map<?, ?>) entry;
            versions.put(((Short) api.get("ApiKey")).intValue(),
                    new int[] {(Short) api.get("MinVersion"), (Short) api.get("MaxVersion")});
        }
        return versions;
    }
}
