package io.floci.aws.testing;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.internal.VertxInternal;

import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Waits on the test's thread for a Vert.x {@link Future}. A future that failed throws an
 * {@link ExecutionException} with the failure as its cause, and one still pending when the wait ends a
 * {@link TimeoutException}.
 */
public final class VertxFutures {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    private VertxFutures() {
    }

    /** Waits ten seconds. */
    public static <T> T await(Future<T> future) throws InterruptedException, ExecutionException, TimeoutException {
        return await(future, DEFAULT_TIMEOUT);
    }

    public static <T> T await(Future<T> future, Duration timeout)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.toCompletionStage().toCompletableFuture().get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    /**
     * Closes {@code vertx} once its blocking tasks have ended, for which it waits ten seconds. A task that runs beyond
     * the close fails on its worker thread with "event executor terminated", an error that an {@code await()} of any
     * class in the same JVM takes for its own.
     */
    public static void close(Vertx vertx) throws InterruptedException, ExecutionException, TimeoutException {
        ExecutorService workers = ((VertxInternal) vertx).workerPool().executor();
        workers.shutdown();
        boolean ended = workers.awaitTermination(DEFAULT_TIMEOUT.toNanos(), TimeUnit.NANOSECONDS);
        await(vertx.close());
        if (!ended) {
            throw new TimeoutException("A blocking task had not ended when its Vert.x was closed");
        }
    }
}
