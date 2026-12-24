package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.MinuteMetricsPublisher;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.VendedResource;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;

import java.time.Instant;
import java.util.Collections;
import java.util.List;

/**
 * Supplies HealthyHostCount and UnHealthyHostCount to the minute publisher: how many targets of a target group each
 * load balancer that uses it considers healthy and unhealthy, for a group with registered targets, as Elastic Load
 * Balancing documents them for Application, Network and Gateway Load Balancers. They need no traffic.
 */
@ApplicationScoped
public class ElbV2TargetHealthMetricsPublisher {

    /** A target group in use by a load balancer. */
    private record Use(String loadBalancerArn, TargetGroup group) {
    }

    private final ElbV2Service elb;
    private final ElbV2HealthChecker health;
    private final List<MinuteMetricsPublisher<Use>> publishers;

    @Inject
    public ElbV2TargetHealthMetricsPublisher(ElbV2Service elb, ElbV2HealthChecker health,
                                             CloudWatchMetricsService metrics, EmulatorConfig config) {
        this.elb = elb;
        this.health = health;
        boolean enabled = config.services().elbv2().enabled() && config.services().elbv2().cloudwatchMetricsEnabled()
                && config.services().cloudwatchmetrics().enabled();
        int ceiling = config.services().cloudwatchmetrics().maxStoredDatapoints();
        // A mock load balancer checks nothing, so it would report that no target is healthy.
        this.publishers = config.services().elbv2().mock() ? List.of() : List.of(
                publisher("AWS/ApplicationELB", "app/", metrics, enabled, ceiling),
                publisher("AWS/NetworkELB", "net/", metrics, enabled, ceiling),
                publisher("AWS/GatewayELB", "gwy/", metrics, enabled, ceiling));
    }

    private MinuteMetricsPublisher<Use> publisher(String namespace, String kind, CloudWatchMetricsService metrics,
                                                  boolean enabled, int ceiling) {
        return new MinuteMetricsPublisher<>(metrics, namespace, enabled, ceiling) {
            @Override
            protected List<Use> collectTargets(Instant now) {
                return elb.everyAccountsTargetGroups().stream().filter(group -> !group.getTargets().isEmpty())
                        // No health checks run for functions, and AWS leaves out load balancers behind another one.
                        .filter(group -> !"lambda".equals(group.getTargetType()) && !"alb".equals(group.getTargetType()))
                        .flatMap(group -> List.copyOf(group.getLoadBalancerArns()).stream()
                                .map(arn -> new Use(arn, group)))
                        .filter(use -> after(":loadbalancer/", use.loadBalancerArn()).startsWith(kind)).toList();
            }

            @Override
            protected List<MetricDatum> collectDatums(Use target, long timestampSeconds) {
                TargetGroup group = target.group();
                String arn = group.getTargetGroupArn();
                List<Dimension> dimensions = List.of(
                        new Dimension("LoadBalancer", after(":loadbalancer/", target.loadBalancerArn())),
                        new Dimension("TargetGroup", "targetgroup/" + after(":targetgroup/", arn)));
                List<String> states = List.copyOf(group.getTargets()).stream().map(each ->
                        health.getState(arn, each.getId(), ElbV2HealthChecker.effectivePort(each, group))).toList();
                return List.of(
                        MetricDatum.of("HealthyHostCount", "Count", Collections.frequency(states, "healthy"),
                                dimensions, timestampSeconds),
                        MetricDatum.of("UnHealthyHostCount", "Count", Collections.frequency(states, "unhealthy"),
                                dimensions, timestampSeconds));
            }

            @Override
            protected String accountId(Use target) {
                return AwsArnUtils.parse(target.loadBalancerArn()).accountId();
            }

            @Override
            protected String region(Use target) {
                return AwsArnUtils.parse(target.loadBalancerArn()).region();
            }

            @Override
            protected String targetName(Use target) {
                return target.group().getTargetGroupArn();
            }

            @Override
            protected VendedResource resource(Use target) {
                return null;
            }
        };
    }

    void onStart(@Observes StartupEvent ignored) {
        publishers.forEach(MinuteMetricsPublisher::start);
    }

    void onStop(@Observes @Priority(1000) ShutdownEvent ignored) {
        publishers.forEach(MinuteMetricsPublisher::stop);
    }

    void publish(Instant now) {
        publishers.forEach(publisher -> publisher.publish(now));
    }

    private static String after(String type, String arn) {
        return arn.substring(arn.indexOf(type) + type.length());
    }
}
