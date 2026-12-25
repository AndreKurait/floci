package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;

import java.time.Clock;
import java.util.AbstractList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One {@code previousEventId} chain of an execution's history: the top-level state loop, a Parallel
 * branch, or a Map iteration. All chains share the execution's history and event limit, and the data key
 * its data is encrypted with.
 */
final class HistoryChain {

    private final List<HistoryEvent> history;
    private final AtomicLong producedEventCount;
    private final AtomicBoolean ended;
    private final HistoryChain parent;
    private final Clock clock;
    private final DataKeyUse dataKey;
    private final String executionArn;
    private volatile boolean abandoned;
    private String activeStateType;
    private boolean iterationStarted;
    private boolean iterationEnded;
    private long lastEventId;
    private long tailEventId;

    private HistoryChain(List<HistoryEvent> history, AtomicLong producedEventCount, AtomicBoolean ended,
                         HistoryChain parent, long lastEventId, Clock clock, DataKeyUse dataKey,
                         String executionArn) {
        this.history = history;
        this.producedEventCount = producedEventCount;
        this.ended = ended;
        this.parent = parent;
        this.clock = clock;
        this.lastEventId = lastEventId;
        this.tailEventId = lastEventId;
        this.dataKey = dataKey;
        this.executionArn = executionArn;
    }

    /** Starts at 0, not at ExecutionStarted. AWS leaves the first state's Entered event unchained. */
    static HistoryChain of(List<HistoryEvent> history) {
        return of(history, Clock.systemUTC());
    }

    /** Every event of the chain, and of the chains forked from it, is stamped on {@code clock}. */
    static HistoryChain of(List<HistoryEvent> history, Clock clock) {
        return of(null, history, clock, DataKeyRenewal.NONE, 0L);
    }

    /** The chain of an execution whose start was granted its data key at {@code grantedAtNanos}. */
    static HistoryChain of(List<HistoryEvent> history, DataKeyRenewal dataKey, long grantedAtNanos) {
        return of(null, history, Clock.systemUTC(), dataKey, grantedAtNanos);
    }

    /** The execution's ARN, event clock and data-key renewal state, shared by its descendant chains. */
    static HistoryChain of(String executionArn, List<HistoryEvent> history, Clock clock, DataKeyRenewal dataKey,
                           long grantedAtNanos) {
        return new HistoryChain(history, new AtomicLong(history.size()), new AtomicBoolean(), null, 0L,
                clock, new DataKeyUse(dataKey, grantedAtNanos), executionArn);
    }

    /** A legacy child without a customer key; its events are counted, not kept. */
    static HistoryChain ofChildExecution() {
        return new HistoryChain(new CountOnlyHistory(event -> { }), new AtomicLong(), new AtomicBoolean(), null, 0L,
                Clock.systemUTC(), new DataKeyUse(DataKeyRenewal.NONE, 0L), null);
    }

    /** A child execution counts its own events and shares its parent's clock and customer key. */
    HistoryChain childExecution() {
        return childExecution(event -> { });
    }

    /** As {@link #childExecution()}, for a child each of whose events {@code log} takes. */
    HistoryChain childExecution(Consumer<HistoryEvent> log) {
        return new HistoryChain(new CountOnlyHistory(log), new AtomicLong(), new AtomicBoolean(), null, 0L,
                clock, dataKey, executionArn);
    }

    /** As {@link #childExecution()}, for a child whose events are kept in {@code childHistory}, which starts empty. */
    HistoryChain childExecution(List<HistoryEvent> childHistory) {
        return new HistoryChain(childHistory, new AtomicLong(), new AtomicBoolean(), null, 0L, clock, dataKey,
                executionArn);
    }

    /** Records the event a child execution starts with, which its first state's is not chained to. */
    void startChild(HistoryEvent started) {
        synchronized (history) {
            history.add(started);
        }
    }

    /** Ends a child execution, unless the Map that started it has cut it. */
    synchronized void endChild(String type, Map<String, Object> details) {
        endChild(type, details, () -> { });
    }

    /**
     * As {@link #endChild(String, Map)}, running {@code onEnd} first, only when the child is ended. A cut takes the
     * same lock, so a child is either ended with its outcome written or cut with none.
     */
    synchronized void endChild(String type, Map<String, Object> details, Runnable onEnd) {
        if (!isAbandoned()) {
            end(type, details, () -> {
                onEnd.run();
                return true;
            });
        }
    }

