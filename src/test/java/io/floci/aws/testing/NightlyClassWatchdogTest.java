package io.floci.aws.testing;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.TestDescriptor;
import org.junit.platform.engine.TestExecutionResult;
import org.junit.platform.engine.TestSource;
import org.junit.platform.engine.UniqueId;
import org.junit.platform.engine.support.descriptor.AbstractTestDescriptor;
import org.junit.platform.engine.support.descriptor.ClassSource;
import org.junit.platform.engine.support.descriptor.MethodSource;
import org.junit.platform.launcher.TestIdentifier;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NightlyClassWatchdogTest {

    private static final Duration LIMIT = Duration.ofMinutes(20);
    private static final String SLOW = "io.floci.aws.services.msk.MskScramDockerNightlyIntegrationTest";
    private static final String QUICK = "io.floci.aws.services.ssm.SsmSessionManagerDockerNightlyIntegrationTest";

    private final AtomicLong nanos = new AtomicLong();
    private final List<NightlyClassWatchdog.Hang> hangs = new ArrayList<>();
    private NightlyClassWatchdog watchdog;

    @BeforeEach
    void startThePlan() {
        watchdog = new NightlyClassWatchdog(LIMIT, Duration.ofHours(1), nanos::get, hangs::add);
        watchdog.testPlanExecutionStarted(null);
    }

    @AfterEach
    void finishThePlan() {
        watchdog.testPlanExecutionFinished(null);
    }

    @Test
    void aClassOverTheLimitIsNamedAndReportedOnce() {
        watchdog.executionStarted(classNamed(SLOW));
        advance(Duration.ofMinutes(21));

        watchdog.check();
        watchdog.check();

        assertEquals(1, hangs.size());
        assertEquals(SLOW, hangs.get(0).className());
        assertTrue(hangs.get(0).reason().contains("21 minutes"), hangs.get(0).reason());
    }

    @Test
    void theOldestRunningClassIsTheOneNamed() {
        watchdog.executionStarted(classNamed(SLOW));
        advance(Duration.ofMinutes(10));
        watchdog.executionStarted(classNamed(QUICK));
        advance(Duration.ofMinutes(11));

        watchdog.check();

        assertEquals(SLOW, hangs.get(0).className());
    }

    @Test
    void classesThatFinishInTimeAreNeverReported() {
        TestIdentifier slow = classNamed(SLOW);
        watchdog.executionStarted(slow);
        advance(Duration.ofMinutes(19));
        watchdog.check();
        watchdog.executionFinished(slow, TestExecutionResult.successful());
        TestIdentifier quick = classNamed(QUICK);
        watchdog.executionStarted(quick);
        advance(Duration.ofMinutes(19));
        watchdog.check();
        watchdog.executionFinished(quick, TestExecutionResult.successful());

        assertTrue(hangs.isEmpty(), hangs.toString());
    }

    @Test
    void aTestRunningInsideAClassDoesNotRestartTheClassClock() {
        watchdog.executionStarted(classNamed(SLOW));
        advance(Duration.ofMinutes(15));
        watchdog.executionStarted(methodIn(SLOW));
        advance(Duration.ofMinutes(6));

        watchdog.check();

        assertEquals(SLOW, hangs.get(0).className());
    }

    @Test
    void aRunThatGoesQuietAfterItsLastClassIsReportedWithNoClassNamed() {
        TestIdentifier slow = classNamed(SLOW);
        watchdog.executionStarted(slow);
        watchdog.executionFinished(slow, TestExecutionResult.successful());
        advance(Duration.ofMinutes(19));
        watchdog.check();
        assertTrue(hangs.isEmpty());

        advance(Duration.ofMinutes(2));
        watchdog.check();

        assertEquals(NightlyClassWatchdog.NO_CLASS, hangs.get(0).className());
        assertTrue(hangs.get(0).reason().contains(SLOW), hangs.get(0).reason());
    }

    @Test
    void aFinishedRunIsNeverReported() {
        watchdog.executionStarted(classNamed(SLOW));
        watchdog.testPlanExecutionFinished(null);
        advance(Duration.ofHours(5));

        watchdog.check();

        assertTrue(hangs.isEmpty());
    }

    @Test
    void withoutALimitNothingIsWatched() {
        NightlyClassWatchdog off = new NightlyClassWatchdog(
                NightlyClassWatchdog.limitFrom(null), Duration.ofHours(1), nanos::get, hangs::add);
        off.testPlanExecutionStarted(null);
        off.executionStarted(classNamed(SLOW));
        advance(Duration.ofHours(5));

        off.check();
        off.testPlanExecutionFinished(null);

        assertTrue(hangs.isEmpty());
    }

    @Test
    void theLimitPropertyIsAWholeNumberOfMinutesAndAnythingElseSwitchesTheWatchdogOff() {
        assertEquals(Duration.ofMinutes(20), NightlyClassWatchdog.limitFrom("20"));
        assertEquals(Duration.ofMinutes(20), NightlyClassWatchdog.limitFrom(" 20 "));
        assertEquals(Duration.ZERO, NightlyClassWatchdog.limitFrom("0"));
        assertEquals(Duration.ZERO, NightlyClassWatchdog.limitFrom("-5"));
        assertEquals(Duration.ZERO, NightlyClassWatchdog.limitFrom(""));
        assertEquals(Duration.ZERO, NightlyClassWatchdog.limitFrom("twenty"));
    }

    @Test
    void theReportStartsWithTheClassLineTheRunScriptReadsAndKeepsTheThreadDump(@TempDir Path reportDir)
            throws IOException {
        NightlyClassWatchdog.Hang hang = new NightlyClassWatchdog.Hang(SLOW, "ran too long", Duration.ofMinutes(21));

        Path written = NightlyClassWatchdog.writeReport(reportDir.resolve("target/surefire-reports"), hang,
                NightlyClassWatchdog.threadDump());

        List<String> lines = Files.readAllLines(written);
        assertEquals("class=" + SLOW, lines.get(0));
        assertEquals("reason=ran too long", lines.get(1));
        assertTrue(String.join("\n", lines).contains("\"" + Thread.currentThread().getName() + "\""));
        assertEquals(NightlyClassWatchdog.REPORT_NAME, written.getFileName().toString());
    }

    private void advance(Duration time) {
        nanos.addAndGet(time.toNanos());
    }

    private static TestIdentifier classNamed(String className) {
        UniqueId id = UniqueId.forEngine("test").append("class", className);
        return TestIdentifier.from(new Descriptor(id, className, ClassSource.from(className),
                TestDescriptor.Type.CONTAINER));
    }

    private static TestIdentifier methodIn(String className) {
        UniqueId id = UniqueId.forEngine("test").append("class", className).append("method", "aTest");
        return TestIdentifier.from(new Descriptor(id, "aTest", MethodSource.from(className, "aTest"),
                TestDescriptor.Type.TEST));
    }

    private static final class Descriptor extends AbstractTestDescriptor {

        private final Type type;

        Descriptor(UniqueId id, String displayName, TestSource source, Type type) {
            super(id, displayName, source);
            this.type = type;
        }

        @Override
        public Type getType() {
            return type;
        }
    }
}
