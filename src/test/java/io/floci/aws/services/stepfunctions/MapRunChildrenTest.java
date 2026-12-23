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
    private static final String OTHER_ACCOUNT = "111111111111";
    private static final String STATE_MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:sm";

    @Test
    void aChildOfAnOpenRunIsFoundByItsArnAndListedUnderItsRun() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));

        MapRunChildren.Child added = add(registry, "one", "a");

        assertEquals(added, registry.find(executionArn("one", "a")).orElseThrow());
        assertEquals(List.of(added), registry.childrenOf(runArn("one")));
        assertEquals(ACCOUNT, added.accountId());
        assertEquals("us-east-1", added.region());
        assertEquals(STATE_MACHINE, added.stateMachineArn());
        assertFalse(added.express());
        assertTrue(registry.knows(runArn("one")));
    }

    @Test
    void aChildWithNoHistoryIsAnExpressChildKeptAndListedLikeAnyOther() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));

        MapRunChildren.Child express = registry.add(runArn("one"), execution("one", "a"), null, STATE_MACHINE);

        assertTrue(express.express());
        assertNull(express.history());
        assertEquals(express, registry.find(executionArn("one", "a")).orElseThrow());
        assertEquals(List.of(express), registry.childrenOf(runArn("one")));
    }

    @Test
    void aChildOfAClosedOrUnknownRunIsRefused() {
        MapRunChildren registry = new MapRunChildren();

        assertNull(add(registry, "one", "a"));

        registry.open(runArn("one"));
        add(registry, "one", "a");
        registry.close(runArn("one"));

        assertNull(add(registry, "one", "b"));
    }

    @Test
    void closingARunReturnsTheChildrenStillRunningAndNoOthers() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        MapRunChildren.Child done = add(registry, "one", "a");
        MapRunChildren.Child running = add(registry, "one", "b");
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
    void expressAndStandardChildrenCountAgainstTheSameCap() {
        MapRunChildren registry = new MapRunChildren(3);
        registry.open(runArn("only"));
        for (int i = 0; i < 5; i++) {
            ExecutionHistory history = i % 2 == 0 ? null : new ExecutionHistory();
            registry.finish(registry.add(runArn("only"), execution("only", Integer.toString(i)), history,
                    STATE_MACHINE));
        }

        assertEquals(List.of(executionArn("only", "2"), executionArn("only", "3"), executionArn("only", "4")),
                registry.childrenOf(runArn("only")).stream().map(MapRunChildren.Child::executionArn).toList());
    }

    @Test
    void theNewestRunIsNotDroppedWholeWhenNoOtherRunCanGo() {
        MapRunChildren registry = new MapRunChildren(3);
        registry.open(runArn("only"));
        for (int i = 0; i < 5; i++) {
            MapRunChildren.Child child = add(registry, "only", Integer.toString(i));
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
        MapRunChildren.Child running = add(registry, "one", "running");
        for (int i = 0; i < 4; i++) {
            registry.finish(add(registry, "one", Integer.toString(i)));
        }

        assertEquals(running, registry.find(executionArn("one", "running")).orElseThrow());
        assertEquals(2, registry.childrenOf(runArn("one")).size());
    }

    @Test
    void aChildFinishedTwiceCountsOnce() {
        MapRunChildren registry = new MapRunChildren(2);
        registry.open(runArn("one"));
        MapRunChildren.Child first = add(registry, "one", "a");
        MapRunChildren.Child second = add(registry, "one", "b");

        registry.finish(first);
        registry.finish(first);
        registry.finish(second);

        assertEquals(2, registry.childrenOf(runArn("one")).size());
    }

    @Test
    void clearForgetsEveryRunAndChild() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        add(registry, "one", "a");

        registry.clear();

        assertFalse(registry.knows(runArn("one")));
        assertTrue(registry.find(executionArn("one", "a")).isEmpty());
        assertEquals(List.of(), registry.childrenOf(runArn("one")));
    }

    @Test
    void purgingAnAccountForgetsItsRunsAndReturnsItsRunningChildrenAndKeepsAnotherAccountsRuns() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("mine"));
        MapRunChildren.Child done = add(registry, "mine", "done");
        MapRunChildren.Child running = add(registry, "mine", "running");
        registry.finish(done);
        registry.open(runArn(OTHER_ACCOUNT, "theirs"));
        MapRunChildren.Child theirs = registry.add(runArn(OTHER_ACCOUNT, "theirs"),
                execution(OTHER_ACCOUNT, "theirs", "a"), new ExecutionHistory(), STATE_MACHINE);

        assertEquals(List.of(running), registry.purgeAccount(ACCOUNT));

        assertFalse(registry.knows(runArn("mine")));
        assertTrue(registry.find(executionArn("mine", "done")).isEmpty());
        assertTrue(registry.find(executionArn("mine", "running")).isEmpty());
        assertTrue(registry.knows(runArn(OTHER_ACCOUNT, "theirs")));
        assertEquals(theirs, registry.find(executionArn(OTHER_ACCOUNT, "theirs", "a")).orElseThrow());
        assertEquals(List.of(), registry.purgeAccount(ACCOUNT));
    }

    @Test
    void aChildPurgedWhileRunningIsNotCountedWhenItsWorkerFinishes() {
        MapRunChildren registry = new MapRunChildren(1);
        registry.open(runArn("mine"));
        MapRunChildren.Child running = add(registry, "mine", "running");

        registry.purgeAccount(ACCOUNT);
        registry.finish(running);
        registry.open(runArn("later"));
        registry.finish(add(registry, "later", "a"));
        registry.finish(add(registry, "later", "b"));

        assertEquals(1, registry.childrenOf(runArn("later")).size());
    }

    @Test
    void aStopInterruptsOnlyWhileTheWorkerIsBound() {
        MapRunChildren registry = new MapRunChildren();
        registry.open(runArn("one"));
        MapRunChildren.Child child = add(registry, "one", "a");

        child.runsOn(Thread.currentThread());
        child.unbind();
        child.interrupt();

        assertFalse(Thread.currentThread().isInterrupted());

        child.runsOn(Thread.currentThread());
        child.interrupt();

        assertTrue(Thread.interrupted());
    }

    private static MapRunChildren.Child add(MapRunChildren registry, String run, String name) {
        return registry.add(runArn(run), execution(run, name), new ExecutionHistory(), STATE_MACHINE);
    }

    private static void runToTheEnd(MapRunChildren registry, String run, int children) {
        registry.open(runArn(run));
        for (int i = 0; i < children; i++) {
            registry.finish(add(registry, run, Integer.toString(i)));
        }
        registry.close(runArn(run));
    }

    private static Execution execution(String run, String name) {
        return execution(ACCOUNT, run, name);
    }

    private static Execution execution(String account, String run, String name) {
        Execution execution = new Execution();
        execution.setExecutionArn(executionArn(account, run, name));
        execution.setName(name);
        execution.setStatus("RUNNING");
        return execution;
    }

    private static String executionArn(String run, String name) {
        return executionArn(ACCOUNT, run, name);
    }

    private static String executionArn(String account, String run, String name) {
        return "arn:aws:states:us-east-1:" + account + ":execution:sm/" + run + ":" + name;
    }

    private static String runArn(String run) {
        return runArn(ACCOUNT, run);
    }

    private static String runArn(String account, String run) {
        return "arn:aws:states:us-east-1:" + account + ":mapRun:sm/" + run + ":id";
    }
}
