package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Tags are an authorization input: a store that refuses a tag write must leave every reader the tags the store holds,
 * for an alarm, a dashboard and a metric stream, read through the service and through what IAM reads
 * ({@link CloudWatchStoredResourceArns}). The three services serialise their tag changes on their own monitor, the one
 * each tag operation already holds.
 */
class CloudWatchTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    enum Kind { ALARM, DASHBOARD, STREAM }

    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final RefusingStore<Alarm> alarms = new RefusingStore<>();
    private final RefusingStore<Dashboard> dashboards = new RefusingStore<>();
    private final RefusingStore<MetricStream> streams = new RefusingStore<>();
    private CloudWatchMetricsService metrics;
    private CloudWatchDashboardsService dashboardService;
    private CloudWatchMetricStreamsService streamService;
    private CloudWatchStoredResourceArns iam;
    private String alarmArn;
    private String dashboardArn;
    private String streamArn;

    @BeforeEach
    void setUp() {
        metrics = new CloudWatchMetricsService(new InMemoryStorage<>(), alarms, regions);
        dashboardService = new CloudWatchDashboardsService(dashboards, regions);
        streamService = new CloudWatchMetricStreamsService(streams, regions);
        iam = new CloudWatchStoredResourceArns(metrics, dashboardService, streamService,
                new InsightRuleService(new InMemoryStorageFactory(ACCOUNT), regions));

        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("tagged");
        alarm.setAlarmArn("arn:aws:cloudwatch:" + REGION + ":" + ACCOUNT + ":alarm:tagged");
        metrics.putMetricAlarm(alarm, REGION);
        alarmArn = alarm.getAlarmArn();
        metrics.tagResource(alarmArn, tags(), REGION);

        dashboardArn = dashboardService.putDashboard("tagged", "{\"widgets\":[]}", tags(), REGION).getDashboardArn();

        MetricStream stream = new MetricStream();
        stream.setName("tagged");
        stream.setFirehoseArn("arn:aws:firehose:" + REGION + ":" + ACCOUNT + ":deliverystream/metrics");
        stream.setRoleArn("arn:aws:iam::" + ACCOUNT + ":role/metric-stream-role");
        stream.setOutputFormat("json");
        stream.setTags(tags());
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
        untag(kind, List.copyOf(tags().keySet()));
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
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds(Kind kind) {
        assertRefusedWritesLeaveTags(refuse -> List.of(alarms, dashboards, streams).forEach(store -> store.refuse(refuse)),
                tags -> tag(kind, tags), keys -> untag(kind, keys), () -> authorized(kind), () -> listed(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteReplacesTheMapWhole(Kind kind) {
        assertWritesReplaceTheMap(() -> held(kind), tags -> tag(kind, tags), keys -> untag(kind, keys));
    }
}
