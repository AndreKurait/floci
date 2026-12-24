package io.floci.aws.services.lambda;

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
 * Supplies the AWS/Lambda function metrics to the minute publisher: for each function that was invoked in the minute,
 * its Invocations, Errors, Throttles, Duration and ConcurrentExecutions, as the Lambda developer guide lists them,
 * under the {@code FunctionName}, {@code Resource} and {@code ExecutedVersion} dimension sets and, for all the
 * functions of the account's Region, with none. A version or alias with provisioned concurrency has the four metrics of
 * that beside them, under its {@code FunctionName} and {@code Resource}. A function nothing happened to in the minute
 * publishes nothing. While an invocation runs, it publishes ConcurrentExecutions alone, and a throttled request
 * Throttles alone: an alarm on too few invocations would take a 0 for a run that was missed.
 */
@ApplicationScoped
public class LambdaFunctionMetricsPublisher {

    static final String NAMESPACE = "AWS/Lambda";
    /** A function, as the user guide's "Supported resources and metrics" page for OTel enrichment names it. */
    static final String RESOURCE_TYPE = "AWS::Lambda::Function";
    private static final String COUNT = "Count";
    private static final String MILLISECONDS = "Milliseconds";

    private final MinuteMetricsPublisher<LambdaInvocationActivity.Drained> publisher;

    @Inject
    public LambdaFunctionMetricsPublisher(LambdaInvocationActivity activity, CloudWatchMetricsService metricsService,
                                          EmulatorConfig config) {
        boolean enabled = config.services().lambda().enabled() && config.services().lambda().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<LambdaInvocationActivity.Drained> collectTargets(Instant now) {
                return activity.drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(LambdaInvocationActivity.Drained target, long timestampSeconds) {
                return datums(target, timestampSeconds);
            }

            @Override
            protected String accountId(LambdaInvocationActivity.Drained target) {
                return target.subject().accountId();
            }

            @Override
            protected String region(LambdaInvocationActivity.Drained target) {
                return target.subject().region();
            }

            @Override
            protected String targetName(LambdaInvocationActivity.Drained target) {
                return target.subject().functionName() == null ? "all functions" : target.subject().functionName();
            }

            @Override
            protected VendedResource resource(LambdaInvocationActivity.Drained target) {
                return target.subject().functionName() == null
                        ? null : new VendedResource(RESOURCE_TYPE, target.arn(), target.tags());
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

    private static List<MetricDatum> datums(LambdaInvocationActivity.Drained drained, long timestamp) {
        List<MetricDatum> datums = new ArrayList<>();
        for (Map.Entry<LambdaInvocationActivity.Dimensions, LambdaInvocationActivity.Snapshot> series
                : drained.series().entrySet()) {
            List<Dimension> dimensions = dimensions(drained.subject(), series.getKey());
            LambdaInvocationActivity.Snapshot snapshot = series.getValue();
            if (snapshot.invocations() > 0) {
                datums.add(MetricDatum.of("Invocations", COUNT, snapshot.invocations(), dimensions, timestamp));
                datums.add(MetricDatum.of("Errors", COUNT, snapshot.errors(), dimensions, timestamp));
            }
            if (snapshot.invocations() > 0 || snapshot.throttles() > 0) {
                datums.add(MetricDatum.of("Throttles", COUNT, snapshot.throttles(), dimensions, timestamp));
            }
            if (snapshot.durations().count() > 0) {
                datums.add(snapshot.durations().datum("Duration", MILLISECONDS, dimensions, timestamp));
            }
            if (snapshot.concurrent() > 0) {
                datums.add(MetricDatum.of("ConcurrentExecutions", COUNT, snapshot.concurrent(), dimensions, timestamp));
            }
            snapshot.provisioned().forEach((metric, samples) ->
                    datums.add(samples.datum(metric, COUNT, dimensions, timestamp)));
        }
        return datums;
    }

    private static List<Dimension> dimensions(LambdaInvocationActivity.Subject subject,
                                              LambdaInvocationActivity.Dimensions series) {
        List<Dimension> dimensions = new ArrayList<>();
        if (subject.functionName() != null) {
            dimensions.add(new Dimension("FunctionName", subject.functionName()));
        }
        if (series.resource() != null) {
            dimensions.add(new Dimension("Resource", series.resource()));
        }
        if (series.executedVersion() != null) {
            dimensions.add(new Dimension("ExecutedVersion", series.executedVersion()));
        }
        return dimensions;
    }
}
