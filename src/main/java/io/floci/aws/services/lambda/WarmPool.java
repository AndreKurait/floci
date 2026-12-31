package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.core.common.docker.LaunchActivity;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiPortsExhaustedException;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * Manages a pool of warm Lambda containers per function.
 *
 * Two modes controlled by {@code emulator.services.lambda.ephemeral}:
 *  - {@code false} (default): containers are reused across invocations and evicted
 *    after {@code container-idle-timeout-seconds} of inactivity. Idle containers are
 *    bounded per function by {@code warm-pool-max-per-function} and, when
 *    {@code warm-pool-max-total} is set, across all functions by stopping the
 *    least-recently-used idle containers of any function, once no container starts.
 *  - {@code true}: each invocation gets a fresh container that is stopped immediately
 *    after the invocation completes.
 *
 * In the first mode, a call that finds no idle container starts one, a moment later when others are at work, and takes
 * another one of its function that becomes free before the new one is ready. The new one then serves a later call. This is
 * Floci's own choice, so that a slow initialization holds up fewer calls: AWS says only that Lambda creates a new environment when none is available
 * (Lambda Developer Guide, understanding function scaling). A call that the provisioned environments of its version or
 * alias are too busy for takes one of them in the same way.
 *
 * In the first mode, the functions {@code pre-initialized-functions} names get environments when they are deployed,
 * ahead of their calls. As many stay in the pool, however long no call comes.
 */
