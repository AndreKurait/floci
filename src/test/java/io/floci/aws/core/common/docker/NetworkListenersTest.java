package io.floci.aws.core.common.docker;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.BindException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class NetworkListenersTest {

    private static final String ADDRESS = "127.0.0.1";
    private static final String OTHER = "127.0.0.2";
    private static final int PORT = 9201;
    private final Vertx vertx = mock(Vertx.class);
    private final AtomicReference<List<String>> addresses = new AtomicReference<>(List.of(ADDRESS));
    private final NetworkListeners listeners = new NetworkListeners(vertx, "test", addresses::get, () -> null, null);

    @Test
    void droppingAnAddressDuringBackoffPreventsTheOldRetryFromBindingIt() throws Exception {
        HttpServer first = server();
        HttpServer busy = server();
        HttpServer waiting = server();
        HttpServer current = server();
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(first, busy, waiting, current);
        when(busy.listen(PORT, ADDRESS)).thenReturn(Future.failedFuture(new BindException("busy")));
        AtomicReference<Handler<Long>> timer = new AtomicReference<>();
        when(vertx.setTimer(eq(10L), any())).thenAnswer(call -> {
            timer.set(call.getArgument(1));
            return 1L;
        });
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);
        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        addresses.set(List.of(ADDRESS));
        CompletableFuture<Void> pending = listeners.sync();
        assertFalse(pending.isDone());

        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        addresses.set(List.of(ADDRESS));
        listeners.sync().get(1, TimeUnit.SECONDS);
        timer.get().handle(1L);
        pending.get(1, TimeUnit.SECONDS);

        assertEquals(Set.of(ADDRESS), listeners.addresses());
        verify(waiting, never()).listen(PORT, ADDRESS);
        verify(waiting).close();
        verify(current).listen(PORT, ADDRESS);
        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    @Test
    void aSecondDropStillWaitsForTheOriginalCloseBeforeRejoining() throws Exception {
        HttpServer first = server();
        HttpServer current = server();
        Promise<Void> closing = Promise.promise();
        when(first.close()).thenReturn(closing.future());
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(first, current);
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);

        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        addresses.set(List.of(ADDRESS));
        CompletableFuture<Void> dropped = listeners.sync();
        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        addresses.set(List.of(ADDRESS));
        CompletableFuture<Void> rejoined = listeners.sync();

        assertFalse(rejoined.isDone());
        verify(current, never()).listen(PORT, ADDRESS);
        closing.complete();
        dropped.get(1, TimeUnit.SECONDS);
        rejoined.get(1, TimeUnit.SECONDS);
        verify(current).listen(PORT, ADDRESS);
        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    /** An address counts as listened on once its bind is done, not from when the bind begins. */
    @Test
    void anAddressStillOpeningIsWaitedForAndItsFailureTold() throws Exception {
        HttpServer opening = server();
        HttpServer again = server();
        Promise<HttpServer> bind = Promise.promise();
        when(opening.listen(PORT, ADDRESS)).thenReturn(bind.future());
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(opening, again);
        listeners.start(mock(Router.class), PORT);

        CompletableFuture<Void> listening = listeners.listeningOn(ADDRESS);

        assertEquals(Set.of(ADDRESS), listeners.addresses());
        assertFalse(listening.isDone());
        bind.fail(new BindException("busy"));
        ExecutionException failed = assertThrows(ExecutionException.class, () -> listening.get(1, TimeUnit.SECONDS));
        assertEquals("busy", failed.getCause().getMessage());

        listeners.listeningOn(ADDRESS).get(1, TimeUnit.SECONDS);
        verify(again).listen(PORT, ADDRESS);
        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    @Test
    void anAddressIsListenedOnWhateverHappensToAnother() throws Exception {
        HttpServer busy = server();
        HttpServer open = server();
        when(busy.listen(PORT, OTHER)).thenReturn(Future.failedFuture(new BindException("busy")));
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(busy, open);
        addresses.set(List.of());
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);
        addresses.set(List.of(OTHER, ADDRESS));

        listeners.listeningOn(ADDRESS).get(1, TimeUnit.SECONDS);

        assertEquals(Set.of(ADDRESS), listeners.addresses());
        verify(busy).listen(PORT, OTHER);
        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    @Test
    void aWildcardIsListeningOnEveryAddress() throws Exception {
        HttpServer everywhere = server();
        when(everywhere.listen(PORT, "0.0.0.0")).thenReturn(Future.succeededFuture(everywhere));
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(everywhere);
        addresses.set(List.of("0.0.0.0"));
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);

        listeners.listeningOn(ADDRESS).get(1, TimeUnit.SECONDS);

        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    @Test
    void anAddressTheServerIsNotToListenOnIsRefusedAndSoIsEveryOneBeforeItStarts() throws Exception {
        HttpServer elsewhere = server();
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(elsewhere);
        assertNotListening("test is not listening", ADDRESS);
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);

        assertNotListening("test listens on " + ADDRESS + " alone", OTHER);

        listeners.stop().get(1, TimeUnit.SECONDS);
        assertNotListening("test is not listening", ADDRESS);
    }

    /** Dropped while it opens, its bind ends with nothing listening, which is no success to who waits for it. */
    @Test
    void anAddressDroppedWhileItOpensIsNotListenedOn() throws Exception {
        HttpServer first = server();
        HttpServer waiting = server();
        Promise<Void> closing = Promise.promise();
        when(first.close()).thenReturn(closing.future());
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(first, waiting);
        listeners.start(mock(Router.class), PORT).get(1, TimeUnit.SECONDS);
        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        addresses.set(List.of(ADDRESS));
        CompletableFuture<Void> listening = listeners.listeningOn(ADDRESS);

        addresses.set(List.of());
        listeners.sync().get(1, TimeUnit.SECONDS);
        closing.complete();

        ExecutionException failed = assertThrows(ExecutionException.class, () -> listening.get(1, TimeUnit.SECONDS));
        assertEquals("test no longer listens on " + ADDRESS, failed.getCause().getMessage());
        listeners.stop().get(1, TimeUnit.SECONDS);
    }

    private void assertNotListening(String why, String address) {
        ExecutionException failed = assertThrows(ExecutionException.class,
                () -> listeners.listeningOn(address).get(1, TimeUnit.SECONDS));
        assertEquals(why, failed.getCause().getMessage());
    }

    private HttpServer server() {
        HttpServer server = mock(HttpServer.class, RETURNS_SELF);
        when(server.listen(PORT, ADDRESS)).thenReturn(Future.succeededFuture(server));
        when(server.close()).thenReturn(Future.succeededFuture());
        return server;
    }
}
