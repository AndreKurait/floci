package io.floci.aws.services.mwaa.proxy;

import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/** The sockets the MWAA web proxy opens, on real addresses of this host. */
@ResourceLock(ParallelLocks.PORTS)
class MwaaWebProxyBindTest {

    private static final MwaaWebProxy.AirflowAccount NO_ACCOUNT =
            new MwaaWebProxy.AirflowAccount("admin", "unused", "2.10.5");

    private final Vertx vertx = Vertx.vertx();

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private MwaaWebProxy proxy() {
        return new MwaaWebProxy("env1", vertx, "127.0.0.1", 1, (environmentName, token) -> false, null,
                (environmentName, token) -> Optional.empty(), NO_ACCOUNT, null);
    }

    /** Started on its port alone, as outside CDI, the proxy is on loopback, never every address as it was. */
    @Test
    void aProxyStartedOnItsPortAloneListensOnLoopbackOnly() throws Exception {
        int port = FreePorts.anyInterfacePort();
        MwaaWebProxy proxy = proxy();
        proxy.start(port);
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertFalse(accepts("127.0.0.2", port), "another address of this host must not reach the proxy");
        } finally {
            proxy.stop();
        }
    }

    @Test
    void aProxyListensOnEveryAddressItIsGiven() throws Exception {
        int port = FreePorts.anyInterfacePort();
        MwaaWebProxy proxy = proxy();
        proxy.start(port, null, List.of("127.0.0.1", "127.0.0.2"));
        try {
            assertTrue(accepts("127.0.0.1", port));
            assertTrue(accepts("127.0.0.2", port));
            assertFalse(accepts("127.0.0.3", port));
        } finally {
            proxy.stop();
        }
    }

    /** A proxy that fails to open on a later address, even by throwing, leaves none of the earlier ones listening. */
    @Test
    void aProxyThatFailsToOpenOnALaterAddressClosesTheEarlierOnes() throws Exception {
        Vertx failing = spy(vertx);
        doAnswer(invocation -> {
            HttpServerOptions options = invocation.getArgument(0);
            if ("127.0.0.2".equals(options.getHost())) {
                throw new IllegalStateException("cannot open on 127.0.0.2");
            }
            return invocation.callRealMethod();
        }).when(failing).createHttpServer(any(HttpServerOptions.class));
        MwaaWebProxy proxy = new MwaaWebProxy("env1", failing, "127.0.0.1", 1, (environmentName, token) -> false,
                null, (environmentName, token) -> Optional.empty(), NO_ACCOUNT, null);
        int port = FreePorts.anyInterfacePort();

        assertThrows(RuntimeException.class, () -> proxy.start(port, null, List.of("127.0.0.1", "127.0.0.2")));

        for (int attempt = 0; attempt < 100 && accepts("127.0.0.1", port); attempt++) {
            Thread.sleep(50);
        }
        assertFalse(accepts("127.0.0.1", port), "the address before it is closed");
    }

    /** A start interrupted while a later address opens leaves none of the earlier ones listening. */
    @Test
    void aStartInterruptedOnALaterAddressClosesTheEarlierOnes() throws Exception {
        Vertx interrupting = spy(vertx);
        CompletableFuture<Void> laterClosed = new CompletableFuture<>();
        doAnswer(invocation -> {
            HttpServer server = (HttpServer) invocation.callRealMethod();
            HttpServerOptions options = invocation.getArgument(0);
            if (!"127.0.0.2".equals(options.getHost())) {
                return server;
            }
            // The later address binds for real, but its start never reports back. A bind that had already finished
            // when the start read it would let the start return without seeing the interrupt.
            HttpServer opening = mock(HttpServer.class, delegatesTo(server));
            doAnswer(listen -> {
                server.listen();
                return Promise.<HttpServer>promise().future();
            }).when(opening).listen();
            doAnswer(close -> server.close().onSuccess(laterClosed::complete)
                    .onFailure(laterClosed::completeExceptionally)).when(opening).close();
            Thread.currentThread().interrupt();
            return opening;
        }).when(interrupting).createHttpServer(any(HttpServerOptions.class));
        MwaaWebProxy proxy = new MwaaWebProxy("env1", interrupting, "127.0.0.1", 1, (environmentName, token) -> false,
                null, (environmentName, token) -> Optional.empty(), NO_ACCOUNT, null);
        int port = FreePorts.anyInterfacePort();

        try {
            assertThrows(InterruptedException.class,
                    () -> proxy.start(port, null, List.of("127.0.0.1", "127.0.0.2")));
        } finally {
            Thread.interrupted();
        }

        // The start fails while the later server still binds, so its address refuses before that server ever listens.
        laterClosed.get(5, TimeUnit.SECONDS);
        for (String address : List.of("127.0.0.1", "127.0.0.2")) {
            for (int attempt = 0; attempt < 100 && accepts(address, port); attempt++) {
                Thread.sleep(50);
            }
            assertFalse(accepts(address, port), address + " is closed");
        }
    }

    private static boolean accepts(String address, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(address, port), 1000);
            return true;
        } catch (IOException refused) {
            return false;
        }
    }
}
