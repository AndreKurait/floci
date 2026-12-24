package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.EmbeddedMetricFormat;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Publishes the metrics that log events declare of themselves in the {@link EmbeddedMetricFormat}, in the account and
 * Region of the log group. It needs no filter and no header, as on AWS.
 */
@ApplicationScoped
public class CloudWatchLogsEmbeddedMetrics {

    private static final Logger LOG = Logger.getLogger(CloudWatchLogsEmbeddedMetrics.class);

    private final CloudWatchMetricsService metrics;
    private final boolean enabled;
    private final int maxStoredDatapoints;
    private final Clock clock;
    /** The minute in which each namespace was last held to {@link #maxStoredDatapoints}. */
    private final Map<String, Long> trimmedAt = new ConcurrentHashMap<>();

    @Inject
    public CloudWatchLogsEmbeddedMetrics(CloudWatchMetricsService metrics, EmulatorConfig config) {
        this(metrics, config.services().cloudwatchlogs().enabled() && config.services().cloudwatchmetrics().enabled(),
                config.services().cloudwatchmetrics().maxStoredDatapoints(), Clock.systemUTC());
    }

    CloudWatchLogsEmbeddedMetrics(CloudWatchMetricsService metrics, boolean enabled, int maxStoredDatapoints,
                                  Clock clock) {
        this.metrics = metrics;
        this.enabled = enabled;
        this.maxStoredDatapoints = maxStoredDatapoints;
        this.clock = clock;
    }

    void onLogEventsIngested(@Observes LogEventsIngested ingested) {
        if (!enabled) {
            return;
        }
        Instant now = clock.instant();
        for (LogEvent event : ingested.events()) {
            for (EmbeddedMetricFormat.Declared declared : EmbeddedMetricFormat.read(event.getMessage(), now)) {
                try {
                    metrics.putMetricDataForAccount(ingested.accountId(), declared.namespace(), declared.datums(),
                            ingested.region());
                    trim(declared.namespace(), now.getEpochSecond() / 60);
                } catch (RuntimeException e) {
                    // The log event is stored, whatever becomes of its metrics.
                    LOG.errorv(e, "Cannot publish the metrics in a log event: region={0}, group={1}, namespace={2}",
                            ingested.region(), ingested.logGroupName(), declared.namespace());
                }
            }
        }
    }

    /** A service can log metrics at every call, and each sample stays in memory. They are counted once a minute. */
    private void trim(String namespace, long minute) {
        Long before = maxStoredDatapoints > 0 ? trimmedAt.put(namespace, minute) : Long.valueOf(minute);
        if (before == null || before != minute) {
            metrics.deleteOldestMetricData(namespace, maxStoredDatapoints);
        }
    }
}
