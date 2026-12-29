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
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Publishes {@code IncomingLogEvents} and {@code IncomingBytes} of {@code AWS/Logs} once a minute: what each log group
 * took in, under the dimension {@code LogGroupName}, and what all of an account's log groups in a Region did, without a
 * dimension. A minute without events has no datapoint.
 */
@ApplicationScoped
public class CloudWatchLogsMetricsPublisher implements Resettable, AccountPurgeable {

    static final String NAMESPACE = "AWS/Logs";
    static final String EVENTS = "IncomingLogEvents";
    static final String BYTES = "IncomingBytes";

    /**
     * What CloudWatch Logs adds to the UTF-8 length of each event in the size of a PutLogEvents batch. Its page on
     * metrics gives no formula: IncomingBytes is "the volume of log events in uncompressed bytes".
     */
    static final int BYTES_PER_EVENT = 26;

    private final RegionResolver regionResolver;
    private final boolean enabled;
    private final MinuteMetricsPublisher<Map.Entry<Source, Taken>> publisher;
    private Map<Source, Taken> taken = new HashMap<>();

    /** A log group, or with an empty name all those of an account in a Region. No log group has an empty name. */
    private record Source(String accountId, String region, String logGroupName) {
    }

    private record Taken(long events, long bytes) {
        Taken plus(Taken other) {
            return new Taken(events + other.events, bytes + other.bytes);
        }
    }

    @Inject
    public CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metricsService, RegionResolver regionResolver,
                                          EmulatorConfig config) {
        this(metricsService, regionResolver, config, Clock.systemUTC(), Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name(NAMESPACE + "-metrics-publisher").factory()));
    }

    CloudWatchLogsMetricsPublisher(CloudWatchMetricsService metricsService, RegionResolver regionResolver,
                                   EmulatorConfig config, Clock clock, ScheduledExecutorService scheduler) {
        this.regionResolver = regionResolver;
        this.enabled = config.services().cloudwatchlogs().enabled()
                && config.services().cloudwatchlogs().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints(), clock, scheduler) {
            @Override
            protected List<Map.Entry<Source, Taken>> collectTargets(Instant now) {
                return drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(Map.Entry<Source, Taken> target, long timestampSeconds) {
                String group = target.getKey().logGroupName();
                List<Dimension> dimensions = group.isEmpty()
                        ? List.of() : List.of(new Dimension("LogGroupName", group));
                return List.of(MetricDatum.of(EVENTS, "None", target.getValue().events(), dimensions, timestampSeconds),
                        MetricDatum.of(BYTES, "Bytes", target.getValue().bytes(), dimensions, timestampSeconds));
            }

            @Override
            protected String accountId(Map.Entry<Source, Taken> target) {
                return target.getKey().accountId();
            }

            @Override
            protected String region(Map.Entry<Source, Taken> target) {
                return target.getKey().region();
            }

            @Override
            protected String targetName(Map.Entry<Source, Taken> target) {
                return target.getKey().logGroupName();
            }

            @Override
            protected VendedResource resource(Map.Entry<Source, Taken> target) {
                return null; // The OTel enrichment page lists no metric of AWS/Logs.
            }
        };
    }

    void onStart(@Observes StartupEvent ignored) {
        publisher.start();
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publisher.stop();
    }

    void publish(Instant now) {
        publisher.publish(now);
    }

    void onLogEventsIngested(@Observes LogEventsIngested ingested) {
        if (!enabled || ingested.events().isEmpty()) {
            return;
        }
        String account = ingested.accountId() == null || ingested.accountId().isBlank()
                ? regionResolver.getAccountId() : ingested.accountId();
        long bytes = 0;
        for (LogEvent event : ingested.events()) {
            // A data protection policy masks what is shown, not what was sent.
            String sent = event.getUnmaskedMessage() != null ? event.getUnmaskedMessage() : event.getMessage();
            bytes += sent.getBytes(StandardCharsets.UTF_8).length + BYTES_PER_EVENT;
        }
        Taken batch = new Taken(ingested.events().size(), bytes);
        synchronized (this) {
            taken.merge(new Source(account, ingested.region(), ingested.logGroupName()), batch, Taken::plus);
            taken.merge(new Source(account, ingested.region(), ""), batch, Taken::plus);
        }
    }

    @Override
    public synchronized void clear() {
        taken.clear();
    }

    @Override
    public synchronized void purgeAccount(String accountId) {
        taken.keySet().removeIf(source -> accountId.equals(source.accountId()));
    }

    private synchronized List<Map.Entry<Source, Taken>> drain() {
        List<Map.Entry<Source, Taken>> drained = new ArrayList<>(taken.entrySet());
        taken = new HashMap<>();
        return drained;
    }
}
