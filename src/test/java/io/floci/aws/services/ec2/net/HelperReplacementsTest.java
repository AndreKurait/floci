package io.floci.aws.services.ec2.net;

import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HelperReplacementsTest {
    private static final String OWNER = "network interface eni-1 of the load balancer under test";
    private static final Duration LONG = Duration.ofHours(1);

    private final Semaphore tried = new Semaphore(0);
    private final AtomicReference<HelperReplacements.Replacement> attempt = new AtomicReference<>(() -> true);

    private static HelperReplacements upTo(int attempts, Duration lasting) {
        return new HelperReplacements(Collections.nCopies(attempts, Duration.ofMillis(20)), lasting);
    }

    private void stop(HelperReplacements replacements, String helper) {
        replacements.stopped("eni-1", OWNER, helper, "it did not answer", () -> {
            try {
                return attempt.get().make();
            } finally {
                tried.release();
            }
        });
    }

    private void awaitAttempts(int count) {
        try {
            assertTrue(tried.tryAcquire(count, 10, TimeUnit.SECONDS), "not tried");
            assertFalse(tried.tryAcquire(200, TimeUnit.MILLISECONDS), "tried once more");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** As below, once the line that starts with {@code last} is there, too. */
    private static List<String> logged(String last, Runnable work) {
        return logged(() -> LogCapture.awaitRecord(HelperReplacements.class, Duration.ofSeconds(10),
                line -> LogCapture.formatted(line).startsWith(last) && ofThisTest(line), () -> {
                    work.run();
                    return null;
                }));
    }

    private static List<String> logged(Runnable work) {
        return LogCapture.capture(HelperReplacements.class, work).stream()
                .filter(HelperReplacementsTest::ofThisTest)
                .map(line -> line.getLevel() + " " + LogCapture.formatted(line)).toList();
    }

    private static boolean ofThisTest(LogRecord line) {
        return LogCapture.formatted(line).contains(OWNER);
    }

    @Test
    void aStoppedHelperIsMadeAnewOnce() {
        HelperReplacements replacements = upTo(3, LONG);

        List<String> logged = logged("Made a new network helper", () -> {
            stop(replacements, "helper-1");
            awaitAttempts(1);
        });

        // The attempt has its own thread, so either line may be the first.
        assertEquals(2, logged.size(), logged::toString);
        assertEquals(Set.of("WARN Stopped network helper helper-1 of " + OWNER
                + ", which did not take its rules: it did not answer. Floci makes a new one",
                "INFO Made a new network helper for " + OWNER), Set.copyOf(logged));
    }

    /** Catches: a helper that nobody can make being tried for ever, and a warning for each try. */
    @Test
    void theAttemptsEnd() {
        HelperReplacements replacements = upTo(3, LONG);
        attempt.set(() -> {
            throw new IllegalStateException("no address");
        });

        List<String> logged = logged("No network helper", () -> {
            stop(replacements, "helper-1");
            awaitAttempts(3);
        });

        String failed = "INFO Could not make a new network helper for " + OWNER + " yet: no address";
        assertEquals(List.of(failed, failed, failed, "ERROR No network helper for " + OWNER
                + ": Floci has tried 3 times to make one that lasts, and tries no more"),
                logged.stream().filter(line -> !line.startsWith("WARN ")).toList());
        assertEquals(5, logged.size());
    }

    /** Catches: a helper that is stopped as soon as it runs, made for ever because every attempt succeeds. */
    @Test
    void helpersThatDoNotLastShareTheAttempts() {
        HelperReplacements replacements = upTo(2, LONG);

        List<String> logged = logged("No network helper", () -> {
            for (String helper : List.of("helper-1", "helper-2")) {
                stop(replacements, helper);
                awaitAttempts(1);
            }
            stop(replacements, "helper-3");
            awaitAttempts(0);
        });

        assertEquals(1, logged.stream().filter(line -> line.startsWith("WARN ")).count(), logged::toString);
        assertEquals(1, logged.stream().filter(line -> line.startsWith("ERROR ")).count(), logged::toString);
        // What its owner makes after that has the attempts of a new one.
        stop(replacements, "helper-4");
        awaitAttempts(1);
    }

    @Test
    void aHelperThatHasLastedHasAllAttemptsAgain() {
        HelperReplacements replacements = upTo(1, Duration.ZERO);

        for (String helper : List.of("helper-1", "helper-2", "helper-3")) {
            stop(replacements, helper);
            awaitAttempts(1);
        }
    }

    @Test
    void whatIsNotNeededAnyMoreIsNotMade() {
        HelperReplacements replacements = upTo(3, LONG);
        attempt.set(() -> false);

        List<String> logged = logged(() -> {
            stop(replacements, "helper-1");
            awaitAttempts(1);
        });

        assertEquals(1, logged.size(), logged::toString);
    }

    /** Catches: a new helper that is stopped before the attempt that made it has returned, and stays stopped. */
    @Test
    void aNewHelperThatIsStoppedDuringItsAttemptIsMadeAnewToo() {
        HelperReplacements replacements = upTo(3, LONG);
        attempt.set(() -> {
            attempt.set(() -> true);
            stop(replacements, "helper-2");
            return true;
        });

        stop(replacements, "helper-1");

        awaitAttempts(2);
    }
}