    HistoryChain fork() {
        return new HistoryChain(history, producedEventCount, ended, this, lastEventId, clock, dataKey, executionArn);
    }

    /**
     * Asks again for the data key once it has been used for its reuse period. The request throws the
     * {@code AwsException} refusing it when the role may no longer use the key or KMS no longer uses it.
     */
    void renewDataKeyIfDue(long nowNanos) {
        dataKey.renewIfDue(nowNanos);
    }

    /**
     * The data key the chains of one execution share. One chain at a time asks for it, and a chain that finds it due
     * goes on only once it has been granted: whoever waited on a request that was refused asks again.
     */
    private static final class DataKeyUse {

        private final DataKeyRenewal renewal;
        private volatile long grantedAtNanos;

        private DataKeyUse(DataKeyRenewal renewal, long grantedAtNanos) {
            this.renewal = renewal;
            this.grantedAtNanos = grantedAtNanos;
        }

        void renewIfDue(long nowNanos) {
            if (!renewal.dueAt(grantedAtNanos, nowNanos)) {
                return;
            }
            synchronized (this) {
                if (renewal.dueAt(grantedAtNanos, nowNanos)) {
                    renewal.request().run();
                    grantedAtNanos = nowNanos;
                }
            }
        }
    }

    /**
     * The execution Floci holds that this chain is part of. For a child execution of a Distributed Map, which Floci
     * does not hold, it is the one whose Map started it: its tasks wait, are stopped and are mocked as that one's.
     */
    String executionArn() {
        return executionArn;
    }

    boolean isBranch() {
        return parent != null;
    }

    long lastEventId() {
        return lastEventId;
    }

    void continueFrom(long eventId) {
        lastEventId = eventId;
        tailEventId = eventId;
    }

    void continueAfter(Collection<HistoryChain> chains) {
        long last = lastEventId;
        for (HistoryChain chain : chains) {
            last = Math.max(last, chain.lastEventId);
        }
        continueFrom(last);
    }

    /**
     * Nothing more is recorded on a branch once it is cut. The state it was cut in is recorded by
     * the Parallel that cut it, through {@link #publishBeside}.
     */
    void abandon() {
        abandoned = true;
    }

    /*
     * The state this chain is in is published together with the event that enters or exits it,
     * and read together with the cut, all under this chain's lock. A cut therefore reports a state
     * only when its Entered event is recorded and its Exited event never will be.
     */

    /** Publishes a state's Entered event and marks the chain as inside that state. */
    synchronized long publishStateEntered(String stateType, String eventType, Map<String, Object> details) {
        long id = publish(eventType, details);
        activeStateType = stateType;
        return id;
    }

    /** Marks the chain as between states and publishes the state's Exited event. */
    synchronized void publishStateExited(String eventType, Map<String, Object> details) {
        activeStateType = null;
        publish(eventType, details);
    }

    /** Marks the chain as between states when a state ends without an Exited event. */
    synchronized void leaveState() {
        activeStateType = null;
    }

    /**
     * Marks the chain as between states and publishes an aside event, as a Task whose own failure
     * ends its branch records {@code TaskStateAborted}. A cut that lands first reports the state
     * instead, and this event is then not recorded, so the state is reported aborted exactly once.
     */
    synchronized void leaveStateAside(String eventType, Map<String, Object> details) {
        activeStateType = null;
        publishAside(eventType, details);
    }

    /**
     * Cuts the chain like {@link #abandon} and returns the type of the state it was in, or null
     * when it was between states.
     */
    synchronized String abandonInState() {
        abandoned = true;
        return activeStateType;
    }

    /**
     * Publishes the event that starts a Map iteration and marks it started, under the same lock a
     * cut takes, so an iteration is reported cut only when its start is recorded.
     */
    synchronized void publishIterationStart(String type, Map<String, Object> details) {
        if (publish(type, details) > 0) {
            iterationStarted = true;
        }
    }

    /**
     * Publishes the event that ends a Map iteration and marks the iteration ended, under the same
     * lock a cut takes, so an iteration is reported either ended or cut, never both.
     */
    synchronized void publishIterationEnd(String type, Map<String, Object> details) {
        iterationEnded = true;
        publish(type, details);
    }

    /** {@link #publishIterationEnd} for an event recorded aside, as a tolerated MapIterationFailed is. */
    synchronized void publishIterationEndAside(String type, Map<String, Object> details) {
        iterationEnded = true;
        publishAside(type, details);
    }

