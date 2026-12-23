package io.floci.aws.core.common.concurrent;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResetGateTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER = "222222222222";

    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final CountDownLatch inside = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);

    @AfterEach
    void stop() {
        finish.countDown();
        executor.shutdownNow();
    }

    @Test
    void aClosedGateRefusesNewWorkUntilItOpens() {
        ResetGate gate = new ResetGate("Example");

        gate.close();
        assertEquals("Floci's state is being reset. Try again.", assertUnavailable(() -> gate.call(ACCOUNT, () -> 1)));
        gate.open();

        assertEquals(1, gate.call(ACCOUNT, () -> 1));
    }

    @Test
    void closingWaitsForTheWorkInsideWhichMayGoOn() throws Exception {
        ResetGate gate = new ResetGate("Example", Duration.ofSeconds(10));
        Future<Integer> work = executor.submit(() -> gate.call(ACCOUNT, () -> {
            await();
            return gate.call(OTHER, () -> 2);
        }));
        assertTrue(inside.await(5, TimeUnit.SECONDS));

        Future<?> closing = executor.submit(gate::close);
        assertThrows(TimeoutException.class, () -> closing.get(100, TimeUnit.MILLISECONDS));
        assertUnavailable(() -> gate.call(ACCOUNT, () -> 3));
        finish.countDown();

        closing.get(5, TimeUnit.SECONDS);
        assertEquals(2, work.get(5, TimeUnit.SECONDS));
    }

    @Test
    void closingFailsWhenTheWorkInsideTakesTooLongAndLeavesTheGateClosed() throws Exception {
        ResetGate gate = new ResetGate("Example", Duration.ofMillis(50));
        executor.submit(() -> gate.call(ACCOUNT, () -> {
            await();
            return null;
        }));
        assertTrue(inside.await(5, TimeUnit.SECONDS));

        assertEquals("Work on Example resources is still in progress. Retry the reset.", assertUnavailable(gate::close));
        assertUnavailable(() -> gate.call(OTHER, () -> 1));
    }

    @Test
    void theWorkOfOneAccountIsWaitedForApartFromTheOthers() throws Exception {
        ResetGate gate = new ResetGate("Example", Duration.ofMillis(50));
        executor.submit(() -> gate.call(OTHER, () -> gate.call(ACCOUNT, () -> {
            await();
            return null;
        })));
        assertTrue(inside.await(5, TimeUnit.SECONDS));

        assertFalse(gate.awaitWork(ACCOUNT::equals), "work nested in another account's counts");
        assertTrue(gate.awaitWork("333333333333"::equals));
    }

    @Test
    void workHandedToAnotherThreadIsInsideUntilItsPassIsClosed() throws Exception {
        ResetGate gate = new ResetGate("Example", Duration.ofMillis(50));
        ResetGate.Pass pass = gate.enter(ACCOUNT);

        assertTrue(gate.isWorking(ACCOUNT));
        assertUnavailable(gate::close);
        assertUnavailable(() -> gate.enter(ACCOUNT));
        assertEquals(1, executor.submit(() -> pass.call(() -> gate.call(OTHER, () -> 1))).get(5, TimeUnit.SECONDS));
        pass.close();
        pass.close();

        assertFalse(gate.isWorking(ACCOUNT));
        gate.close();
    }

    // Catches: a request let in before the account was closed that starts a container after its purge.
    @Test
    void aClosedAccountsWorkEndsFirstAndNoneBeginsUntilAResetForgetsIt() {
        ResetGate gate = new ResetGate("Example", Duration.ofMillis(50));
        ResetGate.Pass pass = gate.enter(ACCOUNT);

        assertThrows(IllegalStateException.class, () -> gate.closeAccount(ACCOUNT));
        assertEquals(1, pass.call(() -> gate.call(ACCOUNT, () -> 1)));
        pass.close();
        gate.closeAccount(ACCOUNT);

        assertEquals("AccessDeniedException",
                assertThrows(AwsException.class, () -> gate.enter(ACCOUNT)).getErrorCode());
        assertEquals(1, gate.call(OTHER, () -> 1));
        gate.close();
        gate.open();
        assertThrows(AwsException.class, () -> gate.enter(ACCOUNT));
        gate.openAccounts();
        assertEquals(1, gate.call(ACCOUNT, () -> 1));
    }

    @Test
    void workThatFailsIsOver() {
        ResetGate gate = new ResetGate("Example", Duration.ofMillis(50));

        assertThrows(IllegalStateException.class, () -> gate.call(ACCOUNT, () -> {
            throw new IllegalStateException("failed");
        }));

        gate.close();
        assertUnavailable(() -> gate.call(ACCOUNT, () -> 1));
    }

    private void await() {
        inside.countDown();
        try {
            assertTrue(finish.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String assertUnavailable(Runnable work) {
        AwsException refused = assertThrows(AwsException.class, work::run);
        assertEquals("ServiceUnavailable", refused.getErrorCode());
        assertEquals(503, refused.getHttpStatus());
        return refused.getMessage();
    }
}
