package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.launcher.HostStartFailure;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvokeResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class ParallelShardDeliveryTest {

    private static final long POLL_INTERVAL_MS = 1_000;
    private static final String SHARD_ID = "shard-0";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/failing-function";

    /** A record written as {@code a1}: its partition key, then its number. Its position in the stream is its sequence number. */
    private record Rec(int position, String name) {

        String key() {
            return name.substring(0, 1);
        }
    }

    private final PollExecutor executor = PollExecutor.onThreads();
    private final AtomicLong clock = new AtomicLong(1_000_000);
    private final StreamBatchFailures batchFailures = mock(StreamBatchFailures.class);
    private final ParallelShardDelivery<Rec> delivery =
            new ParallelShardDelivery<>(executor, batchFailures, clock::get, POLL_INTERVAL_MS);

    private final List<Rec> stream = new ArrayList<>();
    private final List<List<String>> batches = new CopyOnWriteArrayList<>();
    private final EventSourceMapping esm = new EventSourceMapping();
    private Function<List<String>, InvokeResult> function = batch -> new InvokeResult();
    private volatile boolean active = true;
    private Set<String> filteredOut = Set.of();
    private long maximumRecordAgeMs = Long.MAX_VALUE;
    /** How many records of the stream the checkpoint has passed. */
    private int checkpoint;

    @BeforeEach
    void setUp() {
        esm.setUuid("esm");
        mapping(2, 10);
    }

    @AfterEach
    void stopThreads() {
        executor.shutdownNow();
    }

    private void mapping(int parallelizationFactor, int batchSize) {
        esm.setParallelizationFactor(parallelizationFactor);
        esm.setBatchSize(batchSize);
    }

    private void write(String... names) {
        for (String name : names) {
            stream.add(new Rec(stream.size(), name));
        }
    }

    private void poll() {
        int end = Math.min(stream.size(), checkpoint + delivery.window(esm, SHARD_ID));
        if (checkpoint < end) {
            delivery.deliver(new TestShard(), List.copyOf(stream.subList(checkpoint, end)));
        }
    }

    private void pollAfterBackoff() {
        clock.addAndGet(StreamBatchFailures.MAX_RETRY_BACKOFF_MS);
        poll();
    }

    /** The batches of the rounds since the last call, sorted, since those of one round run in any order. */
    private List<List<String>> delivered() {
        List<List<String>> sorted = batches.stream().sorted((a, b) -> a.toString().compareTo(b.toString())).toList();
        batches.clear();
        return sorted;
    }

    private static InvokeResult functionError() {
        return new InvokeResult(200, "Unhandled", new byte[0], null, "req-1");
    }

    private static InvokeResult failedFrom(String name) {
        return new InvokeResult(200, null, name.getBytes(StandardCharsets.UTF_8), null, "req-1");
    }

    private void failBatchesWith(String name) {
        function = batch -> batch.contains(name) ? functionError() : new InvokeResult();
    }

    private final class TestShard implements ParallelShardDelivery.Shard<Rec> {

        @Override
        public EventSourceMapping mapping() {
            return esm;
        }

        @Override
        public String shardId() {
            return SHARD_ID;
        }

        @Override
        public String executionRole() {
            return ROLE_ARN;
        }

        @Override
        public String sequenceNumber(Rec record) {
            return String.valueOf(record.position());
        }

        @Override
        public String partitionKey(Rec record) {
            return record.key();
        }

        @Override
        public List<Rec> matched(List<Rec> records) {
            return records.stream().filter(record -> !filteredOut.contains(record.name())).toList();
        }

        @Override
        public InvokeResult invoke(List<Rec> batch) {
            List<String> names = batch.stream().map(Rec::name).toList();
            batches.add(names);
            return function.apply(names);
        }

        @Override
        public int lowestFailedIndex(InvokeResult result, List<Rec> batch) {
            if (result.getPayload() == null) {
                return batch.size();
            }
            String name = new String(result.getPayload(), StandardCharsets.UTF_8);
            return batch.stream().map(Rec::name).toList().indexOf(name);
        }

        @Override
        public boolean maximumRecordAgeExceeded(List<Rec> batch, long now) {
            return now >= maximumRecordAgeMs;
        }

        @Override
        public StreamBatchFailures.DiscardedBatch discardedBatch(List<Rec> batch) {
            return new StreamBatchFailures.DiscardedBatch("TestBatchInfo", SHARD_ID, batch.get(0).name(),
                    batch.get(batch.size() - 1).name(), "", "", batch.size(), "arn", () -> "");
        }

        @Override
        public void advanceCheckpoint(String sequenceNumber) {
            checkpoint = Integer.parseInt(sequenceNumber) + 1;
        }

        @Override
        public boolean stillActive() {
            return active;
        }

        @Override
        public void ifStillActive(Runnable action) {
            if (active) {
                action.run();
            }
        }
    }

    @Test
    void asManyBatchesAsTheFactorAreWithTheFunctionAtOnce() {
        mapping(3, 10);
        write("a1", "b1", "c1", "a2", "b2", "c2");
        CyclicBarrier allThree = new CyclicBarrier(3);
        function = batch -> {
            try {
                allThree.await(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException("the other batches did not come", e);
            }
            return new InvokeResult();
        };

        poll();

        assertEquals(List.of(List.of("a1", "a2"), List.of("b1", "b2"), List.of("c1", "c2")), delivered());
        assertEquals(6, checkpoint);
    }

    @Test
    void neverMoreBatchesThanTheFactorAreStarted() {
        write("a1", "b1", "c1", "d1", "e1");

        poll();

        assertEquals(List.of(List.of("a1", "c1", "e1"), List.of("b1", "d1")), delivered());
        assertEquals(5, checkpoint);
    }

    @Test
    void aRecordThatDoesNotFitTheBatchOfItsKeyWaitsForTheNextPoll() {
        mapping(2, 2);
        write("a1", "a2", "a3", "b1");

        poll();
        assertEquals(List.of(List.of("a1", "a2"), List.of("b1")), delivered());
        assertEquals(2, checkpoint, "a3 is not delivered yet, so the checkpoint may not pass it for b1");

        poll();
        assertEquals(List.of(List.of("a3")), delivered(), "b1 was done and must not be delivered again");
        assertEquals(4, checkpoint);
    }

    @Test
    void theCheckpointWaitsForTheFailedBatchAndOnlyThatOneIsRetried() {
        write("a1", "b1", "a2", "b2");
        failBatchesWith("a1");

        poll();
        assertEquals(List.of(List.of("a1", "a2"), List.of("b1", "b2")), delivered());
        assertEquals(0, checkpoint);

        write("a3", "b3");
        poll();
        assertEquals(List.of(List.of("b3")), delivered(), "a3 waits for a1, whose backoff is not over");
        assertEquals(0, checkpoint);

        function = batch -> new InvokeResult();
        pollAfterBackoff();
        assertEquals(List.of(List.of("a1", "a2")), delivered(), "the batch is retried as it was");
        assertEquals(4, checkpoint);

        poll();
        assertEquals(List.of(List.of("a3")), delivered());
        assertEquals(6, checkpoint);
    }

    @Test
    void aBatchThatKeepsFailingDoesNotLeaveTheOthersWithoutWork() {
        mapping(2, 1);
        failBatchesWith("a1");
        for (int i = 1; i <= 20; i++) {
            write("a" + i, "b" + i);
        }

        for (int i = 0; i < 20; i++) {
            poll();
        }

        assertEquals(20, delivered().stream().filter(batch -> batch.get(0).startsWith("b")).count());
        assertEquals(0, checkpoint);
    }

    @Test
    void aReportedItemFailureRetriesFromThatRecordWithFreshAttempts() {
        esm.setMaximumRetryAttempts(1);
        write("a1", "a2", "a3");
        function = batch -> failedFrom("a2");

        poll();
        assertEquals(1, checkpoint);
        assertEquals(List.of(List.of("a1", "a2", "a3")), delivered());

        pollAfterBackoff();
        assertEquals(List.of(List.of("a2", "a3")), delivered());
        assertEquals(3, checkpoint, "one retry was allowed, so the second failure from a2 on discards the rest");
        verify(batchFailures).sendToOnFailureDestination(eq(esm), eq(ROLE_ARN),
                argThat(batch -> batch.batchSize() == 2), any(), eq(2), eq(StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));
    }

    @Test
    void aFunctionErrorSplitsTheBatchDownToTheRecordThatFails() {
        esm.setBisectBatchOnFunctionError(true);
        esm.setMaximumRetryAttempts(0);
        write("a1", "a2", "a3", "a4");
        failBatchesWith("a3");

        while (checkpoint < 4 && batches.size() < 20) {
            poll();
        }

        assertEquals(List.of(List.of("a1", "a2", "a3", "a4"), List.of("a1", "a2"), List.of("a3", "a4"), List.of("a3"),
                List.of("a4")), batches);
        verify(batchFailures).sendToOnFailureDestination(eq(esm), eq(ROLE_ARN),
                argThat(batch -> batch.batchSize() == 1), any(), eq(1), eq(StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED));
    }

    static List<AwsException> refusalsBeforeTheFunctionRuns() {
        return List.of(new AwsException("TooManyRequestsException", "Rate Exceeded.", 429),
                new HostStartFailure("Docker is not reachable"));
    }

    @ParameterizedTest
    @MethodSource("refusalsBeforeTheFunctionRuns")
    void aBatchTheFunctionNeverHadUsesNoAttemptAndIsGivenUpPastItsRecordAge(AwsException refusal) {
        esm.setMaximumRetryAttempts(0);
        write("a1", "b1");
        function = batch -> {
            if (batch.contains("a1")) {
                throw refusal;
            }
            return new InvokeResult();
        };

        poll();
        poll();
        assertEquals(List.of(List.of("a1"), List.of("a1"), List.of("b1")), delivered());
        assertEquals(0, checkpoint);

        maximumRecordAgeMs = clock.get();
        poll();
        assertEquals(2, checkpoint);
        verify(batchFailures).sendToOnFailureDestination(eq(esm), eq(ROLE_ARN), any(),
                argThat(result -> result.getStatusCode() == refusal.getHttpStatus()), eq(0), eq(StreamBatchFailures.MAXIMUM_RECORD_AGE_EXCEEDED));
    }

    @Test
    void anErrorOnTheWayToTheFunctionLeavesTheOtherBatchesDone() {
        write("a1", "b1");
        function = batch -> {
            if (batch.contains("a1")) {
                throw new IllegalStateException("no container");
            }
            return new InvokeResult();
        };

        poll();
        assertEquals(0, checkpoint);
        delivered();

        function = batch -> new InvokeResult();
        poll();
        assertEquals(List.of(List.of("a1")), delivered());
        assertEquals(2, checkpoint);
    }

    @Test
    void aFilteredOutRecordIsPassedWithoutADelivery() {
        write("a1", "b1", "a2");
        filteredOut = Set.of("a1", "b1");
        failBatchesWith("a2");

        poll();

        assertEquals(List.of(List.of("a2")), delivered());
        assertEquals(2, checkpoint);
    }

    @Test
    void aFailureOfAMappingStoppedMeanwhileIsNeitherCountedNorDiscarded() {
        esm.setMaximumRetryAttempts(0);
        write("a1");
        function = batch -> {
            active = false;
            return functionError();
        };

        poll();

        assertEquals(0, checkpoint);
        verify(batchFailures, never()).sendToOnFailureDestination(any(), any(), any(), any(), anyInt(), anyString());
    }

    @Test
    void aMappingSetBackToOneFinishesWhatIsDoneOutOfOrderFirst() {
        write("a1", "b1");
        failBatchesWith("a1");
        poll();
        delivered();

        esm.setParallelizationFactor(1);
        assertTrue(delivery.handles(esm, SHARD_ID), "b1 is done past the checkpoint and would be delivered again");
        function = batch -> new InvokeResult();
        pollAfterBackoff();

        assertEquals(List.of(List.of("a1")), delivered());
        assertEquals(2, checkpoint);
        assertFalse(delivery.handles(esm, SHARD_ID));
    }

    /**
     * Random failures of every kind: whatever happens, a record is delivered only when all earlier ones of its key
     * are done, and the checkpoint passes only done records.
     */
    @ParameterizedTest
    @ValueSource(longs = {1, 2, 3, 4, 5, 6, 7, 8})
    void eachKeyStaysInOrderAndNothingIsLostWhateverFails(long seed) {
        Random random = new Random(seed);
        mapping(1 + random.nextInt(10), 1 + random.nextInt(6));
        esm.setBisectBatchOnFunctionError(random.nextBoolean());
        for (int i = 0; i < 300; i++) {
            write((char) ('a' + random.nextInt(8)) + String.valueOf(i));
        }
        Set<String> succeeded = ConcurrentHashMap.newKeySet();
        Set<String> keysWithTheFunction = ConcurrentHashMap.newKeySet();
        List<String> wrong = new CopyOnWriteArrayList<>();
        AtomicInteger atOnce = new AtomicInteger();
        function = batch -> {
            if (atOnce.incrementAndGet() > esm.getParallelizationFactor()) {
                wrong.add("more batches than the factor");
            }
            Set<String> keys = ConcurrentHashMap.newKeySet();
            batch.forEach(name -> keys.add(name.substring(0, 1)));
            keys.stream().filter(key -> !keysWithTheFunction.add(key)).forEach(key -> wrong.add(key + " in two batches"));
            for (String name : batch) {
                stream.subList(0, position(name)).stream()
                        .filter(earlier -> earlier.key().equals(name.substring(0, 1)))
                        .filter(earlier -> !succeeded.contains(earlier.name()) && !batch.contains(earlier.name()))
                        .forEach(earlier -> wrong.add(name + " came before " + earlier.name() + " was done"));
                if (succeeded.contains(name)) {
                    wrong.add(name + " was delivered again");
                }
            }
            int outcome;
            synchronized (random) {
                outcome = random.nextInt(10);
            }
            keysWithTheFunction.removeAll(keys);
            atOnce.decrementAndGet();
            if (outcome == 0) {
                return functionError();
            }
            if (outcome == 1) {
                throw new AwsException("TooManyRequestsException", "Rate Exceeded.", 429);
            }
            if (outcome == 2) {
                throw new IllegalStateException("no container");
            }
            int failed = outcome == 3 ? batch.size() / 2 : batch.size();
            succeeded.addAll(batch.subList(0, failed));
            return failed == batch.size() ? new InvokeResult() : failedFrom(batch.get(failed));
        };

        for (int polls = 0; checkpoint < stream.size() && polls < 5_000; polls++) {
            if (polls % 3 == 0) {
                poll();
            } else {
                pollAfterBackoff();
            }
            assertTrue(stream.subList(0, checkpoint).stream().allMatch(record -> succeeded.contains(record.name())),
                    "the checkpoint passed a record that is not done");
        }

        assertEquals(List.of(), wrong);
        assertEquals(stream.size(), checkpoint);
        assertFalse(delivery.handles(oneAtATime(), SHARD_ID), "nothing is left to remember");
    }

    private EventSourceMapping oneAtATime() {
        esm.setParallelizationFactor(1);
        return esm;
    }

    private int position(String name) {
        return Integer.parseInt(name.substring(1));
    }
}
