package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The dimensions and the reporting criteria of the Elastic Load Balancing user guides. */
class ElbV2TargetHealthMetricsPublisherTest {

    private static final String REGION = "eu-west-1";
    private static final String ACCOUNT = "111122223333";
    private static final String PREFIX = "arn:aws:elasticloadbalancing:" + REGION + ":" + ACCOUNT + ":";
    private static final String NETWORK = "net/my-load-balancer/50dc6c495c0c9188";
    private static final String APPLICATION = "app/my-load-balancer/6d0ecf831eec9f09";
    private static final String GROUP = "targetgroup/my-targets/73e2d6bc24d8a067";
    private static final Instant TICK = Instant.parse("2026-12-24T08:01:01Z");

    private final ElbV2Service elb = mock(ElbV2Service.class);
    private final ElbV2HealthChecker health = mock(ElbV2HealthChecker.class);
    private final CloudWatchMetricsService cloudWatch = new CloudWatchMetricsService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));

    /** Each target's id is its state. */
    private final TargetGroup group = group("healthy", "healthy", "unhealthy", "initial");

    @Test
    void aGroupIsCountedForEachLoadBalancerThatUsesIt() {
        group.setLoadBalancerArns(List.of(PREFIX + "loadbalancer/" + NETWORK, PREFIX + "loadbalancer/" + APPLICATION));

        publish(false);

        assertEquals(List.of(2.0), counts("AWS/NetworkELB", "HealthyHostCount", NETWORK));
        assertEquals(List.of(1.0), counts("AWS/NetworkELB", "UnHealthyHostCount", NETWORK));
        assertEquals(List.of(2.0), counts("AWS/ApplicationELB", "HealthyHostCount", APPLICATION));
        assertEquals(List.of(1.0), counts("AWS/ApplicationELB", "UnHealthyHostCount", APPLICATION));
        assertEquals(List.of(), counts("AWS/NetworkELB", "HealthyHostCount", APPLICATION));
    }

    @Test
    void aGroupWithoutTargetsAndOneThatNobodyUsesPublishNothing() {
        TargetGroup unused = group("healthy");
        group.setLoadBalancerArns(List.of(PREFIX + "loadbalancer/" + NETWORK));
        group.setTargets(List.of());

        publish(false, group, unused);

        assertEquals(List.of(), cloudWatch.listMetrics("AWS/NetworkELB", null, null, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"lambda", "alb"})
    void functionsAndLoadBalancersAreNoHosts(String targetType) {
        group.setLoadBalancerArns(List.of(PREFIX + "loadbalancer/" + NETWORK));
        group.setTargetType(targetType);

        publish(false);

        assertEquals(List.of(), cloudWatch.listMetrics("AWS/NetworkELB", null, null, REGION));
    }

    /** It checks no target, and none of them being healthy would be wrong. */
    @Test
    void aMockLoadBalancerPublishesNothing() {
        group.setLoadBalancerArns(List.of(PREFIX + "loadbalancer/" + NETWORK));

        publish(true);

        assertEquals(List.of(), cloudWatch.listMetrics("AWS/NetworkELB", null, null, REGION));
    }

    private void publish(boolean mockMode) {
        publish(mockMode, group);
    }

    private void publish(boolean mockMode, TargetGroup... groups) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().elbv2().enabled()).thenReturn(true);
        when(config.services().elbv2().cloudwatchMetricsEnabled()).thenReturn(true);
        when(config.services().cloudwatchmetrics().enabled()).thenReturn(true);
        when(config.services().elbv2().mock()).thenReturn(mockMode);
        when(elb.everyAccountsTargetGroups()).thenReturn(List.of(groups));
        when(health.getState(anyString(), anyString(), anyInt())).thenAnswer(call -> call.getArgument(1));

        new ElbV2TargetHealthMetricsPublisher(elb, health, cloudWatch, config).publish(TICK);
    }

    private static TargetGroup group(String... states) {
        TargetGroup group = new TargetGroup();
        group.setTargetGroupArn(PREFIX + GROUP);
        group.setTargetType("ip");
        group.setPort(80);
        group.setTargets(Stream.of(states).map(state -> {
            TargetDescription target = new TargetDescription();
            target.setId(state);
            return target;
        }).toList());
        return group;
    }

    private List<Double> counts(String namespace, String metric, String loadBalancer) {
        return cloudWatch.getMetricStatistics(namespace, metric, List.of(new Dimension("LoadBalancer", loadBalancer),
                        new Dimension("TargetGroup", GROUP)), TICK.minusSeconds(61), TICK, 60, List.of("Average"),
                null, REGION).stream().map(Datapoint::average).toList();
    }
}
