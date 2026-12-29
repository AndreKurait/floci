package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.core.lifecycle.Resettable;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Publishes {@code IncomingLogEvents} and {@code IncomingBytes} of {@code AWS/Logs} once a minute: what each log group
 * took in, under the dimension {@code LogGroupName}, and what all of an account's log groups in a Region did, without a
 * dimension. An event counts in its ingestion minute. A minute without events has no datapoint.
 */
@Singleton
public class CloudWatchLogsMetricsPublisher extends MinuteMetricsPublisher<CloudWatchLogsMetricsPublisher.Count>
        implements Resettable, AccountPurgeable {

    static final String NAMESPACE = "AWS/Logs";
    static final String EVENTS = "IncomingLogEvents";
    /**
     * AWS's page on the metrics has it as "the volume of log events in uncompressed bytes". That is taken as the
     * messages alone: the page doesn't name the 26 bytes for each event that count in the size of a PutLogEvents batch.
     */
    static final String BYTES = "IncomingBytes";

    private final RegionResolver regionResolver;
    private final boolean enabled;
    private final Map<Bucket, Taken> pending = new HashMap<>();
    private boolean resetting;

    record Bucket(String accountId, String region, List<Dimension> dimensions, long minute) {}
    record Count(Bucket bucket, Taken taken) {}

    record Taken(long events, long bytes) {
        Taken plus(Taken other) {
            return new Taken(events + other.events, bytes + other.bytes);
        }
    }

    @Inject
    public CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metrics, RegionResolver regionResolver,
                                          EmulatorConfig config) {
        this(metrics, regionResolver, isEnabled(config), config.services().cloudwatchmetrics().maxStoredDatapoints());
    }

    CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metrics, RegionResolver regionResolver,
                                   boolean enabled, int maxStoredDatapoints) {
        super(metrics, NAMESPACE, enabled, maxStoredDatapoints);
        this.regionResolver = regionResolver;
        this.enabled = enabled;
    }

    CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metrics, RegionResolver regionResolver,
                                   EmulatorConfig config, Clock clock, ScheduledExecutorService scheduler) {
        super(metrics, NAMESPACE, isEnabled(config), config.services().cloudwatchmetrics().maxStoredDatapoints(), clock,
                scheduler);
        this.regionResolver = regionResolver;
        this.enabled = isEnabled(config);
    }

    private static boolean isEnabled(EmulatorConfig config) {
        return config.services().cloudwatchlogs().enabled()
                && config.services().cloudwatchlogs().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
    }

    void onStart(@Observes StartupEvent ignored) {
        start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        stop();
    }

    void onLogEventsIngested(@Observes LogEventsIngested batch) {
        if (!enabled || batch.events().isEmpty()) {
            return;
        }
        String account = batch.accountId() == null || batch.accountId().isBlank()
                ? regionResolver.getAccountId() : batch.accountId();
        // PutLogEvents assigns one ingestion time to the entire accepted batch.
        long minute = Instant.ofEpochMilli(batch.events().getFirst().getIngestionTime())
                .truncatedTo(ChronoUnit.MINUTES).getEpochSecond();
        Taken taken = new Taken(batch.events().size(),
                batch.events().stream().mapToLong(CloudWatchLogsMetricsPublisher::bytes).sum());
        List<Dimension> dimensions = List.of(new Dimension("LogGroupName", batch.logGroupName()));
        Bucket group = new Bucket(account, batch.region(), dimensions, minute);
        Bucket total = new Bucket(account, batch.region(), List.of(), minute);
        synchronized (pending) {
            pending.merge(group, taken, Taken::plus);
            pending.merge(total, taken, Taken::plus);
        }
    }

    /** What was sent: a data protection policy masks what is shown. */
    private static long bytes(LogEvent event) {
        String sent = event.getUnmaskedMessage() != null ? event.getUnmaskedMessage() : event.getMessage();
        return sent == null ? 0 : sent.getBytes(StandardCharsets.UTF_8).length;
    }

    @Override
    public synchronized void publish(Instant now) {
        if (!resetting) {
            super.publish(now);
        }
    }

    @Override
    protected List<Count> collectTargets(Instant now) {
        long lastMinute = endedMinute(now);
        List<Count> counts = new ArrayList<>();
        synchronized (pending) {
            Iterator<Map.Entry<Bucket, Taken>> entries = pending.entrySet().iterator();
            while (entries.hasNext()) {
                Map.Entry<Bucket, Taken> entry = entries.next();
                if (entry.getKey().minute() <= lastMinute) {
                    counts.add(new Count(entry.getKey(), entry.getValue()));
                    entries.remove();
                }
            }
        }
        return counts;
    }

    @Override
    protected List<MetricDatum> collectDatums(Count count, long timestampSeconds) {
        Bucket bucket = count.bucket();
        Taken taken = count.taken();
        return List.of(MetricDatum.of(EVENTS, "None", taken.events(), bucket.dimensions(), bucket.minute()),
                MetricDatum.of(BYTES, "Bytes", taken.bytes(), bucket.dimensions(), bucket.minute()));
    }

    @Override
    protected String accountId(Count count) {
        return count.bucket().accountId();
    }

    @Override
    protected String region(Count count) {
        return count.bucket().region();
    }

    @Override
    protected String targetName(Count count) {
        return count.bucket().dimensions().toString();
    }

    @Override
    protected VendedResource resource(Count count) {
        return null; // The OTel enrichment page lists no metric of AWS/Logs.
    }

    /** Wait for an active tick before the reset controller wipes storage. */
    @Override
    public synchronized void beforeReset() {
        resetting = true;
    }

    @Override
    public synchronized void clear() {
        synchronized (pending) {
            pending.clear();
        }
    }

    @Override
    public synchronized void afterReset() {
        resetting = false;
    }

    @Override
    public synchronized void purgeAccount(String accountId) {
        synchronized (pending) {
            pending.keySet().removeIf(bucket -> accountId.equals(bucket.accountId()));
        }
    }
}
