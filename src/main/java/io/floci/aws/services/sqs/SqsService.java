package io.floci.aws.services.sqs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.EmulatorConfig.SqsServiceConfig.EndpointStrategy;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MessagingIds;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestClient;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.XmlCharacters;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyPrincipalIds;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsQueueLifecycle.Lease;
import io.floci.aws.services.sqs.SqsResetAdmission.Operation;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@ApplicationScoped
public class SqsService implements Resettable, ResourceProvider, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(SqsService.class);
    private static final int DEDUP_WINDOW_SECONDS = 300; // 5 minutes
    private static final int DEDUP_LOCK_STRIPES = 256;
    private static final int MESSAGE_PERSISTENCE_LOCK_STRIPES = 256;
    private static final int MAX_RECEIVE_WAIT_TIME_SECONDS = 20;
    private static final int MAX_DELAY_SECONDS = 900;
    /** KmsDataKeyReusePeriodSeconds: "between 60 seconds (1 minute) and 86,400 seconds (24 hours). The default is 300". */
    private static final int MIN_DATA_KEY_REUSE_PERIOD_SECONDS = 60;
    private static final int MAX_DATA_KEY_REUSE_PERIOD_SECONDS = 86_400;
    private static final int DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS = 300;
    private static final int MAX_VISIBILITY_TIMEOUT_SECONDS = 43_200;
    private static final int MAX_BATCH_ENTRY_ID_LENGTH = 80;
    private static final Pattern BATCH_ENTRY_ID = Pattern.compile("[A-Za-z0-9_-]+");
    private static final Pattern HANDLE_CHARACTERS = Pattern.compile("[A-Za-z0-9+/=]+");
    /** A queue URL's address and account. */
    private static final Pattern QUEUE_URL = Pattern.compile("(https?://[^/]+/)([^/]+)/[^/]+");
    private static final int MAX_BATCH_ENTRIES = 10;
    private static final int MAX_LIST_QUEUES_RESULTS = 1000;
    private static final String LIST_QUEUES_TOKEN_NAMESPACE = "sqs-list-queues";
    private static final String LIST_DEAD_LETTER_SOURCES_TOKEN_NAMESPACE = "sqs-list-dead-letter-sources";
    private static final int MAX_TERMINAL_MOVE_TASKS = 10;
    private static final Duration TERMINAL_MOVE_TASK_TTL = Duration.ofHours(1);
    /** AWS accepts MaximumMessageSize between 1 KiB and 1 MiB; 1 MiB is also the default.
     * Both the maximum and the default were raised from 256 KiB in August 2025. */
    private static final int MIN_MAXIMUM_MESSAGE_SIZE = 1024;
    public static final int AWS_MAXIMUM_MESSAGE_SIZE = 1048576;
    private static final int DEFAULT_MESSAGE_RETENTION_PERIOD_SECONDS = 345600;
    private static final int MIN_MESSAGE_RETENTION_PERIOD_SECONDS = 60;
    private static final int MAX_MESSAGE_RETENTION_PERIOD_SECONDS = 1209600;
    /** CloudWatch keeps reporting a queue for six hours after its last action, or while it holds a message. */
    private static final Duration METRICS_ACTIVE_WINDOW = Duration.ofHours(6);

    private final StorageBackend<String, Queue> queueStore;
    private final StorageBackend<String, List<Message>> messageStore;
    private final StorageBackend<String, Map<String, Long>> dedupStore;
    private final StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore;
    private final SqsResetAdmission resetAdmission;
    private final SqsQueueLifecycle queueLifecycle = new SqsQueueLifecycle();
    private boolean resetDrained;
    private final Object resetRecoveryLock = new Object();
    private volatile boolean resetRecoveryRequired;
    private final ConcurrentHashMap<String, GuardedMessageQueue> messagesByQueue = new ConcurrentHashMap<>();
    // Only active metadata lookups are retained; deletion invalidates this queue's pending captures.
    private final Map<String, Set<Object>> pendingQueueLookups = new HashMap<>();
    private volatile long queueResetGeneration;
    private final Object[] messagePersistenceLocks = new Object[MESSAGE_PERSISTENCE_LOCK_STRIPES];
    private final ConcurrentHashMap<String, RedrivePolicy> redrivePolicyCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, Instant>> deduplicationCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, DeduplicationIdentity>> deduplicationIdentityCache =
            new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, StripedLocks> deduplicationLocks = new ConcurrentHashMap<>();
    /** Move tasks keyed by opaque task handle. */
    private final MoveTaskStore moveTasksByHandle;
    /** Per-task cancellation signal: the move worker waits on it between moves, so a cancel wakes
     *  the worker instead of being noticed only after the rate interval has elapsed. */
    private final ConcurrentHashMap<String, MoveTaskCancellation> moveTaskCancellation =
            new ConcurrentHashMap<>();
    /** Move tasks execute on a background thread so MaxNumberOfMessagesPerSecond can throttle
     * and CancelMessageMoveTask has something to interrupt. One thread per task is sufficient. */
    private final ExecutorService moveTaskExecutor;
    private final AtomicLong sequenceCounter = new AtomicLong(0);

    private record RedrivePolicy(String rawPolicy, int maxReceiveCount, String deadLetterTargetArn) {
    }

    private record DeduplicationIdentity(String messageId, long sequenceNumber) {
    }

    public record MoveTask(String taskHandle, String sourceArn, String destinationArn,
                           int maxNumberOfMessagesPerSecond, String status,
                           long approximateNumberOfMessagesMoved,
                           long approximateNumberOfMessagesToMove,
                           long startedTimestampMillis, String failureReason) {
    }

    /**
     * What a message move asks of its caller before it moves each message, which covers a message that reached the
     * source, or whose queue changed its key, after the caller was checked for the messages the source held when
     * the task started: {@link #require} throws the refusal, an {@link AwsException}, when the caller may not have
     * that message moved, and the task then ends FAILED with it as the reason, the message left in the source.
     * The check runs with the source queue locked and must not wait for another queue.
     */
    @FunctionalInterface
    public interface MoveCheck {

        /** A move nobody is asked about, for a caller that checks the source's messages once, when it starts. */
        MoveCheck NONE = message -> { };

        void require(Message message);
    }

    /**
     * A cancel request the worker can wait on. {@link #awaitRequested} is the worker's throttle
     * sleep: it returns early, and true, as soon as the task is cancelled.
     */
    private static final class MoveTaskCancellation {
        private final CountDownLatch requested = new CountDownLatch(1);

        void request() {
            requested.countDown();
        }

        boolean isRequested() {
            return requested.getCount() == 0;
        }

        /** The worker's wait between moves: true, and early, once the task is cancelled. */
        boolean awaitRequested(SqsTiming timing, long millis) throws InterruptedException {
            return timing.await(requested, millis);
        }

        /** Moves one message, unless the task is cancelled. False when nothing was moved. */
        synchronized boolean unlessRequested(BooleanSupplier move) {
            return !isRequested() && move.getAsBoolean();
        }

        /** Cancels the task and returns once no move of it is under way, so that none delivers afterwards. */
        void requestAndAwaitMove() {
            request();
            awaitMove();
        }

        private synchronized void awaitMove() {
            // A move holds this monitor until its message is delivered.
        }
    }

    private static final class MoveTaskStore {
        private final Map<String, Entry> entries = new HashMap<>();
        private final Clock clock;
        private long terminalSequence;

        private MoveTaskStore(Clock clock) {
            this.clock = clock;
        }

        private synchronized MoveTask get(String taskHandle) {
            cleanup();
            Entry entry = entries.get(taskHandle);
            return entry == null ? null : entry.task();
        }

        private synchronized MoveTask getCurrentOrDefault(String taskHandle, MoveTask fallback) {
            Entry entry = entries.get(taskHandle);
            MoveTask task = entry == null ? null : entry.task();
            return task == null ? fallback : task;
        }

        private synchronized Collection<MoveTask> values() {
            cleanup();
            return entries.values().stream().map(Entry::task).toList();
        }

        private synchronized void put(String taskHandle, MoveTask task) {
            boolean terminal = !isActive(task.status());
            Long terminalAtMillis = terminal ? clock.millis() : null;
            long sequence = terminal ? ++terminalSequence : 0;
            entries.put(taskHandle, new Entry(task, terminalAtMillis, sequence));
            if (terminal) {
                cleanup();
                evictOldestTerminalTasks();
            }
        }

        private synchronized void remove(String taskHandle) {
            entries.remove(taskHandle);
        }

        private synchronized void clear() {
            entries.clear();
        }

        private void cleanup() {
            long now = clock.millis();
            entries.entrySet().removeIf(entry -> {
                Long terminalAtMillis = entry.getValue().terminalAtMillis();
                return terminalAtMillis != null
                        && now >= terminalAtMillis
                        && now - terminalAtMillis >= TERMINAL_MOVE_TASK_TTL.toMillis();
            });
        }

        private void evictOldestTerminalTasks() {
            Set<String> sourceArns = entries.values().stream()
                    .filter(Entry::terminal)
                    .map(entry -> entry.task().sourceArn())
                    .collect(Collectors.toSet());
            for (String sourceArn : sourceArns) {
                List<Map.Entry<String, Entry>> terminalEntries = entries.entrySet().stream()
                        .filter(entry -> entry.getValue().terminal()
                                && Objects.equals(sourceArn, entry.getValue().task().sourceArn()))
                        .sorted(Map.Entry.comparingByValue(Comparator.comparingLong(Entry::terminalSequence)))
                        .toList();
                int excess = terminalEntries.size() - MAX_TERMINAL_MOVE_TASKS;
                for (int i = 0; i < excess; i++) {
                    entries.remove(terminalEntries.get(i).getKey());
                }
            }
        }

        private static boolean isActive(String status) {
            return "RUNNING".equals(status) || "CANCELLING".equals(status);
        }

        /**
         * Records the worker's running count against whatever status the task holds right now.
         * The worker and {@code cancelMessageMoveTask} write the same record from two threads,
         * so the read of the current status and the write back happen under the store's lock:
         * a cancel that lands in between is never stomped back to RUNNING.
         */
        private synchronized void recordMoved(String taskHandle, long moved) {
            Entry entry = entries.get(taskHandle);
            if (entry == null) {
                return;
            }
            MoveTask cur = entry.task();
            put(taskHandle, new MoveTask(cur.taskHandle(), cur.sourceArn(), cur.destinationArn(),
                    cur.maxNumberOfMessagesPerSecond(), cur.status(), moved,
                    cur.approximateNumberOfMessagesToMove(), cur.startedTimestampMillis(), cur.failureReason()));
        }

        /**
         * The worker's terminal write, resolved against the status the task holds at that moment.
         * A cancel accepted while the worker was deciding has already moved the task to
         * CANCELLING, so it ends CANCELLED whatever the worker concluded from its own signal;
         * otherwise the worker's view (COMPLETED, or CANCELLED when it saw the cancel) stands.
         * Reading the status and writing the outcome happen under one lock, so the two writers
         * cannot interleave between them. A worker that stopped on a refusal passes it as
         * {@code failureReason}: the task ends FAILED with it, unless a cancel was accepted first.
         */
        private synchronized void finish(String taskHandle, long moved, boolean cancellationRequested,
                                         String failureReason) {
            Entry entry = entries.get(taskHandle);
            if (entry == null) {
                return;
            }
            MoveTask cur = entry.task();
            boolean cancelled = "CANCELLING".equals(cur.status()) || cancellationRequested;
            String status = cancelled ? "CANCELLED" : failureReason != null ? "FAILED" : "COMPLETED";
            put(taskHandle, new MoveTask(cur.taskHandle(), cur.sourceArn(), cur.destinationArn(),
                    cur.maxNumberOfMessagesPerSecond(), status, moved,
                    cur.approximateNumberOfMessagesToMove(), cur.startedTimestampMillis(),
                    cancelled ? null : failureReason));
        }

        /** Moves a task from one status to another only if it still holds the expected one. */
        private synchronized boolean transition(String taskHandle, String from, String to) {
            Entry entry = entries.get(taskHandle);
            if (entry == null || !from.equals(entry.task().status())) {
                return false;
            }
            MoveTask cur = entry.task();
            put(taskHandle, new MoveTask(cur.taskHandle(), cur.sourceArn(), cur.destinationArn(),
                    cur.maxNumberOfMessagesPerSecond(), to, cur.approximateNumberOfMessagesMoved(),
                    cur.approximateNumberOfMessagesToMove(), cur.startedTimestampMillis(), cur.failureReason()));
            return true;
        }

        private record Entry(MoveTask task, Long terminalAtMillis, long terminalSequence) {
            private boolean terminal() {
                return terminalAtMillis != null;
            }
        }
    }

    private final int defaultVisibilityTimeout;
    private final int maxMessageSize;
    /** Upper bound accepted for the MaximumMessageSize attribute. Raising max-message-size above
     * the AWS limit widens this bound so the configured default stays settable explicitly. */
    private final int maxAllowedMessageSize;
    private final String baseUrl;
    private final EndpointStrategy endpointStrategy;
    private final RegionResolver regionResolver;
    private final boolean clearFifoDeduplicationCacheOnPurge;
    private final SnsService snsService;
    private final Clock clock;
    /** Delivery timing. Separate from {@link #clock}, which tests of other services hold still. */
    private final SqsTiming timing;
    private final String receiptHandleSecret;
    private final Instance<RequestContext> requestContextInstance;
    private final IamService iamService;
    /** Names the key a queue encrypts with; null where nothing holds keys, as in tests of the queue alone. */
    private final KmsService kmsService;

    public SqsService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      SnsService snsService) {
        this(storageFactory, config, regionResolver, snsService, Clock.systemUTC());
    }

    public SqsService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      SnsService snsService, Clock clock) {
        this(storageFactory, config, regionResolver, snsService, clock, null, null);
    }

    public SqsService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      SnsService snsService, Clock clock,
                      Instance<RequestContext> requestContextInstance,
                      IamService iamService) {
        this(storageFactory, config, regionResolver, snsService, clock, requestContextInstance, iamService, null);
    }

    @Inject
    public SqsService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      SnsService snsService, Clock clock,
                      Instance<RequestContext> requestContextInstance,
                      IamService iamService, KmsService kmsService) {
        this(
                storageFactory.create("sqs", "sqs-queues.json",
                        new TypeReference<Map<String, Queue>>() {
                        }),
                storageFactory.create("sqs", "sqs-messages.json",
                        new TypeReference<Map<String, List<Message>>>() {
                        }),
                storageFactory.create("sqs", "sqs-dedup.json",
                        new TypeReference<Map<String, Map<String, Long>>>() {
                        }),
                storageFactory.create("sqs", "sqs-dedup-identities.json",
                        new TypeReference<Map<String, Map<String, Map<String, String>>>>() {
                        }),
                config.services().sqs().defaultVisibilityTimeout(),
                config.services().sqs().maxMessageSize(),
                config.effectiveBaseUrl(),
                regionResolver,
                config.services().sqs().clearFifoDeduplicationCacheOnPurge(),
                snsService,
                clock,
                config.services().sqs().receiptHandleSecret(),
                requestContextInstance,
                iamService,
                config.services().sqs().endpointStrategy(),
                SqsTiming.SYSTEM, newMoveTaskExecutor(),
                kmsService
        );
    }

    /**
     * Package-private constructor for testing.
     */
    SqsService(StorageBackend<String, Queue> queueStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl) {
        this(queueStore, null, null, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                new RegionResolver("us-east-1", "000000000000"), false, null); // partition-literal: test-shaped constructor default
    }

    SqsService(StorageBackend<String, Queue> queueStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl, Clock clock) {
        this(queueStore, null, null, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                new RegionResolver("us-east-1", "000000000000"), false, null, clock); // partition-literal: test-shaped constructor default
    }

    SqsService(StorageBackend<String, Queue> queueStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl, Clock clock,
               Instance<RequestContext> requestContextInstance, IamService iamService) {
        this(queueStore, null, null, null, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                new RegionResolver("us-east-1", "000000000000"), false, null, clock, // partition-literal: test-shaped constructor default
                ReceiptHandle.DEFAULT_SECRET, requestContextInstance, iamService);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver) {
        this(queueStore, messageStore, dedupStore, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                regionResolver, false, null);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService) {
        this(queueStore, messageStore, dedupStore, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, Clock.systemUTC());
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock) {
        this(queueStore, messageStore, dedupStore, null, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock) {
        this(queueStore, messageStore, dedupStore, dedupIdentityStore, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock,
                ReceiptHandle.DEFAULT_SECRET);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock, String receiptHandleSecret) {
        this(queueStore, messageStore, dedupStore, dedupIdentityStore, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock,
                receiptHandleSecret, null, null);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock, String receiptHandleSecret,
               Instance<RequestContext> requestContextInstance, IamService iamService) {
        this(queueStore, messageStore, dedupStore, dedupIdentityStore, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock,
                receiptHandleSecret, requestContextInstance, iamService, EndpointStrategy.FLOCI);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock, String receiptHandleSecret,
               Instance<RequestContext> requestContextInstance, IamService iamService,
               EndpointStrategy endpointStrategy) {
        this(queueStore, messageStore, dedupStore, dedupIdentityStore, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock,
                receiptHandleSecret, requestContextInstance, iamService, endpointStrategy,
                SqsTiming.SYSTEM, newMoveTaskExecutor());
    }

    /** For tests that move time themselves: delivery runs on {@code timing}, move tasks on {@code moveTaskExecutor}. */
    SqsService(StorageBackend<String, Queue> queueStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl, Clock clock,
               SqsTiming timing, ExecutorService moveTaskExecutor) {
        this(queueStore, null, null, null, defaultVisibilityTimeout, maxMessageSize, baseUrl,
                new RegionResolver("us-east-1", "000000000000"), false, null, clock, // partition-literal: test-shaped constructor default
                ReceiptHandle.DEFAULT_SECRET, null, null, EndpointStrategy.FLOCI, timing, moveTaskExecutor, null);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock, String receiptHandleSecret,
               Instance<RequestContext> requestContextInstance, IamService iamService,
               EndpointStrategy endpointStrategy, SqsTiming timing, ExecutorService moveTaskExecutor) {
        this(queueStore, messageStore, dedupStore, dedupIdentityStore, defaultVisibilityTimeout, maxMessageSize,
                baseUrl, regionResolver, clearFifoDeduplicationCacheOnPurge, snsService, clock, receiptHandleSecret,
                requestContextInstance, iamService, endpointStrategy, timing, moveTaskExecutor, null);
    }

    SqsService(StorageBackend<String, Queue> queueStore, StorageBackend<String, List<Message>> messageStore,
               StorageBackend<String, Map<String, Long>> dedupStore,
               StorageBackend<String, Map<String, Map<String, String>>> dedupIdentityStore,
               int defaultVisibilityTimeout, int maxMessageSize, String baseUrl,
               RegionResolver regionResolver, boolean clearFifoDeduplicationCacheOnPurge,
               SnsService snsService, Clock clock, String receiptHandleSecret,
               Instance<RequestContext> requestContextInstance, IamService iamService,
               EndpointStrategy endpointStrategy, SqsTiming timing, ExecutorService moveTaskExecutor,
               KmsService kmsService) {
        this.kmsService = kmsService;
        this.timing = timing;
        this.resetAdmission = new SqsResetAdmission(this::recoverResetState, timing);
        this.moveTaskExecutor = moveTaskExecutor;
        this.queueStore = queueStore;
        this.messageStore = messageStore;
        this.dedupStore = dedupStore;
        this.dedupIdentityStore = dedupIdentityStore;
        this.defaultVisibilityTimeout = defaultVisibilityTimeout;
        this.maxMessageSize = maxMessageSize;
        this.maxAllowedMessageSize = Math.max(AWS_MAXIMUM_MESSAGE_SIZE, maxMessageSize);
        this.baseUrl = baseUrl;
        this.endpointStrategy = endpointStrategy;
        this.regionResolver = regionResolver;
        this.clearFifoDeduplicationCacheOnPurge = clearFifoDeduplicationCacheOnPurge;
        this.snsService = snsService;
        this.clock = clock;
        this.receiptHandleSecret = receiptHandleSecret;
        this.requestContextInstance = requestContextInstance;
        this.iamService = iamService;
        this.moveTasksByHandle = new MoveTaskStore(clock);
        for (int i = 0; i < messagePersistenceLocks.length; i++) {
            messagePersistenceLocks[i] = new Object();
        }
        rekeyToAccountAndName(queueStore);
        rekeyToAccountAndName(messageStore);
        rekeyToAccountAndName(dedupStore);
        rekeyToAccountAndName(dedupIdentityStore);
        loadPersistedMessages();
        loadPersistedDedup();
        loadPersistedDedupIdentities();
    }

    /** One daemon thread per running move task. */
    static ExecutorService newMoveTaskExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "sqs-move-task");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    void stop() {
        moveTaskExecutor.shutdownNow();
        messagesByQueue.values().forEach(GuardedMessageQueue::close);
    }

    @Override
    public void beforeReset() {
        resetDrained = false;
        resetAdmission.pause();
        messagesByQueue.values().forEach(GuardedMessageQueue::signalChange);
        moveTaskCancellation.values().forEach(MoveTaskCancellation::request);
        resetAdmission.awaitDrained();
        resetDrained = true;
    }

    @Override
    public void afterReset() {
        try {
            // A prior service's clear may fail after the storage wipe but before our clear.
            // Rebuild from the authoritative stores only after all admitted operations drained.
            if (resetDrained && messageStore != null) {
                resetRecoveryRequired = true;
                recoverResetState();
            }
        } finally {
            resetDrained = false;
            resetAdmission.resume();
        }
    }

    private void recoverResetState() {
        if (!resetRecoveryRequired) {
            return;
        }
        synchronized (resetRecoveryLock) {
            if (resetRecoveryRequired) {
                clear();
                loadPersistedMessages();
                loadPersistedDedup();
                loadPersistedDedupIdentities();
                resetRecoveryRequired = false;
            }
        }
    }

    public void clear() {
        List<GuardedMessageQueue> removed;
        synchronized (messagesByQueue) {
            queueResetGeneration++;
            removed = new ArrayList<>(messagesByQueue.values());
            messagesByQueue.clear();
            pendingQueueLookups.clear();
        }
        removed.forEach(GuardedMessageQueue::close);
        redrivePolicyCache.clear();
        deduplicationCache.clear();
        deduplicationIdentityCache.clear();
        deduplicationLocks.clear();
        moveTaskCancellation.values().forEach(MoveTaskCancellation::request);
        moveTaskCancellation.clear();
        moveTasksByHandle.clear();
    }

    /** Drops the messages and deduplication state of the account's queues, and stops the move tasks out of them. */
    @Override
    public void purgeAccount(String accountId) {
        try (Operation operation = resetAdmission.enter()) {
            purgeAccountAdmitted(accountId);
        }
    }

    private void purgeAccountAdmitted(String accountId) {
        for (MoveTask task : moveTasksByHandle.values()) {
            if (accountId.equals(AwsArnUtils.accountOrDefault(task.sourceArn(), null))) {
                MoveTaskCancellation cancellation = moveTaskCancellation.remove(task.taskHandle());
                if (cancellation != null) {
                    // A move under way would otherwise deliver to a queue dropped below, and bring it back.
                    cancellation.requestAndAwaitMove();
                }
                moveTasksByHandle.remove(task.taskHandle());
            }
        }
        for (Map<String, ?> queueState : List.of(deduplicationCache, deduplicationIdentityCache,
                deduplicationLocks, redrivePolicyCache)) {
            queueState.keySet().removeIf(storageKey -> isQueueOf(accountId, storageKey));
        }
        List<GuardedMessageQueue> removed = new ArrayList<>();
        synchronized (messagesByQueue) {
            pendingQueueLookups.keySet().removeIf(storageKey -> isQueueOf(accountId, storageKey));
            messagesByQueue.entrySet().removeIf(queue -> isQueueOf(accountId, queue.getKey())
                    && removed.add(queue.getValue()));
        }
        // Last, so that a receive parked on one of the queues wakes up to find it gone.
        removed.forEach(GuardedMessageQueue::close);
    }

    private static boolean isQueueOf(String accountId, String storageKey) {
        return accountId.equals(queuePathAccount(storageKey));
    }

    /**
     * Moves entries stored under a longer queue path, as a base URL with a path of its own gave
     * them, to the {@code region::/<account>/<name>} key every lookup now uses. It runs in the
     * constructor, before any request can reach the stores. An account's entry whose destination
     * already holds a different value stays where it is, so none of its data is dropped.
     *
     * <p>An entry persisted before storage was account-scoped has no account prefix, so it first
     * moves to the account its queue path names. The lookups by queue URL read only that account's
     * entries, and the persisted messages and deduplication state are loaded by their
     * account-scoped key. One whose key the account already holds is dropped: left in place, it
     * would be listed as a queue of the default account.
     */
    private static <V> void rekeyToAccountAndName(StorageBackend<String, V> store) {
        if (store == null) {
            return;
        }
        AccountAwareStorageBackend.registerLegacyOwnerByKey(store,
                storedKey -> queuePathAccount(accountAndNameKey(storedKey)));
        if (store instanceof AccountAwareStorageBackend<V> aware) {
            aware.scanAllAccountsWithRawKeys().forEach((rawKey, value) -> {
                String storedKey = rawKey.substring(13);
                if (!hasLongerQueuePath(storedKey)) {
                    return;
                }
                String key = accountAndNameKey(storedKey);
                String accountId = rawKey.substring(0, 12);
                Optional<V> existing = aware.getForAccount(accountId, key);
                if (existing.isEmpty()) {
                    aware.putForAccount(accountId, key, value);
                } else if (!sameValue(existing.get(), value)) {
                    LOG.warnv("SQS entry {0} kept in place; {1} already holds a different value", rawKey, key);
                    return;
                }
                aware.deleteRaw(rawKey);
            });
            return;
        }
        for (String storedKey : new ArrayList<>(store.keys())) {
            if (!hasLongerQueuePath(storedKey)) {
                continue;
            }
            Optional<V> value = store.get(storedKey);
            if (value.isEmpty()) {
                continue;
            }
            String key = accountAndNameKey(storedKey);
            Optional<V> existing = store.get(key);
            if (existing.isEmpty()) {
                store.put(key, value.get());
            } else if (!sameValue(existing.get(), value.get())) {
                LOG.warnv("SQS entry {0} kept in place; {1} already holds a different value", storedKey, key);
                continue;
            }
            store.delete(storedKey);
        }
    }

    private static final ObjectMapper MIGRATION_MAPPER = JacksonConfig.jsonMapper();

    /** Whether two stored values hold the same data, compared as the storage layer serializes them. */
    private static boolean sameValue(Object a, Object b) {
        if (Objects.equals(a, b)) {
            return true;
        }
        try {
            return MIGRATION_MAPPER.valueToTree(a).equals(MIGRATION_MAPPER.valueToTree(b));
        } catch (IllegalArgumentException | JacksonException e) {
            LOG.debugv("SQS migration could not compare stored values: {0}", e.getMessage());
            return false;
        }
    }

    /** The account segment of a {@code region::/<account>/<name>} key, or null when it is not an account id. */
    private static String queuePathAccount(String key) {
        String path = key.substring(key.indexOf("::") + 2);
        String account = path.length() > 1 ? path.substring(1, Math.max(1, path.indexOf('/', 1))) : "";
        return account.matches("\\d{12}") ? account : null;
    }

    private static boolean hasLongerQueuePath(String storageKey) {
        return !accountAndNameKey(storageKey).equals(storageKey);
    }

    private static String accountAndNameKey(String storageKey) {
        int sep = storageKey.indexOf("::");
        if (sep < 0) {
            return storageKey;
        }
        return storageKey.substring(0, sep + 2) + accountAndName(storageKey.substring(sep + 2));
    }

    private void loadPersistedMessages() {
        if (messageStore == null) {
            return;
        }
        if (messageStore instanceof AccountAwareStorageBackend<List<Message>> aware) {
            aware.scanAllAccountsAsMap().forEach((key, msgs) ->
                    messagesByQueue.put(key, newMessageQueue(key, msgs)));
        } else {
            for (String key : messageStore.keys()) {
                messageStore.get(key).ifPresent(msgs ->
                        messagesByQueue.put(key,
                                newMessageQueue(key, msgs)));
            }
        }
    }

    private void loadPersistedDedup() {
        if (dedupStore == null) {
            return;
        }
        Instant now = clock.instant();
        if (dedupStore instanceof AccountAwareStorageBackend<Map<String, Long>> aware) {
            aware.scanAllAccountsAsMap().forEach((key, entries) -> loadDedupEntries(key, entries, now));
        } else {
            for (String key : dedupStore.keys()) {
                dedupStore.get(key).ifPresent(entries -> loadDedupEntries(key, entries, now));
            }
        }
    }

    private void loadDedupEntries(String key, Map<String, Long> entries, Instant now) {
        ConcurrentHashMap<String, Instant> active = new ConcurrentHashMap<>();
        entries.forEach((dedupId, expiryMs) -> {
            Instant expiry = Instant.ofEpochMilli(expiryMs);
            if (now.isBefore(expiry)) {
                active.put(dedupId, expiry);
            }
        });
        if (!active.isEmpty()) {
            deduplicationCache.put(key, active);
        }
    }

    private void loadPersistedDedupIdentities() {
        if (dedupIdentityStore == null) {
            return;
        }
        if (dedupIdentityStore instanceof AccountAwareStorageBackend<Map<String, Map<String, String>>> aware) {
            aware.scanAllAccountsAsMap().forEach(this::loadDedupIdentities);
        } else {
            for (String key : dedupIdentityStore.keys()) {
                dedupIdentityStore.get(key).ifPresent(identities -> loadDedupIdentities(key, identities));
            }
        }
    }

    private void loadDedupIdentities(String key, Map<String, Map<String, String>> entries) {
        ConcurrentHashMap<String, Instant> activeDedupEntries = deduplicationCache.get(key);
        if (activeDedupEntries == null) {
            return;
        }
        ConcurrentHashMap<String, DeduplicationIdentity> activeIdentities = new ConcurrentHashMap<>();
        entries.forEach((dedupKey, identityFields) -> {
            if (!activeDedupEntries.containsKey(dedupKey)) {
                return;
            }
            try {
                String messageId = identityFields.get("messageId");
                long sequenceNumber = Long.parseLong(identityFields.get("sequenceNumber"));
                if (messageId != null && !messageId.isBlank()) {
                    activeIdentities.put(dedupKey, new DeduplicationIdentity(messageId, sequenceNumber));
                }
            } catch (RuntimeException e) {
                LOG.warnv("Ignoring invalid FIFO deduplication identity for queue {0}, key {1}", key, dedupKey);
            }
        });
        if (!activeIdentities.isEmpty()) {
            deduplicationIdentityCache.put(key, activeIdentities);
        }
    }

    private GuardedMessageQueue getOrCreateQueue(String storageKey) {
        synchronized (messagesByQueue) {
            return messagesByQueue.computeIfAbsent(storageKey,
                    k -> newMessageQueue(k, List.of()));
        }
    }

    private GuardedMessageQueue newMessageQueue(String storageKey, List<Message> initial) {
        long generation = queueResetGeneration;
        Object persistenceLock = messagePersistenceLocks[Math.floorMod(storageKey.hashCode(),
                messagePersistenceLocks.length)];
        return new GuardedMessageQueue(initial, messageStore, storageKey, receiptHandleSecret,
                persistenceLock, () -> generation == queueResetGeneration, timing.clock());
    }

    private void persistDedup(String storageKey) {
        if (dedupStore == null) {
            return;
        }
        ConcurrentHashMap<String, Instant> dedupMap = deduplicationCache.get(storageKey);
        if (dedupMap == null) {
            dedupStore.delete(storageKey);
            return;
        }
        // Serialize snapshots, not the entire send. Otherwise a slow message write
        // also blocks sends for unrelated deduplication IDs.
        synchronized (dedupMap) {
            if (dedupMap.isEmpty()) {
                dedupStore.delete(storageKey);
            } else {
                Map<String, Long> serializable = new HashMap<>();
                dedupMap.forEach((id, expiry) -> serializable.put(id, expiry.toEpochMilli()));
                dedupStore.put(storageKey, serializable);
            }
        }
    }

    private void persistDedupIdentities(String storageKey) {
        if (dedupIdentityStore == null) {
            return;
        }
        ConcurrentHashMap<String, DeduplicationIdentity> identityMap = deduplicationIdentityCache.get(storageKey);
        if (identityMap == null) {
            dedupIdentityStore.delete(storageKey);
            return;
        }
        synchronized (identityMap) {
            if (identityMap.isEmpty()) {
                dedupIdentityStore.delete(storageKey);
            } else {
                Map<String, Map<String, String>> serializable = new HashMap<>();
                identityMap.forEach((dedupKey, identity) -> serializable.put(dedupKey, Map.of(
                        "messageId", identity.messageId(),
                        "sequenceNumber", Long.toString(identity.sequenceNumber()))));
                dedupIdentityStore.put(storageKey, serializable);
            }
        }
    }

    private Object deduplicationLock(String storageKey, String dedupKey) {
        StripedLocks locks = deduplicationLocks.computeIfAbsent(storageKey,
                key -> new StripedLocks(DEDUP_LOCK_STRIPES));
        return locks.lockFor(dedupKey);
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (String key : queueStore.keys()) {
            int sep = key.indexOf("::");
            if (sep < 0) {
                continue;
            }
            String region = key.substring(0, sep);
            Queue queue = queueStore.get(key).orElse(null);
            if (queue == null) {
                continue;
            }
            String account = queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId();
            String arn = AwsArnUtils.Arn.of("sqs", region, account, queue.getQueueName()).toString();
            resources.add(new ExplorerResource(
                    arn, "sqs:queue", "sqs",
                    region, account,
                    queue.getCreatedTimestamp() != null ? queue.getCreatedTimestamp() : timing.clock().instant(),
                    queue.getTags() != null ? queue.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("sqs:queue", "sqs", true));
    }

    public Queue createQueue(String queueName, Map<String, String> attributes, String region) {
        return createQueue(queueName, attributes, null, region);
    }

    public Queue createQueue(String queueName, Map<String, String> attributes, Map<String, String> tags, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return createQueueAdmitted(queueName, attributes, tags, region, AttributeValues.REQUESTED);
        }
    }

    /**
     * Creates a queue again for a stack that goes back to its last stable state. Its attributes are taken as
     * {@link #setFormerQueueAttributes} takes them.
     */
    public Queue recreateQueue(String queueName, Map<String, String> attributes, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return createQueueAdmitted(queueName, attributes, null, region, AttributeValues.FORMER);
        }
    }

    private Queue createQueueAdmitted(String queueName, Map<String, String> attributes, Map<String, String> tags,
                                      String region, AttributeValues values) {
        boolean fifoRequested = attributes != null && "true".equalsIgnoreCase(attributes.get("FifoQueue"));
        validateQueueName(queueName, fifoRequested);
        validateFifoQueueAttribute(attributes, fifoRequested);
        String accountId = regionResolver.getAccountId();
        String queueUrl = buildQueueUrl(region, accountId, queueName);
        String storageKey = regionKey(region, queueUrl);
        if (values == AttributeValues.REQUESTED) {
            SqsQueueAttributes.checkNames(attributes, fifoRequested);
            // An existing queue's values are compared below, so a limit that does not fit its scope is a conflict.
            SqsQueueAttributes.checkValues(attributes, queueStore.get(storageKey).isPresent() ? null : Map.of());
        }
        SqsQueueTags.checkAdded(queueName, Map.of(), tags);

        validateMaximumMessageSize(attributes);
        attributes = validateMessageRetentionPeriod(attributes);
        validateTimeoutAttributes(attributes);
        validatePolicy(attributes, values, true);
        if (values == AttributeValues.REQUESTED) {
            validateRedriveAllowPolicy(attributes);
        }
        String redrivePolicy = validateRedrivePolicy(attributes);
        attributes = compactRedrivePolicies(attributes);

        try (Lease lease = queueLifecycle.enter(storageKey)) {
            return createQueueLeased(queueName, fifoRequested, attributes, tags, values, redrivePolicy, region);
        }
    }

    /** With the queue's lease held, and the request's own values checked. */
    private Queue createQueueLeased(String queueName, boolean fifoRequested, Map<String, String> attributes,
                                    Map<String, String> tags, AttributeValues values, String redrivePolicy,
                                    String region) {
        String accountId = regionResolver.getAccountId();
        String queueUrl = buildQueueUrl(region, accountId, queueName);
        String storageKey = regionKey(region, queueUrl);

        // If queue already exists with same name, check for attribute conflicts
        Queue existing = queueStore.get(storageKey).orElse(null);
        if (existing != null) {
            if (attributes != null && !attributes.isEmpty()) {
                Set<String> readOnlyAttrs = Set.of("QueueArn", "CreatedTimestamp", "LastModifiedTimestamp",
                        "ApproximateNumberOfMessages", "ApproximateNumberOfMessagesNotVisible",
                        "ApproximateNumberOfMessagesDelayed");
                // A queue saved by an earlier build can hold a non-compact policy; compare compact forms.
                Map<String, String> effective = new LinkedHashMap<>(compactRedrivePolicies(existing.getAttributes()));
                applyDerivedAttributes(effective);
                for (Map.Entry<String, String> entry : attributes.entrySet()) {
                    if (readOnlyAttrs.contains(entry.getKey())) {
                        continue;
                    }
                    String storedValue = effective.get(entry.getKey());
                    String requested = entry.getValue();
                    if (existing.isFifo()) {
                        storedValue = effectiveFifoSetting(entry.getKey(), storedValue);
                        requested = effectiveFifoSetting(entry.getKey(), requested);
                    }
                    // The effective MaximumMessageSize is canonical ("1024"); canonicalise the
                    // already-validated request too so "01024" is not a conflict with itself,
                    // and an empty value maps to the same default the effective map reports.
                    if ("MaximumMessageSize".equals(entry.getKey())) {
                        requested = String.valueOf(parseMaxMessageSize(requested));
                    }
                    if (storedValue != null && !storedValue.equals(requested)
                            && !("Policy".equals(entry.getKey())
                                    && SqsQueueAttributes.samePolicy(storedValue, requested))) {
                        throw queueExistsWithOther("attribute " + entry.getKey());
                    }
                }
            }
            if (tags != null && !tags.isEmpty() && !tags.equals(existing.getTags())) {
                // AWS ends this message with a space.
                throw queueExistsWithOther("tags ");
            }
            getOrCreateQueue(storageKey).activity().accessed();
            return withCurrentQueueUrl(existing, region);
        }

        requireDeadLetterTarget(redrivePolicy, fifoRequested, region);
        requireRedrivePermission(redrivePolicy,
                regionResolver.buildArn("sqs", region, accountId, queueName), region);
        if (values == AttributeValues.REQUESTED) {
            SqsQueueAttributes.checkValues(attributes, Map.of());
        }
        Queue queue = new Queue(queueName, queueUrl);
        Instant createdAt = timing.clock().instant();
        queue.setCreatedTimestamp(createdAt);
        queue.setLastModifiedTimestamp(createdAt);
        queue.setAccountId(regionResolver.getAccountId());
        if (attributes != null) {
            queue.getAttributes().putAll(attributes);
            queue.setPolicyPrincipalIds(PolicyPrincipalIds.keptBy(iamService, attributes.get("Policy")));
        }
        if (tags != null) {
            queue.getTags().putAll(tags);
        }
        // Set default attributes
        queue.getAttributes().putIfAbsent("VisibilityTimeout", String.valueOf(defaultVisibilityTimeout));
        queue.getAttributes().putIfAbsent("MaximumMessageSize", String.valueOf(maxMessageSize));
        queue.getAttributes().putIfAbsent("DelaySeconds", "0");
        queue.getAttributes().putIfAbsent("ReceiveMessageWaitTimeSeconds", "0");
        queue.getAttributes().putIfAbsent("MessageRetentionPeriod", "345600");
        if (queue.isFifo()) {
            if (attributes != null && attributes.containsKey("ContentBasedDeduplication") && "true".equals(attributes.get("ContentBasedDeduplication"))) {
                queue.getAttributes().putIfAbsent("ContentBasedDeduplication", "true");
            } else {
                queue.getAttributes().putIfAbsent("ContentBasedDeduplication", "false");
            }
        }

        queueStore.put(storageKey, queue);
        getOrCreateQueue(storageKey).activity().accessed();
        LOG.infov("Created {0} queue: {1} in region {2}", queue.isFifo() ? "FIFO" : "standard", queueName, region);
        return queue;
    }

    private static AwsException queueExistsWithOther(String what) {
        return new AwsException("QueueAlreadyExists",
                "A queue already exists with the same name and a different value for " + what, 400);
    }

    private static String effectiveFifoSetting(String name, String value) {
        if (value != null && !value.isEmpty()) {
            return value;
        }
        return switch (name) {
            case "DeduplicationScope" -> "queue";
            case "FifoThroughputLimit" -> "perQueue";
            default -> value;
        };
    }

    /** A FIFO queue takes only {@code FifoQueue=true}. A standard one has no such attribute, so even {@code false} is refused. */
    private static void validateFifoQueueAttribute(Map<String, String> attributes, boolean fifo) {
        if (attributes == null || !attributes.containsKey("FifoQueue")) {
            return;
        }
        if (!fifo) {
            throw new AwsException("InvalidAttributeName", "Unknown Attribute FifoQueue.", 400);
        }
        if (!"true".equalsIgnoreCase(attributes.get("FifoQueue"))) {
            throw new AwsException("InvalidAttributeValue",
                    "Invalid value for the parameter FifoQueue. Reason: Modifying queue type is not supported.", 400);
        }
    }

    private static void validateQueueName(String queueName, boolean fifoRequested) {
        if (queueName == null) {
            throw new AwsException("InvalidParameterValue",
                    "Value for parameter QueueName is invalid. Reason: Must specify a queue name.", 400);
        }
        if (queueName.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "Queue name cannot be empty", 400);
        }
        boolean allowed = AwsArnShapes.isSqsQueueName(queueName);
        if (fifoRequested && !(allowed && queueName.endsWith(".fifo"))) {
            throw new AwsException("InvalidParameterValue",
                    "The name of a FIFO queue can only include alphanumeric characters, hyphens, or underscores, "
                            + "must end with .fifo suffix and be 1 to 80 in length.", 400);
        }
        // The dot in .fifo is only allowed in a FIFO queue's name.
        if (!allowed || (!fifoRequested && queueName.endsWith(".fifo"))) {
            throw new AwsException("InvalidParameterValue",
                    "Can only include alphanumeric characters, hyphens, or underscores. 1 to 80 in length", 400);
        }
    }

    public void deleteQueue(String queueUrl, String region) {
        try (Operation operation = resetAdmission.enter()) {
            deleteQueueAdmitted(queueUrl, null, region);
        }
    }

    /**
     * Deletes a queue that whoever created it can't finish, unless it has gone by now. It goes by the time of its
     * create: someone may have deleted it meanwhile and made another one of its name.
     */
    public void deleteCreated(Queue created, String region) {
        try (Operation operation = resetAdmission.enter()) {
            deleteQueueAdmitted(created.getQueueUrl(), created, region);
        }
    }

    /** Whether {@code created} has gone since its create, whether or not another one has its name. */
    public boolean hasGone(Queue created, String region) {
        return queueStore.get(regionKey(region, created.getQueueUrl()))
                .filter(stored -> created.getCreatedTimestamp().equals(stored.getCreatedTimestamp())).isEmpty();
    }

    /** Deletes the queue of that URL, or, where {@code created} is given, that one alone. */
    private void deleteQueueAdmitted(String queueUrl, Queue created, String region) {
        String storageKey = regionKey(region, queueUrl);
        try (Lease lease = queueLifecycle.enter(storageKey)) {
            if (created != null && hasGone(created, region)) {
                return;
            }
            deleteQueueLeased(queueUrl, storageKey);
        }
    }

    private void deleteQueueLeased(String queueUrl, String storageKey) {
        if (queueStore.get(storageKey).isEmpty()) {
            throw new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                    "The specified queue does not exist.", 400);
        }
        queueStore.delete(storageKey);
        redrivePolicyCache.remove(storageKey);
        GuardedMessageQueue removed;
        synchronized (messagesByQueue) {
            pendingQueueLookups.remove(storageKey);
            removed = messagesByQueue.remove(storageKey);
        }
        if (removed != null) {
            removed.close();
        }
        deduplicationCache.remove(storageKey);
        deduplicationIdentityCache.remove(storageKey);
        deduplicationLocks.remove(storageKey);
        if (messageStore != null) {
            messageStore.delete(storageKey);
        }
        if (dedupStore != null) {
            dedupStore.delete(storageKey);
        }
        if (dedupIdentityStore != null) {
            dedupIdentityStore.delete(storageKey);
        }
        LOG.infov("Deleted queue: {0}", queueUrl);
    }

    public List<Queue> listQueues(String namePrefix, String region) {
        String prefix = region + "::";
        List<Queue> queues;
        if (namePrefix == null || namePrefix.isEmpty()) {
            queues = queueStore.scan(key -> key.startsWith(prefix));
        } else {
            queues = queueStore.scan(key -> {
                if (!key.startsWith(prefix)) {
                    return false;
                }
                String queueUrl = key.substring(prefix.length());
                String name = queueUrl.substring(queueUrl.lastIndexOf('/') + 1);
                return name.startsWith(namePrefix);
            });
        }
        queues.forEach(q -> withCurrentQueueUrl(q, region));
        return queues;
    }

    /**
     * ListQueues with AWS paging: without {@code maxResults} the response holds at most 1,000
     * queues and never a token; with it, a token is returned only while more queues remain.
     * Queues are ordered by name so consecutive pages neither skip nor repeat a queue.
     */
    public PaginatedResult<Queue> listQueues(String namePrefix, Integer maxResults, String nextToken,
                                             String region) {
        int limit = listLimit(maxResults);
        return pageByName(listQueues(namePrefix, region), Queue::getQueueName, limit, maxResults, nextToken,
                LIST_QUEUES_TOKEN_NAMESPACE);
    }

    /**
     * ListDeadLetterSourceQueues with the same paging as ListQueues: without {@code maxResults} the response
     * holds at most 1,000 source queues and never a token. Queues are ordered by name, and a token belongs to
     * the dead-letter queue it was issued for.
     */
    public PaginatedResult<String> listDeadLetterSourceQueues(String queueUrl, Integer maxResults,
                                                              String nextToken, String region) {
        int limit = listLimit(maxResults);
        List<String> sources = listDeadLetterSourceQueues(queueUrl, region);
        return pageByName(sources, url -> url.substring(url.lastIndexOf('/') + 1), limit, maxResults, nextToken,
                LIST_DEAD_LETTER_SOURCES_TOKEN_NAMESPACE + ":" + queueUrl);
    }

    private static <T> PaginatedResult<T> pageByName(List<T> items, Function<T, String> name, int limit,
                                                     Integer maxResults, String nextToken, String namespace) {
        PaginatedResult<T> page = Pagination.paginate(items, name, limit, nextToken, namespace,
                token -> new AwsException("InvalidParameterValue", "Invalid or expired next token.", 400));
        if (maxResults == null || maxResults == 0) {
            return new PaginatedResult<>(page.items(), null);
        }
        return page;
    }

    // SQS takes a MaxResults of 0 as none.
    private static int listLimit(Integer maxResults) {
        if (maxResults != null && (maxResults < 0 || maxResults > MAX_LIST_QUEUES_RESULTS)) {
            throw new AwsException("InvalidParameterValue",
                    "Value for parameter MaxResults is invalid. Reason: MaxResults must be an integer between 1 and "
                            + MAX_LIST_QUEUES_RESULTS + ".", 400);
        }
        return maxResults != null && maxResults > 0 ? maxResults : MAX_LIST_QUEUES_RESULTS;
    }

    public String getQueueUrl(String queueName, String region) {
        return getQueueUrl(queueName, region, null);
    }

    /**
     * The URL of the named queue in the caller's account, or in {@code ownerAccountId}'s when GetQueueUrl names one
     * (QueueOwnerAWSAccountId). Whether the caller may see another account's queue is authorized before this, against
     * that queue's ARN; an owner that is not an account id has no such queue.
     */
    public String getQueueUrl(String queueName, String region, String ownerAccountId) {
        boolean named = ownerAccountId != null && !ownerAccountId.isEmpty();
        if (!AwsArnShapes.isSqsQueueName(queueName)
                || named && !ownerAccountId.matches("\\d{12}")) {
            throw new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                    "The specified queue does not exist for this wsdl version.", 400);
        }
        String accountId = named ? ownerAccountId : regionResolver.getAccountId();
        String queueUrl = buildQueueUrl(region, accountId, queueName);
        String storageKey = regionKey(region, queueUrl);
        // Look the queue up in the account its URL names, as a by-URL operation does, not in the caller's.
        if (getQueueByUrl(storageKey, queueUrl).isEmpty()) {
            throw new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                    "The specified queue does not exist for this wsdl version.", 400);
        }
        return queueUrl;
    }

    public void requireQueue(String queueUrl, String region) {
        if (!queueExists(queueUrl, region)) {
            throw nonExistentQueue();
        }
    }

    public static void requireMessageBody(String body) {
        if (body == null || body.isEmpty()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter MessageBody.", 400);
        }
    }

    public static void requireBatchEntryBody(String body, int position) {
        String parameter = "SendMessageBatchRequestEntry." + position + ".MessageBody";
        if (body == null) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + parameter + ".", 400);
        }
        if (body.isEmpty()) {
            throw new AwsException("EmptyValue", "No Value Found for " + parameter + ".", 400);
        }
    }

    /** Whether the caller's account has a queue of that name in the Region. */
    public boolean hasQueue(String queueName, String region) {
        return queueExists(buildQueueUrl(region, regionResolver.getAccountId(), queueName), region);
    }

    public boolean queueExists(String queueUrl, String region) {
        return getQueueByUrl(regionKey(region, queueUrl), queueUrl).isPresent();
    }

    public Map<String, String> getQueueAttributes(String queueUrl, List<String> attributeNames, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return getQueueAttributesAdmitted(queueUrl, attributeNames, region);
        }
    }

    private Map<String, String> getQueueAttributesAdmitted(String queueUrl, List<String> attributeNames,
                                                           String region) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = getQueueByUrl(storageKey, queueUrl).orElseThrow(SqsService::nonExistentQueue);
        SqsQueueAttributes.checkRequested(attributeNames);

        Map<String, String> attrs = new LinkedHashMap<>(queue.getAttributes());
        attrs.computeIfPresent("Policy", (name, policy) -> shownPolicy(queue).orElse(policy));
        // Add computed attributes.
        attrs.put("QueueArn", ownedQueueArn(queue, region));
        attrs.put("CreatedTimestamp", String.valueOf(queue.getCreatedTimestamp().getEpochSecond()));
        attrs.put("LastModifiedTimestamp", String.valueOf(queue.getLastModifiedTimestamp().getEpochSecond()));

        GuardedMessageQueue messages = unexpiredMessages(storageKey, queue);
        // AWS: a GetQueueAttributes call activates the queue, so CloudWatch reports it again.
        messages.activity().accessed();
        GuardedMessageQueue.MessageCounts counts = messages.messageCounts();
        attrs.put("ApproximateNumberOfMessages", String.valueOf(counts.visible()));
        attrs.put("ApproximateNumberOfMessagesNotVisible", String.valueOf(counts.inFlight()));
        attrs.put("ApproximateNumberOfMessagesDelayed", String.valueOf(counts.delayed()));

        applyDerivedAttributes(attrs);

        if (attributeNames == null || attributeNames.contains("All")) {
            return attrs;
        }
        Map<String, String> filtered = new LinkedHashMap<>();
        for (String name : attributeNames) {
            if (attrs.containsKey(name)) {
                filtered.put(name, attrs.get(name));
            }
        }
        return filtered;
    }

    /**
     * The values of {@code names} to give the queue back after a stack update that failed ({@link
     * #restoreQueueAttributes}). One the queue reports as its default alone, without storing it, is empty, which takes
     * it off again; a retention period is never empty.
     */
    public Map<String, String> attributesToRestore(String queueUrl, Collection<String> names, String region) {
        Map<String, String> reported = getQueueAttributes(queueUrl, List.of("All"), region);
        Set<String> stored = getQueueByUrl(regionKey(region, queueUrl), queueUrl)
                .orElseThrow(SqsService::nonExistentQueue).getAttributes().keySet();
        Map<String, String> values = new LinkedHashMap<>();
        for (String name : names) {
            boolean held = stored.contains(name) || "MessageRetentionPeriod".equals(name);
            values.put(name, held ? reported.getOrDefault(name, "") : "");
        }
        return values;
    }

    /**
     * Fills in the attributes reported on read but not necessarily stored. Shared by
     * GetQueueAttributes and the CreateQueue conflict check so the two cannot drift.
     */
    private void applyDerivedAttributes(Map<String, String> attrs) {
        // Derived at read time and never stored, so it cannot go stale behind a
        // KmsMasterKeyId that was later cleared. A KMS key always wins; otherwise an
        // explicit SqsManagedSseEnabled stands, and a queue with neither reports the AWS
        // default. What AWS does with a queue whose KMS key is cleared is not documented
        // crisply, so reverting to the default is a choice, not a copied behaviour.
        if (hasKmsMasterKey(attrs)) {
            attrs.put("SqsManagedSseEnabled", "false");
        } else {
            attrs.putIfAbsent("SqsManagedSseEnabled", "true");
        }
        attrs.putIfAbsent("VisibilityTimeout", String.valueOf(defaultVisibilityTimeout));
        // Report the size that SendMessage actually enforces. A queue stored before the
        // range existed can carry a value above the ceiling, and advertising it would
        // promise a payload the send path then rejects.
        attrs.put("MaximumMessageSize",
                String.valueOf(parseMaxMessageSize(attrs.get("MaximumMessageSize"))));
        attrs.putIfAbsent("DelaySeconds", "0");
        attrs.putIfAbsent("ReceiveMessageWaitTimeSeconds", "0");
        attrs.putIfAbsent("MessageRetentionPeriod", "345600");
        if ("true".equalsIgnoreCase(attrs.get("FifoQueue"))) {
            attrs.putIfAbsent("DeduplicationScope", "queue");
            attrs.putIfAbsent("FifoThroughputLimit", "perQueue");
        }
    }

    /**
     * Resolves the principal of the in-flight request. Only the SQS protocol handlers may call this,
     * because only there is the request scope known to belong to a real SendMessage caller. Internal
     * producers (SNS, S3 notifications, EventBridge...) run on someone else's request thread and must
     * not inherit that identity: they pass an explicit senderId or get the queue owner by default.
     */
    public String resolveCallerSenderId(String queueUrl) {
        if (requestContextInstance != null) {
            try {
                RequestContext ctx = requestContextInstance.get();
                if (ctx != null) {
                    String akid = ctx.getAccessKeyId();
                    if (akid != null && iamService != null) {
                        Optional<String> principalId = iamService.resolveCallerUserId(akid, ctx.getSessionToken());
                        if (principalId.isPresent()) {
                            return principalId.get();
                        }
                    }
                    if (ctx.getAccountId() != null) {
                        return ctx.getAccountId();
                    }
                }
            } catch (RuntimeException ignored) {
                // outside request scope or unsatisfied bean resolution, fall through to default
            }
        }
        return senderIdFor(queueUrl);
    }

    public Message sendMessage(String queueUrl, String body, Integer delaySeconds, String region) {
        return sendMessage(queueUrl, body, delaySeconds, null, null, region);
    }

    public Message sendMessage(String queueUrl, String body, Integer delaySeconds,
                               String messageGroupId, String messageDeduplicationId,
                               String region) {
        return sendMessage(queueUrl, body, delaySeconds, messageGroupId, messageDeduplicationId, null, region);
    }

    public Message sendMessage(String queueUrl, String body, Integer delaySeconds,
                               String messageGroupId, String messageDeduplicationId,
                               Map<String, MessageAttributeValue> messageAttributes,
                               String region) {
        return sendMessage(queueUrl, body, delaySeconds, messageGroupId, messageDeduplicationId,
                messageAttributes, null, region);
    }

    public Message sendMessage(String queueUrl, String body, Integer delaySeconds,
                               String messageGroupId, String messageDeduplicationId,
                               Map<String, MessageAttributeValue> messageAttributes,
                               List<SqsSystemAttributes.Attribute> systemAttributes,
                               String region) {
        return sendMessage(queueUrl, body, delaySeconds, messageGroupId, messageDeduplicationId,
                messageAttributes, systemAttributes, null, region);
    }

    public Message sendMessage(String queueUrl, String body, Integer delaySeconds,
                               String messageGroupId, String messageDeduplicationId,
                               Map<String, MessageAttributeValue> messageAttributes,
                               List<SqsSystemAttributes.Attribute> systemAttributes,
                               String senderId,
                               String region) {
        try (Operation operation = resetAdmission.enter()) {
            return sendMessageAdmitted(queueUrl, body, delaySeconds, messageGroupId, messageDeduplicationId,
                    messageAttributes, systemAttributes, senderId, region);
        }
    }

    private Message sendMessageAdmitted(String queueUrl, String body, Integer delaySeconds,
                                        String messageGroupId, String messageDeduplicationId,
                                        Map<String, MessageAttributeValue> messageAttributes,
                                        List<SqsSystemAttributes.Attribute> systemAttributes,
                                        String senderId,
                                        String region) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = getQueueByUrl(storageKey, queueUrl)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));

        int queueMaxMessageSize = parseMaxMessageSize(queue.getAttributes().get("MaximumMessageSize"));
        int totalSize = computeMessageSize(body, messageAttributes);
        if (totalSize > queueMaxMessageSize) {
            throw new AwsException("InvalidParameterValue",
                    "One or more parameters are invalid. " +
                            "Reason: Message must be shorter than " + queueMaxMessageSize + " bytes.", 400);
        }
        SqsSystemAttributes.checkSize(systemAttributes);
        checkBodyCharacters(body);
        String kmsKey = queueKey(queue, region).map(QueueKey::keyArn).orElse(null);

        if (delaySeconds != null && (delaySeconds < 0 || delaySeconds > MAX_DELAY_SECONDS)) {
            throw new AwsException("InvalidParameterValue",
                    "Value " + delaySeconds + " for parameter DelaySeconds is invalid. "
                            + "Reason: Must be >= 0 and <= " + MAX_DELAY_SECONDS + ".", 400);
        }

        rejectFifoMessageDelay(queue, delaySeconds, false);
        SqsSystemAttributes.validate(systemAttributes);
        String awsTraceHeader = SqsSystemAttributes.traceHeader(systemAttributes);

        int queueDelaySeconds = parseNonNegativeSecondsAttribute(queue.getAttributes().get("DelaySeconds"));
        String effectiveSenderId = senderId != null ? senderId : senderIdFor(queueUrl);

        // FIFO queues use the queue-level delay; standard queues honor a per-message value.
        int effectiveDelaySeconds;
        if (queue.isFifo()) {
            effectiveDelaySeconds = queueDelaySeconds;
        } else {
            effectiveDelaySeconds = (delaySeconds != null) ? delaySeconds : queueDelaySeconds;
        }

        // FIFO queue validation
        if (queue.isFifo()) {
            checkFifoIds(queue, new FifoIds(messageGroupId, messageDeduplicationId), false);
            String dedupId = messageDeduplicationId != null ? messageDeduplicationId : Digests.sha256Hex(body);

            // Check deduplication window: atomic putIfAbsent to avoid race condition.
            // When DeduplicationScope=messageGroup, dedup is scoped per MessageGroupId,
            // so two messages with the same MessageDeduplicationId in different groups
            // are not duplicates and must both be accepted.
            boolean groupScoped = "messageGroup".equalsIgnoreCase(
                    queue.getAttributes().get("DeduplicationScope"));
            // Use NUL as the delimiter: it is outside the SQS-allowed character set for
            // MessageGroupId/MessageDeduplicationId, so the composite key is unambiguous.
            String dedupCacheKey = groupScoped ? messageGroupId + "\0" + dedupId : dedupId;
            ConcurrentHashMap<String, Instant> dedupMap = deduplicationCache.computeIfAbsent(storageKey, k -> new ConcurrentHashMap<>());
            cleanupDeduplicationCache(storageKey);
            synchronized (deduplicationLock(storageKey, dedupCacheKey)) {
                Instant now = clock.instant();
                Instant expiry = now.plusSeconds(DEDUP_WINDOW_SECONDS);
                Instant previous = dedupMap.putIfAbsent(dedupCacheKey, expiry);
                if (previous != null && !now.isBefore(previous)) {
                    dedupMap.replace(dedupCacheKey, previous, expiry);
                    ConcurrentHashMap<String, DeduplicationIdentity> identities =
                            deduplicationIdentityCache.get(storageKey);
                    if (identities != null) {
                        identities.remove(dedupCacheKey);
                    }
                    previous = null;
                }
                if (previous != null && now.isBefore(previous)) {
                    // Duplicate within window: keep the original messageId and
                    // sequenceNumber but compute response MD5s from this request's
                    // body and attributes, otherwise SDK clients (which validate
                    // MD5 against what they sent) reject the response.
                    ConcurrentHashMap<String, DeduplicationIdentity> identities =
                            deduplicationIdentityCache.get(storageKey);
                    DeduplicationIdentity identity = identities == null ? null : identities.get(dedupCacheKey);
                    if (identity == null) {
                        Message existing = getOrCreateQueue(storageKey).findByDeduplicationId(
                                dedupId, groupScoped ? messageGroupId : null);
                        if (existing != null) {
                            identity = new DeduplicationIdentity(
                                    existing.getMessageId(), existing.getSequenceNumber());
                            deduplicationIdentityCache.computeIfAbsent(storageKey, k -> new ConcurrentHashMap<>())
                                    .putIfAbsent(dedupCacheKey, identity);
                            persistDedupIdentities(storageKey);
                        }
                    }
                    // The original message may have been received and deleted, but SQS
                    // continues tracking the deduplication ID for the full interval.
                    // Return the original identity without re-enqueueing a message.
                    Message response = new Message(body, timing.clock().instant());
                    response.setSenderId(effectiveSenderId);
                    if (identity != null) {
                        response.setMessageId(identity.messageId());
                        response.setSequenceNumber(identity.sequenceNumber());
                    } else {
                        response.setSequenceNumber(sequenceCounter.incrementAndGet());
                    }
                    response.setMessageGroupId(messageGroupId);
                    response.setMessageDeduplicationId(dedupId);
                    if (messageAttributes != null && !messageAttributes.isEmpty()) {
                        response.getMessageAttributes().putAll(messageAttributes);
                        response.updateMd5OfMessageAttributes();
                    }
                    getOrCreateQueue(storageKey).activity().sent(totalSize, true);
                    return response;
                }

                Message message;
                GuardedMessageQueue messages;
                try {
                    persistDedup(storageKey);
                    Instant sentAt = timing.clock().instant();
                    message = new Message(body, sentAt);
                    message.setSenderId(effectiveSenderId);
                    message.setMessageGroupId(messageGroupId);
                    message.setMessageDeduplicationId(dedupId);
                    message.setSequenceNumber(sequenceCounter.incrementAndGet());
                    message.setAwsTraceHeader(awsTraceHeader);
                    message.setKmsKey(kmsKey);
                    if (effectiveDelaySeconds > 0) {
                        message.setVisibleAt(sentAt.plusSeconds(effectiveDelaySeconds));
                    }
                    if (messageAttributes != null && !messageAttributes.isEmpty()) {
                        message.getMessageAttributes().putAll(messageAttributes);
                        message.updateMd5OfMessageAttributes();
                    }
                    messages = getOrCreateQueue(storageKey);
                    messages.addMessage(message);
                } catch (RuntimeException exception) {
                    dedupMap.remove(dedupCacheKey, expiry);
                    try {
                        persistDedup(storageKey);
                    } catch (RuntimeException cleanupFailure) {
                        if (cleanupFailure != exception) {
                            exception.addSuppressed(cleanupFailure);
                        }
                    }
                    throw exception;
                }
                messages.activity().sent(totalSize, false);
                deduplicationIdentityCache.computeIfAbsent(storageKey, k -> new ConcurrentHashMap<>())
                        .putIfAbsent(dedupCacheKey,
                                new DeduplicationIdentity(message.getMessageId(), message.getSequenceNumber()));
                persistDedupIdentities(storageKey);
                LOG.debugv("Sent FIFO message {0} to queue {1}, group={2}, seq={3}",
                        message.getMessageId(), queueUrl, messageGroupId, message.getSequenceNumber());
                LOG.tracev("Sent message {0} to queue {1} body={2} attributes={3}",
                        message.getMessageId(), queueUrl, body, message.getMessageAttributes());
                return message;
            }
        }

        // What AWS answers to an empty one is not recorded, so it counts as none.
        if (messageDeduplicationId != null && !messageDeduplicationId.isEmpty()) {
            throw new StandardQueueDeduplicationIdException(messageDeduplicationId);
        }

        // Standard queue. MessageGroupId is retained for ReceiveMessage to
        // return (fair queues); it has no effect on standard-queue delivery.
        Instant sentAt = timing.clock().instant();
        Message message = new Message(body, sentAt);
        message.setSenderId(effectiveSenderId);
        message.setMessageGroupId(messageGroupId);
        message.setAwsTraceHeader(awsTraceHeader);
        message.setKmsKey(kmsKey);
        if (effectiveDelaySeconds > 0) {
            message.setVisibleAt(sentAt.plusSeconds(effectiveDelaySeconds));
        }
        if (messageAttributes != null && !messageAttributes.isEmpty()) {
            message.getMessageAttributes().putAll(messageAttributes);
            message.updateMd5OfMessageAttributes();
        }

        GuardedMessageQueue messages = getOrCreateQueue(storageKey);
        messages.addMessage(message);
        messages.activity().sent(totalSize, false);
        LOG.debugv("Sent message {0} to queue {1}", message.getMessageId(), queueUrl);
        LOG.tracev("Sent message {0} to queue {1} body={2} attributes={3}",
                message.getMessageId(), queueUrl, body, message.getMessageAttributes());
        return message;
    }

    private int parseMaxMessageSize(String value) {
        if (value == null || value.isEmpty()) {
            return maxMessageSize;
        }
        try {
            return Math.min(maxAllowedMessageSize,
                    Math.max(MIN_MAXIMUM_MESSAGE_SIZE, Integer.parseInt(value.trim())));
        } catch (NumberFormatException ignored) {
            return maxMessageSize;
        }
    }

    /**
     * Reject a MaximumMessageSize outside the range AWS accepts, on CreateQueue and
     * SetQueueAttributes alike. An empty value on SetQueueAttributes resets the attribute
     * and is left to the caller.
     */
    private void validateMaximumMessageSize(Map<String, String> attributes) {
        if (attributes == null) {
            return;
        }
        String value = attributes.get("MaximumMessageSize");
        if (value == null || value.isEmpty()) {
            return;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException ignored) {
            throw invalidMaximumMessageSize();
        }
        if (parsed < MIN_MAXIMUM_MESSAGE_SIZE || parsed > maxAllowedMessageSize) {
            throw invalidMaximumMessageSize();
        }
    }

    /** AWS stores a valid value in canonical form, so "060" and "+60" read back as "60". */
    private static Map<String, String> validateMessageRetentionPeriod(Map<String, String> attributes) {
        if (attributes == null || !attributes.containsKey("MessageRetentionPeriod")) {
            return attributes;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(attributes.get("MessageRetentionPeriod"));
        } catch (NumberFormatException ignored) {
            throw invalidMessageRetentionPeriod();
        }
        if (parsed < MIN_MESSAGE_RETENTION_PERIOD_SECONDS || MAX_MESSAGE_RETENTION_PERIOD_SECONDS < parsed) {
            throw invalidMessageRetentionPeriod();
        }
        Map<String, String> normalized = new HashMap<>(attributes);
        normalized.put("MessageRetentionPeriod", String.valueOf(parsed));
        return normalized;
    }

    private static final ObjectMapper STRICT_JSON_MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /** An integer from 1 to 1000, leading zeros included. */
    private static final Pattern MAX_RECEIVE_COUNT = Pattern.compile("0*([1-9]\\d{0,2}|1000)");

    /**
     * AWS stores RedrivePolicy and RedriveAllowPolicy as compact JSON, so a document sent with
     * whitespace (a trailing newline, pretty-printing) reads back without it. It stores a RedrivePolicy's
     * maxReceiveCount as a number, also when it was sent as a string. A value that is not a JSON object
     * is left as supplied.
     */
    private static Map<String, String> compactRedrivePolicies(Map<String, String> attributes) {
        if (attributes == null) {
            return null;
        }
        Map<String, String> compacted = attributes;
        for (String name : List.of("RedrivePolicy", "RedriveAllowPolicy")) {
            String value = attributes.get(name);
            if (value == null || value.isEmpty()) {
                continue;
            }
            String compact;
            try {
                JsonNode document = STRICT_JSON_MAPPER.readTree(value);
                if (document == null || !document.isObject()) {
                    continue;
                }
                if ("RedrivePolicy".equals(name)) {
                    JsonNode count = document.path("maxReceiveCount");
                    if (count.isString() && MAX_RECEIVE_COUNT.matcher(count.asString()).matches()) {
                        ((ObjectNode) document).put("maxReceiveCount", Integer.parseInt(count.asString()));
                    }
                }
                compact = STRICT_JSON_MAPPER.writeValueAsString(document);
            } catch (JacksonException ignored) {
                continue;
            }
            if (!compact.equals(value)) {
                if (compacted == attributes) {
                    compacted = new HashMap<>(attributes);
                }
                compacted.put(name, compact);
            }
        }
        return compacted;
    }

    private static void validateTimeoutAttributes(Map<String, String> attributes) {
        validateSecondsAttribute(attributes, "DelaySeconds", MAX_DELAY_SECONDS);
        validateSecondsAttribute(attributes, "VisibilityTimeout", MAX_VISIBILITY_TIMEOUT_SECONDS);
        validateSecondsAttribute(attributes, "ReceiveMessageWaitTimeSeconds", MAX_RECEIVE_WAIT_TIME_SECONDS);
    }

    private static void validateSecondsAttribute(Map<String, String> attributes, String name, int max) {
        String value = attributes == null ? null : attributes.get(name);
        // An empty value is how a CloudFormation update resets the attribute.
        if (value == null || value.isEmpty()) {
            return;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            parsed = -1;
        }
        if (parsed < 0 || max < parsed) {
            throw new AwsException("InvalidAttributeValue",
                    "Invalid value for the parameter " + name + ".", 400);
        }
    }

    /**
     * Where the attributes of a write come from. SQS checks the form of {@code REQUESTED} ones. {@code FORMER} ones are
     * those of a stack's last stable state, {@code RESTORED} ones what the queue had before an update that failed; both
     * can be from before a check. Of the three, only {@code RESTORED} ones are not asked for a right again.
     */
    private enum AttributeValues { REQUESTED, FORMER, RESTORED }

    private static void validatePolicy(Map<String, String> attributes, AttributeValues values, boolean creating) {
        String value = attributes == null ? null : attributes.get("Policy");
        // An empty value removes the policy.
        if (value == null || value.isEmpty()) {
            return;
        }
        JsonNode policy;
        try {
            policy = STRICT_JSON_MAPPER.readTree(value);
        } catch (JacksonException ignored) {
            throw invalidPolicy();
        }
        if (!policy.isObject()) {
            throw invalidPolicy();
        }
        // One stored before the limits were checked goes back as it was.
        if (values == AttributeValues.REQUESTED) {
            SqsQueueAttributes.checkPolicy(policy, creating);
        }
    }

    /**
     * Refuses a RedrivePolicy that is not a JSON object, that lacks maxReceiveCount or deadLetterTargetArn, or whose
     * maxReceiveCount is an integer outside 1 to 1000. Returns the policy as sent, whitespace included, which is how AWS repeats it in a refusal.
     */
    private static String validateRedrivePolicy(Map<String, String> attributes) {
        String value = attributes == null ? null : attributes.get("RedrivePolicy");
        // An empty value removes the policy.
        if (value == null || value.isEmpty()) {
            return value;
        }
        JsonNode policy;
        try {
            policy = STRICT_JSON_MAPPER.readTree(value);
            if (!policy.isObject()) {
                throw redrivePolicyNotAJsonMap();
            }
        } catch (JacksonException ignored) {
            throw redrivePolicyNotAJsonMap();
        }
        for (String name : List.of("maxReceiveCount", "deadLetterTargetArn")) {
            if (!policy.has(name)) {
                throw invalidRedrivePolicy(value,
                        "Redrive policy does not contain mandatory attribute: " + name + ".");
            }
        }
        String count = JsonNodes.asText(policy.get("maxReceiveCount"));
        if (count.matches("-?\\d+") && !MAX_RECEIVE_COUNT.matcher(count).matches()) {
            throw invalidRedrivePolicy(value, "Invalid value for maxReceiveCount: " + count
                    + ", valid values are from 1 to 1000 both inclusive.");
        }
        return value;
    }

    /** Refuses a RedrivePolicy whose target is not a queue ARN, is in another Region, does not exist, or is of the other type. */
    private void requireDeadLetterTarget(String redrivePolicy, boolean fifo, String region) {
        String dlqArn = redriveDlqArn(redrivePolicy);
        if (dlqArn == null) {
            return;
        }
        if (!AwsArnUtils.isArn(dlqArn)) {
            throw invalidRedrivePolicy(redrivePolicy, "Invalid value for deadLetterTargetArn.");
        }
        if (!AwsArnUtils.isArnFor(dlqArn, "sqs")) {
            throw invalidRedrivePolicy(redrivePolicy, "Only SQS queues are valid resources for deadLetterTargetArn.");
        }
        if (!region.equals(AwsArnUtils.regionOrDefault(dlqArn, region))) {
            throw invalidRedrivePolicy(redrivePolicy, "Dead-letter target must be in same region as the source.");
        }
        String dlqUrl = queueUrlFromArn(dlqArn, region);
        if (dlqUrl == null || !queueExists(dlqUrl, region)) {
            throw invalidRedrivePolicy(redrivePolicy, "Dead letter target does not exist.");
        }
        if (fifo != dlqUrl.endsWith(".fifo")) {
            // AWS ends this message with two periods.
            throw invalidRedrivePolicy(redrivePolicy, "Dead-letter queue must be same type of queue as the source..");
        }
    }

    /**
     * What a RedriveAllowPolicy says: which queues may name the queue that holds it as their dead-letter queue.
     */
    private record RedrivePermission(String permission, List<String> sourceQueueArns) {

        private static final String ALLOW_ALL = "allowAll";
        private static final String DENY_ALL = "denyAll";
        private static final String BY_QUEUE = "byQueue";
        private static final int MAX_SOURCE_QUEUES = 10;

        /** Null when {@code document} is not a JSON object with one of the three permissions. */
        static RedrivePermission parse(String document) {
            JsonNode policy;
            try {
                policy = STRICT_JSON_MAPPER.readTree(document);
            } catch (JacksonException ignored) {
                return null;
            }
            JsonNode permission = policy.path("redrivePermission");
            if (!permission.isString() || !Set.of(ALLOW_ALL, DENY_ALL, BY_QUEUE).contains(permission.asString())) {
                return null;
            }
            JsonNode sources = policy.path("sourceQueueArns");
            List<String> arns = new ArrayList<>();
            if (sources.isArray()) {
                sources.forEach(source -> arns.add(JsonNodes.asText(source)));
            } else if (!sources.isMissingNode() && !sources.isNull()) {
                arns.add(JsonNodes.asText(sources));
            }
            return new RedrivePermission(permission.asString(), arns);
        }

        boolean allows(String sourceQueueArn) {
            return ALLOW_ALL.equals(permission)
                    || BY_QUEUE.equals(permission) && sourceQueueArns.contains(sourceQueueArn);
        }
    }

    private static void validateRedriveAllowPolicy(Map<String, String> attributes) {
        String value = attributes == null ? null : attributes.get("RedriveAllowPolicy");
        // An empty value removes the policy.
        if (value == null || value.isEmpty()) {
            return;
        }
        RedrivePermission permission = RedrivePermission.parse(value);
        if (permission == null) {
            // AWS writes this message with a typographic apostrophe in "it's".
            throw new AwsException("InvalidAttributeValue", "Invalid value for the parameter RedriveAllowPolicy. "
                    + "Reason: Amazon SQS can't create the redrive allow policy, as it\u2019s in an unsupported format.",
                    400);
        }
        boolean byQueue = RedrivePermission.BY_QUEUE.equals(permission.permission());
        int sources = permission.sourceQueueArns().size();
        if (byQueue && sources == 0) {
            throw invalidRedriveAllowPolicy(value, "When you specify the byQueue permission type, you must also "
                    + "specify one or more sourceQueueArns values.");
        }
        if (!byQueue && sources > 0) {
            throw invalidRedriveAllowPolicy(value,
                    "To specify one or more source queue ARNs, you must set redrivePermission to byQueue.");
        }
        if (sources > RedrivePermission.MAX_SOURCE_QUEUES) {
            throw invalidRedriveAllowPolicy(value, "The maximum number of source queue ARNs you can specify is "
                    + RedrivePermission.MAX_SOURCE_QUEUES + ".");
        }
    }

    private static AwsException invalidRedriveAllowPolicy(String policy, String reason) {
        return new AwsException("InvalidParameterValue", "Value " + policy + " for parameter RedriveAllowPolicy is "
                + "invalid. Reason: Amazon SQS can't create the redrive allow policy. " + reason, 400);
    }

    /**
     * Refuses a RedrivePolicy whose dead-letter queue does not take messages from {@code sourceQueueArn}. A stored
     * RedriveAllowPolicy that cannot be read allows no queue.
     */
    private void requireRedrivePermission(String redrivePolicy, String sourceQueueArn, String region) {
        String dlqArn = redriveDlqArn(redrivePolicy);
        String dlqUrl = dlqArn == null ? null : queueUrlFromArn(dlqArn, region);
        String allowPolicy = dlqUrl == null ? "" : redriveAllowPolicy(dlqUrl, region);
        if (allowPolicy.isEmpty()) {
            return;
        }
        RedrivePermission permission = RedrivePermission.parse(allowPolicy);
        if (permission == null || !permission.allows(sourceQueueArn)) {
            throw invalidRedrivePolicy("RedrivePolicy(maxReceiveCount=" + maxReceiveCount(redrivePolicy)
                            + ", deadLetterTargetArn=" + dlqArn + ")",
                    "The value for the dead-letter queue's RedriveAllowPolicy attribute prevents you from completing "
                            + "this request.");
        }
    }

    /**
     * Whether the dead-letter queue takes a message {@code source} has delivered too often. Its RedriveAllowPolicy is
     * asked at each move, so a source it lets in no more keeps its messages. A stored policy that cannot be read keeps
     * no queue out that uses the dead-letter queue already.
     */
    private boolean takesFrom(String dlqUrl, Queue source, String region) {
        String allowPolicy = redriveAllowPolicy(dlqUrl, region);
        RedrivePermission permission = allowPolicy.isEmpty() ? null : RedrivePermission.parse(allowPolicy);
        return permission == null || permission.allows(ownedQueueArn(source, region));
    }

    /** The RedriveAllowPolicy of the queue at {@code queueUrl}, empty when it has none or there is no such queue. */
    private String redriveAllowPolicy(String queueUrl, String region) {
        return queueStore.get(regionKey(region, queueUrl))
                .map(queue -> queue.getAttributes().get("RedriveAllowPolicy")).orElse("");
    }

    private static String maxReceiveCount(String redrivePolicy) {
        return JsonNodes.asText(STRICT_JSON_MAPPER.readTree(redrivePolicy).path("maxReceiveCount"));
    }

    private static AwsException redrivePolicyNotAJsonMap() {
        return new AwsException("InvalidAttributeValue",
                "Invalid value for the parameter RedrivePolicy. Reason: Redrive policy is not a valid JSON map.", 400);
    }

    private static AwsException invalidRedrivePolicy(String policy, String reason) {
        return new AwsException("InvalidParameterValue",
                "Value " + policy + " for parameter RedrivePolicy is invalid. Reason: " + reason, 400);
    }

    private static AwsException invalidPolicy() {
        return new AwsException("InvalidAttributeValue",
                "Invalid value for the parameter Policy.", 400);
    }

    private static AwsException invalidMessageRetentionPeriod() {
        return new AwsException("InvalidAttributeValue",
                "Invalid value for the parameter MessageRetentionPeriod.", 400);
    }

    private AwsException invalidMaximumMessageSize() {
        return new AwsException("InvalidAttributeValue",
                "Invalid value for the parameter MaximumMessageSize.", 400);
    }

    private static boolean hasKmsMasterKey(Map<String, String> attributes) {
        String keyId = attributes.get("KmsMasterKeyId");
        return keyId != null && !keyId.isEmpty();
    }

    /**
     * Reject a batch call carrying no entries or more than {@value #MAX_BATCH_ENTRIES}. AWS applies
     * both checks to {@code SendMessageBatch}, {@code DeleteMessageBatch} and
     * {@code ChangeMessageVisibilityBatch} alike, fails the whole request and processes no entry.
     */
    public void validateBatchEntryCount(String entryTypeName, int entryCount) {
        if (entryCount == 0) {
            throw new AwsException("AWS.SimpleQueueService.EmptyBatchRequest",
                    "There should be at least one " + entryTypeName + " in the request.", 400);
        }
        if (entryCount > MAX_BATCH_ENTRIES) {
            throw new AwsException("AWS.SimpleQueueService.TooManyEntriesInBatchRequest",
                    "Maximum number of entries per request are " + MAX_BATCH_ENTRIES
                            + ". You have sent " + entryCount + ".", 400);
        }
    }

    /**
     * Reject a batch call whose entry {@code Id}s are not distinct, or hold anything but up to
     * {@value #MAX_BATCH_ENTRY_ID_LENGTH} alphanumeric characters, hyphens and underscores. AWS fails the whole
     * request and processes no entry. An entry without an {@code Id} fails it as well, since {@code Id} is required.
     */
    public void validateBatchEntryIds(List<String> ids) {
        Set<String> seen = new HashSet<>();
        for (String id : ids) {
            if (id == null) {
                throw new AwsException("MissingParameter",
                        "The request must contain the parameter Entries." + (seen.size() + 1) + ".Id.", 400);
            }
            if (id.isEmpty() || id.length() > MAX_BATCH_ENTRY_ID_LENGTH || !BATCH_ENTRY_ID.matcher(id).matches()) {
                throw new AwsException("AWS.SimpleQueueService.InvalidBatchEntryId",
                        "A batch entry id can only contain alphanumeric characters, hyphens and underscores. "
                                + "It can be at most " + MAX_BATCH_ENTRY_ID_LENGTH + " letters long.", 400);
            }
            if (!seen.add(id)) {
                throw new AwsException("AWS.SimpleQueueService.BatchEntryIdsNotDistinct",
                        "Id " + id + " repeated.", 400);
            }
        }
    }

    /**
     * Validate that the combined payload of a {@code SendMessageBatch} call fits within
     * the 1 MiB batch limit (or the raised configured maximum), independent of the queue's
     * {@code MaximumMessageSize}, which bounds each entry. AWS counts the batch limit as the sum of
     * all entries (body + attributes) and returns {@code BatchRequestTooLong} as a
     * top-level error -- not as per-entry failures -- when the total exceeds the limit.
     */
    public void validateBatchPayloadSize(String queueUrl, String region, int totalBytes) {
        String storageKey = regionKey(region, queueUrl);
        getQueueByUrl(storageKey, queueUrl)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        if (totalBytes > maxAllowedMessageSize) {
            throw new AwsException("AWS.SimpleQueueService.BatchRequestTooLong",
                    "Batch requests cannot be longer than " + maxAllowedMessageSize + " bytes. "
                            + "You have sent " + totalBytes + " bytes.", 400);
        }
    }

    /**
     * A FIFO queue takes {@code DelaySeconds} only at queue level. AWS refuses the whole
     * {@code SendMessageBatch} when any entry sets a non-zero delay, and sends none of it.
     */
    public void validateBatchDelaySeconds(String queueUrl, String region, List<Integer> entryDelays) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = getQueueByUrl(storageKey, queueUrl)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        for (Integer delaySeconds : entryDelays) {
            rejectFifoMessageDelay(queue, delaySeconds, true);
        }
    }

    /** The MessageGroupId and MessageDeduplicationId a send names, null for one it leaves out. */
    public record FifoIds(String groupId, String deduplicationId) {
    }

    /**
     * Refuses a whole {@code SendMessageBatch} to a FIFO queue when an entry's MessageGroupId or MessageDeduplicationId
     * is missing or invalid. Runs before the first entry is sent, so that a refused batch stores no message and uses
     * no deduplication ID. A standard queue checks each entry when it is sent.
     */
    public void validateBatchFifoIds(String queueUrl, String region, List<FifoIds> entryIds) {
        Queue queue = getQueueByUrl(regionKey(region, queueUrl), queueUrl).orElseThrow(SqsService::nonExistentQueue);
        if (queue.isFifo()) {
            for (FifoIds ids : entryIds) {
                checkFifoIds(queue, ids, true);
            }
        }
    }

    /**
     * An empty MessageGroupId counts as missing. An empty MessageDeduplicationId is invalid, also on a queue with
     * ContentBasedDeduplication, which hashes the body only when the ID is left out.
     */
    private static void checkFifoIds(Queue queue, FifoIds ids, boolean inBatch) {
        if (ids.groupId() == null || ids.groupId().isEmpty()) {
            String message = "The request must contain the parameter MessageGroupId.";
            if (!inBatch && ids.groupId() == null) {
                throw new MissingGroupIdException(message);
            }
            throw new AwsException(inBatch ? "InvalidParameterValue" : "MissingParameter", message, 400);
        }
        checkFifoId("MessageGroupId", ids.groupId(), inBatch);
        if (ids.deduplicationId() != null) {
            checkFifoId("MessageDeduplicationId", ids.deduplicationId(), inBatch);
        } else if (!"true".equalsIgnoreCase(queue.getAttributes().get("ContentBasedDeduplication"))) {
            throw new InvalidSendParameterException("The queue should either have ContentBasedDeduplication enabled or "
                    + "MessageDeduplicationId provided explicitly");
        }
    }

    /**
     * A batch is refused with the bare reason, a single send with the value and parameter in front of it. For a batch
     * AWS was recorded doing so with an empty MessageDeduplicationId; for the other invalid IDs it is inferred.
     */
    private static void checkFifoId(String parameter, String value, boolean inBatch) {
        if (MessagingIds.isValid(value)) {
            return;
        }
        String reason = parameter + " " + MessagingIds.RULE;
        String message = inBatch ? reason : invalidSendParameter(parameter, value, reason);
        if ("MessageDeduplicationId".equals(parameter) && MessagingIds.isTooLong(value)) {
            throw invalidFifoSendParameter(message, inBatch);
        }
        throw new AwsException("InvalidParameterValue", message, 400);
    }

    private static String invalidSendParameter(String parameter, String value, String reason) {
        return "Value " + value + " for parameter " + parameter + " is invalid. Reason: " + reason + ".";
    }

    static void checkBodyCharacters(String body) {
        if (body == null) {
            return;
        }
        int c = XmlCharacters.firstDisallowed(body);
        if (c >= 0) {
            throw new AwsException("InvalidMessageContents", "Invalid binary character '#x"
                    + Integer.toHexString(c).toUpperCase(Locale.ROOT) + "' was found in the message body, "
                    + "the set of allowed characters is " + XmlCharacters.ALLOWED + ".", 400);
        }
    }

    private static final String WRONG_QUEUE_TYPE = "The request include parameter that is not valid for this queue type";

    private static final class MissingGroupIdException extends AwsException {
        private MissingGroupIdException(String message) {
            super("MissingParameter", message, 400);
        }

        @Override
        public String jsonType() {
            return "com.amazon.coral.service#MissingRequiredParameterException";
        }
    }

    private static class InvalidSendParameterException extends AwsException {
        private InvalidSendParameterException(String message) {
            super("InvalidParameterValue", message, 400);
        }

        @Override
        public String jsonType() {
            return "com.amazon.coral.service#InvalidParameterValueException";
        }
    }

    private static final class StandardQueueDeduplicationIdException extends InvalidSendParameterException {
        private StandardQueueDeduplicationIdException(String id) {
            super(invalidSendParameter("MessageDeduplicationId", id, WRONG_QUEUE_TYPE));
        }
    }

    private static AwsException invalidFifoSendParameter(String message, boolean inBatch) {
        return inBatch ? new AwsException("InvalidParameterValue", message, 400)
                : new InvalidSendParameterException(message);
    }

    static String batchFailureMessage(AwsException failure) {
        return failure instanceof StandardQueueDeduplicationIdException ? WRONG_QUEUE_TYPE : failure.getMessage();
    }

    private static void rejectFifoMessageDelay(Queue queue, Integer delaySeconds, boolean inBatch) {
        if (queue.isFifo() && delaySeconds != null && delaySeconds != 0) {
            throw invalidFifoSendParameter(
                    invalidSendParameter("DelaySeconds", delaySeconds.toString(), WRONG_QUEUE_TYPE), inBatch);
        }
    }

    /**
     * Builds a message (user) attribute from its wire fields. A BinaryValue takes precedence over a StringValue.
     *
     * @throws AwsException InvalidParameterValue when the DataType is missing or empty, when its base type (the part
     *                      before the first period) is not String, Number or Binary, when the attribute has no
     *                      value or an empty one, or when the BinaryValue is not valid base64
     */
    public static MessageAttributeValue messageAttributeValue(String name, String dataType, String stringValue,
                                                              String binaryValueBase64) {
        if (dataType == null || dataType.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "Missing required parameter DataType", 400);
        }
        String baseDataType = baseDataType(dataType);
        if (!"String".equals(baseDataType) && !"Number".equals(baseDataType) && !"Binary".equals(baseDataType)) {
            throw new AwsException("InvalidParameterValue",
                    "Type for parameter MessageAttributes.Attribute_name.DataType must be prefixed with "
                            + "\"String\", \"Binary\", or \"Number\", but was: " + dataType, 400);
        }
        if (binaryValueBase64 != null) {
            byte[] binaryValue;
            try {
                binaryValue = Base64.getDecoder().decode(binaryValueBase64);
            } catch (IllegalArgumentException e) {
                throw new AwsException("InvalidParameterValue",
                        "Message (user) attribute '" + name + "' has an invalid binary value.", 400);
            }
            if (binaryValue.length == 0) {
                throw emptyAttributeValue(name, baseDataType);
            }
            return new MessageAttributeValue(binaryValue, dataType);
        }
        if (stringValue == null || stringValue.isEmpty()) {
            throw emptyAttributeValue(name, baseDataType);
        }
        return new MessageAttributeValue(stringValue, dataType);
    }

    /**
     * {@link #messageAttributeValue} for one a request sends, which also refuses a name AWS keeps for itself, a number
     * that is none and a string with a character a message can't have. A service of Floci that sends to a queue goes
     * without these checks, as what AWS does with its message is not recorded.
     */
    static MessageAttributeValue requestedMessageAttribute(String name, String dataType, String stringValue,
                                                           String binaryValueBase64) {
        if (name.regionMatches(true, 0, "AWS.", 0, 4) || name.regionMatches(true, 0, "Amazon.", 0, 7)) {
            throw new AwsException("InvalidParameterValue", "You can't use message attribute names beginning with "
                    + "'AWS.' or 'Amazon'. These strings are reserved for internal use.", 400);
        }
        MessageAttributeValue value = messageAttributeValue(name, dataType, stringValue, binaryValueBase64);
        if (binaryValueBase64 == null) {
            int c = XmlCharacters.firstDisallowed(stringValue);
            if (c >= 0) {
                throw new AwsException("InvalidParameterValue", "Message (user) attribute '" + name
                        + "' value contains invalid binary character '#x" + Integer.toHexString(c).toUpperCase(Locale.ROOT)
                        + "'. You must use only the following supported characters: " + XmlCharacters.ALLOWED + ".", 400);
            }
            if ("Number".equals(baseDataType(dataType)) && !isNumber(stringValue)) {
                throw new AwsException("InvalidParameterValue", "Can't cast the value of message (user) attribute '"
                        + name + "' to a number.", 400);
            }
        }
        return value;
    }

    // The form BigDecimal reads. BigDecimal itself takes seconds for the digits a message has room for.
    private static final Pattern NUMBER = Pattern.compile(
            "[+-]?(?:\\p{Nd}++(?:\\.\\p{Nd}*+)?+|\\.\\p{Nd}++)(?:[eE][+-]?\\p{Nd}++)?+");

    static boolean isNumber(String value) {
        return NUMBER.matcher(value).matches();
    }

    private static AwsException emptyAttributeValue(String name, String baseDataType) {
        return new AwsException("InvalidParameterValue", "Message (user) attribute '" + name
                + "' must contain a non-empty value of type '" + baseDataType + "'.", 400);
    }

    private static String baseDataType(String dataType) {
        int dot = dataType.indexOf('.');
        return dot < 0 ? dataType : dataType.substring(0, dot);
    }

    /**
     * Wire-level size, in bytes, of one message (user) attribute as sent, whether or not it is valid: name UTF-8 +
     * type UTF-8 + value bytes. A BinaryValue counts its decoded length, or its UTF-8 length when it is not base64.
     */
    public static int messageAttributeSize(String name, String dataType, String stringValue,
                                           String binaryValueBase64) {
        byte[] binaryValue = null;
        if (binaryValueBase64 != null) {
            try {
                binaryValue = Base64.getDecoder().decode(binaryValueBase64);
            } catch (IllegalArgumentException e) {
                binaryValue = binaryValueBase64.getBytes(StandardCharsets.UTF_8);
            }
        }
        return messageAttributeSize(name, dataType, stringValue, binaryValue);
    }

    private static int messageAttributeSize(String name, String dataType, String stringValue, byte[] binaryValue) {
        int total = name.getBytes(StandardCharsets.UTF_8).length;
        if (dataType != null) {
            total += dataType.getBytes(StandardCharsets.UTF_8).length;
        }
        if (binaryValue != null) {
            total += binaryValue.length;
        } else if (stringValue != null) {
            total += stringValue.getBytes(StandardCharsets.UTF_8).length;
        }
        return total;
    }

    /**
     * Total wire-level message size, in bytes, matching AWS SQS accounting:
     * UTF-8 body bytes + per-attribute (name UTF-8 + type UTF-8 + value bytes).
     */
    public static int computeMessageSize(String body, Map<String, MessageAttributeValue> attributes) {
        int total = body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length;
        if (attributes == null || attributes.isEmpty()) {
            return total;
        }
        for (Map.Entry<String, MessageAttributeValue> entry : attributes.entrySet()) {
            MessageAttributeValue value = entry.getValue();
            total += messageAttributeSize(entry.getKey(), value.getDataType(), value.getStringValue(),
                    value.getBinaryValue());
        }
        return total;
    }

    private int parseNonNegativeSecondsAttribute(String value) {
        if (value == null || value.isEmpty()) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(value);
            return parsed > 0 ? parsed : 0;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void notifyReceivers(String storageKey) {
        GuardedMessageQueue queue = messagesByQueue.get(storageKey);
        if (queue != null) {
            queue.signalChange();
        }
    }

    private void cleanupDeduplicationCache(String queueUrl) {
        ConcurrentHashMap<String, Instant> dedupMap = deduplicationCache.get(queueUrl);
        if (dedupMap != null) {
            Instant now = clock.instant();
            Set<String> expiredKeys = dedupMap.entrySet().stream()
                    .filter(e -> !now.isBefore(e.getValue()))
                    .map(Map.Entry::getKey)
                    .collect(Collectors.toSet());
            boolean removed = false;
            for (String key : expiredKeys) {
                synchronized (deduplicationLock(queueUrl, key)) {
                    Instant expiry = dedupMap.get(key);
                    if (expiry != null && !now.isBefore(expiry) && dedupMap.remove(key, expiry)) {
                        ConcurrentHashMap<String, DeduplicationIdentity> identityMap =
                                deduplicationIdentityCache.get(queueUrl);
                        if (identityMap != null) {
                            identityMap.remove(key);
                        }
                        removed = true;
                    }
                }
            }
            if (removed) {
                persistDedupIdentities(queueUrl);
            }
        }
    }

    /** The visibility timeout {@link #receiveMessage} takes for the one a request gives, -1 where it gives none. */
    int receiveVisibilityTimeout(Integer requested, String queueUrl, String region) {
        if (requested == null) {
            return -1;
        }
        if (requested < 0 || requested > MAX_VISIBILITY_TIMEOUT_SECONDS) {
            requireQueue(queueUrl, region);
            throw new AwsException("InvalidParameterValue", "Value " + requested
                    + " for parameter VisibilityTimeout is invalid. Reason: Must be between 0 and "
                    + MAX_VISIBILITY_TIMEOUT_SECONDS + ", if provided.", 400);
        }
        return requested;
    }

    public List<Message> receiveMessage(String queueUrl, int maxMessages, int visibilityTimeout,
                                        Integer waitTimeSeconds, String region) {
        return receiveMessage(queueUrl, maxMessages, visibilityTimeout, waitTimeSeconds, null, region);
    }

    /** @param attemptId the request's ReceiveRequestAttemptId, or null; as on AWS, a standard queue ignores it */
    public List<Message> receiveMessage(String queueUrl, int maxMessages, int visibilityTimeout,
                                        Integer waitTimeSeconds, String attemptId, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return receiveMessageAdmitted(queueUrl, maxMessages, visibilityTimeout, waitTimeSeconds, attemptId, region);
        }
    }

    private List<Message> receiveMessageAdmitted(String queueUrl, int maxMessages, int visibilityTimeout,
                                                 Integer waitTimeSeconds, String attemptId, String region) {
        long resetGeneration = queueResetGeneration;
        String storageKey = regionKey(region, queueUrl);
        Object lookup = new Object();
        synchronized (messagesByQueue) {
            pendingQueueLookups.computeIfAbsent(storageKey, key -> new HashSet<>()).add(lookup);
        }
        long maxWait;
        long deadline;
        GuardedMessageQueue polledQueue;
        String retriedAs;
        try {
            Queue queue = getQueueByUrl(storageKey, queueUrl)
                    .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                            "The specified queue does not exist.", 400));

            if (maxMessages < 1 || maxMessages > 10) {
                throw new AwsException("InvalidParameterValue",
                        "Value " + maxMessages + " for parameter MaxNumberOfMessages is invalid. "
                                + "Reason: Must be between 1 and 10, if provided.", 400);
            }
            if (waitTimeSeconds != null && (waitTimeSeconds < 0 || waitTimeSeconds > MAX_RECEIVE_WAIT_TIME_SECONDS)) {
                throw new AwsException("InvalidParameterValue",
                        "Value " + waitTimeSeconds + " for parameter WaitTimeSeconds is invalid. "
                                + "Reason: Must be >= 0 and <= " + MAX_RECEIVE_WAIT_TIME_SECONDS
                                + ", if provided.", 400);
            }
            retriedAs = queue.isFifo() && attemptId != null && !attemptId.isEmpty() ? attemptId : null;
            if (retriedAs != null) {
                checkFifoId("ReceiveRequestAttemptId", retriedAs, false);
            }

            maxWait = TimeUnit.SECONDS.toNanos(resolveWaitTimeSeconds(queue, waitTimeSeconds));
            deadline = timing.nanoTime() + maxWait;
            synchronized (messagesByQueue) {
                Set<Object> lookups = pendingQueueLookups.get(storageKey);
                if (resetGeneration != queueResetGeneration || lookups == null || !lookups.contains(lookup)) {
                    return Collections.emptyList();
                }
                polledQueue = getOrCreateQueue(storageKey);
            }
        } finally {
            synchronized (messagesByQueue) {
                Set<Object> lookups = pendingQueueLookups.get(storageKey);
                if (lookups != null) {
                    lookups.remove(lookup);
                    if (lookups.isEmpty()) {
                        pendingQueueLookups.remove(storageKey);
                    }
                }
            }
        }

        BooleanSupplier clientGone = RequestClient.gone();
        while (true) {
            long observed = polledQueue.changeVersion();
            if (resetAdmission.isPaused() || polledQueue.isClosed()
                    || messagesByQueue.get(storageKey) != polledQueue) {
                // The queue was deleted mid-poll (and possibly recreated under
                // the same URL). Finish empty-handed: a receive opened against
                // the deleted incarnation must not consume deliveries (nor
                // burn ApproximateReceiveCount / redrive budget) that belong
                // to the new queue's consumers.
                return Collections.emptyList();
            }
            if (clientGone.getAsBoolean()) {
                // A message it took would stay in flight, seen by nobody, until its visibility timeout ends.
                return Collections.emptyList();
            }
            List<Message> result = doReceiveMessage(
                    storageKey, queueUrl, maxMessages, visibilityTimeout, retriedAs, region, polledQueue);
            if (!result.isEmpty() || maxWait <= 0) {
                if (!result.isEmpty() && LOG.isTraceEnabled()) {
                    for (Message m : result) {
                        LOG.tracev("Received message {0} from queue {1} body={2} attributes={3}",
                                m.getMessageId(), queueUrl, m.getBody(), m.getMessageAttributes());
                    }
                }
                return recordReceive(polledQueue, result);
            }
            long remaining = deadline - timing.nanoTime();
            if (remaining <= 0) {
                return recordReceive(polledQueue, result);
            }
            try {
                timing.awaitChange(polledQueue, observed, remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return recordReceive(polledQueue, result);
            }
        }
    }

    /** AWS takes one sample per ReceiveMessage call, however long it polled. */
    private static List<Message> recordReceive(GuardedMessageQueue polledQueue, List<Message> received) {
        polledQueue.activity().received(received.size());
        return received;
    }

    private int resolveWaitTimeSeconds(Queue queue, Integer requestedWaitTimeSeconds) {
        if (requestedWaitTimeSeconds != null) {
            return requestedWaitTimeSeconds;
        }
        int queueWaitTimeSeconds = parseNonNegativeSecondsAttribute(
                queue.getAttributes().get("ReceiveMessageWaitTimeSeconds"));
        return Math.min(queueWaitTimeSeconds, MAX_RECEIVE_WAIT_TIME_SECONDS);
    }

    private RedrivePolicy getOrParseRedrivePolicy(Queue queue, String storageKey) {
        String rawPolicy = queue.getAttributes().get("RedrivePolicy");
        if (rawPolicy == null) {
            redrivePolicyCache.remove(storageKey);
            return null;
        }

        // An entry parsed from other policy text is stale, even if a concurrent receive wrote it
        // back after setQueueAttributes or deleteQueue cleared it.
        RedrivePolicy cached = redrivePolicyCache.get(storageKey);
        if (cached != null && rawPolicy.equals(cached.rawPolicy())) {
            return cached;
        }
        RedrivePolicy parsed;
        try {
            JsonNode rp = JacksonConfig.jsonMapper().readTree(rawPolicy);
            parsed = new RedrivePolicy(rawPolicy,
                    rp.has("maxReceiveCount") ? JsonNodes.asInt(rp.get("maxReceiveCount"), 0) : -1,
                    rp.hasNonNull("deadLetterTargetArn") ? JsonNodes.asText(rp.get("deadLetterTargetArn")) : null
            );
        } catch (Exception e) {
            LOG.warnv("Failed to parse RedrivePolicy for queue {0}", queue.getQueueUrl());
            redrivePolicyCache.remove(storageKey);
            return null;
        }
        redrivePolicyCache.put(storageKey, parsed);
        return parsed;
    }

    private List<Message> doReceiveMessage(String storageKey, String queueUrl, int maxMessages, int visibilityTimeout,
                                          String attemptId, String region, GuardedMessageQueue guardedQueue) {
        Queue queue = getQueueByUrl(storageKey, queueUrl).orElse(null);
        if (queue == null) {
            return Collections.emptyList();
        }

        int effectiveTimeout;
        if (visibilityTimeout >= 0) {
            effectiveTimeout = visibilityTimeout;
        } else {
            String queueVt = queue.getAttributes().get("VisibilityTimeout");
            effectiveTimeout = queueVt != null ? Integer.parseInt(queueVt) : defaultVisibilityTimeout;
        }

        RedrivePolicy rp = getOrParseRedrivePolicy(queue, storageKey);
        int maxReceiveCount = rp != null ? rp.maxReceiveCount() : -1;
        String deadLetterTargetArn = rp != null ? rp.deadLetterTargetArn() : null;
        String dlqUrl = deadLetterQueueUrl(queue, deadLetterTargetArn, region);

        guardedQueue.removeExpired(retentionCutoff(queue));
        GuardedMessageQueue.ClaimResult claimResult = guardedQueue.claimVisibleMessages(
                maxMessages, effectiveTimeout, queue.isFifo(), maxReceiveCount,
                dlqUrl != null && queueExists(dlqUrl, region) && takesFrom(dlqUrl, queue, region)
                        ? deadLetterTargetArn : null, attemptId);

        List<Message> dlqCandidates = claimResult.dlqCandidates();
        if (!dlqCandidates.isEmpty()) {
            List<DlqMessageState> originalStates = dlqCandidates.stream().map(DlqMessageState::new).toList();
            try {
                for (Message msg : dlqCandidates) {
                    msg.setVisibleAt(null);
                    msg.setReceiptHandle(null);
                    msg.setReceiveCountOnArrival(msg.getReceiveCount());
                    // Also where StartMessageMoveTask with no DestinationArn puts the message back.
                    msg.setDeadLetterQueueSourceArn(ownedQueueArn(queue, region));
                    if (queue.isFifo()) {
                        msg.setRetentionStartTimestamp(timing.clock().instant());
                        // As AWS does, so that messages sent under one deduplication ID stay distinct there.
                        msg.setMessageDeduplicationId(msg.getMessageId());
                    }
                }
                String dlqStorageKey = regionKey(region, dlqUrl);
                getOrCreateQueue(dlqStorageKey).addAll(dlqCandidates);
            } catch (RuntimeException failure) {
                originalStates.forEach(DlqMessageState::restore);
                try {
                    guardedQueue.restoreFirst(dlqCandidates);
                } catch (RuntimeException recoveryFailure) {
                    if (recoveryFailure != failure) {
                        failure.addSuppressed(recoveryFailure);
                    }
                }
                throw failure;
            }
            LOG.infov("Moved {0} messages to DLQ {1}", dlqCandidates.size(), dlqUrl);
        }

        return claimResult.claimed();
    }

    private record DlqMessageState(Message message, Instant visibleAt, String receiptHandle, int receiveCountOnArrival,
                                   String deadLetterQueueSourceArn, Instant retentionStartTimestamp,
                                   String messageDeduplicationId) {
        DlqMessageState(Message message) {
            this(message, message.getVisibleAt(), message.getReceiptHandle(), message.getReceiveCountOnArrival(),
                    message.getDeadLetterQueueSourceArn(), message.getRetentionStartTimestamp(),
                    message.getMessageDeduplicationId());
        }

        void restore() {
            message.setVisibleAt(visibleAt);
            message.setReceiptHandle(receiptHandle);
            message.setReceiveCountOnArrival(receiveCountOnArrival);
            message.setDeadLetterQueueSourceArn(deadLetterQueueSourceArn);
            message.setRetentionStartTimestamp(retentionStartTimestamp);
            message.setMessageDeduplicationId(messageDeduplicationId);
        }
    }

    /** The URL of the queue {@code arn} names in {@code region}, or null when it names none there. */
    private String queueUrlFromArn(String arn, String region) {
        if (!AwsArnUtils.isArnFor(arn, "sqs")) {
            return null;
        }
        AwsArnUtils.Arn queue = AwsArnUtils.parse(arn);
        return queue.region().equals(region) && regionResolver.inRegionPartition(queue)
                ? AwsArnUtils.arnToQueueUrl(arn, baseUrl) : null;
    }

    /**
     * The URL of the dead-letter queue a redrive policy of {@code source} names, or null when it names none it can
     * have: "The dead-letter queue must be in the same AWS account and Region as the source queue"
     * (https://docs.aws.amazon.com/AWSSimpleQueueService/latest/SQSDeveloperGuide/sqs-dead-letter-queues.html).
     */
    private String deadLetterQueueUrl(Queue source, String deadLetterTargetArn, String region) {
        String url = queueUrlFromArn(deadLetterTargetArn, region);
        return url != null && Objects.equals(queueAccount(url), queueAccount(source.getQueueUrl())) ? url : null;
    }

    public List<Message> peekMessages(String queueUrl, String region) {
        try (Operation operation = resetAdmission.enter()) {
            String storageKey = regionKey(region, queueUrl);
            Queue queue = queueStore.get(storageKey)
                    .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                            "The specified queue does not exist.", 400));
            return unexpiredMessages(storageKey, queue).peekAll();
        }
    }

    public void deleteMessage(String queueUrl, String receiptHandle, String region) {
        deleteMessage(queueUrl, receiptHandle, region, false);
    }

    public void deleteMessageInBatch(String queueUrl, String receiptHandle, String region) {
        deleteMessage(queueUrl, receiptHandle, region, true);
    }

    private void deleteMessage(String queueUrl, String receiptHandle, String region, boolean inBatch) {
        try (Operation operation = resetAdmission.enter()) {
            deleteMessageAdmitted(queueUrl, receiptHandle, region, inBatch);
        }
    }

    private void deleteMessageAdmitted(String queueUrl, String receiptHandle, String region, boolean inBatch) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = getQueueByUrl(storageKey, queueUrl)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        ReceiptHandle handle = checkReceiptHandle(storageKey, receiptHandle, inBatch);

        GuardedMessageQueue messages = getOrCreateQueue(storageKey);
        GuardedMessageQueue.Removal removal = messages.removeByReceiptHandle(handle, queue.isFifo());
        rejectUnusableHandle(removal.result(), receiptHandle, inBatch);
        // AWS counts every delete with a valid handle, including a repeat for a message already gone.
        messages.activity().deleted();
        // AWS reports success for a message that is already gone.
        if (removal.result() == GuardedMessageQueue.HandleResult.MESSAGE_GONE) {
            LOG.debugv("No message for receipt handle {0}", receiptHandle);
            return;
        }
        LOG.debugv("Deleted message with receipt handle {0}", receiptHandle);
        if (LOG.isTraceEnabled()) {
            Message m = removal.message();
            LOG.tracev("Deleted message {0} from queue {1} body={2}",
                    m.getMessageId(), queueUrl, m.getBody());
        }
    }

    public void changeMessageVisibility(String queueUrl, String receiptHandle, int visibilityTimeout, String region) {
        changeMessageVisibility(queueUrl, receiptHandle, null, visibilityTimeout, region, false);
    }

    /**
     * Changes a message's visibility timeout unless its visibility is no longer
     * {@code expectedVisibleAt}: a consumer that called ChangeMessageVisibility since keeps the
     * timeout it set. Returns whether the timeout was changed.
     */
    public boolean changeMessageVisibilityIfUnchanged(String queueUrl, String receiptHandle,
                                                      Instant expectedVisibleAt, int visibilityTimeout,
                                                      String region) {
        return changeMessageVisibility(queueUrl, receiptHandle, expectedVisibleAt, visibilityTimeout, region, false);
    }

    private boolean changeMessageVisibility(String queueUrl, String receiptHandle, Instant expectedVisibleAt,
                                            int visibilityTimeout, String region, boolean inBatch) {
        try (Operation operation = resetAdmission.enter()) {
            return changeMessageVisibilityAdmitted(queueUrl, receiptHandle, expectedVisibleAt, visibilityTimeout,
                    region, inBatch);
        }
    }

    private boolean changeMessageVisibilityAdmitted(String queueUrl, String receiptHandle, Instant expectedVisibleAt,
                                                    int visibilityTimeout, String region, boolean inBatch) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = getQueueByUrl(storageKey, queueUrl).orElseThrow(SqsService::nonExistentQueue);
        ReceiptHandle handle = checkReceiptHandle(storageKey, receiptHandle, inBatch);
        if (expectedVisibleAt == null
                && (visibilityTimeout < 0 || visibilityTimeout > MAX_VISIBILITY_TIMEOUT_SECONDS)) {
            throw new AwsException("InvalidParameterValue", "Value " + visibilityTimeout
                    + " for parameter VisibilityTimeout is invalid. Reason: VisibilityTimeout must be an integer"
                    + " between 0 and " + MAX_VISIBILITY_TIMEOUT_SECONDS + ".", 400);
        }

        GuardedMessageQueue messages = getOrCreateQueue(storageKey);
        messages.activity().accessed();
        GuardedMessageQueue.HandleResult result =
                messages.changeVisibility(handle, expectedVisibleAt, visibilityTimeout, queue.isFifo());
        rejectUnusableHandle(result, receiptHandle, inBatch);
        if (result == GuardedMessageQueue.HandleResult.MESSAGE_GONE) {
            throw invalidReceiptHandle(receiptHandle,
                    "Message does not exist or is not available for visibility timeout change", inBatch);
        }
        if (result == GuardedMessageQueue.HandleResult.APPLIED && visibilityTimeout == 0) {
            notifyReceivers(storageKey);
        }
        return result == GuardedMessageQueue.HandleResult.APPLIED;
    }

    /**
     * Puts back a message a receive returned that its consumer may not read: visible at once and not counted as
     * received, as if that receive had not taken it ({@link GuardedMessageQueue#putBack}). A message deleted or
     * received again meanwhile is left alone.
     */
    void putBackReceived(String queueUrl, String receiptHandle, String region) {
        try (Operation operation = resetAdmission.enter()) {
            String storageKey = regionKey(region, queueUrl);
            getQueueByUrl(storageKey, queueUrl).orElseThrow(SqsService::nonExistentQueue);
            ReceiptHandle handle = checkReceiptHandle(storageKey, receiptHandle, false);
            GuardedMessageQueue messages = getOrCreateQueue(storageKey);
            if (messages.putBack(handle) == GuardedMessageQueue.HandleResult.APPLIED) {
                notifyReceivers(storageKey);
            }
        }
    }

    private static void rejectUnusableHandle(GuardedMessageQueue.HandleResult result, String receiptHandle,
                                             boolean inBatch) {
        if (result == GuardedMessageQueue.HandleResult.HANDLE_EXPIRED) {
            throw invalidReceiptHandle(receiptHandle, "The receipt handle has expired", inBatch);
        }
    }

    private static AwsException invalidReceiptHandle(String receiptHandle, String reason, boolean inBatch) {
        if (inBatch) {
            return new AwsException("ReceiptHandleIsInvalid", reason, 400);
        }
        return new AwsException("InvalidParameterValue",
                "Value " + receiptHandle + " for parameter ReceiptHandle is invalid. Reason: " + reason + ".", 400);
    }

    /** A batch entry reports every receipt handle error under the ReceiptHandleIsInvalid code. */
    private ReceiptHandle checkReceiptHandle(String storageKey, String receiptHandle, boolean inBatch) {
        if (receiptHandle == null || receiptHandle.isEmpty()) {
            throw new AwsException(inBatch ? "ReceiptHandleIsInvalid" : "MissingParameter",
                    "The request must contain the parameter ReceiptHandle.", 400);
        }
        ReceiptHandle parsed = ReceiptHandle.parse(receiptHandle);
        if (parsed == null) {
            // Outside a batch SQS repeats a handle of the characters it writes its own handles in.
            boolean repeated = !inBatch && HANDLE_CHARACTERS.matcher(receiptHandle).matches();
            throw new AwsException("ReceiptHandleIsInvalid", repeated
                    ? "The input receipt handle \"" + receiptHandle + "\" is not a valid receipt handle."
                    : "The input receipt handle is invalid.", 404);
        }
        if (!parsed.isSignedWith(receiptHandleSecret) || !parsed.belongsTo(storageKey)) {
            throw handleNotValidForQueue(receiptHandle);
        }
        return parsed;
    }

    private static AwsException handleNotValidForQueue(String receiptHandle) {
        return new AwsException("ReceiptHandleIsInvalid",
                "The receipt handle \"" + receiptHandle + "\" is not valid for this queue.", 404);
    }

    public void purgeQueue(String queueUrl, String region) {
        try (Operation operation = resetAdmission.enter()) {
            purgeQueueAdmitted(queueUrl, region);
        }
    }

    private void purgeQueueAdmitted(String queueUrl, String region) {
        String storageKey = regionKey(region, queueUrl);
        ensureQueueExists(storageKey);
        GuardedMessageQueue messages = getOrCreateQueue(storageKey);
        messages.purge();
        messages.activity().accessed();
        if (clearFifoDeduplicationCacheOnPurge) {
            deduplicationCache.remove(storageKey);
            deduplicationIdentityCache.remove(storageKey);
            deduplicationLocks.remove(storageKey);
            if (dedupStore != null) {
                dedupStore.delete(storageKey);
            }
            if (dedupIdentityStore != null) {
                dedupIdentityStore.delete(storageKey);
            }
            if (snsService != null) {
                snsService.clearFifoDeduplicationCacheForSqsQueueSubscriptions(queueUrl, region);
            }
        }
        LOG.infov("Purged queue{0}: {1}",
                clearFifoDeduplicationCacheOnPurge ? " (dedup cache cleared)" : "", queueUrl);
    }

    /**
     * Holds the monitor the tag operations hold: this method stores the live queue, whose tags a tag write that is
     * still being stored has already replaced, and must not store them before that write is committed.
     */
    public synchronized void setQueueAttributes(String queueUrl, Map<String, String> attributes, String region) {
        writeQueueAttributes(queueUrl, attributes, region, AttributeValues.REQUESTED);
    }

    /**
     * Gives a queue the attributes of its stack's last stable state, with values too that a request can no longer set.
     * Whether its dead-letter queue takes messages from it is asked as for any request: the stable template can name
     * another queue by now.
     */
    public synchronized void setFormerQueueAttributes(String queueUrl, Map<String, String> attributes, String region) {
        writeQueueAttributes(queueUrl, attributes, region, AttributeValues.FORMER);
    }

    /**
     * Puts back attributes the queue had before a stack update that failed. The queue held them, so its dead-letter
     * queue is not asked again whether it may be one: like AWS, a changed RedriveAllowPolicy leaves the attributes of
     * the queues that already use the dead-letter queue as they are.
     */
    public synchronized void restoreQueueAttributes(String queueUrl, Map<String, String> attributes, String region) {
        writeQueueAttributes(queueUrl, attributes, region, AttributeValues.RESTORED);
    }

    private void writeQueueAttributes(String queueUrl, Map<String, String> attributes, String region,
                                      AttributeValues values) {
        try (Operation operation = resetAdmission.enter()) {
            writeQueueAttributesAdmitted(queueUrl, attributes, region, values);
        }
    }

    private void writeQueueAttributesAdmitted(String queueUrl, Map<String, String> attributes, String region,
                                              AttributeValues values) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        if (values == AttributeValues.REQUESTED) {
            SqsQueueAttributes.checkAny(attributes);
            SqsQueueAttributes.checkNames(attributes, queue.isFifo());
            SqsQueueAttributes.checkValues(attributes, queue.getAttributes());
            validateRedriveAllowPolicy(attributes);
        }
        validateMaximumMessageSize(attributes);
        attributes = validateMessageRetentionPeriod(attributes);
        validateTimeoutAttributes(attributes);
        validatePolicy(attributes, values, false);
        String redrivePolicy = validateRedrivePolicy(attributes);
        validateFifoQueueAttribute(attributes, queue.isFifo());
        attributes = compactRedrivePolicies(attributes);
        requireDeadLetterTarget(redrivePolicy, queue.isFifo(), region);
        if (values != AttributeValues.RESTORED) {
            requireRedrivePermission(redrivePolicy, ownedQueueArn(queue, region), region);
        }
        Map<String, String> requested = attributes;
        Map<String, String> policyIds = requested != null && requested.containsKey("Policy")
                ? PolicyPrincipalIds.keptBy(iamService, requested.get("Policy")) : queue.getPolicyPrincipalIds();
        commitAttributes(storageKey, queue, policyIds, changed -> {
            if (requested != null) {
                for (Map.Entry<String, String> entry : requested.entrySet()) {
                    if (entry.getValue() == null || entry.getValue().isEmpty()) {
                        changed.remove(entry.getKey());
                    } else {
                        changed.put(entry.getKey(), entry.getValue());
                    }
                }
            }
        });
        redrivePolicyCache.remove(storageKey);
        getOrCreateQueue(storageKey).activity().accessed();
        LOG.infov("Updated attributes for queue: {0}", queueUrl);
    }

    public List<String> listDeadLetterSourceQueues(String queueUrl, String region) {
        ensureQueueExists(regionKey(region, queueUrl));
        String targetArn = regionResolver.buildArn("sqs", region, queueUrl.substring(queueUrl.lastIndexOf('/') + 1));

        List<String> sourceQueues = new ArrayList<>();
        String prefix = region + "::";
        for (Queue q : queueStore.scan(k -> k.startsWith(prefix))) {
            if (targetArn.equals(redriveDlqArn(q))) {
                sourceQueues.add(withCurrentQueueUrl(q, region).getQueueUrl());
            }
        }
        return sourceQueues;
    }

    public String startMessageMoveTask(String sourceArn, String destinationArn, String region) {
        return startMessageMoveTask(sourceArn, destinationArn, 0, region);
    }

    public String startMessageMoveTask(String sourceArn, String destinationArn,
                                       int maxNumberOfMessagesPerSecond, String region) {
        return startMessageMoveTask(sourceArn, destinationArn, maxNumberOfMessagesPerSecond, region, MoveCheck.NONE);
    }

    /**
     * As {@link #startMessageMoveTask(String, String, int, String)}, asking {@code check} before each message is
     * moved: the caller has been checked for the messages the source holds at the start, and this is for the ones
     * that reach it while a throttled task runs. A message the check refuses stays in the source, and the task ends
     * FAILED with the refusal as its reason.
     */
    public String startMessageMoveTask(String sourceArn, String destinationArn,
                                       int maxNumberOfMessagesPerSecond, String region, MoveCheck check) {
        try (Operation operation = resetAdmission.enter()) {
            return startMessageMoveTaskAdmitted(sourceArn, destinationArn, maxNumberOfMessagesPerSecond, region, check);
        }
    }

    private String startMessageMoveTaskAdmitted(String sourceArn, String destinationArn,
                                                int maxNumberOfMessagesPerSecond, String region, MoveCheck check) {
        if (sourceArn == null) {
            throw new AwsException("InvalidParameterValue", "SourceArn is required.", 400);
        }
        String sourceUrl = queueUrlFromArn(sourceArn, region);
        if (sourceUrl == null) {
            throw noMoveTaskQueue("SourceArn", sourceArn);
        }
        String srcKey = regionKey(region, sourceUrl);
        Optional<Queue> srcQueue = queueStore.get(srcKey);
        if (srcQueue.isEmpty()) {
            throw noMoveTaskQueue("SourceArn", sourceArn);
        }
        // Source must be referenced as a DLQ by some other queue's RedrivePolicy.
        if (!isDeadLetterQueue(sourceArn, region)) {
            throw new AwsException("InvalidParameterValue",
                    "Source queue must be configured as a Dead Letter Queue.", 400);
        }
        // Reject a second task that races against a still-active one for the same source.
        // The move runs on a background worker, so RUNNING is the canonical "active" check;
        // the additional 1-second window covers the small gap between StartMessageMoveTask
        // returning and the worker flipping the task to RUNNING (so back-to-back start
        // calls that AWS would reject can't slip through).
        long now = clock.millis();
        for (MoveTask existing : moveTasksByHandle.values()) {
            if (!sourceArn.equals(existing.sourceArn())) {
                continue;
            }
            if (MoveTaskStore.isActive(existing.status())
                    || (now - existing.startedTimestampMillis()) < 1_000) {
                throw new AwsException("InvalidParameterValue",
                        "There is already a task running. Only one active task is allowed for a source queue arn at a given time.",
                        400);
            }
        }

        String destUrl = null;
        if (destinationArn != null) {
            destUrl = queueUrlFromArn(destinationArn, region);
            if (destUrl == null) {
                throw noMoveTaskQueue("DestinationArn", destinationArn);
            }
            String destKey = regionKey(region, destUrl);
            if (queueStore.get(destKey).isEmpty()) {
                throw noMoveTaskQueue("DestinationArn", destinationArn);
            }
        }

        GuardedMessageQueue srcQueueInitial = unexpiredMessages(srcKey, srcQueue.get());
        GuardedMessageQueue.MessageCounts srcCounts = srcQueueInitial.messageCounts();
        long toMove = srcCounts.visible() + srcCounts.inFlight() + srcCounts.delayed();

        String taskHandle = "task-" + UUID.randomUUID();
        // Before the task itself, so that whoever finds the task can cancel it.
        MoveTaskCancellation cancelled = new MoveTaskCancellation();
        moveTaskCancellation.put(taskHandle, cancelled);
        moveTasksByHandle.put(taskHandle, new MoveTask(
                taskHandle, sourceArn, destinationArn,
                maxNumberOfMessagesPerSecond, "RUNNING",
                0L, toMove, clock.millis(), null));

        // Move the first message synchronously inside the request scope so callers
        // that poll the destination immediately after StartMessageMoveTask returns
        // see motion without racing against the executor's thread startup. The
        // remainder runs on the background worker at the requested rate, draining
        // one message at a time so the source queue stays observably populated.
        long initialMoved = 0;
        final String destUrlFinal = destUrl;
        try {
            if (cancelled.unlessRequested(
                    () -> moveOneMessage(srcQueueInitial, srcKey, destUrlFinal, region, check))) {
                initialMoved = 1;
                updateMoveTaskCounter(taskHandle, initialMoved);
            }
        } catch (AwsException refused) {
            finishMoveTask(taskHandle, 0, false, failureReasonOf(refused));
            moveTaskCancellation.remove(taskHandle, cancelled);
            LOG.warnv("Move task {0} failed: {1}", taskHandle, failureReasonOf(refused));
            return taskHandle;
        }

        final long initialMovedFinal = initialMoved;
        long generation = queueResetGeneration;
        moveTaskExecutor.submit(() -> runMoveTask(taskHandle, srcQueueInitial, srcKey,
                destUrlFinal, maxNumberOfMessagesPerSecond, region, sourceArn,
                destinationArn, cancelled, initialMovedFinal, generation, check));

        return taskHandle;
    }

    /** Place a single drained message in its destination according to the rules of
     *  StartMessageMoveTask (explicit destination, or the per-message origin
     *  recorded when it was DLQ'd). Delivers a copy whose per-receive state starts
     *  a fresh life; {@code msg} itself is left untouched so that, if delivery
     *  fails, the caller can restore it to the source exactly as it was.
     *  The copy is encrypted under the key its new queue has now, or under none when that queue
     *  has none, whatever key the source queue's message was encrypted under: the move asks KMS
     *  for a data key of the destination's key to write it.
     *  Returns true when the message was placed. */
    private boolean deliverMovedMessage(Message msg, String destUrl, String region) {
        Message moved = msg.copyForRedrive(timing.clock().instant());
        if (destUrl != null) {
            moved.setKmsKey(queueKey(destUrl, region).map(QueueKey::keyArn).orElse(null));
            String destKey = regionKey(region, destUrl);
            getOrCreateQueue(destKey).addAll(List.of(moved));
            notifyReceivers(destKey);
            return true;
        }
        String sourceUrl = deadLetterSourceUrl(msg, region);
        if (sourceUrl != null) {
            // canDeliverMovedMessage() already confirmed the original source queue exists.
            // The in-memory messagesByQueue map is keyed by the full URL (which carries
            // the account), so addAll on the right storage key lands the message in
            // the queue any future receive will see.
            moved.setKmsKey(queueKey(sourceUrl, region).map(QueueKey::keyArn).orElse(null));
            String originKey = regionKey(region, sourceUrl);
            getOrCreateQueue(originKey).addAll(List.of(moved));
            notifyReceivers(originKey);
            return true;
        }
        return false;
    }

    /** The move worker runs outside any request scope, so the queue lookup must take the
     *  account from the target URL instead of the (absent) request context. */
    private boolean canDeliverMovedMessage(Message msg, String destUrl, String region) {
        String targetUrl = destUrl != null ? destUrl : deadLetterSourceUrl(msg, region);
        return targetUrl != null && getQueueByUrl(regionKey(region, targetUrl), targetUrl).isPresent();
    }

    /** The queue {@code msg} was dead-lettered from; null when it was sent straight to the dead-letter queue. */
    String deadLetterSourceUrl(Message msg, String region) {
        return msg.getDeadLetterQueueSourceArn() != null
                ? queueUrlFromArn(msg.getDeadLetterQueueSourceArn(), region)
                : msg.getOriginalSourceQueueUrl();
    }

    /**
     * Asks {@code check} of {@code message}. A check that fails any other way than by refusing is a refusal too: a
     * message the caller's right to move was not decided is not moved.
     */
    private void requireMoveCheck(MoveCheck check, Message message) {
        try {
            check.require(message);
        } catch (AwsException refused) {
            throw refused;
        } catch (RuntimeException unexpected) {
            LOG.warnv(unexpected, "Could not check whether message {0} may be moved", message.getMessageId());
            throw new AwsException("InternalFailure", "The message could not be checked before it was moved.", 500);
        }
    }

    /** Move the head message of {@code sourceQueue}. Returns {@code false} when there is
     *  nothing to move, the target queue is missing, or delivery failed; in the latter case
     *  the message is put back at the head so the source keeps its order. Throws the refusal
     *  of {@code check}, with the message left at the head. */
    private boolean moveOneMessage(GuardedMessageQueue sourceQueue, String sourceKey, String destUrl, String region,
                                   MoveCheck check) {
        Message message = sourceQueue.drainFirstIf(msg -> {
            if (!canDeliverMovedMessage(msg, destUrl, region)) {
                return false;
            }
            // Throws when the caller may not have this message moved, with the message still at the head.
            requireMoveCheck(check, msg);
            return true;
        });
        if (message == null) {
            return false;
        }
        try {
            if (deliverMovedMessage(message, destUrl, region)) {
                notifyReceivers(sourceKey);
                return true;
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Failed to move a message to {0}", destUrl);
        }
        sourceQueue.restoreFirst(message);
        return false;
    }

    /** Background body of a move task; drains one message at a time so a
     *  positive MaxNumberOfMessagesPerSecond can throttle, CancelMessageMoveTask
     *  has a window to stop the work before it finishes, and the source queue
     *  stays observably populated for the duration of the move (rather than
     *  being drained into worker memory all at once). */
    private void runMoveTask(String taskHandle, GuardedMessageQueue srcQueue, String srcKey, String destUrl,
                             int maxRate, String region, String sourceArn,
                             String destinationArn,
                             MoveTaskCancellation cancelled,
                             long initialMoved, long generation, MoveCheck check) {
        long intervalMillis = maxRate > 0 ? Math.max(1L, 1000L / maxRate) : 0L;
        long moved = initialMoved;
        String failure = null;
        try (Operation operation = resetAdmission.tryEnter()) {
            if (operation == null || generation != queueResetGeneration) {
                cancelled.request();
                return;
            }
            while (!cancelled.isRequested() && !resetAdmission.isPaused()) {
                if (intervalMillis > 0) {
                    try {
                        if (cancelled.awaitRequested(timing, intervalMillis)) {
                            break;
                        }
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
                removeExpiredMessages(srcKey);
                try {
                    if (!cancelled.unlessRequested(() -> moveOneMessage(srcQueue, srcKey, destUrl, region, check))) {
                        break;
                    }
                } catch (AwsException refused) {
                    failure = failureReasonOf(refused);
                    break;
                }
                moved++;
                updateMoveTaskCounter(taskHandle, moved);
            }
        } finally {
            finishMoveTask(taskHandle, moved, cancelled.isRequested(), failure);
            moveTaskCancellation.remove(taskHandle, cancelled);
            LOG.infov("Move task {0} {1}: moved {2} messages from {3} to {4}{5}", taskHandle,
                    cancelled.isRequested() ? "cancelled" : failure != null ? "failed" : "completed", moved,
                    sourceArn, destinationArn != null ? destinationArn : "original source",
                    failure != null ? ": " + failure : "");
        }
    }

    private void updateMoveTaskCounter(String taskHandle, long moved) {
        moveTasksByHandle.recordMoved(taskHandle, moved);
    }

    /**
     * Records a move task's outcome. {@code cancellationRequested} is what the worker saw on its
     * own signal; the store still resolves a task that a cancel has already moved to CANCELLING
     * as CANCELLED. Package-private so a test can replay the worker's terminal write with a stale
     * decision after a cancel has been accepted.
     */
    void finishMoveTask(String taskHandle, long moved, boolean cancellationRequested) {
        finishMoveTask(taskHandle, moved, cancellationRequested, null);
    }

    /** As above, ending the task FAILED with {@code failureReason} unless a cancel was requested or accepted first. */
    void finishMoveTask(String taskHandle, long moved, boolean cancellationRequested, String failureReason) {
        moveTasksByHandle.finish(taskHandle, moved, cancellationRequested, failureReason);
    }

    /** What ListMessageMoveTasks gives as the reason of a task a refusal stopped: the error code and its message. */
    private static String failureReasonOf(AwsException refused) {
        return refused.getErrorCode() + ": " + refused.getMessage();
    }

    public List<MoveTask> listMessageMoveTasks(String sourceArn, String region) {
        if (sourceArn == null) {
            return List.of();
        }
        String sourceUrl = queueUrlFromArn(sourceArn, region);
        if (sourceUrl == null || queueStore.get(regionKey(region, sourceUrl)).isEmpty()) {
            throw noMoveTaskQueue("SourceArn", sourceArn);
        }
        List<MoveTask> matching = new ArrayList<>();
        for (MoveTask t : moveTasksByHandle.values()) {
            if (sourceArn.equals(t.sourceArn())) {
                matching.add(t);
            }
        }
        matching.sort(Comparator.comparingLong(MoveTask::startedTimestampMillis).reversed());
        return matching;
    }

    /** The message move task {@code taskHandle} names, as it stands; empty for no such task. */
    public Optional<MoveTask> moveTask(String taskHandle) {
        return taskHandle == null ? Optional.empty() : Optional.ofNullable(moveTasksByHandle.get(taskHandle));
    }

    public long cancelMessageMoveTask(String taskHandle, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return cancelMessageMoveTaskAdmitted(taskHandle, region);
        }
    }

    private long cancelMessageMoveTaskAdmitted(String taskHandle, String region) {
        if (taskHandle == null) {
            throw new AwsException("InvalidParameterValue", "TaskHandle is required.", 400);
        }
        MoveTask task = moveTasksByHandle.get(taskHandle);
        if (task == null) {
            throw new AwsException("InvalidParameterValue", "Value for parameter TaskHandle is invalid.", 400);
        }
        if (!MoveTaskStore.isActive(task.status())) {
            throw new AwsException("InvalidParameterValue", "Only active tasks can be cancelled.", 400);
        }
        // As on AWS the task reports CANCELLING at once and CANCELLED when the worker has
        // stopped: the worker is woken out of its throttle wait rather than left to notice the
        // cancel after the interval, and its finally block writes CANCELLED and the final count.
        moveTasksByHandle.transition(taskHandle, "RUNNING", "CANCELLING");
        MoveTaskCancellation cancellation = moveTaskCancellation.get(taskHandle);
        if (cancellation != null) {
            cancellation.request();
        }
        return moveTasksByHandle.getCurrentOrDefault(taskHandle, task).approximateNumberOfMessagesMoved();
    }

    /** Why {@code arn}, given as {@code parameter} of a message move task's request, names no queue here. */
    private static AwsException noMoveTaskQueue(String parameter, String arn) {
        return AwsArnUtils.isArnFor(arn, "sqs") ? noSuchResource(parameter) : new AwsException("InvalidParameterValue",
                "You must use this format to specify the " + parameter
                        + ": arn:<partition>:<service>:<region>:<account-id>:<resource-id>", 400);
    }

    private static AwsException noSuchResource(String parameter) {
        return new AwsException("ResourceNotFoundException",
                "The resource that you specified for the " + parameter + " parameter doesn't exist.", 404);
    }

    private boolean isDeadLetterQueue(String queueArn, String region) {
        String prefix = region + "::";
        for (Queue q : queueStore.scan(k -> k.startsWith(prefix))) {
            if (queueArn.equals(redriveDlqArn(q))) {
                return true;
            }
        }
        return false;
    }

    private static String redriveDlqArn(Queue queue) {
        return redriveDlqArn(queue.getAttributes().get("RedrivePolicy"));
    }

    private static String redriveDlqArn(String raw) {
        if (raw == null) {
            return null;
        }
        try {
            JsonNode policy = JacksonConfig.jsonMapper().readTree(raw);
            JsonNode dlqArn = policy.get("deadLetterTargetArn");
            return dlqArn != null && !dlqArn.isNull() ? JsonNodes.asText(dlqArn) : null;
        } catch (Exception e) {
            return null;
        }
    }

    public record ChangeVisibilityBatchEntry(String id, String receiptHandle, int visibilityTimeout) {
    }

    public record BatchResultEntry(String id, boolean success, String errorCode, String errorMessage) {
    }

    public List<BatchResultEntry> changeMessageVisibilityBatch(String queueUrl,
                                                               List<ChangeVisibilityBatchEntry> entries, String region) {
        try (Operation operation = resetAdmission.enter()) {
            return changeMessageVisibilityBatchAdmitted(queueUrl, entries, region);
        }
    }

    private List<BatchResultEntry> changeMessageVisibilityBatchAdmitted(String queueUrl,
                                                                        List<ChangeVisibilityBatchEntry> entries,
                                                                        String region) {
        ensureQueueExists(regionKey(region, queueUrl), queueUrl);
        List<BatchResultEntry> results = new ArrayList<>();
        for (ChangeVisibilityBatchEntry entry : entries) {
            try {
                changeMessageVisibility(queueUrl, entry.receiptHandle(), null, entry.visibilityTimeout(), region, true);
                results.add(new BatchResultEntry(entry.id(), true, null, null));
            } catch (AwsException e) {
                results.add(new BatchResultEntry(entry.id(), false, e.getErrorCode(), e.getMessage()));
            }
        }
        return results;
    }

    public synchronized void tagQueue(String queueUrl, Map<String, String> tags, String region) {
        writeQueueTags(queueUrl, tags, region, false);
    }

    /** Gives a queue back the tags it had before a stack update that failed, more or longer ones than it may get. */
    public synchronized void restoreQueueTags(String queueUrl, Map<String, String> tags, String region) {
        writeQueueTags(queueUrl, tags, region, true);
    }

    private void writeQueueTags(String queueUrl, Map<String, String> tags, String region, boolean restoring) {
        try (Operation operation = resetAdmission.enter()) {
            writeQueueTagsAdmitted(queueUrl, tags, region, restoring);
        }
    }

    private void writeQueueTagsAdmitted(String queueUrl, Map<String, String> tags, String region, boolean restoring) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        // A store that refuses the write leaves the queue the tags it had: IAM reads them for aws:ResourceTag.
        Map<String, String> previous = queue.getTags();
        if (!restoring) {
            SqsQueueTags.checkAdded(queue.getQueueName(), previous == null ? Map.of() : previous, tags);
        }
        if (tags != null) {
            queue.setTags(TagCommits.with(previous, tags));
        }
        TagCommits.put(queueStore, storageKey, queue, previous, queue::setTags);
        LOG.infov("Tagged queue: {0}", queueUrl);
    }

    public synchronized void untagQueue(String queueUrl, List<String> tagKeys, String region) {
        try (Operation operation = resetAdmission.enter()) {
            untagQueueAdmitted(queueUrl, tagKeys, region);
        }
    }

    private void untagQueueAdmitted(String queueUrl, List<String> tagKeys, String region) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        Map<String, String> previous = queue.getTags();
        SqsQueueTags.checkRemoved(previous == null ? Map.of() : previous, tagKeys);
        if (tagKeys != null) {
            queue.setTags(TagCommits.without(previous, tagKeys));
        }
        TagCommits.put(queueStore, storageKey, queue, previous, queue::setTags);
        LOG.infov("Untagged queue: {0}", queueUrl);
    }

    /**
     * The ARN of the queue {@code queueUrl} reaches from {@code region}, looked up as the handlers look it up: in the
     * account the URL's path names, and the queue of that name held in the Region. Empty when there is no such queue.
     */
    Optional<String> heldQueueArn(String queueUrl, String region) {
        return getQueueByUrl(regionKey(region, queueUrl), queueUrl).map(queue -> AwsArnUtils.Arn.of("sqs", region,
                queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId(),
                queue.getQueueName()).toString());
    }

    /** The {@code QueueArn} of {@code queue}. It names the queue's owner, which a caller in another account is not. */
    private String ownedQueueArn(Queue queue, String region) {
        String owner = queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId();
        return regionResolver.buildArn("sqs", region, owner, queue.getQueueName());
    }

    /**
     * The tags of the queue {@code queueName} held in {@code region} of {@code account}, read in place under the key
     * the handlers read; none when there is no such queue.
     */
    Map<String, String> queueTagsInAccount(String account, String region, String queueName) {
        return queueInAccount(account, region, queueName).map(Queue::getTags).filter(Objects::nonNull)
                .orElse(Map.of());
    }

    /** Whether the queue {@code queueName} is held in {@code region} of {@code account}, read in place. */
    boolean holdsQueueInAccount(String account, String region, String queueName) {
        return queueInAccount(account, region, queueName).isPresent();
    }

    private Optional<Queue> queueInAccount(String account, String region, String queueName) {
        String storageKey = regionKey(region, "sqs://queue/" + account + "/" + queueName);
        return AccountAwareStorageBackend.readInAccount(queueStore, account, storageKey);
    }

    private static final ObjectMapper POLICY_MAPPER = JacksonConfig.jsonMapper();

    /** Holds the tag operations' monitor, as {@link #setQueueAttributes} does. */
    public synchronized void addPermission(String queueUrl, String label, List<String> awsAccountIds,
                                           List<String> actionNames, String region) {
        try (Operation operation = resetAdmission.enter()) {
            addPermissionAdmitted(queueUrl, label, awsAccountIds, actionNames, region);
        }
    }

    private void addPermissionAdmitted(String queueUrl, String label, List<String> awsAccountIds,
                                       List<String> actionNames, String region) {
        if (label == null || label.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "Value for parameter Label is invalid.", 400);
        }
        if (awsAccountIds == null || awsAccountIds.isEmpty()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter AWSAccountId.", 400);
        }
        if (actionNames == null || actionNames.isEmpty()) {
            throw new AwsException("MissingParameter",
                    "The request must contain the parameter ActionName.", 400);
        }

        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));

        ObjectNode policy = parsePolicyOrEmpty(queue.getAttributes().get("Policy"));
        ArrayNode statements = ensureStatementArray(policy);

        for (JsonNode stmt : statements) {
            if (label.equals(stmt.path("Sid").asText(null))) {
                throw new AwsException("InvalidParameterValue",
                        "Value " + label + " for parameter Label is invalid. " +
                                "Reason: Already exists.", 400);
            }
        }

        ObjectNode statement = POLICY_MAPPER.createObjectNode();
        statement.put("Sid", label);
        statement.put("Effect", "Allow");
        ObjectNode principal = statement.putObject("Principal");
        ArrayNode awsArns = principal.putArray("AWS");
        for (String accountId : awsAccountIds) {
            awsArns.add(AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "iam", accountId, IamResourceType.ROOT.prefix()).toString());
        }
        ArrayNode actions = statement.putArray("Action");
        for (String action : actionNames) {
            actions.add("SQS:" + action);
        }
        statement.put("Resource", regionResolver.buildArn("sqs", region, queue.getQueueName()));
        statements.add(statement);

        commitAttributes(storageKey, queue, queue.getPolicyPrincipalIds(),
                changed -> changed.put("Policy", policy.toString()));
        LOG.infov("Added permission {0} to queue {1}", label, queueUrl);
    }

    /** Holds the tag operations' monitor, as {@link #setQueueAttributes} does. */
    public synchronized void removePermission(String queueUrl, String label, String region) {
        try (Operation operation = resetAdmission.enter()) {
            removePermissionAdmitted(queueUrl, label, region);
        }
    }

    private void removePermissionAdmitted(String queueUrl, String label, String region) {
        if (label == null || label.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "Value for parameter Label is invalid.", 400);
        }

        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));

        ObjectNode policy = parsePolicyOrEmpty(queue.getAttributes().get("Policy"));
        ArrayNode statements = ensureStatementArray(policy);

        int removeIndex = -1;
        for (int i = 0; i < statements.size(); i++) {
            if (label.equals(statements.get(i).path("Sid").asText(null))) {
                removeIndex = i;
                break;
            }
        }
        if (removeIndex < 0) {
            throw new AwsException("InvalidParameterValue",
                    "Value " + label + " for parameter Label is invalid. " +
                            "Reason: can't find label on existing policy.", 400);
        }
        statements.remove(removeIndex);

        Map<String, String> policyIds = statements.isEmpty() ? null : queue.getPolicyPrincipalIds();
        commitAttributes(storageKey, queue, policyIds, changed -> {
            if (statements.isEmpty()) {
                changed.remove("Policy");
            } else {
                changed.put("Policy", policy.toString());
            }
        });
        LOG.infov("Removed permission {0} from queue {1}", label, queueUrl);
    }

    /**
     * Gives the queue a new attribute map, the old one with {@code change} applied, and stores it. The queue's policy
     * is among the attributes and IAM reads it, so a store that refuses the write leaves the queue the attributes and
     * the modification time it had, and a map a reader took is never changed. Under the monitor the tag operations
     * hold, so no other write stores the queue while this one is uncommitted. {@code policyIds} are the unique ids of
     * the principals of the policy the queue has then; they are set after the policy and read before it
     * ({@link #shownPolicy}), so a policy is never read with the ids of a later one.
     */
    private void commitAttributes(String storageKey, Queue queue, Map<String, String> policyIds,
                                  Consumer<Map<String, String>> change) {
        Map<String, String> previous = queue.getAttributes();
        Map<String, String> previousIds = queue.getPolicyPrincipalIds();
        Instant previousModified = queue.getLastModifiedTimestamp();
        Map<String, String> next = new HashMap<>(previous);
        change.accept(next);
        queue.setAttributes(next);
        queue.setPolicyPrincipalIds(policyIds);
        queue.setLastModifiedTimestamp(timing.clock().instant());
        TagCommits.put(queueStore, storageKey, queue, previous, restored -> {
            queue.setPolicyPrincipalIds(previousIds);
            queue.setAttributes(restored);
            queue.setLastModifiedTimestamp(previousModified);
        });
    }

    /** The policy of {@code queue} as it is shown and evaluated ({@link PolicyPrincipalIds#shownBy}). */
    private Optional<String> shownPolicy(Queue queue) {
        Map<String, String> ids = queue.getPolicyPrincipalIds();
        return Optional.ofNullable(
                PolicyPrincipalIds.shownBy(iamService, queue.getAttributes().get("Policy"), ids));
    }

    private static ObjectNode parsePolicyOrEmpty(String raw) {
        if (raw == null || raw.isBlank()) {
            ObjectNode policy = POLICY_MAPPER.createObjectNode();
            policy.put("Version", "2012-10-17");
            policy.putArray("Statement");
            return policy;
        }
        JsonNode parsed;
        try {
            parsed = POLICY_MAPPER.readTree(raw);
        } catch (Exception e) {
            throw invalidPolicy();
        }
        if (!(parsed instanceof ObjectNode obj)) {
            throw invalidPolicy();
        }
        if (!obj.has("Version")) {
            obj.put("Version", "2012-10-17");
        }
        return obj;
    }

    private static ArrayNode ensureStatementArray(ObjectNode policy) {
        JsonNode existing = policy.get("Statement");
        if (existing instanceof ArrayNode arr) {
            return arr;
        }
        ArrayNode arr = policy.putArray("Statement");
        if (existing instanceof ObjectNode singleStatement) {
            arr.add(singleStatement);
        }
        return arr;
    }

    public Map<String, String> listQueueTags(String queueUrl, String region) {
        String storageKey = regionKey(region, queueUrl);
        Queue queue = queueStore.get(storageKey)
                .orElseThrow(() -> new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                        "The specified queue does not exist.", 400));
        return new LinkedHashMap<>(queue.getTags());
    }

    /**
     * Default SenderId for messages with no caller principal (internal producers such as SNS,
     * S3 notifications or EventBridge): the account that owns the queue (parsed from the queue
     * URL when present), otherwise the configured default account.
     */
    public String senderIdFor(String queueUrl) {
        String fromUrl = accountFromQueueUrl(normalizeQueueUrl(queueUrl));
        return fromUrl != null ? fromUrl : regionResolver.getAccountId();
    }

    /**
     * The QueueUrl handed back to clients. The {@code floci} strategy, the default, returns floci's
     * own endpoint form, {@code <base-url>/<account>/<name>}. The {@code aws} strategy returns
     * the AWS form, {@code https://sqs.<region>.<dnsSuffix>/<account>/<name>}, for tooling that
     * parses queue URLs. Lookups key off the URL path, so either form is accepted on input.
     */
    private String buildQueueUrl(String region, String accountId, String queueName) {
        if (endpointStrategy != EndpointStrategy.AWS) {
            return baseUrl + "/" + accountId + "/" + queueName;
        }
        String effectiveRegion = region != null && !region.isBlank() ? region : regionResolver.getDefaultRegion();
        return "https://" + AwsEndpoints.host("sqs", effectiveRegion) + "/" + accountId + "/" + queueName;
    }

    /**
     * Reports a stored queue under the URL a fresh CreateQueue would return, so queues persisted
     * by an earlier version, or under the other endpoint strategy, list consistently.
     */
    private Queue withCurrentQueueUrl(Queue queue, String region) {
        String accountId = queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId();
        queue.setQueueUrl(buildQueueUrl(region, accountId, queue.getQueueName()));
        return queue;
    }

    /**
     * Accepts a full queue URL or a bare queue name and returns a canonical
     * full URL.  AWS SQS allows clients to pass either form in the QueueUrl
     * field; this mirrors that behavior so lookups succeed regardless of what
     * the caller supplied.
     */
    private String normalizeQueueUrl(String queueUrl) {
        if (queueUrl == null) {
            return null;
        }
        if (queueUrl.contains("://")) {
            return queueUrl;
        }
        // Bare queue name — construct the full URL the same way createQueue does.
        return baseUrl + "/" + regionResolver.getAccountId() + "/" + queueUrl;
    }

    /**
     * The ARN of the queue {@code queueUrl} reaches from {@code region}, read as the lookups read it:
     * the path names the account and the queue, the host does not count, and a value that names no
     * account is in {@code defaultAccount}.
     */
    public static String queueArn(String queueUrl, String partition, String region, String defaultAccount) {
        String url = queueUrl.contains("://") ? queueUrl : "sqs://queue/" + defaultAccount + "/" + queueUrl;
        String path = extractQueuePath(url);
        String account = accountFromQueueUrl(url);
        return new AwsArnUtils.Arn(partition, "sqs", region, account != null ? account : defaultAccount,
                path.substring(path.lastIndexOf('/') + 1)).toString();
    }

    /**
     * The customer managed KMS key a queue is encrypted with, as its owner's account and Region read the
     * {@code KmsMasterKeyId} it names: the key's ARN when KMS holds it, the name as given when it holds none.
     *
     * @param queueArn            the queue, which the encryption context of a request on the key names
     * @param keyArn              the key, or the name as given when KMS holds no such key
     * @param reusePeriodSeconds  how long a data key is kept, {@code KmsDataKeyReusePeriodSeconds}
     */
    public record QueueKey(String queueArn, String keyArn, int reusePeriodSeconds) {
    }

    /**
     * The key the queue {@code queueUrl} names is encrypted with, as of now. Empty when the queue does not exist or
     * is not encrypted with a KMS key: unencrypted, or with the SQS-owned key (SSE-SQS), which no one is asked for.
     */
    public Optional<QueueKey> queueKey(String queueUrl, String region) {
        return getQueueByUrl(regionKey(region, queueUrl), queueUrl).flatMap(queue -> queueKey(queue, region));
    }

    private Optional<QueueKey> queueKey(Queue queue, String region) {
        String name = queue.getAttributes().get("KmsMasterKeyId");
        if (name == null || name.isEmpty()) {
            return Optional.empty();
        }
        String account = queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId();
        String key = kmsService == null ? name : kmsService.findKeyArnOfAccount(name, account, region).orElse(name);
        return Optional.of(new QueueKey(queueArnOf(queue, region), key,
                dataKeyReusePeriodSeconds(queue.getAttributes().get("KmsDataKeyReusePeriodSeconds"))));
    }

    private String queueArnOf(Queue queue, String region) {
        String account = queue.getAccountId() != null ? queue.getAccountId() : regionResolver.getAccountId();
        return regionResolver.buildArn("sqs", region, account, queue.getQueueName());
    }

    /** The reuse period the attribute gives, within the range AWS documents; five minutes when it names none. */
    private static int dataKeyReusePeriodSeconds(String value) {
        if (value == null || value.isBlank()) {
            return DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS;
        }
        try {
            return Math.min(MAX_DATA_KEY_REUSE_PERIOD_SECONDS,
                    Math.max(MIN_DATA_KEY_REUSE_PERIOD_SECONDS, Integer.parseInt(value.trim())));
        } catch (NumberFormatException ignored) {
            return DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS;
        }
    }

    /**
     * As {@link #queueKey(String, String)} for the queue the ARN {@code queueArn} names, read from its own account and
     * Region whichever account the caller is in.
     */
    public Optional<QueueKey> queueKeyOfArn(String queueArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(queueArn);
        String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, "sqs://queue");
        return getQueueByUrl(regionKey(arn.region(), queueUrl), queueUrl)
                .flatMap(queue -> queueKey(queue, arn.region()));
    }

    /**
     * What a receive from a queue decrypts with: the KMS keys the messages it can return were encrypted with when they
     * were sent, which are not always the queue's own key of today, as a message keeps its key through a change of the
     * queue's and through a dead-letter queue. A queue that can return no message names none, as SQS asks KMS for
     * nothing then. A message in flight or delayed is not counted: receiving does not decrypt it.
     *
     * @param queueArn           the queue, or null when it does not exist
     * @param reusePeriodSeconds how long a data key is kept, {@code KmsDataKeyReusePeriodSeconds}
     * @param keyArns            the keys, each as the queue's account and Region name it; empty for a queue that
     *                           returns nothing stored under a KMS key
     */
    public record ReceiveKeys(String queueArn, int reusePeriodSeconds, Set<String> keyArns) {
    }

    public ReceiveKeys receiveKeys(String queueUrl, String region) {
        return storedKeys(queueUrl, region, true).keys();
    }

    /**
     * The queue and reuse period a receive asks KMS under, as {@link #receiveKeys} gives them, without reading the
     * queue's messages: for a caller that names the keys itself, such as the messages a receive returned.
     */
    public ReceiveKeys receiveContext(String queueUrl, String region) {
        Optional<Queue> found = getQueueByUrl(regionKey(region, queueUrl), queueUrl);
        if (found.isEmpty()) {
            return new ReceiveKeys(null, DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS, Set.of());
        }
        Queue queue = found.get();
        return new ReceiveKeys(queueArnOf(queue, region),
                dataKeyReusePeriodSeconds(queue.getAttributes().get("KmsDataKeyReusePeriodSeconds")), Set.of());
    }

    /**
     * What a message move task reads and writes: the keys of every message of the source queue it moves, whether it
     * is visible, in flight or delayed, and the queues those messages were sent to before they were dead-lettered,
     * where a move without a destination puts them back.
     *
     * @param keys             as {@link ReceiveKeys}, for every message the source holds
     * @param originalQueueUrls the queues the messages came from; empty when none records one
     */
    public record MoveSource(ReceiveKeys keys, Set<String> originalQueueUrls) {
    }

    /**
     * The queue and reuse period a message move reads its source under, as {@link #receiveContext} gives them for a
     * queue the ARN names, without reading the queue's messages; a queue that does not exist names none.
     */
    public ReceiveKeys moveContext(String sourceArn, String region) {
        String sourceUrl = sourceArn == null ? null : queueUrlFromArn(sourceArn, region);
        return sourceUrl == null ? new ReceiveKeys(null, DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS, Set.of())
                : receiveContext(sourceUrl, region);
    }

    public MoveSource moveSource(String sourceArn, String region) {
        String sourceUrl = sourceArn == null ? null : queueUrlFromArn(sourceArn, region);
        if (sourceUrl == null) {
            return new MoveSource(new ReceiveKeys(null, DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS, Set.of()), Set.of());
        }
        return storedKeys(sourceUrl, region, false);
    }

    /**
     * As {@link #queueKey(String, String)} for the queue the ARN {@code queueArn} names in the Region of the request,
     * as a message move task finds its destination. Empty when the ARN names no queue of this service.
     */
    public Optional<QueueKey> queueKeyByArn(String queueArn, String region) {
        String queueUrl = queueArn == null ? null : queueUrlFromArn(queueArn, region);
        return queueUrl == null ? Optional.empty() : queueKey(queueUrl, region);
    }

    private MoveSource storedKeys(String queueUrl, String region, boolean visibleOnly) {
        String storageKey = regionKey(region, queueUrl);
        Optional<Queue> found = getQueueByUrl(storageKey, queueUrl);
        if (found.isEmpty()) {
            return new MoveSource(new ReceiveKeys(null, DEFAULT_DATA_KEY_REUSE_PERIOD_SECONDS, Set.of()), Set.of());
        }
        Queue queue = found.get();
        Set<String> keys = new LinkedHashSet<>();
        Set<String> origins = new LinkedHashSet<>();
        Instant now = timing.clock().instant();
        List<Message> stored;
        try (Operation operation = resetAdmission.enter()) {
            stored = unexpiredMessages(storageKey, queue).peekAll();
        }
        for (Message message : stored) {
            if (visibleOnly && !message.isVisible(now)) {
                continue;
            }
            if (message.getKmsKey() != null) {
                keys.add(message.getKmsKey());
            }
            String origin = deadLetterSourceUrl(message, region);
            if (origin != null) {
                origins.add(origin);
            }
        }
        return new MoveSource(new ReceiveKeys(queueArnOf(queue, region),
                dataKeyReusePeriodSeconds(queue.getAttributes().get("KmsDataKeyReusePeriodSeconds")), keys), origins);
    }

    /**
     * The {@code Policy} attribute of the queue {@code queueArn} names, as {@link #shownPolicy} gives it, read from its
     * account and Region whichever account the caller is in. Empty when the queue does not exist or has no policy.
     */
    public Optional<String> findQueuePolicy(String queueArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(queueArn);
        String queueUrl = AwsArnUtils.arnToQueueUrl(queueArn, "sqs://queue");
        return getQueueByUrl(regionKey(arn.region(), queueUrl), queueUrl)
                .flatMap(this::shownPolicy)
                .filter(policy -> !policy.isBlank());
    }

    private String regionKey(String region, String queueUrl) {
        return region + "::" + extractQueuePath(normalizeQueueUrl(queueUrl));
    }

    /**
     * Extracts the path portion from a queue URL so that lookups work regardless
     * of which hostname the client used (e.g. localhost vs localhost.localstack.cloud).
     */
    public static String extractQueuePath(String queueUrl) {
        if (queueUrl == null) {
            return "";
        }
        // Find the path after host:port — e.g. http://host:4566/000000000000/my-queue -> /000000000000/my-queue
        int schemeEnd = queueUrl.indexOf("://");
        if (schemeEnd < 0) {
            return queueUrl;
        }
        int pathStart = queueUrl.indexOf('/', schemeEnd + 3);
        if (pathStart < 0) {
            return queueUrl;
        }
        return accountAndName(queueUrl.substring(pathStart));
    }

    /**
     * The last two segments of a queue path, {@code /<account>/<name>}, so a path a base URL
     * prefixes, such as {@code /sqs/<account>/<name>}, keys the same queue as the AWS form.
     */
    private static String accountAndName(String path) {
        int last = path.lastIndexOf('/');
        int previous = last > 0 ? path.lastIndexOf('/', last - 1) : -1;
        return previous > 0 ? path.substring(previous) : path;
    }

    private GuardedMessageQueue unexpiredMessages(String storageKey, Queue queue) {
        GuardedMessageQueue messages = getOrCreateQueue(storageKey);
        messages.removeExpired(retentionCutoff(queue));
        return messages;
    }

    private Instant retentionCutoff(Queue queue) {
        int retentionSeconds = DEFAULT_MESSAGE_RETENTION_PERIOD_SECONDS;
        String value = queue.getAttributes().get("MessageRetentionPeriod");
        if (value != null) {
            try {
                retentionSeconds = Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                LOG.debugv("Ignoring invalid MessageRetentionPeriod {0} on queue {1}", value, queue.getQueueUrl());
            }
        }
        return timing.clock().instant().minusSeconds(retentionSeconds);
    }

    /** Frees the memory and storage held by expired messages. Reads already skip them. */
    void deleteExpiredMessages() {
        try (Operation operation = resetAdmission.tryEnter()) {
            if (operation == null) {
                return;
            }
            for (String storageKey : messagesByQueue.keySet()) {
                removeExpiredMessages(storageKey);
            }
        }
    }

    /**
     * One active queue's AWS/SQS metrics for one publication, with the queue's tags, a map TagQueue and UntagQueue
     * replace rather than change.
     */
    record QueueMetrics(String accountId, String region, String queueName, boolean fifo,
                        GuardedMessageQueue.Gauges gauges, SqsQueueActivity.Snapshot activity,
                        Map<String, String> tags) {

        /** The queue's ARN. */
        String queueArn() {
            return AwsArnUtils.Arn.of("sqs", region, accountId, queueName).toString();
        }
    }

    /**
     * The AWS/SQS metrics of every queue CloudWatch considers active: one that holds a message or
     * was acted on in the last six hours. Each queue's activity since the previous call is handed
     * over, so every call starts the next sample window.
     */
    List<QueueMetrics> collectQueueMetrics(Instant now) {
        try (Operation operation = resetAdmission.tryEnter()) {
            return operation == null ? List.of() : queueMetrics(now);
        }
    }

    private List<QueueMetrics> queueMetrics(Instant now) {
        Instant activeSince = now.minus(METRICS_ACTIVE_WINDOW);
        List<QueueMetrics> metrics = new ArrayList<>();
        messagesByQueue.forEach((storageKey, messages) -> {
            int separator = storageKey.indexOf("::");
            String queueUrl = baseUrl + storageKey.substring(separator + 2);
            Queue queue = getQueueByUrl(storageKey, queueUrl).orElse(null);
            // A queue deleted and created again meanwhile has a new message queue; this one is gone.
            if (queue == null || messagesByQueue.get(storageKey) != messages) {
                return;
            }
            messages.removeExpired(retentionCutoff(queue));
            GuardedMessageQueue.Gauges gauges = messages.gauges(now);
            SqsQueueActivity.Snapshot activity = messages.activity().drain();
            Instant lastActivity = activity.lastActivity();
            if (gauges.isEmpty() && (lastActivity == null || lastActivity.isBefore(activeSince))) {
                return;
            }
            metrics.add(new QueueMetrics(accountFromQueueUrl(queueUrl), storageKey.substring(0, separator),
                    queue.getQueueName(), queue.isFifo(), gauges, activity, queue.getTags()));
        });
        return metrics;
    }

    private void removeExpiredMessages(String storageKey) {
        GuardedMessageQueue messages = messagesByQueue.get(storageKey);
        if (messages == null) {
            return;
        }
        String queueUrl = baseUrl + storageKey.substring(storageKey.indexOf("::") + 2);
        getQueueByUrl(storageKey, queueUrl).ifPresent(queue -> messages.removeExpired(retentionCutoff(queue)));
    }

    private void ensureQueueExists(String storageKey) {
        if (queueStore.get(storageKey).isEmpty()) {
            throw nonExistentQueue();
        }
    }

    /** Looks the queue up in the account its URL names, as the message operations do, not the caller's. */
    private void ensureQueueExists(String storageKey, String queueUrl) {
        if (getQueueByUrl(storageKey, queueUrl).isEmpty()) {
            throw nonExistentQueue();
        }
    }

    /**
     * {@code refused}, or AWS's answer for an address instead when it says that {@code queueUrl} names no queue and the
     * account in the URL is no account ID.
     */
    static AwsException addressed(AwsException refused, String queueUrl) {
        if (queueUrl == null || !"AWS.SimpleQueueService.NonExistentQueue".equals(refused.getErrorCode())) {
            return refused;
        }
        Matcher url = QUEUE_URL.matcher(queueUrl);
        return !url.matches() || AccountResolver.isAccountId(url.group(2)) ? refused : new AwsException("InvalidAddress",
                "The address " + url.group(1) + " is not valid for this endpoint.", 404);
    }

    static AwsException nonExistentQueue() {
        return new AwsException("AWS.SimpleQueueService.NonExistentQueue",
                "The specified queue does not exist.", 400);
    }

    /**
     * Looks up a queue by URL, deriving the account from the URL path rather than from request
     * context. This allows background workers (e.g. pollers) to access queues for any account
     * without a live CDI request scope.
     */
    private Optional<Queue> getQueueByUrl(String storageKey, String queueUrl) {
        if (queueStore instanceof AccountAwareStorageBackend<Queue> aware) {
            String accountId = accountFromQueueUrl(normalizeQueueUrl(queueUrl));
            if (accountId != null) {
                return aware.getForAccount(accountId, storageKey);
            }
        }
        return queueStore.get(storageKey);
    }

    /**
     * The account a queue URL names, read the way this service keys a queue: the first of the last two
     * path segments, when it is a twelve-digit account id. Null when the URL names none.
     */
    public static String queueAccount(String queueUrl) {
        return accountFromQueueUrl(queueUrl);
    }

    private static String accountFromQueueUrl(String queueUrl) {
        String path = extractQueuePath(queueUrl); // "/000000000001/queueName"
        if (path == null || path.isEmpty()) {
            return null;
        }
        String trimmed = path.startsWith("/") ? path.substring(1) : path;
        int slash = trimmed.indexOf('/');
        String candidate = slash > 0 ? trimmed.substring(0, slash) : trimmed;
        return candidate.matches("\\d{12}") ? candidate : null;
    }
}