@ApplicationScoped
@Startup
public class WarmPool implements ContainerTeardown, Resettable, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(WarmPool.class);

    private static final int DEFAULT_MAX_POOL_SIZE = Math.max(4, Runtime.getRuntime().availableProcessors());

    /** How long an environment may initialize ahead of its first call, unless the function's timeout is longer. */
    private static final int AHEAD_INIT_SECONDS = 130;
    /** How long an environment ahead of calls waits for the calls that are starting theirs. */
    private static final long AHEAD_YIELD_NANOS = TimeUnit.SECONDS.toNanos(10);
    /**
     * How long a call leaves an environment that is at work to become free before it starts another one. Many calls come as
     * the one before is ending: a function that answers a custom resource has the next one asked of it while its handler
     * returns. The start takes far longer than this and holds up the launches that share Docker with it.
     */
    long freedFirstMillis = 50;
    /**
     * How many idle environments are stopped together. Docker takes one container after another out of its network, so a
     * call that starts an environment meanwhile waits behind them.
     */
    private static final int EVICTED_TOGETHER = 4;
    /**
     * How far the pool goes over its cap while containers start: by the cap divided by this, as people set the cap for
     * the memory they have, and by no more than {@link #MAX_OVER_CAP}. Each idle environment also holds a port of the
     * Runtime API and a place on its network, which has room for about a thousand.
     */
    private static final int OVER_CAP_DIVISOR = 4;
    private static final int MAX_OVER_CAP = 64;
    /**
     * How long the stops at the cap let the starts go first. Then they go on beside them, also because a container that
     * never stays up and is started again and again would otherwise hold them up for good.
     */
    static final long OVER_CAP_WAIT_NANOS = TimeUnit.SECONDS.toNanos(30);
    /** How long nothing has started when no container is starting: a launch has pauses between its requests to Docker. */
    static final long QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
    /** How often a call whose own environment did not start looks whether another one is still at work. */
    private static final long FREED_CHECK_MILLIS = 20;

    private final LambdaRuntimeLauncher lambdaRuntimeLauncher;
    private final ProvisionedConcurrencyPool provisioned;
    private final EmulatorConfig config;
    private final Clock clock;
    private final int maxPoolSizePerFunction;
    private final int maxIdleTotal;
    private final int maxOverCap;
    private final long drainTimeoutNanos;
    private final DeadlineWaits waits;
    private final PreInitializedFunctions preInitialized;
    /**
     * Few environments initialize ahead of calls at once, so that they leave the machine to the calls. The others wait
     * in the order of the configuration, and those of one entry in the order in which their functions were deployed.
     */
    RankedPlaces initializingAhead = new RankedPlaces(Math.max(1, Runtime.getRuntime().availableProcessors() / 8));
    /** The environments that stay in the pool, by the function and the qualifier that calls name to reach them. */
    private final Map<String, Kept> kept = new ConcurrentHashMap<>();
    /** The environments in the pool that no call has used yet. */
    private final Set<ContainerHandle> awaitingFirstCall = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, PoolState> poolStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ContainerHandle, Lease> activeLeases = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ContainerHandle, String> owned = new ConcurrentHashMap<>();
    /** The launches under way, by the key of their environment. What a launch starts is {@link #owned} before it ends. */
    private final ConcurrentHashMap<Object, String> launches = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<ContainerHandle, OwnStart> ownStarts = new ConcurrentHashMap<>();
    private final Set<ContainerHandle> pendingTeardown = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<ContainerHandle, CountDownLatch> stoppingHandles = new ConcurrentHashMap<>();
    /** Environments whose first init {@link #initializeEnvironment} is running, by environment key. */
    private final ConcurrentHashMap<String, CompletableFuture<Void>> initializing = new ConcurrentHashMap<>();
    private LifecycleState lifecycleState = new LifecycleState();
    /**
     * Serialises the return-to-pool step of {@link #release} so the global idle count is
     * checked and grown atomically. Lock order is this lock, then the releasing function's
     * pool, then any other pool the LRU eviction touches. Every other path holds a single pool
     * lock and never this one, so the nesting cannot cycle.
     */
    private final Object capLock = new Object();
    private final ScheduledExecutorService evictionScheduler = Executors.newSingleThreadScheduledExecutor(
            r -> { Thread t = new Thread(r, "warm-pool-evictor"); t.setDaemon(true); return t; });
    /** Stops what the pool has no room for: the call that has just ended does not wait with its answer. */
    Executor evictions = task -> Thread.ofVirtual().name("warm-pool-evict").start(task);
    /** The starts of all services' containers, which the stops at the cap let go first. */
    LaunchActivity starts = LaunchActivity.PROCESS;

    private static final class LifecycleState {
        private boolean draining;
        private boolean stopped;
        private int activeLaunches;
        /** Those of the active launches that a call waits for. */
        private int callLaunches;
        private long deadlineNanos;
        /** Whether a thread takes the pool back to its cap ({@link #cutToCap}). */
        private boolean cutting;
        /** When the pool last went over its cap. */
        private long overCapSinceNanos;
    }

    private static final class PoolState {
        private final Map<String, ArrayDeque<ContainerHandle>> idleByEnvironment = new HashMap<>();
        private final Map<String, Long> epochByEnvironment = new HashMap<>();
        /**
         * The calls that found nothing idle, the longest waiting first. One taken from here always gets a container.
         * A drain leaves them to the containers they started: later ones may have other code.
         */
        private final Map<String, ArrayDeque<WaitingCall>> waitingByEnvironment = new HashMap<>();
        /**
         * The environments that are starting although their call has moved to another one, the oldest first. Who takes one
         * from here decides what becomes of it: the next call that finds nothing idle, a drain, or the end of its start.
         */
        private final Map<String, ArrayDeque<CompletableFuture<ContainerHandle>>> spareByEnvironment = new HashMap<>();
    }

    private record Lease(PoolState poolState, long epoch, String environmentKey, String functionScope) {
    }

    /** A container a call started for itself, and what it gets when another one becomes free before. */
    /** Completed with the container that a call takes instead of the one it has started. */
    private static final class WaitingCall extends CompletableFuture<ContainerHandle> {
        /** The version or alias the call names, whose provisioned environments can serve it; null for a call without one. */
        private final String qualifier;

        private WaitingCall(String qualifier) {
            this.qualifier = qualifier;
        }
    }

    private record OwnStart(Lease lease, CompletableFuture<ContainerHandle> freed) {
    }

    private record Kept(String environmentKey, int environments) {
    }

    private record IdleEntry(PoolState poolState, String environmentKey,
                             ArrayDeque<ContainerHandle> idle, ContainerHandle handle, boolean awaitsFirstCall) {
    }

    @Inject
    public WarmPool(LambdaRuntimeLauncher lambdaRuntimeLauncher, EmulatorConfig config, Clock clock,
                    ProvisionedConcurrencyPool provisioned) {
        this(lambdaRuntimeLauncher, config, clock, provisioned, DeadlineWaits.SYSTEM);
    }

    /**
     * @param waits the time source of every drain deadline and the bounded waits that honor it; a
     *              {@code provisioned} pool must measure the deadline it is handed on the same one
     */
    WarmPool(LambdaRuntimeLauncher lambdaRuntimeLauncher, EmulatorConfig config, Clock clock,
             ProvisionedConcurrencyPool provisioned, DeadlineWaits waits) {
        this.lambdaRuntimeLauncher = lambdaRuntimeLauncher;
        this.provisioned = provisioned;
        this.config = config;
        this.clock = clock;
        this.maxPoolSizePerFunction = resolveMaxPerFunction(config);
        this.maxIdleTotal = resolveMaxTotal(config);
        this.maxOverCap = Math.min(MAX_OVER_CAP, maxIdleTotal / OVER_CAP_DIVISOR);
        this.drainTimeoutNanos = TimeUnit.SECONDS.toNanos(resolveDrainTimeout(config));
        this.waits = waits;
        if (provisioned != null) {
            provisioned.setWaitingCalls(this::takeWaitingCall);
            provisioned.setRoom((refusal, functionName) -> makeRoom(refusal, functionName, true));
        }
        this.preInitialized = config.services().lambda().preInitializedFunctions()
                .map(PreInitializedFunctions::of).orElse(PreInitializedFunctions.NONE);
    }

    public WarmPool(LambdaRuntimeLauncher launcher, EmulatorConfig config, Clock clock) {
        this(launcher, config, clock, null);
    }

    /** Package-private constructor for testing (empty pool, no containers to drain). */
    WarmPool() {
        this.lambdaRuntimeLauncher = null;
        this.provisioned = null;
        this.config = null;
        this.clock = Clock.systemUTC();
        this.maxPoolSizePerFunction = DEFAULT_MAX_POOL_SIZE;
        this.maxIdleTotal = 0;
        this.maxOverCap = 0;
        this.drainTimeoutNanos = TimeUnit.SECONDS.toNanos(15);
        this.waits = DeadlineWaits.SYSTEM;
        this.preInitialized = PreInitializedFunctions.NONE;
    }

    static int resolveDrainTimeout(EmulatorConfig config) {
        int seconds = config.services().lambda().containerDrainTimeoutSeconds();
        if (seconds < 1 || seconds > 300) {
            throw new IllegalArgumentException("floci.services.lambda.container-drain-timeout-seconds "
                    + "must be between 1 and 300 seconds; received " + seconds);
        }
        return seconds;
    }

    static int resolveMaxPerFunction(EmulatorConfig config) {
        Optional<Integer> configured = config.services().lambda().warmPoolMaxPerFunction();
        if (configured.isEmpty()) {
            return DEFAULT_MAX_POOL_SIZE;
        }
        int max = configured.get();
        if (max < 1) {
            LOG.warnv("Ignoring floci.services.lambda.warm-pool-max-per-function {0}: must be "
                    + "at least 1; using {1}", max, DEFAULT_MAX_POOL_SIZE);
            return DEFAULT_MAX_POOL_SIZE;
        }
        return max;
    }

    static int resolveMaxTotal(EmulatorConfig config) {
        int max = config.services().lambda().warmPoolMaxTotal();
        if (max < 0) {
            LOG.warnv("Ignoring floci.services.lambda.warm-pool-max-total {0}: must be 0 (unbounded) "
                    + "or positive; leaving the total unbounded", max);
            return 0;
        }
        return max;
    }

    @PostConstruct
    void init() {
        if (config == null) {
            return;
        }

        int idleTimeout = config.services().lambda().containerIdleTimeoutSeconds();
        long checkInterval = idleTimeout > 0 ? Math.min(30, idleTimeout / 2 + 1) : 30;
        evictionScheduler.scheduleAtFixedRate(this::evictIdleContainers,
                checkInterval, checkInterval, TimeUnit.SECONDS);
        if (!config.services().lambda().ephemeral() && idleTimeout > 0) {
            LOG.infov("Warm pool idle eviction enabled: timeout={0}s, check interval={1}s",
                    idleTimeout, checkInterval);
        } else if (config.services().lambda().ephemeral()) {
            LOG.infov("Lambda containers running in ephemeral mode (destroyed after each invocation)");
        }

    }

    /** Drain the Lambda namespaces together before other services reconcile their shared peers. */
    @Override
    public int teardownOrder() {
        return -1;
    }

    /**
     * Refuses new environments from the moment a teardown is announced: the services that stop before this one would
     * otherwise wait behind launches whose containers the drain then only removes again.
     */
    @Override
    public void beginTeardown() {
        synchronized (capLock) {
            lifecycleState.draining = true;
        }
        if (provisioned != null) {
            provisioned.beginTeardown();
        }
    }

    /**
     * Invoked from EmulatorLifecycle.onStop for a deterministic drain during the
     * ShutdownEvent phase; the {@code @PreDestroy} below stays as an idempotent fallback.
     * This replaces the previous raw JVM shutdown hook, which raced the Quarkus-managed
     * shutdown sequence.
     */
    @Override
    public void stopManagedContainers() {
        LifecycleState shutdownState;
        List<ContainerHandle> knownHandles;
        synchronized (capLock) {
            shutdownState = lifecycleState;
            if (shutdownState.stopped) {
                return;
            }
            shutdownState.stopped = true;
            shutdownState.deadlineNanos = waits.nanoTime() + drainTimeoutNanos;
            for (String functionName : new ArrayList<>(poolStates.keySet())) {
                detachFunction(functionName);
            }
            knownHandles = new ArrayList<>(owned.keySet());
            pendingTeardown.addAll(knownHandles);
            pendingTeardown.removeIf(handle -> !owned.containsKey(handle));
        }
        List<Runnable> drains = new ArrayList<>();
        if (provisioned != null) {
            drains.add(() -> provisioned.stopManagedContainers(shutdownState.deadlineNanos));
        }
        drains.add(() -> drainAll(shutdownState, knownHandles));
        ContainerTeardowns.stopInParallel(drains, Runnable::run, LOG, shutdownState.deadlineNanos, waits);
    }

    @PreDestroy
    void shutdown() {
        evictionScheduler.shutdownNow();
        try {
            stopManagedContainers();
        } finally {
            if (provisioned != null) {
                provisioned.closeExecutors();
            }
        }
    }

    @Override
    public void clear() {
        // Removal failures remain owned across reset so the next drain can retry them.
    }

    @Override
    public void afterReset() {
        synchronized (capLock) {
            lifecycleState = new LifecycleState();
        }
    }

    /**
     * Acquires a container for the given function.
     * In ephemeral mode always cold-starts a new container.
     * Otherwise returns a warm container from the pool, or cold-starts a new one and returns that or
     * another one of the function that becomes free before it has started. When
     * {@link #initializeEnvironment} is running the init of this function's environment, the
     * call waits for it and takes that environment instead of starting a second one.
     */
    public ContainerHandle acquire(LambdaFunction fn) {
        return acquire(fn, null);
    }

    /** @param qualifier the version or alias the call names, null for none: a provisioned environment of it can serve the call */
    ContainerHandle acquire(LambdaFunction fn, String qualifier) {
        return acquire(fn, qualifier, null);
    }

    /** @param tenantId the tenant whose environments alone can serve the call, null for one that names no tenant */
    ContainerHandle acquire(LambdaFunction fn, String qualifier, String tenantId) {
        awaitEnvironmentInit(fn);
        ContainerHandle handle = acquireEnvironment(fn, !fn.isHotReload(), qualifier, tenantId);
        awaitingFirstCall.remove(handle);
        return handle;
    }

    /**
     * What a call gets that has started {@code own} for itself, once another environment of its function becomes free;
     * null when {@code own} was idle. The call ends the waiting with {@link #keepOwn} or {@link #leaveOwn}.
     */
    CompletableFuture<ContainerHandle> freedBefore(ContainerHandle own) {
        OwnStart start = ownStarts.get(own);
        return start == null ? null : start.freed();
    }

    /** The call stays with the environment it started. */
    void keepOwn(ContainerHandle own) {
        OwnStart start = ownStarts.remove(own);
        if (start != null) {
            stopWaiting(start.lease(), start.freed());
        }
    }

    /** The call has moved to the environment that became free. Its own one serves a later call. */
    void leaveOwn(LambdaFunction fn, ContainerHandle own) {
        OwnStart start = ownStarts.remove(own);
        if (start != null) {
            leaveToNextCall(fn, start.lease(), CompletableFuture.completedFuture(own));
        }
    }

    /**
     * Keeps an environment that its call no longer waits for, for the next call that finds nothing idle, and puts it into
     * the pool if none has come until it is initialized. So calls that keep coming meanwhile don't start one environment
     * after the other. A drain ends it at once, since it would serve no later call.
     */
    private void leaveToNextCall(LambdaFunction fn, Lease lease, CompletableFuture<ContainerHandle> starting) {
        synchronized (lease.poolState()) {
            if (isStale(lease)) {
                stopOnceStarted(starting);
                return;
            }
            lease.poolState().spareByEnvironment
                    .computeIfAbsent(lease.environmentKey(), ignored -> new ArrayDeque<>()).add(starting);
        }
        Thread.ofVirtual().name("lambda-spare-environment").start(() -> {
            ContainerHandle handle = null;
            try {
                handle = starting.get();
                handle.getRuntimeApiServer()
                        .awaitInitialization(Math.max(AHEAD_INIT_SECONDS, fn.getTimeout()) * 1000L);
                giveBack(handle, lease, starting);
            } catch (Exception failure) {
                if (takeSpare(lease, starting)) {
                    LOG.warnv("An environment of function {0} that its call did not need did not start: {1}",
                            fn.getFunctionName(),
                            failure.getMessage() == null ? failure.toString() : failure.getMessage());
                    if (handle != null) {
                        destroyHandle(handle);
                    }
                }
            }
        });
    }

    /** Takes the environment back from the next call. False when a call or a drain has taken it already. */
    private static boolean takeSpare(Lease lease, CompletableFuture<ContainerHandle> starting) {
        synchronized (lease.poolState()) {
            return remove(lease.poolState().spareByEnvironment, lease.environmentKey(), starting);
        }
    }

    /** Ends the spare environments of a drained function: what has started goes to {@code toStop}, with the idle ones. */
    private void drainSpare(ArrayDeque<CompletableFuture<ContainerHandle>> spare, List<ContainerHandle> toStop) {
        if (spare == null) {
            return;
        }
        for (CompletableFuture<ContainerHandle> starting : spare) {
            if (starting.state() == Future.State.SUCCESS) {
                toStop.add(starting.resultNow());
            } else {
                stopOnceStarted(starting);
            }
        }
    }

    /** On a thread of its own, because a stop takes time and the caller holds locks. */
    private void stopOnceStarted(CompletableFuture<ContainerHandle> starting) {
        starting.thenAcceptAsync(this::destroyHandle,
                stop -> Thread.ofVirtual().name("lambda-spare-environment").start(stop));
    }

    private static <T extends CompletableFuture<ContainerHandle>> boolean remove(Map<String, ArrayDeque<T>> byEnvironment,
            String environmentKey, CompletableFuture<ContainerHandle> entry) {
        ArrayDeque<T> entries = byEnvironment.get(environmentKey);
        boolean removed = entries != null && entries.remove(entry);
        if (removed && entries.isEmpty()) {
            byEnvironment.remove(environmentKey);
        }
        return removed;
    }

    private static <T extends CompletableFuture<ContainerHandle>> CompletableFuture<ContainerHandle> poll(
            Map<String, ArrayDeque<T>> byEnvironment, String environmentKey) {
        ArrayDeque<T> entries = byEnvironment.get(environmentKey);
        CompletableFuture<ContainerHandle> first = entries == null ? null : entries.poll();
        if (first != null && entries.isEmpty()) {
            byEnvironment.remove(environmentKey);
        }
        return first;
    }

    /**
     * Takes the call that has waited longest among those that name {@code qualifier} and wait for the version of
     * {@code environmentKey}, for the caller to complete. Null when there is none.
     */
    private CompletableFuture<ContainerHandle> takeWaitingCall(String functionName, String environmentKey, String qualifier) {
        PoolState poolState = poolStates.get(functionName);
        if (poolState == null) {
            return null;
        }
        synchronized (poolState) {
            WaitingCall longest = poolState.waitingByEnvironment.getOrDefault(environmentKey, new ArrayDeque<>()).stream()
                    .filter(call -> qualifier.equals(call.qualifier)).findFirst().orElse(null);
            if (longest != null) {
                remove(poolState.waitingByEnvironment, environmentKey, longest);
            }
            return longest;
        }
    }

    /** Ends a call's waiting. A container that was taken for it meanwhile goes on to the next call or the pool. */
    private void stopWaiting(Lease lease, CompletableFuture<ContainerHandle> freed) {
        if (!leaveQueue(lease, freed)) {
            freed.thenAccept(this::release);
        }
    }

    /** False when a container has been taken for the call already, or when a drain has ended its waiting. */
    private static boolean leaveQueue(Lease lease, CompletableFuture<ContainerHandle> freed) {
        synchronized (lease.poolState()) {
            return remove(lease.poolState().waitingByEnvironment, lease.environmentKey(), freed);
        }
    }

    /**
     * Starts one execution environment of a published version, waits for its init to finish and
     * leaves it idle in the pool, so the version's first invocation finds it warm. The start goes
     * through the same admission, Docker budget and idle limits as an invocation's cold start.
     *
     * @return false when nothing was started: ephemeral mode keeps no environment, and an init of
     *         the same environment may already be running
     * @throws Exception what the launcher threw, or the init failure or timeout of the runtime;
     *         the environment is stopped first
     */
    public boolean initializeEnvironment(LambdaFunction fn, long timeoutMs) throws Exception {
        if (config != null && config.services().lambda().ephemeral()) {
            return false;
        }
        String environmentKey = executionEnvironmentKey(fn);
        CompletableFuture<Void> done = new CompletableFuture<>();
        if (initializing.putIfAbsent(environmentKey, done) != null) {
            return false;
        }
        try {
            releaseInitialized(acquireEnvironment(fn, false, null, null), timeoutMs);
            return true;
        } finally {
            initializing.remove(environmentKey, done);
            done.complete(null);
        }
    }

    /** Whether the environments that nobody waits for start behind all other launches ({@link #initializeInBackground}). */
    boolean startsInBackground() {
        return provisioned != null && provisioned.background() != null;
    }

    /**
     * Has {@code start} run once no other launch is under way, or not at all when {@code outdated} says before that nobody
     * wants it any more, or when the pool is drained.
     */
    void inBackground(Runnable start, BooleanSupplier outdated) {
        LifecycleState admission;
        synchronized (capLock) {
            admission = lifecycleState;
        }
        provisioned.background().submit(start, () -> isOver(admission) || outdated.getAsBoolean(), () -> { });
    }

    private boolean isOver(LifecycleState admission) {
        synchronized (capLock) {
            return admission.draining || admission.stopped || admission != lifecycleState;
        }
    }

    /**
     * As {@link #initializeEnvironment}, for a start that lets all others go first: calls don't wait for it, as one they
     * start themselves is there sooner.
     */
    boolean initializeInBackground(LambdaFunction fn, long timeoutMs) throws Exception {
        releaseInitialized(acquireEnvironment(fn, false, null, null), timeoutMs);
        return true;
    }

    /** Returns an environment to the pool once its init has finished, or stops it when the init fails. */
    private void releaseInitialized(ContainerHandle handle, long timeoutMs) throws Exception {
        try {
            handle.getRuntimeApiServer().awaitInitialization(timeoutMs);
        } catch (Exception | Error e) {
            destroyHandle(handle);
            throw e;
        }
        release(handle);
    }

    private void awaitEnvironmentInit(LambdaFunction fn) {
        CompletableFuture<Void> pending = initializing.get(executionEnvironmentKey(fn));
        if (pending == null) {
            return;
        }
        try {
            pending.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // The init future only ever completes normally; the invocation falls through to its own launch.
        }
    }

    /** @param first whether to take a container that becomes free before the one started here is ready */
    private ContainerHandle acquireEnvironment(LambdaFunction fn, boolean first, String qualifier, String tenantId) {
        LifecycleState admission;
        synchronized (capLock) {
            admission = lifecycleState;
            requireCurrentAdmission(admission);
        }
        boolean ephemeral = config != null && config.services().lambda().ephemeral();
        ContainerHandle handle = null;
        Lease lease = null;
        WaitingCall freed = null;
        CompletableFuture<ContainerHandle> own = null;

        if (!ephemeral) {
            synchronized (capLock) {
                requireCurrentAdmission(admission);
                lease = lease(fn, tenantId);
            }
            PoolState poolState = lease.poolState();
            // Probe outside the locks, then recheck this acquisition's lifecycle before leasing.
            while (true) {
                ContainerHandle candidate;
                synchronized (capLock) {
                    requireCurrentAdmission(admission);
                    synchronized (poolState) {
                        ArrayDeque<ContainerHandle> idle = poolState.idleByEnvironment.get(lease.environmentKey());
                        candidate = idle == null ? null : idle.pollFirst();
                        if (candidate == null && first) {
                            // Under the lock that found nothing idle, so that no release falls in between.
                            freed = new WaitingCall(qualifier);
                            poolState.waitingByEnvironment
                                    .computeIfAbsent(lease.environmentKey(), ignored -> new ArrayDeque<>()).add(freed);
                            own = poll(poolState.spareByEnvironment, lease.environmentKey());
                        }
                    }
                }
                if (candidate == null) {
                    break;
                }
                if (candidate.isFaulted()) {
                    LOG.infov("Discarding pooled container {0} for function {1}: an extension reported a fatal error",
                            candidate.getContainerId(), fn.getFunctionName());
                    stopQuietly(candidate);
                    continue;
                }
                if (lambdaRuntimeLauncher.isAlive(candidate)) {
                    handle = candidate;
                    break;
                }
                LOG.infov("Discarding dead pooled container {0} for function {1}",
                        candidate.getContainerId(), fn.getFunctionName());
                stopQuietly(candidate);
            }
        }
        if (freed == null) {
            return lend(fn, handle, lease, admission, false);
        }
        // One can have become free before the call was in the queue.
        ContainerHandle idle = own == null ? acquireProvisioned(fn, qualifier) : null;
        if (idle != null) {
            if (leaveQueue(lease, freed)) {
                return idle;
            }
            provisioned.release(idle, false);
        }
        ContainerHandle justFreed = own == null ? justFreed(fn, lease, freed) : null;
        return justFreed != null ? justFreed : ownOrFreed(fn, lease, startOr(own, fn, lease, admission), freed);
    }

    /** An environment that becomes free within {@link #freedFirstMillis}; null when none does, at once when none is at work. */
    private ContainerHandle justFreed(LambdaFunction fn, Lease lease, CompletableFuture<ContainerHandle> freed) {
        if (!activeLeases.containsValue(lease)) {
            return null;
        }
        try {
            return freed.get(freedFirstMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException | ExecutionException stillBusy) {
            return null;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stopWaiting(lease, freed);
            throw new IllegalStateException("Interrupted while a call waited for an environment of function "
                    + fn.getFunctionName(), interrupted);
        }
    }

    /** The {@code spare} start that a call has taken, or one for the call itself when there is none or that one fails. */
    private CompletableFuture<ContainerHandle> startOr(CompletableFuture<ContainerHandle> spare, LambdaFunction fn,
                                                       Lease lease, LifecycleState admission) {
        return spare == null ? startOwn(fn, lease, admission)
                : spare.exceptionallyCompose(failed -> startOwn(fn, lease, admission));
    }

    /** Starts a container for a call in the background. */
    private CompletableFuture<ContainerHandle> startOwn(LambdaFunction fn, Lease lease, LifecycleState admission) {
        CompletableFuture<ContainerHandle> own = new CompletableFuture<>();
        String account = AwsArnUtils.accountOrDefault(fn.getFunctionArn(), fn.getAccountId());
        String region = AwsArnUtils.regionOrDefault(fn.getFunctionArn(), null);
        Thread.ofVirtual().name("lambda-cold-start").start(() -> {
            try {
                own.complete(RequestScopes.callAs(account, region, () -> lend(fn, null, lease, admission, false)));
            } catch (Throwable failure) {
                own.completeExceptionally(failure);
            }
        });
        return own;
    }

    /**
     * The container that is starting for a call, or another one of the function that becomes free before it has started.
     * A call that gets its own one can still take another until the runtime is ready ({@link #freedBefore}).
     */
    private ContainerHandle ownOrFreed(LambdaFunction fn, Lease lease, CompletableFuture<ContainerHandle> own,
                                       CompletableFuture<ContainerHandle> freed) {
        try {
            if (!isFreedBeforeStarted(lease, freed, own)) {
                ContainerHandle handle = own.join();
                ownStarts.put(handle, new OwnStart(lease, freed));
                return handle;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            stopWaiting(lease, freed);
            leaveToNextCall(fn, lease, own);
            throw new IllegalStateException("Interrupted while an environment of function " + fn.getFunctionName()
                    + " was starting", interrupted);
        }
        LOG.debugv("A call of function {0} takes an environment that became free before its own had started",
                fn.getFunctionName());
        leaveToNextCall(fn, lease, own);
        return freed.join();
    }

    /**
     * Waits until a call has one of the two. One whose own start fails gets that failure only when no environment of the
     * function is at work that could become free. An error of Lambda's API, such as the throttle that a full Docker
     * budget is, it gets at once.
     */
    private boolean isFreedBeforeStarted(Lease lease, CompletableFuture<ContainerHandle> freed,
                                         CompletableFuture<ContainerHandle> own) throws InterruptedException {
        try {
            CompletableFuture.anyOf(freed, own).get();
            return freed.isDone();
        } catch (ExecutionException startFailed) {
            Throwable failure = startFailed.getCause();
            boolean answered = failure instanceof AwsException
                    || DockerCapacityExceededException.findIn(failure) != null;
            while (!answered && !freed.isDone() && activeLeases.containsValue(lease)) {
                TimeUnit.MILLISECONDS.sleep(FREED_CHECK_MILLIS);
            }
            if (!leaveQueue(lease, freed) && (freed.isDone() || !isStale(lease))) {
                // One has been taken for this call, if only just now.
                return true;
            }
            freed.thenAccept(this::release);
            if (failure instanceof Error error) {
                throw error;
            }
            throw failure instanceof RuntimeException exception ? exception : new IllegalStateException(failure);
        }
    }

    /** What a container started or taken now for {@code fn} belongs to. Called with {@link #capLock} held. */
    private Lease lease(LambdaFunction fn, String tenantId) {
        String environmentKey = tenantId == null ? executionEnvironmentKey(fn)
                : executionEnvironmentKey(fn) + TENANT + tenantId;
        PoolState poolState = poolStates.computeIfAbsent(fn.getFunctionName(), ignored -> new PoolState());
        synchronized (poolState) {
            return new Lease(poolState, poolState.epochByEnvironment.computeIfAbsent(environmentKey, ignored -> 0L),
                    environmentKey, functionScope(fn));
        }
    }

    /**
     * Lends {@code handle}, or a container launched now when it is null.
     *
     * @param lease null for a container that never returns to the pool
     * @param ahead whether no call waits for the container
     */
    private ContainerHandle lend(LambdaFunction fn, ContainerHandle handle, Lease lease, LifecycleState admission,
                                 boolean ahead) {
        boolean launching = handle == null;
        Object launch = new Object();
        if (launching) {
            synchronized (capLock) {
                requireCurrentAdmission(admission);
                admission.activeLaunches++;
                admission.callLaunches += ahead ? 0 : 1;
            }
        }
        try {
            if (launching) {
                LOG.debugv(lease == null ? "Ephemeral start for function: {0}" : "Cold start for function: {0}",
                        fn.getFunctionName());
                String environmentKey = lease == null ? executionEnvironmentKey(fn) : lease.environmentKey();
                launches.put(launch, environmentKey);
                handle = launchWithinLimits(fn, ahead);
                owned.put(handle, environmentKey);
            } else {
                LOG.debugv("Reusing warm container for function: {0}", fn.getFunctionName());
            }
            boolean rejected;
            synchronized (capLock) {
                rejected = admission.stopped || admission != lifecycleState;
                if (!rejected && lease != null) {
                    activeLeases.put(handle, lease);
                }
                if (!rejected) {
                    handle.setState(ContainerState.BUSY);
                }
            }
            if (rejected) {
                long now = waits.nanoTime();
                long cleanupDeadline = admission.deadlineNanos > now
                        ? admission.deadlineNanos : now + drainTimeoutNanos;
                stopInParallel(List.of(handle), cleanupDeadline);
                if (owned.containsKey(handle)) {
                    LOG.warnv("Lambda acquisition crossed shutdown; container {0} remains owned for cleanup",
                            handle.getContainerId());
                }
                throw new AwsException("ResourceConflictException", "Lambda executor is stopping", 409);
            }
            return handle;
        } finally {
            if (launching) {
                launches.remove(launch);
                synchronized (capLock) {
                    admission.activeLaunches--;
                    admission.callLaunches -= ahead ? 0 : 1;
                    capLock.notifyAll();
                }
            }
        }
    }

    /**
     * Called once {@code fn} is deployed, or an alias names it. Starts the environments that the configuration wants
     * waiting for its calls, in the background, as Lambda does for some functions: it "might occasionally initialize
     * execution environments ahead of invocation requests" (Lambda Developer Guide, execution environment lifecycle).
     *
     * @param qualifier the version or alias that calls name to reach {@code fn}, or null for its unpublished version
     */
    void deployed(LambdaFunction fn, String qualifier) {
        int environments = preInitialized.environments(fn.getFunctionName(), qualifier);
        // Whose environment it would be is not known before a tenant's first call.
        if (environments == 0 || fn.getTenantIsolationMode() != null || fn.isHotReload()
                || config.services().lambda().ephemeral()) {
            return;
        }
        LifecycleState admission;
        Lease lease;
        synchronized (capLock) {
            admission = lifecycleState;
            if (admission.draining || admission.stopped) {
                return;
            }
            lease = lease(fn, null);
        }
        kept.put(functionScope(fn) + ":" + qualifier, new Kept(lease.environmentKey(), environments));
        int position = preInitialized.position(fn.getFunctionName(), qualifier);
        for (int i = 0; i < environments; i++) {
            CompletableFuture<Void> place = initializingAhead.request(position);
            Thread.ofVirtual().name("lambda-pre-initialize").start(() -> initializeAhead(fn, lease, admission, place));
        }
    }

    /**
     * Puts one initialized environment of {@code fn} into the pool. One that fails twice, or that a later deployment or
     * a deletion overtakes, never gets there, so a call at worst finds what it would have found without it.
     */
    private void initializeAhead(LambdaFunction fn, Lease lease, LifecycleState admission,
                                 CompletableFuture<Void> place) {
        place.join();
        try {
            yieldToCalls(admission);
            try {
                initializeAheadOnce(fn, lease, admission);
            } catch (ExecutionException failedInitialization) {
                // A call starts its environment once more, too.
                initializeAheadOnce(fn, lease, admission);
            }
        } catch (Exception failure) {
            LOG.infov("No environment of function {0} could start ahead of its calls: {1}", fn.getFunctionName(),
                    failure.getMessage() == null ? failure.toString() : failure.getMessage());
        } finally {
            initializingAhead.release();
        }
    }

    /** @throws ExecutionException when the environment failed to initialize; it is stopped then */
    private void initializeAheadOnce(LambdaFunction fn, Lease lease, LifecycleState admission) throws Exception {
        if (isStale(lease)) {
            return;
        }
        ContainerHandle handle = lend(fn, null, lease, admission, true);
        awaitingFirstCall.add(handle);
        releaseInitialized(handle, Math.max(AHEAD_INIT_SECONDS, fn.getTimeout()) * 1000L);
        if (awaitingFirstCall.contains(handle)) {
            LOG.infov("An environment of function {0} waits for its first call", fn.getFunctionName());
        }
    }

    /** Whether the next call of the function finds an environment that started ahead of it. */
    boolean awaitsFirstCall(String functionName) {
        return awaitingFirstCall.stream().anyMatch(handle -> handle.getState() == ContainerState.WARM
                && handle.getFunctionName().equals(functionName));
    }

    /** Lets the calls that are starting an environment go first, for a while. */
    private void yieldToCalls(LifecycleState admission) throws InterruptedException {
        long deadline = waits.nanoTime() + AHEAD_YIELD_NANOS;
        synchronized (capLock) {
            long remaining;
            while (admission.callLaunches > 0 && !admission.draining && !admission.stopped
                    && (remaining = deadline - waits.nanoTime()) > 0) {
                waits.waitOn(capLock, remaining);
            }
        }
    }

    private static boolean isStale(Lease lease) {
        synchronized (lease.poolState()) {
            return lease.epoch() != lease.poolState().epochByEnvironment.getOrDefault(lease.environmentKey(), 0L);
        }
    }

    private void requireCurrentAdmission(LifecycleState admission) {
        if (isOver(admission)) {
            throw new AwsException("ResourceConflictException", "Lambda executor is stopping", 409);
        }
    }

    /**
     * Returns a container after an invocation completes.
     * In ephemeral mode the container is stopped immediately.
     * Otherwise it is returned to the warm pool.
     */
    public void release(ContainerHandle handle) {
        if (provisioned != null && provisioned.release(handle, false)) {
            return;
        }
        // However its call ended, it waits for no other environment any more.
        keepOwn(handle);
        if (!owned.containsKey(handle)) {
            activeLeases.remove(handle);
            return;
        }
        boolean ephemeral = config != null && config.services().lambda().ephemeral();
        // An extension reporting an init/exit error is fatal to the execution environment in real
        // AWS. RuntimeApiServer already refuses new work at that point; the container is torn down
        // here rather than at fault time so the invocation that was in flight when the extension
        // failed still completes normally through the runtime.
        if (handle.isFaulted()) {
            LOG.infov("Retiring container {0} for function {1}: its runtime or an extension failed",
                    handle.getContainerId(), handle.getFunctionName());
            activeLeases.remove(handle);
            stopQuietly(handle);
            return;
        }
        if (ephemeral || handle.isHotReload()) {
            LOG.debugv("{0}: stopping container {1} after invocation",
                    handle.isHotReload() ? "Hot-reload" : "Ephemeral", handle.getContainerId());
            activeLeases.remove(handle);
            stopQuietly(handle);
            return;
        }

        Lease lease = activeLeases.get(handle);
        if (lease == null) {
            LOG.warnv("Container {0} for function {1} has no active warm-pool lease; stopping it",
                    handle.getContainerId(), handle.getFunctionName());
            stopQuietly(handle);
            return;
        }
        giveBack(handle, lease, null);
    }

    /**
     * Hands a container to the call that has waited longest, puts it into the pool, or stops it when neither can have it.
     * Its lease ends only in this step, and goes on when a call gets it: a call whose own start failed gives up once no
     * container is at work, and would otherwise do so just before it is handed this one.
     *
     * @param starting for one that no call has used, its entry in {@link PoolState#spareByEnvironment}: when a call or a
     *                 drain has taken that, the container is theirs; null for one that a call gives back
     */
    private void giveBack(ContainerHandle handle, Lease lease, CompletableFuture<ContainerHandle> starting) {
        boolean stale;
        boolean returned;
        CompletableFuture<ContainerHandle> waiting;
        List<ContainerHandle> evicted = List.of();
        synchronized (capLock) {
            synchronized (lease.poolState()) {
                // In one step with the rest, so that a call that comes now finds the one or the other.
                if (starting != null
                        && !remove(lease.poolState().spareByEnvironment, lease.environmentKey(), starting)) {
                    return;
                }
                // Without a lease it has been stopped meanwhile.
                stale = !activeLeases.containsKey(handle) || lifecycleState.stopped
                        || lease.epoch() != lease.poolState().epochByEnvironment
                                .getOrDefault(lease.environmentKey(), 0L);
                waiting = stale ? null : poll(lease.poolState().waitingByEnvironment, lease.environmentKey());
                if (waiting == null) {
                    activeLeases.remove(handle);
                }
                returned = !stale && waiting == null
                        && idleSize(lease.poolState(), lease.functionScope()) < maxPoolSizePerFunction;
                if (returned) {
                    int before = maxOverCap > 0 ? idleTotal() : 0;
                    if (maxIdleTotal > 0) {
                        evicted = evictIdleBeyond(maxIdleTotal + maxOverCap - 1);
                    }
                    handle.setState(ContainerState.WARM);
                    handle.touchLastUsed(clock.millis());
                    lease.poolState().idleByEnvironment
                            .computeIfAbsent(lease.environmentKey(), ignored -> new ArrayDeque<>())
                            .addFirst(handle);
                    if (maxOverCap > 0 && before >= maxIdleTotal) {
                        cutToCapInTime(before == maxIdleTotal);
                    }
                }
            }
        }
        if (waiting != null) {
            LOG.debugv("Handing container {0} to a waiting call of function {1}", handle.getContainerId(),
                    handle.getFunctionName());
            awaitingFirstCall.remove(handle);
            waiting.complete(handle);
            return;
        }
        logOverCap(evicted);
        for (ContainerHandle victim : evicted) {
            evictions.execute(() -> stopQuietly(victim));
        }
        if (stale) {
            LOG.debugv("Pool was invalidated while container {0} was busy; stopping it",
                    handle.getContainerId());
            stopQuietly(handle);
        } else if (returned) {
            LOG.debugv("Released container back to pool for function: {0}", handle.getFunctionName());
        } else {
            LOG.debugv("Pool full for function {0}, stopping excess container", handle.getFunctionName());
            evictions.execute(() -> stopQuietly(handle));
        }
    }

    private void logOverCap(List<ContainerHandle> evicted) {
        for (ContainerHandle victim : evicted) {
            LOG.infov("Warm pool global cap {0} reached; stopping least-recently-used container {1} for function {2}",
                    maxIdleTotal, victim.getContainerId(), victim.getFunctionName());
        }
    }

    /** Has a thread take the pool, which is over its cap, back to it. Called with {@link #capLock} held. */
    private void cutToCapInTime(boolean overSinceNow) {
        LifecycleState admission = lifecycleState;
        if (overSinceNow) {
            admission.overCapSinceNanos = waits.nanoTime();
        }
        if (!admission.cutting) {
            admission.cutting = true;
            BackgroundLaunches.lookAfter("warm-pool-cap", () -> cutToCap(admission));
        }
    }

    /**
     * Stops up to {@link #EVICTED_TOGETHER} of the environments that the pool has over its cap, the least recently used
     * first, and waits for them. The one that joined last stays, even when all others wait for their first call: its
     * function is the most likely to be called again. Docker takes one container after another out of its network and
     * into it, so the stops let every start of a container go first, whichever service it is of, for
     * {@link #OVER_CAP_WAIT_NANOS} at most. Until then the environments are in the pool like any other. A stop that
     * hangs holds up the next ones; the pool is then bounded by {@link #maxOverCap} alone.
     *
     * @return false once the pool is down to its cap, or drained
     */
    private boolean cutToCap(LifecycleState admission) {
        List<ContainerHandle> evicted;
        synchronized (capLock) {
            int idle = idleTotal();
            if (idle <= maxIdleTotal || isOver(admission)) {
                admission.cutting = false;
                return false;
            }
            if (!starts.isQuietFor(QUIET_NANOS)
                    && waits.nanoTime() - admission.overCapSinceNanos < OVER_CAP_WAIT_NANOS) {
                return true;
            }
            evicted = evictIdleBeyond(Math.max(maxIdleTotal, idle - EVICTED_TOGETHER), true);
        }
        logOverCap(evicted);
        try {
            stopEvicted(evicted);
        } catch (RuntimeException | Error failure) {
            // The next ones are stopped all the same: without this thread the pool would stay over its cap.
            LOG.errorv(failure, "Could not stop the warm containers over the global cap {0}", maxIdleTotal);
        }
        return true;
    }

    /**
     * Launches a container for {@code fn}, and tries it again as long as a full limit refuses it and {@link #makeRoom}
     * makes room: another launch can take that first.
     *
     * @param ahead whether no call waits for the container
     */
    private ContainerHandle launchWithinLimits(LambdaFunction fn, boolean ahead) {
        while (true) {
            try {
                return lambdaRuntimeLauncher.launch(fn);
            } catch (RuntimeException e) {
                if (!makeRoom(e, fn.getFunctionName(), ahead)) {
                    throw e;
                }
            }
        }
    }

    /**
     * Stops the least recently used idle container of any function when a launch has failed because Lambda's Docker
     * budget ({@code floci.docker.service-max-containers.lambda}) is full or every port of the Runtime API range is
     * taken, so that both limits bound the containers doing work rather than the warm ones. A launch of an environment
     * ahead of its calls or for provisioned concurrency gets only one that is over the cap: such a launch costs no other
     * function a container that the pool has room for.
     *
     * @param ahead whether the launch is one of those two
     * @return whether there is room now. Not when none is idle, or when the container could not be stopped: the next
     *         one would not be either
     */
    private boolean makeRoom(RuntimeException refusal, String functionName, boolean ahead) {
        boolean noPort = RuntimeApiPortsExhaustedException.isIn(refusal);
        if (!noPort && DockerCapacityExceededException.findIn(refusal) == null) {
            return false;
        }
        List<ContainerHandle> evicted;
        synchronized (capLock) {
            int idle = idleTotal();
            int keep = !ahead ? 0 : maxIdleTotal > 0 ? maxIdleTotal : idle;
            evicted = idle <= keep ? List.of() : evictIdleBeyond(idle - 1);
        }
        for (ContainerHandle victim : evicted) {
            LOG.infov("{0}; stopping least-recently-used idle container {1} of function {2} to launch one"
                    + " for {3}", noPort ? "No Lambda Runtime API port is free"
                    : "Lambda's Docker budget is full", victim.getContainerId(), victim.getFunctionName(),
                    functionName);
            stopQuietly(victim);
        }
        return evicted.stream().anyMatch(victim -> !owned.containsKey(victim));
    }

    /** Idle containers across every function. Must be called under {@link #capLock}. */
    private int idleTotal() {
        int total = 0;
        for (PoolState poolState : poolStates.values()) {
            synchronized (poolState) {
                for (ArrayDeque<ContainerHandle> idle : poolState.idleByEnvironment.values()) {
                    total += idle.size();
                }
            }
        }
        return total;
    }

    /**
     * Removes idle containers, oldest {@code lastUsed} first across every function but those that
     * wait for their first call last, until at most {@code keep} remain, and returns the removed
     * handles for the caller to stop outside the locks. Must be called under {@link #capLock}. The
     * snapshot and the removal take each pool's lock separately, so a handle that {@link #acquire}
     * pops in between is simply no longer in its deque and is left to its new lease. A drain in that
     * window detaches the whole deque from its pool and stops its contents itself; the removal checks
     * the deque is still the live one for its environment, so a drained handle is not stopped twice.
     */
    private List<ContainerHandle> evictIdleBeyond(int keep) {
        return evictIdleBeyond(keep, false);
    }

    /** @param spareLast whether the one that joined the pool last stays, whatever the others wait for; {@code keep} counts it */
    private List<ContainerHandle> evictIdleBeyond(int keep, boolean spareLast) {
        List<IdleEntry> entries = new ArrayList<>();
        for (PoolState poolState : poolStates.values()) {
            synchronized (poolState) {
                for (Map.Entry<String, ArrayDeque<ContainerHandle>> idle : poolState.idleByEnvironment.entrySet()) {
                    for (ContainerHandle handle : idle.getValue()) {
                        entries.add(new IdleEntry(poolState, idle.getKey(), idle.getValue(), handle,
                                awaitingFirstCall.contains(handle)));
                    }
                }
            }
        }
        int excess = entries.size() - keep;
        if (excess <= 0) {
            return List.of();
        }
        entries.sort(Comparator.comparing(IdleEntry::awaitsFirstCall)
                .thenComparingLong(entry -> entry.handle().getLastUsedMs()));
        if (spareLast) {
            entries.remove(Collections.max(entries, Comparator.comparingLong(entry -> entry.handle().getLastUsedMs())));
        }
        List<ContainerHandle> evicted = new ArrayList<>(excess);
        for (IdleEntry entry : entries.subList(0, excess)) {
            synchronized (entry.poolState()) {
                ArrayDeque<ContainerHandle> live = entry.poolState().idleByEnvironment.get(entry.environmentKey());
                if (live == entry.idle() && live.remove(entry.handle())) {
                    evicted.add(entry.handle());
                }
            }
        }
        return evicted;
    }

    /**
     * Pushes a code update to all warm containers in the pool for the given function.
     * In this implementation, we drain the containers to force a fresh start with new code.
     */
    public void pushCodeUpdate(LambdaFunction fn) {
        LOG.infov("Reactive S3 Sync: invalidating warm pool for function {0} to pick up new code",
                fn.getFunctionName());
        drainEnvironment(fn);
    }

    /**
     * Stops and removes a single container that is no longer usable (e.g. after a timeout).
     * The container must have already been acquired (removed from the pool) so only a
     * stop is needed — no pool bookkeeping required.
     */
    public void destroyHandle(ContainerHandle handle) {
        if (provisioned != null && provisioned.release(handle, true)) {
            return;
        }
        keepOwn(handle);
        activeLeases.remove(handle);
        LOG.debugv("Destroying timed-out container {0} for function {1}",
                handle.getContainerId(), handle.getFunctionName());
        stopQuietly(handle);
    }

    ContainerHandle acquireProvisioned(LambdaFunction fn, String qualifier) {
        return provisioned == null ? null : provisioned.acquire(fn, qualifier);
    }

    /** How much provisioned concurrency the version or alias has configured, 0 for none. */
    int configuredProvisionedConcurrency(LambdaFunction fn, String qualifier) {
        return provisioned == null ? 0 : provisioned.configured(fn, qualifier);
    }

    /** Ends what is kept ready for the calls of a function that is deleted. */
    void deleteFunction(LambdaFunction fn) {
        String scope = functionScope(fn);
        kept.keySet().removeIf(named -> matchesFunctionScope(named, scope));
        if (provisioned != null) {
            provisioned.deleteFunction(fn);
        }
    }

    /** Ends what is kept ready for the calls that name a version or an alias that is deleted. */
    void deleteQualifier(LambdaFunction fn, String qualifier) {
        kept.remove(functionScope(fn) + ":" + qualifier);
        if (provisioned != null) {
            provisioned.deleteQualifier(fn, qualifier);
        }
    }

    ProvisionedConcurrencyPool.Status putProvisioned(String region, String name, String qualifier, int count,
                                                     String account) {
        if (provisioned == null) {
            throw new AwsException("InvalidParameterValueException",
                    "Provisioned concurrency requires the non-ephemeral Docker Lambda executor", 400);
        }
        return provisioned.put(region, name, qualifier, count, account);
    }

    ProvisionedConcurrencyPool.Status getProvisioned(String region, String name, String qualifier, String account) {
        if (provisioned == null) {
            throw new AwsException("ProvisionedConcurrencyConfigNotFoundException",
                    "No Provisioned Concurrency Config found for this function", 404);
        }
        return provisioned.get(region, name, qualifier, account);
    }

    void deleteProvisioned(String region, String name, String qualifier, String account) {
        if (provisioned != null) {
            provisioned.delete(region, name, qualifier, account);
        }
    }

    void validateProvisionedAliasUpdate(LambdaFunction fn, String qualifier, String version) {
        if (provisioned != null) {
            provisioned.validateAliasUpdate(fn, qualifier, version);
        }
    }

    void provisionedAliasUpdated() {
        if (provisioned != null) {
            provisioned.requestReconciliation();
        }
    }

    void validateProvisionedReservation(LambdaFunction fn, Integer reserved) {
        if (provisioned != null) {
            provisioned.validateReservation(fn, reserved);
        }
    }

    /**
     * Stops and removes warm containers for one immutable execution environment, such as
     * {@code $LATEST}. Published versions keep their independently keyed warm containers.
     */
    public void drainEnvironment(LambdaFunction fn) {
        String functionName = fn.getFunctionName();
        String environmentKey = executionEnvironmentKey(fn);
        PoolState poolState = poolStates.computeIfAbsent(functionName, ignored -> new PoolState());
        List<ContainerHandle> toStop = new ArrayList<>();
        synchronized (poolState) {
            poolState.epochByEnvironment.putIfAbsent(environmentKey, 0L);
            // Every key that a container was ever leased under has an epoch, its tenants' keys as well.
            for (String key : List.copyOf(poolState.epochByEnvironment.keySet())) {
                if (!key.equals(environmentKey) && !key.startsWith(environmentKey + TENANT)) {
                    continue;
                }
                poolState.epochByEnvironment.merge(key, 1L, Long::sum);
                poolState.waitingByEnvironment.remove(key);
                ArrayDeque<ContainerHandle> idle = poolState.idleByEnvironment.remove(key);
                if (idle != null) {
                    toStop.addAll(idle);
                }
                drainSpare(poolState.spareByEnvironment.remove(key), toStop);
            }
        }
        LOG.infov("Draining {0} container(s) for Lambda environment: {1}",
                toStop.size(), environmentKey);
        stopInParallel(toStop);
    }

    /** Drains every account/region with this name; deletion uses the owner-scoped overload. */
    public void drainFunction(String functionName) {
        drainFunction(functionName, ignored -> true);
    }

    /** Deletes only the named account/region's environments, across all its versions. */
    public void drainFunction(LambdaFunction fn) {
        String scope = functionScope(fn);
        drainFunction(fn.getFunctionName(), key -> matchesFunctionScope(key, scope));
    }

    /**
     * Stops every on-demand environment of the account, also one that still runs a call. The call that an environment
     * is starting for stops it, so the purge fails until that is over, as it does while one cannot be removed.
     */
    @Override
    public void purgeAccount(String accountId) {
        Predicate<String> ofAccount = key -> accountId.equals(AwsArnUtils.accountOrDefault(key, null));
        poolStates.forEach((functionName, poolState) -> {
            boolean used;
            synchronized (poolState) {
                used = poolState.epochByEnvironment.keySet().stream().anyMatch(ofAccount);
            }
            if (used) {
                detachFunction(functionName, ofAccount);
            }
        });
        stopInParallel(owned.entrySet().stream().filter(environment -> ofAccount.test(environment.getValue()))
                .map(Map.Entry::getKey).toList());
        // The launches first: one that ends in between has its container among the owned ones.
        long left = launches.values().stream().filter(ofAccount).count()
                + owned.values().stream().filter(ofAccount).count();
        if (left > 0) {
            throw new IllegalStateException(left + " on-demand Lambda environment(s) of account " + accountId
                    + " are still there");
        }
    }

    /**
     * Whether environments of {@code fn} hold network interfaces in its VPC, or are starting and will. Once the function
     * is deleted, those are the ones whose call still runs or that are being stopped.
     */
    boolean holdsNetworkInterfaces(LambdaFunction fn) {
        if (lambdaRuntimeLauncher == null || !lambdaRuntimeLauncher.givesNetworkInterface(fn)) {
            return false;
        }
        String scope = functionScope(fn);
        // The launches first: one that ends in between has its container among the owned ones.
        return launches.values().stream().anyMatch(key -> matchesFunctionScope(key, scope))
                || owned.values().stream().anyMatch(key -> matchesFunctionScope(key, scope))
                || provisioned != null && provisioned.hasEnvironments(fn);
    }

    private static String functionScope(LambdaFunction fn) {
        String arn = fn.getFunctionArn();
        if (arn != null && !arn.isBlank()) {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            return new AwsArnUtils.Arn(parsed.partition(), "lambda", parsed.region(), parsed.accountId(),
                    LambdaResourceType.FUNCTION.prefix() + fn.getFunctionName()).toString();
        }
        return fn.getFunctionName();
    }

    private static boolean matchesFunctionScope(String environmentKey, String scope) {
        return environmentKey.equals(scope) || environmentKey.startsWith(scope + ":");
    }

    private void drainFunction(String functionName, Predicate<String> matches) {
        List<ContainerHandle> handles = detachFunction(functionName, matches);
        for (ContainerHandle handle : pendingTeardown) {
            String environment = owned.get(handle);
            if (environment != null && handle.getFunctionName().equals(functionName)
                    && matches.test(environment) && !handles.contains(handle)) {
                handles.add(handle);
            }
        }
        stopInParallel(handles);
    }

    public void retireFunctionCode(List<LambdaFunction> deletedFunctions) {
        if (lambdaRuntimeLauncher != null) {
            lambdaRuntimeLauncher.retireFunctionCode(deletedFunctions);
        }
    }

    private List<ContainerHandle> detachFunction(String functionName) {
        return detachFunction(functionName, ignored -> true);
    }

    private List<ContainerHandle> detachFunction(String functionName, Predicate<String> matches) {
        PoolState poolState = poolStates.computeIfAbsent(functionName, ignored -> new PoolState());
        List<ContainerHandle> toStop;
        synchronized (poolState) {
            poolState.epochByEnvironment.replaceAll((key, epoch) -> matches.test(key) ? epoch + 1 : epoch);
            poolState.waitingByEnvironment.keySet().removeIf(matches);
            toStop = new ArrayList<>();
            for (String key : new ArrayList<>(poolState.idleByEnvironment.keySet())) {
                if (matches.test(key)) {
                    toStop.addAll(poolState.idleByEnvironment.remove(key));
                }
            }
            for (String key : new ArrayList<>(poolState.spareByEnvironment.keySet())) {
                if (matches.test(key)) {
                    drainSpare(poolState.spareByEnvironment.remove(key), toStop);
                }
            }
        }
        LOG.infov("Draining {0} container(s) for function: {1}", toStop.size(), functionName);
        return toStop;
    }

    private void stopInParallel(List<ContainerHandle> handles) {
        long deadline;
        synchronized (capLock) {
            deadline = lifecycleState.stopped ? lifecycleState.deadlineNanos
                    : waits.nanoTime() + drainTimeoutNanos;
        }
        stopInParallel(handles, deadline);
    }

    private void stopInParallel(List<ContainerHandle> handles, long deadline) {
        for (ContainerHandle handle : handles) {
            if (owned.containsKey(handle)) {
                pendingTeardown.add(handle);
                if (!owned.containsKey(handle)) {
                    pendingTeardown.remove(handle);
                }
            }
        }
        ContainerTeardowns.stopInParallel(handles, handle -> stopOwnedHandle(handle, deadline), LOG, deadline, waits);
    }

    private void drainAll(LifecycleState shutdownState, List<ContainerHandle> knownHandles) {
        List<Runnable> drains = new ArrayList<>();
        for (ContainerHandle handle : knownHandles) {
            drains.add(() -> stopOwnedHandle(handle, shutdownState.deadlineNanos));
        }
        drains.add(() -> awaitLaunches(shutdownState));
        ContainerTeardowns.stopInParallel(drains, Runnable::run, LOG, shutdownState.deadlineNanos, waits);
        if (!owned.isEmpty()) {
            LOG.warnv("Shutdown drain ended with {0} on-demand Lambda environment(s) still owned", owned.size());
        }
    }

    private void awaitLaunches(LifecycleState shutdownState) {
        synchronized (capLock) {
            try {
                long remaining;
                while (shutdownState.activeLaunches > 0
                        && (remaining = shutdownState.deadlineNanos - waits.nanoTime()) > 0) {
                    waits.waitOn(capLock, remaining);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (shutdownState.activeLaunches > 0) {
                LOG.warnv("Shutdown deadline reached with {0} Lambda launch(es) still pending",
                        shutdownState.activeLaunches);
            }
        }
    }

    void evictIdleContainers() {
        LifecycleState admission;
        synchronized (capLock) {
            admission = lifecycleState;
            if (config == null || admission.stopped) {
                return;
            }
        }
        for (ContainerHandle handle : new ArrayList<>(pendingTeardown)) {
            stopQuietly(handle);
        }
        long idleTimeoutMs = config.services().lambda().containerIdleTimeoutSeconds() * 1000L;
        if (idleTimeoutMs <= 0 || config.services().lambda().ephemeral()) {
            return;
        }
        try {
            while (true) {
                yieldToCalls(admission);
                List<ContainerHandle> evicting = takeIdle(clock.millis() - idleTimeoutMs);
                if (evicting.isEmpty()) {
                    return;
                }
                stopEvicted(evicting);
            }
        } catch (InterruptedException shutdown) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Takes up to {@link #EVICTED_TOGETHER} environments out of the pool that no call has used since {@code idleSince}.
     * The others stay for calls until their turn comes, and as many of an environment as are {@link #kept} for good.
     */
    private List<ContainerHandle> takeIdle(long idleSince) {
        List<ContainerHandle> taken = new ArrayList<>();
        for (Map.Entry<String, PoolState> entry : poolStates.entrySet()) {
            PoolState poolState = entry.getValue();
            int before = taken.size();
            synchronized (poolState) {
                poolState.idleByEnvironment.forEach((environmentKey, idle) -> {
                    int stay = kept.values().stream().filter(one -> one.environmentKey().equals(environmentKey))
                            .mapToInt(Kept::environments).sum();
                    for (ContainerHandle handle : List.copyOf(idle)) {
                        if (taken.size() < EVICTED_TOGETHER && idle.size() > stay
                                && handle.getState() == ContainerState.WARM && handle.getLastUsedMs() <= idleSince) {
                            idle.remove(handle);
                            taken.add(handle);
                        }
                    }
                });
                poolState.idleByEnvironment.values().removeIf(ArrayDeque::isEmpty);
            }
            if (taken.size() > before) {
                LOG.infov("Evicting {0} idle container(s) for function: {1}", taken.size() - before, entry.getKey());
            }
        }
        return taken;
    }

    /**
     * Stops the containers together and waits for all of them. A VPC function's container
     * retires a security-group protected endpoint, and retirements that overlap share one refresh of every
     * peer's policy; stopped one after another, each eviction paid for a refresh of its own.
     */
    private void stopEvicted(List<ContainerHandle> evicting) {
        if (evicting.size() <= 1) {
            evicting.forEach(this::stopQuietly);
            return;
        }
        List<Thread> stops = new ArrayList<>(evicting.size());
        for (ContainerHandle handle : evicting) {
            stops.add(Thread.ofVirtual().name("warm-pool-evict").start(() -> stopQuietly(handle)));
        }
        boolean interrupted = false;
        for (Thread stop : stops) {
            while (true) {
                try {
                    stop.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** What stands between the key of a function version and a tenant's ID in the key of that tenant's environments. */
    private static final String TENANT = ":tenant:";

    private static String executionEnvironmentKey(LambdaFunction fn) {
        String functionArn = fn.getFunctionArn();
        if (functionArn != null && !functionArn.isBlank()) {
            return functionArn;
        }
        return fn.getFunctionName() + ":" + fn.getVersion();
    }

    private static int idleSize(PoolState poolState, String scope) {
        int size = 0;
        for (Map.Entry<String, ArrayDeque<ContainerHandle>> idle : poolState.idleByEnvironment.entrySet()) {
            if (matchesFunctionScope(idle.getKey(), scope)) {
                size += idle.getValue().size();
            }
        }
        return size;
    }

    private void stopQuietly(ContainerHandle handle) {
        boolean shutdown;
        long deadline;
        synchronized (capLock) {
            shutdown = lifecycleState.stopped;
            deadline = lifecycleState.deadlineNanos;
        }
        if (shutdown) {
            long now = waits.nanoTime();
            stopInParallel(List.of(handle), deadline > now ? deadline : now + drainTimeoutNanos);
        } else {
            stopOwnedHandle(handle, waits.nanoTime());
        }
    }

    private void stopOwnedHandle(ContainerHandle handle, long deadlineNanos) {
        CountDownLatch completion = new CountDownLatch(1);
        CountDownLatch existing = stoppingHandles.putIfAbsent(handle, completion);
        if (existing != null) {
            try {
                waits.await(existing, Math.max(0, deadlineNanos - waits.nanoTime()));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
            if (!owned.containsKey(handle)) {
                return;
            }
            pendingTeardown.add(handle);
            awaitingFirstCall.remove(handle);
            lambdaRuntimeLauncher.stop(handle);
            owned.remove(handle);
            pendingTeardown.remove(handle);
            activeLeases.remove(handle);
        } catch (Exception e) {
            LOG.warnv(e, "Error stopping container {0}", handle.getContainerId());
        } finally {
            stoppingHandles.remove(handle, completion);
            completion.countDown();
        }
    }
}
