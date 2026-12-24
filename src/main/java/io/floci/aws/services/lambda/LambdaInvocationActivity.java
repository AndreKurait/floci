package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudwatch.metrics.MetricSamples;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * What the function invocations did since the last AWS/Lambda function metrics tick: the invocations that ran, the
 * ones that ended in a function error, the requests that were throttled, how long the ones that ran took, and how many
 * were running at once. Each is kept for the function, for the version or alias it was invoked by, for the version an
 * alias ran, and for all the functions of its account and Region, the dimension sets the Lambda developer guide lists.
 */
@ApplicationScoped
public class LambdaInvocationActivity {

    /** A function, or all the functions of an account's Region when {@code functionName} is null. */
    record Subject(String accountId, String region, String functionName) {
    }

    /** The {@code Resource} and {@code ExecutedVersion} dimensions of a series; null when it has none. */
    record Dimensions(String resource, String executedVersion) {
        static final Dimensions NONE = new Dimensions(null, null);
    }

    record Series(Subject subject, Dimensions dimensions) {
    }

    /**
     * An invocation in flight, holding its place in the concurrency of each series it counts in. {@code provisioned} is
     * the one whose provisioned concurrency it uses, or null.
     */
    record Started(List<Series> series, Series provisioned) {
    }

    /**
     * What one series saw within one tick. {@code concurrent} is the most invocations that ran at once.
     * {@code provisioned} has the metrics of provisioned concurrency by their names, none where none is configured.
     */
    record Snapshot(long invocations, long errors, long throttles, MetricSamples durations, long concurrent,
                    Map<String, MetricSamples> provisioned) {
    }

    /** One subject's series of a tick, with the resource the subject's metrics measure. */
    record Drained(Subject subject, String arn, Map<String, String> tags, Map<Dimensions, Snapshot> series) {
    }

    private static final class Counters {
        long invocations;
        long errors;
        long throttles;
        MetricSamples durations = new MetricSamples();
        long inFlight;
        long peak;
        long provisionedInFlight;
        Map<String, MetricSamples> provisioned = new LinkedHashMap<>();

        Snapshot take() {
            Snapshot snapshot = new Snapshot(invocations, errors, throttles, durations, peak, provisioned);
            invocations = 0;
            errors = 0;
            throttles = 0;
            durations = new MetricSamples();
            peak = inFlight;
            provisioned = new LinkedHashMap<>();
            return snapshot;
        }

        boolean idle() {
            return inFlight == 0 && invocations == 0 && throttles == 0 && peak == 0;
        }
    }

    private static final class Entry {
        String arn;
        Map<String, String> tags = Map.of();
        final Map<Dimensions, Counters> series = new HashMap<>();
    }

    private final Map<Subject, Entry> subjects = new LinkedHashMap<>();

    /** An invocation begins to run: counts it in the concurrency of the function, its alias or version, and the Region. */
    Started started(LambdaFunction fn, String qualifier) {
        List<Series> series = seriesOf(fn, qualifier);
        synchronized (this) {
            for (Series each : series) {
                Counters counters = counters(each, fn);
                counters.inFlight++;
                counters.peak = Math.max(counters.peak, counters.inFlight);
            }
        }
        return new Started(series, null);
    }

    /**
     * As {@link #started(LambdaFunction, String)}, by a version or alias that has {@code configured} provisioned
     * concurrency, 0 for none. The invocation runs {@code onProvisioned} or, with all of it in use, on demand. Lambda
     * sends the current count, and the share of the configured one that it is, for each invocation.
     */
    Started started(LambdaFunction fn, String qualifier, int configured, boolean onProvisioned) {
        Started started = started(fn, qualifier);
        if (configured == 0) {
            return started;
        }
        Series resource = started.series().get(1);
        synchronized (this) {
            Counters counters = existing(resource);
            counters.provisionedInFlight += onProvisioned ? 1 : 0;
            Map.of("ProvisionedConcurrencyInvocations", onProvisioned ? 1.0 : 0.0,
                    "ProvisionedConcurrencySpilloverInvocations", onProvisioned ? 0.0 : 1.0,
                    "ProvisionedConcurrentExecutions", (double) counters.provisionedInFlight,
                    "ProvisionedConcurrencyUtilization", (double) counters.provisionedInFlight / configured)
                    .forEach((metric, value) ->
                            counters.provisioned.computeIfAbsent(metric, ignored -> new MetricSamples()).add(value));
        }
        return new Started(started.series(), onProvisioned ? resource : null);
    }