    /**
     * What a cut found an iteration doing: not yet started, already ended, or else inside
     * {@code stateType}, or between states when that is null.
     */
    record IterationCut(boolean started, boolean ended, String stateType) {
        /** True for an iteration whose start is recorded and whose end never will be. */
        boolean recorded() {
            return started && !ended;
        }
    }

    /**
     * Cuts the chain like {@link #abandonInState} and also reports whether the iteration had
     * recorded its start and its end. An iteration cut first records neither afterwards; one that
     * ended first is not reported as cut, and one that had not started is not reported at all.
     */
    synchronized IterationCut abandonIteration() {
        abandoned = true;
        return new IterationCut(iterationStarted, iterationEnded, activeStateType);
    }

    private boolean isAbandoned() {
        for (HistoryChain chain = this; chain != null; chain = chain.parent) {
            if (chain.abandoned) {
                return true;
            }
        }
        return false;
    }

    /** Returns the event id, or 0 once the execution has ended. */
    long publish(String type, Map<String, Object> details) {
        if (isAbandoned()) {
            return 0L;
        }
        long id = append(type, lastEventId, details, true);
        if (id > 0) {
            lastEventId = id;
            tailEventId = id;
        }
        return id;
    }

    /**
     * The event does not become the chain's tail. AWS records {@code *StateSucceeded},
     * {@code MapRunSucceeded}, {@code MapIterationFailed} and {@code TaskStateAborted} this way.
     */
    void publishAside(String type, Map<String, Object> details) {
        if (isAbandoned()) {
            return;
        }
        long id = append(type, tailEventId, details, true);
        if (id > 0) {
            tailEventId = id;
        }
    }

    /**
     * Chained to the last event rather than to the tail, and the last event stays where it is, so
     * several events published this way all point at the same one. AWS records the
     * {@code *StateAborted} event of each branch a failure cuts this way, before the Parallel's
     * {@code ParallelStateFailed}, which points at that same event.
     */
    void publishBeside(String type, Map<String, Object> details) {
        if (isAbandoned()) {
            return;
        }
        long id = append(type, lastEventId, details, true);
        if (id > 0) {
            tailEventId = id;
        }
    }

    /** As {@link #end(String, long, Map, BooleanSupplier)}, for an event that follows the chain's tail. */
    void end(String type, Map<String, Object> details, BooleanSupplier outcome) {
        end(type, tailEventId, details, outcome);
    }

    /**
     * Records the terminal event of the outcome that {@code outcome} writes, and none when it returns false because
     * another outcome stands. The event does not count towards the limit, and nothing is recorded after it.
     * ExecutionTimedOut points at 0.
     *
     * <p>Both are written under the history's lock, which GetExecutionHistory reads under, so the history a client
     * reads after it has seen the execution ended has the event it ended with.
     */
    void end(String type, long previousEventId, Map<String, Object> details, BooleanSupplier outcome) {
        synchronized (history) {
            if (outcome.getAsBoolean()) {
                append(type, previousEventId, details, false);
                ended.set(true);
            }
        }
    }

    /**
     * Synchronized on the history because StopExecution appends the terminal event from another
     * thread. An event counts towards the limit only once the history is known to take it.
     */
    private long append(String type, long previousEventId, Map<String, Object> details, boolean counted) {
        synchronized (history) {
            if (ended.get()) {
                return 0L;
            }
            if (counted) {
                AslExecutor.countTowardsHistoryEventLimit(producedEventCount);
            }
            HistoryEvent event = new HistoryEvent();
            event.setTimestamp(EpochSeconds.fromMillis(clock.millis()));
            event.setId(history.size() + 1L);
            event.setPreviousEventId(previousEventId);
            event.setType(type);
            event.setDetails(details);
            if (!history.add(event)) {
                ended.set(true);
                return 0L;
            }
            return event.getId();
        }
    }

    private static final class CountOnlyHistory extends AbstractList<HistoryEvent> {
        private final Consumer<HistoryEvent> log;
        private int size;

        private CountOnlyHistory(Consumer<HistoryEvent> log) {
            this.log = log;
        }

        @Override
        public boolean add(HistoryEvent event) {
            size++;
            log.accept(event);
            return true;
        }

        @Override
        public HistoryEvent get(int index) {
            throw new IndexOutOfBoundsException(index);
        }

        @Override
        public int size() {
            return size;
        }
    }
}
