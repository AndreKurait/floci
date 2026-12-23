package io.floci.aws.services.stepfunctions;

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
 * Supplies the AWS/States execution metrics to the minute publisher: for each state machine that ran an execution in
 * the minute, its ExecutionsStarted, ExecutionsSucceeded, ExecutionsFailed, ExecutionsAborted, ExecutionsTimedOut and
 * ExecutionTime, as the Step Functions developer guide lists them, under the {@code StateMachineArn}, {@code Version}
 * and {@code Alias} dimension sets and, for all the state machines of the account's Region, with none. A state
 * machine nothing happened to in the minute publishes nothing.
 */
@ApplicationScoped
public class StepFunctionsMetricsPublisher {

    static final String NAMESPACE = "AWS/States";
    /** A state machine, as the CloudFormation type that provisions it names it. */
    static final String RESOURCE_TYPE = "AWS::StepFunctions::StateMachine";
    private static final String COUNT = "Count";
    private static final String MILLISECONDS = "Milliseconds";

    private final MinuteMetricsPublisher<StepFunctionsExecutionActivity.Drained> publisher;

    @Inject
    public StepFunctionsMetricsPublisher(StepFunctionsExecutionActivity activity,
                                         CloudWatchMetricsService metricsService, EmulatorConfig config) {
        boolean enabled = config.services().stepfunctions().enabled()
                && config.services().stepfunctions().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<StepFunctionsExecutionActivity.Drained> collectTargets(Instant now) {
                return activity.drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(StepFunctionsExecutionActivity.Drained target,
                                                      long timestampSeconds) {
                return datums(target, timestampSeconds);
            }

            @Override
            protected String accountId(StepFunctionsExecutionActivity.Drained target) {
                return target.subject().accountId();
            }

            @Override
            protected String region(StepFunctionsExecutionActivity.Drained target) {
                return target.subject().region();
            }

            @Override
            protected String targetName(StepFunctionsExecutionActivity.Drained target) {
                return target.subject().stateMachineArn() == null
                        ? "all state machines" : target.subject().stateMachineArn();
            }

            @Override
            protected VendedResource resource(StepFunctionsExecutionActivity.Drained target) {
                return target.subject().stateMachineArn() == null
                        ? null : new VendedResource(RESOURCE_TYPE, target.subject().stateMachineArn(), target.tags());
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

    private static List<MetricDatum> datums(StepFunctionsExecutionActivity.Drained drained, long timestamp) {
        List<MetricDatum> datums = new ArrayList<>();
        for (Map.Entry<StepFunctionsExecutionActivity.Dimensions, StepFunctionsExecutionActivity.Snapshot> series
                : drained.series().entrySet()) {
            List<Dimension> dimensions = dimensions(drained.subject(), series.getKey());
            StepFunctionsExecutionActivity.Snapshot snapshot = series.getValue();
            datums.add(MetricDatum.of("ExecutionsStarted", COUNT, snapshot.started(), dimensions, timestamp));
            datums.add(MetricDatum.of("ExecutionsSucceeded", COUNT, snapshot.succeeded(), dimensions, timestamp));
            datums.add(MetricDatum.of("ExecutionsFailed", COUNT, snapshot.failed(), dimensions, timestamp));
            datums.add(MetricDatum.of("ExecutionsAborted", COUNT, snapshot.aborted(), dimensions, timestamp));
            datums.add(MetricDatum.of("ExecutionsTimedOut", COUNT, snapshot.timedOut(), dimensions, timestamp));
            if (snapshot.closed() > 0) {
                MetricDatum time = MetricDatum.of("ExecutionTime", MILLISECONDS, snapshot.timeSumMs(), dimensions,
                        timestamp);
                time.setSampleCount(snapshot.closed());
                time.setSum(snapshot.timeSumMs());
                time.setMinimum(snapshot.timeMinMs());
                time.setMaximum(snapshot.timeMaxMs());
                datums.add(time);
            }
        }
        return datums;
    }

    private static List<Dimension> dimensions(StepFunctionsExecutionActivity.Subject subject,
                                              StepFunctionsExecutionActivity.Dimensions series) {
        List<Dimension> dimensions = new ArrayList<>();
        if (subject.stateMachineArn() != null) {
            dimensions.add(new Dimension("StateMachineArn", subject.stateMachineArn()));
        }
        if (series.version() != null) {
            dimensions.add(new Dimension("Version", series.version()));
        }
        if (series.alias() != null) {
            dimensions.add(new Dimension("Alias", series.alias()));
        }
        return dimensions;
    }
}
