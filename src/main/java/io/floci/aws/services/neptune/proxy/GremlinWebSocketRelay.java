package io.floci.aws.services.neptune.proxy;

import org.jboss.logging.Logger;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One client's WebSocket connection to a cluster's Gremlin Server, each of its requests through
 * {@link GremlinRequestGuard}.
 *
 * <p>The client's upgrade request goes to the server without any extension offer, so no frame comes compressed, and
 * one that is malformed gets a 400. A request that asks for no upgrade is Gremlin over HTTP, served by
 * {@link GremlinHttpRelay} with the same check. Then each message
 * the client sends is read whole, as one binary or text frame, and checked; a fragment, a compressed or unmasked
 * frame, or one larger than Gremlin Server's default limit closes the connection. Control frames pass. What
 * the server sends goes back as it came, a frame at a time, so the proxy can answer a refused request between them.
 */
final class GremlinWebSocketRelay {

    /** The most a request or response head may take. */
    static final int MAX_HEAD_BYTES = 16 * 1024;
    /** Gremlin Server's default {@code maxContentLength}: the most one message may take. */
    static final int MAX_MESSAGE_BYTES = 10 * 1024 * 1024;
    /** How long the client and server have for their halves of the upgrade. */
    static final int HANDSHAKE_TIMEOUT_MILLIS = 30_000;
    /** How long a refused client has to read the proxy's last word before its connection is closed. */
    static final int LINGER_MILLIS = 2_000;

