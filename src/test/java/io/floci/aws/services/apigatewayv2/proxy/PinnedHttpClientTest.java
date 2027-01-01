package io.floci.aws.services.apigatewayv2.proxy;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A request of java.net.http sent by the client that knows the address it connects to. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PinnedHttpClientTest {

    private final CountDownLatch hungUp = new CountDownLatch(1);
    private HttpServer backend;

    @BeforeEach
    void start() throws IOException {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/echo", exchange -> {
            String answer = exchange.getRequestMethod() + " " + exchange.getRequestURI() + " "
                    + exchange.getRequestHeaders().getFirst("X-Own") + " "
                    + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("X-Answer", "first");
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(201, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        // Each byte comes well within the timeout, the whole answer never does.
        backend.createContext("/trickle", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try (exchange; OutputStream body = exchange.getResponseBody()) {
                while (true) {
                    body.write('a');
                    body.flush();
                    TimeUnit.MILLISECONDS.sleep(20);
                }
            } catch (IOException e) {
                hungUp.countDown();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        backend.start();
    }

    @AfterEach
    void stop() {
        backend.stop(0);
    }

    @Test
    void sendsTheRequestAsItWasBuilt() throws Exception {
        HttpRequest request = request("/echo?a=b", Duration.ofSeconds(10)).header("X-Own", "kept")
                .POST(HttpRequest.BodyPublishers.noBody()).build();

        PinnedHttpClient.Response response = PinnedHttpClient.send(request, "body".getBytes(StandardCharsets.UTF_8),
                null, null);

        assertEquals(201, response.statusCode());
        assertEquals("first", response.header("x-answer"));
        assertEquals("POST /echo?a=b kept body", new String(response.body(), StandardCharsets.UTF_8));
    }

    @Test
    void theRequestsTimeoutEndsAnAnswerThatTrickles() {
        HttpRequest request = request("/trickle", Duration.ofMillis(300)).build();

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertThrows(HttpTimeoutException.class, () -> PinnedHttpClient.send(request, null, null, null));
            assertTrue(hungUp.await(10, TimeUnit.SECONDS), "the connection is still open");
        });
    }

    @Test
    void neverConnectsToInstanceMetadata() {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://169.254.169.254:1/"))
                .timeout(Duration.ofSeconds(10)).build();

        IOException refused = assertThrows(IOException.class, () -> PinnedHttpClient.send(request, null, null, null));

        assertTrue(refused.getMessage().contains("169.254.169.254"), refused.getMessage());
    }

    private HttpRequest.Builder request(String path, Duration timeout) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + backend.getAddress().getPort() + path))
                .timeout(timeout);
    }
}
