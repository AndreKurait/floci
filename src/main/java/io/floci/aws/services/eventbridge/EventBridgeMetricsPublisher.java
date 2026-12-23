package io.floci.aws.services.eventbridge;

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
 * Supplies the AWS/Events metrics to the minute publisher: for each rule that an event or a schedule triggered or that
 * invoked a target in the minute, its TriggeredRules, MatchedEvents, Invocations, FailedInvocations,
 * InvocationAttempts and DeadLetterInvocations, as the EventBridge user guide lists them, under the {@code RuleName}
 * dimension for a rule on the default event bus and {@code EventBusName} with {@code RuleName} for a rule on a custom
 * one. The triggered rules and matched events of an event bus, and the triggered rules, invocations, failed
 * invocations, invocation attempts and dead-letter invocations of all the rules of the account's Region, are
 * published for their own dimension sets. RetryInvocationAttempts, ThrottledRules, InvocationsSentToDlq and
 * InvocationsFailedToBeSentToDlq join them in a minute where they are not zero, the first two also for the Region and
 * the last two for the rule only. A rule nothing happened to in the minute publishes nothing.
 */
@ApplicationScoped
public class EventBridgeMetricsPublisher {

    static final String NAMESPACE = "AWS/Events";
    /** A rule, as the CloudFormation type that provisions it names it. */
    static final String RESOURCE_TYPE = "AWS::Events::Rule";
    private static final String COUNT = "Count";
    private static final String DEFAULT_BUS = "default";

    private final MinuteMetricsPublisher<EventBridgeMetricsActivity.Drained> publisher;

    @Inject
    public EventBridgeMetricsPublisher(EventBridgeMetricsActivity activity, CloudWatchMetricsService metricsService,
                                       EmulatorConfig config) {
        boolean enabled = config.services().eventbridge().enabled()
                && config.services().eventbridge().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<EventBridgeMetricsActivity.Drained> collectTargets(Instant now) {
                return activity.drain();
            }

            @Override
            protected List<MetricDatum> collectDatums(EventBridgeMetricsActivity.Drained target,
                                                      long timestampSeconds) {
                return datums(target, timestampSeconds);
            }

            @Override
            protected String accountId(EventBridgeMetricsActivity.Drained target) {
                return target.subject().accountId();
            }

            @Override
            protected String region(EventBridgeMetricsActivity.Drained target) {
                return target.subject().region();
            }

            @Override
            protected String targetName(EventBridgeMetricsActivity.Drained target) {
                return target.subject().ruleArn() == null ? "all rules" : target.subject().ruleArn();
            }

            @Override
            protected VendedResource resource(EventBridgeMetricsActivity.Drained target) {
                return target.subject().ruleArn() == null
                        ? null : new VendedResource(RESOURCE_TYPE, target.subject().ruleArn(), target.tags());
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

    private static List<MetricDatum> datums(EventBridgeMetricsActivity.Drained drained, long timestamp) {
        List<MetricDatum> datums = new ArrayList<>();
        for (Map.Entry<EventBridgeMetricsActivity.Dimensions, EventBridgeMetricsActivity.Snapshot> series
                : drained.series().entrySet()) {
            EventBridgeMetricsActivity.Dimensions key = series.getKey();
            EventBridgeMetricsActivity.Snapshot snapshot = series.getValue();
            List<Dimension> dimensions = dimensions(key);
            boolean ofRule = key.ruleName() != null;
            boolean ofBus = key.busName() != null && !ofRule;
            datums.add(MetricDatum.of("TriggeredRules", COUNT, snapshot.triggeredRules(), dimensions, timestamp));
            if (ofRule || ofBus) {
                datums.add(MetricDatum.of("MatchedEvents", COUNT, snapshot.matchedEvents(), dimensions, timestamp));
            }
            if (!ofBus) {
                datums.add(MetricDatum.of("Invocations", COUNT, snapshot.invocations(), dimensions, timestamp));
                datums.add(MetricDatum.of("FailedInvocations", COUNT, snapshot.failedInvocations(), dimensions,
                        timestamp));
                datums.add(MetricDatum.of("InvocationAttempts", COUNT, snapshot.invocationAttempts(), dimensions,
                        timestamp));
                datums.add(MetricDatum.of("DeadLetterInvocations", COUNT, snapshot.deadLetterInvocations(),
                        dimensions, timestamp));
                addWhenNotZero(datums, "RetryInvocationAttempts", snapshot.retryInvocationAttempts(), dimensions,
                        timestamp);
                addWhenNotZero(datums, "ThrottledRules", snapshot.throttledRules(), dimensions, timestamp);
                addWhenNotZero(datums, "InvocationsSentToDlq", snapshot.invocationsSentToDlq(), dimensions,
                        timestamp);
                addWhenNotZero(datums, "InvocationsFailedToBeSentToDlq", snapshot.invocationsFailedToBeSentToDlq(),
                        dimensions, timestamp);
            }
        }
        return datums;
    }

    /** EventBridge sends these metrics to CloudWatch only when they are not zero. */
    private static void addWhenNotZero(List<MetricDatum> datums, String name, long value, List<Dimension> dimensions,
                                       long timestamp) {
        if (value != 0) {
            datums.add(MetricDatum.of(name, COUNT, value, dimensions, timestamp));
        }
    }

    /** A rule on the default event bus is named by its {@code RuleName} alone; any other series names its bus. */
    private static List<Dimension> dimensions(EventBridgeMetricsActivity.Dimensions key) {
        List<Dimension> dimensions = new ArrayList<>();
        boolean defaultBusRule = key.ruleName() != null && DEFAULT_BUS.equals(key.busName());
        if (key.busName() != null && !defaultBusRule) {
            dimensions.add(new Dimension("EventBusName", key.busName()));
        }
        if (key.ruleName() != null) {
            dimensions.add(new Dimension("RuleName", key.ruleName()));
        }
        return dimensions;
    }
}
