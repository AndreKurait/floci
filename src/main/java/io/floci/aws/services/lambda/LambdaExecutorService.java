package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.ApplicationLoaderThreads;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DelayedTaskScheduler;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.FileSystemMountException;
import io.floci.aws.services.lambda.launcher.HostStartFailure;
import io.floci.aws.services.lambda.launcher.InvocationLogTail;
import io.floci.aws.services.lambda.launcher.LambdaInitException;
import io.floci.aws.services.lambda.model.FunctionEventInvokeConfig;
import io.floci.aws.services.lambda.model.InvocationTimer;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.services.xray.XraySegmentRecorder;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Orchestrates Lambda function invocations.
 * Handles RequestResponse (sync), Event (async fire-and-forget), and DryRun modes.
 *
 * <p>An Event invocation answers 202 straight away and hands the final outcome to
 * {@link AsyncInvokeDestinationRouter}, which delivers it to the function's configured destination
 * when it has one. The first attempt runs on the pool; a failed attempt is retried on a virtual
 * thread after the configured delay, as AWS waits one minute and then two.
 */
@ApplicationScoped
public class LambdaExecutorService implements Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(LambdaExecutorService.class);
    /** Extra time for a newly started runtime to request its first invocation. */
    private static final int RUNTIME_DISPATCH_GRACE_SECONDS = 2;
    /** How long an attempt that found the function's concurrency in use first waits before asking again. */
    private static final long THROTTLED_RETRY_FIRST_WAIT_MS = 1000;
    /** Each further wait of an attempt that keeps finding the concurrency in use doubles, up to this. */
    static final Duration THROTTLED_RETRY_MAX_WAIT = Duration.ofSeconds(30);
    /**
     * Retries run on virtual threads rather than the pool: once the pool's queue is full its
     * caller-runs fallback would run a whole attempt on the JDK's shared delay thread, which also
     * fires the invocation timeouts that attempt may be waiting on.
     *
     * <p>A delayed retry is started by that delay thread, so each runs with this application's class loader rather
     * than the delay thread's, as {@link ApplicationLoaderThreads} explains.
     */
    static final Executor RETRY_THREADS = ApplicationLoaderThreads.virtual(LambdaExecutorService.class,
            "lambda-async-retry");
    private static final Executor ENVIRONMENT_THREADS = ApplicationLoaderThreads.virtual(LambdaExecutorService.class,
            "lambda-environment-release");
    private static final DelayedTaskScheduler DELAYED_RETRY_THREADS = (task, delayMs) ->
            CompletableFuture.delayedExecutor(delayMs, TimeUnit.MILLISECONDS, RETRY_THREADS).execute(task);

    private final WarmPool warmPool;
    private final ObjectMapper objectMapper;
    private final LambdaConcurrencyLimiter concurrencyLimiter;
    /** Null in the constructor tests use, which exercise execution rather than delivery. */
    private final AsyncInvokeDestinationRouter destinationRouter;
    private final Instance<LambdaService> lambdaServiceInstance;
    private final LambdaService directLambdaService;
    private final Clock clock;
    private final long asyncRetryDelayMs;
    private final long throttledRetryMaxWaitMs;
    private final DelayedTaskScheduler retryScheduler;
    private final boolean dockerExecutor;
    private final int initTimeoutSeconds;
    /** Moved on by a reset so that retries still waiting from before it are dropped. */
    private final AtomicLong generation = new AtomicLong();
    private final Map<String, Long> deletions = new ConcurrentHashMap<>();
    /** The accounts closed for good since the last reset. Their pending events are dropped as a deleted function's. */
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();
    private final ExecutorService asyncExecutor;
    /** The time invocations are measured on and the waits they make; the system's outside tests. */
    private final InvocationTimer timer;
    /** Records the X-Ray segments of an Active function; null in the constructors tests use. */
    private final XraySegmentRecorder xray;
    /** Counts the invocations for the AWS/Lambda function metrics; null in the constructors tests use. */
    private final LambdaInvocationActivity activity;

    @Inject
    public LambdaExecutorService(WarmPool warmPool,
                                 ObjectMapper objectMapper,
                                 LambdaConcurrencyLimiter concurrencyLimiter,
                                 AsyncInvokeDestinationRouter destinationRouter,
                                 Instance<LambdaService> lambdaServiceInstance,
                                 Clock clock,
                                 EmulatorConfig config,
                                 XraySegmentRecorder xray,
                                 LambdaInvocationActivity activity) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, lambdaServiceInstance, null, clock,
                Duration.ofSeconds(config.services().lambda().asyncRetryDelaySeconds()),
                "docker".equalsIgnoreCase(config.services().lambda().executor().trim()),
                config.services().lambda().initTimeoutSeconds(), THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, xray, activity);
    }

    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter,
                          LambdaService directLambdaService) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, null, directLambdaService,
                Clock.systemUTC(), Duration.ZERO, true, 0, THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter,
                          LambdaService directLambdaService,
                          Clock clock,
                          Duration asyncRetryDelay) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, null, directLambdaService, clock,
                asyncRetryDelay, true, 0, THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    /** Package-private constructor for testing throttled waits. */
    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter,
                          LambdaService directLambdaService,
                          Clock clock,
                          Duration asyncRetryDelay,
                          Duration throttledRetryMaxWait,
                          DelayedTaskScheduler retryScheduler) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, null, directLambdaService, clock,
                asyncRetryDelay, true, 0, throttledRetryMaxWait, retryScheduler, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    /** Package-private constructor for tests that control invocation waits and retry time. */
    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter,
                          LambdaService directLambdaService,
                          Clock clock,
                          Duration asyncRetryDelay,
                          ExecutorService asyncExecutor,
                          InvocationTimer timer) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, directLambdaService, clock,
                asyncRetryDelay, asyncExecutor, timer, null);
    }

    /** Package-private constructor for tests of the AWS/Lambda function metrics the invocations count for. */
    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter,
                          LambdaService directLambdaService,
                          Clock clock,
                          Duration asyncRetryDelay,
                          ExecutorService asyncExecutor,
                          InvocationTimer timer,
                          LambdaInvocationActivity activity) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter, null, directLambdaService, clock,
                asyncRetryDelay, true, 0, THROTTLED_RETRY_MAX_WAIT,
                (task, delayMs) -> timer.runAfter(delayMs, RETRY_THREADS, task), asyncExecutor, timer, null, activity);
    }

    private LambdaExecutorService(WarmPool warmPool,
                                  ObjectMapper objectMapper,
                                  LambdaConcurrencyLimiter concurrencyLimiter,
                                  AsyncInvokeDestinationRouter destinationRouter,
                                  Instance<LambdaService> lambdaServiceInstance,
                                  LambdaService directLambdaService,
                                  Clock clock,
                                  Duration asyncRetryDelay,
                                  boolean dockerExecutor,
                                  int initTimeoutSeconds,
                                  Duration throttledRetryMaxWait,
                                  DelayedTaskScheduler retryScheduler,
                                  ExecutorService asyncExecutor,
                                  InvocationTimer timer,
                                  XraySegmentRecorder xray,
                                  LambdaInvocationActivity activity) {
        this.xray = xray;
        this.activity = activity;
        this.warmPool = warmPool;
        this.objectMapper = objectMapper;
        this.concurrencyLimiter = concurrencyLimiter;
        this.destinationRouter = destinationRouter;
        this.lambdaServiceInstance = lambdaServiceInstance;
        this.directLambdaService = directLambdaService;
        this.clock = clock;
        this.asyncRetryDelayMs = asyncRetryDelay.toMillis();
        this.throttledRetryMaxWaitMs = throttledRetryMaxWait.toMillis();
        this.retryScheduler = retryScheduler;
        this.dockerExecutor = dockerExecutor;
        this.initTimeoutSeconds = initTimeoutSeconds;
        this.asyncExecutor = asyncExecutor;
        this.timer = timer;
    }

    private static ExecutorService newAsyncExecutor() {
        return new ThreadPoolExecutor(
                Math.max(4, Runtime.getRuntime().availableProcessors() * 2),
                Math.max(8, Runtime.getRuntime().availableProcessors() * 4),
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(500),
                (task, executor) -> {
                    if (executor.isShutdown()) {
                        throw new RejectedExecutionException("Lambda executor is stopping");
                    }
                    task.run();
                });
    }

    /** Package-private constructor for testing without CDI, leaving destinations unrouted. */
    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter) {
        this(warmPool, objectMapper, concurrencyLimiter, null, (Instance<LambdaService>) null, null,
                Clock.systemUTC(), Duration.ZERO, true, 0, THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    /** Package-private constructor for tests of the X-Ray segments an Active function records. */
    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          XraySegmentRecorder xray) {
        this(warmPool, objectMapper, concurrencyLimiter, null, (Instance<LambdaService>) null, null,
                Clock.systemUTC(), Duration.ZERO, true, 0, THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS,
                newAsyncExecutor(), InvocationTimer.SYSTEM, xray, null);
    }

    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          AsyncInvokeDestinationRouter destinationRouter) {
        this(warmPool, objectMapper, concurrencyLimiter, destinationRouter,
                (Instance<LambdaService>) null, null, Clock.systemUTC(), Duration.ZERO, true, 0,
                THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    LambdaExecutorService(WarmPool warmPool,
                          ObjectMapper objectMapper,
                          LambdaConcurrencyLimiter concurrencyLimiter,
                          int initTimeoutSeconds) {
        this(warmPool, objectMapper, concurrencyLimiter, null, (Instance<LambdaService>) null, null,
                Clock.systemUTC(), Duration.ZERO, true, initTimeoutSeconds,
                THROTTLED_RETRY_MAX_WAIT, DELAYED_RETRY_THREADS, newAsyncExecutor(), InvocationTimer.SYSTEM, null, null);
    }

    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type) {
        return invoke(fn, payload, type, 0);
    }

    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, String requestId) {
        return invoke(fn, payload, type, 0, null, null, requestId, null, null);
    }

    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, String requestId,
                               String traceId) {
        return invoke(fn, payload, type, 0, null, null, requestId, null, traceId);
    }

    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, String requestId,
                               String traceId, boolean logTail) {
        return invoke(fn, payload, type, 0, null, null, requestId, null, traceId, logTail);
    }

    /** As above, for the tenant {@code tenantId} of a function with tenant isolation, null for any other function. */
    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, String requestId,
                               String traceId, boolean logTail, String tenantId) {
        return invoke(fn, payload, type, 0, null, null, requestId, null, traceId, logTail, tenantId);
    }

    /**
     * A synchronous invocation made on behalf of a traced caller that is not on this thread: it continues the trace
     * {@code traceId} names, as the invocation of the function version or alias {@code invokedQualifier} (null for
     * the latest).
     */
    public InvokeResult invokeInTrace(LambdaFunction fn, byte[] payload, String invokedQualifier, String traceId) {
        return invoke(fn, payload, InvocationType.RequestResponse, 0, invokedQualifier, null,
                UUID.randomUUID().toString(), null, traceId);
    }

    /**
     * An invocation made on behalf of a Step Functions task that calls Lambda's Invoke with the request members it
     * takes: {@code type}, the client context as the request carries it (base64 JSON) and a log tail. As the API
     * reads them, the client context and the log tail go to a synchronous invocation only, so {@code Event} and
     * {@code DryRun} carry neither, and an {@code Event} invocation carries no trace.
     *
     * @throws AwsException {@code InvalidRequestContentException} for a client context that is not base64 JSON
     */
    public InvokeResult invokeForTask(LambdaFunction fn, byte[] payload, InvocationType type, String invokedQualifier,
                                      String encodedClientContext, String traceId, boolean logTail) {
        return invokeForTask(fn, payload, type, invokedQualifier, encodedClientContext, traceId, logTail, null);
    }

    /** As above, for the tenant {@code tenantId} of a function with tenant isolation, null for any other function. */
    public InvokeResult invokeForTask(LambdaFunction fn, byte[] payload, InvocationType type, String invokedQualifier,
                                      String encodedClientContext, String traceId, boolean logTail, String tenantId) {
        boolean synchronous = type == InvocationType.RequestResponse;
        String clientContext = synchronous ? LambdaController.decodeClientContext(objectMapper, encodedClientContext)
                : null;
        return invoke(fn, payload, type, 0, invokedQualifier, clientContext, UUID.randomUUID().toString(), null,
                traceId, synchronous && logTail, tenantId);
    }

    /**
     * Invokes {@code fn}, carrying the number of invocations that the same originating event has
     * already caused. A direct invoke starts at zero; each destination delivery adds one, whether
     * it names the next function outright or reaches it back through SNS or EventBridge.
     *
     * <p>An asynchronous invocation past the bound is dropped rather than run, which is how AWS
     * breaks a recursive loop: the event goes no further and the caller, which was answered with
     * 202 long before, sees nothing. Only the asynchronous path is guarded because it is the only
     * one a destination chain can re-enter through. A function whose {@code RecursiveLoop} is
     * {@code Allow} is not dropped: AWS takes no action on a loop it detects for such a function.
     */
    InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth) {
        return invoke(fn, payload, type, chainDepth, null);
    }

    public InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                               String invokedQualifier) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, null);
    }

    InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                        String invokedQualifier, String clientContext) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, clientContext, UUID.randomUUID().toString(),
                null, null);
    }

    InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                        String invokedQualifier, String clientContext, boolean logTail) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, clientContext, UUID.randomUUID().toString(),
                null, null, logTail);
    }

    /** As above, for the tenant {@code tenantId} of a function with tenant isolation, null for any other function. */
    InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                        String invokedQualifier, String clientContext, boolean logTail, String tenantId) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, clientContext, UUID.randomUUID().toString(),
                null, null, logTail, tenantId);
    }

    /**
     * A synchronous invocation whose response, if the runtime streams it, goes to {@code listener}
     * as it arrives rather than into the returned result.
     */
    public InvokeResult invokeStreaming(LambdaFunction fn, byte[] payload, int chainDepth, String invokedQualifier,
                                        ResponseStreamListener listener) {
        return invoke(fn, payload, InvocationType.RequestResponse, chainDepth, invokedQualifier, null,
                UUID.randomUUID().toString(), listener, null);
    }

    /** As {@link #invokeStreaming}, for a request that carries a client context and may ask for a log tail. */
    InvokeResult invokeStreaming(LambdaFunction fn, byte[] payload, int chainDepth, String invokedQualifier,
                                 String clientContext, boolean logTail, ResponseStreamListener listener) {
        return invoke(fn, payload, InvocationType.RequestResponse, chainDepth, invokedQualifier, clientContext,
                UUID.randomUUID().toString(), listener, null, logTail);
    }

    /** As above, for the tenant {@code tenantId} of a function with tenant isolation, null for any other function. */
    InvokeResult invokeStreaming(LambdaFunction fn, byte[] payload, int chainDepth, String invokedQualifier,
                                 String clientContext, boolean logTail, ResponseStreamListener listener,
                                 String tenantId) {
        return invoke(fn, payload, InvocationType.RequestResponse, chainDepth, invokedQualifier, clientContext,
                UUID.randomUUID().toString(), listener, null, logTail, tenantId);
    }

    private InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                                String invokedQualifier, String clientContext, String requestId,
                                ResponseStreamListener listener, String traceId) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, clientContext, requestId, listener, traceId, false);
    }

    private InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                                String invokedQualifier, String clientContext, String requestId,
                                ResponseStreamListener listener, String traceId, boolean logTail) {
        return invoke(fn, payload, type, chainDepth, invokedQualifier, clientContext, requestId, listener, traceId,
                logTail, null);
    }

    private InvokeResult invoke(LambdaFunction fn, byte[] payload, InvocationType type, int chainDepth,
                                String invokedQualifier, String clientContext, String requestId,
                                ResponseStreamListener listener, String traceId, boolean logTail, String tenantId) {
        LambdaTenancy.requireTenant(fn, tenantId);
        if (type == InvocationType.DryRun) {
            return new InvokeResult(204, null, new byte[0], null, requestId);
        }

        if (type == InvocationType.Event && LambdaInvocationChain.exhausted(chainDepth)
                && !allowsRecursiveLoop(fn)) {
            LOG.warnv("Dropping the asynchronous invocation of {0}: the same event already caused "
                    + "{1} invocations, so something in the chain is feeding itself",
                    fn.getFunctionArn(), chainDepth);
            return new InvokeResult(202, null, new byte[0], null, requestId);
        }

        LambdaService lambdaService = resolveLambdaService();

        if (type == InvocationType.Event) {
            AsyncEvent event = event(lambdaService, fn, payload, requestId, chainDepth, invokedQualifier, tenantId, false);
            if (lambdaService != null && !lambdaService.isLive(fn)) {
                return new InvokeResult(202, null, new byte[0], null, requestId);
            }
            Runnable firstAttempt = () -> attempt(event, 1, null, THROTTLED_RETRY_FIRST_WAIT_MS);
            if (LambdaInvocationChain.exhausted(chainDepth)) {
                // Only a function whose RecursiveLoop is Allow gets here, and its loop has no bound. A
                // full pool's caller-runs fallback would nest each further hop on one stack, so these
                // start on a thread of their own.
                retryScheduler.schedule(firstAttempt, 0);
            } else {
                asyncExecutor.submit(firstAttempt);
            }
            return new InvokeResult(202, null, new byte[0], null, requestId);
        }

        // Asked before capacity is taken: a refusal after it would lose the provisioned environment taken with it.
        environmentRefusal(fn).ifPresent(refusal -> {
            throw refusal;
        });
        Capacity capacity = acquire(latest(lambdaService, fn), fn, invokedQualifier);
        try {
            return executeSync(fn, payload, requestId, clientContext, invokedQualifier, listener, traceId, logTail,
                    capacity, tenantId);
        } finally {
            capacity.permit().close();
        }
    }

    /**
     * Invokes {@code fn} as {@link InvocationType#Event} does, for a caller that waits for how the event ends. The future
     * gets the result of the last attempt, once no retry follows. The attempts run on threads of their own, so a function
     * that runs for minutes keeps no other event from the pool.
     */
    CompletableFuture<InvokeResult> invokeEvent(LambdaFunction fn, byte[] payload, String invokedQualifier) {
        LambdaTenancy.requireTenant(fn, null);
        LambdaService lambdaService = resolveLambdaService();
        AsyncEvent event = event(lambdaService, fn, payload, UUID.randomUUID().toString(), 0, invokedQualifier, null,
                true);
        if (lambdaService != null && !lambdaService.isLive(fn)) {
            event.ended().complete(deleted(event));
        } else {
            retryScheduler.schedule(() -> attempt(event, 1, null, THROTTLED_RETRY_FIRST_WAIT_MS), 0);
        }
        return event.ended();
    }

    /**
     * An asynchronous event with the function's retry settings. Its deletion count is read here, before the caller asks the
     * store whether the function is live, and DeleteFunction moves the count again after it removes the function from the
     * store. So either that check sees the function gone, or the count moves after this and stale() drops the event.
     */
    private AsyncEvent event(LambdaService lambdaService, LambdaFunction fn, byte[] payload, String requestId,
                             int chainDepth, String invokedQualifier, String tenantId, boolean awaited) {
        FunctionEventInvokeConfig eventInvokeConfig = null;
        if (lambdaService != null) {
            try {
                eventInvokeConfig = lambdaService.findEventInvokeConfig(fn, invokedQualifier).orElse(null);
            } catch (Exception e) {
                LOG.warnv("Could not read event invoke configuration for {0}: {1}",
                        fn.getFunctionArn(), e.getMessage());
            }
        }
        int maxRetries = eventInvokeConfig != null && eventInvokeConfig.getMaximumRetryAttempts() != null
                ? eventInvokeConfig.getMaximumRetryAttempts() : 2;
        int maxEventAgeSeconds = eventInvokeConfig != null && eventInvokeConfig.getMaximumEventAgeInSeconds() != null
                ? eventInvokeConfig.getMaximumEventAgeInSeconds() : 21600;
        return new AsyncEvent(fn, payload, requestId, chainDepth, invokedQualifier, tenantId, maxRetries,
                clock.millis() + maxEventAgeSeconds * 1000L, generation.get(),
                deletions.getOrDefault(functionKey(fn), 0L), awaited, new CompletableFuture<>());
    }

    private LambdaService resolveLambdaService() {
        if (directLambdaService != null) {
            return directLambdaService;
        }
        if (lambdaServiceInstance != null && lambdaServiceInstance.isResolvable()) {
            return lambdaServiceInstance.get();
        }
        return null;
    }

    /**
     * Whether the function opted out of recursive loop detection. {@code RecursiveLoop} is
     * function-wide, so it is read from {@code $LATEST} rather than a version's snapshot.
     */
    private boolean allowsRecursiveLoop(LambdaFunction fn) {
        try {
            return LambdaService.RECURSIVE_LOOP_ALLOW.equals(latest(resolveLambdaService(), fn).getRecursiveLoop());
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the recursion config of {0}: {1}", fn.getFunctionArn(), e.getMessage());
            return false;
        }
    }

    /**
     * Reserved concurrency is function-wide, so the permit is taken against the function's {@code $LATEST}
     * record, which holds the reservation, rather than a version's snapshot, which has none.
     */
    private record Capacity(EnvironmentPermit permit, ContainerHandle provisioned) {}

    private Capacity acquire(LambdaFunction function, LambdaFunction fn, String qualifier) {
        ContainerHandle handle = qualifier == null ? null : warmPool.acquireProvisioned(fn, qualifier);
        try {
            LambdaConcurrencyLimiter.Permit permit = handle == null
                    ? concurrencyLimiter.acquire(function) : concurrencyLimiter.acquireProvisioned(function);
            return new Capacity(new EnvironmentPermit(permit), handle);
        } catch (RuntimeException failure) {
            if (handle != null) {
                warmPool.release(handle);
            }
            if (activity != null && failure instanceof AwsException throttle
                    && "TooManyRequestsException".equals(throttle.getErrorCode())) {
                activity.throttled(fn, qualifier);
            }
            throw failure;
        }
    }

    private static LambdaFunction latest(LambdaService lambdaService, LambdaFunction fn) {
        return lambdaService != null ? lambdaService.findLatest(fn).orElse(fn) : fn;
    }

    /**
     * Runs one attempt of an asynchronous event and either routes the outcome or schedules the next
     * attempt. Retry n waits n times the configured delay, never past the event's maximum age, and
     * the pending event of a function deleted meanwhile is dropped, whether it was waiting to retry
     * or to expire. The concurrency permit covers only the attempt and the extensions' work after it; one
     * that finds the concurrency in use waits {@code throttledWaitMs} without spending an attempt.
     */
    private void attempt(AsyncEvent event, int attempt, InvokeResult previous, long throttledWaitMs) {
        if (stale(event) || clock.millis() >= event.expiresAtMs()) {
            route(event, previous, attempt - 1);
            return;
        }
        LambdaFunction function;
        Optional<AwsException> refusal;
        try {
            function = latest(resolveLambdaService(), event.fn());
            // The function the event runs, not its latest version: a version keeps the key it was published with.
            refusal = environmentRefusal(event.fn());
        } catch (RuntimeException e) {
            LOG.warnv("Could not look up {0} for an async attempt: {1}", event.fn().getFunctionName(), e.getMessage());
            routePreviousOrUnknownError(event, previous, attempt, e);
            return;
        }
        if (refusal.isPresent()) {
            waitForLambda(event, attempt, previous, throttledWaitMs, refusal.get());
            return;
        }
        Capacity capacity;
        try {
            capacity = acquire(function, event.fn(), event.invokedQualifier());
        } catch (AwsException throttled) {
            if (Objects.equals(function.getReservedConcurrentExecutions(), 0)) {
                // This Floci-only placeholder covers an event a zero reservation turns away; AWS documents no payload.
                route(event, previous != null ? previous : new InvokeResult(429, "Unhandled",
                        buildErrorPayload(throttled.getMessage(), throttled.getErrorCode()), null,
                        event.requestId()), attempt - 1);
                return;
            }
            // ponytail: AWS backs a throttled event off up to five minutes; a lower cap notices a freed
            // permit sooner locally, and the event still expires on time.
            schedule(event, throttledWaitMs, attempt, previous, Math.min(throttledWaitMs * 2, throttledRetryMaxWaitMs));
            return;
        } catch (RuntimeException e) {
            LOG.warnv("Could not acquire capacity for {0}: {1}", event.fn().getFunctionName(), e.getMessage());
            route(event, previous != null ? previous : new InvokeResult(500, "Unhandled",
                    buildErrorPayload("Error executing Lambda: " + e.getMessage(), "Lambda.UnknownError"),
                    null, event.requestId()), attempt);
            return;
        }
        InvokeResult result;
        try (EnvironmentPermit ignored = capacity.permit()) {
            result = executeSync(event.fn(), event.payload(), event.requestId(), null, event.invokedQualifier(),
                    null, null, false, capacity, event.tenantId());
        } catch (EnvironmentKeyRefusedException refused) {
            // The key went unusable between the check above and the start of a cold environment.
            waitForLambda(event, attempt, previous, throttledWaitMs, refused);
            return;
        } catch (HostStartFailure failure) {
            if (!event.awaited()) {
                waitForLambda(event, attempt, previous, throttledWaitMs, failure);
                return;
            }
            // Whoever waits for the event learns the reason after its attempts, not hours later at its maximum age.
            result = refused(event, failure);
        } catch (DockerCapacityExceededException throttled) {
            // Lambda's Docker budget is full: backed off like a throttled event, which it is to the caller.
            schedule(event, throttledWaitMs, attempt, previous, Math.min(throttledWaitMs * 2, throttledRetryMaxWaitMs));
            return;
        } catch (RuntimeException e) {
            LOG.warnv("Error in async Lambda execution for {0}: {1}", event.fn().getFunctionName(), e.getMessage());
            routePreviousOrUnknownError(event, previous, attempt, e);
            return;
        }
        if ((result.getFunctionError() == null && result.getStatusCode() < 300) || attempt > event.maxRetries()) {
            route(event, result, attempt);
            return;
        }
        schedule(event, asyncRetryDelayMs * attempt, attempt + 1, result, THROTTLED_RETRY_FIRST_WAIT_MS);
    }

    /**
     * AWS returns an event that fails with a system error (500-series) to the queue, to be tried again until its maximum
     * age, which is how a throttled one waits too: no attempt is spent, and the refusal is what the event ends with if
     * Lambda cannot start the function until then.
     */
    private void waitForLambda(AsyncEvent event, int attempt, InvokeResult previous, long throttledWaitMs,
                               AwsException refusal) {
        schedule(event, throttledWaitMs, attempt, previous != null ? previous : refused(event, refusal),
                Math.min(throttledWaitMs * 2, throttledRetryMaxWaitMs));
    }

    /**
     * Decides expiry up front, on the injected clock: the delay thread keeps its own time and may
     * wake a hair early. A wait that reaches the event's maximum age ends at it, and the event is
     * routed then instead of attempted.
     */
    private void schedule(AsyncEvent event, long delayMs, int attempt, InvokeResult previous, long throttledWaitMs) {
        long remainingMs = event.expiresAtMs() - clock.millis();
        Runnable next = delayMs < remainingMs
                ? () -> attempt(event, attempt, previous, throttledWaitMs)
                : () -> route(event, previous, attempt - 1);
        retryScheduler.schedule(next, Math.max(0, Math.min(delayMs, remainingMs)));
    }

    /**
     * Stops retrying, as upstream did, after an attempt fails outside the function: routes the previous
     * attempt's result, or {@code Lambda.UnknownError} when there is none, counting this attempt.
     */
    private void routePreviousOrUnknownError(AsyncEvent event, InvokeResult previous, int attempt, RuntimeException e) {
        route(event, previous != null ? previous : new InvokeResult(500, "Unhandled",
                buildErrorPayload("Error executing Lambda: " + e.getMessage(), "Lambda.UnknownError"),
                null, event.requestId()), attempt);
    }

    /**
     * The outcome of an attempt Lambda would not start: the error {@code Invoke} lists for the refusal (the 502 of a
     * disabled, unusable or missing environment key, or the 500 of a host that cannot start it), with its message.
     */
    private InvokeResult refused(AsyncEvent event, AwsException refusal) {
        return new InvokeResult(refusal.getHttpStatus(), "Unhandled",
                buildErrorPayload(refusal.getMessage(), refusal.getErrorCode()), null, event.requestId());
    }

    private void route(AsyncEvent event, InvokeResult result, int attempts) {
        if (stale(event)) {
            event.ended().complete(result != null ? result : deleted(event));
            return;
        }
        // This Floci-only placeholder covers expiry before any attempt; AWS documents no payload.
        InvokeResult outcome = result != null ? result : new InvokeResult(200, "Unhandled",
                buildErrorPayload("Event age exceeded", "EventAgeExceeded"), null, event.requestId());
        event.ended().complete(outcome);
        if (destinationRouter != null) {
            destinationRouter.route(event.fn(), event.payload(), outcome, attempts, event.chainDepth(),
                    event.invokedQualifier());
        }
    }

    private InvokeResult deleted(AsyncEvent event) {
        return new InvokeResult(404, "Unhandled", buildErrorPayload("Function not found: "
                + event.fn().getFunctionArn(), "ResourceNotFoundException"), null, event.requestId());
    }

    /**
     * A container that could not start because Docker is unreachable says so, rather than surfacing
     * the raw socket error ("No such file or directory") a native binary without Docker would get.
     * With the Kubernetes executor a socket error comes from the cluster API, so it keeps its own
     * message.
     */
    static String initFailureMessage(Exception e, boolean dockerExecutor) {
        LambdaInitException initFailure = initException(e);
        if (initFailure != null) {
            return initFailure.getMessage();
        }
        for (Throwable cause = e; dockerExecutor && cause != null; cause = cause.getCause()) {
            if (HostStartFailure.isUnreachable(cause)) {
                return "Failed to start Lambda container: Docker is not reachable (" + cause.getMessage()
                        + "). Lambda functions run in Docker containers.";
            }
        }
        return "Failed to start Lambda container: " + e.getMessage();
    }

    /** The error type an init failure reports: the runtime's own when it has one, else {@code Lambda.InitError}. */
    static String initFailureType(Exception e) {
        LambdaInitException initFailure = initException(e);
        return initFailure != null ? initFailure.errorType() : "Lambda.InitError";
    }

    private static LambdaInitException initException(Throwable e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof LambdaInitException initFailure) {
                return initFailure;
            }
        }
        return null;
    }

    /**
     * Gives the environment back once its extensions are done with the invocation. The caller already has the
     * result by then: AWS returns the response as soon as the runtime sends it, and ends the Invoke phase only when
     * every extension asks for its next event. Extensions still busy at the function's deadline cost the
     * environment, as a timeout does. Without extensions there is nothing to wait for and this releases at once.
     */
    private void releaseWhenFree(LambdaFunction fn, ContainerHandle handle, PendingInvocation invocation,
                                 EnvironmentPermit permit) {
        CompletableFuture<Void> environmentFree = invocation.awaitEnvironmentFree();
        if (environmentFree.isDone() && !environmentFree.isCompletedExceptionally()) {
            warmPool.release(handle);
            return;
        }
        permit.keep();
        environmentFree.whenCompleteAsync((ignored, timeout) -> {
            try {
                if (timeout == null) {
                    warmPool.release(handle);
                } else {
                    LOG.warnv("Extensions of function {0} did not finish invocation {1} within its {2}s timeout; "
                                    + "stopping the environment",
                            fn.getFunctionName(), invocation.getRequestId(), fn.getTimeout());
                    warmPool.destroyHandle(handle);
                }
            } finally {
                permit.release();
            }
        }, ENVIRONMENT_THREADS);
    }

    /**
     * The concurrency permit of one invocation. Closing it does nothing after {@link #keep()}, which leaves it to
     * the extensions still using the environment. Only the invoking thread calls {@code keep} and {@code close}.
     */
    private static final class EnvironmentPermit implements AutoCloseable {

        private final LambdaConcurrencyLimiter.Permit permit;
        private boolean kept;

        EnvironmentPermit(LambdaConcurrencyLimiter.Permit permit) {
            this.permit = permit;
        }

        void keep() {
            kept = true;
        }

        void release() {
            permit.close();
        }

        @Override
        public void close() {
            if (!kept) {
                release();
            }
        }
    }

    private static String invokedFunctionArn(LambdaFunction fn, String qualifier) {
        if (qualifier == null) {
            return fn.getFunctionArn();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        return LambdaArnUtils.functionArn(fn.getFunctionName() + ":" + qualifier,
                arn.partition(), arn.region(), arn.accountId());
    }

    /**
     * Runs one invocation. When its environment fails before the runtime takes the invocation, that gets one more. At a
     * first start this is a failed Init phase, which Lambda repeats at the invocation, whether the runtime exited or it or
     * an extension reported an error: the runtimes' own client gives up when connecting to the Runtime API takes more than
     * a second, which a busy Docker host can exceed. Later it is a runtime that died after the invocation before, which is
     * not this caller's error.
     */
    private InvokeResult executeSync(LambdaFunction fn, byte[] payload, String requestId,
                                     String clientContext, String invokedQualifier,
                                     ResponseStreamListener listener, String traceId, boolean logTail,
                                     Capacity capacity, String tenantId) {
        ContainerHandle provisioned = capacity.provisioned();
        LambdaInvocationActivity.Started started = activity == null ? null : activity.started(fn, invokedQualifier,
                warmPool.configuredProvisionedConcurrency(fn, invokedQualifier), provisioned != null);
        try {
            Optional<XraySegmentRecorder.LambdaInvocation> traced = beginTrace(fn, traceId);
            String runtimeTraceId = traced.map(XraySegmentRecorder.LambdaInvocation::header).orElse(traceId);
            Run run = runOnce(fn, payload, requestId, clientContext, invokedQualifier, listener, runtimeTraceId,
                    logTail, provisioned, tenantId, capacity.permit());
            if (run.notTaken() && provisioned == null) {
                LOG.warnv("The environment of function {0} failed before it took the invocation; starting one more",
                        fn.getFunctionName());
                run = runOnce(fn, payload, requestId, clientContext, invokedQualifier, listener, runtimeTraceId,
                        logTail, null, tenantId, capacity.permit());
            }
            InvokeResult result = run.result();
            if (started != null) {
                activity.completed(started, result.getFunctionError() != null, run.durationMs());
            }
            traced.ifPresent(invocation -> xray.recordLambda(invocation, fn.getFunctionName(),
                    invokedFunctionArn(fn, invokedQualifier), result.getRequestId(),
                    result.getFunctionError() != null));
            return result;
        } catch (DockerCapacityExceededException throttled) {
            // Out of Floci's Docker budget is AWS's throttle: the invocation never ran.
            if (activity != null) {
                activity.throttled(fn, invokedQualifier);
            }
            throw throttled;
        } finally {
            if (started != null) {
                activity.released(started);
            }
        }
    }

    /**
     * Why Lambda cannot decrypt the environment variables of {@code fn} to start it: its customer managed key is
     * disabled, in a state that cannot decrypt, or (with IAM enforcement on) gone, as the 502 error of {@code Invoke}.
     * Whoever starts the function is refused: a synchronous invocation, an event source mapping's batch and a task's
     * call get the error, an Event's attempt waits for the key and ends with it at the event's maximum age.
     */
    private Optional<AwsException> environmentRefusal(LambdaFunction fn) {
        LambdaService lambdaService = resolveLambdaService();
        return lambdaService != null ? lambdaService.environmentRefusal(fn) : Optional.empty();
    }

    /** The trace of an invocation of a function whose tracing mode is Active; empty for any other function. */
    private Optional<XraySegmentRecorder.LambdaInvocation> beginTrace(LambdaFunction fn, String receivedTraceId) {
        if (xray == null || !"Active".equals(fn.getTracingMode())) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        return xray.beginLambda(arn.accountId(), arn.region(), receivedTraceId);
    }

    /**
     * One environment's answer; {@code notTaken} when it failed before its runtime took the invocation, and
     * {@code durationMs} how long the runtime had it, or -1 when it never took it.
     */
    private record Run(InvokeResult result, boolean notTaken, long durationMs) {
        private Run(InvokeResult result) {
            this(result, false, -1);
        }
    }

    private Run runOnce(LambdaFunction fn, byte[] payload, String requestId, String clientContext, String invokedQualifier,
                        ResponseStreamListener listener, String traceId, boolean logTail, ContainerHandle provisioned,
                        String tenantId, EnvironmentPermit permit) {
        ContainerHandle handle;
        try {
            handle = provisioned != null ? provisioned
                    : tenantId == null ? warmPool.acquire(fn, invokedQualifier)
                    : warmPool.acquire(fn, invokedQualifier, tenantId);
        } catch (Exception e) {
            DockerCapacityExceededException overBudget = DockerCapacityExceededException.findIn(e);
            if (overBudget != null) {
                // Out of Floci's Docker budget for Lambda is AWS's throttle, not a function error.
                throw overBudget;
            }
            EnvironmentKeyRefusedException keyRefused = EnvironmentKeyRefusedException.findIn(e);
            if (keyRefused != null) {
                // The key went unusable since the check before this call: the error Invoke lists, not an init error.
                throw keyRefused;
            }
            FileSystemMountException notMounted = FileSystemMountException.findIn(e);
            if (notMounted != null) {
                throw notMounted;
            }
            if (dockerExecutor && HostStartFailure.isCauseOf(e)) {
                LOG.warnv("The host could not start a container for function {0}, which is no error of the function: {1}",
                        fn.getFunctionName(), e.getMessage());
                throw new HostStartFailure(initFailureMessage(e, true));
            }
            LOG.warnv("Failed to acquire container for function {0}: {1}", fn.getFunctionName(), e.getMessage());
            return new Run(new InvokeResult(200, "Unhandled",
                    buildErrorPayload(initFailureMessage(e, dockerExecutor), initFailureType(e)),
                    null, requestId));
        }
        long deadlineMs = timer.currentTimeMillis() + (long) fn.getTimeout() * 1000;
        PendingInvocation invocation = new PendingInvocation(
                requestId, payload, deadlineMs, invokedFunctionArn(fn, invokedQualifier),
                new CompletableFuture<>(), timer);
        invocation.setClientContext(clientContext);
        invocation.setTraceId(traceId);
        invocation.setTenantId(tenantId);
        invocation.setResponseStreamListener(listener);
        RuntimeApiServer runtimeApiServer = handle.getRuntimeApiServer();
        boolean initializing = !runtimeApiServer.hasRuntimePolled();
        long dispatchWaitMs = dispatchWaitMs(fn.getTimeout(), initializing,
                runtimeApiServer.getContainerStartedAtMs(), timer.currentTimeMillis());
        Supplier<String> logs = null;
        try {
            logs = beginLogTail(handle, logTail);
            runtimeApiServer.enqueue(invocation);

            CompletableFuture<Object> taken =
                    CompletableFuture.anyOf(invocation.getDispatchedFuture(), invocation.getResultFuture());
            CompletableFuture<ContainerHandle> freed = warmPool.freedBefore(handle);
            if (freed != null) {
                timer.await(CompletableFuture.anyOf(taken, freed), dispatchWaitMs);
                if (freed.isDone() && runtimeApiServer.withdraw(invocation)) {
                    LOG.debugv("A call of function {0} moves to an environment that became free before its own was ready",
                            fn.getFunctionName());
                    handle.withdrawFirstInvocation();
                    warmPool.leaveOwn(fn, handle);
                    handle = freed.join();
                    runtimeApiServer = handle.getRuntimeApiServer();
                    initializing = false;
                    dispatchWaitMs = dispatchWaitMs(fn.getTimeout(), false, 0, 0);
                    logs = beginLogTail(handle, logTail);
                    runtimeApiServer.enqueue(invocation);
                } else {
                    warmPool.keepOwn(handle);
                }
            }
            timer.await(taken, dispatchWaitMs);
            InvokeResult result = timer.await(invocation.getResultFuture());

            includeLogTail(result, handle, logs);
            boolean notTaken = runtimeApiServer.isFaulted() && !invocation.getDispatchedFuture().isDone();
            if (notTaken) {
                // No extension works on an invocation the runtime never had, and the next environment needs the permit.
                warmPool.release(handle);
            } else {
                releaseWhenFree(fn, handle, invocation, permit);
            }
            long durationMs = invocation.getDispatchedFuture().isDone()
                    ? Math.max(0, timer.currentTimeMillis() - invocation.getDispatchedAtMs()) : -1;
            return new Run(result, notTaken, durationMs);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            warmPool.destroyHandle(handle);
            return new Run(new InvokeResult(200, "Unhandled",
                    buildErrorPayload("Invocation interrupted", "Interrupted"), null, requestId));
        } catch (Exception e) {
            Throwable cause = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            if (cause instanceof TimeoutException) {
                if (initializing && !invocation.getDispatchedFuture().isDone()) {
                    LOG.warnv("Function {0} did not finish its init within {1}s of its container starting; raise floci.services.lambda.init-timeout-seconds if its init is slow",
                            fn.getFunctionName(), initTimeoutSeconds);
                } else {
                    LOG.warnv("Function {0} timed out after {1}s", fn.getFunctionName(), fn.getTimeout());
                }
                InvokeResult result = new InvokeResult(200, "Unhandled",
                        buildErrorPayload("Task timed out after " + fn.getTimeout() + " seconds", "Function.TimedOut"),
                        null, requestId);
                result.setTimedOut(true);
                includeLogTail(result, handle, logs);
                warmPool.destroyHandle(handle);
                // Lambda bills a timed out run for the whole of its Timeout.
                return new Run(result, false, invocation.getDispatchedFuture().isDone() ? fn.getTimeout() * 1000L : -1);
            }
            LOG.warnv("Invocation error for function {0}: {1}", fn.getFunctionName(), cause.getMessage());
            warmPool.destroyHandle(handle);
            return new Run(new InvokeResult(200, "Unhandled",
                    buildErrorPayload(cause.getMessage(), "InvocationError"), null, requestId));
        }
    }

    private Supplier<String> beginLogTail(ContainerHandle handle, boolean requested) {
        try {
            return handle.beginInvocation(requested);
        } catch (IllegalStateException | UncheckedIOException e) {
            LOG.warnv(e, "Could not begin invocation log capture for function {0}", handle.getFunctionName());
            return null;
        }
    }

    private void includeLogTail(InvokeResult result, ContainerHandle handle, Supplier<String> logs) {
        if (logs != null) {
            try {
                // The response can arrive before the last output is stored, so the tail is read until it settles.
                result.setLogResult(InvocationLogTail.settled(logs, millis -> TimeUnit.MILLISECONDS.sleep(millis)));
            } catch (IllegalStateException | UncheckedIOException e) {
                LOG.warnv(e, "Could not read invocation logs for function {0}", handle.getFunctionName());
            }
        }
    }

    /**
     * How long an invocation waits for its runtime to take it. A runtime that has never polled /next
     * is still in its Init phase, which runs from its container's start for the Init budget; once the
     * runtime polls, only the function's Timeout and a dispatch grace apply. The Timeout itself
     * restarts when the invocation is dispatched (PendingInvocation#prepareForDispatch).
     */
    long dispatchWaitMs(int timeoutSeconds, boolean initializing, long containerStartedAtMs, long nowMs) {
        long dispatchWaitMs = (timeoutSeconds + RUNTIME_DISPATCH_GRACE_SECONDS) * 1000L;
        if (!initializing) {
            return dispatchWaitMs;
        }
        long sinceStartMs = containerStartedAtMs > 0 ? Math.max(0, nowMs - containerStartedAtMs) : 0;
        return Math.max(initTimeoutSeconds * 1000L - sinceStartMs, dispatchWaitMs);
    }

    /**
     * Drops the pending asynchronous events of a deleted function: AWS runs no further attempt and
     * delivers no record for them. DeleteFunction calls it twice. The call before it drains the warm pool
     * and deletes anything stops the events already queued or running, so none starts, or reports a failure
     * for, a function whose code is being removed. The call after the function has left the store stops an
     * Event invoke that read the count between the two calls and still found the function stored.
     */
    void dropPending(LambdaFunction fn) {
        // ponytail: deleting a single published version does not drop its pending events; they fail
        // to start and are reported as usual, which is rare locally.
        deletions.merge(functionKey(fn), 1L, Long::sum);
    }

    /** Account, region and name, so every version of a function shares one deletion count. */
    private static String functionKey(LambdaFunction fn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        return arn.accountId() + ":" + arn.region() + ":" + fn.getFunctionName();
    }

    private boolean stale(AsyncEvent event) {
        return event.generation() != generation.get()
                || event.deletions() != deletions.getOrDefault(functionKey(event.fn()), 0L)
                || purgedAccounts.contains(AwsArnUtils.parse(event.fn().getFunctionArn()).accountId());
    }

    /** Drops the account's pending asynchronous events: none runs again, or reports to a destination. */
    @Override
    public void purgeAccount(String accountId) {
        purgedAccounts.add(accountId);
    }

    @PreDestroy
    public void shutdown() {
        generation.incrementAndGet();
        asyncExecutor.shutdownNow();
    }

    /**
     * Drops pending events before storage is wiped, so a retry whose timer fires during the wipe neither
     * runs nor delivers a record. {@link #clear()} moves the generation again for events accepted in between.
     */
    @Override
    public void beforeReset() {
        generation.incrementAndGet();
    }

    @Override
    public void clear() {
        // Only the generation: the deletion counts still fence events from before the reset, so they are
        // kept, one per deleted function, as LambdaService keeps its per-function concurrency locks.
        generation.incrementAndGet();
        purgedAccounts.clear();
    }

    /**
     * {@code ended} gets the result of the last attempt, once no retry follows, and {@code awaited} says that somebody
     * waits for it.
     */
    private record AsyncEvent(LambdaFunction fn, byte[] payload, String requestId, int chainDepth,
                              String invokedQualifier, String tenantId, int maxRetries, long expiresAtMs,
                              long generation, long deletions, boolean awaited,
                              CompletableFuture<InvokeResult> ended) {}

    private byte[] buildErrorPayload(String message, String errorType) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("errorMessage", message);
            node.put("errorType", errorType);
            return objectMapper.writeValueAsBytes(node);
        } catch (Exception e) {
            return ("{\"errorMessage\":\"unknown\",\"errorType\":\"" + errorType + "\"}").getBytes();
        }
    }
}
