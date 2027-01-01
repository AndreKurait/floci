package io.floci.aws.testing;

import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VertxFuturesTest {

    @Test
    void aSucceededFutureGivesItsResult() throws Exception {
        assertEquals("done", VertxFutures.await(Future.succeededFuture("done")));
    }

    @Test
    void aFailedFutureThrowsAnExecutionExceptionWithItsFailureAsTheCause() {
        IllegalStateException failure = new IllegalStateException("refused");

        ExecutionException thrown = assertThrows(ExecutionException.class,
                () -> VertxFutures.await(Future.failedFuture(failure)));

        assertSame(failure, thrown.getCause());
    }

    @Test
    void aFutureStillPendingWhenTheWaitEndsThrowsATimeoutException() {
        Promise<String> never = Promise.promise();

        assertThrows(TimeoutException.class, () -> VertxFutures.await(never.future(), Duration.ofMillis(20)));
    }

    // Catches: a Vert.x closed under a blocking task, which is interrupted and whose result has no event loop left.
    @Test
    void aCloseLetsABlockingTaskUnderWayEnd() throws Exception {
        Vertx vertx = Vertx.vertx();
        CountDownLatch running = new CountDownLatch(1);
        Future<String> task = vertx.executeBlocking(() -> {
            running.countDown();
            Thread.sleep(100);
            return "done";
        }, false);
        running.await();

        VertxFutures.close(vertx);

        assertEquals("done", task.result());
    }
}
