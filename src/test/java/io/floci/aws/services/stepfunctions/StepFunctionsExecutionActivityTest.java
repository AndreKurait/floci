package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Dimensions;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Drained;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Snapshot;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the executions did in a tick: started once, closed once, by how they closed, under each dimension set. */
class StepFunctionsExecutionActivityTest {

    private static final String MACHINE = "arn:aws:states:eu-west-1:111111111111:stateMachine:orders";

    private StepFunctionsExecutionActivity activity;
    private StateMachine machine;

    @BeforeEach
    void setUp() {
        activity = new StepFunctionsExecutionActivity();
        machine = new StateMachine();
        machine.setStateMachineArn(MACHINE);
        machine.setTags(Map.of("team", "billing"));
    }

    @Test
    void anExecutionIsCountedOnceAsStartedAndOnceAsClosedInTheMachineAndTheRegion() {
        Execution exec = execution("one");
        activity.started(exec, machine);
        close(exec, "SUCCEEDED", 2.5);

        List<Drained> drained = activity.drain();

        assertEquals(2, drained.size());
        for (String subject : new String[] {MACHINE, null}) {
            Snapshot snapshot = snapshot(drained, subject, Dimensions.NONE);
            assertAll(
                    () -> assertEquals(1, snapshot.started(), "started"),
                    () -> assertEquals(1, snapshot.succeeded(), "succeeded"),
                    () -> assertEquals(0, snapshot.failed(), "failed"),
                    () -> assertEquals(1, snapshot.closed(), "closed"),
                    () -> assertEquals(2500, snapshot.timeSumMs(), "sum"),
                    () -> assertEquals(2500, snapshot.timeMinMs(), "min"),
                    () -> assertEquals(2500, snapshot.timeMaxMs(), "max"));
        }
        assertEquals(Map.of("team", "billing"), subjectOf(drained, MACHINE).tags());
    }

    @Test
    void eachWayToCloseHasItsOwnCounter() {
        for (String status : List.of("SUCCEEDED", "FAILED", "FAILED", "ABORTED", "TIMED_OUT")) {
            Execution exec = execution(status + System.nanoTime());
            activity.started(exec, machine);
            close(exec, status, 1);
        }

        Snapshot snapshot = snapshot(activity.drain(), MACHINE, Dimensions.NONE);

        assertAll(
                () -> assertEquals(5, snapshot.started()),
                () -> assertEquals(1, snapshot.succeeded()),
                () -> assertEquals(2, snapshot.failed()),
                () -> assertEquals(1, snapshot.aborted()),
                () -> assertEquals(1, snapshot.timedOut()),
                () -> assertEquals(5, snapshot.closed()));
    }

    @Test
    void anExecutionClosedTwiceCountsOnce() {
        Execution exec = execution("twice");
        activity.started(exec, machine);
        activity.started(exec, machine);
        close(exec, "ABORTED", 1);
        close(exec, "ABORTED", 1);
        close(exec, "SUCCEEDED", 1);

        Snapshot snapshot = snapshot(activity.drain(), MACHINE, Dimensions.NONE);

        assertAll(
                () -> assertEquals(1, snapshot.started()),
                () -> assertEquals(1, snapshot.aborted()),
                () -> assertEquals(0, snapshot.succeeded()),
                () -> assertEquals(1, snapshot.closed()));
    }

    @Test
    void anExecutionThisProcessDidNotSeeStartIsNotCounted() {
        close(execution("restarted"), "ABORTED", 1);

        assertTrue(activity.drain().isEmpty());
    }

    @Test
    void anExecutionStillRunningIsNotClosed() {
        Execution exec = execution("running");
        activity.started(exec, machine);
        activity.closed(exec);
        activity.drain();

        close(exec, "FAILED", 4);
        Snapshot snapshot = snapshot(activity.drain(), MACHINE, Dimensions.NONE);

        assertAll(
                () -> assertEquals(0, snapshot.started(), "its start was in the tick before"),
                () -> assertEquals(1, snapshot.failed()),
                () -> assertEquals(4000, snapshot.timeSumMs()));
    }

    @Test
    void theTimeOfSeveralExecutionsIsTheirSumMinimumAndMaximum() {
        for (double seconds : new double[] {1, 3, 2}) {
            Execution exec = execution("t" + seconds);
            activity.started(exec, machine);
            close(exec, "SUCCEEDED", seconds);
        }

        Snapshot snapshot = snapshot(activity.drain(), MACHINE, Dimensions.NONE);

        assertAll(
                () -> assertEquals(3, snapshot.closed()),
                () -> assertEquals(6000, snapshot.timeSumMs()),
                () -> assertEquals(1000, snapshot.timeMinMs()),
                () -> assertEquals(3000, snapshot.timeMaxMs()));
    }

    @Test
    void aVersionAndAnAliasHaveTheirOwnSeriesBesideTheMachinesOwn() {
        Execution byVersion = execution("byVersion");
        byVersion.setStateMachineVersionArn(MACHINE + ":3");
        Execution byAlias = execution("byAlias");
        byAlias.setStateMachineVersionArn(MACHINE + ":2");
        byAlias.setStateMachineAliasArn(MACHINE + ":live");
        activity.started(byVersion, machine);
        activity.started(byAlias, machine);
        close(byVersion, "SUCCEEDED", 1);
        close(byAlias, "FAILED", 1);

        List<Drained> drained = activity.drain();

        assertAll(
                () -> assertEquals(2, snapshot(drained, MACHINE, Dimensions.NONE).started()),
                () -> assertEquals(1, snapshot(drained, MACHINE, new Dimensions("3", null)).succeeded()),
                () -> assertEquals(1, snapshot(drained, MACHINE, new Dimensions("2", null)).failed()),
                () -> assertEquals(1, snapshot(drained, MACHINE, new Dimensions(null, "live")).failed()),
                () -> assertEquals(2, snapshot(drained, null, Dimensions.NONE).started()));
    }

    @Test
    void aTickStartsEmptyAndResetForgetsTheExecutionsThatRun() {
        Execution exec = execution("forgotten");
        activity.started(exec, machine);
        assertEquals(2, activity.drain().size());
        assertTrue(activity.drain().isEmpty());

        activity.reset();
        close(exec, "SUCCEEDED", 1);

        assertTrue(activity.drain().isEmpty());
    }

    private static Execution execution(String name) {
        Execution exec = new Execution();
        exec.setExecutionArn("arn:aws:states:eu-west-1:111111111111:execution:orders:" + name);
        exec.setStateMachineArn(MACHINE);
        exec.setStatus("RUNNING");
        exec.setStartDate(1_000.0);
        return exec;
    }

    private void close(Execution exec, String status, double seconds) {
        exec.setStatus(status);
        exec.setStopDate(exec.getStartDate() + seconds);
        activity.closed(exec);
    }

    private static Drained subjectOf(List<Drained> drained, String stateMachineArn) {
        Drained found = drained.stream()
                .filter(each -> Objects.equals(each.subject().stateMachineArn(), stateMachineArn))
                .findFirst().orElse(null);
        assertNotNull(found, "no activity for " + stateMachineArn);
        return found;
    }

    private static Snapshot snapshot(List<Drained> drained, String stateMachineArn, Dimensions dimensions) {
        Snapshot snapshot = subjectOf(drained, stateMachineArn).series().get(dimensions);
        assertNotNull(snapshot, "no series " + dimensions + " for " + stateMachineArn);
        return snapshot;
    }
}
