package io.floci.aws.services.lambda;

import io.floci.aws.core.common.concurrent.DeadlineWaits;
import io.floci.aws.core.common.docker.LaunchActivity;
import io.floci.aws.testing.ThreadStates;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** On a clock that only moves while a launch waits for its turn. */
class BackgroundLaunchesTest {

    private static final long SECOND = TimeUnit.SECONDS.toNanos(1);

    private long now;
    private Runnable meanwhile = () -> { };
    private final LaunchActivity activity = new LaunchActivity(() -> now);
    private final BackgroundLaunches launches = new BackgroundLaunches(activity, new DeadlineWaits() {
        @Override
        public long nanoTime() {
            return now;
        }

        @Override
        public <T> T get(Future<T> future, long timeoutNanos) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean await(CountDownLatch latch, long timeoutNanos) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void waitOn(Object monitor, long timeoutNanos) {
            now += timeoutNanos;
            meanwhile.run();
        }
    }, 1);

    @Test
    void aLaunchBeginsOnceTheOthersHaveLeftDockerAloneForTwoSeconds() throws Exception {
        launchOfAnotherService();
        meanwhile = () -> {
            if (now <= 5 * SECOND) {
                launchOfAnotherService();
            }
        };

        try (BackgroundLaunches.Turn turn = launches.await(() -> false)) {
            assertNotNull(turn);
            assertEquals(7 * SECOND, now);
        }
    }

    @Test
    void withoutAnotherLaunchItBeginsAtOnce() throws Exception {
        try (BackgroundLaunches.Turn turn = launches.await(() -> false)) {
            assertNotNull(turn);
            assertEquals(0, now);
        }
    }

    @Test
    void aLaunchWaitsNoLongerThanTwoMinutesForOthers() throws Exception {
        meanwhile = this::launchOfAnotherService;
        launchOfAnotherService();

        try (BackgroundLaunches.Turn turn = launches.await(() -> false)) {
            assertNotNull(turn);
            assertEquals(120 * SECOND, now);
        }
    }

    @Test
    void oneThatNobodyWantsAnyMoreGetsNoTurn() throws Exception {
        launchOfAnotherService();
        meanwhile = this::launchOfAnotherService;

        assertNull(launches.await(() -> now >= SECOND));

        assertEquals(SECOND, now);
        meanwhile = () -> { };
        now += 2 * SECOND;
        try (BackgroundLaunches.Turn next = launches.await(() -> false)) {
            assertNotNull(next, "it left its place to the next one");
        }
    }

    /** The first ones to be asked for are those of the stacks that came first. */
    @Test
    void theyBeginInTheOrderInWhichTheyWereAskedFor() throws Exception {
        List<Integer> begun = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(20);
        BackgroundLaunches ordered = new BackgroundLaunches(new LaunchActivity(System::nanoTime), DeadlineWaits.SYSTEM, 1);
        BackgroundLaunches.Turn first = ordered.await(() -> false);
        for (int number = 0; number < 20; number++) {
            int launch = number;
            Thread waiting = Thread.ofPlatform().daemon().start(() -> {
                try (BackgroundLaunches.Turn turn = ordered.await(() -> false)) {
                    begun.add(launch);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                done.countDown();
            });
            ThreadStates.awaitParkedOrDone(waiting);
        }

        first.close();

        assertTrue(done.await(10, TimeUnit.SECONDS));
        assertEquals(IntStream.range(0, 20).boxed().toList(), begun);
    }

    @Test
    void theyTakeTurnsAndHoldUpNoOther() throws Exception {
        BackgroundLaunches.Turn first = launches.await(() -> false);
        launchOfAnotherService();
        assertTrue(activity.quietFor(SECOND), "the thread of a background launch");

        assertNull(launches.await(() -> now >= 10 * SECOND), "the only place is taken");
        first.close();

        assertNotNull(launches.await(() -> false));
        assertEquals(10 * SECOND, now);
    }

    @Test
    void afterItsTurnAThreadLaunchesForOthersAgain() throws Exception {
        launches.await(() -> false).close();

        launchOfAnotherService();

        assertFalse(activity.quietFor(1));
    }

    private void launchOfAnotherService() {
        activity.track(() -> null);
    }
}
