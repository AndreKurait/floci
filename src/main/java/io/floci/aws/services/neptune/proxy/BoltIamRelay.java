package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.JacksonConfig;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One Bolt connection to a Neo4j cluster with IAM database authentication on, as Neptune's openCypher endpoint takes
 * one: the client signs in with a basic token whose {@code credentials} are the SigV4 headers of a signed
 * {@code GET /opencypher} ({@code /openCypher} too, as both are written; {@code /} on an engine before 1.2.0.0).
 *
 * <p>Nothing of the client's reaches the backend until a sign-in verifies: a message other than {@code HELLO} or
 * {@code LOGON} before it is refused, as is one after a {@code LOGOFF} other than {@code LOGON}, and a pipelined
 * {@code HELLO} waits for the {@code LOGON} it comes with. The backend, which runs with authentication off, is sent
 * the sign-in again without its token: only {@code scheme: "none"} and the fields that are not the token's. A refusal
 * is Bolt's {@code FAILURE} with {@code Neo.ClientError.Security.Unauthorized}, naming why and no credential, and the
 * connection closes. Queries are not classified one by one: a caller must be allowed all three query actions to sign
 * in, on an engine that authorizes queries.
 */
final class BoltIamRelay {

    static final byte[] MAGIC = {0x60, 0x60, (byte) 0xB0, 0x17};
    static final int HELLO = 0x01;
    static final int GOODBYE = 0x02;
    static final int LOGON = 0x6A;
    static final int LOGOFF = 0x6B;
    static final int FAILURE = 0x7F;
    /** The most a sign-in message may take, buffered whole to be checked. */
    static final int MAX_SIGN_IN_BYTES = 64 * 1024;
    /** How far a signed sign-in's {@code X-Amz-Date} may be from now, as Neptune's Bolt tokens are good for. */
    static final Duration SIGN_IN_VALIDITY = Duration.ofMinutes(5);
    static final Set<String> TOKEN_FIELDS = Set.of("scheme", "principal", "credentials", "realm");

    private static final Logger LOG = Logger.getLogger(BoltIamRelay.class);
    private static final DateTimeFormatter AMZ_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";

    private final String clusterId;
    private final NeptuneConnectionGate gate;
    private final Socket client;
    private final Socket backend;
    private final InputStream clientIn;
    private final OutputStream clientOut;
    private final InputStream backendIn;
    private final OutputStream backendOut;
    private final Object clientWrites = new Object();
    private boolean admitted;
    private byte[] pendingHello;
    private boolean helloSent;

    BoltIamRelay(String clusterId, NeptuneConnectionGate gate, Socket client, Socket backend) throws IOException {
        this.clusterId = clusterId;
        this.gate = gate;
        this.client = client;
        this.backend = backend;
        this.clientIn = new BufferedInputStream(client.getInputStream());
        this.clientOut = client.getOutputStream();
        this.backendIn = backend.getInputStream();
        this.backendOut = backend.getOutputStream();
    }

    /**
     * The version handshake, passed on: the client's magic and four proposals, a proposal of the newer manifest
     * handshake left out so the server answers with one version, then the server's answer. Whether a version was
     * agreed, so messages follow.
     */
    boolean handshake() throws IOException {
        byte[] hello = clientIn.readNBytes(20);
        if (hello.length != 20 || hello[0] != MAGIC[0] || hello[1] != MAGIC[1] || hello[2] != MAGIC[2]
                || hello[3] != MAGIC[3]) {
            return false;
        }
        for (int at = 4; at < 20; at += 4) {
            if ((hello[at + 2] & 0xFF) == 0x01 && (hello[at + 3] & 0xFF) == 0xFF) {
                hello[at] = hello[at + 1] = hello[at + 2] = hello[at + 3] = 0;
            }
        }
        backendOut.write(hello);
        backendOut.flush();
        byte[] version = backendIn.readNBytes(4);
        if (version.length != 4) {
            return false;
        }
        clientOut.write(version);
        clientOut.flush();
        return (version[0] | version[1] | version[2] | version[3]) != 0;
    }

