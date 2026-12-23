package io.floci.aws.testing;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback HTTP server that answers every request with a small JSON schema and counts the requests, for a test that
 * must show a document's reference to a URL is never followed. Callers must hold {@link ParallelLocks#PORTS}.
 */
public final class ExternalReferenceProbe implements AutoCloseable {

    private static final byte[] SCHEMA = "{\"type\":\"string\"}".getBytes(StandardCharsets.UTF_8);

    private final HttpServer server;
    private final AtomicInteger requests = new AtomicInteger();

    public ExternalReferenceProbe() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            requests.incrementAndGet();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, SCHEMA.length);
            try (OutputStream body = exchange.getResponseBody()) {
                body.write(SCHEMA);
            }
        });
        server.start();
    }

    /** The URL of a schema this server serves. */
    public String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/schema.json";
    }

    /** How many requests the server has answered. */
    public int requests() {
        return requests.get();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