    /** An invocation ran to its end, with a function error or not, and took {@code durationMs} when that is known. */
    void completed(Started started, boolean functionError, long durationMs) {
        synchronized (this) {
            for (Series each : started.series()) {
                Counters counters = existing(each);
                counters.invocations++;
                if (functionError) {
                    counters.errors++;
                }
                if (durationMs >= 0) {
                    counters.durations.add(durationMs);
                }
            }
        }
    }

    /** An invocation no longer runs, whether it completed or not. */
    void released(Started started) {
        synchronized (this) {
            for (Series each : started.series()) {
                Counters counters = existing(each);
                counters.inFlight = Math.max(0, counters.inFlight - 1);
            }
            if (started.provisioned() != null) {
                existing(started.provisioned()).provisionedInFlight--;
            }
        }
    }

    /** A request that the function's concurrency or Lambda's own budget turned away. */
    void throttled(LambdaFunction fn, String qualifier) {
        List<Series> series = seriesOf(fn, qualifier);
        synchronized (this) {
            for (Series each : series) {
                counters(each, fn).throttles++;
            }
        }
    }

    /**
     * Hands over what happened since the previous call and starts the next tick from what still runs. A series
     * that did nothing and runs nothing is forgotten, so the activity of a function that went quiet does not stay.
     */
    synchronized List<Drained> drain() {
        List<Drained> drained = new ArrayList<>();
        Iterator<Map.Entry<Subject, Entry>> subjectIterator = subjects.entrySet().iterator();
        while (subjectIterator.hasNext()) {
            Map.Entry<Subject, Entry> subject = subjectIterator.next();
            Entry entry = subject.getValue();
            Map<Dimensions, Snapshot> taken = new LinkedHashMap<>();
            Iterator<Map.Entry<Dimensions, Counters>> seriesIterator = entry.series.entrySet().iterator();
            while (seriesIterator.hasNext()) {
                Map.Entry<Dimensions, Counters> series = seriesIterator.next();
                Counters counters = series.getValue();
                boolean wasIdle = counters.idle();
                Snapshot snapshot = counters.take();
                if (!wasIdle) {
                    taken.put(series.getKey(), snapshot);
                }
                if (counters.idle()) {
                    seriesIterator.remove();
                }
            }
            if (!taken.isEmpty()) {
                drained.add(new Drained(subject.getKey(), entry.arn, entry.tags, taken));
            }
            if (entry.series.isEmpty()) {
                subjectIterator.remove();
            }
        }
        return drained;
    }

    private Counters counters(Series series, LambdaFunction fn) {
        Entry entry = subjects.computeIfAbsent(series.subject(), ignored -> new Entry());
        if (series.subject().functionName() != null) {
            entry.arn = fn.getFunctionArn();
            entry.tags = fn.getTags() == null ? Map.of() : fn.getTags();
        }
        return entry.series.computeIfAbsent(series.dimensions(), ignored -> new Counters());
    }

    private Counters existing(Series series) {
        Entry entry = subjects.get(series.subject());
        Counters counters = entry == null ? null : entry.series.get(series.dimensions());
        if (counters == null) {
            // A series that runs is never forgotten, so this only guards a release or completion with no start.
            Entry created = subjects.computeIfAbsent(series.subject(), ignored -> new Entry());
            counters = created.series.computeIfAbsent(series.dimensions(), ignored -> new Counters());
        }
        return counters;
    }

    /**
     * The series an invocation of {@code fn} by {@code qualifier} counts in. An unqualified invocation has only the
     * function's own; a version or alias adds its {@code Resource}, and an alias the {@code ExecutedVersion} it ran.
     */
    static List<Series> seriesOf(LambdaFunction fn, String qualifier) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(fn.getFunctionArn());
        Subject function = new Subject(arn.accountId(), arn.region(), fn.getFunctionName());
        List<Series> series = new ArrayList<>();
        series.add(new Series(function, Dimensions.NONE));
        series.add(new Series(function, new Dimensions(
                qualifier == null ? fn.getFunctionName() : fn.getFunctionName() + ":" + qualifier, null)));
        if (qualifier != null && !Objects.equals(qualifier, fn.getVersion())) {
            series.add(new Series(function, new Dimensions(fn.getFunctionName() + ":" + qualifier, fn.getVersion())));
        }
        series.add(new Series(new Subject(arn.accountId(), arn.region(), null), Dimensions.NONE));
        return series;
    }
}