    /** The client's messages to the server, until the client closes its side or is refused. */
    void clientToBackend() throws IOException {
        while (true) {
            int size = readChunkSize(clientIn);
            if (size < 0) {
                return;
            }
            if (size == 0) {
                // A no-op chunk, between messages: passed on only once signed in.
                if (admitted) {
                    backendOut.write(new byte[2]);
                    backendOut.flush();
                }
                continue;
            }
            byte[] first = readFully(clientIn, size);
            int signature = signature(first);
            if (!admitted || signature == HELLO || signature == LOGON || signature == LOGOFF) {
                byte[] message = rest(first);
                if (message == null) {
                    refuse("a sign-in message longer than " + MAX_SIGN_IN_BYTES + " bytes");
                    return;
                }
                if (!handle(signature, message)) {
                    return;
                }
                continue;
            }
            writeChunk(backendOut, first);
            copyRestOfMessage();
            backendOut.flush();
        }
    }

    /** The server's messages to the client, as they come. */
    void backendToClient() throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = backendIn.read(buffer)) >= 0) {
            synchronized (clientWrites) {
                clientOut.write(buffer, 0, read);
                clientOut.flush();
            }
        }
    }

    /** Handles a sign-in message, or any message before sign-in; whether the connection goes on. */
    private boolean handle(int signature, byte[] message) throws IOException {
        Map<String, Object> fields;
        try {
            fields = signature == LOGOFF || signature == GOODBYE ? Map.of() : PackStream.singleMapField(message);
        } catch (IllegalArgumentException e) {
            refuse("a message that is not well-formed PackStream");
            return false;
        }
        if (signature == HELLO && !helloSent && pendingHello == null && !admitted) {
            if (fields.containsKey("scheme")) {
                // Bolt 5.0 and earlier: the token is in the HELLO itself.
                return signIn(fields, PackStream.message(HELLO, withoutToken(fields, true)), false);
            }
            pendingHello = PackStream.message(HELLO, withoutToken(fields, false));
            if (clientIn.available() == 0) {
                // A client that waits for HELLO's answer before its LOGON: a HELLO without a token is sent on.
                sendToBackend(pendingHello);
                helloSent = true;
                pendingHello = null;
            }
            return true;
        }
        if (signature == LOGON && !admitted && (pendingHello != null || helloSent)) {
            return signIn(fields, PackStream.message(LOGON, Map.of("scheme", "none")), true);
        }
        if (signature == LOGOFF && admitted) {
            sendToBackend(message);
            admitted = false;
            return true;
        }
        if (signature == GOODBYE) {
            // Before sign-in: nothing of the client's goes on, so the connection just ends.
            return false;
        }
        refuse(admitted ? "a second sign-in" : "a message before the connection signed in");
        return false;
    }

    /** Checks {@code token}'s signed credentials and, when they hold, sends the sign-in on without them. */
    private boolean signIn(Map<String, Object> token, byte[] signIn, boolean afterHello) throws IOException {
        Optional<String> refusal = refusal(token);
        if (refusal.isPresent()) {
            refuse(refusal.get());
            return false;
        }
        if (afterHello && pendingHello != null) {
            sendToBackend(pendingHello);
            pendingHello = null;
            helloSent = true;
        }
        sendToBackend(signIn);
        admitted = true;
        return true;
    }

    /** Why a sign-in token lets no one in, or empty where it does. */
    Optional<String> refusal(Map<String, Object> token) {
        if (!"basic".equals(token.get("scheme")) || !(token.get("credentials") instanceof String credentials)) {
            return Optional.of("Missing Authentication Token");
        }
        JsonNode signed;
        try {
            signed = JacksonConfig.jsonMapper().readTree(credentials);
        } catch (RuntimeException e) {
            return Optional.of("The sign-in's credentials are not a signed request");
        }
        if (signed == null || !signed.isObject() || !"GET".equals(text(signed, "HttpMethod"))) {
            return Optional.of("The sign-in's credentials are not a signed GET");
        }
        String date = text(signed, "X-Amz-Date");
        try {
            if (date == null || Duration.between(Instant.from(AMZ_DATE.parse(date)), Instant.now()).abs()
                    .compareTo(SIGN_IN_VALIDITY) > 0) {
                return Optional.of("The sign-in was signed more than five minutes from now");
            }
        } catch (DateTimeParseException e) {
            return Optional.of("The sign-in's X-Amz-Date is not a date");
        }
        List<String> headers = new ArrayList<>();
        for (String name : List.of("Host", "X-Amz-Date", "Authorization", "X-Amz-Security-Token",
                "X-Amz-Content-SHA256")) {
            String value = text(signed, name);
            if (value != null) {
                headers.add(name + ": " + value);
            }
        }
        List<String> paths = gate.authorizesQueries() ? List.of("/opencypher", "/openCypher") : List.of("/");
        Optional<String> refused = Optional.of("Missing Authentication Token");
        for (String path : paths) {
            refused = gate.admit("GET", path, null, headers, NeptuneDataAccess.EMPTY_PAYLOAD_SHA256);
            if (refused.isEmpty()) {
                break;
            }
        }
        if (refused.isPresent()) {
            return refused;
        }
        // Bolt's queries are not classified one by one, so a caller signs in only allowed all three.
        return gate.authorizeQuery(Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE, NeptuneDataAccess.DELETE),
                "OpenCypher");
    }

    /** The string field of the signed request named {@code name}, whatever its case, as header names go. */
    private static String text(JsonNode node, String name) {
        String found = null;
        for (Map.Entry<String, JsonNode> field : node.properties()) {
            if (field.getKey().equalsIgnoreCase(name)) {
                if (found != null || !field.getValue().isString()) {
                    return null;
                }
                found = field.getValue().asString();
            }
        }
        return found;
    }

    /** A sign-in's fields that are not its token's, with {@code scheme: "none"} where it carried the token. */
    static Map<String, Object> withoutToken(Map<String, Object> fields, boolean none) {
        Map<String, Object> kept = new LinkedHashMap<>();
        fields.forEach((name, value) -> {
            if (!TOKEN_FIELDS.contains(name)) {
                kept.put(name, value);
            }
        });
        if (none) {
            kept.put("scheme", "none");
        }
        return kept;
    }

    /**
     * Tells the client why with Bolt's {@code FAILURE}, then ends both connections, as
     * {@link GremlinWebSocketRelay#end} does. The client's side is ended first, with nothing of the server's after the
     * {@code FAILURE}: the server's side ending ends the relay to the client too, which would otherwise end the
     * client's connection before it is told. What the client pipelined after the refused message is read and dropped
     * for a moment before its connection closes, since closing it unread would reset it and could lose the
     * {@code FAILURE}.
     */
    private void refuse(String reason) {
        LOG.infov("Neptune cluster {0} refused a Bolt connection: {1}", clusterId, reason);
        try {
            synchronized (clientWrites) {
                clientOut.write(PackStream.message(FAILURE, Map.of("code", UNAUTHORIZED, "message", reason)));
                clientOut.flush();
                client.shutdownOutput();
            }
        } catch (IOException ignored) {
            // The client went first.
        }
        closeQuietly(backend);
        try {
            client.setSoTimeout(GremlinWebSocketRelay.LINGER_MILLIS);
            long deadline = System.nanoTime() + GremlinWebSocketRelay.LINGER_MILLIS * 1_000_000L;
            byte[] discarded = new byte[8192];
            while (System.nanoTime() < deadline && clientIn.read(discarded) >= 0) {
                // Read and dropped: nothing more of the client's goes anywhere.
            }
        } catch (IOException ignored) {
            // The client closed first, or kept quiet past the linger.
        }
        closeQuietly(client);
    }

    private void sendToBackend(byte[] chunkedMessage) throws IOException {
        backendOut.write(chunkedMessage);
        backendOut.flush();
    }

    /** The message whose first chunk is {@code first}, read to its end, chunked again; null when too long. */
    private byte[] rest(byte[] first) throws IOException {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        message.writeBytes(first);
        int size;
        while ((size = readChunkSize(clientIn)) > 0) {
            if (message.size() + size > MAX_SIGN_IN_BYTES) {
                return null;
            }
            message.writeBytes(readFully(clientIn, size));
        }
        if (size < 0) {
            throw new EOFException("The client ended its connection inside a message");
        }
        return PackStream.chunked(message.toByteArray());
    }

    /** The rest of a message being passed on, chunk by chunk, through its end. */
    private void copyRestOfMessage() throws IOException {
        int size;
        while ((size = readChunkSize(clientIn)) > 0) {
            writeChunk(backendOut, readFully(clientIn, size));
        }
        if (size < 0) {
            throw new EOFException("The client ended its connection inside a message");
        }
        backendOut.write(new byte[2]);
    }

    private static int signature(byte[] chunk) {
        return chunk.length >= 2 && (chunk[0] & 0xF0) == 0xB0 ? chunk[1] & 0xFF : -1;
    }

    private static int readChunkSize(InputStream in) throws IOException {
        int high = in.read();
        if (high < 0) {
            return -1;
        }
        int low = in.read();
        if (low < 0) {
            throw new EOFException("The connection ended inside a chunk header");
        }
        return (high << 8) | low;
    }

    private static byte[] readFully(InputStream in, int size) throws IOException {
        byte[] data = in.readNBytes(size);
        if (data.length != size) {
            throw new EOFException("The connection ended inside a chunk");
        }
        return data;
    }

    private static void writeChunk(OutputStream out, byte[] data) throws IOException {
        out.write(data.length >> 8);
        out.write(data.length);
        out.write(data);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed by its peer.
        }
    }

    /**
     * What of PackStream, Bolt's encoding, a sign-in needs: a message with one map field, read and written, its values
     * the plain ones (null, booleans, integers, floats, strings, bytes, lists, maps). Anything else does not read.
     */
    static final class PackStream {

        private PackStream() {
        }

        /** The one map field of a message, given as its chunks' payload, refused when it is anything else. */
        static Map<String, Object> singleMapField(byte[] chunked) {
            ByteBuffer in = ByteBuffer.wrap(dechunk(chunked));
            int marker = in.get() & 0xFF;
            if (marker != 0xB1) {
                throw new IllegalArgumentException("not a message with one field");
            }
            in.get();
            Object field = value(in, 0);
            if (!(field instanceof Map<?, ?> map) || in.hasRemaining()) {
                throw new IllegalArgumentException("not a map field alone");
            }
            Map<String, Object> fields = new LinkedHashMap<>();
            map.forEach((key, value) -> fields.put((String) key, value));
            return fields;
        }

        /** A message of {@code signature} with one map field, chunked as it goes on the wire. */
        static byte[] message(int signature, Map<String, Object> field) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            out.write(0xB1);
            out.write(signature);
            write(out, field);
            return chunked(out.toByteArray());
        }

        static byte[] chunked(byte[] message) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (int at = 0; at < message.length; at += 0xFFFF) {
                int length = Math.min(0xFFFF, message.length - at);
                out.write(length >> 8);
                out.write(length);
                out.write(message, at, length);
            }
            out.write(0);
            out.write(0);
            return out.toByteArray();
        }

        private static byte[] dechunk(byte[] chunked) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ByteBuffer in = ByteBuffer.wrap(chunked);
            while (in.remaining() >= 2) {
                int size = in.getShort() & 0xFFFF;
                if (size == 0) {
                    break;
                }
                if (size > in.remaining()) {
                    throw new IllegalArgumentException("a chunk longer than the message");
                }
                byte[] data = new byte[size];
                in.get(data);
                out.writeBytes(data);
            }
            return out.toByteArray();
        }

        private static Object value(ByteBuffer in, int depth) {
            if (depth > 16 || !in.hasRemaining()) {
                throw new IllegalArgumentException("not a value");
            }
            try {
                int marker = in.get() & 0xFF;
                if (marker < 0x80 || marker >= 0xF0) {
                    return (long) (byte) marker;
                }
                if (marker >= 0x80 && marker <= 0x8F) {
                    return string(in, marker & 0x0F);
                }
                if (marker >= 0x90 && marker <= 0x9F) {
                    return list(in, marker & 0x0F, depth);
                }
                if (marker >= 0xA0 && marker <= 0xAF) {
                    return map(in, marker & 0x0F, depth);
                }
                return switch (marker) {
                    case 0xC0 -> null;
                    case 0xC2 -> false;
                    case 0xC3 -> true;
                    case 0xC1 -> in.getDouble();
                    case 0xC8 -> (long) in.get();
                    case 0xC9 -> (long) in.getShort();
                    case 0xCA -> (long) in.getInt();
                    case 0xCB -> in.getLong();
                    case 0xCC -> bytes(in, in.get() & 0xFF);
                    case 0xCD -> bytes(in, in.getShort() & 0xFFFF);
                    case 0xCE -> bytes(in, in.getInt());
                    case 0xD0 -> string(in, in.get() & 0xFF);
                    case 0xD1 -> string(in, in.getShort() & 0xFFFF);
                    case 0xD2 -> string(in, in.getInt());
                    case 0xD4 -> list(in, in.get() & 0xFF, depth);
                    case 0xD5 -> list(in, in.getShort() & 0xFFFF, depth);
                    case 0xD6 -> list(in, in.getInt(), depth);
                    case 0xD8 -> map(in, in.get() & 0xFF, depth);
                    case 0xD9 -> map(in, in.getShort() & 0xFFFF, depth);
                    case 0xDA -> map(in, in.getInt(), depth);
                    default -> throw new IllegalArgumentException("a value of a kind a sign-in does not carry");
                };
            } catch (BufferUnderflowException | NegativeArraySizeException e) {
                throw new IllegalArgumentException("a value cut short", e);
            }
        }

        private static String string(ByteBuffer in, int length) {
            return new String(bytes(in, length), StandardCharsets.UTF_8);
        }

        private static byte[] bytes(ByteBuffer in, int length) {
            if (length < 0 || length > in.remaining()) {
                throw new IllegalArgumentException("a value longer than the message");
            }
            byte[] data = new byte[length];
            in.get(data);
            return data;
        }

        private static List<Object> list(ByteBuffer in, int size, int depth) {
            if (size < 0 || size > in.remaining()) {
                throw new IllegalArgumentException("a list longer than the message");
            }
            List<Object> list = new ArrayList<>();
            for (int i = 0; i < size; i++) {
                list.add(value(in, depth + 1));
            }
            return list;
        }

        private static Map<String, Object> map(ByteBuffer in, int size, int depth) {
            if (size < 0 || size > in.remaining()) {
                throw new IllegalArgumentException("a map longer than the message");
            }
            Map<String, Object> map = new LinkedHashMap<>();
            for (int i = 0; i < size; i++) {
                if (!(value(in, depth + 1) instanceof String key) || map.containsKey(key)) {
                    throw new IllegalArgumentException("a map key that is not a string, or given twice");
                }
                map.put(key, value(in, depth + 1));
            }
            return map;
        }

        private static void write(ByteArrayOutputStream out, Object value) {
            if (value == null) {
                out.write(0xC0);
            } else if (value instanceof Boolean flag) {
                out.write(flag ? 0xC3 : 0xC2);
            } else if (value instanceof Long number) {
                out.write(0xCB);
                out.writeBytes(ByteBuffer.allocate(8).putLong(number).array());
            } else if (value instanceof Double number) {
                out.write(0xC1);
                out.writeBytes(ByteBuffer.allocate(8).putDouble(number).array());
            } else if (value instanceof String text) {
                byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
                header(out, 0xD2, bytes.length);
                out.writeBytes(bytes);
            } else if (value instanceof byte[] bytes) {
                header(out, 0xCE, bytes.length);
                out.writeBytes(bytes);
            } else if (value instanceof List<?> list) {
                header(out, 0xD6, list.size());
                list.forEach(element -> write(out, element));
            } else if (value instanceof Map<?, ?> map) {
                header(out, 0xDA, map.size());
                map.forEach((key, element) -> {
                    write(out, key);
                    write(out, element);
                });
            } else {
                throw new IllegalArgumentException("a value of a kind a sign-in does not carry");
            }
        }

        private static void header(ByteArrayOutputStream out, int marker, int size) {
            out.write(marker);
            out.writeBytes(ByteBuffer.allocate(4).putInt(size).array());
        }
    }
}
