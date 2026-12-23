package io.floci.aws.services.lambda;

import io.floci.aws.core.common.docker.LaunchActivity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackgroundLaunchesTest {

    private final AtomicLong now = new AtomicLong();
    private final LaunchActivity activity = new LaunchActivity();
    private final BackgroundLaunches launches = new BackgroundLaunches(activity, now::get, 1);
    private final BlockingQueue<Integer> begun = new LinkedBlockingQueue<>();
    private final CountDownLatch otherEnds = new CountDownLatch(1);

    @AfterEach
    void endTheOtherLaunch() {
        otherEnds.countDown();
    }

    @Test
    void aLaunchBeginsOnceNoOtherIsUnderWay() throws Exception {
        beginOther();
        submit(1);
        assertNull(begun.poll(200, TimeUnit.MILLISECONDS));

        otherEnds.countDown();

        assertEquals(1, begun.poll(5, TimeUnit.SECONDS));
    }

    @Test
    void aLaunchWaitsNoLongerThanTwoMinutesForOthers() throws Exception {
        beginOther();
        submit(1);
        now.addAndGet(BackgroundLaunches.MAX_WAIT_NANOS - 1);
        assertNull(begun.poll(200, TimeUnit.MILLISECONDS));

        now.addAndGet(1);

        assertEquals(1, begun.poll(5, TimeUnit.SECONDS));
    }

    /** The first ones to be asked for are those of the stacks that came first. */
    @Test
    void theyBeginInTheOrderInWhichTheyWereAskedFor() throws Exception {
        beginOther();
        IntStream.range(0, 20).forEach(this::submit);

        otherEnds.countDown();

        await().atMost(Duration.ofSeconds(5)).until(() -> begun.size() == 20);
        assertEquals(IntStream.range(0, 20).boxed().toList(), List.copyOf(begun));
    }

    @Test
    void noMoreRunAtOnceThanThereArePlaces() throws Exception {
        CountDownLatch firstEnds = new CountDownLatch(1);
        launches.submit(() -> {
            begun.add(1);
            assertDoesNotThrow(() -> firstEnds.await(30, TimeUnit.SECONDS));
            throw new IllegalStateException("one that fails gives its place back, too");
        }, () -> false, () -> { });
        submit(2);
        assertEquals(1, begun.poll(5, TimeUnit.SECONDS));
        assertNull(begun.poll(200, TimeUnit.MILLISECONDS));

        firstEnds.countDown();

        // Awaitility throws here what a thread did not catch: a launch that fails is logged instead.
        await().atMost(Duration.ofSeconds(5)).until(() -> begun.contains(2));
    }

    @Test
    void oneThatNobodyWantsAnyMoreIsDroppedWhereverItWaits() throws Exception {
        beginOther();
        AtomicBoolean outdated = new AtomicBoolean();
        CountDownLatch dropped = new CountDownLatch(1);
        submit(1);
        launches.submit(() -> begun.add(2), outdated::get, dropped::countDown);
        assertFalse(dropped.await(100, TimeUnit.MILLISECONDS));

        outdated.set(true);

        assertTrue(dropped.await(5, TimeUnit.SECONDS));
        otherEnds.countDown();
        assertEquals(1, begun.poll(5, TimeUnit.SECONDS));
        assertNull(begun.poll(200, TimeUnit.MILLISECONDS));
    }

    @Test
    void whatALaunchAsksDockerForCountsAsInTheBackground() throws Exception {
        CountDownLatch checked = new CountDownLatch(1);
        launches.submit(() -> activity.track(() -> {
            assertFalse(activity.isUnderWay());
            checked.countDown();
            return null;
        }), () -> false, () -> { });

        assertTrue(checked.await(5, TimeUnit.SECONDS));
    }

    private void submit(int number) {
        launches.submit(() -> begun.add(number), () -> false, () -> { });
    }

    /** Begins a launch that somebody waits for. It goes on until {@link #otherEnds}. */
    private void beginOther() throws InterruptedException {
        CountDownLatch underWay = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> activity.track(() -> {
            underWay.countDown();
            return assertDoesNotThrow(() -> otherEnds.await(30, TimeUnit.SECONDS));
        }));
        assertTrue(underWay.await(5, TimeUnit.SECONDS));
    }
}
