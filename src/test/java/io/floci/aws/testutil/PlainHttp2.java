package io.floci.aws.testutil;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.DefaultHttp2HeadersDecoder;
import io.netty.handler.codec.http2.DefaultHttp2HeadersEncoder;
import io.netty.handler.codec.http2.Http2Headers;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * GET requests over HTTP/2 without TLS, naming the scheme the test chooses, which no HTTP client lets a caller set
 * apart from the connection.
 */
public final class PlainHttp2 {

    private static final int DATA = 0;
    private static final int HEADERS = 1;
    private static final int RESET = 3;
    private static final int SETTINGS = 4;
    private static final int GO_AWAY = 7;
    private static final int ACK = 1;
    private static final int END_STREAM_AND_HEADERS = 5;
    private static final int PADDED = 8;
    private static final int PRIORITY = 32;
    private static final byte[] PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII);

    /** How the connection comes to speak HTTP/2, and which of its requests is the one sent. */
    public enum Start { PRIOR_KNOWLEDGE, AFTER_UPGRADE, UPGRADE_REQUEST }

    private PlainHttp2() {
    }

    /** What the server answered with, its body unread; the status is 0 when it ended the stream instead. */
    public record Answer(int status, Map<String, String> headers) {
    }

    /** The answer of {@code 127.0.0.1:port} to a GET of {@code path}. */
    public static Answer get(int port, Start start, String scheme, String path, Map<String, String> headers)
            throws Exception {
        return get("127.0.0.1", port, start, scheme, "localhost:" + port, path, headers);
    }

    /**
     * One request over TLS with the server name {@code sni} and the HTTP/2 {@code authority}, which may name another host
     * than the server name, as a browser's reused connection does. Trusts any certificate.
     */
    public static Answer getOverTls(int port, String sni, String authority, String path) throws Exception {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {new X509TrustManager() {
            @Override
            public void checkClientTrusted(X509Certificate[] chain, String type) {
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String type) {
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        }}, null);
        try (SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(15_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setServerNames(List.of(new SNIHostName(sni)));
            parameters.setApplicationProtocols(new String[] {"h2"});
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            out.write(PREFACE);
            frame(out, SETTINGS, 0, 0, new byte[0]);
            Http2Headers request = new DefaultHttp2Headers().method("GET").scheme("https")
                    .authority(authority).path(path);
            ByteBuf block = Unpooled.buffer();
            new DefaultHttp2HeadersEncoder().encodeHeaders(1, request, block);
            frame(out, HEADERS, END_STREAM_AND_HEADERS, 1, ByteBufUtil.getBytes(block));
            return answer(in, out, 1);
        }
    }

    /** As above, connecting from the local address {@code from} and naming {@code authority} as the host. */
    public static Answer get(String from, int port, Start start, String scheme, String authority, String path,
                             Map<String, String> headers) throws Exception {
        try (Socket socket = new Socket("127.0.0.1", port, InetAddress.getByName(from), 0)) {
            socket.setSoTimeout(15_000);
            OutputStream out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int stream = 1;
            if (start != Start.PRIOR_KNOWLEDGE) {
                boolean itself = start == Start.UPGRADE_REQUEST;
                StringBuilder upgrade = new StringBuilder("GET " + (itself ? path : "/_floci/health") + " HTTP/1.1\r\n"
                        + "Host: " + authority + "\r\nConnection: Upgrade, HTTP2-Settings\r\nUpgrade: h2c\r\n"
                        + "HTTP2-Settings: AAMAAABkAAQAAP__\r\n");
                if (itself) {
                    headers.forEach((name, value) -> upgrade.append(name).append(": ").append(value).append("\r\n"));
                }
                out.write(upgrade.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
                String answer = head(in);
                if (!answer.startsWith("HTTP/1.1 101")) {
                    throw new IOException("Not upgraded: " + answer);
                }
                stream = itself ? 1 : 3;
            }
            out.write(PREFACE);
            frame(out, SETTINGS, 0, 0, new byte[0]);
            if (start != Start.UPGRADE_REQUEST) {
                Http2Headers request = new DefaultHttp2Headers().method("GET").scheme(scheme)
                        .authority(authority).path(path);
                headers.forEach(request::add);
                ByteBuf block = Unpooled.buffer();
                new DefaultHttp2HeadersEncoder().encodeHeaders(stream, request, block);
                frame(out, HEADERS, END_STREAM_AND_HEADERS, stream, ByteBufUtil.getBytes(block));
            }
            return answer(in, out, stream);
        }
    }

    private static Answer answer(DataInputStream in, OutputStream out, int stream) throws Exception {
        DefaultHttp2HeadersDecoder decoder = new DefaultHttp2HeadersDecoder();
        while (true) {
            int length = in.readUnsignedByte() << 16 | in.readUnsignedShort();
            int type = in.readUnsignedByte();
            int flags = in.readUnsignedByte();
            int on = in.readInt() & Integer.MAX_VALUE;
            byte[] payload = in.readNBytes(length);
            if (type == SETTINGS && (flags & ACK) == 0) {
                frame(out, SETTINGS, ACK, 0, new byte[0]);
            } else if (type == HEADERS) {
                int padding = (flags & PADDED) == 0 ? 0 : payload[0] & 0xff;
                int start = ((flags & PADDED) == 0 ? 0 : 1) + ((flags & PRIORITY) == 0 ? 0 : 5);
                Http2Headers answer = decoder.decodeHeaders(on,
                        Unpooled.wrappedBuffer(payload, start, payload.length - start - padding));
                if (on == stream) {
                    Map<String, String> received = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
                    answer.forEach(header -> received.put(header.getKey().toString(), header.getValue().toString()));
                    return new Answer(Integer.parseInt(answer.status().toString()), received);
                }
            } else if (type == GO_AWAY || type == RESET && on == stream) {
                return new Answer(0, Map.of());
            } else if (type == DATA && on == stream) {
                throw new IOException("Data before headers");
            }
        }
    }

    private static void frame(OutputStream out, int type, int flags, int stream, byte[] payload) throws IOException {
        ByteArrayOutputStream frame = new ByteArrayOutputStream();
        frame.write(payload.length >> 16);
        frame.write(payload.length >> 8);
        frame.write(payload.length);
        frame.write(type);
        frame.write(flags);
        for (int shift = 24; shift >= 0; shift -= 8) {
            frame.write(stream >> shift);
        }
        frame.write(payload);
        out.write(frame.toByteArray());
        out.flush();
    }

    private static String head(DataInputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            head.append((char) in.readUnsignedByte());
        }
        return head.toString();
    }
}
