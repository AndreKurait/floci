package io.floci.aws.services.stepfunctions;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeoutException;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/** Runs Map iterations with a bounded in-flight window while preserving input order. */
final class MapIterationScheduler {

    private MapIterationScheduler() {
    }

    /**
     * @param deadlineNanos a {@link System#nanoTime()} reading the iterations must all finish
     *                      before, or {@link Long#MAX_VALUE} for no deadline. Reaching it throws
     *                      {@link TimeoutException}, leaving the caller to say what the expiry
     *                      means for the state it belongs to.
     */
    static <T> List<T> execute(int itemCount, int maxConcurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos)
            throws Exception {
        return execute(itemCount, maxConcurrency, taskFactory, deadlineNanos, index -> { });
    }

    /**
     * @param cutting called with the index of every iteration still in flight when another one
     *                fails, the deadline passes or the caller is interrupted, in start order and
     *                before any of them is cancelled, so the caller can read the state each is in
     *                while it is still running, and keep what its cancellation does out of the history.
     */
    static <T> List<T> execute(int itemCount, int maxConcurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos,
                               IntConsumer cutting)
            throws Exception {
        return execute(itemCount, maxConcurrency, taskFactory, deadlineNanos, cutting, System::nanoTime);
    }

    static <T> List<T> execute(int itemCount, int maxConcurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos,
                               IntConsumer cutting, LongSupplier nanoTime)
            throws Exception {
        return execute(itemCount, maxConcurrency, taskFactory, deadlineNanos, cutting, nanoTime,
                BoundedWaits.BLOCKING);
    }

    /**
     * @param nanoTime the clock {@code deadlineNanos} is a reading of
     * @param waits    how the wait for the next finished iteration is bounded by that deadline
     */
    static <T> List<T> execute(int itemCount, int maxConcurrency,
                               IntFunction<Callable<T>> taskFactory, long deadlineNanos,
                               IntConsumer cutting, LongSupplier nanoTime, BoundedWaits waits)
            throws Exception {
        if (itemCount < 0) {
            throw new IllegalArgumentException("itemCount must not be negative");
        }
        if (maxConcurrency < 1) {
            throw new IllegalArgumentException("maxConcurrency must be at least 1");
        }
        if (itemCount == 0) {
            return List.of();
        }
        if (nanoTime.getAsLong() >= deadlineNanos) {
            throw new TimeoutException();
        }

        int inFlightLimit = Math.min(itemCount, maxConcurrency);
        List<T> results = new ArrayList<>(Collections.nCopies(itemCount, null));
        ExecutorService executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("sfn-map-", 0).factory());
        BlockingQueue<Future<IndexedResult<T>>> finished = new LinkedBlockingQueue<>();
        CompletionService<IndexedResult<T>> completions = new ExecutorCompletionService<>(executor, finished);
        Map<Future<IndexedResult<T>>, Integer> inFlight = new LinkedHashMap<>();
        int nextIndex = 0;
        int completed = 0;

        try {
            while (nextIndex < inFlightLimit) {
                inFlight.put(submit(completions, taskFactory, nextIndex), nextIndex);
                nextIndex++;
            }
            while (completed < itemCount) {
                Future<IndexedResult<T>> future = waits.poll(finished, deadlineNanos - nanoTime.getAsLong());
                if (future == null) {
                    cut(inFlight, cutting);
                    throw new TimeoutException();
                }
                inFlight.remove(future);
                IndexedResult<T> result = future.get();
                results.set(result.index(), result.value());
                completed++;
                if (nextIndex < itemCount) {
                    inFlight.put(submit(completions, taskFactory, nextIndex), nextIndex);
                    nextIndex++;
                }
            }
            return results;
        } catch (ExecutionException e) {
            cut(inFlight, cutting);
            Throwable cause = e.getCause();
            if (cause instanceof Exception exception) {
                throw exception;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new RuntimeException(cause);
        } catch (InterruptedException e) {
            cut(inFlight, cutting);
            Thread.currentThread().interrupt();
            throw e;
        } finally {
            cancel(inFlight.keySet());
            executor.shutdownNow();
        }
    }

    private static <T> Future<IndexedResult<T>> submit(
            CompletionService<IndexedResult<T>> completions,
            IntFunction<Callable<T>> taskFactory, int index) {
        return completions.submit(() -> new IndexedResult<>(index, taskFactory.apply(index).call()));
    }

    private static void cut(Map<? extends Future<?>, Integer> inFlight, IntConsumer cutting) {
        inFlight.values().forEach(cutting::accept);
        cancel(inFlight.keySet());
    }

    private static void cancel(Collection<? extends Future<?>> futures) {
        futures.forEach(future -> future.cancel(true));
    }

    private record IndexedResult<T>(int index, T value) {
    }
}
