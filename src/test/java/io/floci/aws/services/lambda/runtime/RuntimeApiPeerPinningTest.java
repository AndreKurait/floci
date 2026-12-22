package io.floci.aws.services.lambda.runtime;

import io.floci.aws.core.common.docker.ConnectionAdmission;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A Runtime API server serves its own environment's runtime alone: a connection from any other address can neither take
 * the environment's invocations nor answer them, whatever it sends. Another address of this host stands in for another
 * container, as Linux gives every address of 127.0.0.0/8 to loopback.
 */
@ResourceLock(ParallelLocks.PORTS)
class RuntimeApiPeerPinningTest {

    private static final String NEXT = "/2018-06-01/runtime/invocation/next";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:pinned";

    private Vertx vertx;
    private RuntimeApiServerFactory factory;
    private RuntimeApiServer server;

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        int port = freePort();
        factory = new RuntimeApiServerFactory(vertx, new RuntimeApiPortAllocator(port, port), "127.0.0.1");
        server = factory.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        RuntimeApiServerFactory.stopBeforeRelease(server);
        factory.release(server);
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    @Timeout(20)
    void anotherAddressCanNeitherTakeNorAnswerTheEnvironmentsInvocations() throws Exception {
        server.pinPeers(List.of("127.0.0.1"));
        CompletableFuture<InvokeResult> result = new CompletableFuture<>();
        server.enqueue(new PendingInvocation("req-1", "{\"secret\":\"payload\"}".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + 60_000, FUNCTION, result));

        assertNull(exchange("127.0.0.2", "GET", NEXT, null, 3_000), "another address took the invocation");
        assertNull(exchange("127.0.0.2", "POST", "/2018-06-01/runtime/invocation/req-1/response",
                "{\"forged\":true}", 3_000), "another address answered the invocation");
        assertFalse(result.isDone(), "another address's answer completed the invocation");

        String next = exchange("127.0.0.1", "GET", NEXT, null, 5_000);
        assertTrue(next != null && next.startsWith("HTTP/1.1 200") && next.contains("req-1"), String.valueOf(next));
        String accepted = exchange("127.0.0.1", "POST", "/2018-06-01/runtime/invocation/req-1/response",
                "{\"ok\":true}", 5_000);
        assertTrue(accepted != null && accepted.startsWith("HTTP/1.1 202"), String.valueOf(accepted));
        assertEquals("{\"ok\":true}", new String(result.get(5, TimeUnit.SECONDS).getPayload(), StandardCharsets.UTF_8));
    }

    /** A runtime that connects before its launcher pins its address waits for the pin, then is served. */
    @Test
    @EnabledOnOs(OS.LINUX)
    @Timeout(20)
    void aConnectionBeforeThePinWaitsForItAndIsThenServed() throws Exception {
        server.enqueue(new PendingInvocation("req-early", "{}".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + 60_000, FUNCTION, new CompletableFuture<>()));
        CompletableFuture<String> early = CompletableFuture.supplyAsync(() -> exchange("127.0.0.1", "GET", NEXT, null,
                10_000));

        Thread.sleep(500);
        assertFalse(early.isDone(), "a connection was served before its environment's address was pinned");
        server.pinPeers(List.of("127.0.0.1"));

        String next = early.get(5, TimeUnit.SECONDS);
        assertTrue(next != null && next.startsWith("HTTP/1.1 200") && next.contains("req-early"), String.valueOf(next));
    }

    /** One from another address that arrives before the pin is closed once the pin leaves it out. */
    @Test
    @EnabledOnOs(OS.LINUX)
    @Timeout(20)
    void aConnectionBeforeThePinFromAnotherAddressIsClosedOnceItIsPinned() throws Exception {
        server.enqueue(new PendingInvocation("req-early", "{}".getBytes(StandardCharsets.UTF_8),
                System.currentTimeMillis() + 60_000, FUNCTION, new CompletableFuture<>()));
        CompletableFuture<String> early = CompletableFuture.supplyAsync(() -> exchange("127.0.0.2", "GET", NEXT, null,
                10_000));

        Thread.sleep(500);
        server.pinPeers(List.of("127.0.0.1"));

        assertNull(early.get(5, TimeUnit.SECONDS), "a connection from another address was served");
    }

    /** Addresses the launcher could not read leave this host's loopback alone, never every address. */
    @Test
    void loopbackAloneAdmitsOnlyThisHostsLoopback() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers();
        peers.pinLoopbackOnly();

