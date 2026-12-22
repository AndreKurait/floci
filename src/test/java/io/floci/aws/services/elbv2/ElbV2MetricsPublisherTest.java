package io.floci.aws.services.elbv2;

import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The capacity units a minute of load balancer activity consumed, by the AWS definition of a load balancer capacity
 * unit, and the samples published for them.
 */
class ElbV2MetricsPublisherTest {

    private static final String ARN =
            "arn:aws:elasticloadbalancing:us-east-1:111111111111:loadbalancer/app/my-alb/50dc6c495c0c9188";
    private static final long GIB = 1024L * 1024 * 1024;

    private static ElbV2LoadBalancerActivity.Snapshot snapshot(long requests, long newConnections,
                                                               long activeConnections, long bytes, long evaluations) {
        return new ElbV2LoadBalancerActivity.Snapshot(requests, newConnections, activeConnections, bytes,
                evaluations);
    }

    @Test
    void anIdleMinuteConsumesNothingButStillReportsZero() {
        assertEquals(0, ElbV2MetricsPublisher.capacityUnits(snapshot(0, 0, 0, 0, 0)));

        List<MetricDatum> datums = ElbV2MetricsPublisher.datums(ARN, snapshot(0, 0, 0, 0, 0), 1_700_000_000L);

        assertEquals(List.of("ConsumedLCUs", "ConsumedLBCapacityUnits"),
                datums.stream().map(MetricDatum::getMetricName).toList());
        datums.forEach(datum -> assertEquals(0, datum.getValue()));
    }

    @Test
    void eachMeasureIsDividedByWhatOneUnitCovers() {
        // 25 new connections a second for the minute is one unit.
        assertEquals(1.0, ElbV2MetricsPublisher.capacityUnits(snapshot(1, 25 * 60, 0, 0, 0)), 1e-9);
        // 3,000 active connections is one unit.
        assertEquals(1.0, ElbV2MetricsPublisher.capacityUnits(snapshot(1, 0, 3_000, 0, 0)), 1e-9);
        // A minute's bytes that make 1 GiB an hour: GiB / 60.
        assertEquals(1.0, ElbV2MetricsPublisher.capacityUnits(snapshot(1, 0, 0, GIB / 60, 0)), 1e-6);
        // 1,000 rule evaluations a second beyond the ten free per request: 60,000 plus ten for the one request.
        assertEquals(1.0, ElbV2MetricsPublisher.capacityUnits(snapshot(1, 0, 0, 0, 60_000 + 10)), 1e-9);
    }

    @Test
    void theLargestMeasureDecidesAndTheFreeRuleEvaluationsCountForNothing() {
        assertEquals(2.0, ElbV2MetricsPublisher.capacityUnits(snapshot(1, 25 * 60, 6_000, 0, 0)), 1e-9);
        assertEquals(0, ElbV2MetricsPublisher.capacityUnits(snapshot(5, 0, 0, 0, 50)));
    }

    @Test
    void bothMetricsCarryTheSameValueUnitAndTheLoadBalancerSuffix() {
        List<MetricDatum> datums = ElbV2MetricsPublisher.datums(ARN, snapshot(1, 25 * 60, 0, 0, 0), 1_700_000_000L);

        assertEquals(2, datums.size());
        for (MetricDatum datum : datums) {
            assertEquals(1.0, datum.getValue(), 1e-9);
            assertEquals("Count", datum.getUnit());
            assertEquals(1_700_000_000L, datum.getTimestamp());
            assertEquals("LoadBalancer", datum.getDimensions().getFirst().name());
            assertEquals("app/my-alb/50dc6c495c0c9188", datum.getDimensions().getFirst().value());
        }
    }

    @Test
    void aConnectionIsNewOnceAndActiveInEveryWindowItSendsRequestsIn() {
        ElbV2LoadBalancerActivity activity = new ElbV2LoadBalancerActivity();
        Object first = new Object();
        Object second = new Object();
        activity.request(ARN, first, 1);
        activity.request(ARN, first, 3);
        activity.request(ARN, second, 2);
        activity.bytes(ARN, 100);
        activity.bytes(ARN, 50);

        ElbV2LoadBalancerActivity.Snapshot window = activity.drain().get(ARN);

        assertEquals(snapshot(3, 2, 2, 150, 6), window);
        assertTrue(activity.drain().isEmpty(), "a drained window starts empty");

        activity.request(ARN, first, 1);
        assertEquals(snapshot(1, 0, 1, 0, 1), activity.drain().get(ARN));
    }

    @Test
    void trafficOnAnUnknownConnectionStillCounts() {
        ElbV2LoadBalancerActivity activity = new ElbV2LoadBalancerActivity();
        activity.request(ARN, null, 1);

        assertEquals(Map.of(ARN, snapshot(1, 0, 0, 0, 1)), activity.drain());
    }
}
