package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kinesis.KinesisKeyAuthorizer;
import io.floci.aws.services.kinesis.KinesisResourceType;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisRecord;
import io.floci.aws.services.kinesis.model.KinesisShard;
import io.floci.aws.services.kinesis.model.KinesisStream;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.EventSourceMapping.ShardWindow;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.pipes.PipesFilterMatcher;
import io.floci.core.lifecycle.Resettable;
import io.vertx.core.Vertx;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

@ApplicationScoped
public class KinesisEventSourcePoller implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(KinesisEventSourcePoller.class);
    private static final String BATCH_INFO_NAME = "KinesisBatchInfo";
    private static final String STREAM = KinesisResourceType.STREAM.stem();

    private final Vertx vertx;
    private final KinesisService kinesisService;
    private final LambdaExecutorService executorService;
    private final LambdaTargetResolver targetResolver;
    private final EsmStore esmStore;
    private final long pollIntervalMs;
    private final ObjectMapper objectMapper;
    private final PipesFilterMatcher filterMatcher;
    private final StreamBatchFailures batchFailures;
    private final KinesisKeyAuthorizer keyAuthorizer;
    private final EventSourceReadAccess readAccess;
    private final LongSupplier clock;
    private final ConcurrentHashMap<String, Long> timerIds = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, Boolean> activePolls = new ConcurrentHashMap<>();
    /** Keyed by {@link StreamBatchFailures#batchStateKey}. */
    private final ConcurrentHashMap<String, Integer> retryCounts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> retryNotBefore = new ConcurrentHashMap<>();
    /** The batch size a split batch is refetched at, keyed like {@link #retryCounts}. */
    private final ConcurrentHashMap<String, Integer> bisectLimits = new ConcurrentHashMap<>();
    /** Set during a reset and after shutdown: a failed invoke then counts for nothing. */
    private volatile boolean quiesced;
    /** Mappings stopped since their last start; a delete stops the mapping before the store forgets it. */
    final Set<String> stopped = ConcurrentHashMap.newKeySet();
    private final ExecutorService pollExecutor;
    private final ParallelShardDelivery<KinesisRecord> parallelDelivery;
    private final EventSourceMappingActivity activity;

    @Inject
    public KinesisEventSourcePoller(Vertx vertx, KinesisService kinesisService,
                                     LambdaExecutorService executorService,
                                     LambdaTargetResolver targetResolver,
                                     EsmStore esmStore, EmulatorConfig config,
                                     ObjectMapper objectMapper,
                                     PipesFilterMatcher filterMatcher,
                                     StreamBatchFailures batchFailures,
                                     KinesisKeyAuthorizer keyAuthorizer,
                                     EventSourceReadAccess readAccess,
                                     EventSourceMappingActivity activity) {
        this(vertx, kinesisService, executorService, targetResolver, esmStore, config, objectMapper,
                filterMatcher, batchFailures, keyAuthorizer, readAccess, System::currentTimeMillis, newPollExecutor(),
                activity);
    }

    KinesisEventSourcePoller(Vertx vertx, KinesisService kinesisService,
                             LambdaExecutorService executorService,
                             LambdaTargetResolver targetResolver,
                             EsmStore esmStore, EmulatorConfig config,
                             ObjectMapper objectMapper,
                             PipesFilterMatcher filterMatcher,
                             StreamBatchFailures batchFailures,
                             KinesisKeyAuthorizer keyAuthorizer,
                             EventSourceReadAccess readAccess,
                             LongSupplier clock) {
        this(vertx, kinesisService, executorService, targetResolver, esmStore, config, objectMapper,
                filterMatcher, batchFailures, keyAuthorizer, readAccess, clock, newPollExecutor());
    }

    /** Test seam: {@code pollExecutor} runs the polls, so a test can wait for them or run them inline. */
    KinesisEventSourcePoller(Vertx vertx, KinesisService kinesisService,
                             LambdaExecutorService executorService,
                             LambdaTargetResolver targetResolver,
                             EsmStore esmStore, EmulatorConfig config,
                             ObjectMapper objectMapper,
                             PipesFilterMatcher filterMatcher,
                             StreamBatchFailures batchFailures,
                             KinesisKeyAuthorizer keyAuthorizer,
                             EventSourceReadAccess readAccess,
                             LongSupplier clock,
                             ExecutorService pollExecutor) {
        this(vertx, kinesisService, executorService, targetResolver, esmStore, config, objectMapper,
                filterMatcher, batchFailures, keyAuthorizer, readAccess, clock, pollExecutor,
                new EventSourceMappingActivity());
    }

    /** Test seam: {@code activity} counts the events of each mapping for the event source mapping metrics. */
    KinesisEventSourcePoller(Vertx vertx, KinesisService kinesisService,
                             LambdaExecutorService executorService,
                             LambdaTargetResolver targetResolver,
                             EsmStore esmStore, EmulatorConfig config,
                             ObjectMapper objectMapper,
                             PipesFilterMatcher filterMatcher,
                             StreamBatchFailures batchFailures,
                             KinesisKeyAuthorizer keyAuthorizer,
                             EventSourceReadAccess readAccess,
                             LongSupplier clock,
                             ExecutorService pollExecutor,
                             EventSourceMappingActivity activity) {
        this.vertx = vertx;
        this.kinesisService = kinesisService;
        this.executorService = executorService;
        this.targetResolver = targetResolver;
        this.esmStore = esmStore;
        this.pollIntervalMs = config.services().lambda().pollIntervalMs();
        this.objectMapper = objectMapper;
        this.filterMatcher = filterMatcher;
        this.batchFailures = batchFailures;
        this.keyAuthorizer = Objects.requireNonNull(keyAuthorizer, "keyAuthorizer");
        this.readAccess = Objects.requireNonNull(readAccess, "readAccess");
        this.clock = clock;
        this.pollExecutor = pollExecutor;
        this.activity = activity;
        this.parallelDelivery = new ParallelShardDelivery<>(pollExecutor, batchFailures, clock, pollIntervalMs,
                activity);
    }

    private static ExecutorService newPollExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "kinesis-esm-poller");
            t.setDaemon(true);
            return t;
        });
    }

    public void startPersistedPollers() {
        List<EventSourceMapping> esms = esmStore.listAll();
        for (EventSourceMapping esm : esms) {
            if (esm.isEnabled() && AwsArnUtils.isArnFor(esm.getEventSourceArn(), "kinesis")) {
                startPolling(esm);
            }
        }
    }

    /** Runs before the Lambda containers are stopped, so an invoke cut short by them is not taken for a failure. */
    @PreDestroy
    public synchronized void shutdown() {
        quiesced = true;
        pollExecutor.shutdownNow();
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
    }

    @Override
    public synchronized void beforeReset() {
        quiesced = true;
    }

    @Override
    public synchronized void afterReset() {
        quiesced = pollExecutor.isShutdown();
    }

    public void clear() {
        timerIds.values().forEach(vertx::cancelTimer);
        timerIds.clear();
        activePolls.clear();
        retryCounts.clear();
        retryNotBefore.clear();
        bisectLimits.clear();
        parallelDelivery.clear();
        stopped.clear();
    }

    public synchronized void startPolling(EventSourceMapping esm) {
        stopped.remove(esm.getUuid());
        if (timerIds.containsKey(esm.getUuid())) return;
        String uuid = esm.getUuid();
        String accountId = esm.getAccountId();
        long timerId = vertx.setPeriodic(pollIntervalMs, id -> {
            esmStore.getForAccount(accountId, uuid).ifPresent(latest -> {
                if (latest.isEnabled()) pollAndInvoke(latest);
            });
        });
        timerIds.put(uuid, timerId);
        LOG.infov("Started Kinesis polling for ESM {0} → {1}", uuid, esm.getEventSourceArn());
    }

    /** Stops the timers of the account's mappings and forgets the retries they wait for. */
    @Override
    public void purgeAccount(String accountId) {
        esmStore.listAll().stream().filter(esm -> accountId.equals(esm.getAccountId()))
                .forEach(esm -> stopPolling(esm.getUuid()));
    }

    public synchronized void stopPolling(String uuid) {
        stopped.add(uuid);
        Long timerId = timerIds.remove(uuid);
        if (timerId != null) {
            vertx.cancelTimer(timerId);
        }
        retryCounts.keySet().removeIf(k -> k.startsWith(uuid + ":"));
        retryNotBefore.keySet().removeIf(k -> k.startsWith(uuid + ":"));
        bisectLimits.keySet().removeIf(k -> k.startsWith(uuid + ":"));
        parallelDelivery.forget(uuid);
    }

    /** Drops the stop tombstone once the store has forgotten the mapping, which stillActive then sees. */
    void mappingDeleted(String uuid) {
        stopped.remove(uuid);
    }

    /** Package-private (not private) only so unit tests can drive a single poll directly. */
    void pollAndInvoke(EventSourceMapping esm) {
        if (activePolls.putIfAbsent(esm.getUuid(), Boolean.TRUE) != null) return;
        pollExecutor.submit(() -> {
            try {
                LambdaFunction fn = targetResolver.resolveMappingTarget(esm).orElse(null);
                if (fn == null) return;

                Optional<String> refusal = readAccess.readRefusal(fn, esm.getEventSourceArn());
                if (refusal.isPresent()) {
                    logUnreadable(esm, fn, refusal.get());
                    return;
                }

                String streamName = streamNameFromArn(esm.getEventSourceArn());
                KinesisStream stream = kinesisService.describeStreamForAccount(
                        streamAccount(esm), streamName, esm.getRegion());

                // The execution role decrypts what the stream's key encrypted, as the Kinesis developer guide asks of
                // a consumer of a stream that uses a customer managed key: kms:Decrypt on its role. A role that may
                // not reads nothing, and the checkpoints stay where they were.
                try {
                    keyAuthorizer.require(Caller.role(fn.getRole()), "GetRecords", stream.getStreamArn());
                } catch (AwsException e) {
                    logUnreadable(esm, fn, e.getMessage());
                    return;
                }

                for (KinesisShard shard : stream.getShards()) {
                    pollShard(esm, fn, streamName, shard.getShardId(), shard.isClosed());
                }
            } catch (Exception e) {
                LOG.warnv("Kinesis ESM {0} error: {1}", esm.getUuid(), e.getMessage());
            } finally {
                activePolls.remove(esm.getUuid());
            }
        });
    }

    private static void logUnreadable(EventSourceMapping esm, LambdaFunction fn, String reason) {
        LOG.warnv("Kinesis ESM {0}: the role of function {1} may not read stream {2}: {3}",
                esm.getUuid(), fn.getFunctionName(), esm.getEventSourceArn(), reason);
    }

    private void pollShard(EventSourceMapping esm, LambdaFunction fn, String streamName, String shardId,
                           boolean shardClosed) {
        boolean windowed = TumblingWindows.configured(esm);
        // One state passes from batch to batch, so the batches of a windowed shard follow each other.
        if (!windowed && parallelDelivery.handles(esm, shardId)) {
            List<KinesisRecord> window = readShard(esm, streamName, shardId, parallelDelivery.window(esm, shardId));
            if (!window.isEmpty()) {
                parallelDelivery.deliver(new ParallelShard(esm, fn, shardId), window);
            }
            return;
        }
        String lastSeq = esm.getShardSequenceNumbers().get(shardId);
        String batchKey = StreamBatchFailures.batchStateKey(esm.getUuid(), shardId, lastSeq);
        long readAt = clock.getAsLong();
        if (readAt < retryNotBefore.getOrDefault(batchKey, 0L)) {
            return;
        }

        List<KinesisRecord> records = readShard(esm, streamName, shardId,
                Math.min(esm.getBatchSize(), StreamBatchFailures.bisectLimit(esm, bisectLimits, batchKey)));
        Optional<ShardWindow> current = TumblingWindows.current(esm, shardId);
        if (current.isPresent() && TumblingWindows.isOver(current.get(),
                records.isEmpty() ? OptionalLong.empty() : OptionalLong.of(arrivalMillis(records.get(0))),
                shardClosed, readAt, pollIntervalMs)) {
            finishWindow(esm, fn, shardId, batchKey, current.get());
            return;
        }
        if (records.isEmpty()) {
            return;
        }
        ShardWindow window = null;
        if (windowed) {
            long first = arrivalMillis(records.get(0));
            window = current.orElseGet(() -> TumblingWindows.startingWith(esm, first));
            records = TumblingWindows.recordsOf(window, records, KinesisEventSourcePoller::arrivalMillis);
        }

        // The checkpoint must advance to the newest FETCHED record whenever the batch is
        // disposed of: by a successful invoke, because a filter matched nothing, or because the
        // batch was discarded after its retries or its record age ran out. Filtered-out records are
        // consumed, not re-read forever. A failed invoke that may still be retried leaves the
        // checkpoint unmoved, and reported batch item failures move it only up to the lowest failed
        // record.
        String newestFetchedSeq = records.get(records.size() - 1).getSequenceNumber();

        List<KinesisRecord> matched = matchedRecords(esm, records);
        activity.polled(esm.getUuid(), records.size());
        activity.filteredOut(esm.getUuid(), records.size() - matched.size());

        if (matched.isEmpty()) {
            // Whole batch filtered out: consume it (advance past), do not invoke, do not retry.
            clearBatchState(batchKey);
            advanceCheckpoint(esm, shardId, newestFetchedSeq);
            return;
        }

        InvokeResult invokeResult;
        try {
            invokeResult = invoke(esm, fn, shardId, matched, window, false);
        } catch (AwsException e) {
            if (!"TooManyRequestsException".equals(e.getErrorCode())) {
                throw e;
            }
            // A throttled batch is retried until it is older than MaximumRecordAgeInSeconds, as on AWS.
            if (stillActive(esm) && StreamBatchFailures.maximumRecordAgeExceeded(
                    esm, matched.get(0).getApproximateArrivalTimestamp(), clock.getAsLong())) {
                discard(esm, fn, shardId, batchKey, matched, window, new InvokeResult(429, null, null, null, null),
                        retryCounts.getOrDefault(batchKey, 0), StreamBatchFailures.MAXIMUM_RECORD_AGE_EXCEEDED,
                        newestFetchedSeq);
                return;
            }
            LOG.infov("Kinesis ESM {0}: function {1} throttled, shard iterator not advanced",
                    esm.getUuid(), fn.getFunctionName());
            return;
        }

        ShardWindow aggregated = null;
        boolean stateMissing = false;
        if (window != null && invokeResult.getFunctionError() == null) {
            Optional<String> state = TumblingWindows.returnedState(objectMapper, invokeResult);
            stateMissing = state.isEmpty();
            aggregated = stateMissing ? null : TumblingWindows.withState(window, state.get());
        }
        CheckpointOutcome outcome = invokeResult.getFunctionError() == null && !stateMissing
                ? successfulInvocationCheckpoint(esm, invokeResult.getPayload(), lastSeq, records, matched)
                : new CheckpointOutcome(lastSeq, 0);
        if (invokeResult.getFunctionError() == null && outcome.lowestFailedIndex() < records.size()) {
            activity.failedInvoke(esm.getUuid(),
                    failedRecords(records, matched, outcome.lowestFailedIndex()).size());
        }
        if (outcome.lowestFailedIndex() == records.size()) {
            clearBatchState(batchKey);
            advanceCheckpoint(esm, shardId, outcome.checkpoint(), aggregated);
            return;
        }
        // Records before the lowest reported failure are done: the checkpoint moves up to them, as it
        // always did, and the attempts of the retried batch are counted under the new checkpoint.
        String retryKey = StreamBatchFailures.batchStateKey(esm.getUuid(), shardId, outcome.checkpoint());
        if (!retryKey.equals(batchKey)) {
            clearBatchState(batchKey);
            advanceCheckpoint(esm, shardId, outcome.checkpoint(), aggregated);
            window = aggregated;
        }
        // A failure is counted, and may discard the batch, only for a mapping that is still polled.
        if (!stillActive(esm)) {
            LOG.debugv("Kinesis ESM {0} was stopped during a failed invocation, dropping its result", esm.getUuid());
            return;
        }

        // The backoff and the record age count from the end of the failed invoke, so a slow
        // function is not retried at once.
        long now = clock.getAsLong();
        List<KinesisRecord> failed = failedRecords(records, matched, outcome.lowestFailedIndex());
        if (StreamBatchFailures.splitsOnFunctionError(esm, invokeResult, failed.size())
                && !StreamBatchFailures.maximumRecordAgeExceeded(esm, failed.get(0).getApproximateArrivalTimestamp(), now)) {
            bisect(esm, shardId, retryKey, records.size());
            return;
        }
        int invokeCount = retryCounts.getOrDefault(retryKey, 0) + 1;
        Optional<String> discardCondition = discardCondition(esm, failed, invokeCount, now);
        if (discardCondition.isPresent()) {
            discard(esm, fn, shardId, retryKey, failed, window, invokeResult, invokeCount, discardCondition.get(),
                    newestFetchedSeq);
        } else {
            String reason = invokeResult.getFunctionError() != null ? invokeResult.getFunctionError()
                    : stateMissing ? "no state in the response" : "batchItemFailures";
            scheduleRetry(esm, shardId, retryKey, failed.size(), reason, invokeCount, now);
        }
    }

    /**
     * Gives the function the state of a window that is over, without records. The shard waits until that succeeds or
     * {@code MaximumRetryAttempts} runs out; the state is then dropped. No state is expected back.
     */
    private void finishWindow(EventSourceMapping esm, LambdaFunction fn, String shardId, String batchKey,
                              ShardWindow window) {
        InvokeResult invokeResult;
        try {
            invokeResult = invoke(esm, fn, shardId, List.of(), window, true);
        } catch (AwsException e) {
            if (!"TooManyRequestsException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.infov("Kinesis ESM {0}: function {1} throttled, window of shard {2} not finished",
                    esm.getUuid(), fn.getFunctionName(), shardId);
            return;
        }
        int invokeCount = retryCounts.getOrDefault(batchKey, 0) + 1;
        if (invokeResult.getFunctionError() != null
                && !StreamBatchFailures.retryAttemptsExhausted(esm, invokeCount)) {
            scheduleRetry(esm, shardId, batchKey, 0, invokeResult.getFunctionError(), invokeCount, clock.getAsLong());
            return;
        }
        if (invokeResult.getFunctionError() != null) {
            LOG.warnv("Kinesis ESM {0}: the final invocation of a window failed {1} time(s), dropping the state of "
                    + "shard {2}", esm.getUuid(), invokeCount, shardId);
        }
        synchronized (this) {
            if (stillActive(esm)) {
                clearBatchState(batchKey);
                esm.getShardWindows().remove(shardId);
                esmStore.saveForAccount(esm.getAccountId(), esm);
            }
        }
    }

    private static long arrivalMillis(KinesisRecord record) {
        return record.getApproximateArrivalTimestamp().toEpochMilli();
    }

    /** Up to {@code limit} records after the shard's checkpoint, or from the mapping's starting position. */
    private List<KinesisRecord> readShard(EventSourceMapping esm, String streamName, String shardId, int limit) {
        String lastSeq = esm.getShardSequenceNumbers().get(shardId);
        String iterator;
        if (lastSeq == null && "AT_TIMESTAMP".equals(esm.getStartingPosition())
                && esm.getStartingPositionTimestamp() != null) {
            iterator = kinesisService.getShardIteratorForAccount(streamAccount(esm),
                    streamName, shardId, "AT_TIMESTAMP", null, esm.getStartingPositionTimestamp(), esm.getRegion());
        } else if (lastSeq == null) {
            iterator = kinesisService.getShardIteratorForAccount(streamAccount(esm),
                    streamName, shardId, "TRIM_HORIZON", null, esm.getRegion());
        } else {
            iterator = kinesisService.getShardIteratorForAccount(streamAccount(esm),
                    streamName, shardId, "AFTER_SEQUENCE_NUMBER", lastSeq, esm.getRegion());
        }

        Map<String, Object> result = kinesisService.getRecordsForAccount(
                streamAccount(esm), iterator, limit, esm.getRegion());
        return (List<KinesisRecord>) result.get("Records");
    }

    private List<KinesisRecord> matchedRecords(EventSourceMapping esm, List<KinesisRecord> records) {
        JsonNode filterParams = EsmFilterCriteriaUtils.matcherSourceParameters(objectMapper, esm.getFilterCriteria());
        if (filterParams == null) {
            return records;
        }
        List<JsonNode> filterNodes = new ArrayList<>(records.size());
        for (KinesisRecord rec : records) {
            filterNodes.add(buildKinesisFilterNode(rec));
        }
        return EsmFilterCriteriaUtils.selectMatched(
                records, filterNodes, filterMatcher.applyFilterCriteria(filterNodes, filterParams));
    }

    /** {@code window} is the tumbling window the records are in, or null for a mapping without one. */
    private InvokeResult invoke(EventSourceMapping esm, LambdaFunction fn, String shardId, List<KinesisRecord> records,
                                ShardWindow window, boolean finalInvoke) {
        byte[] event = buildKinesisEvent(records, esm, shardId, window, finalInvoke).getBytes();
        String qualifier = LambdaTargetResolver.mappingQualifier(esm);
        activity.invoked(esm.getUuid(), records.size());
        InvokeResult result;
        try {
            result = qualifier == null
                    ? executorService.invoke(fn, event, InvocationType.RequestResponse)
                    : executorService.invoke(fn, event, InvocationType.RequestResponse, 0, qualifier);
        } catch (AwsException e) {
            if (!"TooManyRequestsException".equals(e.getErrorCode())) {
                activity.failedInvoke(esm.getUuid(), records.size());
            }
            throw e;
        }
        if (result.getFunctionError() != null) {
            activity.failedInvoke(esm.getUuid(), records.size());
        }
        return result;
    }

    /**
     * Sends the discarded records to the OnFailure destination, then checkpoints past the batch. The
     * send can be slow, so the mapping is checked again under the monitor that stopPolling, a reset
     * and shutdown take: a mapping stopped meanwhile keeps no state and is not written back.
     */
    private void discard(EventSourceMapping esm, LambdaFunction fn, String shardId, String stateKey,
                         List<KinesisRecord> discarded, ShardWindow window, InvokeResult invokeResult, int invokeCount,
                         String condition, String newestFetchedSeq) {
        LOG.warnv("Kinesis ESM {0}: {1} after {2} invocation(s), discarding {3} record(s) of shard {4}",
                esm.getUuid(), condition, invokeCount, discarded.size(), shardId);
        boolean delivered = batchFailures.sendToOnFailureDestination(esm, fn.getRole(),
                discardedBatch(esm, shardId, discarded, window), invokeResult, invokeCount, condition);
        if (delivered) {
            activity.onFailureDestinationDelivered(esm.getUuid(), discarded.size());
        } else {
            activity.dropped(esm.getUuid(), discarded.size());
        }
        synchronized (this) {
            if (stillActive(esm)) {
                clearBatchState(stateKey);
                advanceCheckpoint(esm, shardId, newestFetchedSeq);
            }
        }
    }

    /** Records the attempt and its backoff, unless stopPolling, a reset or shutdown came first. */
    private synchronized void scheduleRetry(EventSourceMapping esm, String shardId, String retryKey, int records,
                                            String reason, int invokeCount, long now) {
        if (!stillActive(esm)) {
            return;
        }
        long backoffMs = retryBackoffMs(invokeCount);
        retryCounts.put(retryKey, invokeCount);
        retryNotBefore.put(retryKey, now + backoffMs);
        LOG.warnv("Kinesis ESM {0}: invocation {1} failed [{2}], retrying {3} record(s) of shard {4} in {5,number,#} ms",
                esm.getUuid(), invokeCount, reason, records, shardId, backoffMs);
    }

    /**
     * Refetches the failed batch at half its size, unless stopPolling, a reset or shutdown came first. The
     * limit is keyed by checkpoint, so once the first half succeeds the rest is fetched at the full batch
     * size and split again if it fails.
     */
    private synchronized void bisect(EventSourceMapping esm, String shardId, String retryKey, int fetched) {
        if (!stillActive(esm)) {
            return;
        }
        int limit = StreamBatchFailures.splitBatchSize(fetched);
        bisectLimits.put(retryKey, limit);
        LOG.infov("Kinesis ESM {0}: function error on {1} record(s) of shard {2}, bisecting to {3}",
                esm.getUuid(), fetched, shardId, limit);
    }

    private record CheckpointOutcome(String checkpoint, int lowestFailedIndex) {}

    long retryBackoffMs(int retries) {
        return StreamBatchFailures.retryBackoffMs(pollIntervalMs, retries);
    }

    private static Optional<String> discardCondition(EventSourceMapping esm, List<KinesisRecord> failed,
                                                     int invokeCount, long now) {
        if (StreamBatchFailures.maximumRecordAgeExceeded(esm, failed.get(0).getApproximateArrivalTimestamp(), now)) {
            return Optional.of(StreamBatchFailures.MAXIMUM_RECORD_AGE_EXCEEDED);
        }
        if (StreamBatchFailures.retryAttemptsExhausted(esm, invokeCount)) {
            return Optional.of(StreamBatchFailures.RETRY_ATTEMPTS_EXHAUSTED);
        }
        return Optional.empty();
    }

    /** The delivered records from the lowest failed one on. A filtered-out record was never sent, so it did not fail. */
    private static List<KinesisRecord> failedRecords(List<KinesisRecord> fetched, List<KinesisRecord> delivered,
                                                     int lowestFailedIndex) {
        Set<String> retried = new HashSet<>();
        for (KinesisRecord rec : fetched.subList(lowestFailedIndex, fetched.size())) {
            retried.add(rec.getSequenceNumber());
        }
        return delivered.stream().filter(rec -> retried.contains(rec.getSequenceNumber())).toList();
    }

    private StreamBatchFailures.DiscardedBatch discardedBatch(EventSourceMapping esm, String shardId,
                                                              List<KinesisRecord> records, ShardWindow window) {
        KinesisRecord first = records.get(0);
        KinesisRecord last = records.get(records.size() - 1);
        return new StreamBatchFailures.DiscardedBatch(BATCH_INFO_NAME, shardId,
                first.getSequenceNumber(), last.getSequenceNumber(),
                AsyncInvokeDestinationRouter.formatRecordTimestamp(first.getApproximateArrivalTimestamp()),
                AsyncInvokeDestinationRouter.formatRecordTimestamp(last.getApproximateArrivalTimestamp()),
                records.size(), streamArnFromArn(esm.getEventSourceArn()),
                () -> buildKinesisEvent(records, esm, shardId, window, false));
    }

    /** False once the mapping is stopped, deleted or disabled, or the poller is reset or shut down. */
    private boolean stillActive(EventSourceMapping esm) {
        return !quiesced && !stopped.contains(esm.getUuid())
                && esmStore.getForAccount(esm.getAccountId(), esm.getUuid())
                .map(EventSourceMapping::isEnabled)
                .orElse(false);
    }

    private void clearBatchState(String key) {
        retryCounts.remove(key);
        retryNotBefore.remove(key);
        bisectLimits.remove(key);
    }

    private String buildKinesisEvent(List<KinesisRecord> records, EventSourceMapping esm, String shardId,
                                     ShardWindow window, boolean finalInvoke) {
        try {
            ArrayNode recordsArray = objectMapper.createArrayNode();
            for (KinesisRecord rec : records) {
                ObjectNode kinesisNode = objectMapper.createObjectNode();
                kinesisNode.put("kinesisSchemaVersion", "1.0");
                if (rec.getPartitionKey() != null) {
                    kinesisNode.put("partitionKey", rec.getPartitionKey());
                }
                kinesisNode.put("sequenceNumber", rec.getSequenceNumber());
                kinesisNode.put("data", Base64.getEncoder().encodeToString(rec.getData()));
                kinesisNode.put("approximateArrivalTimestamp",
                        EpochSeconds.fromInstant(rec.getApproximateArrivalTimestamp()));
                ObjectNode record = objectMapper.createObjectNode();
                record.set("kinesis", kinesisNode);
                record.put("eventSource", "aws:kinesis");
                record.put("eventVersion", "1.0");
                record.put("eventID", shardId + ":" + rec.getSequenceNumber());
                record.put("eventName", "aws:kinesis:record");
                record.put("invokeIdentityArn", AwsArnUtils.Arn.global(AwsRegions.partitionFor(esm.getRegion()), "iam",
                        esm.getAccountId(), IamResourceType.ROLE.resource("lambda-role")).toString());
                record.put("awsRegion", esm.getRegion());
                record.put("eventSourceARN", esm.getEventSourceArn());
                recordsArray.add(record);
            }
            ObjectNode root = objectMapper.createObjectNode();
            root.set("Records", recordsArray);
            if (window != null) {
                TumblingWindows.describe(objectMapper, root, window, shardId, esm.getEventSourceArn(), finalInvoke);
            }
            return objectMapper.writeValueAsString(root);
        } catch (Exception e) {
            return "{\"Records\":[]}";
        }
    }

    /**
     * The record view a Kinesis filter pattern matches against. AWS decodes the base64 {@code data} and
     * filters the <em>top-level</em> {@code data} key (plus metadata such as {@code partitionKey}), not the
     * nested/base64 invocation envelope produced by {@link #buildKinesisEvent}. This is a separate,
     * filter-only view: {@code data} is the base64-decoded payload, parsed as JSON when it parses, else kept
     * as the decoded string (an object pattern then won't match it: AWS drops on format mismatch).
     */
    private JsonNode buildKinesisFilterNode(KinesisRecord rec) {
        ObjectNode node = objectMapper.createObjectNode();
        if (rec.getPartitionKey() != null) {
            node.put("partitionKey", rec.getPartitionKey());
        }
        String decoded = new String(rec.getData(), StandardCharsets.UTF_8);
        try {
            JsonNode parsed = objectMapper.readTree(decoded);
            if (parsed == null || parsed.isMissingNode()) {
                node.put("data", decoded);
            } else {
                node.set("data", parsed);
            }
        } catch (JacksonException e) {
            node.put("data", decoded);
        }
        return node;
    }

    /**
     * The sequence number to checkpoint after a successful invocation, and the fetched index of the
     * lowest failed record ({@code fetched.size()} when none failed). With
     * {@code ReportBatchItemFailures} the shard resumes at the lowest reported failure; Floci
     * resumes {@code AFTER_SEQUENCE_NUMBER}, so that is the fetched record just before it. A
     * malformed {@code batchItemFailures} response retries the whole batch, as on AWS.
     */
    private CheckpointOutcome successfulInvocationCheckpoint(EventSourceMapping esm, byte[] payload,
                                                             String previousCheckpoint,
                                                             List<KinesisRecord> fetched,
                                                             List<KinesisRecord> delivered) {
        String newestFetchedSeq = fetched.get(fetched.size() - 1).getSequenceNumber();
        if (!esm.isReportBatchItemFailures() || payload == null || payload.length == 0) {
            return new CheckpointOutcome(newestFetchedSeq, fetched.size());
        }

        try {
            JsonNode failures = objectMapper.readTree(payload).get("batchItemFailures");
            if (failures == null || failures.isNull()) {
                return new CheckpointOutcome(newestFetchedSeq, fetched.size());
            }
            if (!failures.isArray()) {
                return retryWholeBatch(esm, previousCheckpoint, "batchItemFailures is not an array");
            }

            Map<String, Integer> fetchedIndexes = new HashMap<>();
            for (int i = 0; i < fetched.size(); i++) {
                fetchedIndexes.put(fetched.get(i).getSequenceNumber(), i);
            }
            Set<String> deliveredSequences = new HashSet<>();
            for (KinesisRecord rec : delivered) {
                deliveredSequences.add(rec.getSequenceNumber());
            }

            int lowestFailedIndex = fetched.size();
            for (JsonNode item : failures) {
                JsonNode identifier = item.get("itemIdentifier");
                if (identifier == null || identifier.isNull() || JsonNodes.asText(identifier).isEmpty()) {
                    return retryWholeBatch(esm, previousCheckpoint,
                            "entry has a missing, null or empty itemIdentifier");
                }
                String sequenceNumber = JsonNodes.asText(identifier);
                Integer index = fetchedIndexes.get(sequenceNumber);
                if (index == null || !deliveredSequences.contains(sequenceNumber)) {
                    return retryWholeBatch(esm, previousCheckpoint,
                            "itemIdentifier " + sequenceNumber + " is not in the delivered batch");
                }
                lowestFailedIndex = Math.min(lowestFailedIndex, index);
            }

            if (lowestFailedIndex == fetched.size()) {
                return new CheckpointOutcome(newestFetchedSeq, fetched.size());
            }
            LOG.warnv("Kinesis ESM {0}: function reported batch item failures, resuming at {1}",
                    esm.getUuid(), fetched.get(lowestFailedIndex).getSequenceNumber());
            String checkpoint = lowestFailedIndex == 0
                    ? previousCheckpoint
                    : fetched.get(lowestFailedIndex - 1).getSequenceNumber();
            return new CheckpointOutcome(checkpoint, lowestFailedIndex);
        } catch (Exception e) {
            return retryWholeBatch(esm, previousCheckpoint, "response is not valid JSON: " + e.getMessage());
        }
    }

    private CheckpointOutcome retryWholeBatch(EventSourceMapping esm, String previousCheckpoint, String reason) {
        LOG.warnv("Kinesis ESM {0}: malformed batchItemFailures response ({1}), retrying the whole batch",
                esm.getUuid(), reason);
        return new CheckpointOutcome(previousCheckpoint, 0);
    }

    private void advanceCheckpoint(EventSourceMapping esm, String shardId, String newestSeq) {
        advanceCheckpoint(esm, shardId, newestSeq, null);
    }

    /** {@code window} is the shard's window with the state the records up to there gave, or null to leave it as it is. */
    private void advanceCheckpoint(EventSourceMapping esm, String shardId, String newestSeq, ShardWindow window) {
        esm.getShardSequenceNumbers().put(shardId, newestSeq);
        if (window != null) {
            esm.getShardWindows().put(shardId, window);
        }
        if (esmStore.getForAccount(esm.getAccountId(), esm.getUuid()).isEmpty()) {
            // Deleted while its batch was with the function: saving it would bring the mapping back.
            return;
        }
        esmStore.saveForAccount(esm.getAccountId(), esm);
    }

    /** The account whose stream the mapping reads, the one its source's ARN names. */
    private static String streamAccount(EventSourceMapping esm) {
        return AwsArnUtils.accountOrDefault(esm.getEventSourceArn(), esm.getAccountId());
    }

    /** What a mapping of {@code sourceArn} reads: the stream, and the consumer an enhanced fan-out mapping names. */
    static Set<String> readArns(String sourceArn) {
        Set<String> read = new LinkedHashSet<>(List.of(sourceArn));
        read.add(streamArnFromArn(sourceArn));
        return read;
    }

    /** The stream ARN of a stream or stream-consumer ARN: an enhanced fan-out mapping reads its stream. */
    static String streamArnFromArn(String arn) {
        int consumer = arn.indexOf(KinesisResourceType.CONSUMER.prefix());
        return consumer >= 0 ? arn.substring(0, consumer) : arn;
    }

    /**
     * The stream name from a stream ARN ({@code .../stream/S}) or a stream-consumer ARN
     * ({@code .../stream/S/consumer/C:123}): the segment right after {@code stream/}. Only a
     * {@code /consumer/} suffix is dropped; any other suffix stays part of the name, so a
     * malformed ARN names no stream rather than a real one.
     */
    static String streamNameFromArn(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!STREAM.equals(parsed.resourceType())) {
            return parsed.resource().indexOf('/') < 0 ? arn : parsed.resourceId();
        }
        String after = parsed.resource().substring(STREAM.length() + 1);
        int consumer = after.indexOf(KinesisResourceType.CONSUMER.prefix());
        return consumer >= 0 ? after.substring(0, consumer) : after;
    }

    private final class ParallelShard implements ParallelShardDelivery.Shard<KinesisRecord> {

        private final EventSourceMapping esm;
        private final LambdaFunction fn;
        private final String shardId;

        ParallelShard(EventSourceMapping esm, LambdaFunction fn, String shardId) {
            this.esm = esm;
            this.fn = fn;
            this.shardId = shardId;
        }

        @Override
        public EventSourceMapping mapping() {
            return esm;
        }

        @Override
        public String shardId() {
            return shardId;
        }

        @Override
        public String executionRole() {
            return fn.getRole();
        }

        @Override
        public String sequenceNumber(KinesisRecord record) {
            return record.getSequenceNumber();
        }

        @Override
        public String partitionKey(KinesisRecord record) {
            return record.getPartitionKey();
        }

        @Override
        public List<KinesisRecord> matched(List<KinesisRecord> records) {
            return matchedRecords(esm, records);
        }

        @Override
        public InvokeResult invoke(List<KinesisRecord> batch) {
            return KinesisEventSourcePoller.this.invoke(esm, fn, shardId, batch, null, false);
        }

        @Override
        public int lowestFailedIndex(InvokeResult result, List<KinesisRecord> batch) {
            return successfulInvocationCheckpoint(esm, result.getPayload(), null, batch, batch).lowestFailedIndex();
        }

        @Override
        public boolean maximumRecordAgeExceeded(List<KinesisRecord> batch, long now) {
            return StreamBatchFailures.maximumRecordAgeExceeded(esm, batch.get(0).getApproximateArrivalTimestamp(), now);
        }

        @Override
        public StreamBatchFailures.DiscardedBatch discardedBatch(List<KinesisRecord> batch) {
            return KinesisEventSourcePoller.this.discardedBatch(esm, shardId, batch, null);
        }

        @Override
        public void advanceCheckpoint(String sequenceNumber) {
            KinesisEventSourcePoller.this.advanceCheckpoint(esm, shardId, sequenceNumber);
        }

        @Override
        public boolean stillActive() {
            return KinesisEventSourcePoller.this.stillActive(esm);
        }

        @Override
        public void ifStillActive(Runnable action) {
            synchronized (KinesisEventSourcePoller.this) {
                if (stillActive()) {
                    action.run();
                }
            }
        }
    }
}
