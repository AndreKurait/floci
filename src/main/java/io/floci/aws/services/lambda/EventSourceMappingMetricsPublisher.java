package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Supplies the AWS/Lambda event source mapping metrics of the mappings that ask for them with
 * {@code MetricsConfig.Metrics = EventCount} to the minute publisher: one sample of each event count of the
 * minute, zero when nothing happened, as the Lambda developer guide lists them for the mapping's source. A
 * disabled mapping publishes nothing.
 */
@ApplicationScoped
public class EventSourceMappingMetricsPublisher {

    static final String NAMESPACE = "AWS/Lambda";
    /** An event source mapping, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::Lambda::EventSourceMapping";
    static final String EVENT_COUNT = "EventCount";
    private static final String COUNT = "Count";

    private final EsmStore esmStore;
    private final EventSourceMappingActivity activity;
    private final MinuteMetricsPublisher<EventSourceMapping> publisher;

    @Inject
    public EventSourceMappingMetricsPublisher(EsmStore esmStore, EventSourceMappingActivity activity,
                                              CloudWatchMetricsService metricsService, EmulatorConfig config) {
        this.esmStore = esmStore;
        this.activity = activity;
        boolean enabled = config.services().lambda().enabled() && config.services().lambda().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<EventSourceMapping> collectTargets(Instant now) {
                return reporting();
            }

            @Override
            protected List<MetricDatum> collectDatums(EventSourceMapping target, long timestampSeconds) {
                return datums(target, activity.drain(target.getUuid()), timestampSeconds);
            }

            @Override
            protected String accountId(EventSourceMapping target) {
                return target.getAccountId();
            }

            @Override
            protected String region(EventSourceMapping target) {
                return target.getRegion();
            }

            @Override
            protected String targetName(EventSourceMapping target) {
                return target.getUuid();
            }

            @Override
            protected VendedResource resource(EventSourceMapping target) {
                return new VendedResource(RESOURCE_TYPE,
                        LambdaArnUtils.eventSourceMappingArn(target.getRegion(), target.getAccountId(), target.getUuid()),
                        target.getTags());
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

    /**
     * The enabled mappings with the event count metrics on. What the others did in the minute is discarded, so a
     * mapping that turns the metrics on starts from an empty minute, and a deleted mapping leaves nothing behind.
     */
    private List<EventSourceMapping> reporting() {
        List<EventSourceMapping> mappings = esmStore.listAll();
        Set<String> live = new HashSet<>();
        List<EventSourceMapping> reporting = new ArrayList<>();
        for (EventSourceMapping mapping : mappings) {
            live.add(mapping.getUuid());
            if (mapping.isEnabled() && eventCountOn(mapping) && source(mapping) != Source.OTHER) {
                reporting.add(mapping);
            } else {
                activity.drain(mapping.getUuid());
            }
        }
        activity.retainOnly(live);
        return reporting;
    }

    private static boolean eventCountOn(EventSourceMapping mapping) {
        return mapping.getMetricsConfig() != null && mapping.getMetricsConfig().getMetrics().contains(EVENT_COUNT);
    }

    /** The sources whose pollers Floci runs; the guide lists DeletedEventCount for SQS and the dropped ones for streams. */
    private enum Source { QUEUE, STREAM, OTHER }

    private static Source source(EventSourceMapping mapping) {
        String arn = mapping.getEventSourceArn();
        if (AwsArnUtils.isArnFor(arn, "sqs")) {
            return Source.QUEUE;
        }
        if (AwsArnUtils.isArnFor(arn, "kinesis") || AwsArnUtils.isArnFor(arn, "dynamodb")) {
            return Source.STREAM;
        }
        return Source.OTHER;
    }

    private static List<MetricDatum> datums(EventSourceMapping mapping, EventSourceMappingActivity.Snapshot snapshot,
                                            long timestamp) {
        List<Dimension> dimensions = List.of(new Dimension("EventSourceMappingUUID", mapping.getUuid()));
        List<MetricDatum> datums = new ArrayList<>();
        datums.add(counter("PolledEventCount", snapshot.polled(), dimensions, timestamp));
        datums.add(counter("FilteredOutEventCount", snapshot.filteredOut(), dimensions, timestamp));
        datums.add(counter("InvokedEventCount", snapshot.invoked(), dimensions, timestamp));
        datums.add(counter("FailedInvokeEventCount", snapshot.failedInvoke(), dimensions, timestamp));
        if (source(mapping) == Source.QUEUE) {
            datums.add(counter("DeletedEventCount", snapshot.deleted(), dimensions, timestamp));
        } else {
            datums.add(counter("DroppedEventCount", snapshot.dropped(), dimensions, timestamp));
            datums.add(counter("OnFailureDestinationDeliveredEventCount", snapshot.onFailureDestinationDelivered(),
                    dimensions, timestamp));
        }
        return datums;
    }

    private static MetricDatum counter(String metricName, long events, List<Dimension> dimensions, long timestamp) {
        return MetricDatum.of(metricName, COUNT, events, dimensions, timestamp);
    }
}
