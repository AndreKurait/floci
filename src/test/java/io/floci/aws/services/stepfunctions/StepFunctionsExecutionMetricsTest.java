package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Dimensions;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Drained;
import io.floci.aws.services.stepfunctions.StepFunctionsExecutionActivity.Snapshot;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * The executions of the real Step Functions service, executor and JSON handler on a controlled timeline are counted
 * once as started and once as closed, by the way they closed, whichever path closed them: the worker, StopExecution
 * or a synchronous run.
 */
@Timeout(60)
class StepFunctionsExecutionMetricsTest {

    private static final Duration WAIT = Duration.ofSeconds(3);
    private static final String PASSING = """
            {"StartAt": "P", "States": {"P": {"Type": "Pass", "End": true}}}
            """;
    private static final String FAILING = """
            {"StartAt": "F", "States": {"F": {"Type": "Fail", "Error": "Boom", "Cause": "probe"}}}
            """;
    private static final String WAITING = """
            {"StartAt": "W", "States": {"W": {"Type": "Wait", "Seconds": %d, "End": true}}}
            """.formatted(WAIT.toSeconds());
    private static final String WAITING_PAST_ITS_BUDGET = """
            {"StartAt": "W", "TimeoutSeconds": %d, "States": {"W": {"Type": "Wait", "Seconds": %d, "End": true}}}
            """.formatted(WAIT.toSeconds(), WAIT.toSeconds() + 2);

    private final StepFunctionsExecutionActivity activity = new StepFunctionsExecutionActivity();
    private final StepFunctionsTimeline sfn = new StepFunctionsTimeline(activity);

    @AfterEach
    void stopWorkers() {
        sfn.close();
    }

    @Test
    void anExecutionThatSucceedsIsCountedAsStartedAndSucceeded() {
        String machine = sfn.createStateMachine("succeeds", PASSING);

        sfn.awaitEnded(sfn.startExecution(machine, "{}"));

        Snapshot snapshot = snapshot(machine);
        assertAll(
                () -> assertEquals(1, snapshot.started()),
                () -> assertEquals(1, snapshot.succeeded()),
                () -> assertEquals(0, snapshot.failed()),
                () -> assertEquals(1, snapshot.times().count()));
    }

    @Test
    void anExecutionThatFailsIsCountedAsFailed() {
        String machine = sfn.createStateMachine("fails", FAILING);

        sfn.awaitEnded(sfn.startExecution(machine, "{}"));

        Snapshot snapshot = snapshot(machine);
        assertAll(
                () -> assertEquals(1, snapshot.started()),
                () -> assertEquals(1, snapshot.failed()),
                () -> assertEquals(0, snapshot.succeeded()));
    }

    @Test
    void anExecutionThatRunsOutOfItsBudgetIsCountedAsTimedOutWithTheTimeItTook() {
        String machine = sfn.createStateMachine("times-out", WAITING_PAST_ITS_BUDGET);
        String execution = sfn.startExecution(machine, "{}");
        sfn.time().awaitSleepers(1);

        sfn.time().advance(WAIT);
        sfn.awaitEnded(execution);

        Snapshot snapshot = snapshot(machine);
        assertAll(
                () -> assertEquals(1, snapshot.timedOut()),
                () -> assertEquals(1, snapshot.times().count()),
                () -> assertEquals(WAIT.toMillis(), snapshot.times().sum()));
    }

    @Test
    void anExecutionStoppedWhileItsWorkerIsStillRunningIsCountedOnceAsAborted() {
        String machine = sfn.createStateMachine("aborts", WAITING);
        String execution = sfn.startExecution(machine, "{}");
        sfn.time().awaitSleepers(1);

        sfn.stopExecution(execution, "Manual", "probe");
        sfn.time().advance(WAIT);
        sfn.awaitEnded(execution);

        Snapshot snapshot = snapshot(machine);
        assertAll(
                () -> assertEquals(1, snapshot.started()),
                () -> assertEquals(1, snapshot.aborted()),
                () -> assertEquals(0, snapshot.succeeded(), "the worker's own end is not a second close"),
                () -> assertEquals(1, snapshot.times().count()));
    }

    @Test
    void aSynchronousExpressExecutionIsCounted() {
        String machine = sfn.createExpressStateMachine("sync", PASSING);

        sfn.call("StartSyncExecution", sfn.request().put("stateMachineArn", machine).put("input", "{}"));

        Snapshot snapshot = snapshot(machine);
        assertAll(
                () -> assertEquals(1, snapshot.started()),
                () -> assertEquals(1, snapshot.succeeded()),
                () -> assertEquals(1, snapshot.times().count()));
    }

    @Test
    void aRepeatedStartOfARunningExecutionIsNotAnotherStart() {
        String machine = sfn.createStateMachine("repeated", WAITING);
        for (int attempt = 0; attempt < 2; attempt++) {
            sfn.call("StartExecution", sfn.request().put("stateMachineArn", machine).put("name", "same")
                    .put("input", "{}"));
        }
        sfn.time().awaitSleepers(1);

        assertEquals(1, snapshot(machine).started());
    }

    private Snapshot snapshot(String stateMachineArn) {
        List<Drained> drained = activity.drain();
        Drained machine = drained.stream()
                .filter(each -> Objects.equals(each.subject().stateMachineArn(), stateMachineArn))
                .findFirst().orElse(null);
        assertNotNull(machine, "no activity for " + stateMachineArn + " in " + drained);
        return machine.series().get(Dimensions.NONE);
    }
}
