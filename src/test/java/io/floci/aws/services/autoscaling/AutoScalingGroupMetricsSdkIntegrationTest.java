package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.autoscaling.model.EnabledMetric;
import software.amazon.awssdk.services.cloudwatch.CloudWatchClient;
import software.amazon.awssdk.services.cloudwatch.model.Datapoint;
import software.amazon.awssdk.services.cloudwatch.model.Dimension;
import software.amazon.awssdk.services.cloudwatch.model.Metric;
import software.amazon.awssdk.services.cloudwatch.model.StandardUnit;
import software.amazon.awssdk.services.cloudwatch.model.Statistic;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(180)
class AutoScalingGroupMetricsSdkIntegrationTest {
    private static final Set<String> BASIC = Set.of("GroupMinSize", "GroupMaxSize", "GroupDesiredCapacity",
            "GroupInServiceInstances", "GroupPendingInstances", "GroupStandbyInstances",
            "GroupTerminatingInstances", "GroupTotalInstances");
    private static final String GROUP = "asg-metrics";
    private static final Dimension DIMENSION = Dimension.builder().name("AutoScalingGroupName").value(GROUP).build();

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount anotherAccount = new TestAccount();
    private final AutoScalingClient asg = account.client(AutoScalingClient.builder());
    private final CloudWatchClient cloudWatch = account.client(CloudWatchClient.builder());

    /** Publishes once a minute in the background; the tests run its minute themselves instead of waiting for it. */
    @Inject
    AutoScalingMetricsPublisher publisher;

    @BeforeEach
    void createGroup() {
        create(asg, "us-east-1a");
    }

    @Test
    void selectedMetricsProduceUnitlessZeroCapacityDatapoints() {
        enable("GroupMinSize", "GroupDesiredCapacity");
        assertEquals(Set.of("GroupMinSize", "GroupDesiredCapacity"), enabled());
        awaitMetrics(Set.of("GroupMinSize", "GroupDesiredCapacity"));
        assertTrue(points("GroupMaxSize").isEmpty());
        assertEquals(List.of("GroupDesiredCapacity", "GroupMinSize"), metricNames(cloudWatch));
    }

    @Test
    void omittedMetricListPublishesAllEightBasicMetrics() {
        enable();
        assertTrue(enabled().containsAll(BASIC));
        awaitMetrics(BASIC);
        assertTrue(metricNames(cloudWatch).containsAll(BASIC));
    }

    @Test
    void collectionStartsDisabledWithoutAnInitialDatapoint() {
        assertTrue(enabled().isEmpty());
        assertTrue(metricNames(cloudWatch).isEmpty());
        for (String metric : BASIC) {
            assertTrue(points(metric).isEmpty());
        }
    }

    @Test
    void enablingAnotherSelectionKeepsPreviouslyEnabledMetrics() {
        enable("GroupMinSize");
        enable("GroupMaxSize", "GroupDesiredCapacity");
        assertEquals(Set.of("GroupMinSize", "GroupMaxSize", "GroupDesiredCapacity"), enabled());
    }

    @Test
    void disablingASelectionKeepsOtherEnabledMetrics() {
        enable("GroupMinSize", "GroupMaxSize", "GroupDesiredCapacity");
        asg.disableMetricsCollection(request -> request.autoScalingGroupName(GROUP).metrics("GroupMaxSize"));
        assertEquals(Set.of("GroupMinSize", "GroupDesiredCapacity"), enabled());
    }

    @Test
    void omittedDisableSelectionRemovesAllEnabledMetrics() {
        enable();
        asg.disableMetricsCollection(request -> request.autoScalingGroupName(GROUP));
        assertTrue(enabled().isEmpty());
    }

    @Test
    void rejectedMetricOrGranularityPreservesTheCompleteGroup() {
        enable("GroupMinSize");
        AutoScalingGroup before = read(asg);
        AwsSdkErrors.assertAwsError("ValidationError", 400, () -> enable("GroupMaxSize", "UnrecognizedGroupMetric"));
        assertTrue(before.equalsBySdkFields(read(asg)));
        AwsSdkErrors.assertAwsError("ValidationError", 400, () -> asg.enableMetricsCollection(request -> request
                .autoScalingGroupName(GROUP).granularity("5Minute").metrics("GroupMaxSize")));
        assertTrue(before.equalsBySdkFields(read(asg)));
    }

