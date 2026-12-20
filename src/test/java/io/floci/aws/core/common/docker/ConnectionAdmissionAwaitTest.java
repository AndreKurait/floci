package io.floci.aws.core.common.docker;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.Isolated;

import java.net.InetAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A connection whose admission waits for an event ({@link ConnectionAdmission.Verdict#AWAIT}) holds no thread and none
 * of the slots the listeners' reads of Docker share: any number may wait, and a read of Docker meanwhile still gets
 * one. Isolated: the Docker reads' slots are counted for the whole process.
 */
@Isolated
class ConnectionAdmissionAwaitTest {

    private Vertx vertx;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @Test
    @Timeout(20)
    void moreConnectionsThanTheDockerReadsCanHoldWaitForAnEventAndAreAdmittedWhenItComes() throws Exception {
        int connections = ConnectionAdmission.Log.MAX_WAITING + 36;
        CompletableFuture<Boolean> event = new CompletableFuture<>();
        AtomicInteger asked = new AtomicInteger();
        ConnectionAdmission pinned = new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return event.isDone() ? Verdict.ADMIT : Verdict.AWAIT;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return event.isDone();
            }

            @Override
            public CompletionStage<Boolean> awaitVerdict(InetAddress local, InetAddress peer) {
                asked.incrementAndGet();
                return event;
            }
        };
        CountDownLatch admitted = new CountDownLatch(connections);
        AtomicInteger refused = new AtomicInteger();
        Handler<Integer> handler = ConnectionAdmission.<Integer>connections(vertx, pinned, connection -> admitted.countDown(),
                connection -> SocketAddress.inetSocketAddress(9000, "127.0.0.1"),
                connection -> SocketAddress.inetSocketAddress(40000 + connection, "172.17.0.2"),
                connection -> refused.incrementAndGet());

        for (int connection = 0; connection < connections; connection++) {
            int id = connection;
            vertx.runOnContext(ignored -> handler.handle(id));
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (asked.get() < connections && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(connections, asked.get(), "every connection waits for the event");
        assertEquals(0, ConnectionAdmission.Log.WAITING.get(), "a connection waiting for an event took a Docker read's slot");

        // A read of Docker meanwhile still gets its slot and goes on.
        CountDownLatch read = new CountDownLatch(1);
        ConnectionAdmission docker = new ConnectionAdmission() {
            @Override
            public Verdict verdict(InetAddress local, InetAddress peer) {
                return Verdict.READ_DOCKER;
            }

            @Override
            public boolean admits(InetAddress local, InetAddress peer) {
                return true;
            }
        };
        Handler<Integer> reading = ConnectionAdmission.<Integer>connections(vertx, docker, connection -> read.countDown(),
                connection -> SocketAddress.inetSocketAddress(9000, "127.0.0.1"),
                connection -> SocketAddress.inetSocketAddress(50000, "172.17.0.9"),
                connection -> refused.incrementAndGet());
        vertx.runOnContext(ignored -> reading.handle(0));
        assertTrue(read.await(5, TimeUnit.SECONDS), "a read of Docker was refused while connections waited for an event");

        event.complete(true);
        assertTrue(admitted.await(5, TimeUnit.SECONDS), "connections waiting for the event were not all admitted");
        assertEquals(0, refused.get());
    }
}
