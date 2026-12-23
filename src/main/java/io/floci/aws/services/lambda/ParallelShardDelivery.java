package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Delivers the shards of a stream mapping whose {@code ParallelizationFactor} is above 1: up to that
 * many batches of a shard are with the function at once. Records of one partition key are never in two
 * of them and a later one waits for the earlier, so they stay in order.
 *
 * <p>Each poll of a shard is one round: it starts the batches and ends when all of them have ended. The
 * checkpoint passes a record only once every record before it is done. The records done ahead of it are
 * kept in memory, so they may be delivered again after a restart or once a disabled mapping is enabled.
 */
final class ParallelShardDelivery<R> {

    private static final Logger LOG = Logger.getLogger(ParallelShardDelivery.class);

    /** How far past its checkpoint a shard is read, which is also the most one Kinesis GetRecords call returns. */
    static final int MAX_WINDOW = 10_000;

    /** A shard of a mapping for the length of one poll: all that depends on the stream source. */
    interface Shard<R> {

        EventSourceMapping mapping();

        String shardId();

        /** The execution role of the function the batches go to, which Lambda sends a discarded one as. */
        String executionRole();

        String sequenceNumber(R record);

        String partitionKey(R record);

        /** The records the mapping's filter criteria let through. */
        List<R> matched(List<R> records);

        InvokeResult invoke(List<R> batch);

        /** The index of the lowest item the function reported as failed, or the size of the batch for none. */
        int lowestFailedIndex(InvokeResult result, List<R> batch);

        boolean maximumRecordAgeExceeded(List<R> batch, long now);

        StreamBatchFailures.DiscardedBatch discardedBatch(List<R> batch);

        void advanceCheckpoint(String sequenceNumber);

        boolean stillActive();

        /** Runs {@code action} under the lock a stop, a reset and a shutdown take, unless one of them came first. */
        void ifStillActive(Runnable action);
    }

    /** A batch, its failed attempts so far, and when it may be tried again. */
    private record Batch<R>(List<R> records, int attempts, long notBefore) {}

    /** What a shard remembers from one round to the next; {@code seen} counts the records already read past the checkpoint. */
    private record Progress<R>(Set<String> done, List<Batch<R>> held, int seen) {}

    /** A batch that came back: with the function's answer, or with the error that kept it from the function. */
    private record Attempt<R>(Batch<R> batch, InvokeResult result, RuntimeException error) {}

    private final ExecutorService executor;
    private final StreamBatchFailures batchFailures;
    private final LongSupplier clock;
    private final long pollIntervalMs;
    private final EventSourceMappingActivity activity;
    /** Keyed by {@code uuid:shardId}; a shard with nothing done out of order and nothing to retry has no entry. */
    private final Map<String, Progress<R>> progress = new ConcurrentHashMap<>();

    ParallelShardDelivery(ExecutorService executor, StreamBatchFailures batchFailures, LongSupplier clock,
                          long pollIntervalMs) {
        this(executor, batchFailures, clock, pollIntervalMs, new EventSourceMappingActivity());
    }

    /** {@code activity} counts the events of each mapping for the event source mapping metrics. */
    ParallelShardDelivery(ExecutorService executor, StreamBatchFailures batchFailures, LongSupplier clock,
                          long pollIntervalMs, EventSourceMappingActivity activity) {
        this.executor = executor;
        this.batchFailures = batchFailures;
        this.clock = clock;
        this.pollIntervalMs = pollIntervalMs;
        this.activity = activity;
    }

    /** Also true for a mapping set back to 1 until the records done out of order are behind the checkpoint. */
    boolean handles(EventSourceMapping esm, String shardId) {
        return factor(esm) > 1 || progress.containsKey(key(esm, shardId));
    }

    /**
     * How many records to read past the checkpoint: enough new ones for every batch on top of those already
     * seen, so a batch that keeps failing does not leave the others without work.
     */
    int window(EventSourceMapping esm, String shardId) {
        Progress<R> earlier = progress.get(key(esm, shardId));
        return Math.min(MAX_WINDOW, (earlier == null ? 0 : earlier.seen()) + factor(esm) * esm.getBatchSize());
    }

    /** Runs one round over {@code window}, the records after the shard's checkpoint. */
    void deliver(Shard<R> shard, List<R> window) {
        new Round(shard, window).run();
    }

    void forget(String uuid) {
        progress.keySet().removeIf(key -> key.startsWith(uuid + ":"));
    }

    void clear() {
        progress.clear();
    }

    private static int factor(EventSourceMapping esm) {
        return esm.getParallelizationFactor() == null ? 1 : esm.getParallelizationFactor();
    }

