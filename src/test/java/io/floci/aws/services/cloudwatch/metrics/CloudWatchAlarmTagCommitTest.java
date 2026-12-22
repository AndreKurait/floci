package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchAlarmTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String NAME = "tagged-alarm";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private CloudWatchMetricsService service;
    private String arn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, Alarm> alarms = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Alarm value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the alarm store refused the write");
                }
                super.put(key, value);
            }
        };
        service = new CloudWatchMetricsService(new InMemoryStorage<>(), alarms,
                new RegionResolver(REGION, "000000000000"));
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(NAME);
        alarm.setNamespace("Custom");
        alarm.setMetricName("Reading");
        alarm.setStatistic("Average");
        alarm.setPeriod(60);
        alarm.setEvaluationPeriods(1);
        alarm.setThreshold(50);
        alarm.setComparisonOperator("GreaterThanThreshold");
        service.putMetricAlarm(alarm, REGION);
        arn = service.describeAlarms(List.of(NAME), null, REGION).getFirst().getAlarmArn();
        service.tagResource(arn, Map.of("owner", "platform", "env", "prod"), REGION);
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagResource(arn, List.of("owner", "env"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev"), REGION));
        refuse.set(false);

        service.untagResource(arn, List.of("owner"), REGION);

        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn, REGION));
    }
}
