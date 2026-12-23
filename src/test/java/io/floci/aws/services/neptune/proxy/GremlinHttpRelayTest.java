package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Gremlin over HTTP through a Gremlin cluster's proxy, to a stand-in for Gremlin Server that records what it gets. */
@ResourceLock(ParallelLocks.PORTS)
class GremlinHttpRelayTest {

    private static final String REPLY = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\n"
            + "Connection: keep-alive\r\n\r\n{}";

    private FakeGremlinServer server;
    private NeptuneGremlinProxy proxy;
    private int proxyPort;

    @BeforeEach
    void start() throws Exception {
        server = new FakeGremlinServer();
        proxy = new NeptuneGremlinProxy("cluster", "127.0.0.1", server.port(), true);
        proxyPort = FreePorts.startOnApplicationPort(port -> {
            proxy.start(port);
            return port;
        });
    }

    @AfterEach
    void stop() throws IOException {
        proxy.stop();
        server.close();
    }

    @Test
    void aPostGoesOnAsTheProxysOwnRequestNamingGremlinLang() throws Exception {
        String response = exchange(post("{\"gremlin\":\"g.V().has('name', n).count()\",\"bindings\":{\"n\":\"x\"},"
                + "\"language\":\"gremlin-groovy\"}", ""));

        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
        assertTrue(response.contains("\r\nConnection: close\r\n"), "one request per connection: " + response);
        assertFalse(response.contains("keep-alive"), response);
        String received = server.request();
        assertTrue(received.startsWith("POST /gremlin HTTP/1.1\r\n"), received);
        assertTrue(received.contains("\r\nContent-Type: application/json\r\n"), received);
        assertTrue(received.contains("\r\nConnection: close\r\n"), received);
        JsonNode body = body(received);
        assertEquals("g.V().has('name', n).count()", body.get("gremlin").asString());
        assertEquals("gremlin-lang", body.get("language").asString());
        assertEquals("x", body.get("bindings").get("n").asString());
    }

    @Test
    void aGetGoesOnAsAPostOfItsDecodedScriptAndBindings() throws Exception {
        String script = URLEncoder.encode("g.V().has('name', n).values('name')", StandardCharsets.UTF_8);
        String response = exchange("GET /?gremlin=" + script + "&bindings.n=here&language=gremlin-groovy HTTP/1.1\r\n"
                + "Host: localhost\r\nAccept: application/json\r\n\r\n");

        assertTrue(response.startsWith("HTTP/1.1 200 OK\r\n"), response);
        String received = server.request();
        assertTrue(received.startsWith("POST /gremlin HTTP/1.1\r\n"), received);
        assertTrue(received.contains("\r\nAccept: application/json\r\n"), received);
        JsonNode body = body(received);
        assertEquals("g.V().has('name', n).values('name')", body.get("gremlin").asString());
        assertEquals("gremlin-lang", body.get("language").asString());
        assertEquals("here", body.get("bindings").get("n").asString());
    }

    @Test
    void aChunkedPostThatExpectsAContinueGetsOne() throws Exception {
        String json = "{\"gremlin\":\"g.V().count()\"}";
        try (Socket client = connect()) {
            send(client, "POST /gremlin HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                    + "Transfer-Encoding: chunked\r\nExpect: 100-continue\r\n\r\n");
            assertTrue(head(client).startsWith("HTTP/1.1 100 Continue"), "the go-ahead before the body");
            send(client, Integer.toHexString(json.length()) + "\r\n" + json + "\r\n0\r\n\r\n");

            assertTrue(head(client).startsWith("HTTP/1.1 200 OK"));
        }
        assertEquals("g.V().count()", body(server.request()).get("gremlin").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "'id'.execute().text",
            "g.V().map{ it.get() }",
            "new java.net.Socket('10.0.0.2', 8182).withCloseable { true }",
            "g.withoutStrategies(ReadOnlyStrategy).V()",
            "g.io('/etc/passwd').read().iterate()",
            "g.V().filter(Lambda.predicate('true'))"})
    void aScriptThatMayNotRunIsRefusedOverPostAndGetAndReachesNoServer(String script) throws Exception {
        String json = JacksonConfig.jsonMapper().writeValueAsString(Map.of("gremlin", script));
        String overPost = exchange(post(json, ""));
        String overGet = exchange("GET /gremlin?gremlin=" + URLEncoder.encode(script, StandardCharsets.UTF_8)
                + " HTTP/1.1\r\nHost: localhost\r\n\r\n");

        for (String response : List.of(overPost, overGet)) {
            assertTrue(response.startsWith("HTTP/1.1 400 Bad Request\r\n"), response);
            assertTrue(response.contains("Floci refused this Gremlin request: its script"), response);
            assertFalse(response.contains(script), "the refusal does not echo the script");
        }
        assertNull(server.requestOrNull(), "the server read nothing");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Content-Length: 2\r\nTransfer-Encoding: chunked\r\n",
            "Content-Length: 2\r\nContent-Length: 2\r\n",
            "Transfer-Encoding: gzip\r\n",
            "Transfer-Encoding: chunked\r\nTransfer-Encoding: chunked\r\n",
            "Content-Length: 2\r\nX-Folded: a\r\n b\r\n",
            "Content-Length: 99999999\r\n",
            "Content-Length: -2\r\n"})
    void aRequestFramedSoItCouldBeReadTwoWaysIsRefused(String framing) throws Exception {
        String response = exchange("POST /gremlin HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\n"
                + framing + "\r\n{}");

        assertTrue(response.startsWith("HTTP/1.1 4"), response);
        assertNull(server.requestOrNull(), "the server read nothing");
    }

