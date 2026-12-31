package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.concurrent.KeyedWorkQueue;
import io.floci.aws.core.common.docker.TransientDockerFailure;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.launcher.RetainedLaunchException;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.valuesInEveryAccount;

/**
 * Owns initialized environments separately from the on-demand idle pool.
 * Persisted requests never imply readiness: every new process must finish real initialization.
 */
@ApplicationScoped
public class ProvisionedConcurrencyPool implements Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(ProvisionedConcurrencyPool.class);
    private static final int UNLIMITED = Integer.MAX_VALUE;
    private static final DateTimeFormatter LAST_MODIFIED =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ").withZone(ZoneOffset.UTC);
    private final Object lock = new Object();
    private final LambdaRuntimeLauncher launcher;
    private final LambdaFunctionStore functions;
    private final LambdaAliasStore aliases;
    private final LambdaConcurrencyLimiter concurrencyLimiter;
    private final StorageBackend<String, Configuration> storage;
    private final Clock clock;
    private final int maxPerFunction;
    private final int maxTotal;
    /** How many environments start per function whatever number its configurations ask for; {@link #UNLIMITED} for all. */
    private final int maxEnvironments;
    /** Where the environments start behind all other launches, and nobody waits for them; null where they start at once. */
    private final BackgroundLaunches background;
    private final boolean ephemeral;
    private final long drainTimeoutNanos;
    private final DeadlineWaits waits;
    /** Finds a call to serve with an environment that has none. */
    private volatile WaitingCalls waitingCalls = (functionName, environmentKey, qualifier) -> null;
    /** Makes room for the function named here when a full limit has refused its launch; false when it cannot. */
    private volatile BiPredicate<RuntimeException, String> room = (refusal, functionName) -> false;
    private final Map<String, Allocation> allocations = new HashMap<>();
    private final SignedMarkers listMarkers = new SignedMarkers();
    private final Map<ContainerHandle, Allocation> leases = new HashMap<>();
    private final Map<ContainerHandle, Configuration> owned = new HashMap<>();
    private final Set<Allocation> launchingAllocations = new HashSet<>();
    private final Set<ContainerHandle> pendingTeardown = new HashSet<>();
    private final Map<ContainerHandle, CountDownLatch> stopping = new HashMap<>();
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler;
    private final KeyedWorkQueue<String> reconciliation = new KeyedWorkQueue<>(
            "lambda-capacity-work", 1, 1, ignored -> reconcileSafely());
    /** A teardown is announced ({@link #beginTeardown}): nothing new is launched, and what runs keeps serving. */
    private boolean draining;
    private boolean stopped;
    private int activeLaunches;
    private long shutdownDeadlineNanos;

    @RegisterForReflection
    public record Configuration(String account, String region, String name, String functionArn,
                                String qualifier, String version, String revision,
                                int requested, String lastModified) {
        String key() {
            return functionArn + ":" + qualifier;
        }
    }

    public record Status(int requested, int allocated, int available, String status,
                         String reason, String lastModified) {}

    public record ListedConfiguration(String functionArn, Status status) {}

    /** The calls that found every environment of their version or alias busy, and are starting one on demand. */
    interface WaitingCalls {
        /** Takes one of them, for the caller to complete with an environment; null when none waits. */
        CompletableFuture<ContainerHandle> take(String functionName, String environmentKey, String qualifier);
    }

    private static final class Allocation {
        /** Replaced by one that differs in its number at most: what another version or revision asks for is another allocation. */
        Configuration configuration;
        final Set<ContainerHandle> handles = new HashSet<>();
        final ArrayDeque<ContainerHandle> idle = new ArrayDeque<>();
        int launching;
        /** One failed in the background, where nobody learns of it but the log: no more start. */
        boolean givenUp;
        String status = "IN_PROGRESS";
        String reason;

        Allocation(Configuration configuration) {
            this.configuration = configuration;
        }
    }

    private static final class TargetUnavailableException extends RuntimeException {
        TargetUnavailableException() {
            super("The configured function version or alias is no longer available");
        }
    }

    /**
     * Provisioned environments are not bounded by {@code warm-pool-max-total}, which bounds idle warm
     * containers: as on AWS, their ceilings are the function's reserved concurrency and the region's
     * concurrency, plus {@code warm-pool-max-per-function} locally.
     */
    @Inject
    public ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                                     LambdaAliasStore aliases, StorageFactory storageFactory,
                                     EmulatorConfig config, Clock clock, LambdaConcurrencyLimiter concurrencyLimiter,
                                     BackgroundLaunches backgroundLaunches) {
        this(launcher, functions, aliases, storageFactory.create("lambda",
                        "lambda-provisioned-concurrency.json", new TypeReference<>() {}),
                clock, WarmPool.resolveMaxPerFunction(config), 0,
                config.services().lambda().ephemeral(), WarmPool.resolveDrainTimeout(config), concurrencyLimiter,
                singleScheduler(), DeadlineWaits.SYSTEM, resolveMaxEnvironments(config),
                config.services().lambda().provisionedConcurrencyInBackground() ? backgroundLaunches : null);
    }

    static int resolveMaxEnvironments(EmulatorConfig config) {
        int configured = config.services().lambda().maxProvisionedEnvironments().orElse(UNLIMITED);
        if (configured < 0) {
            LOG.warnv("Ignoring floci.services.lambda.max-provisioned-environments {0}: must be at least 0", configured);
            return UNLIMITED;
        }
        return configured;
    }

    private static ScheduledExecutorService singleScheduler() {
        return Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("lambda-provisioned-concurrency").factory());
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageFactory storageFactory,
                              EmulatorConfig config, Clock clock) {
        this(launcher, functions, aliases, storageFactory, config, clock, new LambdaConcurrencyLimiter(), null);
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds) {
        this(launcher, functions, aliases, storage, clock, maxPerFunction, maxTotal, ephemeral,
                drainSeconds, new LambdaConcurrencyLimiter());
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds,
                              LambdaConcurrencyLimiter concurrencyLimiter) {
        this(launcher, functions, aliases, storage, clock, maxPerFunction, maxTotal, ephemeral,
                drainSeconds, concurrencyLimiter, singleScheduler());
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds,
                              ScheduledExecutorService scheduler) {
        this(launcher, functions, aliases, storage, clock, maxPerFunction, maxTotal, ephemeral,
                drainSeconds, new LambdaConcurrencyLimiter(), scheduler);
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds,
                              LambdaConcurrencyLimiter concurrencyLimiter, ScheduledExecutorService scheduler) {
        this(launcher, functions, aliases, storage, clock, maxPerFunction, maxTotal, ephemeral,
                drainSeconds, concurrencyLimiter, scheduler, DeadlineWaits.SYSTEM);
    }

    /**
     * @param waits the time source of every drain deadline, including the one
     *              {@link #stopManagedContainers(long)} is handed, and the bounded waits that honor it
     */
    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds,
                              LambdaConcurrencyLimiter concurrencyLimiter, ScheduledExecutorService scheduler,
                              DeadlineWaits waits) {
        this(launcher, functions, aliases, storage, clock, maxPerFunction, maxTotal, ephemeral,
                drainSeconds, concurrencyLimiter, scheduler, waits, UNLIMITED, null);
    }

    ProvisionedConcurrencyPool(LambdaRuntimeLauncher launcher, LambdaFunctionStore functions,
                              LambdaAliasStore aliases, StorageBackend<String, Configuration> storage,
                              Clock clock, int maxPerFunction, int maxTotal, boolean ephemeral, int drainSeconds,
                              LambdaConcurrencyLimiter concurrencyLimiter, ScheduledExecutorService scheduler,
                              DeadlineWaits waits, int maxEnvironments, BackgroundLaunches background) {
        this.launcher = launcher;
        this.functions = functions;
        this.aliases = aliases;
        this.concurrencyLimiter = concurrencyLimiter;
        this.storage = storage;
        this.clock = clock;
        this.maxPerFunction = maxPerFunction;
        this.maxTotal = maxTotal;
        this.maxEnvironments = maxEnvironments;
        this.background = background;
        this.ephemeral = ephemeral;
        this.drainTimeoutNanos = TimeUnit.SECONDS.toNanos(drainSeconds);
        this.scheduler = scheduler;
        this.waits = waits;
    }

    @PostConstruct
    void start() {
        synchronized (lock) {
            for (Configuration configuration : valuesInEveryAccount(storage, key -> true)) {
                allocations.put(configuration.key(), allocate(configuration));
                concurrencyLimiter.setProvisioned(configuration.functionArn(),
                        configuration.qualifier(), configuration.requested());
            }
        }
        scheduler.scheduleWithFixedDelay(this::requestReconciliation, 0, 10, TimeUnit.SECONDS);
    }

    private Allocation allocate(Configuration configuration) {
        Allocation allocation = new Allocation(configuration);
        if (background != null || maxEnvironments == 0) {
            allocation.status = "READY";
        }
        return allocation;
    }

    /** Local transitions wake one serial reconciler; periodic repair covers missed external changes. */
    void requestReconciliation() {
        reconciliation.submit("capacity");
    }

    public Status put(String region, String name, String qualifier, int count, String account) {
        if (count < 1) {
            throw invalidCount(count);
        }
        if ("$LATEST".equals(qualifier)) {
            throw invalid("Provisioned Concurrency Configs cannot be applied to unpublished function versions.");
        }
        Configuration target = resolve(region, name, qualifier, account, count);
        synchronized (functions.lockForConcurrencyOp(target.functionArn())) {
            return put(resolve(region, name, qualifier, account, count));
        }
    }

    private Status put(Configuration target) {
        int count = target.requested();
        if (ephemeral || !launcher.supportsProvisionedConcurrency()) {
            throw invalid("Provisioned concurrency requires the non-ephemeral Docker Lambda executor");
        }
        LambdaFunction fn = currentFunction(target);
        validateSupportedTarget(fn);
        List<ContainerHandle> retired = List.of();
        Status result;
        synchronized (lock) {
            if (stopped || draining) {
                throw new AwsException("ResourceConflictException", "Lambda executor is stopping", 409);
            }
            if (background == null && hasPendingTeardown(target)) {
                throw new ProvisionedAllocationRetiringException();
            }
            Allocation previous = allocations.get(target.key());
            long otherFunction = 0;
            long otherTotal = 0;
            boolean versionConflict = false;
            for (Allocation entry : allocations.values()) {
                if (entry == previous) {
                    continue;
                }
                otherTotal += entry.configuration.requested();
                if (target.functionArn().equals(entry.configuration.functionArn())) {
                    versionConflict |= target.version().equals(pointedVersion(entry.configuration));
                    otherFunction += entry.configuration.requested();
                }
            }
            LambdaFunction latest = functions.getForAccount(target.account(), target.region(), target.name()).orElseThrow(
                    () -> missing("Function no longer exists"));
            Integer reserved = latest.getReservedConcurrentExecutions();
            if (reserved != null && otherFunction + count > reserved) {
                throw invalid("Requested Provisioned Concurrency should not be greater than "
                        + "the reservedConcurrentExecution for function");
            }
            if (versionConflict) {
                throw new AwsException("ResourceConflictException",
                        target.qualifier().equals(target.version())
                                ? "Version is pointed by a Provisioned Concurrency alias"
                                : "Alias can't be used for Provisioned Concurrency configuration "
                                        + "on an already Provisioned version", 409);
            }
            if (previous != null && sameTarget(previous.configuration, target)
                    && previous.configuration.requested() == count && !"FAILED".equals(previous.status)) {
                return status(previous);
            }
            Integer previousCount = concurrencyLimiter.validateAndSetProvisioned(
                    target.functionArn(), target.qualifier(), count);
            try {
                // In the background as many start as there is room for.
                if (background == null && (Math.min(otherFunction + count, maxEnvironments) > maxPerFunction
                        || (maxTotal > 0 && otherTotal + count > maxTotal))) {
                    throw invalid("Requested provisioned concurrency exceeds the configured local warm-pool capacity");
                }
                putInAccount(storage, target.account(), target.key(), target);
            } catch (RuntimeException failure) {
                concurrencyLimiter.rollbackProvisionedIfExpected(
                        target.functionArn(), target.qualifier(), count, previousCount);
                throw failure;
            }
            if (previous != null && sameTarget(previous.configuration, target) && !"FAILED".equals(previous.status)) {
                retired = resize(previous, target);
                result = status(previous);
            } else {
                Allocation next = allocate(target);
                allocations.put(target.key(), next);
                if (previous != null) {
                    retired = retire(previous);
                }
                result = status(next);
            }
        }
        stop(retired);
        reconcile();
        return result;
    }

    public Status get(String region, String name, String qualifier, String account) {
        Target target = resolveTarget(region, name, qualifier, account);
        reconcile();
        synchronized (lock) {
            Allocation allocation = allocations.get(target.key());
            if (allocation == null) {
                throw new AwsException("ProvisionedConcurrencyConfigNotFoundException",
                        "No Provisioned Concurrency Config found for this function", 404);
            }
            return status(allocation);
        }
    }

    public PaginatedResult<ListedConfiguration> list(String region, String name, String account,
                                                    String maxItems, String marker) {
        Integer limit = LambdaPagination.requireMaxItems(maxItems, 50);
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithRegion(region, name, null);
        String owner = ref.account() == null ? account : ref.account();
        String functionArn = AwsArnUtils.Arn.of("lambda", region, owner, LambdaResourceType.FUNCTION.prefix() + ref.name()).toString();
        functions.getForAccount(owner, region, ref.name())
                .orElseThrow(() -> missing("Function not found: " + functionArn));
        reconcile();
        List<ListedConfiguration> entries;
        synchronized (lock) {
            entries = allocations.values().stream()
                    .filter(allocation -> functionArn.equals(allocation.configuration.functionArn()))
                    .map(allocation -> new ListedConfiguration(allocation.configuration.key(), status(allocation)))
                    .toList();
        }
        return LambdaPagination.paginate(entries, ListedConfiguration::functionArn, limit, 50, marker,
                listMarkers, functionArn + "\n");
    }

    public void delete(String region, String name, String qualifier, String account) {
        Target target = resolveTarget(region, name, qualifier, account);
        synchronized (functions.lockForConcurrencyOp(target.functionArn())) {
            resolveTarget(region, name, qualifier, account);
            deleteMatching(target.functionArn(), qualifier);
        }
    }

    /** How much the version or alias has configured, 0 for none. */
    int configured(LambdaFunction fn, String qualifier) {
        synchronized (lock) {
            Allocation allocation = qualifier == null ? null : allocations.get(baseArn(fn) + ":" + qualifier);
            return allocation == null ? 0 : allocation.configuration.requested();
        }
    }

    /** Returns null when the matching allocation has no idle capacity: on-demand execution may spill over. */
    ContainerHandle acquire(LambdaFunction fn, String qualifier) {
        if (qualifier == null) {
            return null;
        }
        String baseArn = baseArn(fn);
        List<ContainerHandle> discarded = new ArrayList<>();
        ContainerHandle selected = null;
        synchronized (lock) {
            Allocation allocation = allocations.get(baseArn + ":" + qualifier);
            if (allocation == null || !allocation.configuration.version().equals(fn.getVersion())) {
                return null;
            }
            try {
                currentFunction(allocation.configuration);
            } catch (TargetUnavailableException changed) {
                return null;
            }
            while (!allocation.idle.isEmpty()) {
                ContainerHandle candidate = allocation.idle.removeFirst();
                if (healthy(candidate) && current(allocation)) {
                    selected = candidate;
                    leases.put(candidate, allocation);
                    candidate.setState(ContainerState.BUSY);
                    break;
                }
                allocation.handles.remove(candidate);
                pendingTeardown.add(candidate);
                discarded.add(candidate);
            }
        }
        stop(discarded);
        if (!discarded.isEmpty()) {
            requestReconciliation();
        }
        return selected;
    }

    void setWaitingCalls(WaitingCalls waitingCalls) {
        this.waitingCalls = waitingCalls;
    }

    void setRoom(BiPredicate<RuntimeException, String> room) {
        this.room = room;
    }

    /** Where launches that nobody waits for go behind all others; null where they start at once. */
    BackgroundLaunches background() {
        return background;
    }

    /** Gives an environment to a call that waits, or makes it idle. Returns the call, for the caller to complete without the lock. */
    private CompletableFuture<ContainerHandle> handOn(ContainerHandle handle, Allocation allocation) {
        Configuration target = allocation.configuration;
        CompletableFuture<ContainerHandle> waiting = waitingCalls.take(target.name(),
                target.functionArn() + ":" + target.version(), target.qualifier());
        if (waiting == null) {
            handle.setState(ContainerState.WARM);
            allocation.idle.addLast(handle);
        } else {
            handle.setState(ContainerState.BUSY);
            leases.put(handle, allocation);
        }
        return waiting;
    }

    boolean release(ContainerHandle handle, boolean failed) {
        CompletableFuture<ContainerHandle> waiting = null;
        boolean retire;
        synchronized (lock) {
            Allocation allocation = leases.remove(handle);
            if (allocation == null) {
                return false;
            }
            retire = failed || !current(allocation) || !healthy(handle) || isFull(allocation);
            if (retire) {
                allocation.handles.remove(handle);
                // A reset may already have stopped and forgotten this environment while it was leased.
                if (owned.containsKey(handle)) {
                    pendingTeardown.add(handle);
                }
            } else {
                waiting = handOn(handle, allocation);
            }
        }
        if (waiting != null) {
            waiting.complete(handle);
        }
        if (retire) {
            boolean shutdownDrain;
            long deadline;
            synchronized (lock) {
                shutdownDrain = stopped;
                long now = waits.nanoTime();
                deadline = stopped && shutdownDeadlineNanos > now
                        ? shutdownDeadlineNanos : now + drainTimeoutNanos;
            }
            stop(List.of(handle), shutdownDrain, deadline);
            requestReconciliation();
        }
        return true;
    }

    void deleteFunction(LambdaFunction fn) {
        deleteMatching(baseArn(fn), null);
    }

    /**
     * Stops every provisioned environment of the account, also one that still runs a call, and starts none again. One
     * that is starting is stopped once it has, so the purge fails until then, as it does while one cannot be removed.
     */
    @Override
    public void purgeAccount(String accountId) {
        List<ContainerHandle> retired;
        synchronized (lock) {
            for (Allocation allocation : new ArrayList<>(allocations.values())) {
                Configuration value = allocation.configuration;
                if (accountId.equals(value.account())) {
                    allocations.remove(value.key());
                    concurrencyLimiter.clearProvisioned(value.functionArn(), value.qualifier());
                    retire(allocation);
                }
            }
            retired = owned.entrySet().stream().filter(entry -> accountId.equals(entry.getValue().account()))
                    .map(Map.Entry::getKey).toList();
        }
        stop(retired);
        synchronized (lock) {
            if (owned.values().stream().anyMatch(value -> accountId.equals(value.account()))
                    || launchingAllocations.stream()
                            .anyMatch(value -> accountId.equals(value.configuration.account()))) {
                throw new IllegalStateException("Provisioned Lambda environments of account " + accountId
                        + " are still there");
            }
        }
    }

    /** Whether the function has environments here, or some are starting: also those a deletion left to their calls. */
    boolean hasEnvironments(LambdaFunction fn) {
        String functionArn = baseArn(fn);
        synchronized (lock) {
            return owned.values().stream().anyMatch(value -> value.functionArn().equals(functionArn))
                    || launchingAllocations.stream()
                            .anyMatch(value -> value.configuration.functionArn().equals(functionArn));
        }
    }

    void deleteQualifier(LambdaFunction fn, String qualifier) {
        deleteMatching(baseArn(fn), qualifier);
    }

    void validateReservation(LambdaFunction fn, Integer reserved) {
        if (reserved == null) {
            return;
        }
        synchronized (lock) {
            long requested = allocations.values().stream()
                    .filter(entry -> entry.configuration.functionArn().equals(baseArn(fn)))
                    .mapToLong(entry -> entry.configuration.requested()).sum();
            if (requested > reserved) {
                throw invalid("Reserved concurrency cannot be lower than provisioned concurrency");
            }
        }
    }

    private void deleteMatching(String functionArn, String qualifier) {
        List<ContainerHandle> retired = new ArrayList<>();
        synchronized (lock) {
            for (Allocation entry : new ArrayList<>(allocations.values())) {
                Configuration value = entry.configuration;
                if (value.functionArn().equals(functionArn)
                        && (qualifier == null || qualifier.equals(value.qualifier()))) {
                    deleteInAccount(storage, value.account(), value.key());
                    allocations.remove(value.key());
                    concurrencyLimiter.clearProvisioned(value.functionArn(), value.qualifier());
                    retired.addAll(retire(entry));
                }
            }
            for (ContainerHandle handle : pendingTeardown) {
                Configuration value = owned.get(handle);
                if (value.functionArn().equals(functionArn)
                        && (qualifier == null || qualifier.equals(value.qualifier()))) {
                    retired.add(handle);
                }
            }
        }
        stop(retired);
    }

    private boolean hasPendingTeardown(Configuration configuration) {
        return pendingTeardown.stream().anyMatch(handle ->
                configuration.key().equals(owned.get(handle).key()));
    }

    void reconcileSafely() {
        List<ContainerHandle> retry;
        synchronized (lock) {
            if (stopped || draining) {
                return;
            }
            retry = new ArrayList<>(pendingTeardown);
        }
        stop(retry);
        reconcile();
    }

    void reconcile() {
        List<ContainerHandle> retired = new ArrayList<>();
        synchronized (lock) {
            if (stopped || draining) {
                return;
            }
            for (Allocation previous : new ArrayList<>(allocations.values())) {
                Allocation allocation;
                try {
                    allocation = refreshAlias(previous, retired);
                } catch (RuntimeException failure) {
                    LOG.warnv(failure, "Could not refresh provisioned Lambda alias allocation {0}",
                            previous.configuration.key());
                    continue;
                }
                if ("FAILED".equals(allocation.status)) {
                    continue;
                }
                LambdaFunction fn;
                try {
                    fn = currentFunction(allocation.configuration);
                } catch (TargetUnavailableException failure) {
                    allocation.status = "FAILED";
                    allocation.reason = "The configured function version or alias is no longer available";
                    retired.addAll(retire(allocation));
                    continue;
                }
                for (ContainerHandle handle : new ArrayList<>(allocation.idle)) {
                    if (!healthy(handle)) {
                        allocation.idle.remove(handle);
                        allocation.handles.remove(handle);
                        pendingTeardown.add(handle);
                        retired.add(handle);
                    }
                }
                if (hasPendingTeardown(allocation.configuration)) {
                    continue;
                }
                int missing = allocation.configuration.requested()
                        - allocation.handles.size() - allocation.launching;
                missing = allocation.givenUp ? 0 : Math.min(missing, availableCapacity(allocation.configuration));
                if (maxEnvironments != UNLIMITED) {
                    // One that the limit leaves no environment has no initialization that would make it READY.
                    readyWhenComplete(allocation);
                }
                if (missing > 0) {
                    if (!staysReady()) {
                        allocation.status = "IN_PROGRESS";
                    }
                    for (int i = 0; i < missing; i++) {
                        allocation.launching++;
                        launchingAllocations.add(allocation);
                        activeLaunches++;
                        try {
                            if (background == null) {
                                workers.execute(() -> initialize(allocation, fn));
                            } else {
                                background.submit(() -> initialize(allocation, fn), () -> isOutdated(allocation),
                                        () -> dropLaunch(allocation));
                            }
                        } catch (RejectedExecutionException failure) {
                            finishedLaunching(allocation);
                            activeLaunches--;
                            throw failure;
                        }
                    }
                }
            }
        }
        stop(retired);
    }

    private String pointedVersion(Configuration configuration) {
        if (isPublishedVersion(configuration.qualifier())) {
            return configuration.version();
        }
        return aliases.getForAccount(configuration.account(), configuration.region(),
                configuration.name(), configuration.qualifier())
                .map(LambdaAlias::getFunctionVersion).orElse(null);
    }

    private Allocation refreshAlias(Allocation previous, List<ContainerHandle> retired) {
        Configuration value = previous.configuration;
        if (isPublishedVersion(value.qualifier())) {
            return previous;
        }
        LambdaAlias alias = aliases.getForAccount(value.account(), value.region(), value.name(), value.qualifier())
                .orElse(null);
        if (alias == null || Objects.equals(value.version(), alias.getFunctionVersion())
                || (alias.getRoutingConfig() != null && !alias.getRoutingConfig().isEmpty())
                || alias.getFunctionVersion() == null || !isPublishedVersion(alias.getFunctionVersion())) {
            return previous;
        }
        if (functions.getForAccount(value.account(), value.region(), value.name()).isEmpty()) {
            return previous;
        }
        LambdaFunction fn = functions.getForAccount(value.account(), value.region(), value.name(),
                alias.getFunctionVersion()).orElse(null);
        if (fn == null) {
            return previous;
        }
        validateSupportedTarget(fn);
        Configuration target = new Configuration(value.account(), value.region(), value.name(),
                value.functionArn(), value.qualifier(), fn.getVersion(), fn.getRevisionId(), value.requested(),
                LAST_MODIFIED.format(Instant.ofEpochMilli(clock.millis())));
        putInAccount(storage, target.account(), target.key(), target);
        Allocation next = allocate(target);
        allocations.put(target.key(), next);
        retired.addAll(retire(previous));
        return next;
    }

    void validateAliasUpdate(LambdaFunction fn, String qualifier, String version) {
        synchronized (lock) {
            String functionArn = baseArn(fn);
            if (!allocations.containsKey(functionArn + ":" + qualifier)) {
                return;
            }
            if ("$LATEST".equals(version)) {
                throw invalid("Provisioned Concurrency Configs cannot be applied to unpublished function versions.");
            }
            if (version != null && isPublishedVersion(version)) {
                AwsArnUtils.Arn arn = AwsArnUtils.parse(functionArn);
                functions.getForAccount(arn.accountId(), arn.region(), fn.getFunctionName(), version)
                        .ifPresent(ProvisionedConcurrencyPool::validateSupportedTarget);
            }
            if (version != null && isPublishedVersion(version) && allocations.values().stream()
                    .anyMatch(entry -> functionArn.equals(entry.configuration.functionArn())
                            && !qualifier.equals(entry.configuration.qualifier())
                            && version.equals(pointedVersion(entry.configuration)))) {
                throw new AwsException("ResourceConflictException",
                        "Alias can't be used for Provisioned Concurrency configuration on an already Provisioned version", 409);
            }
        }
    }

    private static void validateSupportedTarget(LambdaFunction fn) {
        LambdaTenancy.requireNoTenants(fn, "Provisioned concurrency");
        if ("PublishedVersions".equals(fn.getSnapStartApplyOn())) {
            throw new AwsException("ResourceConflictException", "The operation cannot be performed at this time. "
                    + "Provisioned Concurrency is not supported for SnapStart enabled functions", 409);
        }
        if (fn.isHotReload() || fn.isDurable()) {
            throw invalid("Provisioned concurrency is not supported for hot-reload or durable functions");
        }
    }

    private int availableCapacity(Configuration configuration) {
        long available = Math.min(maxPerFunction, maxEnvironments) - environments(configuration.functionArn());
        if (maxTotal > 0) {
            long launching = launchingAllocations.stream().mapToLong(value -> value.launching).sum();
            available = Math.min(available, maxTotal - owned.size() - launching);
        }
        return (int) Math.max(0, available);
    }

    /** Whether a configuration that is READY answers the number asked for, however many environments stand behind it. */
    private boolean staysReady() {
        return background != null || maxEnvironments != UNLIMITED;
    }

    /** How many environments the function has here, those included that are starting or not stopped yet. */
    private long environments(String functionArn) {
        return owned.values().stream().filter(value -> value.functionArn().equals(functionArn)).count()
                + launchingAllocations.stream()
                        .filter(value -> value.configuration.functionArn().equals(functionArn))
                        .mapToLong(value -> value.launching).sum();
    }

    /**
     * READY once a call can take all environments that the allocation gets: the requested ones, or those the limit
     * leaves it. One that is initialized while its worker has yet to admit it does not count: a call right after
     * READY would start an environment of its own.
     */
    private void readyWhenComplete(Allocation allocation) {
        long healthy = allocation.handles.stream().filter(this::healthy)
                .filter(handle -> allocation.idle.contains(handle) || leases.get(handle) == allocation)
                .count();
        if (healthy >= allocation.configuration.requested()
                || (allocation.launching == 0 && healthy == allocation.handles.size()
                        && environments(allocation.configuration.functionArn()) >= maxEnvironments)) {
            allocation.status = "READY";
        }
    }

    /**
     * Gives the allocation another number, as a scaling policy does under load: the environments it has stay, and further
     * ones start with the next reconciliation. Returns the idle ones that are too many. Those in use go once their calls end.
     */
    private List<ContainerHandle> resize(Allocation allocation, Configuration target) {
        allocation.configuration = target;
        allocation.givenUp = false;
        List<ContainerHandle> surplus = new ArrayList<>();
        while (!allocation.idle.isEmpty() && initialized(allocation) > target.requested()) {
            surplus.add(allocation.idle.removeFirst());
        }
        surplus.forEach(allocation.handles::remove);
        pendingTeardown.addAll(surplus);
        if (!staysReady()) {
            allocation.status = "IN_PROGRESS";
        }
        readyWhenComplete(allocation);
        return surplus;
    }

    /** Whether the allocation needs no further environment, as its number was lowered while some were starting or in use. */
    private boolean isFull(Allocation allocation) {
        return initialized(allocation) >= allocation.configuration.requested();
    }

    /** How many environments of the allocation calls can use, or do. */
    private long initialized(Allocation allocation) {
        return allocation.idle.size() + leases.values().stream().filter(leased -> leased == allocation).count();
    }

    private void finishedLaunching(Allocation allocation) {
        allocation.launching--;
        if (allocation.launching == 0) {
            launchingAllocations.remove(allocation);
        }
    }

    /** Launch attempts for one environment: a Docker hiccup that fails one is cured by another, not by failing all. */
    private static final int LAUNCH_ATTEMPTS = 3;

    /**
     * Launches one execution environment, again, after a short pause, while the launcher fails for a reason another
     * attempt can cure (a Docker server error, a conflict, a timeout), so one environment's hiccup neither fails the
     * allocation nor disturbs the others, which are launched on their own. A failed launch whose container could not
     * be removed ({@link RetainedLaunchException}) is never retried: that container is still there, and another
     * attempt would start a duplicate environment beside it.
     */
    /** How many times one environment is launched again after its runtime exits at once. */
    static final int MAX_EARLY_EXIT_RELAUNCHES = 2;
    /** An exit this soon after the environment started is a failed start, not a function that ran and crashed. */
    static final long EARLY_EXIT_WINDOW_MS = 15_000;

    /**
     * Whether {@code failure} is the runtime of an environment ending within {@link #EARLY_EXIT_WINDOW_MS} of its
     * start. A function whose init code crashes does that on every attempt and fails after the relaunches; one that
     * runs longer first, or fails for any other reason, fails at once.
     */
    private boolean exitedEarly(ExecutionException failure, long launchedAtMs) {
        Throwable cause = failure.getCause();
        return cause != null && cause.getMessage() != null && cause.getMessage().startsWith("Lambda runtime exited:")
                && clock.millis() - launchedAtMs <= EARLY_EXIT_WINDOW_MS;
    }

    private ContainerHandle launchProvisionedEnvironment(LambdaFunction fn) {
        for (int attempt = 1; ; attempt++) {
            try {
                return launchWithinLimits(fn);
            } catch (RuntimeException failure) {
                if (attempt >= LAUNCH_ATTEMPTS || failure instanceof RetainedLaunchException
                        || !TransientDockerFailure.in(failure)) {
                    throw failure;
                }
                LOG.warnv("Retrying a provisioned Lambda environment launch (attempt {0}) after: {1}", attempt + 1,
                        failure.toString());
                try {
                    Thread.sleep(250L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
    }

    private ContainerHandle launchWithinLimits(LambdaFunction fn) {
        while (true) {
            try {
                return launcher.launchProvisioned(fn);
            } catch (RuntimeException failure) {
                if (failure instanceof RetainedLaunchException || !room.test(failure, fn.getFunctionName())) {
                    throw failure;
                }
            }
        }
    }

    /** Whether a queued launch may still start; one a teardown overtook leaves the queue without a container. */
    private boolean admitLaunch(Allocation allocation) {
        synchronized (lock) {
            if (stopped || draining) {
                finishedLaunching(allocation);
                return false;
            }
            return true;
        }
    }

    private void dropLaunch(Allocation allocation) {
        synchronized (lock) {
            finishedLaunching(allocation);
            activeLaunches--;
            lock.notifyAll();
        }
    }

    private boolean isOutdated(Allocation allocation) {
        synchronized (lock) {
            return draining || !current(allocation);
        }
    }

    private void initialize(Allocation allocation, LambdaFunction fn) {
        ContainerHandle handle = null;
        boolean retained = false;
        List<ContainerHandle> retired = List.of();
        try {
            int relaunches = 0;
            while (true) {
                if (!admitLaunch(allocation)) {
                    return;
                }
                handle = launchProvisionedEnvironment(fn);
                long launchedAtMs = clock.millis();
                synchronized (lock) {
                    owned.put(handle, allocation.configuration);
                    finishedLaunching(allocation);
                    if (!current(allocation)) {
                        return;
                    }
                    allocation.handles.add(handle);
                }
                long timeoutMs = Math.max(130, fn.getTimeout()) * 1000L;
                handle.getRuntimeApiServer().onRuntimeFailure(this::requestReconciliation);
                try {
                    handle.getRuntimeApiServer().awaitInitialization(timeoutMs);
                    break;
                } catch (ExecutionException failure) {
                    if (relaunches >= MAX_EARLY_EXIT_RELAUNCHES || !exitedEarly(failure, launchedAtMs)) {
                        throw failure;
                    }
                    relaunches++;
                    ContainerHandle exited = handle;
                    synchronized (lock) {
                        allocation.handles.remove(exited);
                        allocation.idle.remove(exited);
                        if (!current(allocation)) {
                            throw failure;
                        }
                        // The replacement is one more launch of this allocation, as reconcile counts them.
                        allocation.launching++;
                        launchingAllocations.add(allocation);
                    }
                    handle = null;
                    LOG.warnv("The runtime of a provisioned Lambda environment for {0} exited {1} ms after it started"
                            + " ({2}); launching it again, relaunch {3} of {4}", fn.getFunctionName(),
                            clock.millis() - launchedAtMs, failure.getCause().getMessage(), relaunches,
                            MAX_EARLY_EXIT_RELAUNCHES);
                    stop(List.of(exited));
                }
            }
            CompletableFuture<ContainerHandle> waiting = null;
            synchronized (lock) {
                currentFunction(allocation.configuration);
                if (current(allocation) && healthy(handle)) {
                    retained = !isFull(allocation);
                    if (retained) {
                        waiting = handOn(handle, allocation);
                    }
                    readyWhenComplete(allocation);
                }
            }
            if (waiting != null) {
                waiting.complete(handle);
            }
        } catch (Exception failure) {
            synchronized (lock) {
                if (handle == null) {
                    finishedLaunching(allocation);
                }
                if (background != null) {
                    allocation.givenUp = true;
                } else if (current(allocation)) {
                    allocation.status = "FAILED";
                    EnvironmentKeyRefusedException keyRefused = EnvironmentKeyRefusedException.findIn(failure);
                    Throwable failed = keyRefused != null ? keyRefused : failure;
                    allocation.reason = "Execution environment initialization failed: "
                            + (keyRefused != null ? keyRefused.getErrorCode() : failure.getClass().getSimpleName())
                            + (failed.getMessage() == null ? "" : ": " + failed.getMessage());
                    retired = retire(allocation);
                }
            }
            if (background != null) {
                LOG.warnv("Calls of {0} start environments of their own, as a provisioned one could not start in the"
                        + " background: {1}", allocation.configuration.key(), failure.toString());
            } else {
                LOG.warnv(failure, "Provisioned Lambda initialization failed");
            }
            if (failure instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
        } finally {
            Set<ContainerHandle> toStop = new HashSet<>(retired);
            if (!retained && handle != null) {
                synchronized (lock) {
                    allocation.handles.remove(handle);
                    allocation.idle.remove(handle);
                }
                toStop.add(handle);
            }
            boolean shutdownDrain;
            long deadline;
            synchronized (lock) {
                shutdownDrain = stopped;
                long now = waits.nanoTime();
                deadline = stopped && shutdownDeadlineNanos > now
                        ? shutdownDeadlineNanos : now + drainTimeoutNanos;
            }
            try {
                stop(new ArrayList<>(toStop), shutdownDrain, deadline);
            } finally {
                synchronized (lock) {
                    activeLaunches--;
                    lock.notifyAll();
                }
            }
        }
    }

    private Status status(Allocation allocation) {
        int healthy = (int) allocation.handles.stream().filter(this::healthy).count();
        int available = (int) allocation.idle.stream().filter(this::healthy).count();
        String state = allocation.status;
        int requested = allocation.configuration.requested();
        if ("READY".equals(state) && staysReady()) {
            // The number asked for, less the environments that serve a call.
            healthy = requested;
            available = requested - (int) leases.values().stream().filter(leased -> leased == allocation).count();
        } else if ("READY".equals(state) && healthy < requested) {
            state = "IN_PROGRESS";
        }
        // Those that are too many since the number was lowered don't count while they last.
        healthy = Math.min(healthy, requested);
        return new Status(requested, healthy, available, state,
                allocation.reason, allocation.configuration.lastModified());
    }

    private boolean healthy(ContainerHandle handle) {
        return handle.getState() != ContainerState.STOPPED
                && handle.getRuntimeApiServer().isInitialized();
    }

    private boolean current(Allocation allocation) {
        return !stopped && allocations.get(allocation.configuration.key()) == allocation
                && !"FAILED".equals(allocation.status);
    }

    private List<ContainerHandle> retire(Allocation allocation) {
        List<ContainerHandle> result = allocation.handles.stream()
                .filter(handle -> !leases.containsKey(handle)).toList();
        allocation.handles.clear();
        allocation.idle.clear();
        pendingTeardown.addAll(result);
        return result;
    }

    private void stop(List<ContainerHandle> handles) {
        stop(handles, false);
    }

    private void stop(List<ContainerHandle> handles, boolean shutdownDrain) {
        stop(handles, shutdownDrain, waits.nanoTime() + drainTimeoutNanos);
    }

    private void stop(List<ContainerHandle> handles, boolean shutdownDrain, long deadlineNanos) {
        handles = handles.stream().distinct().toList();
        synchronized (lock) {
            for (ContainerHandle handle : handles) {
                if (owned.containsKey(handle)) {
                    pendingTeardown.add(handle);
                    handle.setState(ContainerState.STOPPED);
                }
            }
            if (stopped && !shutdownDrain) {
                return;
            }
        }
        ContainerTeardowns.stopInParallel(handles, handle -> stop(handle, shutdownDrain, deadlineNanos),
                LOG, deadlineNanos, waits);
    }

    private void stop(ContainerHandle handle, boolean shutdownDrain, long deadlineNanos) {
        CountDownLatch completion;
        boolean alreadyStopping;
        synchronized (lock) {
            if (!owned.containsKey(handle) || (stopped && !shutdownDrain)) {
                return;
            }
            completion = stopping.get(handle);
            alreadyStopping = completion != null;
            if (!alreadyStopping) {
                completion = new CountDownLatch(1);
                stopping.put(handle, completion);
            }
        }
        if (alreadyStopping) {
            // An admitted retry owns this stop. Shutdown joins it within the same bounded
            // drain instead of returning while it runs, or issuing another Docker stop.
            if (shutdownDrain) {
                try {
                    waits.await(completion, Math.max(0, deadlineNanos - waits.nanoTime()));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return;
        }
        try {
            launcher.stop(handle);
            synchronized (lock) {
                pendingTeardown.remove(handle);
                owned.remove(handle);
            }
            requestReconciliation();
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "Could not stop provisioned Lambda environment {0}", handle.getContainerId());
        } finally {
            synchronized (lock) {
                stopping.remove(handle);
            }
            completion.countDown();
        }
    }

    private record Target(String account, String region, String name, String functionArn,
                          String qualifier, LambdaAlias alias) {
        String key() {
            return functionArn + ":" + qualifier;
        }

        String missingMessage() {
            return (alias == null ? "Function not found: " : "Cannot find alias arn: ") + key();
        }
    }

    private Configuration resolve(String region, String name, String qualifier, String account, int count) {
        Target target = resolveTarget(region, name, qualifier, account);
        LambdaAlias alias = target.alias();
        if (alias != null && alias.getRoutingConfig() != null && !alias.getRoutingConfig().isEmpty()) {
            throw invalid("Weighted aliases are not supported for provisioned concurrency");
        }
        String version = alias == null ? qualifier : alias.getFunctionVersion();
        if (version == null || !isPublishedVersion(version)) {
            throw invalid("Provisioned concurrency requires an immutable published version");
        }
        LambdaFunction fn = functions.getForAccount(target.account(), region, target.name(), version)
                .orElseThrow(() -> missing(target.missingMessage()));
        return new Configuration(target.account(), region, target.name(), target.functionArn(), qualifier,
                version, fn.getRevisionId(), count, LAST_MODIFIED.format(Instant.ofEpochMilli(clock.millis())));
    }

    private Target resolveTarget(String region, String name, String qualifier, String account) {
        if (qualifier == null || qualifier.isBlank() || qualifier.length() > 128) {
            throw invalid("Qualifier is required and must contain 1 to 128 characters");
        }
        if ("$LATEST".equals(qualifier)) {
            throw invalid("The function resource provided must be an alias or a published version.");
        }
        LambdaArnUtils.ResolvedFunctionRef ref = LambdaArnUtils.resolveWithRegion(region, name, qualifier);
        account = ref.account() != null ? ref.account() : account;
        boolean publishedVersion = isPublishedVersion(qualifier);
        String qualifiedArn = AwsArnUtils.Arn.of("lambda", region, account,
                LambdaResourceType.FUNCTION.prefix() + ref.name() + ":" + qualifier).toString();
        String notFoundMessage = (publishedVersion ? "Function not found: " : "Cannot find alias arn: ")
                + qualifiedArn;
        LambdaFunction latest = functions.getForAccount(account, region, ref.name())
                .orElseThrow(() -> missing(notFoundMessage));
        LambdaAlias alias = null;
        if (publishedVersion) {
            functions.getForAccount(account, region, ref.name(), qualifier)
                    .orElseThrow(() -> missing(notFoundMessage));
        } else {
            alias = aliases.getForAccount(account, region, ref.name(), qualifier)
                    .orElseThrow(() -> missing(notFoundMessage));
        }
        return new Target(account, region, ref.name(), baseArn(latest), qualifier, alias);
    }

    /** Published versions contain one or more ASCII digits; avoid compiling a regex per reconciliation. */
    static boolean isPublishedVersion(String value) {
        if (value == null || value.isEmpty()) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char digit = value.charAt(i);
            if (digit < '0' || digit > '9') {
                return false;
            }
        }
        return true;
    }

    private LambdaFunction currentFunction(Configuration configuration) {
        functions.getForAccount(configuration.account(), configuration.region(), configuration.name())
                .orElseThrow(TargetUnavailableException::new);
        if (!isPublishedVersion(configuration.qualifier())) {
            LambdaAlias alias = aliases.getForAccount(configuration.account(), configuration.region(),
                    configuration.name(), configuration.qualifier()).orElseThrow(TargetUnavailableException::new);
            if (!configuration.version().equals(alias.getFunctionVersion())
                    || (alias.getRoutingConfig() != null && !alias.getRoutingConfig().isEmpty())) {
                throw new TargetUnavailableException();
            }
        }
        LambdaFunction fn = functions.getForAccount(configuration.account(), configuration.region(),
                configuration.name(), configuration.version()).orElseThrow(TargetUnavailableException::new);
        if (!Objects.equals(configuration.revision(), fn.getRevisionId())) {
            throw new TargetUnavailableException();
        }
        return fn;
    }

    private static boolean sameTarget(Configuration first, Configuration second) {
        return first.key().equals(second.key()) && first.version().equals(second.version())
                && Objects.equals(first.revision(), second.revision());
    }

    private static String baseArn(LambdaFunction fn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        return new AwsArnUtils.Arn(arn.partition(), "lambda", arn.region(), arn.accountId(),
                LambdaResourceType.FUNCTION.prefix() + fn.getFunctionName()).toString();
    }

    @Override
    public void clear() {
        stopManagedContainers();
        synchronized (lock) {
            List<Configuration> configured = storage instanceof AccountAwareStorageBackend<Configuration> aware
                    ? aware.scanAllAccounts() : storage.scan(ignored -> true);
            storage.clear();
            configured.forEach(value -> concurrencyLimiter.clearProvisioned(value.functionArn(), value.qualifier()));
            stopped = false;
            draining = false;
        }
    }

    /** Launches nothing more; the environments already here serve until {@link #stopManagedContainers} stops them. */
    void beginTeardown() {
        synchronized (lock) {
            draining = true;
        }
    }

    public void stopManagedContainers() {
        stopManagedContainers(waits.nanoTime() + drainTimeoutNanos);
    }

    void stopManagedContainers(long deadlineNanos) {
        List<ContainerHandle> retired;
        synchronized (lock) {
            if (stopped) {
                return;
            }
            stopped = true;
            shutdownDeadlineNanos = deadlineNanos;
            allocations.values().forEach(this::retire);
            allocations.clear();
            retired = new ArrayList<>(owned.keySet());
        }
        stop(retired, true, deadlineNanos);
        synchronized (lock) {
            try {
                long remaining;
                while (activeLaunches > 0 && (remaining = deadlineNanos - waits.nanoTime()) > 0) {
                    waits.waitOn(lock, remaining);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            if (activeLaunches > 0) {
                LOG.warnv("Shutdown deadline reached with {0} provisioned Lambda launch(es) still pending",
                        activeLaunches);
            }
        }
        synchronized (lock) {
            if (!owned.isEmpty()) {
                LOG.warnv("Shutdown drain ended with {0} provisioned Lambda environment(s) still owned",
                        owned.size());
            }
        }
    }

    void shutdown() {
        stopManagedContainers();
        closeExecutors();
    }

    void closeExecutors() {
        scheduler.shutdownNow();
        reconciliation.close();
        workers.shutdownNow();
    }

    @Override
    public void afterReset() {
        synchronized (lock) {
            stopped = false;
            draining = false;
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }

    static AwsException invalidCount(Integer count) {
        String value = count == null ? "null" : "'" + count + "'";
        String constraint = count == null ? "Member must not be null"
                : "Member must have value greater than or equal to 1";
        return new AwsException("ValidationException", "1 validation error detected: Value "
                + value + " at 'provisionedConcurrentExecutions' failed to satisfy constraint: "
                + constraint, 400);
    }

    private static AwsException missing(String message) {
        return new AwsException("ResourceNotFoundException", message, 404);
    }
}
