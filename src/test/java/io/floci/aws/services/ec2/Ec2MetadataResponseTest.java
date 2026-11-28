package io.floci.aws.services.ec2;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2MetadataResponseTest {

    @Test
    void completeUserDataBodyIsReadBeforeReturning() throws Exception {
        try (BodyServer server = new BodyServer(false, false); HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<byte[]> response = Ec2MetadataTestFixture.sendResponse(client, server.request(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(200, response.statusCode());
            assertEquals(16384, response.body().length);
            server.completed.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void stalledBodyTimesOutAndCancelsTheExchange() throws Exception {
        try (BodyServer server = new BodyServer(true, false); HttpClient client = HttpClient.newHttpClient()) {
            HttpTimeoutException failure = assertTimeoutPreemptively(Duration.ofSeconds(8), () ->
                    assertThrows(HttpTimeoutException.class, () -> Ec2MetadataTestFixture.sendResponse(
                            client, server.request(), HttpResponse.BodyHandlers.ofString())));
            assertTrue(failure.getMessage().contains("status=200, subscribed=true, bytes=1"), failure::getMessage);
            assertTrue(failure.getMessage().contains("streamComplete=false, bodyComplete=false"), failure::getMessage);
            server.headersSent.get(3, TimeUnit.SECONDS);
            server.completed.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void missingHeadersAreDistinguishedFromAStalledBody() throws Exception {
        try (BodyServer server = new BodyServer(true, false, true); HttpClient client = HttpClient.newHttpClient()) {
            HttpTimeoutException failure = assertThrows(HttpTimeoutException.class, () ->
                    Ec2MetadataTestFixture.sendResponse(client, server.request(), HttpResponse.BodyHandlers.ofString()));
            assertTrue(failure.getMessage().contains("status=0, subscribed=false, bytes=0"), failure::getMessage);
            server.completed.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void completedStreamWithPendingBodyStageIsDistinguished() throws Exception {
        CompletableFuture<byte[]> body = new CompletableFuture<>();
        CompletableFuture<Void> streamComplete = new CompletableFuture<>();
        try (BodyServer server = new BodyServer(false, false); HttpClient client = HttpClient.newHttpClient()) {
            try {
                HttpTimeoutException failure = assertThrows(HttpTimeoutException.class, () ->
                        Ec2MetadataTestFixture.sendResponse(client, server.request(), info -> new HttpResponse.BodySubscriber<byte[]>() {
                            @Override
                            public CompletionStage<byte[]> getBody() {
                                return body;
                            }

                            @Override
                            public void onSubscribe(Flow.Subscription subscription) {
                                subscription.request(Long.MAX_VALUE);
                            }

                            @Override
                            public void onNext(List<ByteBuffer> buffers) {
                                // The diagnostic counts bytes without depending on the subscriber consuming them.
                            }

                            @Override
                            public void onError(Throwable cause) {
                                body.completeExceptionally(cause);
                            }

                            @Override
                            public void onComplete() {
                                streamComplete.complete(null);
                            }
                        }));
                streamComplete.get(3, TimeUnit.SECONDS);
                assertTrue(failure.getMessage().contains("bytes=16384, streamComplete=true, bodyComplete=false"),
                        failure::getMessage);
                server.completed.get(3, TimeUnit.SECONDS);
            } finally {
                body.cancel(true);
            }
        }
    }

    @Test
    void interruptedWaitCancelsTheExchange() throws Exception {
        try (BodyServer server = new BodyServer(true, false); HttpClient client = HttpClient.newHttpClient()) {
            CompletableFuture<Throwable> result = new CompletableFuture<>();
            Thread sender = Thread.ofPlatform().start(() -> {
                try {
                    Ec2MetadataTestFixture.sendResponse(client, server.request(Duration.ofSeconds(30)),
                            HttpResponse.BodyHandlers.ofString());
                    result.complete(new AssertionError("Interrupted response unexpectedly completed"));
                } catch (Exception failure) {
                    result.complete(failure);
                }
            });
            try {
                server.headersSent.get(3, TimeUnit.SECONDS);
                sender.interrupt();
                assertInstanceOf(InterruptedException.class, result.get(3, TimeUnit.SECONDS));
                server.completed.get(3, TimeUnit.SECONDS);
            } finally {
                sender.interrupt();
                sender.join(3000);
                assertFalse(sender.isAlive(), "Response sender must stop");
            }
        }
    }

    @Test
    void truncatedBodyRetainsTheTransportFailure() throws Exception {
        try (BodyServer server = new BodyServer(true, true); HttpClient client = HttpClient.newHttpClient()) {
            IOException failure = assertThrows(IOException.class, () -> Ec2MetadataTestFixture.sendResponse(
                    client, server.request(), HttpResponse.BodyHandlers.ofString()));
            assertFalse(failure instanceof HttpTimeoutException);
            server.completed.get(3, TimeUnit.SECONDS);
        }
    }

    private static final class BodyServer implements AutoCloseable {
        private final ServerSocket listener;
        private final AtomicReference<Socket> accepted = new AtomicReference<>();
        private final CompletableFuture<Void> headersSent = new CompletableFuture<>();
        private final CompletableFuture<Void> completed = new CompletableFuture<>();
        private final Thread thread;

        BodyServer(boolean partial, boolean closeEarly) throws IOException {
            this(partial, closeEarly, false);
        }

        BodyServer(boolean partial, boolean closeEarly, boolean withholdHeaders) throws IOException {
            listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            listener.setSoTimeout(5000);
            thread = Thread.ofPlatform().start(() -> serve(partial, closeEarly, withholdHeaders));
        }

        HttpRequest request() {
            return request(Duration.ofSeconds(2));
        }

        HttpRequest request(Duration timeout) {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/latest/user-data"))
                    .timeout(timeout).GET().build();
        }

        private void serve(boolean partial, boolean closeEarly, boolean withholdHeaders) {
            try (Socket socket = listener.accept()) {
                accepted.set(socket);
                socket.setSoTimeout(10000);
                BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                do {
                    line = input.readLine();
                } while (line != null && !line.isEmpty());
                OutputStream output = socket.getOutputStream();
                if (!withholdHeaders) {
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 16384\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                    output.write(new byte[partial ? 1 : 16384]);
                    output.flush();
                }
                headersSent.complete(null);
                if (partial && !closeEarly) {
                    try {
                        assertEquals(-1, input.read(), "Cancellation must close the client exchange");
                    } catch (SocketException expected) {
                        // Cancellation may reset the connection instead of sending EOF.
                    }
                }
                completed.complete(null);
            } catch (Throwable failure) {
                headersSent.completeExceptionally(failure);
                completed.completeExceptionally(failure);
            }
        }

        @Override
        public void close() throws Exception {
            listener.close();
            Socket socket = accepted.get();
            if (socket != null) {
                socket.close();
            }
            thread.join(3000);
            assertFalse(thread.isAlive(), "Response server must stop");
        }
    }
}