    @Test
    void whatIsNotAGremlinRequestIsRefused() throws Exception {
        assertTrue(exchange("DELETE /gremlin HTTP/1.1\r\nHost: x\r\n\r\n").startsWith("HTTP/1.1 405 "));
        assertTrue(exchange("GET /status HTTP/1.1\r\nHost: x\r\n\r\n").startsWith("HTTP/1.1 404 "));
        assertTrue(exchange(post("{\"gremlin\":\"g.V()\"}", "").replace("application/json", "text/plain"))
                .startsWith("HTTP/1.1 415 "));
        assertTrue(exchange(post("{\"gremlin\":\"g.V()\",\"op\":\"session\"}", "")).startsWith("HTTP/1.1 400 "),
                "a field naming a processor");
        assertTrue(exchange(post("{\"gremlin\":\"g.V()\",\"gremlin\":\"g.E()\"}", "")).startsWith("HTTP/1.1 400 "),
                "a key given twice");
        assertTrue(exchange("GET /gremlin?gremlin=g.V()&gremlin=g.E() HTTP/1.1\r\nHost: x\r\n\r\n")
                .startsWith("HTTP/1.1 400 "), "a parameter given twice");
        assertTrue(exchange("GET /gremlin?gremlin=g.V()&op=session HTTP/1.1\r\nHost: x\r\n\r\n")
                .startsWith("HTTP/1.1 400 "), "a parameter Gremlin does not take");
        assertTrue(exchange(post("{\"bindings\":{}}", "")).startsWith("HTTP/1.1 400 "), "no script");
        assertNull(server.requestOrNull(), "the server read none of them");
    }

    private static String post(String json, String headers) {
        return "POST /gremlin HTTP/1.1\r\nHost: localhost\r\nContent-Type: application/json\r\nContent-Length: "
                + json.getBytes(StandardCharsets.UTF_8).length + "\r\n" + headers + "\r\n" + json;
    }

    private String exchange(String request) throws IOException {
        try (Socket client = connect()) {
            send(client, request);
            return new String(client.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1);
        }
    }

    private Socket connect() throws IOException {
        Socket client = new Socket("127.0.0.1", proxyPort);
        client.setSoTimeout(10_000);
        return client;
    }

    private static void send(Socket client, String text) throws IOException {
        client.getOutputStream().write(text.getBytes(StandardCharsets.UTF_8));
        client.getOutputStream().flush();
    }

    private static String head(Socket client) throws IOException {
        byte[] head = GremlinWebSocketRelay.readHead(client.getInputStream());
        return head == null ? "" : new String(head, StandardCharsets.ISO_8859_1);
    }

    private static JsonNode body(String request) {
        return JacksonConfig.jsonMapper().readTree(request.substring(request.indexOf("\r\n\r\n") + 4));
    }

    /** Answers each connection's request, read by its length, with {@link #REPLY}, and records it. */
    private static final class FakeGremlinServer implements AutoCloseable {
        private final ServerSocket socket = new ServerSocket(0);
        private final BlockingQueue<String> requests = new ArrayBlockingQueue<>(16);

        FakeGremlinServer() throws IOException {
            Thread.ofVirtual().start(this::serve);
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (Socket accepted = socket.accept()) {
                    InputStream in = accepted.getInputStream();
                    byte[] head = GremlinWebSocketRelay.readHead(in);
                    if (head == null) {
                        continue;
                    }
                    String text = new String(head, StandardCharsets.ISO_8859_1);
                    int at = text.toLowerCase().indexOf("content-length: ");
                    int length = at < 0 ? 0 : Integer.parseInt(text.substring(at + 16, text.indexOf('\r', at)));
                    requests.add(text + new String(in.readNBytes(length), StandardCharsets.UTF_8));
                    accepted.getOutputStream().write(REPLY.getBytes(StandardCharsets.ISO_8859_1));
                    accepted.getOutputStream().flush();
                } catch (IOException closed) {
                    return;
                }
            }
        }

        String request() throws InterruptedException {
            String request = requests.poll(5, TimeUnit.SECONDS);
            assertTrue(request != null, "the server got a request");
            return request;
        }

        String requestOrNull() throws InterruptedException {
            return requests.poll(500, TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
