package io.floci.aws.services.elbv2;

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
 * Supplies the AWS/ApplicationELB capacity metrics of every Application Load Balancer to the minute publisher: one
 * sample each minute of {@code ConsumedLCUs} and {@code ConsumedLBCapacityUnits}, with the same value, unit
 * {@code Count} and dimension {@code LoadBalancer} ({@code app/<name>/<id>}). A load balancer that served nothing
 * still reports 0, so an idle minute is an observation and not a gap.
 *
 * <p>The value is the capacity units the minute consumed, by the AWS definition of a load balancer capacity unit: the
 * largest of four measures, each divided by what one unit covers. New connections per second count against 25,
 * active connections per minute against 3,000, processed bytes (as GB per hour) against 1, and rule evaluations per
 * second (beyond the 10 each request is free) against 1,000. AWS documents ConsumedLCUs but not
 * ConsumedLBCapacityUnits, so Floci reports the second with the value of the first.
 */
@ApplicationScoped
public class ElbV2MetricsPublisher {

    static final String NAMESPACE = "AWS/ApplicationELB";
    static final String RESOURCE_TYPE = "AWS::ElasticLoadBalancingV2::LoadBalancer";
    static final String CONSUMED_LCUS = "ConsumedLCUs";
    static final String CONSUMED_CAPACITY_UNITS = "ConsumedLBCapacityUnits";
    private static final String COUNT = "Count";
    private static final double SECONDS_PER_MINUTE = 60;
    private static final double MINUTES_PER_HOUR = 60;
    private static final double NEW_CONNECTIONS_PER_SECOND_PER_UNIT = 25;
    private static final double ACTIVE_CONNECTIONS_PER_MINUTE_PER_UNIT = 3_000;
    private static final double BYTES_PER_HOUR_PER_UNIT = 1024.0 * 1024 * 1024;
    private static final double RULE_EVALUATIONS_PER_SECOND_PER_UNIT = 1_000;
    private static final long FREE_RULE_EVALUATIONS_PER_REQUEST = 10;

    private final MinuteMetricsPublisher<Target> publisher;

    /** One load balancer's samples for the minute: its identity and what its traffic added. */
    private record Target(ElbV2Service.ApplicationBalancer balancer, ElbV2LoadBalancerActivity.Snapshot activity) {}

    @Inject
    public ElbV2MetricsPublisher(ElbV2Service elbV2Service, ElbV2DataPlane dataPlane,
                                 CloudWatchMetricsService metricsService, EmulatorConfig config) {
        boolean enabled = config.services().elbv2().enabled() && !config.services().elbv2().mock()
                && config.services().elbv2().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        dataPlane.countActivity(enabled);
        this.publisher = new MinuteMetricsPublisher<>(metricsService, NAMESPACE, enabled,
                config.services().cloudwatchmetrics().maxStoredDatapoints()) {
            @Override
            protected List<Target> collectTargets(Instant now) {
                // Drain first: the counts are the minute that just ended, whatever the listing finds.
                Map<String, ElbV2LoadBalancerActivity.Snapshot> activity = dataPlane.drainActivity();
                List<Target> targets = new ArrayList<>();
                for (ElbV2Service.ApplicationBalancer balancer : elbV2Service.applicationLoadBalancers()) {
                    targets.add(new Target(balancer, activity.getOrDefault(balancer.loadBalancerArn(),
                            new ElbV2LoadBalancerActivity.Snapshot(0, 0, 0, 0, 0))));
                }
                return targets;
            }

            @Override
            protected List<MetricDatum> collectDatums(Target target, long timestampSeconds) {
                return datums(target.balancer().loadBalancerArn(), target.activity(), timestampSeconds);
            }

            @Override
            protected String accountId(Target target) {
                return target.balancer().accountId();
            }

            @Override
            protected String region(Target target) {
                return target.balancer().region();
            }

            @Override
            protected String targetName(Target target) {
                return target.balancer().loadBalancerArn();
            }

            // shortcut: the load balancer's tags are not copied onto its vended resource; upgrade when a test needs them.
            @Override
            protected VendedResource resource(Target target) {
                return new VendedResource(RESOURCE_TYPE, target.balancer().loadBalancerArn(), Map.of());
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

    static List<MetricDatum> datums(String loadBalancerArn, ElbV2LoadBalancerActivity.Snapshot activity,
                                    long timestamp) {
        List<Dimension> dimensions = List.of(new Dimension("LoadBalancer",
                ElbV2AccessLogs.loadBalancerId(loadBalancerArn)));
        double units = capacityUnits(activity);
        return List.of(
                MetricDatum.of(CONSUMED_LCUS, COUNT, units, dimensions, timestamp),
                MetricDatum.of(CONSUMED_CAPACITY_UNITS, COUNT, units, dimensions, timestamp));
    }

    /** The capacity units one minute of {@code activity} consumed: the largest of the four measures. */
    static double capacityUnits(ElbV2LoadBalancerActivity.Snapshot activity) {
        double newConnections = activity.newConnections() / SECONDS_PER_MINUTE
                / NEW_CONNECTIONS_PER_SECOND_PER_UNIT;
        double activeConnections = activity.activeConnections() / ACTIVE_CONNECTIONS_PER_MINUTE_PER_UNIT;
        double bytes = activity.processedBytes() * MINUTES_PER_HOUR / BYTES_PER_HOUR_PER_UNIT;
        long billable = Math.max(0, activity.ruleEvaluations()
                - FREE_RULE_EVALUATIONS_PER_REQUEST * activity.requests());
        double rules = billable / SECONDS_PER_MINUTE / RULE_EVALUATIONS_PER_SECOND_PER_UNIT;
        return Math.max(Math.max(newConnections, activeConnections), Math.max(bytes, rules));
    }
}
