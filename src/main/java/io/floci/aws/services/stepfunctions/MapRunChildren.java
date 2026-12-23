package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.stepfunctions.StepFunctionsService.ExecutionHistory;
import io.floci.aws.services.stepfunctions.model.Execution;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The child workflow executions of Distributed Map runs, which DescribeExecution, GetExecutionHistory,
 * ListExecutions with a {@code mapRunArn} and StopExecution address by ARN.
 *
 * <p>They are kept here and not in the execution store: a map run has up to millions of children, and the store
 * writes its whole file on every put. They are not persisted either, so a restart leaves none of them behind.
 *
 * <p>A run owns its children. Running children are always kept. At most {@code retainedFinished} finished children
 * are kept across all runs: past that, the oldest closed run goes with all its children, and when no other run is
 * left to go, the run in progress or the newest one drops its oldest finished children.
 */
final class MapRunChildren {

    /** The finished children kept across all runs. */
    static final int RETAINED_FINISHED = 10_000;

    private final int retainedFinished;
    private final LinkedHashMap<String, Run> runs = new LinkedHashMap<>();
    private final Map<String, Child> children = new ConcurrentHashMap<>();
    private int finishedCount;

    MapRunChildren() {
        this(RETAINED_FINISHED);
    }

    MapRunChildren(int retainedFinished) {
        this.retainedFinished = retainedFinished;
    }

    /** Starts a run's children, in the order the runs start. Opening a run twice changes nothing. */
    synchronized void open(String mapRunArn) {
        runs.computeIfAbsent(mapRunArn, Run::new);
    }

    /** Whether the run is open, or closed with children still kept. */
    synchronized boolean knows(String mapRunArn) {
        return runs.containsKey(mapRunArn);
    }

    /** Adds a running child to its run, or returns null when the run is closed or was never opened. */
    synchronized Child add(String mapRunArn, Execution execution, ExecutionHistory history) {
        Run run = runs.get(mapRunArn);
        if (run == null || run.closed) {
            return null;
        }
        Child child = new Child(run, execution, history);
        run.children.put(execution.getExecutionArn(), child);
        children.put(execution.getExecutionArn(), child);
        return child;
    }

    /** The child of that ARN, whichever account owns it. */
    Optional<Child> find(String executionArn) {
        return executionArn == null ? Optional.empty() : Optional.ofNullable(children.get(executionArn));
    }

    /** The children of the run in the order they started, none when the run is not kept. */
    synchronized List<Child> childrenOf(String mapRunArn) {
        Run run = runs.get(mapRunArn);
        return run == null ? List.of() : new ArrayList<>(run.children.values());
    }

    /** Marks the child over, so it counts among the finished children that may be dropped. */
    synchronized void finish(Child child) {
        if (!markFinished(child)) {
            return;
        }
        evict();
    }

    /**
     * Closes a run to new children and returns those not yet over, which the caller ends: they count as finished
     * from here. A run left with no child is forgotten.
     */
    synchronized List<Child> close(String mapRunArn) {
        Run run = runs.get(mapRunArn);
        if (run == null) {
            return List.of();
        }
        run.closed = true;
        List<Child> unfinished = new ArrayList<>();
        for (Child child : run.children.values()) {
            if (markFinished(child)) {
                unfinished.add(child);
            }
        }
        if (run.children.isEmpty()) {
            runs.remove(mapRunArn);
        } else {
            evict();
        }
        return unfinished;
    }

    /** Forgets every run and child. A child still running finishes unnoticed. */
    synchronized void clear() {
        runs.clear();
        children.clear();
        finishedCount = 0;
    }

    private boolean markFinished(Child child) {
        Run run = child.run;
        if (child.finished || runs.get(run.arn) != run) {
            return false;
        }
        child.finished = true;
        run.finished.add(child);
        finishedCount++;
        return true;
    }

    /** Called with the lock held. */
    private void evict() {
        while (finishedCount > retainedFinished) {
            Run oldestClosed = oldestClosedRunBeforeNewest();
            if (oldestClosed != null) {
                drop(oldestClosed);
            } else if (!dropOldestFinishedChild()) {
                return;
            }
        }
    }

    /** The run in progress or the newest one is kept whole for as long as it is the only one that can go. */
    private Run oldestClosedRunBeforeNewest() {
        if (runs.isEmpty()) {
            return null;
        }
        Run newest = runs.lastEntry().getValue();
        for (Run run : runs.values()) {
            if (run == newest) {
                return null;
            }
            if (run.closed) {
                return run;
            }
        }
        return null;
    }

    private void drop(Run run) {
        runs.remove(run.arn);
        for (String executionArn : run.children.keySet()) {
            children.remove(executionArn);
        }
        finishedCount -= run.finished.size();
    }

    private boolean dropOldestFinishedChild() {
        for (Run run : runs.values()) {
            Child oldest = run.finished.pollFirst();
            if (oldest != null) {
                run.children.remove(oldest.executionArn());
                children.remove(oldest.executionArn());
                finishedCount--;
                if (run.closed && run.children.isEmpty()) {
                    runs.remove(run.arn);
                }
                return true;
            }
        }
        return false;
    }

    private static final class Run {
        private final String arn;
        private final Map<String, Child> children = new LinkedHashMap<>();
        private final Deque<Child> finished = new ArrayDeque<>();
        private boolean closed;

        private Run(String arn) {
            this.arn = arn;
        }
    }

    /** A child execution, its history, and the thread running it while it runs. */
    static final class Child {
        private final Run run;
        private final Execution execution;
        private final ExecutionHistory history;
        private final String accountId;
        private Thread worker;
        private boolean finished;

        private Child(Run run, Execution execution, ExecutionHistory history) {
            this.run = run;
            this.execution = execution;
            this.history = history;
            this.accountId = AwsArnUtils.parse(execution.getExecutionArn()).accountId();
        }

        Execution execution() {
            return execution;
        }

        ExecutionHistory history() {
            return history;
        }

        String executionArn() {
            return execution.getExecutionArn();
        }

        String accountId() {
            return accountId;
        }

        boolean running() {
            synchronized (execution) {
                return "RUNNING".equals(execution.getStatus());
            }
        }

        /** The thread that runs the child, which StopExecution interrupts. */
        synchronized void bind(Thread thread) {
            worker = thread;
        }

        /** Once unbound, a stop no longer interrupts the thread, which goes on to other work. */
        synchronized void unbind() {
            worker = null;
        }

        synchronized void interrupt() {
            if (worker != null) {
                worker.interrupt();
            }
        }
    }
}
