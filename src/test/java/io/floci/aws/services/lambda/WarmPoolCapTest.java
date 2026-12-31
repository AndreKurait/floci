package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.LaunchActivity;
import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.TestTime;
import io.floci.aws.testing.TimelineDeadlineWaits;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What the pool does with the idle environments over {@code warm-pool-max-total} while containers of any service start.
 * The environment of function {@code n} is the {@code n}th that joined the pool, so the lowest numbers go first.
 */
@Timeout(60)
class WarmPoolCapTest {

    /** Two may wait over it. */
    private static final int CAP = 8;
    private static final Duration QUIET = Duration.ofNanos(WarmPool.QUIET_NANOS);
    private static final Duration LONGEST_WAIT = Duration.ofNanos(WarmPool.OVER_CAP_WAIT_NANOS);
    private static final Duration ONE_NANOSECOND = Duration.ofNanos(1);

    private final TestTime time = TestTime.create();
    private final LaunchActivity starts = new LaunchActivity(time::nanoTime);
    private final LambdaRuntimeLauncher launcher = mock(LambdaRuntimeLauncher.class);
    private final Map<Integer, ContainerHandle> environments = new ConcurrentHashMap<>();
    /** The functions whose environments are being stopped, or are, in this order. */
    private final List<Integer> stopped = new CopyOnWriteArrayList<>();
    /** What the stop of a function's environment waits for. */
    private final Map<Integer, CountDownLatch> hanging = new ConcurrentHashMap<>();
    /** The functions whose environment's first stop ends in an error of the JVM. */
    private final Set<Integer> failing = ConcurrentHashMap.newKeySet();
    private final List<CountDownLatch> startsUnderWay = new CopyOnWriteArrayList<>();
    private WarmPool pool;

    @AfterEach
    void endAll() {
        startsUnderWay.forEach(CountDownLatch::countDown);
        hanging.values().forEach(CountDownLatch::countDown);
        pool.shutdown();
    }