    private static String key(EventSourceMapping esm, String shardId) {
        return esm.getUuid() + ":" + shardId;
    }

    /** Only the poll thread changes a round; the other threads just carry batches to the function. */
    private final class Round {

        private final Shard<R> shard;
        private final EventSourceMapping esm;
        private final List<R> window;
        private final String key;
        private final Set<String> done = new HashSet<>();
        private final List<Batch<R>> held = new ArrayList<>();
        /** The index in the window of the first record the checkpoint has not passed. */
        private int next;

        Round(Shard<R> shard, List<R> window) {
            this.shard = shard;
            this.esm = shard.mapping();
            this.window = window;
            this.key = key(esm, shard.shardId());
        }

        void run() {
            Progress<R> earlier = progress.getOrDefault(key, new Progress<>(Set.of(), List.of(), 0));
            done.addAll(earlier.done());
            // A record the stream has trimmed since is not in the window any more.
            done.retainAll(sequenceNumbers(window));
            // The window starts with the records an earlier round already counted as polled.
            activity.polled(esm.getUuid(), Math.max(0, window.size() - earlier.seen()));

            List<R> open = window.stream().filter(record -> !done.contains(shard.sequenceNumber(record))).toList();
            List<R> matched = shard.matched(open);
            activity.filteredOut(esm.getUuid(), open.size() - matched.size());
            Set<String> deliverable = sequenceNumbers(matched);
            finish(open.stream().filter(record -> !deliverable.contains(shard.sequenceNumber(record))).toList());

            List<Batch<R>> due = batches(earlier.held(), matched, deliverable);
            CompletionService<Attempt<R>> attempts = new ExecutorCompletionService<>(executor);
            for (Batch<R> batch : due) {
                attempts.submit(() -> attempt(batch));
            }
            // Waits for every batch, whatever became of the others: the next poll must not deliver a record that is
            // still with the function.
            for (int i = 0; i < due.size(); i++) {
                try {
                    settle(attempts.take().get());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted while the function had its batches", e);
                } catch (ExecutionException | RuntimeException e) {
                    LOG.warnv("ESM {0}: a batch of shard {1} will be delivered again: {2}",
                            esm.getUuid(), shard.shardId(), e.getMessage());
                }
            }
            shard.ifStillActive(() -> {
                if (done.isEmpty() && held.isEmpty()) {
                    progress.remove(key);
                } else {
                    progress.put(key, new Progress<>(done, held, window.size() - next));
                }
            });
        }

        /**
         * The batches to start now: the held ones whose backoff is over, then new ones for the slots no held
         * batch takes. A key stays with its batch, a new key joins the smallest batch, and a record waits for a
         * later round when its batch is full or its key is in a held one.
         */
        private List<Batch<R>> batches(List<Batch<R>> earlier, List<R> matched, Set<String> deliverable) {
            int slots = factor(esm);
            long now = clock.getAsLong();
            List<Batch<R>> due = new ArrayList<>();
            Set<String> taken = new HashSet<>();
            Set<String> waitingKeys = new HashSet<>();
            for (Batch<R> batch : earlier) {
                List<R> records = batch.records().stream()
                        .filter(record -> deliverable.contains(shard.sequenceNumber(record))).toList();
                if (records.isEmpty()) {
                    continue;
                }
                taken.addAll(sequenceNumbers(records));
                records.forEach(record -> waitingKeys.add(shard.partitionKey(record)));
                (now >= batch.notBefore() && due.size() < slots ? due : held)
                        .add(new Batch<>(records, batch.attempts(), batch.notBefore()));
            }

            int free = slots - due.size() - held.size();
            List<List<R>> fresh = new ArrayList<>();
            Map<String, List<R>> batchOfKey = new HashMap<>();
            for (R record : matched) {
                String partitionKey = shard.partitionKey(record);
                if (taken.contains(shard.sequenceNumber(record)) || waitingKeys.contains(partitionKey)) {
                    continue;
                }
                List<R> batch = batchOfKey.get(partitionKey);
                if (batch == null && fresh.size() < free) {
                    batch = new ArrayList<>();
                    fresh.add(batch);
                } else if (batch == null) {
                    batch = fresh.stream().min(Comparator.comparingInt(List::size)).orElse(null);
                }
                if (batch == null || batch.size() >= esm.getBatchSize()) {
                    waitingKeys.add(partitionKey);
                    continue;
                }
                batch.add(record);
                batchOfKey.put(partitionKey, batch);
            }
            fresh.forEach(records -> due.add(new Batch<>(List.copyOf(records), 0, 0)));
            return due;
        }