    private static final Logger LOG = Logger.getLogger(GremlinWebSocketRelay.class);
    private static final byte[] HEAD_END = {'\r', '\n', '\r', '\n'};
    private static final byte[] BAD_REQUEST = ("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n"
            + "Content-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    private static final int OPCODE_CONTINUATION = 0x0;
    private static final int OPCODE_TEXT = 0x1;
    private static final int OPCODE_BINARY = 0x2;
    private static final int OPCODE_CLOSE = 0x8;
    private static final int POLICY_VIOLATION = 1008;

    private final String clusterId;
    private final GremlinRequestGuard guard;
    private final NeptuneConnectionGate gate;
    private final Socket client;
    private final Socket backend;
    private final InputStream clientIn;
    private final InputStream backendIn;
    private final OutputStream clientOut;
    private final OutputStream backendOut;
    /** Held for each frame written to the client: the server's, and the proxy's replies between them. */
    private final Object clientWrites = new Object();

    GremlinWebSocketRelay(String clusterId, GremlinRequestGuard guard, NeptuneConnectionGate gate, Socket client,
                          Socket backend) throws IOException {
        this.clusterId = clusterId;
        this.guard = guard;
        this.gate = gate;
        this.client = client;
        this.backend = backend;
        this.clientIn = new BufferedInputStream(client.getInputStream());
        this.backendIn = new BufferedInputStream(backend.getInputStream());
        this.clientOut = client.getOutputStream();
        this.backendOut = backend.getOutputStream();
    }

    /**
     * Relays the upgrade: whether it succeeded, so that frames follow. When it did not, the client has had the 400,
     * or the server's own refusal, and both connections are to be closed. A request that asks for no upgrade is
     * Gremlin over HTTP, which {@link GremlinHttpRelay} serves, after which the connections close too.
     */
    boolean handshake() throws IOException {
        client.setSoTimeout(HANDSHAKE_TIMEOUT_MILLIS);
        backend.setSoTimeout(HANDSHAKE_TIMEOUT_MILLIS);
        try {
            byte[] request = readHead(clientIn);
            if (request != null && !asksToUpgrade(request)) {
                // Gremlin over HTTP: one request, read whole and checked, then the server's answer, as it is
                // evaluated, for as long as the server's own timeout lets it take.
                backend.setSoTimeout(0);
                GremlinHttpRelay.serve(clusterId, gate, request, clientIn, clientOut, backendIn, backendOut);
                return false;
            }
            byte[] upgrade = request == null ? null : upgradeRequest(request);
            if (upgrade == null) {
                clientOut.write(BAD_REQUEST);
                clientOut.flush();
                return false;
            }
            Optional<String> refusal = admitUpgrade(request);
            if (refusal.isPresent()) {
                clientOut.write(GremlinHttpRelay.forbidden(refusal.get()));
                clientOut.flush();
                return false;
            }
            backendOut.write(upgrade);
            backendOut.flush();
            byte[] response = readHead(backendIn);
            if (response == null) {
                return false;
            }
            clientOut.write(response);
            clientOut.flush();
            return switchedProtocols(response);
        } finally {
            client.setSoTimeout(0);
            backend.setSoTimeout(0);
        }
    }

    /**
     * The client's frames to the server, each message checked, until the client closes its side or sends what is
     * refused outright. Throws on the connection's end.
     */
    void clientToBackend() throws IOException {
        Frame frame;
        while ((frame = Frame.read(clientIn, true)) != null) {
            String refusal = frame.refusal();
            if (refusal != null) {
                refuseConnection(refusal);
                return;
            }
            if (frame.isControl()) {
                backendOut.write(frame.header());
                backendOut.write(frame.payload());
                backendOut.flush();
                continue;
            }
            GremlinRequestGuard.Verdict verdict = frame.opcode() == OPCODE_TEXT
                    ? guard.checkText(frame.unmasked())
                    : guard.check(frame.unmasked());
            if (verdict instanceof GremlinRequestGuard.Forward forward) {
                Optional<String> denied = gate.authorizeQuery(forward.actions(), "Gremlin");
                if (denied.isPresent()) {
                    byte[] reply = forward.denial().reply(denied.get());
                    if (reply == null) {
                        refuseConnection("it was refused by policy");
                        return;
                    }
                    synchronized (clientWrites) {
                        writeUnmasked(clientOut, frame.opcode(), reply);
                        clientOut.flush();
                    }
                    continue;
                }
                writeMasked(backendOut, frame.opcode(), forward.message());
                backendOut.flush();
            } else if (verdict instanceof GremlinRequestGuard.Refuse refuse) {
                LOG.warnv("Neptune cluster {0} refused a Gremlin request: {1}", clusterId, refuse.reason());
                if (refuse.reply() == null) {
                    refuseConnection(refuse.reason());
                    return;
                }
                synchronized (clientWrites) {
                    writeUnmasked(clientOut, frame.opcode(), refuse.reply());
                    clientOut.flush();
                }
            }
        }
    }

    /** The server's frames to the client as they came, a whole frame at a time. */
    void backendToClient() throws IOException {
        Frame frame;
        while ((frame = Frame.read(backendIn, false)) != null) {
            synchronized (clientWrites) {
                clientOut.write(frame.header());
                frame.copyPayload(backendIn, clientOut);
                clientOut.flush();
            }
        }
    }

    /** Tells the client why with a close frame, then ends both connections. */
    private void refuseConnection(String reason) {
        LOG.warnv("Neptune cluster {0} closed a Gremlin connection: {1}", clusterId, reason);
        byte[] text = reason.getBytes(StandardCharsets.UTF_8);
        int length = Math.min(text.length, 123);
        byte[] payload = new byte[2 + length];
        payload[0] = (byte) (POLICY_VIOLATION >> 8);
        payload[1] = (byte) POLICY_VIOLATION;
        System.arraycopy(text, 0, payload, 2, length);
        try {
            synchronized (clientWrites) {
                writeUnmasked(clientOut, OPCODE_CLOSE, payload);
                clientOut.flush();
            }
        } catch (IOException ignored) {
            // The client went first; the connections close all the same.
        }
        end();
    }

    /**
     * Ends both connections: the server's at once, the client's once it has read what the proxy sent last. Closing
     * a connection with the client's bytes still unread would reset it, and a reset can lose that last word before
     * the client reads it, so the proxy stops sending, then reads the client out for a moment, then closes.
     */
    void end() {
        closeQuietly(backend);
        try {
            client.shutdownOutput();
            client.setSoTimeout(LINGER_MILLIS);
            long deadline = System.nanoTime() + LINGER_MILLIS * 1_000_000L;
            byte[] discarded = new byte[8192];
            while (System.nanoTime() < deadline && clientIn.read(discarded) >= 0) {
                // Read and dropped: nothing more of the client's goes anywhere.
            }
        } catch (IOException ignored) {
            // The client closed first, or kept quiet past the linger.
        }
        closeQuietly(client);
    }

    /**
     * The client's head as it goes to the server: a {@code GET} asking to upgrade to WebSocket, with any extension
     * offer left out. {@code null} for anything else, or for a head carrying a body, or a line that is not CRLF-ended.
     */
    static byte[] upgradeRequest(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        List<String> lines = new ArrayList<>(List.of(text.substring(0, text.length() - 4).split("\r\n", -1)));
        if (text.indexOf('\0') >= 0 || lines.stream().anyMatch(line -> line.indexOf('\r') >= 0
                || line.indexOf('\n') >= 0)) {
            return null;
        }
        if (!lines.get(0).startsWith("GET ") || !lines.get(0).endsWith(" HTTP/1.1")) {
            return null;
        }
        boolean upgrade = false;
        boolean connectionUpgrade = false;
        StringBuilder forwarded = new StringBuilder(lines.get(0)).append("\r\n");
        for (String line : lines.subList(1, lines.size())) {
            int colon = line.indexOf(':');
            if (colon <= 0 || line.charAt(0) == ' ' || line.charAt(0) == '\t') {
                return null;
            }
            String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            switch (name) {
                // The extension offer, and the credentials a cluster with IAM database authentication checks here,
                // which no backend is to see.
                case "sec-websocket-extensions", "authorization", "x-amz-date", "x-amz-security-token",
                     "x-amz-content-sha256" -> {
                    continue;
                }
                case "transfer-encoding" -> {
                    return null;
                }
                case "content-length" -> {
                    if (!"0".equals(value)) {
                        return null;
                    }
                }
                case "upgrade" -> upgrade = "websocket".equalsIgnoreCase(value);
                case "connection" -> connectionUpgrade = List.of(value.toLowerCase(Locale.ROOT).split(","))
                        .stream().map(String::trim).anyMatch("upgrade"::equals);
                default -> {
                    // Passed on as it came.
                }
            }
            forwarded.append(line).append("\r\n");
        }
        if (!upgrade || !connectionUpgrade) {
            return null;
        }
        return forwarded.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    /** Why the upgrade's signature, for a cluster with IAM database authentication on, lets no one in. */
    private Optional<String> admitUpgrade(byte[] head) {
        if (gate.open()) {
            return Optional.empty();
        }
        String text = new String(head, StandardCharsets.ISO_8859_1);
        List<String> lines = List.of(text.substring(0, text.length() - 4).split("\r\n", -1));
        String target = lines.get(0).split(" ", -1)[1];
        int query = target.indexOf('?');
        return gate.admit("GET", query < 0 ? target : target.substring(0, query),
                query < 0 ? null : target.substring(query + 1), lines.subList(1, lines.size()),
                NeptuneDataAccess.EMPTY_PAYLOAD_SHA256);
    }

    /** Whether a request head names an {@code Upgrade} header at all: what tells WebSocket from HTTP. */
    static boolean asksToUpgrade(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1).toLowerCase(Locale.ROOT);
        return text.contains("\r\nupgrade:");
    }

    /** Whether the server's head switches the connection to WebSocket, with no extension. */
    static boolean switchedProtocols(byte[] head) {
        String text = new String(head, StandardCharsets.ISO_8859_1);
        return text.startsWith("HTTP/1.1 101 ")
                && !text.toLowerCase(Locale.ROOT).contains("\r\nsec-websocket-extensions:");
    }

    /** An HTTP head, through its blank line, or {@code null} where the stream ends first or it runs too long. */
    static byte[] readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < HEAD_END.length) {
            int next = in.read();
            if (next < 0 || head.size() >= MAX_HEAD_BYTES) {
                return null;
            }
            head.write(next);
            matched = next == HEAD_END[matched] ? matched + 1 : (next == HEAD_END[0] ? 1 : 0);
        }
        return head.toByteArray();
    }

    /** A frame from the client, masked as the client must. */
    static void writeMasked(OutputStream out, int opcode, byte[] payload) throws IOException {
        byte[] mask = new byte[4];
        ThreadLocalRandom.current().nextBytes(mask);
        out.write(frameHeader(opcode, payload.length, mask));
        byte[] masked = new byte[payload.length];
        for (int i = 0; i < payload.length; i++) {
            masked[i] = (byte) (payload[i] ^ mask[i & 3]);
        }
        out.write(masked);
    }

    /** A frame from the server, which is never masked. */
    static void writeUnmasked(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(frameHeader(opcode, payload.length, null));
        out.write(payload);
    }

    private static byte[] frameHeader(int opcode, int length, byte[] mask) {
        ByteArrayOutputStream header = new ByteArrayOutputStream(14);
        header.write(0x80 | opcode);
        int maskBit = mask == null ? 0 : 0x80;
        if (length < 126) {
            header.write(maskBit | length);
        } else if (length < 65_536) {
            header.write(maskBit | 126);
            header.write(length >>> 8);
            header.write(length);
        } else {
            header.write(maskBit | 127);
            for (int shift = 56; shift >= 0; shift -= 8) {
                header.write((int) ((long) length >>> shift));
            }
        }
        if (mask != null) {
            header.writeBytes(mask);
        }
        return header.toByteArray();
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already closed by its peer.
        }
    }

    /**
     * One frame's header, and, for one from the client, its payload: a client's is read whole to be checked, a
     * server's is copied on without being held.
     */
    record Frame(byte[] header, boolean fin, int rsv, int opcode, boolean masked, long length, byte[] payload) {

        /** The next frame, or {@code null} where the stream ends between frames. */
        static Frame read(InputStream in, boolean fromClient) throws IOException {
            int first = in.read();
            if (first < 0) {
                return null;
            }
            ByteArrayOutputStream header = new ByteArrayOutputStream(14);
            header.write(first);
            int second = readByte(in, header);
            boolean masked = (second & 0x80) != 0;
            long length = second & 0x7F;
            if (length == 126) {
                length = (readByte(in, header) << 8) | readByte(in, header);
            } else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) {
                    length = (length << 8) | readByte(in, header);
                }
            }
            if (masked) {
                for (int i = 0; i < 4; i++) {
                    readByte(in, header);
                }
            }
            Frame frame = new Frame(header.toByteArray(), (first & 0x80) != 0, (first >> 4) & 0x7, first & 0xF,
                    masked, length, null);
            if (!fromClient || frame.refusal() != null) {
                return frame;
            }
            return new Frame(frame.header, frame.fin, frame.rsv, frame.opcode, masked, length,
                    in.readNBytes((int) length));
        }

        private static int readByte(InputStream in, ByteArrayOutputStream header) throws IOException {
            int next = in.read();
            if (next < 0) {
                throw new EOFException("The connection ended inside a frame header");
            }
            header.write(next);
            return next;
        }

        boolean isControl() {
            return (opcode & 0x8) != 0;
        }

        /** Why a frame from the client is refused outright, or {@code null} where it may be read. */
        String refusal() {
            if (rsv != 0) {
                return "a frame with extension bits, as compression sets";
            }
            if (!masked) {
                return "an unmasked frame";
            }
            if (isControl()) {
                return opcode > 0xA ? "a frame of an unknown kind" : (!fin || length > 125
                        ? "a control frame that is fragmented or too long" : null);
            }
            if (opcode == OPCODE_CONTINUATION || !fin) {
                return "a fragmented message";
            }
            if (opcode != OPCODE_BINARY && opcode != OPCODE_TEXT) {
                return "a frame of an unknown kind";
            }
            if (length < 0 || length > MAX_MESSAGE_BYTES) {
                return "a message of more than " + MAX_MESSAGE_BYTES + " bytes";
            }
            return null;
        }

        /** The payload of a client's frame, unmasked. */
        byte[] unmasked() throws IOException {
            if (payload.length != length) {
                throw new EOFException("The connection ended inside a frame");
            }
            byte[] mask = Arrays.copyOfRange(header, header.length - 4, header.length);
            byte[] plain = new byte[payload.length];
            for (int i = 0; i < payload.length; i++) {
                plain[i] = (byte) (payload[i] ^ mask[i & 3]);
            }
            return plain;
        }

        /** Copies a server frame's payload from {@code in} to {@code out}. */
        void copyPayload(InputStream in, OutputStream out) throws IOException {
            byte[] buffer = new byte[8192];
            long left = length;
            if (left < 0) {
                throw new IOException("A frame longer than any connection carries");
            }
            while (left > 0) {
                int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
                if (read < 0) {
                    throw new EOFException("The connection ended inside a frame");
                }
                out.write(buffer, 0, read);
                left -= read;
            }
        }
    }
}
