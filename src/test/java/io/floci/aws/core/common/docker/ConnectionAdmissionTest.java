package io.floci.aws.core.common.docker;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The Vert.x adapters a listener's handlers go through, with an admission a test decides. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class ConnectionAdmissionTest {

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /** Answers {@code verdict} at once, and after a pause {@code admits} for a read of Docker's networks. */
    private static ConnectionAdmission admission(ConnectionAdmission.Verdict verdict, boolean admits,
                                                 AtomicInteger reads) {
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return verdict;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                reads.incrementAndGet();
                try {
                    Thread.sleep(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return admits;
            }
        };
    }

    private int httpServer(ConnectionAdmission admission) throws Exception {
        HttpServer server = vertx.createHttpServer().requestHandler(ConnectionAdmission.requests(vertx, admission,
                request -> request.body().onSuccess(body -> request.response().end("got:" + body))));
        return server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS)
                .actualPort();
    }

    private static String post(int port) throws Exception {
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                            .timeout(Duration.ofSeconds(5)).POST(HttpRequest.BodyPublishers.ofString("payload")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    @Test
    void anAdmittedRequestReachesItsHandlerWithItsBody() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        int port = httpServer(admission(ConnectionAdmission.Verdict.ADMIT, false, reads));

        assertEquals("got:payload", post(port));
        assertEquals(0, reads.get());
    }

    @Test
    void aRequestAReadOfDockerAdmitsWaitsForItAndKeepsItsBody() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        int port = httpServer(admission(ConnectionAdmission.Verdict.READ_DOCKER, true, reads));

        assertEquals("got:payload", post(port));
        assertEquals(1, reads.get());
    }

    /** Admits every connection a little later, after a read of Docker's networks or once an event it awaits comes. */
    private static ConnectionAdmission later(ConnectionAdmission.Verdict verdict) {
        Executor soon = CompletableFuture.delayedExecutor(20, TimeUnit.MILLISECONDS);
        AtomicBoolean came = new AtomicBoolean();
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return came.getAndSet(false) ? Verdict.ADMIT : verdict;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return CompletableFuture.supplyAsync(() -> true, soon).join();
            }

            @Override
            public CompletionStage<Boolean> awaitVerdict(InetAddress local, InetAddress peer) {
                return CompletableFuture.supplyAsync(() -> {
                    came.set(true);
                    return true;
                }, soon);
            }
        };
    }

    /** Where a listener's requests are held. */
    private enum Gate {
        REQUESTS, PREFACED_REQUESTS, ROUTING;

        Handler<HttpServerRequest> before(Vertx vertx, ConnectionAdmission admission,
                                          Handler<HttpServerRequest> next) {
            if (this == ROUTING) {
                Router router = Router.router(vertx);
                router.route().handler(ConnectionAdmission.routing(vertx, admission));
                router.route().handler(ctx -> next.handle(ctx.request()));
                return router;
            }
            return this == REQUESTS ? ConnectionAdmission.requests(vertx, admission, next)
                    : ConnectionAdmission.prefacedRequests(vertx, admission, next);
        }
    }

    /** When a handler reads the body it echoes. */
    private enum Reader {
        AT_ONCE, PAUSED_AND_PIPED_LATER, PAUSED_FOR_A_WORKER;

        void echo(Vertx vertx, HttpServerRequest request) {
            request.response().putHeader("Content-Length", request.getHeader("Content-Length"));
            if (this == AT_ONCE) {
                request.body().onSuccess(body -> request.response().end(body));
                return;
            }
            request.pause();
            if (this == PAUSED_AND_PIPED_LATER) {
                vertx.setTimer(5, ignored -> request.pipeTo(request.response()));
            } else {
                vertx.executeBlocking(() -> true).onSuccess(ignored -> {
                    request.body().onSuccess(body -> request.response().end(body));
                    request.resume();
                });
            }
        }
    }

    private static Buffer bytes(int size) {
        byte[] bytes = new byte[size];
        new Random(size).nextBytes(bytes);
        return Buffer.buffer(bytes);
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static Stream<Arguments> waitingRequests() {
        return Stream.of(Gate.values()).flatMap(gate -> Stream.of(Reader.values()).flatMap(reader ->
                Stream.of(ConnectionAdmission.Verdict.READ_DOCKER, ConnectionAdmission.Verdict.AWAIT).flatMap(verdict ->
                        Stream.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_2)
                                .map(version -> Arguments.of(gate, reader, verdict, version)))));
    }

    // Catches: the bytes read while a request waits delivered before its handler, which may read them later, is there.
    @ParameterizedTest
    @MethodSource("waitingRequests")
    void aRequestThatWaitsKeepsItsWholeBody(Gate gate, Reader reader, ConnectionAdmission.Verdict verdict,
                                            HttpVersion version) throws Exception {
        int port = await(vertx.createHttpServer().requestHandler(gate.before(vertx, later(verdict),
                request -> reader.echo(vertx, request))).listen(0, "127.0.0.1")).actualPort();
        // Qualified because the other tests' client is the JDK's.
        io.vertx.core.http.HttpClient client = vertx.createHttpClient(new HttpClientOptions()
                .setProtocolVersion(version).setHttp2ClearTextUpgrade(false));
        for (int size : new int[] {1, 8192, 1 << 20}) {
            Buffer sent = bytes(size);
            // The answer's reader is attached on the request's own context, or it may come too late for the bytes.
            assertEquals(sent, await(client.request(HttpMethod.POST, port, "127.0.0.1", "/")
                    .compose(request -> request.send(sent).compose(HttpClientResponse::body))), size + " bytes");
        }
    }

    // Catches: a waiting request's connection closed, and its answer lost, because its client has nothing more to send,
    // as `printf ... | nc` has not.
    @Test
    void aRequestThatWaitsIsAnsweredToAClientThatEndedItsSide() throws Exception {
        ConnectionAdmission slow = admission(ConnectionAdmission.Verdict.READ_DOCKER, true, new AtomicInteger());
        Router router = Router.router(vertx);
        router.route().handler(ConnectionAdmission.routing(vertx, slow));
        router.route().handler(ctx -> ctx.response().end("answered"));

        for (Handler<HttpServerRequest> handler : List.<Handler<HttpServerRequest>>of(router,
                ConnectionAdmission.requests(vertx, slow, request -> request.response().end("answered")))) {
            int port = vertx.createHttpServer().requestHandler(handler).listen(0, "127.0.0.1").toCompletionStage()
                    .toCompletableFuture().get(5, TimeUnit.SECONDS).actualPort();
            try (Socket client = new Socket("127.0.0.1", port)) {
                client.setSoTimeout(5000);
                client.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                client.shutdownOutput();
                String answer = new String(client.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
                assertTrue(answer.startsWith("HTTP/1.1 200") && answer.endsWith("answered"), answer);
            }
        }
    }

    /** Counts {@code waiting} down once a connection waits, and answers {@code admits} once its client is gone. */
    private static ConnectionAdmission heldUntil(CountDownLatch gone, CountDownLatch waiting, boolean admits) {
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                waiting.countDown();
                try {
                    gone.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return admits;
            }
        };
    }

    // Catches: a connection that is not read while its request waits kept open for good, by a refusal or by a client
    // that went away meanwhile.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClientThatGoesAwayWhileItsRequestWaitsLeavesNoConnection(boolean admits) throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch gone = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        ConnectionAdmission slow = heldUntil(gone, waiting, admits);
        int port = vertx.createHttpServer()
                .connectionHandler(connection -> connection.closeHandler(ignored -> closed.countDown()))
                .requestHandler(ConnectionAdmission.requests(vertx, slow, unanswered -> { }))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS).actualPort();

        try (Socket client = new Socket("127.0.0.1", port)) {
            client.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
        }
        gone.countDown();

        assertTrue(closed.await(10, TimeUnit.SECONDS));
    }

    @Test
    void aRefusedRequestsConnectionIsClosed() throws Exception {
        int port = httpServer(admission(ConnectionAdmission.Verdict.REFUSE, true, new AtomicInteger()));

        assertThrows(IOException.class, () -> post(port));
    }

    @Test
    void aRequestAReadOfDockerRefusesIsClosed() throws Exception {
        int port = httpServer(admission(ConnectionAdmission.Verdict.READ_DOCKER, false, new AtomicInteger()));

        assertThrows(IOException.class, () -> post(port));
    }

    private int echoServer(ConnectionAdmission admission) throws Exception {
        NetServer server = vertx.createNetServer().connectHandler(ConnectionAdmission.sockets(vertx, admission,
                socket -> socket.handler(socket::write)));
        return server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS)
                .actualPort();
    }

    /** What the server sends back for "ping", empty when it closes the connection first. */
    private static String echo(int port) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 1000);
            socket.setSoTimeout(3000);
            byte[] read = new byte[4];
            int total = 0;
            try {
                socket.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
                InputStream in = socket.getInputStream();
                while (total < 4) {
                    int n = in.read(read, total, 4 - total);
                    if (n < 0) {
                        break;
                    }
                    total += n;
                }
            } catch (IOException closed) {
                // the server closed the connection, which is what a refusal does
            }
            return new String(read, 0, total, StandardCharsets.US_ASCII);
        }
    }

    @Test
    void aSocketAReadOfDockerAdmitsKeepsWhatItSentMeanwhile() throws Exception {
        assertEquals("ping", echo(echoServer(admission(ConnectionAdmission.Verdict.READ_DOCKER, true,
                new AtomicInteger()))));
    }

    private static Stream<Arguments> waitingSockets() {
        return Stream.of(ConnectionAdmission.Verdict.READ_DOCKER, ConnectionAdmission.Verdict.AWAIT).flatMap(verdict ->
                Stream.of(1, 8192, 1 << 20).map(size -> Arguments.of(verdict, size)));
    }

    // Catches: no answer for a client that ended its side while its connection waited, as `nc` does once it has sent its
    // input, and a listener told that the client is gone before it got what the client sent.
    @ParameterizedTest
    @MethodSource("waitingSockets")
    void aClientThatEndedItsSideWhileItsSocketWaitedIsAnswered(ConnectionAdmission.Verdict verdict, int size)
            throws Exception {
        CompletableFuture<Buffer> received = new CompletableFuture<>();
        int port = await(vertx.createNetServer().connectHandler(ConnectionAdmission.sockets(vertx, later(verdict),
                socket -> {
                    Buffer read = Buffer.buffer();
                    socket.closeHandler(ignored -> received.complete(read));
                    socket.handler(bytes -> {
                        if (read.appendBuffer(bytes).length() == size) {
                            socket.end(Buffer.buffer("received"));
                        }
                    });
                })).listen(0, "127.0.0.1")).actualPort();
        Buffer sent = bytes(size);

        try (Socket client = new Socket("127.0.0.1", port)) {
            client.setSoTimeout(5000);
            client.getOutputStream().write(sent.getBytes());
            client.shutdownOutput();
            assertEquals("received", new String(client.getInputStream().readAllBytes(), StandardCharsets.US_ASCII));
        }
        assertEquals(sent, received.get(5, TimeUnit.SECONDS));
    }

    // Catches: a raw connection that is not read while it waits kept open for good, by a refusal or by a client that
    // went away meanwhile.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aClientThatGoesAwayWhileItsSocketWaitsLeavesNoConnection(boolean admits) throws Exception {
        CountDownLatch waiting = new CountDownLatch(1);
        CountDownLatch gone = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        Handler<NetSocket> gated = ConnectionAdmission.sockets(vertx, heldUntil(gone, waiting, admits),
                unanswered -> { });
        int port = await(vertx.createNetServer().connectHandler(socket -> {
            socket.closeHandler(ignored -> closed.countDown());
            gated.handle(socket);
        }).listen(0, "127.0.0.1")).actualPort();

        try (Socket client = new Socket("127.0.0.1", port)) {
            client.getOutputStream().write("ping".getBytes(StandardCharsets.US_ASCII));
            assertTrue(waiting.await(10, TimeUnit.SECONDS));
        }
        gone.countDown();

        assertTrue(closed.await(10, TimeUnit.SECONDS));
    }

    @Test
    void aRefusedSocketIsClosedUnanswered() throws Exception {
        assertEquals("", echo(echoServer(admission(ConnectionAdmission.Verdict.REFUSE, true, new AtomicInteger()))));
    }

    /** A connection whose addresses are not IP addresses, such as a domain socket's, is refused, not waved through. */
    @Test
    void aConnectionWithoutIpAddressesIsRefusedUnlessEveryConnectionIsAdmitted() {
        NetSocket socket = mock(NetSocket.class);
        when(socket.localAddress()).thenReturn(SocketAddress.domainSocketAddress("/tmp/floci.sock"));
        when(socket.remoteAddress()).thenReturn(SocketAddress.domainSocketAddress("/tmp/client.sock"));
        AtomicInteger handled = new AtomicInteger();

        ConnectionAdmission.sockets(vertx, admission(ConnectionAdmission.Verdict.ADMIT, true, new AtomicInteger()),
                admitted -> handled.incrementAndGet()).handle(socket);

        verify(socket).close();
        assertEquals(0, handled.get());

        ConnectionAdmission.sockets(vertx, ConnectionAdmission.ALL, admitted -> handled.incrementAndGet())
                .handle(socket);
        assertEquals(1, handled.get(), "a listener that admits every connection is unchanged");
    }

    /** A burst of new peers waiting for Docker cannot queue up the workers: past the limit the rest are refused. */
    @Test
    void connectionsPastTheWaitingLimitAreRefusedAtOnce() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        ConnectionAdmission slow = new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return true;
            }
        };
        AtomicInteger handled = new AtomicInteger();
        Handler<NetSocket> gated = ConnectionAdmission.sockets(vertx, slow,
                admitted -> handled.incrementAndGet());
        List<NetSocket> sockets = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            NetSocket socket = mock(NetSocket.class);
            when(socket.localAddress()).thenReturn(SocketAddress.inetSocketAddress(1, "172.17.0.1"));
            when(socket.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(1000 + i, "10.7.0." + (i + 1)));
            sockets.add(socket);
            gated.handle(socket);
        }
        int refused = 0;
        for (NetSocket socket : sockets) {
            refused += mockingDetails(socket).getInvocations().stream()
                    .filter(call -> call.getMethod().getName().equals("close")).count() > 0 ? 1 : 0;
        }
        assertTrue(refused >= 80 - ConnectionAdmission.Log.MAX_WAITING,
                refused + " refused at once, before any read finished");
        release.countDown();
        int admitted = 80 - refused;
        for (int attempt = 0; attempt < 100 && handled.get() < admitted; attempt++) {
            Thread.sleep(50);
        }
        assertEquals(admitted, handled.get(), "the ones that waited were admitted once the read finished");
    }

    /** A connection that cannot be paused gives its waiting slot back and is refused, rather than leaking the slot. */
    @Test
    void aPauseThatThrowsLeaksNoWaitingSlot() {
        NetSocket socket = mock(NetSocket.class);
        when(socket.localAddress()).thenReturn(SocketAddress.inetSocketAddress(1, "172.17.0.1"));
        when(socket.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(2, "10.8.0.9"));
        when(socket.pause()).thenThrow(new IllegalStateException("closed"));
        AtomicInteger handled = new AtomicInteger();
        int before = ConnectionAdmission.Log.WAITING.get();

        ConnectionAdmission readsDocker =
                admission(ConnectionAdmission.Verdict.READ_DOCKER, true, new AtomicInteger());
        ConnectionAdmission.sockets(vertx, readsDocker, admitted -> handled.incrementAndGet()).handle(socket);

        assertEquals(before, ConnectionAdmission.Log.WAITING.get());
        verify(socket).close();
        assertEquals(0, handled.get());
    }

    /** An admission that keeps the port it is asked about, and admits the connection. */
    private static ConnectionAdmission keepingThePort(AtomicReference<Integer> asked) {
        return new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return false;
            }

            @Override
            public boolean admits(InetAddress local, int localPort, InetAddress peer) {
                asked.set(localPort);
                return true;
            }
        };
    }

    // Catches: a refusal that cannot name the listener it refused at, because the admission is never told its port.
    @Test
    void aReadOfDockerIsAskedThePortTheConnectionArrivedAt() throws Exception {
        AtomicReference<Integer> asked = new AtomicReference<>();
        int port = echoServer(keepingThePort(asked));

        assertEquals("ping", echo(port));
        assertEquals(port, asked.get());
    }

    // Catches: an admission that cannot tell the requests of one connection from those of the next, and so lets no
    // connection stay, or lets another in for it.
    @Test
    void aReadOfDockerIsAskedByTheConnectionEachRequestCameOn() throws Exception {
        List<Object> asked = new CopyOnWriteArrayList<>();
        ConnectionAdmission remembering = new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return false;
            }

            @Override
            public boolean admits(InetAddress local, int localPort, InetAddress peer, Object connection) {
                asked.add(connection);
                return true;
            }
        };
        int port = httpServer(ConnectionAdmission.both(remembering, admission(ConnectionAdmission.Verdict.ADMIT, true,
                new AtomicInteger())));
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(5_000);
            for (int request = 0; request < 2; request++) {
                socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: x\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                StringBuilder answer = new StringBuilder();
                while (!answer.toString().endsWith("got:")) {
                    int next = socket.getInputStream().read();
                    assertTrue(next >= 0, answer.toString());
                    answer.append((char) next);
                }
            }
        }
        assertEquals("got:payload", post(port));

        assertEquals(3, asked.size());
        assertSame(asked.get(0), asked.get(1), "one connection");
        assertNotSame(asked.get(0), asked.get(2), "another");
    }

    @Test
    void bothAdmissionsAreAskedThePortAndBothHaveToAdmit() throws Exception {
        AtomicReference<Integer> first = new AtomicReference<>();
        AtomicReference<Integer> second = new AtomicReference<>();
        ConnectionAdmission both = ConnectionAdmission.both(keepingThePort(first), keepingThePort(second));
        InetAddress local = InetAddress.getByName("172.17.0.1");
        InetAddress peer = InetAddress.getByName("10.8.0.9");

        assertTrue(both.admits(local, 4566, peer));
        assertEquals(4566, first.get());
        assertEquals(4566, second.get());
        assertFalse(ConnectionAdmission.both(keepingThePort(first), admission(ConnectionAdmission.Verdict.READ_DOCKER,
                false, new AtomicInteger())).admits(local, 4566, peer));
    }
}
