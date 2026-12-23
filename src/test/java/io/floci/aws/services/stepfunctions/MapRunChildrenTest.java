package io.floci.aws.services.stepfunctions;

import io.floci.aws.services.stepfunctions.StepFunctionsService.ExecutionHistory;
import io.floci.aws.services.stepfunctions.model.Execution;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MapRunChildrenTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void aChildOfAnOpenRunIsFoundByItsArnAndListedUnderItsRun() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));

        MapRunChildren.Child added = registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());

        assertEquals(added, registry.find(executionArn("one", "a")).orElseThrow());
        assertEquals(List.of(added), registry.childrenOf(runArn("one")));
        assertEquals(ACCOUNT, added.accountId());
        assertTrue(registry.knows(runArn("one")));
    }

    @Test
    void aChildOfAClosedOrUnknownRunIsRefused() {
        MapRunChildren registry = new MapRunChildren();

        assertNull(registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory()));

        registry.open(runArn("one"));
        registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());
        registry.close(runArn("one"));

        assertNull(registry.add(runArn("one"), execution("one", "b"), new ExecutionHistory()));
    }

    @Test
    void closingARunReturnsTheChildrenStillRunningAndNoOthers() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        MapRunChildren.Child done = registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());
        MapRunChildren.Child running = registry.add(runArn("one"), execution("one", "b"), new ExecutionHistory());
        registry.finish(done);

        assertEquals(List.of(running), registry.close(runArn("one")));
        assertEquals(List.of(), registry.close(runArn("one")));
    }

    @Test
    void aClosedRunWithoutChildrenIsForgotten() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));

        registry.close(runArn("one"));

        assertFalse(registry.knows(runArn("one")));
    }

    @Test
    void finishedChildrenPastTheCapGoWithTheirOldestClosedRunWhole() {
        MapRunChildren registry = new MapRunChildren(3);
        runToTheEnd(registry, "old", 2);
        runToTheEnd(registry, "middle", 2);

        assertFalse(registry.knows(runArn("old")));
        assertTrue(registry.find(executionArn("old", "0")).isEmpty());
        assertTrue(registry.find(executionArn("old", "1")).isEmpty());
        assertEquals(2, registry.childrenOf(runArn("middle")).size());
    }

    @Test
    void theNewestRunIsNotDroppedWholeWhenNoOtherRunCanGo() {
        MapRunChildren registry = new MapRunChildren(3);
        registry.open(runArn("only"));
        for (int i = 0; i < 5; i++) {
            MapRunChildren.Child child = registry.add(runArn("only"), execution("only", Integer.toString(i)),
                    new ExecutionHistory());
            registry.finish(child);
        }

        assertTrue(registry.knows(runArn("only")));
        assertEquals(List.of(executionArn("only", "2"), executionArn("only", "3"), executionArn("only", "4")),
                registry.childrenOf(runArn("only")).stream().map(MapRunChildren.Child::executionArn).toList());
        assertTrue(registry.find(executionArn("only", "0")).isEmpty());
    }

    @Test
    void aRunningChildIsNeverDropped() {
        MapRunChildren registry = new MapRunChildren(1);
        registry.open(runArn("one"));
        MapRunChildren.Child running = registry.add(runArn("one"), execution("one", "running"),
                new ExecutionHistory());
        for (int i = 0; i < 4; i++) {
            registry.finish(registry.add(runArn("one"), execution("one", Integer.toString(i)),
                    new ExecutionHistory()));
        }

        assertEquals(running, registry.find(executionArn("one", "running")).orElseThrow());
        assertEquals(2, registry.childrenOf(runArn("one")).size());
    }

    @Test
    void aChildFinishedTwiceCountsOnce() {
        MapRunChildren registry = new MapRunChildren(2);
        registry.open(runArn("one"));
        MapRunChildren.Child first = registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());
        MapRunChildren.Child second = registry.add(runArn("one"), execution("one", "b"), new ExecutionHistory());

        registry.finish(first);
        registry.finish(first);
        registry.finish(second);

        assertEquals(2, registry.childrenOf(runArn("one")).size());
    }

    @Test
    void clearForgetsEveryRunAndChild() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());

        registry.clear();

        assertFalse(registry.knows(runArn("one")));
        assertTrue(registry.find(executionArn("one", "a")).isEmpty());
        assertEquals(List.of(), registry.childrenOf(runArn("one")));
    }

    @Test
    void aStopInterruptsOnlyWhileTheWorkerIsBound() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        MapRunChildren.Child child = registry.add(runArn("one"), execution("one", "a"), new ExecutionHistory());

        child.bind(Thread.currentThread());
        child.unbind();
        child.interrupt();

        assertFalse(Thread.currentThread().isInterrupted());

        child.bind(Thread.currentThread());
        child.interrupt();

        assertTrue(Thread.interrupted());
    }

    private static void runToTheEnd(MapRunChildren registry, String run, int children) {
        registry.open(runArn(run));
        for (int i = 0; i < children; i++) {
            registry.finish(registry.add(runArn(run), execution(run, Integer.toString(i)), new ExecutionHistory()));
        }
        registry.close(runArn(run));
    }

    private static Execution execution(String run, String name) {
        Execution execution = new Execution();
        execution.setExecutionArn(executionArn(run, name));
        execution.setName(name);
        execution.setStatus("RUNNING");
        return execution;
    }

    private static String executionArn(String run, String name) {
        return "arn:aws:states:us-east-1:" + ACCOUNT + ":execution:sm/" + run + ":" + name;
    }

    private static String runArn(String run) {
        return "arn:aws:states:us-east-1:" + ACCOUNT + ":mapRun:sm/" + run + ":id";
    }
}