        private Attempt<R> attempt(Batch<R> batch) {
            try {
                return new Attempt<>(batch, shard.invoke(batch.records()), null);
            } catch (RuntimeException e) {
                return new Attempt<>(batch, null, e);
            }
        }

        private void settle(Attempt<R> attempt) {
            Batch<R> batch = attempt.batch();
            List<R> records = batch.records();
            InvokeResult result = attempt.result();
            if (result == null) {
                notInvoked(batch, attempt.error());
                return;
            }
            int lowestFailed = result.getFunctionError() == null ? shard.lowestFailedIndex(result, records) : 0;
            if (result.getFunctionError() == null) {
                activity.failedInvoke(esm.getUuid(), records.size() - lowestFailed);
            }
            finish(records.subList(0, lowestFailed));
            // A failure is counted, and may discard the batch, only for a mapping that is still polled.
            if (lowestFailed == records.size() || !shard.stillActive()) {
                return;
            }
            List<R> failed = List.copyOf(records.subList(lowestFailed, records.size()));
            // As when the checkpoint moves up to the lowest failed record: the attempts count again from there.
            int invokeCount = lowestFailed > 0 ? 1 : batch.attempts() + 1;
            long now = clock.getAsLong();
            if (shard.maximumRecordAgeExceeded(failed, now)) {
                discard(failed, result, invokeCount, StreamBatchFailures.MAXIMUM_RECORD_AGE_EXCEEDED);
            } else if (StreamBatchFailures.splitsOnFunctionError(esm, result, failed.size())) {
                int half = StreamBatchFailures.splitBatchSize(failed.size());
                held.add(new Batch<>(List.copyOf(failed.subList(0, half)), batch.attempts(), 0));
                LOG.infov("ESM {0}: function error on {1} record(s) of shard {2}, bisecting to {3}",
                        esm.getUuid(), failed.size(), shard.shardId(), half);
            } else if (StreamBatchFailures.retryAttemptsExhausted(esm, invokeCount)) {
                discard(failed, result, invokeCount, StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);
            } else {
                long backoffMs = StreamBatchFailures.retryBackoffMs(pollIntervalMs, invokeCount);
                held.add(new Batch<>(failed, invokeCount, now + backoffMs));
                LOG.warnv("ESM {0}: invocation {1} failed [{2}], retrying {3} record(s) of shard {4} in {5,number,#} ms",
                        esm.getUuid(), invokeCount,
                        result.getFunctionError() != null ? result.getFunctionError() : "batchItemFailures",
                        failed.size(), shard.shardId(), backoffMs);
            }
        }

        /** The function never had the batch, so no attempt is used; a throttled one is given up past its record age. */
        private void notInvoked(Batch<R> batch, RuntimeException error) {
            boolean throttled = error instanceof AwsException e && "TooManyRequestsException".equals(e.getErrorCode());
            if (throttled && shard.stillActive()
                    && shard.maximumRecordAgeExceeded(batch.records(), clock.getAsLong())) {
                discard(batch.records(), new InvokeResult(429, null, null, null, null), batch.attempts(),
                        StreamBatchFailures.MAXIMUM_RECORD_AGE_EXCEEDED);
                return;
            }
            held.add(batch);
            LOG.infov("ESM {0}: {1} record(s) of shard {2} were not delivered and will be tried again: {3}",
                    esm.getUuid(), batch.records().size(), shard.shardId(), error.getMessage());
        }

        private void discard(List<R> records, InvokeResult result, int invokeCount, String condition) {
            LOG.warnv("ESM {0}: {1} after {2} invocation(s), discarding {3} record(s) of shard {4}",
                    esm.getUuid(), condition, invokeCount, records.size(), shard.shardId());
            boolean delivered = batchFailures.sendToOnFailureDestination(esm, shard.executionRole(),
                    shard.discardedBatch(records), result, invokeCount, condition);
            if (delivered) {
                activity.onFailureDestinationDelivered(esm.getUuid(), records.size());
            } else {
                activity.dropped(esm.getUuid(), records.size());
            }
            shard.ifStillActive(() -> finish(records));
        }

        /** Marks records done, and moves the checkpoint over the unbroken run of done records it stands before. */
        private void finish(List<R> records) {
            done.addAll(sequenceNumbers(records));
            int end = next;
            while (end < window.size() && done.contains(shard.sequenceNumber(window.get(end)))) {
                end++;
            }
            if (end == next) {
                return;
            }
            shard.advanceCheckpoint(shard.sequenceNumber(window.get(end - 1)));
            done.removeAll(sequenceNumbers(window.subList(next, end)));
            next = end;
        }

        private Set<String> sequenceNumbers(List<R> records) {
            return records.stream().map(shard::sequenceNumber).collect(Collectors.toSet());
        }
    }
}
