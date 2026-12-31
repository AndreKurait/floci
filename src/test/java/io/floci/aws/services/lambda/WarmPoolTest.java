package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.DockerCapacityExceededException;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyCheckedLauncher;
import io.floci.aws.services.lambda.launcher.EnvironmentKeyRefusedException;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.runtime.RuntimeApiPortsExhaustedException;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@Timeout(60)
class WarmPoolTest {

    @Mock LambdaRuntimeLauncher containerLauncher;
    @Mock EmulatorConfig config;

    /** The drain timeout the deadline cases configure, in place of the default fifteen seconds. */
    private static final Duration DRAIN = Duration.ofSeconds(1);
    private static final Duration ONE_NANOSECOND = Duration.ofNanos(1);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-09-29T12:00:00Z"));
    private final TestTime time = TestTime.create();
    private final TimelineDeadlineWaits waits = new TimelineDeadlineWaits(time);

    private WarmPool buildPool() {
        return buildPool(Optional.empty(), 0);
    }

    private WarmPool buildPool(Optional<Integer> maxPerFunction, int maxTotal) {
        return buildPool(maxPerFunction, maxTotal, null, 15);
    }

    private WarmPool buildPool(Optional<Integer> maxPerFunction, int maxTotal,
                               ProvisionedConcurrencyPool provisioned, int drainSeconds) {
        stubConfig(maxPerFunction, maxTotal, drainSeconds);
        WarmPool pool = new WarmPool(containerLauncher, config, clock, provisioned);
        pool.evictions = Runnable::run;
        return pool;
    }

    /**
     * A pool with the {@link #DRAIN} timeout whose deadlines are read from {@link #time} and whose
     * bounded waits end only when the test advances it. A call that waits out a deadline must run
     * on another thread than the one advancing.
     */
    private WarmPool buildTimelinePool(ProvisionedConcurrencyPool provisioned) {
        stubConfig(Optional.empty(), 0, (int) DRAIN.toSeconds());
        return new WarmPool(containerLauncher, config, clock, provisioned, waits);
    }