    private void usePool(int cap) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.LambdaServiceConfig lambda = mock(EmulatorConfig.LambdaServiceConfig.class);
        when(config.services()).thenReturn(services);
        when(services.lambda()).thenReturn(lambda);
        when(lambda.warmPoolMaxPerFunction()).thenReturn(Optional.empty());
        when(lambda.warmPoolMaxTotal()).thenReturn(cap);
        when(lambda.containerDrainTimeoutSeconds()).thenReturn(15);
        when(lambda.preInitializedFunctions()).thenReturn(Optional.empty());
        when(launcher.isAlive(any())).thenReturn(true);
        when(launcher.launch(any())).thenAnswer(launch -> {
            String name = launch.<LambdaFunction>getArgument(0).getFunctionName();
            ContainerHandle environment = new ContainerHandle("environment-" + name, name, null, ContainerState.COLD);
            environments.put(Integer.valueOf(name), environment);
            return environment;
        });
        doAnswer(stop -> {
            Integer function = Integer.valueOf(stop.<ContainerHandle>getArgument(0).getFunctionName());
            stopped.add(function);
            if (failing.remove(function)) {
                throw new StackOverflowError("thrown by the test");
            }
            CountDownLatch end = hanging.get(function);
            return end == null || end.await(30, TimeUnit.SECONDS);
        }).when(launcher).stop(any());
        pool = new WarmPool(launcher, config, new TickingClock(), null, new TimelineDeadlineWaits(time));
        pool.starts = starts;
    }

    private static LambdaFunction function(int number) {
        LambdaFunction function = new LambdaFunction();
        function.setFunctionName(String.valueOf(number));
        return function;
    }

    /** Has the environments of these functions join the pool, one after the other. */
    private void join(int first, int last) {
        IntStream.rangeClosed(first, last).forEach(number -> pool.release(pool.acquire(function(number))));
    }

    /** Begins the start of a container of whatever service. */
    private void beginStart() throws InterruptedException {
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        startsUnderWay.add(end);
        Thread.ofVirtual().start(() -> starts.track(() -> {
            begun.countDown();
            return assertDoesNotThrow(() -> end.await(30, TimeUnit.SECONDS));
        }));
        assertTrue(begun.await(5, TimeUnit.SECONDS));
    }

    private void endStarts() {
        startsUnderWay.forEach(CountDownLatch::countDown);
        await().until(() -> !starts.isUnderWay());
    }

    private void assertStopped(Integer... functions) {
        await().atMost(Duration.ofSeconds(5)).until(() -> stopped.size() >= functions.length);
        assertNoneStoppedBut(functions);
    }

    /** Waits for ten looks at the pool. */
    private void assertNoneStoppedBut(Integer... functions) {
        assertDoesNotThrow(() -> Thread.sleep(200));
        assertEquals(List.of(functions), stopped.stream().sorted().toList());
    }

    // Catches: an idle environment stopped beside a container that starts, so that Docker makes that one wait.
    @Test
    void whatIsOverTheCapIsStoppedOnceNoContainerStarts() throws Exception {
        usePool(CAP);
        beginStart();

        join(1, CAP + 2);
        assertNoneStoppedBut();
        endStarts();
        time.advance(QUIET.minus(ONE_NANOSECOND));
        assertNoneStoppedBut();
        time.advance(ONE_NANOSECOND);

        assertStopped(1, 2);
        assertSame(environments.get(3), pool.acquire(function(3)));
    }

    @Test
    void withoutAStartTheOldestIsStoppedAtOnce() {
        usePool(CAP);

        join(1, CAP + 1);

        assertStopped(1);
    }

    // Catches: a pool that grows as long as containers start, until memory, ports or the network are full.
    @Test
    void oneMoreThanMayWaitIsStoppedAtOnce() throws Exception {
        usePool(CAP);
        beginStart();

        join(1, CAP + 3);

        assertStopped(1);
        join(CAP + 4, CAP + 4);
        assertStopped(1, 2);
    }

    // Catches: a container that is started again and again and keeps the pool over its cap for good.
    @Test
    void aStartThatNeverEndsHoldsTheStopsUpForSoLongAndTheNextOneAgain() throws Exception {
        usePool(CAP);
        beginStart();
        join(1, CAP + 2);

        time.advance(LONGEST_WAIT.minus(ONE_NANOSECOND));
        assertNoneStoppedBut();
        time.advance(ONE_NANOSECOND);
        assertStopped(1, 2);

        join(CAP + 3, CAP + 3);
        time.advance(LONGEST_WAIT.minus(ONE_NANOSECOND));
        assertNoneStoppedBut(1, 2);
        time.advance(ONE_NANOSECOND);
        assertStopped(1, 2, 3);
    }

    // Catches: a call that starts an environment although one of its function is still there, waiting for its stop.
    @Test
    void aCallTakesAnEnvironmentThatWaitsForItsStop() throws Exception {
        usePool(CAP);
        beginStart();
        join(1, CAP + 2);

        assertSame(environments.get(1), pool.acquire(function(1)));
        endStarts();
        time.advance(QUIET);

        assertStopped(2);
        verify(launcher, times(CAP + 2)).launch(any());
    }

    // Catches: the stops of a whole burst beside a container that starts just after they began.
    @Test
    void aStartInTheMiddleMeetsFourStopsAtMost() throws Exception {
        int cap = 24;
        usePool(cap);
        IntStream.rangeClosed(1, 4).forEach(number -> hanging.put(number, new CountDownLatch(1)));
        beginStart();
        join(1, cap + 6);
        endStarts();
        time.advance(QUIET);
        assertStopped(1, 2, 3, 4);

        beginStart();
        hanging.values().forEach(CountDownLatch::countDown);
        time.advance(QUIET);
        assertNoneStoppedBut(1, 2, 3, 4);
        endStarts();
        time.advance(QUIET);

        assertStopped(1, 2, 3, 4, 5, 6);
    }

    // Catches: a pool that Docker's silence on one stop leaves without any bound.
    @Test
    void aStopThatHangsLeavesTheBoundInNumber() {
        usePool(CAP);
        hanging.put(1, new CountDownLatch(1));
        join(1, CAP + 1);
        assertStopped(1);

        join(CAP + 2, CAP + 3);
        assertNoneStoppedBut(1);
        join(CAP + 4, CAP + 4);
        assertStopped(1, 2);
        hanging.get(1).countDown();

        assertStopped(1, 2, 3, 4);
    }

    // Catches: a pool that stays over its cap until the next reset because the thread that stops has ended.
    @Test
    void theStopsGoOnAfterOneThatFails() {
        usePool(CAP);
        failing.add(1);
        join(1, CAP + 1);
        assertStopped(1);

        join(CAP + 2, CAP + 2);

        assertStopped(1, 2);
    }

    @Test
    void aDeletionStopsTheEnvironmentOfItsFunctionAloneAndOnce() throws Exception {
        usePool(CAP);
        beginStart();
        join(1, CAP + 2);

        pool.drainFunction(function(1));
        assertNoneStoppedBut(1);
        endStarts();
        time.advance(QUIET);

        assertStopped(1, 2);
    }

    // Catches: a stop beside the drain, or a pool that goes over its cap for good after a reset.
    @Test
    void aDrainEndsTheWaitAndTheNextPoolBeginsItsOwn() throws Exception {
        usePool(CAP);
        beginStart();
        join(1, CAP + 2);

        pool.beginTeardown();
        endStarts();
        time.advance(QUIET);
        assertNoneStoppedBut();
        pool.stopManagedContainers();
        assertStopped(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);

        pool.afterReset();
        stopped.clear();
        beginStart();
        join(1, CAP + 2);
        assertNoneStoppedBut();
        endStarts();
        time.advance(QUIET);
        assertStopped(1, 2);
    }

    /** A quarter of such a cap is less than one environment. */
    @ParameterizedTest
    @ValueSource(ints = {1, 3})
    void nothingWaitsOverASmallCap(int cap) throws Exception {
        usePool(cap);
        beginStart();

        join(1, cap + 1);

        assertStopped(1);
    }

    @Test
    void withoutACapEveryEnvironmentStays() {
        usePool(0);

        join(1, 20);

        assertNoneStoppedBut();
        assertFalse(starts.isUnderWay());
    }

    /** Gives each environment that joins the pool a later time than the one before. */
    private static final class TickingClock extends Clock {

        private final AtomicLong millis = new AtomicLong();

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
            return Instant.ofEpochMilli(millis.incrementAndGet());
        }
    }
}
