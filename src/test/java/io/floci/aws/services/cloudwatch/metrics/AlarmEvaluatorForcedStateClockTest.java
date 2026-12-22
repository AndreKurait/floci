package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.testing.ManualClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/**
 * The hold a client's SetAlarmState puts on an alarm is kept on the clock the service and the evaluator are given,
 * the one that dates everything else they stamp: forced at that clock's time, held while that clock says so, and
 * given back to evaluation once that clock has passed the hold. A clock far from the system's, before it and after
 * it, tells the two apart.
 */
class AlarmEvaluatorForcedStateClockTest {

    private static final String REGION = "us-east-1";

    @ParameterizedTest
    @ValueSource(strings = {"2020-01-01T00:00:00Z", "2040-01-01T00:00:00Z"})
    @SuppressWarnings("unchecked")
    void theHoldIsKeptOnTheClockTheServiceAndTheEvaluatorAreGiven(String start) {
        ManualClock clock = new ManualClock(Instant.parse(start));
        CloudWatchMetricsService service = new CloudWatchMetricsService(new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new RegionResolver(REGION, "000000000000"), null,
                clock);
        AlarmEvaluator evaluator = new AlarmEvaluator(service, mock(Instance.class), clock,
                mock(ScheduledExecutorService.class));
        service.putMetricAlarm(alarm(), REGION);

        service.forceAlarmState("held", "ALARM", "forced", null, REGION);
        assertEquals(clock.instant().getEpochSecond(), stored(service).getStateForcedTimestamp());

        // No data would make it INSUFFICIENT_DATA: it is held through the minute the clock counts.
        evaluator.evaluateAll();
        assertEquals("ALARM", stored(service).getStateValue());
        clock.advance(Duration.ofSeconds(59));
        evaluator.evaluateAll();
        assertEquals("ALARM", stored(service).getStateValue());

        clock.advance(Duration.ofSeconds(1));
        evaluator.evaluateAll();
        assertEquals("INSUFFICIENT_DATA", stored(service).getStateValue());
    }

    private static MetricAlarm stored(CloudWatchMetricsService service) {
        return service.describeAlarms(List.of("held"), null, REGION).getFirst();
    }

    private static MetricAlarm alarm() {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("held");
        alarm.setNamespace("ns");
        alarm.setMetricName("m");
        alarm.setStatistic("Average");
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(1.0);
        alarm.setComparisonOperator("GreaterThanThreshold");
        alarm.setPeriod(60);
        return alarm;
    }
}
