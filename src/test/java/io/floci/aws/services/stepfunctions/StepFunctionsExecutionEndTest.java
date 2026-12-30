package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A client waits until DescribeExecution says the execution has ended, then reads its history: whichever way it ended,
 * the history has the event it ended with.
 */
@Timeout(60)
class StepFunctionsExecutionEndTest {

    private static final String PASS = """
            {"StartAt": "S", "States": {"S": {"Type": "Pass", "End": true}}}
            """;
    private static final String FAIL = """
            {"StartAt": "S", "States": {"S": {"Type": "Fail", "Error": "Broken", "Cause": "on purpose"}}}
            """;
    private static final String PASS_WITHIN_A_SECOND = """
            {"StartAt": "S", "TimeoutSeconds": 1, "States": {"S": {"Type": "Pass", "End": true}}}
            """;

    private final StepFunctionsTimeline sfn = new StepFunctionsTimeline();
    private final AtomicLong secondsPerLook = new AtomicLong();

    /** An execution whose history is read at the moment its status says it has ended. */
    private static final class WatchedExecution extends Execution {
        private transient Supplier<List<String>> history;
        private transient CompletableFuture<List<String>> read;

        @Override
        public synchronized void setStatus(String status) {
            super.setStatus(status);
            if (!"RUNNING".equals(status)) {
                read = readUntilDoneOrBlocked(history);
            }
        }

        private String lastEventRead() throws Exception {
            List<String> events = read.get(10, TimeUnit.SECONDS);
            return events.isEmpty() ? "none" : events.getLast();
        }
    }

    @AfterEach
    void stopWorkers() {
        sfn.close();
    }

    @Test
    void anExecutionThatSucceededHasItsLastEvent() throws Exception {
        assertEquals("SUCCEEDED ExecutionSucceeded", endOf(PASS));
    }

    @Test
    void anExecutionThatFailedHasItsLastEvent() throws Exception {
        assertEquals("FAILED ExecutionFailed", endOf(FAIL));
    }

    @Test
    void anExecutionThatTimedOutHasItsLastEvent() throws Exception {
        secondsPerLook.set(1);

        assertEquals("TIMED_OUT ExecutionTimedOut", endOf(PASS_WITHIN_A_SECOND));
    }

    @Test
    void aStoppedExecutionHasItsLastEvent() throws Exception {
        StateMachine machine = stateMachine();
        WatchedExecution execution = execution(arn("execution:machine:stopped"), machine.getStateMachineArn());
        execution.setStateMachineIncarnationId(machine.getIncarnationId());
        execution.history = () -> sfn.eventTypes(execution.getExecutionArn());
        sfn.store(execution);

        sfn.stopExecution(execution.getExecutionArn(), "Manual", "probe");

        assertEquals("ABORTED", execution.getStatus());
        assertEquals("ExecutionAborted", execution.lastEventRead());
    }

    @Test
    void aStoppedChildOfAMapRunHasItsLastEvent() throws Exception {
        StateMachine machine = stateMachine();
        String mapRunArn = arn("mapRun:machine/label:run");
        WatchedExecution child = execution(arn("execution:machine/label:child"), arn("stateMachine:machine/label"));
        child.setMapRunArn(mapRunArn);
        child.history = () -> sfn.eventTypes(child.getExecutionArn());
        sfn.service().openMapRunChildren(mapRunArn);
        sfn.service().startMapRunChild(mapRunArn, child, machine, false);

        sfn.stopExecution(child.getExecutionArn(), "Manual", "probe");

        assertEquals("ABORTED", child.getStatus());
        assertEquals("ExecutionAborted", child.lastEventRead());
    }

    @Test
    void aChildOfAMapRunThatSucceededHasItsLastEvent() throws Exception {
        List<HistoryEvent> history = new StepFunctionsService.ExecutionHistory();
        WatchedExecution child = execution(arn("execution:machine/label:child"), arn("stateMachine:machine/label"));
        child.history = () -> read(history);

        HistoryChain.of(new ArrayList<>()).childExecution(history)
                .endChild("ExecutionSucceeded", Map.of(), () -> child.setStatus("SUCCEEDED"));

        assertEquals("ExecutionSucceeded", child.lastEventRead());
    }

    /** Runs {@code definition}, and answers the status it ended with and the last event read at that moment. */
    private String endOf(String definition) throws Exception {
        AtomicLong now = new AtomicLong();
        AslExecutor executor = AslExecutorFixture.builder()
                .nanoTime(() -> now.getAndAdd(TimeUnit.SECONDS.toNanos(secondsPerLook.get())))
                .build();
        StateMachine machine = new StateMachine();
        machine.setName("machine");
        machine.setStateMachineArn(arn("stateMachine:machine"));
        machine.setDefinition(definition);
        List<HistoryEvent> history = new StepFunctionsService.ExecutionHistory();
        WatchedExecution execution = execution(arn("execution:machine:run"), machine.getStateMachineArn());
        execution.history = () -> read(history);
        try {
            executor.executeSync(machine, execution, history, (updated, events) -> { });
        } finally {
            executor.stop();
        }
        return execution.getStatus() + " " + execution.lastEventRead();
    }

    private StateMachine stateMachine() {
        return sfn.service().describeStateMachine(sfn.createStateMachine("machine", PASS));
    }

    private static WatchedExecution execution(String executionArn, String stateMachineArn) {
        WatchedExecution execution = new WatchedExecution();
        execution.setExecutionArn(executionArn);
        execution.setStateMachineArn(stateMachineArn);
        execution.setName(executionArn.substring(executionArn.lastIndexOf(':') + 1));
        execution.setInput("{}");
        return execution;
    }

    private static String arn(String resource) {
        return "arn:aws:states:" + StepFunctionsTimeline.REGION + ":" + StepFunctionsTimeline.ACCOUNT + ":" + resource;
    }

    /** What GetExecutionHistory reads, under the lock it reads under. */
    private static List<String> read(List<HistoryEvent> history) {
        synchronized (history) {
            return history.stream().map(HistoryEvent::getType).toList();
        }
    }

    /** Reads on another thread, and returns when that thread has its result or waits for a lock. */
    private static CompletableFuture<List<String>> readUntilDoneOrBlocked(Supplier<List<String>> read) {
        CompletableFuture<List<String>> result = new CompletableFuture<>();
        Thread reader = Thread.ofPlatform().daemon().start(() -> {
            try {
                result.complete(read.get());
            } catch (RuntimeException | Error e) {
                result.completeExceptionally(e);
            }
        });
        while (reader.isAlive() && reader.getState() != Thread.State.BLOCKED) {
            Thread.onSpinWait();
        }
        return result;
    }
}
