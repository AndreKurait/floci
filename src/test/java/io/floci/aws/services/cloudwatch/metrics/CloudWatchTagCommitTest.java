package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import io.floci.aws.services.cloudwatch.insights.CloudWatchInsightRulesService;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Tags are an authorization input: a store that refuses a tag write must leave every reader the tags the store holds,
 * for an alarm, a dashboard and a metric stream, read through the service and through what IAM reads
 * ({@link CloudWatchStoredResourceArns}). The three services serialise their tag changes on their own monitor, the one
 * each tag operation already holds.
 */
class CloudWatchTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    enum Kind { ALARM, DASHBOARD, STREAM }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private Refusing<Alarm> alarms;
    private Refusing<Dashboard> dashboards;
    private Refusing<MetricStream> streams;
    private CloudWatchMetricsService metrics;
    private CloudWatchDashboardsService dashboardService;
    private CloudWatchMetricStreamsService streamService;
    private CloudWatchStoredResourceArns iam;
    private String alarmArn;
    private String dashboardArn;
    private String streamArn;

    private final class Refusing<V> extends InMemoryStorage<String, V> {
        @Override
        public synchronized void put(String key, V value) {
            if (refuse.get()) {
                throw new IllegalStateException("the store refused the write");
            }
            super.put(key, value);
        }
    }

    @BeforeEach
    void setUp() {
        alarms = new Refusing<>();
        dashboards = new Refusing<>();
        streams = new Refusing<>();
        metrics = new CloudWatchMetricsService(new InMemoryStorage<>(), alarms, regions);
        dashboardService = new CloudWatchDashboardsService(dashboards, regions);
        streamService = new CloudWatchMetricStreamsService(streams, regions);
        iam = new CloudWatchStoredResourceArns(metrics, dashboardService, streamService,
                new CloudWatchInsightRulesService(new InMemoryStorage<>(), regions));

        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("tagged");
        alarm.setAlarmArn("arn:aws:cloudwatch:" + REGION + ":" + ACCOUNT + ":alarm:tagged");
        metrics.putMetricAlarm(alarm, REGION);
        alarmArn = alarm.getAlarmArn();
        metrics.tagResource(alarmArn, SEED, REGION);

        dashboardArn = dashboardService.putDashboard("tagged", "{\"widgets\":[]}", SEED, REGION).getDashboardArn();

        MetricStream stream = new MetricStream();
        stream.setName("tagged");
        stream.setFirehoseArn("arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/metrics");
        stream.setRoleArn("arn:aws:iam::" + ACCOUNT + ":role/metric-stream-role");
        stream.setOutputFormat("json");
        stream.setTags(new LinkedHashMap<>(SEED));
        streamArn = streamService.putMetricStream(stream, REGION).getArn();
    }

    private String arn(Kind kind) {
        return switch (kind) {
            case ALARM -> alarmArn;
            case DASHBOARD -> dashboardArn;
            case STREAM -> streamArn;
        };
    }

    private void tag(Kind kind, Map<String, String> tags) {
        switch (kind) {
            case ALARM -> metrics.tagResource(alarmArn, tags, REGION);
            case DASHBOARD -> dashboardService.tagResource(dashboardArn, tags, REGION);
            case STREAM -> streamService.tagResource(streamArn, tags, REGION);
        }
    }

    private void untag(Kind kind, List<String> keys) {
        switch (kind) {
            case ALARM -> metrics.untagResource(alarmArn, keys, REGION);
            case DASHBOARD -> dashboardService.untagResource(dashboardArn, keys, REGION);
            case STREAM -> streamService.untagResource(streamArn, keys, REGION);
        }
    }

    /** The tags the service lists. */
    private Map<String, String> listed(Kind kind) {
        return switch (kind) {
            case ALARM -> metrics.listTagsForResource(alarmArn, REGION);
            case DASHBOARD -> dashboardService.listTagsForResource(dashboardArn, REGION);
            case STREAM -> streamService.listTagsForResource(streamArn, REGION);
        };
    }

    /** The tags the next authorization reads. */
    private Map<String, String> authorized(Kind kind) {
        return iam.storedTags(arn(kind));
    }

    /** The map the live stored resource holds, as a reader that already took it sees it. */
    private Map<String, String> held(Kind kind) {
        return switch (kind) {
            case ALARM -> alarms.get(REGION + "::tagged").orElseThrow().getTags();
            case DASHBOARD -> dashboards.get("tagged").orElseThrow().getTags();
            case STREAM -> streams.get(REGION + "::tagged").orElseThrow().getTags();
        };
    }

    /** Its tags or their absence don't say whether a resource is there: the store does, in the ARN's own scope. */
    @ParameterizedTest
    @EnumSource(Kind.class)
    void aResourceIsHeldWithTagsAndWithout(Kind kind) {
        String arn = arn(kind);
        assertEquals(Optional.of(true), iam.holds(arn));
        untag(kind, List.copyOf(SEED.keySet()));
        assertEquals(Map.of(), authorized(kind));
        assertEquals(Optional.of(true), iam.holds(arn));

        assertEquals(Optional.of(false), iam.holds(arn.replace("tagged", "absent")));
        if (kind != Kind.DASHBOARD) {
            assertEquals(Optional.of(false), iam.holds(arn.replace(REGION, "eu-central-1")));
            assertEquals(Optional.empty(), iam.holds(arn.replace(REGION, "")));
        }
        for (String unknown : List.of(arn.replace("arn:aws:", "arn:aws-cn:"), arn.replace(ACCOUNT, ""),
                arn.replace(":cloudwatch:", ":logs:"))) {
            assertEquals(Optional.empty(), iam.holds(unknown), unknown);
        }
        String prefix = "arn:aws:cloudwatch:" + REGION + ":" + ACCOUNT;
        assertEquals(Optional.of(false), iam.holds(prefix + ":insight-rule/tagged"));
        assertEquals(Optional.empty(), iam.holds(prefix + ":slo/tagged"));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> tag(kind, Map.of("env", "dev", "extra", "x")));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("env", "team")));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> tag(kind, Map.of("env", "dev")));
        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("team")));
        refuse.set(false);

        tag(kind, Map.of("owner", "ops"));

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, listed(kind));
        assertEquals(expected, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSuccessfulWriteIsSeenByTheNextAuthorizationAndNeverChangesAMapAReaderTook(Kind kind) {
        Map<String, String> before = held(kind);

        tag(kind, Map.of("env", "dev"));
        Map<String, String> middle = held(kind);
        untag(kind, List.of("team"));

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertEquals(Map.of("env", "dev"), authorized(kind));
        assertEquals(Map.of("env", "dev"), listed(kind));
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