        InetAddress local = InetAddress.getByName("127.0.0.1");
        assertEquals(ConnectionAdmission.Verdict.ADMIT, peers.verdict(local, InetAddress.getByName("127.0.0.1")));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, peers.verdict(local, InetAddress.getByName("::1")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, peers.verdict(local, InetAddress.getByName("172.17.0.2")));
    }

    /**
     * Until pinned the verdict waits for the pin; when the wait ends without one, it refuses. Only the first pin
     * counts, and anything in it but an IP literal is left out.
     */
    @Test
    @Timeout(10)
    void anUnpinnedServerWaitsThenRefusesAndKeepsItsFirstPin() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers(1);
        InetAddress local = InetAddress.getByName("172.17.0.1");
        InetAddress container = InetAddress.getByName("172.17.0.2");

        assertEquals(ConnectionAdmission.Verdict.AWAIT, peers.verdict(local, container));
        assertFalse(peers.admits(local, container), "admits blocked or admitted before the pin");
        assertTrue(peers.awaitVerdict(local, container).toCompletableFuture().get(5, TimeUnit.SECONDS));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, peers.verdict(local, container),
                "a wait that ended without a pin admitted the connection");

        peers.pin(List.of("172.17.0.2", "not-an-address", "0.0.0.0"));
        peers.pin(List.of("172.17.0.3"));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, peers.verdict(local, container));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, peers.verdict(local, InetAddress.getByName("172.17.0.3")));
        assertEquals(ConnectionAdmission.Verdict.REFUSE, peers.verdict(local, InetAddress.getByName("0.0.0.0")));
    }

    /**
     * The server exists before its environment's network, whose preparation takes longer than the whole wait on a busy
     * host. A runtime that then connects a moment before the pin used to be refused, which failed its environment.
     */
    @Test
    @Timeout(10)
    void theWaitCountsFromTheFirstConnectionNotFromTheServersCreation() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers(1);
        InetAddress local = InetAddress.getByName("172.17.0.1");
        InetAddress container = InetAddress.getByName("172.17.0.2");
        Thread.sleep(1_500);

        assertEquals(ConnectionAdmission.Verdict.AWAIT, peers.verdict(local, container));
        CompletableFuture<Boolean> wait = peers.awaitVerdict(local, container).toCompletableFuture();
        assertFalse(wait.isDone(), "the connection's wait was already over when it arrived");
        peers.pin(List.of("172.17.0.2"));

        assertTrue(wait.get(5, TimeUnit.SECONDS));
        assertEquals(ConnectionAdmission.Verdict.ADMIT, peers.verdict(local, container));
    }

    /** Only the runtime's and its extensions' few connections may wait for one server's pin; a further one is refused. */
    @Test
    @Timeout(10)
    void onlyAFewConnectionsMayWaitForOneServersPin() throws Exception {
        // The runtime and every extension a function may have can each wait.
        assertTrue(RuntimeApiPeers.MAX_WAITING >= 1 + RuntimeApiPeers.MAX_EXTENSIONS, "too few may wait");
        RuntimeApiPeers peers = new RuntimeApiPeers();
        InetAddress local = InetAddress.getByName("172.17.0.1");
        InetAddress container = InetAddress.getByName("172.17.0.2");
        List<CompletableFuture<Boolean>> waits = new ArrayList<>();
        for (int index = 0; index < RuntimeApiPeers.MAX_WAITING; index++) {
            waits.add(peers.awaitVerdict(local, container).toCompletableFuture());
        }

        assertFalse(peers.awaitVerdict(local, container).toCompletableFuture().get(1, TimeUnit.SECONDS),
                "a connection past the server's allowance was left waiting");
        assertEquals(RuntimeApiPeers.MAX_WAITING, peers.waitingConnections());
        assertTrue(waits.stream().noneMatch(CompletableFuture::isDone));

        peers.pin(List.of("172.17.0.2"));
        for (CompletableFuture<Boolean> wait : waits) {
            assertTrue(wait.get(5, TimeUnit.SECONDS));
        }
        assertEquals(0, peers.waitingConnections());
        assertEquals(ConnectionAdmission.Verdict.ADMIT, peers.verdict(local, container));
    }

    /**
     * More cold starts than the listeners' reads of Docker may hold at once (64) each wait for their own server's pin,
     * through the same gate every listener uses, and each is served once its environment's address is pinned.
     */
    @Test
    @Timeout(30)
    void moreColdStartsThanTheDockerReadsCanHoldAreAllServedOnceTheirPinsLand() throws Exception {
        int coldStarts = 80;
        List<RuntimeApiPeers> servers = new ArrayList<>();
        CountDownLatch served = new CountDownLatch(coldStarts);
        AtomicInteger refused = new AtomicInteger();
        for (int index = 0; index < coldStarts; index++) {
            RuntimeApiPeers peers = new RuntimeApiPeers();
            servers.add(peers);
            String runtime = "172.18." + (index / 200) + "." + (index % 200 + 2);
            Handler<String> gate = ConnectionAdmission.<String>connections(vertx, peers, connection -> served.countDown(),
                    connection -> SocketAddress.inetSocketAddress(12000, "172.18.0.1"),
                    connection -> SocketAddress.inetSocketAddress(40000, connection),
                    connection -> refused.incrementAndGet());
            vertx.runOnContext(ignored -> gate.handle(runtime));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (servers.stream().mapToInt(RuntimeApiPeers::waitingConnections).sum() < coldStarts
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(coldStarts, servers.stream().mapToInt(RuntimeApiPeers::waitingConnections).sum(),
                "every cold start's first connection waits for its pin");
        assertEquals(0, refused.get(), "a cold start's connection was refused while it waited");

        for (int index = 0; index < coldStarts; index++) {
            servers.get(index).pin(List.of("172.18." + (index / 200) + "." + (index % 200 + 2)));
        }

        assertTrue(served.await(10, TimeUnit.SECONDS), "not every cold start was served once pinned");
        assertEquals(0, refused.get());
    }

    /** A server that stops ends its waiters' wait at once, refusing them, rather than when the wait runs out. */
    @Test
    @Timeout(10)
    void aStoppedServerRefusesItsWaitersAtOnce() throws Exception {
        RuntimeApiPeers peers = new RuntimeApiPeers();
        InetAddress local = InetAddress.getByName("172.17.0.1");
        InetAddress container = InetAddress.getByName("172.17.0.2");
        CompletableFuture<Boolean> wait = peers.awaitVerdict(local, container).toCompletableFuture();

        peers.close();

        assertTrue(wait.get(2, TimeUnit.SECONDS), "the wait did not end when the server stopped");
        assertEquals(ConnectionAdmission.Verdict.REFUSE, peers.verdict(local, container));
    }

    /**
     * One request from {@code source} to the server, on a connection of its own: the response's status line and the
     * rest of what arrived within {@code timeoutMillis}, or null when the server closed the connection unanswered.
     */
    private String exchange(String source, String method, String path, String body, int timeoutMillis) {
        try (Socket socket = new Socket()) {
            socket.bind(new InetSocketAddress(source, 0));
            socket.connect(new InetSocketAddress("127.0.0.1", server.getPort()), 2_000);
            socket.setSoTimeout(timeoutMillis);
            byte[] content = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
            OutputStream out = socket.getOutputStream();
            out.write((method + " " + path + " HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " + content.length
                    + "\r\nContent-Type: application/json\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(content);
            out.flush();
            InputStream in = socket.getInputStream();
            StringBuilder received = new StringBuilder();
            byte[] buffer = new byte[4096];
            try {
                int read;
                while ((read = in.read(buffer)) > 0) {
                    received.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                    if (received.indexOf("\r\n\r\n") >= 0 && responseComplete(received)) {
                        break;
                    }
                }
            } catch (SocketTimeoutException timedOut) {
                return received.isEmpty() ? "TIMEOUT" : received.toString();
            } catch (IOException reset) {
                return received.isEmpty() ? null : received.toString();
            }
            return received.isEmpty() ? null : received.toString();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether {@code received} holds a whole response, by its Content-Length. */
    private static boolean responseComplete(StringBuilder received) {
        int headersEnd = received.indexOf("\r\n\r\n");
        String headers = received.substring(0, headersEnd).toLowerCase();
        int at = headers.indexOf("content-length:");
        if (at < 0) {
            return true;
        }
        int end = headers.indexOf("\r\n", at);
        int length = Integer.parseInt(headers.substring(at + "content-length:".length(),
                end < 0 ? headers.length() : end).strip());
        return received.length() - headersEnd - 4 >= length;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }
}
