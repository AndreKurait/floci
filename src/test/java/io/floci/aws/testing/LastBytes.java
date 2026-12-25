package io.floci.aws.testing;

import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServerRequest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Random;

/**
 * A WebSocket's server that sends a lot and closes at once, and a client that reads it late: what a proxy between them
 * still holds when the server closes. The proxies tunnel bytes, so these are no frames.
 */
public final class LastBytes {

    /** More than the kernel holds for a client that does not read, and too little to stop the server's writing. */
    private static final int SIZE = 5_000_000;
    private static final int CLIENT_BUFFER = 65536;

    private LastBytes() {
    }

    public static byte[] sent() {
        byte[] bytes = new byte[SIZE];
        new Random(SIZE).nextBytes(bytes);
        return bytes;
    }

    /** The server's side: takes the upgrade, sends {@link #sent} and closes. */
    public static void sendAndClose(HttpServerRequest upgrade) {
        upgrade.response().putHeader("Connection", "Upgrade").putHeader("Upgrade", "websocket");
        upgrade.toNetSocket().onSuccess(client -> {
            client.write(Buffer.buffer(sent()));
            client.close();
        });
    }

    /** The client's side: all that follows the answer to its upgrade, read once the server had time to close. */
    public static byte[] readLate(int port, String host, String uri, String... headers) throws Exception {
        try (Socket client = new Socket()) {
            client.setReceiveBufferSize(CLIENT_BUFFER);
            client.setSoTimeout(10_000);
            client.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            StringBuilder request = new StringBuilder("GET " + uri + " HTTP/1.1\r\nHost: " + host
                    + "\r\nConnection: Upgrade\r\nUpgrade: websocket\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n");
            for (String header : headers) {
                request.append(header).append("\r\n");
            }
            client.getOutputStream().write(request.append("\r\n").toString().getBytes(StandardCharsets.US_ASCII));
            String head = head(client);
            if (!head.startsWith("HTTP/1.1 101 ")) {
                throw new IOException("Not upgraded: " + head);
            }
            Thread.sleep(500);
            return client.getInputStream().readAllBytes();
        }
    }

    private static String head(Socket client) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        while (!head.toString(StandardCharsets.US_ASCII).endsWith("\r\n\r\n")) {
            int next = client.getInputStream().read();
            if (next < 0) {
                throw new IOException("Closed after: " + head.toString(StandardCharsets.US_ASCII));
            }
            head.write(next);
        }
        return head.toString(StandardCharsets.US_ASCII);
    }
}