    @Test
    void collectionSelectionIsIsolatedByAccountAndRegion() {
        AutoScalingClient otherAccount = anotherAccount.client(AutoScalingClient.builder());
        AutoScalingClient otherRegion = account.client(AutoScalingClient.builder(), Region.US_WEST_2);
        create(otherAccount, "us-east-1a");
        create(otherRegion, "us-west-2a");
        AutoScalingGroup accountBefore = read(otherAccount);
        AutoScalingGroup regionBefore = read(otherRegion);
        enable("GroupDesiredCapacity");
        assertEquals(Set.of("GroupDesiredCapacity"), enabled());
        assertTrue(accountBefore.equalsBySdkFields(read(otherAccount)));
        assertTrue(regionBefore.equalsBySdkFields(read(otherRegion)));
        assertTrue(metricNames(anotherAccount.client(CloudWatchClient.builder())).isEmpty());
        assertTrue(metricNames(account.client(CloudWatchClient.builder(), Region.US_WEST_2)).isEmpty());
    }

    private static void create(AutoScalingClient client, String zone) {
        client.createLaunchConfiguration(request -> request.launchConfigurationName(GROUP)
                .imageId("ami-12345678").instanceType("t3.micro"));
        client.createAutoScalingGroup(request -> request.autoScalingGroupName(GROUP).launchConfigurationName(GROUP)
                .minSize(0).maxSize(0).desiredCapacity(0).availabilityZones(zone));
    }

    private static AutoScalingGroup read(AutoScalingClient client) {
        return client.describeAutoScalingGroups(request -> request.autoScalingGroupNames(GROUP))
                .autoScalingGroups().getFirst();
    }

    private Set<String> enabled() {
        return read(asg).enabledMetrics().stream().map(EnabledMetric::metric).collect(Collectors.toSet());
    }

    private void enable(String... metrics) {
        asg.enableMetricsCollection(request -> request.autoScalingGroupName(GROUP).granularity("1Minute")
                .metrics(metrics));
    }

    private List<Datapoint> points(String metric) {
        Instant now = Instant.now();
        return cloudWatch.getMetricStatistics(request -> request.namespace("AWS/AutoScaling")
                .metricName(metric).dimensions(DIMENSION).startTime(now.minusSeconds(240))
                .endTime(now.plusSeconds(60)).period(60)
                .statistics(Statistic.SAMPLE_COUNT, Statistic.MINIMUM, Statistic.MAXIMUM,
                        Statistic.AVERAGE, Statistic.SUM)).datapoints();
    }

    /** The group's metrics in the order of their names, each listed once. */
    private static List<String> metricNames(CloudWatchClient client) {
        List<Metric> metrics = client.listMetricsPaginator(request -> request.namespace("AWS/AutoScaling")
                .dimensions(filter -> filter.name(DIMENSION.name()).value(GROUP))).metrics().stream().toList();
        for (Metric metric : metrics) {
            assertEquals("AWS/AutoScaling", metric.namespace());
            assertEquals(List.of(DIMENSION), metric.dimensions());
        }
        List<String> names = metrics.stream().map(Metric::metricName).sorted().toList();
        assertEquals(names.stream().distinct().toList(), names);
        return names;
    }

    private void awaitMetrics(Set<String> expected) {
        for (String metric : new TreeSet<>(expected)) {
            List<Datapoint> datapoints = await(metric).atMost(Duration.ofSeconds(75)).pollInSameThread()
                    .pollDelay(Duration.ZERO).pollInterval(Duration.ofSeconds(1)).until(() -> {
                        publisher.tick(Instant.now());
                        return points(metric);
                    }, found -> !found.isEmpty());
            for (Datapoint datapoint : datapoints) {
                assertEquals(StandardUnit.NONE, datapoint.unit());
                assertEquals(1.0, datapoint.sampleCount());
                assertEquals(0.0, datapoint.minimum());
                assertEquals(0.0, datapoint.maximum());
                assertEquals(0.0, datapoint.average());
                assertEquals(0.0, datapoint.sum());
                assertNotNull(datapoint.timestamp());
            }
        }
    }
}
