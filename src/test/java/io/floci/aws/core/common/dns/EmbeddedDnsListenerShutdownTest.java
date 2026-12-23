package io.floci.aws.core.common.dns;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.datagram.DatagramSocket;
import io.vertx.core.net.NetServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class EmbeddedDnsListenerShutdownTest {
    @Test
    void bothTransportsFinishClosingBeforeFailureIsReported() {
        DatagramSocket udp = mock(DatagramSocket.class);
        NetServer tcp = mock(NetServer.class);
        IllegalStateException failure = new IllegalStateException("UDP close failed");
        Promise<Void> tcpClosed = Promise.promise();
        when(udp.close()).thenReturn(Future.failedFuture(failure));
        when(tcp.close()).thenReturn(tcpClosed.future());

        Future<Void> closed = new EmbeddedDnsServer.Listeners(udp, tcp).close();

        verify(udp).close();
        verify(tcp).close();
        assertFalse(closed.isComplete());
        tcpClosed.complete();
        assertSame(failure, assertThrows(Exception.class,
                () -> closed.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS)).getCause());
    }

    @Test
    void failedShutdownKeepsItsTransportHandlesForRetry() throws Exception {
        DatagramSocket udp = mock(DatagramSocket.class);
        NetServer tcp = mock(NetServer.class);
        when(udp.close()).thenReturn(Future.failedFuture(new IllegalStateException("UDP close failed")));
        when(tcp.close()).thenReturn(Future.succeededFuture());
        EmbeddedDnsServer.Listeners owned = new EmbeddedDnsServer.Listeners(udp, tcp);
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of());
        List<EmbeddedDnsServer.Listeners> bound = listeners(server);
        bound.add(owned);

        assertThrows(CompletionException.class, server::stop);
        verify(tcp).close();
        assertEquals(List.of(owned), bound);

        when(udp.close()).thenReturn(Future.succeededFuture());
        server.stop();
        assertTrue(bound.isEmpty());
    }

    @Test
    void aFailedAdditionalCloseStillClosesThePrimaryAndOtherListeners() throws Exception {
        DatagramSocket additionalUdp = mock(DatagramSocket.class);
        NetServer additionalTcp = mock(NetServer.class);
        DatagramSocket primaryUdp = mock(DatagramSocket.class);
        NetServer primaryTcp = mock(NetServer.class);
        when(additionalUdp.close()).thenReturn(Future.failedFuture("additional close failed"));
        when(additionalTcp.close()).thenReturn(Future.succeededFuture());
        when(primaryUdp.close()).thenReturn(Future.succeededFuture());
        when(primaryTcp.close()).thenReturn(Future.succeededFuture());
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of());
        listeners(server).add(new EmbeddedDnsServer.Listeners(additionalUdp, additionalTcp));
        listeners(server).add(new EmbeddedDnsServer.Listeners(primaryUdp, primaryTcp));

        assertThrows(CompletionException.class, server::stop);
        verify(additionalUdp).close();
        verify(additionalTcp).close();
        verify(primaryUdp).close();
        verify(primaryTcp).close();
    }

    @Test
    void interruptionKeepsTheCloseHandlesAndPreservesTheInterrupt() throws Exception {
        DatagramSocket udp = mock(DatagramSocket.class);
        NetServer tcp = mock(NetServer.class);
        Promise<Void> udpClosed = Promise.promise();
        when(udp.close()).thenReturn(udpClosed.future());
        when(tcp.close()).thenReturn(Future.succeededFuture());
        EmbeddedDnsServer server = new EmbeddedDnsServer(List.of());
        EmbeddedDnsServer.Listeners owned = new EmbeddedDnsServer.Listeners(udp, tcp);
        List<EmbeddedDnsServer.Listeners> bound = listeners(server);
        bound.add(owned);

        Thread.currentThread().interrupt();
        try {
            assertTrue(assertThrows(IllegalStateException.class, server::stop)
                    .getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
            assertEquals(List.of(owned), bound);
        } finally {
            Thread.interrupted();
        }
        udpClosed.complete();
        server.stop();
        assertTrue(bound.isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static List<EmbeddedDnsServer.Listeners> listeners(EmbeddedDnsServer server) throws ReflectiveOperationException {
        Field field = EmbeddedDnsServer.class.getDeclaredField("listeners");
        field.setAccessible(true);
        return (List<EmbeddedDnsServer.Listeners>) field.get(server);
    }
}