    private void stubConfig(Optional<Integer> maxPerFunction, int maxTotal, int drainSeconds) {
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.ephemeral()).thenReturn(false);
        when(lambda.containerIdleTimeoutSeconds()).thenReturn(0);
        when(lambda.warmPoolMaxPerFunction()).thenReturn(maxPerFunction);
        when(lambda.warmPoolMaxTotal()).thenReturn(maxTotal);
        when(lambda.containerDrainTimeoutSeconds()).thenReturn(drainSeconds);
    }

    private static LambdaFunction function(String name) {
        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn(name);
        return fn;
    }

    /** LRU order is by the release timestamp, so consecutive releases must land on distinct ticks. */
    private void nextMillisecond() {
        clock.advance(Duration.ofMillis(1));
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void stopManagedContainersDrainsPool() {
        // Lifecycle-driven teardown replaces the old raw JVM shutdown hook: the pool
        // drains when EmulatorLifecycle.onStop invokes the ContainerTeardown contract.
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("drain-fn");
        ContainerHandle handle = new ContainerHandle("cid-drain", "drain-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);

        pool.release(pool.acquire(fn));
        pool.stopManagedContainers();
        verify(containerLauncher).stop(handle);

        // Idempotent: a second drain (e.g. the @PreDestroy fallback) is a no-op.
        pool.stopManagedContainers();
        verify(containerLauncher, times(1)).stop(handle);
        pool.shutdown();
    }

    @Test
    void anAnnouncedTeardownRefusesNewEnvironmentsUntilTheResetEnds() {
        WarmPool pool = buildPool();
        ContainerHandle busy = new ContainerHandle("busy", "fn", null, ContainerState.WARM);
        ContainerHandle afterReset = new ContainerHandle("after-reset", "fn", null, ContainerState.WARM);
        LambdaFunction fn = function("fn");
        when(containerLauncher.launch(any())).thenReturn(busy, afterReset);
        try {
            pool.init();
            assertSame(busy, pool.acquire(fn));

            pool.beginTeardown();

            assertEquals(409, assertThrows(AwsException.class, () -> pool.acquire(fn)).getHttpStatus());
            verify(containerLauncher, times(1)).launch(any());
            verify(containerLauncher, never()).stop(busy);
            pool.stopManagedContainers();
            verify(containerLauncher).stop(busy);
            pool.afterReset();
            assertSame(afterReset, pool.acquire(fn));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void failedRemovalRemainsOwnedAndRetriesWithoutRetiringCompletedHandlesTwice() {
        WarmPool pool = buildPool();
        pool.init();
        ContainerHandle handle = new ContainerHandle("cid-retry", "retry-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);
        pool.release(pool.acquire(function("retry-fn")));
        doThrow(new IllegalStateException("Docker removal failed")).doNothing().when(containerLauncher).stop(handle);

        pool.drainFunction("retry-fn");
        verify(containerLauncher, times(1)).stop(handle);
        pool.drainFunction("retry-fn");
        verify(containerLauncher, times(2)).stop(handle);
        pool.drainFunction("retry-fn");
        pool.release(handle);
        pool.shutdown();
        verify(containerLauncher, times(2)).stop(handle);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void shutdownStopsBusyHandlesAndResetAcceptsNewInvocations(boolean ephemeral) {
        WarmPool pool = buildPool();
        when(config.services().lambda().ephemeral()).thenReturn(ephemeral);
        ContainerHandle busy = new ContainerHandle("busy", "fn", null, ContainerState.WARM);
        ContainerHandle current = new ContainerHandle("current", "fn", null, ContainerState.WARM);
        LambdaFunction fn = function("fn");
        when(containerLauncher.launch(any())).thenReturn(busy, current);
        try {
            pool.init();
            assertSame(busy, pool.acquire(fn));

            pool.stopManagedContainers();

            verify(containerLauncher).stop(busy);
            AwsException failure = assertThrows(AwsException.class, () -> pool.acquire(fn));
            assertEquals("ResourceConflictException", failure.getErrorCode());
            assertEquals(409, failure.getHttpStatus());
            pool.release(busy);
            verify(containerLauncher, times(1)).stop(busy);
            pool.afterReset();
            assertSame(current, pool.acquire(fn));
        } finally {
            pool.shutdown();
        }
        verify(containerLauncher, times(1)).stop(busy);
        verify(containerLauncher, times(1)).stop(current);
    }

    @Test
    void shutdownDeadlineCancelsConcurrentRemovalsAndResetRetainsThemForRetry() throws Exception {
        WarmPool pool = buildTimelinePool(null);
        ContainerHandle first = new ContainerHandle("first", "first", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("second", "second", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(first, second);
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch bothInterrupted = new CountDownLatch(2);
        doAnswer(invocation -> {
            bothStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                bothInterrupted.countDown();
                throw interrupted;
            }
            return null;
        }).when(containerLauncher).stop(any());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            pool.init();
            pool.release(pool.acquire(function("first")));
            pool.release(pool.acquire(function("second")));
            Future<?> drain = executor.submit(pool::stopManagedContainers);
            assertTrue(bothStarted.await(3, TimeUnit.SECONDS));
            // The shutdown and its drain of the known containers each wait on the one deadline.
            waits.awaitWaiting(2);
            time.advance(DRAIN.minus(ONE_NANOSECOND));
            assertFalse(drain.isDone());
            assertEquals(2, bothInterrupted.getCount());
            time.advance(ONE_NANOSECOND);
            drain.get(3, TimeUnit.SECONDS);
            assertTrue(bothInterrupted.await(3, TimeUnit.SECONDS));
            pool.stopManagedContainers();
            verify(containerLauncher, times(1)).stop(first);
            verify(containerLauncher, times(1)).stop(second);

            pool.afterReset();
            doNothing().when(containerLauncher).stop(any());
            // Cancellation can return before workers finish releasing their teardown ownership.
            await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .untilAsserted(() -> {
                        pool.evictIdleContainers();
                        verify(containerLauncher, times(2)).stop(first);
                        verify(containerLauncher, times(2)).stop(second);
                    });
        } finally {
            release.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
        verify(containerLauncher, times(2)).stop(first);
        verify(containerLauncher, times(2)).stop(second);
    }

    @Test
    void releaseAfterShutdownDeadlineRetriesFailedRemoval() throws Exception {
        WarmPool pool = buildTimelinePool(null);
        LambdaFunction fn = function("late-release");
        ContainerHandle busy = new ContainerHandle("busy", "late-release", null, ContainerState.WARM);
        ContainerHandle slow = new ContainerHandle("slow", "late-release", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(busy, slow);
        AtomicReference<Thread> firstBusyStopThread = new AtomicReference<>();
        CountDownLatch busyStopStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            firstBusyStopThread.set(Thread.currentThread());
            busyStopStarted.countDown();
            throw new IllegalStateException("Removal failed");
        }).doNothing().when(containerLauncher).stop(busy);
        CountDownLatch slowStopStarted = new CountDownLatch(1);
        CountDownLatch releaseSlowStop = new CountDownLatch(1);
        doAnswer(invocation -> {
            slowStopStarted.countDown();
            releaseSlowStop.await();
            return null;
        }).when(containerLauncher).stop(slow);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            pool.init();
            assertSame(busy, pool.acquire(fn));
            assertSame(slow, pool.acquire(fn));
            Future<?> shutdown = executor.submit(pool::stopManagedContainers);
            assertTrue(slowStopStarted.await(3, TimeUnit.SECONDS));
            assertTrue(busyStopStarted.await(3, TimeUnit.SECONDS));
            Thread firstBusyStop = firstBusyStopThread.get();
            // Join also waits for stopOwnedHandle to release teardown ownership in its finally block.
            firstBusyStop.join(TimeUnit.SECONDS.toMillis(3));
            assertFalse(firstBusyStop.isAlive(), "First busy removal must finish before the deadline advances");
            waits.awaitWaiting(2);
            time.advance(DRAIN.minus(ONE_NANOSECOND));
            assertFalse(shutdown.isDone());
            time.advance(ONE_NANOSECOND);
            shutdown.get(3, TimeUnit.SECONDS);
            verify(containerLauncher, times(1)).stop(busy);

            pool.release(busy);

            verify(containerLauncher, times(2)).stop(busy);
            pool.release(busy);
            verify(containerLauncher, times(2)).stop(busy);
        } finally {
            releaseSlowStop.countDown();
            executor.shutdownNow();
            pool.afterReset();
            pool.shutdown();
        }
    }

    /**
     * One sweep stops its evicted containers together, so the security-group retirements of VPC functions
     * overlap and share one refresh of every peer's policy instead of each paying for its own.
     */
    @Test
    void aSweepStopsItsEvictedContainersTogether() throws Exception {
        WarmPool pool = buildPool();
        when(config.services().lambda().containerIdleTimeoutSeconds()).thenReturn(60);
        ContainerHandle first = new ContainerHandle("sweep-first", "first", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("sweep-second", "second", null, ContainerState.WARM);
        ContainerHandle third = new ContainerHandle("sweep-third", "third", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(first, second, third);
        CountDownLatch allStopping = new CountDownLatch(3);
        AtomicBoolean together = new AtomicBoolean(true);
        doAnswer(invocation -> {
            allStopping.countDown();
            if (!allStopping.await(5, TimeUnit.SECONDS)) {
                together.set(false);
            }
            return null;
        }).when(containerLauncher).stop(any());
        try {
            pool.init();
            pool.release(pool.acquire(function("first")));
            pool.release(pool.acquire(function("second")));
            pool.release(pool.acquire(function("third")));
            clock.advance(Duration.ofSeconds(61));

            pool.evictIdleContainers();

            assertTrue(together.get(), "every evicted container's stop was running at once");
            verify(containerLauncher, times(1)).stop(first);
            verify(containerLauncher, times(1)).stop(second);
            verify(containerLauncher, times(1)).stop(third);
        } finally {
            pool.shutdown();
        }
    }

    // Catches: a call that waits until Docker has taken every idle environment out of its network, and finds none warm.
    @Test
    void aSweepTakesFewAtATimeAndTheOthersServeCallsUntilThen() {
        WarmPool pool = buildPool();
        when(config.services().lambda().containerIdleTimeoutSeconds()).thenReturn(60);
        when(containerLauncher.isAlive(any())).thenReturn(true);
        List<LambdaFunction> functions = Stream.of("a", "b", "c", "d", "e", "f").map(WarmPoolTest::function).toList();
        when(containerLauncher.launch(any())).thenAnswer(launch -> {
            String name = launch.<LambdaFunction>getArgument(0).getFunctionName();
            return new ContainerHandle(name, name, null, ContainerState.WARM);
        });
        functions.forEach(function -> pool.release(pool.acquire(function)));
        clock.advance(Duration.ofSeconds(61));
        CountDownLatch firstOnes = new CountDownLatch(4);
        Set<String> stopping = ConcurrentHashMap.newKeySet();
        AtomicReference<ContainerHandle> called = new AtomicReference<>();
        doAnswer(stop -> {
            stopping.add(stop.<ContainerHandle>getArgument(0).getFunctionName());
            firstOnes.countDown();
            firstOnes.await(5, TimeUnit.SECONDS);
            synchronized (called) {
                if (called.get() == null) {
                    called.set(pool.acquire(functions.stream()
                            .filter(function -> !stopping.contains(function.getFunctionName())).findFirst().orElseThrow()));
                }
            }
            return null;
        }).when(containerLauncher).stop(any());
        try {
            pool.evictIdleContainers();

            verify(containerLauncher, times(6)).launch(any());
            verify(containerLauncher, times(5)).stop(any());
            verify(containerLauncher, never()).stop(called.get());
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void aSweepLetsACallThatStartsAnEnvironmentGoFirst() throws Exception {
        WarmPool pool = buildPool();
        when(config.services().lambda().containerIdleTimeoutSeconds()).thenReturn(60);
        ContainerHandle idle = new ContainerHandle("idle", "idle", null, ContainerState.WARM);
        CountDownLatch launching = new CountDownLatch(1);
        CountDownLatch launched = new CountDownLatch(1);
        when(containerLauncher.launch(any())).thenReturn(idle).thenAnswer(launch -> {
            launching.countDown();
            launched.await();
            return new ContainerHandle("called", "called", null, ContainerState.WARM);
        });
        try {
            pool.release(pool.acquire(function("idle")));
            clock.advance(Duration.ofSeconds(61));
            LambdaFunction called = function("called");
            Thread.ofVirtual().start(() -> pool.acquire(called));
            assertTrue(launching.await(5, TimeUnit.SECONDS));

            Thread.ofVirtual().start(pool::evictIdleContainers);

            verify(containerLauncher, after(200).never()).stop(any());
            launched.countDown();
            verify(containerLauncher, timeout(5000)).stop(idle);
        } finally {
            launched.countDown();
            pool.shutdown();
        }
    }

    @Test
    void failedCapEvictionRetriesEvenWhenIdleEvictionIsDisabled() {
        WarmPool pool = buildPool(Optional.of(1), 1);
        ContainerHandle first = new ContainerHandle("retry-first", "first", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("retry-second", "second", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(first, second);
        doThrow(new IllegalStateException("Docker removal failed")).doNothing().when(containerLauncher).stop(first);
        try {
            pool.init();
            pool.release(pool.acquire(function("first")));
            nextMillisecond();
            pool.release(pool.acquire(function("second")));
            verify(containerLauncher, times(1)).stop(first);

            pool.evictIdleContainers();
            verify(containerLauncher, times(2)).stop(first);
            pool.evictIdleContainers();
            verify(containerLauncher, times(2)).stop(first);
            verify(containerLauncher, never()).stop(second);
        } finally {
            pool.shutdown();
        }
        verify(containerLauncher, times(2)).stop(first);
        verify(containerLauncher, times(1)).stop(second);
    }

    @Test
    void functionDrainUsesConfiguredBudgetAndMaintenanceRetriesCanceledRemoval() throws Exception {
        WarmPool pool = buildTimelinePool(null);
        ContainerHandle handle = new ContainerHandle("bounded-drain", "bounded", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);
        AtomicInteger attempts = new AtomicInteger();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) {
                entered.countDown();
                release.await();
            }
            return null;
        }).when(containerLauncher).stop(handle);
        try (ExecutorService tasks = Executors.newSingleThreadExecutor()) {
            pool.init();
            pool.release(pool.acquire(function("bounded")));
            Future<?> drain = tasks.submit(() -> pool.drainFunction("bounded"));
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                waits.awaitWaiting(1);
                time.advance(DRAIN.minus(ONE_NANOSECOND));
                assertFalse(drain.isDone());
                time.advance(ONE_NANOSECOND);
                drain.get(3, TimeUnit.SECONDS);
                assertEquals(1, attempts.get());
            } finally {
                release.countDown();
            }
            await().atMost(Duration.ofSeconds(3)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10))
                    .until(() -> {
                        pool.evictIdleContainers();
                        return attempts.get() == 2;
                    });
        } finally {
            release.countDown();
            pool.shutdown();
        }
        verify(containerLauncher, times(2)).stop(handle);
    }

    @Test
    void bothPoolsUseOneConfiguredDeadlineAndCanceledRemovalRemainsRetryable() throws Exception {
        ProvisionedConcurrencyPool provisioned = mock(ProvisionedConcurrencyPool.class);
        WarmPool pool = buildTimelinePool(provisioned);
        pool.init();
        ContainerHandle handle = new ContainerHandle("cid-canceled", "cancel-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);
        LambdaFunction fn = function("cancel-fn");
        pool.release(pool.acquire(fn));
        CountDownLatch bothStarted = new CountDownLatch(2);
        CountDownLatch bothInterrupted = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicLong provisionedDeadline = new AtomicLong();
        doAnswer(invocation -> {
            provisionedDeadline.set(invocation.getArgument(0));
            bothStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                bothInterrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(provisioned).stopManagedContainers(anyLong());
        doAnswer(invocation -> {
            bothStarted.countDown();
            try {
                release.await();
            } catch (InterruptedException interrupted) {
                bothInterrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
            return null;
        }).when(containerLauncher).stop(handle);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        long before = waits.nanoTime();
        Future<?> drain = executor.submit(pool::stopManagedContainers);
        try {
            assertTrue(bothStarted.await(3, TimeUnit.SECONDS),
                    "Both pools must start draining before either pool finishes");
            assertEquals(before + DRAIN.toNanos(), provisionedDeadline.get());
            // The shutdown waits on the provisioned pool's drain, the on-demand drain on its container.
            waits.awaitWaiting(2);
            time.advance(DRAIN.minus(ONE_NANOSECOND));
            assertFalse(drain.isDone());
            assertEquals(2, bothInterrupted.getCount());
            time.advance(ONE_NANOSECOND);
            drain.get(5, TimeUnit.SECONDS);
            assertTrue(bothInterrupted.await(3, TimeUnit.SECONDS));
            assertEquals(waits.nanoTime(), provisionedDeadline.get());
            assertThrows(RuntimeException.class, () -> pool.acquire(fn));
            pool.shutdown();
            verify(containerLauncher, times(1)).stop(handle);
            verify(provisioned, times(1)).stopManagedContainers(anyLong());

            pool.afterReset();
            doNothing().when(containerLauncher).stop(handle);
            pool.drainFunction("cancel-fn");
            pool.drainFunction("cancel-fn");
            verify(containerLauncher, times(2)).stop(handle);
        } finally {
            release.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void warmHandleRemovedDuringLivenessProbeIsNotOwnedAgain() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("reuse-race-fn");
        ContainerHandle handle = new ContainerHandle("cid-reuse-race", "reuse-race-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);
        pool.release(pool.acquire(fn));
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch finishProbe = new CountDownLatch(1);
        when(containerLauncher.isAlive(handle)).thenAnswer(invocation -> {
            probeStarted.countDown();
            assertTrue(finishProbe.await(5, TimeUnit.SECONDS));
            return true;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ContainerHandle> acquire = executor.submit(() -> pool.acquire(fn));
            assertTrue(probeStarted.await(3, TimeUnit.SECONDS));
            pool.stopManagedContainers();
            verify(containerLauncher, times(1)).stop(handle);
            finishProbe.countDown();
            assertThrows(ExecutionException.class, () -> acquire.get(3, TimeUnit.SECONDS));
            pool.release(handle);
            pool.shutdown();
            verify(containerLauncher, times(1)).stop(handle);
        } finally {
            finishProbe.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void knownWarmHandleStopsWhileColdLaunchRemainsBlocked() throws Exception {
        WarmPool pool = buildTimelinePool(null);
        pool.init();
        ContainerHandle warm = new ContainerHandle("cid-known", "known-fn", null, ContainerState.WARM);
        ContainerHandle late = new ContainerHandle("cid-blocked", "blocked-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(warm);
        pool.release(pool.acquire(function("known-fn")));
        CountDownLatch launchStarted = new CountDownLatch(1);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        CountDownLatch warmStopped = new CountDownLatch(1);
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            launchStarted.countDown();
            assertTrue(finishLaunch.await(5, TimeUnit.SECONDS));
            return late;
        });
        doAnswer(invocation -> {
            warmStopped.countDown();
            return null;
        }).when(containerLauncher).stop(warm);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ContainerHandle> acquire = executor.submit(() -> pool.acquire(function("blocked-fn")));
            assertTrue(launchStarted.await(3, TimeUnit.SECONDS));
            Future<?> drain = executor.submit(pool::stopManagedContainers);
            assertTrue(warmStopped.await(500, TimeUnit.MILLISECONDS),
                    "Known containers must retire before waiting for a blocked launch");
            // The shutdown, its drain and the wait for the blocked launch all end at the one deadline.
            waits.awaitWaiting(3);
            time.advance(DRAIN.minus(ONE_NANOSECOND));
            assertFalse(drain.isDone());
            verify(containerLauncher, never()).stop(late);
            time.advance(ONE_NANOSECOND);
            drain.get(3, TimeUnit.SECONDS);
            finishLaunch.countDown();
            assertThrows(ExecutionException.class, () -> acquire.get(3, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).stop(warm);
            verify(containerLauncher, times(1)).stop(late);
            pool.afterReset();
            pool.drainFunction("blocked-fn");
            verify(containerLauncher, times(1)).stop(late);
        } finally {
            finishLaunch.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void oldColdLaunchCannotAcquireAfterResetReopensPool() throws Exception {
        WarmPool pool = buildTimelinePool(null);
        pool.init();
        LambdaFunction fn = function("reset-fn");
        ContainerHandle old = new ContainerHandle("cid-old-launch", "reset-fn", null, ContainerState.WARM);
        ContainerHandle current = new ContainerHandle("cid-new-launch", "reset-fn", null, ContainerState.WARM);
        CountDownLatch launchStarted = new CountDownLatch(1);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            launchStarted.countDown();
            assertTrue(finishLaunch.await(5, TimeUnit.SECONDS));
            return old;
        }).thenReturn(current);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ContainerHandle> acquire = executor.submit(() -> pool.acquire(fn));
            assertTrue(launchStarted.await(3, TimeUnit.SECONDS));
            Future<?> shutdown = executor.submit(pool::stopManagedContainers);
            // The shutdown gives the blocked launch the whole drain timeout, and no longer.
            waits.awaitWaiting(3);
            time.advance(DRAIN.minus(ONE_NANOSECOND));
            assertFalse(shutdown.isDone());
            time.advance(ONE_NANOSECOND);
            shutdown.get(3, TimeUnit.SECONDS);
            pool.afterReset();
            assertSame(current, pool.acquire(fn));
            pool.release(current);
            finishLaunch.countDown();
            assertThrows(ExecutionException.class, () -> acquire.get(3, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).stop(old);
            verify(containerLauncher, never()).stop(current);
            when(containerLauncher.isAlive(current)).thenReturn(true);
            assertSame(current, pool.acquire(fn));
            pool.drainFunction("reset-fn");
            verify(containerLauncher, times(1)).stop(old);
            verify(containerLauncher, never()).stop(current);
            pool.release(current);
            verify(containerLauncher, times(1)).stop(current);
        } finally {
            finishLaunch.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void oldLivenessProbeCannotAcquireAfterResetReopensPool() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("reset-probe-fn");
        ContainerHandle old = new ContainerHandle("cid-old-probe", "reset-probe-fn", null, ContainerState.WARM);
        ContainerHandle current = new ContainerHandle("cid-new-probe", "reset-probe-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(old, current);
        pool.release(pool.acquire(fn));
        CountDownLatch probeStarted = new CountDownLatch(1);
        CountDownLatch finishProbe = new CountDownLatch(1);
        when(containerLauncher.isAlive(old)).thenAnswer(invocation -> {
            probeStarted.countDown();
            assertTrue(finishProbe.await(5, TimeUnit.SECONDS));
            return true;
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ContainerHandle> acquire = executor.submit(() -> pool.acquire(fn));
            assertTrue(probeStarted.await(3, TimeUnit.SECONDS));
            pool.stopManagedContainers();
            pool.afterReset();
            assertSame(current, pool.acquire(fn));
            pool.release(current);
            finishProbe.countDown();
            assertThrows(ExecutionException.class, () -> acquire.get(3, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).stop(old);
            verify(containerLauncher, never()).stop(current);
            when(containerLauncher.isAlive(current)).thenReturn(true);
            assertSame(current, pool.acquire(fn));
        } finally {
            finishProbe.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
        verify(containerLauncher, times(1)).stop(old);
        verify(containerLauncher, times(1)).stop(current);
    }

    /**
     * Real-time wiring: the injected constructor's system waits time the configured drain, which
     * the other deadline cases step through on a timeline.
     */
    @Test
    void launchBeyondShutdownDeadlineIsRefusedAndStopped() throws Exception {
        WarmPool pool = buildPool(Optional.empty(), 0, null, (int) DRAIN.toSeconds());
        pool.init();
        LambdaFunction fn = function("late-fn");
        ContainerHandle handle = new ContainerHandle("cid-late", "late-fn", null, ContainerState.WARM);
        CountDownLatch launched = new CountDownLatch(1);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            launched.countDown();
            assertTrue(finishLaunch.await(5, TimeUnit.SECONDS));
            return handle;
        });
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<ContainerHandle> acquire = executor.submit(() -> pool.acquire(fn));
            assertTrue(launched.await(3, TimeUnit.SECONDS));
            long started = System.nanoTime();
            Future<?> drain = executor.submit(pool::stopManagedContainers);
            drain.get(3, TimeUnit.SECONDS);
            assertTrue(System.nanoTime() - started >= DRAIN.toNanos());
            verify(containerLauncher, never()).stop(handle);
            finishLaunch.countDown();
            ExecutionException failure = assertThrows(ExecutionException.class,
                    () -> acquire.get(3, TimeUnit.SECONDS));
            assertTrue(failure.getCause().getMessage().contains("Lambda executor is stopping"));
            verify(containerLauncher, times(1)).stop(handle);
            pool.afterReset();
            pool.drainFunction("late-fn");
            pool.drainFunction("late-fn");
            verify(containerLauncher, times(1)).stop(handle);
        } finally {
            finishLaunch.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void stopManagedContainersDoesNotLetOneFunctionOccupyEveryWorker() throws Exception {
        WarmPool pool = buildPool(Optional.of(17), 0);
        pool.init();
        AtomicInteger ids = new AtomicInteger();
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            LambdaFunction fn = invocation.getArgument(0);
            return new ContainerHandle("cid-" + ids.incrementAndGet(),
                    fn.getFunctionName(), null, ContainerState.WARM);
        });
        List<ContainerHandle> handles = new ArrayList<>();
        for (String name : List.of("first", "second")) {
            LambdaFunction fn = function(name);
            for (int i = 0; i < 17; i++) {
                handles.add(pool.acquire(fn));
            }
        }
        handles.forEach(pool::release);

        CountDownLatch allStopping = new CountDownLatch(handles.size());
        CountDownLatch finishStops = new CountDownLatch(1);
        doAnswer(invocation -> {
            allStopping.countDown();
            assertTrue(finishStops.await(10, TimeUnit.SECONDS));
            return null;
        }).when(containerLauncher).stop(any());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        Future<?> drain = executor.submit(pool::stopManagedContainers);
        try {
            assertTrue(allStopping.await(5, TimeUnit.SECONDS),
                    "Every container must begin stopping before blocked stops finish");
        } finally {
            finishStops.countDown();
            try {
                drain.get(10, TimeUnit.SECONDS);
            } finally {
                executor.shutdownNow();
                pool.shutdown();
            }
        }
        for (ContainerHandle handle : handles) {
            verify(containerLauncher, times(1)).stop(handle);
        }
    }

    @Test
    void stopManagedContainersOnEmptyPoolIsNoOp() {
        WarmPool pool = buildPool();
        pool.init();

        pool.stopManagedContainers();

        pool.shutdown();
    }

    @Test
    void interruptedDrainCancelsEveryStopAndPreservesTheCallerInterrupt() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("interrupted-drain");
        AtomicInteger ids = new AtomicInteger();
        when(containerLauncher.launch(any())).thenAnswer(invocation ->
                new ContainerHandle("cid-interrupt-" + ids.incrementAndGet(),
                        fn.getFunctionName(), null, ContainerState.WARM));
        List<ContainerHandle> handles = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            handles.add(pool.acquire(fn));
        }
        handles.forEach(pool::release);

        CountDownLatch allStopping = new CountDownLatch(handles.size());
        CountDownLatch finishStops = new CountDownLatch(1);
        CountDownLatch interruptedStops = new CountDownLatch(handles.size());
        doAnswer(invocation -> {
            allStopping.countDown();
            try {
                finishStops.await();
            } catch (InterruptedException interrupted) {
                interruptedStops.countDown();
                throw interrupted;
            }
            return null;
        }).when(containerLauncher).stop(any());
        AtomicReference<Thread> drainThread = new AtomicReference<>();
        ExecutorService caller = Executors.newSingleThreadExecutor();
        Future<Boolean> drain = caller.submit(() -> {
            drainThread.set(Thread.currentThread());
            pool.stopManagedContainers();
            return Thread.currentThread().isInterrupted();
        });
        try {
            assertTrue(allStopping.await(3, TimeUnit.SECONDS));
            drainThread.get().interrupt();
            assertTrue(drain.get(2, TimeUnit.SECONDS));
            assertTrue(interruptedStops.await(3, TimeUnit.SECONDS));
        } finally {
            finishStops.countDown();
            try {
                drain.get(5, TimeUnit.SECONDS);
            } finally {
                caller.shutdownNow();
                pool.shutdown();
            }
        }
        for (ContainerHandle handle : handles) {
            verify(containerLauncher, times(1)).stop(handle);
        }
    }

    @Test
    void destroyHandleStopsContainerAndDoesNotReturnToPool() {
        WarmPool pool = buildPool();
        pool.init();

        ContainerHandle handle = new ContainerHandle("cid-123", "my-fn", null, ContainerState.BUSY);
        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("my-fn");
        when(containerLauncher.launch(any())).thenReturn(handle);

        ContainerHandle acquired = pool.acquire(fn);
        assertEquals(handle, acquired);

        pool.destroyHandle(acquired);
        verify(containerLauncher).stop(handle);

        // Pool must be empty — next acquire must cold-start
        ContainerHandle handle2 = new ContainerHandle("cid-456", "my-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle2);
        ContainerHandle secondAcquired = pool.acquire(fn);
        assertEquals(handle2, secondAcquired);

        pool.shutdown();
    }

    @Test
    void destroyHandle_doesNotAffectOtherContainersInPool() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("multi-fn");

        ContainerHandle h1 = new ContainerHandle("cid-a", "multi-fn", null, ContainerState.WARM);
        ContainerHandle h2 = new ContainerHandle("cid-b", "multi-fn", null, ContainerState.WARM);

        when(containerLauncher.launch(any())).thenReturn(h1, h2);
        when(containerLauncher.isAlive(any())).thenReturn(true);

        ContainerHandle acquired1 = pool.acquire(fn);
        pool.release(acquired1);

        ContainerHandle acquired2 = pool.acquire(fn);
        pool.release(acquired2);

        // Re-acquire both: h2 was released last so it's at the front of the deque
        ContainerHandle toDestroy = pool.acquire(fn);
        ContainerHandle survivor = pool.acquire(fn);

        pool.destroyHandle(toDestroy);
        verify(containerLauncher, times(1)).stop(toDestroy);
        verify(containerLauncher, never()).stop(survivor);

        // Survivor can be released back and re-acquired
        pool.release(survivor);
        ContainerHandle reacquired = pool.acquire(fn);
        assertSame(survivor, reacquired);

        pool.shutdown();
    }

    @Test
    void releaseAfterSuccessfulInvocation_returnsToPool() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("reuse-fn");

        ContainerHandle handle = new ContainerHandle("cid-reuse", "reuse-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(handle);
        when(containerLauncher.isAlive(any())).thenReturn(true);

        ContainerHandle first = pool.acquire(fn);
        assertEquals(ContainerState.BUSY, first.getState());

        pool.release(first);
        assertEquals(ContainerState.WARM, first.getState());

        // Second acquire should return the same handle from the pool (no cold start)
        ContainerHandle second = pool.acquire(fn);
        assertSame(handle, second);

        // containerLauncher.launch should only have been called once (cold start)
        verify(containerLauncher, times(1)).launch(any());

        pool.shutdown();
    }

    /**
     * An extension reporting init/exit error is fatal to the execution environment in real AWS,
     * so the container must be retired after the invocation rather than returned to the pool.
     */
    @Test
    void releaseAfterExtensionFatalError_retiresContainerInsteadOfPooling() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("faulted-fn");

        RuntimeApiServer faultedServer = mock(RuntimeApiServer.class);
        when(faultedServer.isFaulted()).thenReturn(true);
        ContainerHandle faulted = new ContainerHandle("cid-faulted", "faulted-fn", faultedServer, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle("cid-fresh", "faulted-fn", null, ContainerState.WARM);

        // Both acquires below cold-start (the pool is empty, then the faulted handle is discarded
        // before any liveness check), so no isAlive stubbing is needed.
        when(containerLauncher.launch(any())).thenReturn(faulted, fresh);

        ContainerHandle first = pool.acquire(fn);
        assertSame(faulted, first);

        // The extension died during this invocation; releasing must tear the container down.
        pool.release(first);
        verify(containerLauncher, times(1)).stop(faulted);

        // The next acquire cold-starts rather than handing the condemned container back out.
        ContainerHandle second = pool.acquire(fn);
        assertSame(fresh, second);
        assertNotSame(faulted, second);
        verify(containerLauncher, times(2)).launch(any());

        pool.shutdown();
    }

    /**
     * A container whose extension faults while it sits WARM in the pool is still *running*, so the
     * liveness probe alone would hand it back out. It must be skipped and discarded on acquire.
     */
    @Test
    void acquire_discardsPooledHandleWhoseExtensionFaulted() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("pooled-fault-fn");

        RuntimeApiServer server = mock(RuntimeApiServer.class);
        ContainerHandle pooled = new ContainerHandle("cid-pooled", "pooled-fault-fn", server, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle("cid-fresh", "pooled-fault-fn", null, ContainerState.WARM);

        when(containerLauncher.launch(any())).thenReturn(pooled, fresh);
        // Healthy at release time, so it goes into the pool as normal.
        when(server.isFaulted()).thenReturn(false);
        ContainerHandle seeded = pool.acquire(fn);
        assertSame(pooled, seeded);
        pool.release(seeded);

        // The extension now faults while the container sits idle in the pool. isAlive() is stubbed
        // true so the container is unambiguously still running: if the faulted check were removed,
        // this handle would be considered reusable and handed straight back out.
        when(server.isFaulted()).thenReturn(true);
        lenient().when(containerLauncher.isAlive(pooled)).thenReturn(true);

        ContainerHandle acquired = pool.acquire(fn);
        assertSame(fresh, acquired);
        assertNotSame(pooled, acquired);
        verify(containerLauncher, times(1)).stop(pooled);

        pool.shutdown();
    }

    @Test
    void versionsUseSeparateWarmPools() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction latest = mock(LambdaFunction.class);
        LambdaFunction version = mock(LambdaFunction.class);
        when(latest.getFunctionName()).thenReturn("versioned-fn");
        when(version.getFunctionName()).thenReturn("versioned-fn");
        when(latest.getFunctionArn())
                .thenReturn("arn:aws:lambda:us-east-1:000000000000:function:versioned-fn");
        when(version.getFunctionArn())
                .thenReturn("arn:aws:lambda:us-east-1:000000000000:function:versioned-fn:1");

        ContainerHandle latestHandle = new ContainerHandle(
                "cid-latest", "versioned-fn", null, ContainerState.WARM);
        ContainerHandle versionHandle = new ContainerHandle(
                "cid-version", "versioned-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(latestHandle, versionHandle);
        when(containerLauncher.isAlive(latestHandle)).thenReturn(true);
        when(containerLauncher.isAlive(versionHandle)).thenReturn(true);

        pool.release(pool.acquire(latest));
        ContainerHandle firstVersion = pool.acquire(version);
        assertSame(versionHandle, firstVersion);
        verify(containerLauncher, times(2)).launch(any());
        pool.release(firstVersion);

        ContainerHandle reacquiredLatest = pool.acquire(latest);
        ContainerHandle reacquiredVersion = pool.acquire(version);
        assertSame(latestHandle, reacquiredLatest);
        assertSame(versionHandle, reacquiredVersion);
        verify(containerLauncher, times(2)).launch(any());

        pool.release(reacquiredLatest);
        pool.release(reacquiredVersion);
        pool.shutdown();
    }

    @Test
    void drainingLatestPreservesPublishedVersionPool() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction latest = mock(LambdaFunction.class);
        LambdaFunction version = mock(LambdaFunction.class);
        when(latest.getFunctionName()).thenReturn("versioned-drain-fn");
        when(version.getFunctionName()).thenReturn("versioned-drain-fn");
        when(latest.getFunctionArn())
                .thenReturn("arn:aws:lambda:us-east-1:000000000000:function:versioned-drain-fn");
        when(version.getFunctionArn())
                .thenReturn("arn:aws:lambda:us-east-1:000000000000:function:versioned-drain-fn:1");

        ContainerHandle latestHandle = new ContainerHandle(
                "cid-drain-latest", "versioned-drain-fn", null, ContainerState.WARM);
        ContainerHandle versionHandle = new ContainerHandle(
                "cid-drain-version", "versioned-drain-fn", null, ContainerState.WARM);
        ContainerHandle refreshedLatest = new ContainerHandle(
                "cid-drain-latest-fresh", "versioned-drain-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(latestHandle, versionHandle, refreshedLatest);
        when(containerLauncher.isAlive(versionHandle)).thenReturn(true);

        pool.release(pool.acquire(latest));
        pool.release(pool.acquire(version));

        pool.drainEnvironment(latest);

        verify(containerLauncher).stop(latestHandle);
        verify(containerLauncher, never()).stop(versionHandle);
        assertSame(versionHandle, pool.acquire(version));
        assertSame(refreshedLatest, pool.acquire(latest));
        verify(containerLauncher, times(3)).launch(any());

        pool.shutdown();
    }

    private static LambdaFunction tenantFunction(String name) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName(name);
        fn.setFunctionArn("arn:aws:lambda:us-east-1:000000000000:function:" + name);
        fn.setTenantIsolationMode(LambdaTenancy.PER_TENANT);
        return fn;
    }

    private static ContainerHandle warm(String containerId, String functionName) {
        return new ContainerHandle(containerId, functionName, null, ContainerState.WARM);
    }

    @Test
    void tenantsOfAFunctionNeverShareAnEnvironment() {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = tenantFunction("tenants");
        ContainerHandle acme = warm("cid-acme", "tenants");
        ContainerHandle globex = warm("cid-globex", "tenants");
        when(containerLauncher.launch(fn)).thenReturn(acme, globex);
        when(containerLauncher.isAlive(any())).thenReturn(true);

        pool.release(pool.acquire(fn, null, "acme"));
        assertSame(globex, pool.acquire(fn, null, "globex"), "the idle environment is another tenant's");
        pool.release(globex);

        assertSame(acme, pool.acquire(fn, null, "acme"));
        assertSame(globex, pool.acquire(fn, null, "globex"));
        verify(containerLauncher, times(2)).launch(fn);

        pool.release(acme);
        pool.release(globex);
        pool.shutdown();
    }

    @Test
    void drainingAFunctionStopsTheEnvironmentsOfItsTenantsIdleOrBusy() {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = tenantFunction("tenants-drained");
        LambdaFunction version = tenantFunction("tenants-drained");
        version.setFunctionArn(fn.getFunctionArn() + ":1");
        ContainerHandle idle = warm("cid-idle", "tenants-drained");
        ContainerHandle busy = warm("cid-busy", "tenants-drained");
        ContainerHandle ofTheVersion = warm("cid-version", "tenants-drained");
        when(containerLauncher.launch(fn)).thenReturn(idle, busy);
        when(containerLauncher.launch(version)).thenReturn(ofTheVersion);
        pool.release(pool.acquire(version, null, "acme"));
        pool.release(pool.acquire(fn, null, "acme"));
        assertSame(busy, pool.acquire(fn, null, "globex"));

        pool.drainEnvironment(fn);

        verify(containerLauncher).stop(idle);
        verify(containerLauncher, never()).stop(busy);
        pool.release(busy);
        verify(containerLauncher).stop(busy);
        verify(containerLauncher, never()).stop(ofTheVersion);

        pool.shutdown();
    }

    @Test
    void acquire_discardsDeadPooledHandleAndColdStarts() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("dead-fn");

        ContainerHandle dead = new ContainerHandle("cid-dead", "dead-fn", null, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle("cid-fresh", "dead-fn", null, ContainerState.WARM);

        // Seed the pool with the dead handle by acquiring + releasing it once.
        // The seed acquire is a cold start (empty pool), so isAlive isn't called.
        when(containerLauncher.launch(any())).thenReturn(dead, fresh);
        ContainerHandle seeded = pool.acquire(fn);
        assertSame(dead, seeded);
        pool.release(seeded);

        // Now the container "dies" out-of-band (docker rm -f, OOM, etc.).
        when(containerLauncher.isAlive(dead)).thenReturn(false);

        ContainerHandle acquired = pool.acquire(fn);
        assertSame(fresh, acquired);
        assertNotSame(dead, acquired);
        verify(containerLauncher, times(1)).stop(dead);
        verify(containerLauncher, times(2)).launch(any());

        pool.shutdown();
    }

    @Test
    void acquire_skipsDeadHandleAndReusesNextAlive() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("mixed-fn");

        ContainerHandle dead = new ContainerHandle("cid-dead", "mixed-fn", null, ContainerState.WARM);
        ContainerHandle alive = new ContainerHandle("cid-alive", "mixed-fn", null, ContainerState.WARM);

        // Seed deque with [dead, alive]: release(alive) first, then release(dead),
        // so dead ends up at the front (release uses addFirst). Both acquires
        // here are cold starts (empty pool) so no isAlive stub is needed yet.
        when(containerLauncher.launch(any())).thenReturn(alive, dead);
        ContainerHandle a1 = pool.acquire(fn);
        ContainerHandle a2 = pool.acquire(fn);
        assertSame(alive, a1);
        assertSame(dead, a2);
        pool.release(a1);
        pool.release(a2);

        // dead dies out-of-band, alive is still up.
        when(containerLauncher.isAlive(dead)).thenReturn(false);
        when(containerLauncher.isAlive(alive)).thenReturn(true);

        ContainerHandle acquired = pool.acquire(fn);
        assertSame(alive, acquired);
        verify(containerLauncher, times(1)).stop(dead);
        verify(containerLauncher, never()).stop(alive);
        // Only the original two cold starts; no extra launch was needed.
        verify(containerLauncher, times(2)).launch(any());

        pool.shutdown();
    }

    @Test
    void releaseAfterDrainStopsStaleHandleAndColdStarts() {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("updated-fn");
        ContainerHandle stale = new ContainerHandle(
                "cid-stale", "updated-fn", null, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle(
                "cid-fresh", "updated-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(stale, fresh);

        ContainerHandle acquired = pool.acquire(fn);
        pool.drainFunction("updated-fn");
        pool.release(acquired);

        verify(containerLauncher).stop(stale);
        assertSame(fresh, pool.acquire(fn));
        verify(containerLauncher, times(2)).launch(any());

        pool.shutdown();
    }

    @Test
    void launchCrossingDrainIsNeverReturnedToPool() throws Exception {
        WarmPool pool = buildPool();
        pool.init();

        LambdaFunction fn = mock(LambdaFunction.class);
        when(fn.getFunctionName()).thenReturn("racing-fn");
        ContainerHandle stale = new ContainerHandle(
                "cid-racing-stale", "racing-fn", null, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle(
                "cid-racing-fresh", "racing-fn", null, ContainerState.WARM);
        CountDownLatch launchStarted = new CountDownLatch(1);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        when(containerLauncher.launch(any()))
                .thenAnswer(invocation -> {
                    launchStarted.countDown();
                    assertTrue(finishLaunch.await(5, TimeUnit.SECONDS));
                    return stale;
                })
                .thenReturn(fresh);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<ContainerHandle> acquisition = executor.submit(() -> pool.acquire(fn));
            assertTrue(launchStarted.await(5, TimeUnit.SECONDS));

            pool.drainFunction("racing-fn");
            finishLaunch.countDown();
            ContainerHandle acquired = acquisition.get(5, TimeUnit.SECONDS);
            pool.release(acquired);

            verify(containerLauncher).stop(stale);
            ContainerHandle postDrain = pool.acquire(fn);
            assertSame(fresh, postDrain);

            when(containerLauncher.isAlive(fresh)).thenReturn(true);
            pool.release(postDrain);
            assertSame(fresh, pool.acquire(fn));
            verify(containerLauncher, times(2)).launch(any());
        } finally {
            finishLaunch.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    /**
     * A drain detaches the deque from its pool and stops the contents itself. An eviction that
     * snapshotted the same deque before the drain must not remove from the orphaned object and
     * stop the container a second time. The LRU sort reads {@code getLastUsedMs()} between the
     * snapshot and the removal, which is the only hook into that window without a sleep.
     */
    @Test
    void totalCap_doesNotStopContainerAlreadyClaimedByDrain() {
        WarmPool pool = buildPool(Optional.empty(), 2);
        pool.init();

        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        LambdaFunction fnC = function("fn-c");
        CountDownLatch drainOnce = new CountDownLatch(1);
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM) {
            @Override
            public long getLastUsedMs() {
                if (drainOnce.getCount() > 0) {
                    drainOnce.countDown();
                    pool.drainFunction("fn-a");
                }
                return super.getLastUsedMs();
            }
        };
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        ContainerHandle c1 = new ContainerHandle("cid-c1", "fn-c", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(a1, b1, c1);

        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedB1 = pool.acquire(fnB);
        ContainerHandle leasedC1 = pool.acquire(fnC);
        pool.release(leasedA1);
        nextMillisecond();
        pool.release(leasedB1);
        nextMillisecond();
        // Two idle entries are snapshotted, so the LRU sort compares them and the hook drains
        // fn-a before the removal step. a1 is the LRU; it must be stopped by the drain only.
        pool.release(leasedC1);

        assertEquals(0, drainOnce.getCount());
        verify(containerLauncher, times(1)).stop(a1);
        verify(containerLauncher, never()).stop(b1);
        verify(containerLauncher, never()).stop(c1);

        pool.shutdown();
    }

    static Stream<RuntimeException> fullLimits() {
        return Stream.of(new DockerCapacityExceededException("lambda", 2),
                new RuntimeApiPortsExhaustedException("no free ports"));
    }

    // Catches: other functions' idle warm containers holding every slot of Lambda's Docker budget or every
    // Runtime API port, so a new function is refused while nothing runs, or the refusal surviving when an
    // idle one could go.
    @ParameterizedTest
    @MethodSource("fullLimits")
    void aFullLimitStopsTheLeastRecentlyUsedIdleContainerAndLaunchesAgain(RuntimeException full) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle a2 = new ContainerHandle("cid-a2", "fn-a", null, ContainerState.WARM);
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        when(containerLauncher.launch(fnA)).thenReturn(a1, a2);
        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedA2 = pool.acquire(fnA);
        pool.keepOwn(leasedA2);
        pool.release(leasedA1);
        nextMillisecond();
        pool.release(leasedA2);
        when(containerLauncher.launch(fnB))
                .thenThrow(new IllegalStateException("launch failed", full))
                .thenReturn(b1);

        assertSame(b1, pool.acquire(fnB));

        verify(containerLauncher).stop(a1);
        verify(containerLauncher, never()).stop(a2);
        verify(containerLauncher, times(2)).launch(fnB);
        pool.shutdown();
    }

    // Catches: a call refused because another launch took the room that its first stopped container left.
    @ParameterizedTest
    @MethodSource("fullLimits")
    void aLaunchThatLosesTheRoomToAnotherOneStopsTheNextIdleContainer(RuntimeException full) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle a2 = new ContainerHandle("cid-a2", "fn-a", null, ContainerState.WARM);
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        when(containerLauncher.launch(fnA)).thenReturn(a1, a2);
        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedA2 = pool.acquire(fnA);
        pool.keepOwn(leasedA2);
        pool.release(leasedA1);
        pool.release(leasedA2);
        when(containerLauncher.launch(fnB)).thenThrow(full, full).thenReturn(b1);

        assertSame(b1, pool.acquire(fnB));

        verify(containerLauncher).stop(a1);
        verify(containerLauncher).stop(a2);
        pool.shutdown();
    }

    // Catches: one start that takes every idle container out of the pool while Docker stops none of them.
    @ParameterizedTest
    @MethodSource("fullLimits")
    void aContainerThatCannotBeStoppedCostsNoFurtherIdleContainer(RuntimeException full) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle a2 = new ContainerHandle("cid-a2", "fn-a", null, ContainerState.WARM);
        when(containerLauncher.launch(fnA)).thenReturn(a1, a2);
        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedA2 = pool.acquire(fnA);
        pool.keepOwn(leasedA2);
        pool.release(leasedA1);
        nextMillisecond();
        pool.release(leasedA2);
        when(containerLauncher.launch(fnB)).thenThrow(full);
        doThrow(new IllegalStateException("Docker does not answer")).when(containerLauncher).stop(a1);

        assertSame(full, assertThrows(full.getClass(), () -> pool.acquire(fnB)));

        verify(containerLauncher, times(1)).launch(fnB);
        verify(containerLauncher, never()).stop(a2);
        when(containerLauncher.isAlive(a2)).thenReturn(true);
        assertSame(a2, pool.acquire(fnA));
        pool.shutdown();
    }

    // Catches: a refusal swallowed, or retried, when no idle container could make room, or a container that
    // serves a call stopped for another one.
    @ParameterizedTest
    @MethodSource("fullLimits")
    void aFullLimitWithEveryContainerAtWorkStillRefuses(RuntimeException full) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle busy = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        when(containerLauncher.launch(fnA)).thenReturn(busy);
        pool.acquire(fnA);
        when(containerLauncher.launch(fnB)).thenThrow(full);

        assertSame(full, assertThrows(full.getClass(), () -> pool.acquire(fnB)));

        verify(containerLauncher, times(1)).launch(fnB);
        verify(containerLauncher, never()).stop(busy);
        pool.shutdown();
    }

    @Test
    void totalCap_evictsLeastRecentlyUsedAcrossFunctions() {
        WarmPool pool = buildPool(Optional.empty(), 2);
        pool.init();

        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        ContainerHandle a2 = new ContainerHandle("cid-a2", "fn-a", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(a1, b1, a2);

        // Lease all three at once so none is reused, then release oldest-first.
        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedB1 = pool.acquire(fnB);
        ContainerHandle leasedA2 = pool.acquire(fnA);
        pool.keepOwn(leasedA2);
        pool.release(leasedA1);
        nextMillisecond();
        pool.release(leasedB1);
        nextMillisecond();
        pool.release(leasedA2);

        // Third idle container exceeds the cap of 2: a1 is the global LRU and goes, even though
        // it belongs to the function that just released. b1 (older than a2) survives.
        verify(containerLauncher).stop(a1);
        verify(containerLauncher, never()).stop(b1);
        verify(containerLauncher, never()).stop(a2);

        when(containerLauncher.isAlive(any())).thenReturn(true);
        assertSame(a2, pool.acquire(fnA));
        assertSame(b1, pool.acquire(fnB));
        verify(containerLauncher, times(3)).launch(any());

        pool.shutdown();
    }

    /** A stop takes as long as Docker needs, which is seconds while many containers start. */
    @ParameterizedTest
    @CsvSource({"1,1", "2,1", "1,0"})
    void aCallThatEndsDoesNotWaitForTheStopOfAnEnvironmentThePoolHasNoRoomFor(int perFunction, int total) {
        WarmPool pool = buildPool(Optional.of(perFunction), total);
        List<Runnable> stops = new ArrayList<>();
        pool.evictions = stops::add;
        pool.init();
        LambdaFunction fn = function("fn");
        ContainerHandle first = new ContainerHandle("first", "fn", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("second", "fn", null, ContainerState.WARM);
        when(containerLauncher.launch(fn)).thenReturn(first, second);
        ContainerHandle one = pool.acquire(fn);
        ContainerHandle other = pool.acquire(fn);
        pool.keepOwn(other);

        pool.release(one);
        nextMillisecond();
        pool.release(other);

        verify(containerLauncher, never()).stop(any());
        assertEquals(1, stops.size());
        ContainerHandle noRoom = perFunction == 1 ? second : first;
        stops.getFirst().run();
        verify(containerLauncher).stop(noRoom);
        pool.shutdown();
    }

    @Test
    void aShutdownStopsAnEvictedEnvironmentThatIsNotStoppedYetAndItsEvictionNotAgain() {
        WarmPool pool = buildPool(Optional.empty(), 1);
        List<Runnable> stops = new ArrayList<>();
        pool.evictions = stops::add;
        pool.init();
        LambdaFunction fn = function("fn");
        ContainerHandle evicted = new ContainerHandle("evicted", "fn", null, ContainerState.WARM);
        ContainerHandle kept = new ContainerHandle("kept", "fn", null, ContainerState.WARM);
        when(containerLauncher.launch(fn)).thenReturn(evicted, kept);
        ContainerHandle one = pool.acquire(fn);
        ContainerHandle other = pool.acquire(fn);
        pool.keepOwn(other);
        pool.release(one);
        nextMillisecond();
        pool.release(other);

        pool.shutdown();
        stops.forEach(Runnable::run);

        verify(containerLauncher, times(1)).stop(evicted);
        verify(containerLauncher, times(1)).stop(kept);
    }

    @Test
    void totalCap_evictsOwnOldestContainerWhenSameFunction() {
        WarmPool pool = buildPool(Optional.empty(), 1);
        pool.init();

        LambdaFunction fn = function("fn-single");
        ContainerHandle h1 = new ContainerHandle("cid-1", "fn-single", null, ContainerState.WARM);
        ContainerHandle h2 = new ContainerHandle("cid-2", "fn-single", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(h1, h2);

        ContainerHandle leased1 = pool.acquire(fn);
        ContainerHandle leased2 = pool.acquire(fn);
        pool.release(leased1);
        nextMillisecond();
        pool.release(leased2);

        verify(containerLauncher).stop(h1);
        verify(containerLauncher, never()).stop(h2);

        when(containerLauncher.isAlive(h2)).thenReturn(true);
        assertSame(h2, pool.acquire(fn));

        pool.shutdown();
    }

    @Test
    void perFunctionCap_rejectsExcessWithoutEvictingOtherFunctions() {
        WarmPool pool = buildPool(Optional.of(1), 10);
        pool.init();

        LambdaFunction fnA = function("fn-a");
        LambdaFunction fnB = function("fn-b");
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle a2 = new ContainerHandle("cid-a2", "fn-a", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(b1, a1, a2);

        ContainerHandle leasedB1 = pool.acquire(fnB);
        ContainerHandle leasedA1 = pool.acquire(fnA);
        ContainerHandle leasedA2 = pool.acquire(fnA);
        pool.release(leasedB1);
        nextMillisecond();
        pool.release(leasedA1);
        nextMillisecond();
        pool.release(leasedA2);

        // fn-a already holds its one idle container, so a2 is the excess and is stopped. The
        // global LRU (b1) is untouched: the total cap only evicts to admit a container that the
        // per-function cap has accepted.
        verify(containerLauncher).stop(a2);
        verify(containerLauncher, never()).stop(a1);
        verify(containerLauncher, never()).stop(b1);

        pool.shutdown();
    }

    @Test
    void totalCapZero_keepsEveryIdleContainer() {
        WarmPool pool = buildPool(Optional.empty(), 0);
        pool.init();

        ContainerHandle a1 = new ContainerHandle("cid-a1", "fn-a", null, ContainerState.WARM);
        ContainerHandle b1 = new ContainerHandle("cid-b1", "fn-b", null, ContainerState.WARM);
        ContainerHandle c1 = new ContainerHandle("cid-c1", "fn-c", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(a1, b1, c1);

        pool.release(pool.acquire(function("fn-a")));
        pool.release(pool.acquire(function("fn-b")));
        pool.release(pool.acquire(function("fn-c")));

        verify(containerLauncher, never()).stop(any());

        pool.shutdown();
    }

    @Test
    void drainTimeoutPreservesTheDefaultAndAcceptsOnlyBoundedOverrides() {
        EmulatorConfig emulatorConfig = buildConfig(Optional.empty());
        EmulatorConfig.LambdaServiceConfig lambda = emulatorConfig.services().lambda();
        for (int seconds : new int[]{1, 15, 60, 300}) {
            when(lambda.containerDrainTimeoutSeconds()).thenReturn(seconds);
            assertEquals(seconds, WarmPool.resolveDrainTimeout(emulatorConfig));
        }
        for (int seconds : new int[]{0, -1, 301, Integer.MAX_VALUE}) {
            when(lambda.containerDrainTimeoutSeconds()).thenReturn(seconds);
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> WarmPool.resolveDrainTimeout(emulatorConfig));
            assertTrue(failure.getMessage().contains("must be between 1 and 300"));
            assertThrows(IllegalArgumentException.class,
                    () -> new WarmPool(containerLauncher, emulatorConfig, clock));
        }
    }

    @Test
    void resolveMaxPerFunction_fallsBackToDerivedDefaultBelowOne() {
        int derived = Math.max(4, Runtime.getRuntime().availableProcessors());

        assertEquals(7, WarmPool.resolveMaxPerFunction(buildConfig(Optional.of(7))));
        assertEquals(derived, WarmPool.resolveMaxPerFunction(buildConfig(Optional.of(0))));
        assertEquals(derived, WarmPool.resolveMaxPerFunction(buildConfig(Optional.empty())));
    }

    /**
     * {@code 0} is the documented opt-out, so a negative value must not quietly become it:
     * the fallback is still unbounded, but it is logged rather than mistaken for a cap.
     */
    @Test
    void resolveMaxTotal_treatsNegativeAsUnboundedWithWarning() {
        assertEquals(24, WarmPool.resolveMaxTotal(buildConfig(Optional.empty(), 24)));
        assertEquals(0, WarmPool.resolveMaxTotal(buildConfig(Optional.empty(), 0)));
        assertEquals(0, WarmPool.resolveMaxTotal(buildConfig(Optional.empty(), -1)));
    }

    private static EmulatorConfig buildConfig(Optional<Integer> maxPerFunction) {
        return buildConfig(maxPerFunction, 0);
    }

    private static EmulatorConfig buildConfig(Optional<Integer> maxPerFunction, int maxTotal) {
        EmulatorConfig emulatorConfig = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(emulatorConfig.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        lenient().when(lambda.warmPoolMaxPerFunction()).thenReturn(maxPerFunction);
        lenient().when(lambda.warmPoolMaxTotal()).thenReturn(maxTotal);
        return emulatorConfig;
    }
    @ParameterizedTest
    @CsvSource({"222222222222,us-east-1", "111111111111,eu-west-1"})
    void scopedDeletionPreservesOtherOwnersAndInvalidatesEveryOwnedVersion(String account, String region) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction latest = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "1");
        LambdaFunction other = scopedFunction(account, region, "$LATEST");
        ContainerHandle idle = new ContainerHandle("owned-idle", "shared", null, ContainerState.WARM);
        ContainerHandle busy = new ContainerHandle("owned-busy", "shared", null, ContainerState.WARM);
        ContainerHandle foreign = new ContainerHandle("foreign", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(idle, busy, foreign);
        when(containerLauncher.isAlive(foreign)).thenReturn(true);
        try {
            pool.release(pool.acquire(latest));
            assertSame(busy, pool.acquire(version));
            pool.release(pool.acquire(other));

            pool.drainFunction(latest);

            verify(containerLauncher).stop(idle);
            verify(containerLauncher, never()).stop(busy);
            verify(containerLauncher, never()).stop(foreign);
            pool.release(busy);
            verify(containerLauncher).stop(busy);
            assertSame(foreign, pool.acquire(other));
            pool.release(foreign);
            verify(containerLauncher, never()).stop(foreign);
        } finally {
            pool.shutdown();
        }
        verify(containerLauncher, times(1)).stop(idle);
        verify(containerLauncher, times(1)).stop(busy);
        verify(containerLauncher, times(1)).stop(foreign);
    }

    // Catches: an idle or busy environment of a closed account that keeps running, a removal that failed and is not
    // tried again, and another account's environment that goes with them.
    @Test
    void aPurgeStopsIdleAndBusyEnvironmentsOfItsAccountAndFailsWhileOneStays() {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction idleOwner = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction busyOwner = scopedFunction("111111111111", "eu-west-1", "1");
        LambdaFunction other = scopedFunction("222222222222", "us-east-1", "$LATEST");
        ContainerHandle idle = new ContainerHandle("purged-idle", "shared", null, ContainerState.WARM);
        ContainerHandle busy = new ContainerHandle("purged-busy", "shared", null, ContainerState.WARM);
        ContainerHandle foreign = new ContainerHandle("foreign", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(idle, busy, foreign);
        when(containerLauncher.isAlive(foreign)).thenReturn(true);
        // Lenient: strict stubs would fail the stop of the busy one when it comes before the stop of the idle one.
        lenient().doThrow(new IllegalStateException("removal failed")).doNothing().when(containerLauncher).stop(idle);
        try {
            pool.release(pool.acquire(idleOwner));
            assertSame(busy, pool.acquire(busyOwner));
            pool.release(pool.acquire(other));

            assertThrows(IllegalStateException.class, () -> pool.purgeAccount("111111111111"));
            verify(containerLauncher).stop(busy);
            pool.purgeAccount("111111111111");
            pool.release(busy);

            verify(containerLauncher, times(2)).stop(idle);
            verify(containerLauncher, times(1)).stop(busy);
            assertSame(foreign, pool.acquire(other));
            verify(containerLauncher, never()).stop(foreign);
        } finally {
            pool.shutdown();
        }
    }

    // Catches: a purge that ends while an environment of the account is still starting, and one that lets it stay.
    @Test
    void aPurgeFailsUntilAnEnvironmentThatWasStartingIsStopped() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = scopedFunction("111111111111", "us-east-1", "$LATEST");
        ContainerHandle late = new ContainerHandle("late", "shared", null, ContainerState.WARM);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        when(containerLauncher.launch(fn)).thenAnswer(invocation -> {
            assertTrue(finishLaunch.await(10, TimeUnit.SECONDS));
            return late;
        });
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000)).launch(fn);

            assertThrows(IllegalStateException.class, () -> pool.purgeAccount("111111111111"));
            finishLaunch.countDown();
            pool.release(call.get(5, TimeUnit.SECONDS));

            verify(containerLauncher).stop(late);
            pool.purgeAccount("111111111111");
        } finally {
            finishLaunch.countDown();
            pool.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"222222222222,us-east-1", "111111111111,eu-west-1"})
    void scopedDeletionRetriesOnlyItsOwnFailedRemoval(String account, String region) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction latest = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction other = scopedFunction(account, region, "$LATEST");
        ContainerHandle owned = new ContainerHandle("owned-retry", "shared", null, ContainerState.WARM);
        ContainerHandle foreign = new ContainerHandle("foreign-retry", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(owned, foreign);
        doThrow(new IllegalStateException("owned removal failed")).doNothing().when(containerLauncher).stop(owned);
        doThrow(new IllegalStateException("foreign removal failed")).doNothing().when(containerLauncher).stop(foreign);
        try {
            pool.destroyHandle(pool.acquire(latest));
            pool.destroyHandle(pool.acquire(other));

            pool.drainFunction(latest);

            verify(containerLauncher, times(2)).stop(owned);
            verify(containerLauncher, times(1)).stop(foreign);
            pool.drainFunction(latest);
            verify(containerLauncher, times(2)).stop(owned);
            verify(containerLauncher, times(1)).stop(foreign);
            pool.drainFunction(other);
            verify(containerLauncher, times(2)).stop(foreign);
        } finally {
            pool.shutdown();
        }
    }

    @ParameterizedTest
    @CsvSource({"222222222222,us-east-1", "111111111111,eu-west-1"})
    void scopedDeletionRetriesOnlyItsOwnFailedRemovals(String account, String region) {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction owner = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction other = scopedFunction(account, region, "$LATEST");
        ContainerHandle owned = new ContainerHandle("owned-retry", "shared", null, ContainerState.WARM);
        ContainerHandle foreign = new ContainerHandle("foreign-retry", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(owned, foreign);
        doThrow(new IllegalStateException("Owned removal failed")).doNothing().when(containerLauncher).stop(owned);
        doThrow(new IllegalStateException("Foreign removal failed")).doNothing().when(containerLauncher).stop(foreign);
        try {
            pool.release(pool.acquire(owner));
            pool.release(pool.acquire(other));
            pool.drainFunction(owner);
            pool.drainFunction(other);
            verify(containerLauncher, times(1)).stop(owned);
            verify(containerLauncher, times(1)).stop(foreign);

            pool.drainFunction(owner);
            verify(containerLauncher, times(2)).stop(owned);
            verify(containerLauncher, times(1)).stop(foreign);
            pool.drainFunction(owner);
            verify(containerLauncher, times(2)).stop(owned);
            pool.drainFunction(other);
            verify(containerLauncher, times(2)).stop(foreign);
        } finally {
            pool.shutdown();
        }
        verify(containerLauncher, times(2)).stop(owned);
        verify(containerLauncher, times(2)).stop(foreign);
    }

    @ParameterizedTest
    @CsvSource({"222222222222,us-east-1", "111111111111,eu-west-1"})
    void recreatedOwnerRetainsIdleWorkerWhenOtherOwnerIsAtItsCap(String account, String region) {
        WarmPool pool = buildPool(Optional.of(1), 0);
        pool.init();
        LambdaFunction owner = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction other = scopedFunction(account, region, "$LATEST");
        ContainerHandle original = new ContainerHandle("original", "shared", null, ContainerState.WARM);
        ContainerHandle foreign = new ContainerHandle("foreign", "shared", null, ContainerState.WARM);
        ContainerHandle recreated = new ContainerHandle("recreated", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(original, foreign, recreated);
        when(containerLauncher.isAlive(any())).thenReturn(true);
        try {
            pool.release(pool.acquire(owner));
            pool.drainFunction(owner);
            pool.release(pool.acquire(other));
            pool.release(pool.acquire(owner));

            verify(containerLauncher).stop(original);
            verify(containerLauncher, never()).stop(foreign);
            verify(containerLauncher, never()).stop(recreated);
            assertSame(foreign, pool.acquire(other));
            assertSame(recreated, pool.acquire(owner));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void ownedVersionsStillShareIdleCap() {
        WarmPool pool = buildPool(Optional.of(1), 0);
        pool.init();
        LambdaFunction latest = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "1");
        ContainerHandle first = new ContainerHandle("latest", "shared", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("version", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(first, second);
        try {
            pool.release(pool.acquire(latest));
            pool.release(pool.acquire(version));
            verify(containerLauncher, never()).stop(first);
            verify(containerLauncher).stop(second);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void globalIdleCapStillEvictsAcrossFunctionOwners() {
        WarmPool pool = buildPool(Optional.of(1), 1);
        pool.init();
        LambdaFunction owner = scopedFunction("111111111111", "us-east-1", "$LATEST");
        LambdaFunction other = scopedFunction("222222222222", "us-east-1", "$LATEST");
        ContainerHandle first = new ContainerHandle("owner", "shared", null, ContainerState.WARM);
        ContainerHandle second = new ContainerHandle("other", "shared", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(first, second);
        try {
            pool.release(pool.acquire(owner));
            pool.release(pool.acquire(other));
            verify(containerLauncher).stop(first);
            verify(containerLauncher, never()).stop(second);
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_keepsTheInitializedEnvironmentForTheNextAcquire() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        RuntimeApiServer server = mock(RuntimeApiServer.class);
        ContainerHandle environment = new ContainerHandle("cid-init", "snap-fn", server, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(environment);
        when(containerLauncher.isAlive(environment)).thenReturn(true);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        try {
            assertTrue(pool.initializeEnvironment(version, 5000));

            verify(server).awaitInitialization(5000);
            verify(containerLauncher, never()).stop(environment);
            assertSame(environment, pool.acquire(version));
            verify(containerLauncher, times(1)).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    /** Such a start lets every other launch go first, so the one a call makes for itself is there sooner. */
    @Test
    void aCallDoesNotWaitForAnEnvironmentThatStartsInTheBackground() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle background = initializing("cid-background", initialized);
        ContainerHandle own = new ContainerHandle("cid-own", "snap-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(background, own);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> start = threads.submit(() -> pool.initializeInBackground(version, 5000));
            verify(background.getRuntimeApiServer(), timeout(5000)).awaitInitialization(5000);

            assertSame(own, threads.submit(() -> pool.acquire(version)).get(5, TimeUnit.SECONDS));
            pool.keepOwn(own);
            assertFalse(pool.startsInBackground());

            initialized.countDown();
            assertTrue(start.get(5, TimeUnit.SECONDS));
            assertEquals(ContainerState.WARM, background.getState());
        } finally {
            initialized.countDown();
            pool.shutdown();
        }
    }

    @Test
    void whatStartsInTheBackgroundIsDroppedOnceNobodyWantsItOrThePoolStops() {
        ProvisionedConcurrencyPool provisioned = mock(ProvisionedConcurrencyPool.class);
        BackgroundLaunches background = mock(BackgroundLaunches.class);
        when(provisioned.background()).thenReturn(background);
        WarmPool pool = buildPool(Optional.empty(), 0, provisioned, 15);
        pool.init();
        AtomicBoolean unwanted = new AtomicBoolean();
        assertTrue(pool.startsInBackground());

        pool.inBackground(() -> { }, unwanted::get);

        ArgumentCaptor<BooleanSupplier> outdated = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(background).submit(any(), outdated.capture(), any());
        assertFalse(outdated.getValue().getAsBoolean());
        unwanted.set(true);
        assertTrue(outdated.getValue().getAsBoolean());
        unwanted.set(false);
        pool.shutdown();
        assertTrue(outdated.getValue().getAsBoolean());
    }

    @Test
    void initializeEnvironment_keepsTheEnvironmentOfOneVersionApartFromTheOthers() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        ContainerHandle initialized = new ContainerHandle("cid-v7", "snap-fn", mock(RuntimeApiServer.class),
                ContainerState.WARM);
        ContainerHandle other = new ContainerHandle("cid-v8", "snap-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(initialized, other);
        try {
            assertTrue(pool.initializeEnvironment(scopedFunction("111111111111", "us-east-1", "7"), 5000));

            assertSame(other, pool.acquire(scopedFunction("111111111111", "us-east-1", "8")));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_stopsTheEnvironmentWhoseInitFailedAndRethrows() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        RuntimeApiServer server = mock(RuntimeApiServer.class);
        ExecutionException failure = new ExecutionException(
                new IllegalStateException("Lambda runtime initialization failed"));
        doThrow(failure).when(server).awaitInitialization(anyLong());
        ContainerHandle broken = new ContainerHandle("cid-broken", "snap-fn", server, ContainerState.WARM);
        ContainerHandle fresh = new ContainerHandle("cid-fresh", "snap-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(broken, fresh);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        try {
            assertSame(failure, assertThrows(ExecutionException.class,
                    () -> pool.initializeEnvironment(version, 5000)));

            verify(containerLauncher).stop(broken);
            assertSame(fresh, pool.acquire(version));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_leavesNothingBehindWhenTheDockerBudgetIsFull() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        DockerCapacityExceededException full = new DockerCapacityExceededException("lambda", 2);
        ContainerHandle later = new ContainerHandle("cid-later", "snap-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenThrow(full).thenReturn(later);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        try {
            assertSame(full, assertThrows(DockerCapacityExceededException.class,
                    () -> pool.initializeEnvironment(version, 5000)));

            assertSame(later, pool.acquire(version));
        } finally {
            pool.shutdown();
        }
    }

    // Catches: the first environment of a SnapStart version, which runs the function's init code, starting while the
    // function's environment key is refused.
    @Test
    void initializeEnvironment_startsNothingWhileTheEnvironmentKeyIsRefused() {
        LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        when(keys.invocationRefusal(version)).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "the key is disabled", 502)));
        stubConfig(Optional.empty(), 0, 15);
        WarmPool pool = new WarmPool(new EnvironmentKeyCheckedLauncher(containerLauncher, keys), config, clock, null);
        pool.init();
        try {
            EnvironmentKeyRefusedException refused = assertThrows(EnvironmentKeyRefusedException.class,
                    () -> pool.initializeEnvironment(version, 5000));

            assertEquals("KMSDisabledException", refused.getErrorCode());
            verify(containerLauncher, never()).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void acquire_startsNothingWhileTheEnvironmentKeyIsRefusedAndStartsOnceItIsUsable() {
        LambdaEnvironmentKeyAuthorizer keys = mock(LambdaEnvironmentKeyAuthorizer.class);
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        when(keys.invocationRefusal(version)).thenReturn(
                Optional.of(new AwsException("KMSInvalidStateException", "pending deletion", 502)), Optional.empty());
        ContainerHandle started = new ContainerHandle("cid-started", "snap-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(version)).thenReturn(started);
        stubConfig(Optional.empty(), 0, 15);
        WarmPool pool = new WarmPool(new EnvironmentKeyCheckedLauncher(containerLauncher, keys), config, clock, null);
        pool.init();
        try {
            assertThrows(EnvironmentKeyRefusedException.class, () -> pool.acquire(version));
            verify(containerLauncher, never()).launch(any());

            assertSame(started, pool.acquire(version));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_startsNothingInEphemeralMode() throws Exception {
        WarmPool pool = buildPool();
        when(config.services().lambda().ephemeral()).thenReturn(true);
        pool.init();
        try {
            assertFalse(pool.initializeEnvironment(scopedFunction("111111111111", "us-east-1", "7"), 5000));

            verify(containerLauncher, never()).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_refusesToStartWhileTheExecutorIsStopping() {
        WarmPool pool = buildPool();
        pool.init();
        pool.beginTeardown();
        try {
            AwsException refused = assertThrows(AwsException.class,
                    () -> pool.initializeEnvironment(scopedFunction("111111111111", "us-east-1", "7"), 5000));

            assertEquals(409, refused.getHttpStatus());
            verify(containerLauncher, never()).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void acquireDuringAnEnvironmentInitWaitsForItAndTakesItInsteadOfStartingAnother() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        RuntimeApiServer server = mock(RuntimeApiServer.class);
        ContainerHandle environment = new ContainerHandle("cid-init", "snap-fn", server, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(environment);
        when(containerLauncher.isAlive(environment)).thenReturn(true);
        CountDownLatch initStarted = new CountDownLatch(1);
        CountDownLatch finishInit = new CountDownLatch(1);
        doAnswer(call -> {
            initStarted.countDown();
            assertTrue(finishInit.await(10, TimeUnit.SECONDS));
            return null;
        }).when(server).awaitInitialization(anyLong());
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> init = executor.submit(() -> pool.initializeEnvironment(version, 5000));
            assertTrue(initStarted.await(10, TimeUnit.SECONDS));
            Future<ContainerHandle> invocation = executor.submit(() -> pool.acquire(version));

            assertThrows(TimeoutException.class, () -> invocation.get(200, TimeUnit.MILLISECONDS));
            finishInit.countDown();

            assertTrue(init.get(10, TimeUnit.SECONDS));
            assertSame(environment, invocation.get(10, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).launch(any());
        } finally {
            finishInit.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    @Test
    void initializeEnvironment_doesNotStartASecondInitOfTheSameEnvironment() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        RuntimeApiServer server = mock(RuntimeApiServer.class);
        ContainerHandle environment = new ContainerHandle("cid-init", "snap-fn", server, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(environment);
        CountDownLatch initStarted = new CountDownLatch(1);
        CountDownLatch finishInit = new CountDownLatch(1);
        doAnswer(call -> {
            initStarted.countDown();
            assertTrue(finishInit.await(10, TimeUnit.SECONDS));
            return null;
        }).when(server).awaitInitialization(anyLong());
        LambdaFunction version = scopedFunction("111111111111", "us-east-1", "7");
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> first = executor.submit(() -> pool.initializeEnvironment(version, 5000));
            assertTrue(initStarted.await(10, TimeUnit.SECONDS));

            assertFalse(pool.initializeEnvironment(version, 5000));
            finishInit.countDown();

            assertTrue(first.get(10, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).launch(any());
        } finally {
            finishInit.countDown();
            executor.shutdownNow();
            pool.shutdown();
        }
    }

    private static LambdaFunction scopedFunction(String account, String region, String version) {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("shared");
        fn.setAccountId(account);
        fn.setVersion(version);
        fn.setFunctionArn("arn:aws:lambda:" + region + ":" + account + ":function:shared"
                + ("$LATEST".equals(version) ? "" : ":" + version));
        return fn;
    }

    /** A pool whose first container serves a call, while each further start waits for the latch. */
    private ContainerHandle busyWhileOthersStart(WarmPool pool, LambdaFunction fn, CountDownLatch finishStart,
                                                 ContainerHandle... started) {
        pool.init();
        ContainerHandle busy = new ContainerHandle("cid-busy", fn.getFunctionName(), null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(busy);
        assertSame(busy, pool.acquire(fn));
        AtomicInteger next = new AtomicInteger();
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            int number = next.getAndIncrement();
            assertTrue(finishStart.await(10, TimeUnit.SECONDS));
            return started[number];
        });
        lenient().when(containerLauncher.isAlive(any())).thenReturn(true);
        return busy;
    }

    private static ContainerHandle initializing(String id, CountDownLatch initialized) throws Exception {
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        lenient().doAnswer(invocation -> {
            assertTrue(initialized.await(10, TimeUnit.SECONDS));
            return null;
        }).when(runtime).awaitInitialization(anyLong());
        return new ContainerHandle(id, "burst-fn", runtime, ContainerState.WARM);
    }

    @Test
    void aCallTakesTheEnvironmentThatBecomesFreeWhileItsOwnStarts() throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch finishStart = new CountDownLatch(1);
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle own = initializing("cid-own", initialized);
        ContainerHandle busy = busyWhileOthersStart(pool, fn, finishStart, own);
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000).times(2)).launch(any());
            assertThrows(TimeoutException.class, () -> call.get(100, TimeUnit.MILLISECONDS));

            pool.release(busy);

            assertSame(busy, call.get(5, TimeUnit.SECONDS));
            assertEquals(ContainerState.BUSY, busy.getState());
            assertNull(pool.freedBefore(busy));
            finishStart.countDown();
            initialized.countDown();
            await().atMost(Duration.ofSeconds(5)).until(() -> own.getState() == ContainerState.WARM);
            assertSame(own, pool.acquire(fn));
            verify(containerLauncher, times(2)).launch(any());
            verify(containerLauncher, never()).stop(any());
        } finally {
            finishStart.countDown();
            initialized.countDown();
            pool.shutdown();
        }
    }

    /** A stack asks a function for its next custom resource while the handler that answered the last one is returning. */
    @Test
    void aCallThatComesAsTheLastOneEndsStartsNoEnvironment() throws Exception {
        WarmPool pool = buildPool();
        pool.freedFirstMillis = TimeUnit.SECONDS.toMillis(30);
        LambdaFunction fn = function("burst-fn");
        ContainerHandle other = initializing("cid-other", new CountDownLatch(0));
        ContainerHandle busy = busyWhileOthersStart(pool, fn, new CountDownLatch(0), other);
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            assertThrows(TimeoutException.class, () -> call.get(100, TimeUnit.MILLISECONDS));
            verify(containerLauncher, times(1)).launch(any());

            pool.release(busy);

            assertSame(busy, call.get(5, TimeUnit.SECONDS));
            assertEquals(ContainerState.BUSY, busy.getState());
            // Of another function none is at work that could become free, so its call starts one at once.
            assertSame(other, calls.submit(() -> pool.acquire(function("other-fn"))).get(5, TimeUnit.SECONDS));
            verify(containerLauncher, times(2)).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    @Test
    void anInterruptedCallLeavesTheEnvironmentThatEndsToTheNextOne() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        pool.freedFirstMillis = TimeUnit.SECONDS.toMillis(30);
        LambdaFunction fn = function("burst-fn");
        ContainerHandle busy = new ContainerHandle("cid-busy", "burst-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(busy);
        when(containerLauncher.isAlive(busy)).thenReturn(true);
        assertSame(busy, pool.acquire(fn));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            assertThrows(TimeoutException.class, () -> call.get(100, TimeUnit.MILLISECONDS));

            call.cancel(true);
            pool.release(busy);

            await().atMost(Duration.ofSeconds(5)).until(() -> busy.getState() == ContainerState.WARM);
            assertSame(busy, calls.submit(() -> pool.acquire(fn)).get(5, TimeUnit.SECONDS));
            verify(containerLauncher, times(1)).launch(any());
        } finally {
            pool.shutdown();
        }
    }

    /** The call has its own container then, and may leave it until the runtime has taken its invocation. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallWhoseEnvironmentInitializesHearsOfOneThatBecomesFree(boolean moves) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle own = initializing("cid-own", initialized);
        ContainerHandle busy = busyWhileOthersStart(pool, fn, new CountDownLatch(0), own);
        try {
            assertSame(own, pool.acquire(fn));
            CompletableFuture<ContainerHandle> freed = pool.freedBefore(own);
            assertFalse(freed.isDone());

            pool.release(busy);

            assertSame(busy, freed.get(5, TimeUnit.SECONDS));
            if (moves) {
                pool.leaveOwn(fn, own);
                assertEquals(ContainerState.BUSY, own.getState());
                initialized.countDown();
                await().atMost(Duration.ofSeconds(5)).until(() -> own.getState() == ContainerState.WARM);
                assertSame(own, pool.acquire(fn));
            } else {
                // Its runtime was quicker, so the other one goes into the pool after all.
                pool.keepOwn(own);
                assertEquals(ContainerState.WARM, busy.getState());
                assertSame(busy, pool.acquire(fn));
            }
            verify(containerLauncher, times(2)).launch(any());
        } finally {
            initialized.countDown();
            pool.shutdown();
        }
    }

    /** A call starts {@code own} and moves to {@code busy}, before or after its container has {@code started}. */
    private void moveAwayFrom(ContainerHandle own, ContainerHandle busy, boolean started, WarmPool pool, LambdaFunction fn,
                              ExecutorService calls) throws Exception {
        if (started) {
            assertSame(own, pool.acquire(fn));
            pool.release(busy);
            pool.leaveOwn(fn, own);
            return;
        }
        Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
        verify(containerLauncher, timeout(5000).times(2)).launch(any());
        pool.release(busy);
        assertSame(busy, call.get(5, TimeUnit.SECONDS));
    }

    /** Calls that keep coming while a slow runtime starts would otherwise start one environment after the other. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theNextCallTakesTheEnvironmentThatStartsForNobody(boolean started) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch finishStart = new CountDownLatch(started ? 0 : 1);
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle own = initializing("cid-own", initialized);
        ContainerHandle busy = busyWhileOthersStart(pool, fn, finishStart, own);
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            moveAwayFrom(own, busy, started, pool, fn, calls);

            Future<ContainerHandle> next = calls.submit(() -> pool.acquire(fn));
            finishStart.countDown();

            assertSame(own, next.get(5, TimeUnit.SECONDS));
            CompletableFuture<ContainerHandle> freed = pool.freedBefore(own);
            assertFalse(freed.isDone());
            pool.release(busy);
            assertSame(busy, freed.get(5, TimeUnit.SECONDS));
            verify(containerLauncher, times(2)).launch(any());
        } finally {
            finishStart.countDown();
            initialized.countDown();
            pool.shutdown();
        }
    }

    /** The failure is that of another call's start, so this one tries its own before it fails. */
    @Test
    void aCallStartsItsOwnEnvironmentWhenTheOneItHasTakenFails() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("burst-fn");
        ContainerHandle busy = new ContainerHandle("cid-busy", "burst-fn", null, ContainerState.WARM);
        ContainerHandle own = initializing("cid-own", new CountDownLatch(0));
        CountDownLatch failStart = new CountDownLatch(1);
        when(containerLauncher.launch(any())).thenReturn(busy).thenAnswer(invocation -> {
            assertTrue(failStart.await(10, TimeUnit.SECONDS));
            throw new IllegalStateException("Docker is busy");
        }).thenReturn(own);
        assertSame(busy, pool.acquire(fn));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            moveAwayFrom(null, busy, false, pool, fn, calls);
            Future<ContainerHandle> next = calls.submit(() -> pool.acquire(fn));
            assertThrows(TimeoutException.class, () -> next.get(100, TimeUnit.MILLISECONDS));
            verify(containerLauncher, times(2)).launch(any());

            failStart.countDown();

            assertSame(own, next.get(5, TimeUnit.SECONDS));
        } finally {
            failStart.countDown();
            pool.shutdown();
        }
    }

    /**
     * An update or a deletion. Nobody waits for that environment, so neither of them waits for its initialization, and no
     * later call runs in it.
     */
    @ParameterizedTest
    @CsvSource({"true, true", "true, false", "false, true", "false, false"})
    void aDrainEndsTheEnvironmentThatStartsForNobody(boolean started, boolean wholeFunction) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch finishStart = new CountDownLatch(started ? 0 : 1);
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle own = initializing("cid-own", initialized);
        ContainerHandle updated = initializing("cid-updated", initialized);
        ContainerHandle busy = busyWhileOthersStart(pool, fn, finishStart, own, updated);
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            moveAwayFrom(own, busy, started, pool, fn, calls);

            if (wholeFunction) {
                pool.drainFunction(fn);
            } else {
                pool.drainEnvironment(fn);
            }
            Future<ContainerHandle> next = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000).times(3)).launch(any());
            finishStart.countDown();

            assertSame(updated, next.get(5, TimeUnit.SECONDS));
            verify(containerLauncher, timeout(5000)).stop(own);
            verify(containerLauncher, never()).stop(updated);
        } finally {
            finishStart.countDown();
            initialized.countDown();
            pool.shutdown();
        }
    }

    /** However the call ended: a container handed to it now would never come back. */
    @ParameterizedTest
    @ValueSource(strings = {"keepOwn", "release", "destroyHandle"})
    void aCallThatHasEndedGetsNoFreedEnvironment(String end) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        ContainerHandle own = initializing("cid-own", new CountDownLatch(0));
        ContainerHandle busy = busyWhileOthersStart(pool, fn, new CountDownLatch(0), own);
        assertSame(own, pool.acquire(fn));
        CompletableFuture<ContainerHandle> freed = pool.freedBefore(own);
        switch (end) {
            case "keepOwn" -> pool.keepOwn(own);
            case "release" -> pool.release(own);
            default -> pool.destroyHandle(own);
        }

        pool.release(busy);

        assertFalse(freed.isDone());
        assertEquals(ContainerState.WARM, busy.getState());
        assertSame(busy, pool.acquire(fn));
        pool.shutdown();
    }

    @Test
    void theCallThatWaitsLongestGetsTheFirstFreedEnvironment() throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch finishStart = new CountDownLatch(1);
        CountDownLatch initialized = new CountDownLatch(1);
        ContainerHandle busy = busyWhileOthersStart(pool, fn, finishStart, initializing("cid-1", initialized),
                initializing("cid-2", initialized));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> first = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000).times(2)).launch(any());
            Future<ContainerHandle> second = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000).times(3)).launch(any());

            pool.release(busy);
            assertSame(busy, first.get(5, TimeUnit.SECONDS));
            assertFalse(second.isDone());
            pool.release(busy);
            assertSame(busy, second.get(5, TimeUnit.SECONDS));
        } finally {
            finishStart.countDown();
            initialized.countDown();
            pool.shutdown();
        }
    }

    /** New code or another version: neither may serve the call. */
    @ParameterizedTest
    @ValueSource(strings = {"drained", "another version"})
    void aFreedEnvironmentWithOtherCodeIsNotHandedOver(String other) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        LambdaFunction called = "drained".equals(other) ? fn : function("burst-fn");
        if (called != fn) {
            when(called.getVersion()).thenReturn("1");
        }
        CountDownLatch finishStart = new CountDownLatch(1);
        ContainerHandle own = initializing("cid-own", new CountDownLatch(0));
        ContainerHandle busy = busyWhileOthersStart(pool, fn, finishStart, own);
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            if ("drained".equals(other)) {
                pool.drainEnvironment(fn);
            }
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(called));
            verify(containerLauncher, timeout(5000).times(2)).launch(any());

            pool.release(busy);

            assertThrows(TimeoutException.class, () -> call.get(100, TimeUnit.MILLISECONDS));
            finishStart.countDown();
            assertSame(own, call.get(5, TimeUnit.SECONDS));
        } finally {
            finishStart.countDown();
            pool.shutdown();
        }
    }

    /** The call stays with the code it was started for, like one that an update finds running. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallFromBeforeADrainGetsNoEnvironmentFromAfterIt(boolean wholeFunction) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        CountDownLatch initialized = new CountDownLatch(0);
        ContainerHandle own = initializing("cid-own", initialized);
        ContainerHandle updated = initializing("cid-updated", initialized);
        busyWhileOthersStart(pool, fn, new CountDownLatch(0), own, updated);
        assertSame(own, pool.acquire(fn));

        if (wholeFunction) {
            pool.drainFunction(fn);
        } else {
            pool.drainEnvironment(fn);
        }
        assertSame(updated, pool.acquire(fn));
        pool.release(updated);

        assertFalse(pool.freedBefore(own).isDone());
        assertSame(updated, pool.acquire(fn));
        pool.shutdown();
    }

    /** Starts, initializations and calls of random length, so that environments become free at every step of a call. */
    @Test
    void manyCallsShareNoEnvironmentLoseNoneAndDontStartOneEach() throws Exception {
        WarmPool pool = buildPool(Optional.of(10_000), 0);
        pool.init();
        LambdaFunction fn = function("burst-fn");
        int atOnce = 32;
        RuntimeApiServer runtime = mock(RuntimeApiServer.class);
        doAnswer(invocation -> {
            TimeUnit.MILLISECONDS.sleep(20);
            return null;
        }).when(runtime).awaitInitialization(anyLong());
        AtomicInteger most = new AtomicInteger();
        Set<ContainerHandle> started = ConcurrentHashMap.newKeySet();
        Set<ContainerHandle> serving = ConcurrentHashMap.newKeySet();
        when(containerLauncher.launch(any())).thenAnswer(invocation -> {
            pause();
            ContainerHandle handle = new ContainerHandle("cid-" + UUID.randomUUID(), "burst-fn", runtime, ContainerState.WARM);
            started.add(handle);
            most.accumulateAndGet(started.size(), Math::max);
            return handle;
        });
        // Lenient, because on a busy machine every environment can go from one call to the next without ever being idle.
        lenient().when(containerLauncher.isAlive(any())).thenReturn(true);
        AtomicInteger moved = new AtomicInteger();
        List<Future<?>> calls = new ArrayList<>();
        try (ExecutorService callers = Executors.newFixedThreadPool(atOnce)) {
            for (int i = 0; i < 4_000; i++) {
                calls.add(callers.submit(() -> {
                    ContainerHandle handle = pool.acquire(fn);
                    CompletableFuture<ContainerHandle> freed = pool.freedBefore(handle);
                    if (freed != null) {
                        try {
                            ContainerHandle other = freed.get(random(), TimeUnit.MICROSECONDS);
                            pool.leaveOwn(fn, handle);
                            handle = other;
                            moved.incrementAndGet();
                        } catch (TimeoutException initialized) {
                            pool.keepOwn(handle);
                        }
                    }
                    assertTrue(serving.add(handle));
                    pause();
                    serving.remove(handle);
                    // Now and then a call leaves nothing to reuse, so that later ones have to start one again.
                    if (random() < 300) {
                        started.remove(handle);
                        pool.destroyHandle(handle);
                    } else {
                        pool.release(handle);
                    }
                    return null;
                }));
            }
            for (Future<?> call : calls) {
                call.get();
            }
            await().until(() -> started.stream().allMatch(handle -> handle.getState() == ContainerState.WARM));
            assertTrue(moved.get() > 0);
            // A call holds two for the moment in which it moves, so another one can find nothing and start one more.
            assertTrue(most.get() < 2 * atOnce, () -> most + " environments for " + atOnce + " calls at once");
        } finally {
            pool.shutdown();
        }
    }

    private static int random() {
        return ThreadLocalRandom.current().nextInt(1_000);
    }

    private static Object pause() throws InterruptedException {
        TimeUnit.MICROSECONDS.sleep(random());
        return null;
    }

    @Test
    void aStartThatFailsFailsItsCall() {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("burst-fn");
        IllegalStateException failure = new IllegalStateException("no image");
        when(containerLauncher.launch(any())).thenThrow(failure);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> pool.acquire(fn)));
        pool.shutdown();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aCallWhoseStartFailsWaitsForTheEnvironmentAtWork(boolean becomesFree) throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        pool.init();
        ContainerHandle busy = new ContainerHandle("cid-busy", "burst-fn", null, ContainerState.WARM);
        IllegalStateException failure = new IllegalStateException("Docker is busy");
        when(containerLauncher.launch(any())).thenReturn(busy).thenThrow(failure);
        assertSame(busy, pool.acquire(fn));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            assertThrows(TimeoutException.class, () -> call.get(100, TimeUnit.MILLISECONDS));

            if (becomesFree) {
                pool.release(busy);
                assertSame(busy, call.get(5, TimeUnit.SECONDS));
            } else {
                pool.destroyHandle(busy);
                assertSame(failure, assertThrows(ExecutionException.class, () -> call.get(5, TimeUnit.SECONDS)).getCause());
            }
        } finally {
            pool.shutdown();
        }
    }

    /** The calls look for the environment while its release is under way, when it is neither in use nor theirs yet. */
    @Test
    void callsWhoseStartFailsGetAnEnvironmentThatIsBeingReleased() throws Exception {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        pool.init();
        List<CompletableFuture<ContainerHandle>> waiting = new CopyOnWriteArrayList<>();
        ContainerHandle busy = new ContainerHandle("cid-busy", "burst-fn", null, ContainerState.WARM) {
            /** A release asks this first, so it goes on only when every call has looked several times. */
            @Override
            public boolean isFaulted() {
                if (!waiting.isEmpty()) {
                    await().during(Duration.ofMillis(200)).until(() -> waiting.stream().noneMatch(Future::isDone));
                }
                return false;
            }
        };
        when(containerLauncher.launch(any())).thenReturn(busy).thenThrow(new IllegalStateException("Docker is busy"));
        assertSame(busy, pool.acquire(fn));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            waiting.add(CompletableFuture.supplyAsync(() -> pool.acquire(fn), calls));
            waiting.add(CompletableFuture.supplyAsync(() -> pool.acquire(fn), calls));
            verify(containerLauncher, timeout(5_000).times(3)).launch(any());

            pool.release(busy);
            assertSame(busy, CompletableFuture.anyOf(waiting.get(0), waiting.get(1)).get(5, TimeUnit.SECONDS));
            waiting.removeIf(Future::isDone);
            assertEquals(1, waiting.size(), "one environment serves one call at a time");
            pool.release(busy);
            assertSame(busy, waiting.getFirst().get(5, TimeUnit.SECONDS));
        } finally {
            waiting.clear();
            pool.shutdown();
        }
    }

    private static Stream<RuntimeException> errorsOfTheApi() {
        return Stream.of(new DockerCapacityExceededException("lambda", 1),
                new AwsException("KMSDisabledException", "The key is disabled", 400));
    }

    @ParameterizedTest
    @MethodSource("errorsOfTheApi")
    void aCallThatLambdaRefusesDoesNotWaitForTheEnvironmentAtWork(RuntimeException refusal) {
        WarmPool pool = buildPool();
        LambdaFunction fn = function("burst-fn");
        pool.init();
        ContainerHandle busy = new ContainerHandle("cid-busy", "burst-fn", null, ContainerState.WARM);
        when(containerLauncher.launch(any())).thenReturn(busy).thenThrow(refusal);
        assertSame(busy, pool.acquire(fn));

        assertSame(refusal, assertThrows(RuntimeException.class, () -> pool.acquire(fn)));

        pool.release(busy);
        assertEquals(ContainerState.WARM, busy.getState());
        pool.shutdown();
    }

    /** From the launch to the end of the stop, also once the function is deleted. Another function's do not count. */
    @Test
    void aFunctionHoldsNetworkInterfacesUntilItsLastEnvironmentHasStopped() throws Exception {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("vpc-fn");
        LambdaFunction other = function("vpc-fn-2");
        when(containerLauncher.givesNetworkInterface(any())).thenReturn(true);
        ContainerHandle handle = new ContainerHandle("cid-vpc", "vpc-fn", null, ContainerState.WARM);
        CountDownLatch finishLaunch = new CountDownLatch(1);
        CountDownLatch finishStop = new CountDownLatch(1);
        when(containerLauncher.launch(fn)).thenAnswer(invocation -> {
            assertTrue(finishLaunch.await(10, TimeUnit.SECONDS));
            return handle;
        });
        doAnswer(invocation -> finishStop.await(10, TimeUnit.SECONDS)).when(containerLauncher).stop(handle);
        assertFalse(pool.holdsNetworkInterfaces(fn));
        try (ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ContainerHandle> call = calls.submit(() -> pool.acquire(fn));
            verify(containerLauncher, timeout(5000)).launch(fn);
            pool.drainFunction(fn);
            assertTrue(pool.holdsNetworkInterfaces(fn));
            assertFalse(pool.holdsNetworkInterfaces(other));

            finishLaunch.countDown();
            assertSame(handle, call.get(5, TimeUnit.SECONDS));
            assertTrue(pool.holdsNetworkInterfaces(fn));

            Future<?> end = calls.submit(() -> pool.release(handle));
            verify(containerLauncher, timeout(5000)).stop(handle);
            assertTrue(pool.holdsNetworkInterfaces(fn));
            finishStop.countDown();
            end.get(5, TimeUnit.SECONDS);
            assertFalse(pool.holdsNetworkInterfaces(fn));
        } finally {
            finishLaunch.countDown();
            finishStop.countDown();
            pool.shutdown();
        }
    }

    @Test
    void aFunctionWithoutNetworkInterfacesHoldsNone() {
        WarmPool pool = buildPool();
        pool.init();
        LambdaFunction fn = function("no-vpc-fn");
        when(containerLauncher.launch(fn))
                .thenReturn(new ContainerHandle("cid", "no-vpc-fn", null, ContainerState.WARM));
        pool.acquire(fn);

        assertFalse(pool.holdsNetworkInterfaces(fn));
        pool.shutdown();
    }
}
