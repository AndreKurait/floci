package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the executions did since the last AWS/States metrics tick: the ones that started, the ones that closed by
 * how they closed, and how long the closed ones took. Each is kept for the state machine, for the version or alias
 * the execution was started through, and for all the state machines of its account and Region, the dimension sets
 * the Step Functions developer guide lists. An execution is counted once as started and once as closed, whichever
 * path closes it.
 */
@ApplicationScoped
public class StepFunctionsExecutionActivity {

    /** A state machine, or all the state machines of an account's Region when {@code stateMachineArn} is null. */
    record Subject(String accountId, String region, String stateMachineArn) {
    }

    /** The {@code Version} or {@code Alias} dimension of a series; null when it has none. */
    record Dimensions(String version, String alias) {
        static final Dimensions NONE = new Dimensions(null, null);
    }

    record Series(Subject subject, Dimensions dimensions) {
    }

    /** An execution that has started and not closed, with what its closing counts in. */
    record Open(List<Series> series, Map<String, String> tags) {
    }

    /** What one series saw within one tick. {@code closed} is how many executions took part in the time fields. */
    record Snapshot(long started, long succeeded, long failed, long aborted, long timedOut, long closed,
                    long timeSumMs, long timeMinMs, long timeMaxMs) {
    }

    /** One subject's series of a tick, with the tags of the state machine the subject's metrics measure. */
    record Drained(Subject subject, Map<String, String> tags, Map<Dimensions, Snapshot> series) {
    }

    private static final class Counters {
        long started;
        long succeeded;
        long failed;
        long aborted;
        long timedOut;
        long closed;
        long timeSumMs;
        long timeMinMs = Long.MAX_VALUE;
        long timeMaxMs;

        Snapshot snapshot() {
            return new Snapshot(started, succeeded, failed, aborted, timedOut, closed, timeSumMs,
                    closed == 0 ? 0 : timeMinMs, timeMaxMs);
        }
    }

    private static final class Entry {
        Map<String, String> tags = Map.of();
        final Map<Dimensions, Counters> series = new HashMap<>();
    }

    private static final Set<String> CLOSED_STATUSES = Set.of("SUCCEEDED", "FAILED", "ABORTED", "TIMED_OUT");

    private final Map<Subject, Entry> subjects = new LinkedHashMap<>();
    private final Map<String, Open> open = new HashMap<>();

    /** An execution began to run. A second report of the same execution is not another start. */
    void started(Execution exec, StateMachine stateMachine) {
        Map<String, String> tags = stateMachine.getTags() == null ? Map.of() : stateMachine.getTags();
        List<Series> series = seriesOf(exec);
        synchronized (this) {
            if (open.putIfAbsent(exec.getExecutionArn(), new Open(series, tags)) != null) {
                return;
            }
            for (Series each : series) {
                counters(each, tags).started++;
            }
        }
    }

    /**
     * An execution closed with the status it holds. An execution this process did not see start, or that was
     * already counted as closed, adds nothing, so the many paths that close an execution cannot count it twice.
     */
    void closed(Execution exec) {
        String status = exec.getStatus();
        if (status == null || !CLOSED_STATUSES.contains(status)) {
            return;
        }
        long timeMs = timeMs(exec);
        synchronized (this) {
            Open started = open.remove(exec.getExecutionArn());
            if (started == null) {
                return;
            }
            for (Series each : started.series()) {
                Counters counters = counters(each, started.tags());
                switch (status) {
                    case "SUCCEEDED" -> counters.succeeded++;
                    case "FAILED" -> counters.failed++;
                    case "ABORTED" -> counters.aborted++;
                    case "TIMED_OUT" -> counters.timedOut++;
                    default -> throw new IllegalStateException(status);
                }
                counters.closed++;
                counters.timeSumMs += timeMs;
                counters.timeMinMs = Math.min(counters.timeMinMs, timeMs);
                counters.timeMaxMs = Math.max(counters.timeMaxMs, timeMs);
            }
        }
    }

    /** Forgets every execution and count, as when the service's state is cleared. */
    synchronized void reset() {
        open.clear();
        subjects.clear();
    }

    /** Forgets the executions and counts of the account. */
    synchronized void purgeAccount(String accountId) {
        open.keySet().removeIf(executionArn -> accountId.equals(AwsArnUtils.accountOrDefault(executionArn, null)));
        subjects.keySet().removeIf(subject -> accountId.equals(subject.accountId()));
    }

    /** Hands over what happened since the previous call and starts the next tick empty. */
    synchronized List<Drained> drain() {
        List<Drained> drained = new ArrayList<>();
        for (Map.Entry<Subject, Entry> subject : subjects.entrySet()) {
            Map<Dimensions, Snapshot> taken = new LinkedHashMap<>();
            for (Map.Entry<Dimensions, Counters> series : subject.getValue().series.entrySet()) {
                taken.put(series.getKey(), series.getValue().snapshot());
            }
            drained.add(new Drained(subject.getKey(), subject.getValue().tags, taken));
        }
        subjects.clear();
        return drained;
    }

    private Counters counters(Series series, Map<String, String> tags) {
        Entry entry = subjects.computeIfAbsent(series.subject(), ignored -> new Entry());
        if (series.subject().stateMachineArn() != null) {
            entry.tags = tags;
        }
        return entry.series.computeIfAbsent(series.dimensions(), ignored -> new Counters());
    }

    private static long timeMs(Execution exec) {
        Double stopped = exec.getStopDate();
        if (stopped == null) {
            return 0;
        }
        return Math.max(0, Math.round((stopped - exec.getStartDate()) * 1000));
    }

    /**
     * The series an execution counts in: the state machine's own, the one of the version or alias it was started
     * through, and the one of all the state machines of its account and Region. A version is named by its number
     * and an alias by its name, as the console shows them.
     */
    static List<Series> seriesOf(Execution exec) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(exec.getStateMachineArn());
        Subject machine = new Subject(arn.accountId(), arn.region(), exec.getStateMachineArn());
        List<Series> series = new ArrayList<>();
        series.add(new Series(machine, Dimensions.NONE));
        if (exec.getStateMachineVersionArn() != null) {
            series.add(new Series(machine,
                    new Dimensions(AwsArnUtils.parse(exec.getStateMachineVersionArn()).resourceId(), null)));
        }
        if (exec.getStateMachineAliasArn() != null) {
            series.add(new Series(machine,
                    new Dimensions(null, AwsArnUtils.parse(exec.getStateMachineAliasArn()).resourceId())));
        }
        series.add(new Series(new Subject(arn.accountId(), arn.region(), null), Dimensions.NONE));
        return series;
    }
}
