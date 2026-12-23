package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Supplies the AWS/S3 request metrics of every bucket filter that saw a request in the minute to the minute
 * publisher, shaped as S3 sends them: one sample per request that the filter selected, for each metric that
 * request has, and nothing for a filter or a metric with no request in the minute.
 */
@ApplicationScoped
public class S3RequestMetricsPublisher {

    static final String NAMESPACE = "AWS/S3";
    /** A bucket, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::S3::Bucket";
    private static final String COUNT = "Count";
    private static final String BYTES = "Bytes";
    private static final String MILLISECONDS = "Milliseconds";

    private final MinuteMetricsPublisher<S3RequestMetricsActivity.Drained> publisher;

    @Inject
    public S3RequestMetricsPublisher(S3RequestMetricsActivity activity, CloudWatchMetricsService metricsService,
                                     EmulatorConfig config) {
        boolean enabled = config.services().s3().enabled() && config.services().s3().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<S3RequestMetricsActivity.Drained> collectTargets(Instant now) {
                return activity.drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(S3RequestMetricsActivity.Drained target,
                                                      long timestampSeconds) {
                return datums(target, timestampSeconds);
            }

            @Override
            protected String accountId(S3RequestMetricsActivity.Drained target) {
                return target.target().accountId();
            }

            @Override
            protected String region(S3RequestMetricsActivity.Drained target) {
                return target.target().region();
            }

            @Override
            protected String targetName(S3RequestMetricsActivity.Drained target) {
                return target.target().bucket() + "/" + target.target().filterId();
            }

            @Override
            protected VendedResource resource(S3RequestMetricsActivity.Drained target) {
                return new VendedResource(RESOURCE_TYPE, target.target().arn(), target.target().tags());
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

    private static List<MetricDatum> datums(S3RequestMetricsActivity.Drained drained, long timestamp) {
        S3RequestMetricsActivity.Target target = drained.target();
        List<Dimension> dimensions = List.of(new Dimension("BucketName", target.bucket()),
                new Dimension("FilterId", target.filterId()));
        List<MetricDatum> datums = new ArrayList<>();
        for (Map.Entry<String, S3RequestMetricsActivity.Samples> metric : drained.samples().entrySet()) {
            S3RequestMetricsActivity.Samples samples = metric.getValue();
            MetricDatum datum = MetricDatum.of(metric.getKey(), unit(metric.getKey()), samples.sum(), dimensions,
                    timestamp);
            datum.setSampleCount(samples.count());
            datum.setSum(samples.sum());
            datum.setMinimum(samples.minimum());
            datum.setMaximum(samples.maximum());
            datums.add(datum);
        }
        return datums;
    }

    private static String unit(String metric) {
        return switch (metric) {
            case S3RequestMetricsActivity.BYTES_DOWNLOADED, S3RequestMetricsActivity.BYTES_UPLOADED -> BYTES;
            case S3RequestMetricsActivity.FIRST_BYTE_LATENCY, S3RequestMetricsActivity.TOTAL_REQUEST_LATENCY ->
                    MILLISECONDS;
            default -> COUNT;
        };
    }
}
