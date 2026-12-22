package io.floci.aws.testing;

import org.apache.tinkerpop.gremlin.driver.Cluster;
import org.junit.jupiter.api.Test;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BoundedCloseTest {

    private static final Duration SHORT = Duration.ofMillis(100);
    private static final Duration SLACK = Duration.ofSeconds(10);

    @Test
    void aCloseThatCompletesIsReportedAsClosed() {
        assertTrue(BoundedClose.await("a driver", CompletableFuture.completedFuture(null), Duration.ofSeconds(5)));
    }

    @Test
    void aCloseThatNeverCompletesIsAbandonedAfterTheLimitAndLogged() {
        AtomicBoolean closed = new AtomicBoolean(true);

        List<String> logged = logged(() -> closed.set(assertTimeoutPreemptively(SLACK,
                () -> BoundedClose.await("a hung driver", new CompletableFuture<Void>(), SHORT))));

        assertFalse(closed.get());
        assertTrue(logged.stream().anyMatch(line -> line.contains("did not close within")
                && line.contains("a hung driver")), logged.toString());
    }

    @Test
    void anInterruptedThreadAbandonsTheCloseAndKeepsItsInterrupt() {
        Thread.currentThread().interrupt();
        try {
            assertFalse(BoundedClose.await("a hung driver", new CompletableFuture<Void>(), Duration.ofSeconds(30)));
            assertTrue(Thread.currentThread().isInterrupted(), "the interrupt is passed on, not swallowed");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aCloseThatFailedRethrowsItsCause() {
        IllegalStateException failure = new IllegalStateException("the close failed");

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> BoundedClose.await(
                "a driver", CompletableFuture.failedFuture(failure), Duration.ofSeconds(5)));

        assertSame(failure, thrown);
    }

    @Test
    void aCloseThatFailedWithACheckedExceptionIsWrappedWithItsCause() {
        IOException failure = new IOException("the close failed");

        IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> BoundedClose.await(
                "a driver", CompletableFuture.failedFuture(failure), Duration.ofSeconds(5)));

        assertSame(failure, thrown.getCause());
    }

    @Test
    void aBoltDriverThatIsStillClosingIsLeftBehindWithoutItsBlockingClose() {
        List<String> calls = new CopyOnWriteArrayList<>();
        Driver hung = (Driver) Proxy.newProxyInstance(Driver.class.getClassLoader(), new Class<?>[] {Driver.class},
                (proxy, method, args) -> {
                    calls.add(method.getName());
                    if (method.getName().equals("closeAsync")) {
                        return new CompletableFuture<Void>();
                    }
                    throw new AssertionError("only closeAsync is expected of a driver that hangs, not "
                            + method.getName());
                });
        Driver bounded = BoundedClose.bounded(hung, "bolt://hung:7687", SHORT);

        List<String> logged = logged(() -> assertTimeoutPreemptively(SLACK, bounded::close));

        assertEquals(List.of("closeAsync"), calls);
        assertTrue(logged.stream().anyMatch(line -> line.contains("did not close within")
                && line.contains("bolt://hung:7687")), logged.toString());
    }

    @Test
    void aBoltDriverFromBoundedCloseIsTheRealDriverAndClosesIt() {
        Driver driver = BoundedClose.driver("bolt://localhost:1", AuthTokens.none());

        assertFalse(driver.isEncrypted());
        driver.close();

        assertThrows(IllegalStateException.class, driver::isEncrypted);
        assertThrows(IllegalStateException.class, () -> driver.session());
    }

    @Test
    void aGremlinClusterThatWasNeverUsedClosesWithinTheLimit() {
        Cluster cluster = Cluster.build("localhost").port(1).create();

        BoundedClose.close(cluster);

        assertTrue(cluster.isClosed());
    }

    private static List<String> logged(Runnable action) {
        List<String> lines = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(BoundedClose.class.getName());
        Level level = logger.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getMessage() + " " + Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            action.run();
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }
        return lines;
    }
}
