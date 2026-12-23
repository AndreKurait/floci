package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.dashboards.CloudWatchDashboardsService;
import io.floci.aws.services.cloudwatch.dashboards.model.Dashboard;
import io.floci.aws.services.cloudwatch.insights.CloudWatchInsightRulesService;
import io.floci.aws.services.cloudwatch.insights.model.InsightRule;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.services.cloudwatch.metrics.model.ResourceMetricsConfiguration;
import io.floci.aws.services.cloudwatch.metricstreams.CloudWatchMetricStreamsService;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CloudWatch values saved before stores kept accounts apart sit under bare keys. Each store gives one to the account
 * its ARN names and to no other, and to the default account when the ARN names no usable account. An alarm's history
 * entries carry no ARN and follow their alarm.
 */
class CloudWatchMetricsLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String HISTORY_KEY = REGION + "::00000000000000000001";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final Instance<RequestContext> requests = requestsFrom(caller);

    private final InMemoryStorage<String, Dashboard> rawDashboards = new InMemoryStorage<>();
    private final InMemoryStorage<String, InsightRule> rawRules = new InMemoryStorage<>();
    private final InMemoryStorage<String, Alarm> rawAlarms = new InMemoryStorage<>();
    private final InMemoryStorage<String, AlarmHistoryItem> rawHistory = new InMemoryStorage<>();
    private final InMemoryStorage<String, MetricStream> rawStreams = new InMemoryStorage<>();
    private final InMemoryStorage<String, ResourceMetricsConfiguration> rawConfigurations = new InMemoryStorage<>();

    private final AccountAwareStorageBackend<Dashboard> dashboards = awareOver(rawDashboards);
    private final AccountAwareStorageBackend<InsightRule> rules = awareOver(rawRules);
    private final AccountAwareStorageBackend<Alarm> alarms = awareOver(rawAlarms);
    private final AccountAwareStorageBackend<AlarmHistoryItem> history = awareOver(rawHistory);
    private final AccountAwareStorageBackend<MetricStream> streams = awareOver(rawStreams);
    private final AccountAwareStorageBackend<ResourceMetricsConfiguration> configurations =
            awareOver(rawConfigurations);

    /** One store, the bare key an entry is saved under, and how to plant an entry that names an owner by its ARN. */
    private record Probe(String name, AccountAwareStorageBackend<?> store, InMemoryStorage<String, ?> raw, String key,
                         Function<String, String> reference, BiConsumer<String, String> plant) {
    }

    private record Started(CloudWatchDashboardsService dashboards, CloudWatchInsightRulesService rules,
                           CloudWatchMetricsService metrics, CloudWatchMetricStreamsService streams,
                           ResourceMetricsConfigurationService configurations) {
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private <V> AccountAwareStorageBackend<V> awareOver(InMemoryStorage<String, V> raw) {
        return new AccountAwareStorageBackend<>(raw, requests, DEFAULT_ACCOUNT);
    }

    private static String arn(String service, String region, String account, String resource) {
        return "arn:aws:" + service + ":" + region + ":" + account + ":" + resource;
    }

    private static String groupArn(String account) {
        return arn("elasticache", REGION, account, "replicationgroup:legacy-group");
    }

    private static Dashboard dashboard(String name, String arn) {
        return new Dashboard(name, arn, "{}");
    }

    private static InsightRule rule(String arn) {
        return new InsightRule("legacy-rule", arn, "{}", "ENABLED", Map.of(), null);
    }

    private static MetricAlarm alarm(String arn) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("legacy-alarm");
        alarm.setAlarmArn(arn);
        return alarm;
    }

    private static AlarmHistoryItem historyItem() {
        return new AlarmHistoryItem(1L, "legacy-alarm", "MetricAlarm", Instant.now().toEpochMilli(), "StateUpdate",
                "summary", "{}");
    }

    private static MetricStream stream(String arn) {
        MetricStream stream = new MetricStream();
        stream.setName("legacy-stream");
        stream.setArn(arn);
        return stream;
    }

    private static ResourceMetricsConfiguration configuration(String arn) {
        return new ResourceMetricsConfiguration(arn, null, Instant.EPOCH, Instant.EPOCH);
    }

    private List<Probe> probes() {
        return List.of(
                new Probe("dashboards", dashboards, rawDashboards, "legacy-dash",
                        account -> arn("cloudwatch", "", account, "dashboard/legacy-dash"),
                        (key, ref) -> rawDashboards.put(key, dashboard("legacy-dash", ref))),
                new Probe("insight rules", rules, rawRules, REGION + "::legacy-rule",
                        account -> arn("cloudwatch", REGION, account, "insight-rule/legacy-rule"),
                        (key, ref) -> rawRules.put(key, rule(ref))),
                new Probe("alarms", alarms, rawAlarms, REGION + "::legacy-alarm",
                        account -> arn("cloudwatch", REGION, account, "alarm:legacy-alarm"),
                        (key, ref) -> rawAlarms.put(key, alarm(ref))),
                new Probe("metric streams", streams, rawStreams, REGION + "::legacy-stream",
                        account -> arn("cloudwatch", REGION, account, "metric-stream/legacy-stream"),
                        (key, ref) -> rawStreams.put(key, stream(ref))),
                new Probe("resource metrics configurations", configurations, rawConfigurations,
                        REGION + "::" + groupArn(OWNER), CloudWatchMetricsLegacyOwnerTest::groupArn,
                        (key, ref) -> rawConfigurations.put(key, configuration(ref))));
    }

    private Started start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new Started(new CloudWatchDashboardsService(dashboards, resolver),
                new CloudWatchInsightRulesService(rules, resolver),
                new CloudWatchMetricsService(awareOver(new InMemoryStorage<String, MetricDatum>()), alarms, history,
                        resolver, null),
                new CloudWatchMetricStreamsService(streams, resolver),
                new ResourceMetricsConfigurationService(configurations, Clock.systemUTC()));
    }

    private void plantEveryStoreFor(String account) {
        for (Probe probe : probes()) {
            probe.plant().accept(probe.key(), probe.reference().apply(account));
        }
    }

    /** The accounts that find {@code storageKey}, each asking in turn in the order given. */
    private Set<String> accountsFinding(AccountAwareStorageBackend<?> store, String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (store.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void everyLegacyValueGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        plantEveryStoreFor(OWNER);

        start();

        assertAll(probes().stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys()),
                () -> assertEquals(Set.of(OWNER), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST)))));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:cloudwatch:us-east-1::alarm:x",
        "arn:aws:cloudwatch:us-east-1:12345:alarm:x", "arn:aws:cloudwatch:us-east-1:abcdefghijkl:alarm:x"})
    void aLegacyValueWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String arn) {
        probes().forEach(probe -> probe.plant().accept(probe.key(), arn));
        start();
        probes().forEach(probe -> probe.plant().accept(probe.key() + "-after", arn));

        assertAll(probes().stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + probe.key(), probe.key() + "-after"),
                        probe.raw().keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(probe.store(), probe.key(), OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT),
                        accountsFinding(probe.store(), probe.key() + "-after", OTHERS_FIRST)))));
    }

    @Test
    void aLegacyValuePlantedAfterStartIsNotGivenToAnotherAccountThatAsksForItFirst() {
        start();
        plantEveryStoreFor(OWNER);

        assertAll(probes().stream().map(probe -> (Executable) () -> assertEquals(Set.of(OWNER),
                accountsFinding(probe.store(), probe.key(), OTHERS_FIRST), probe.name())));
    }

    @Test
    void theOwnerOfLegacyValuesStillReadsThemThroughTheServicesAfterARestart() {
        plantEveryStoreFor(OWNER);
        start();

        Started restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals("legacy-dash", restarted.dashboards().getDashboard("legacy-dash", REGION)
                        .getDashboardName()),
                () -> assertEquals(1, restarted.rules().describe(null, null, REGION).items().size()),
                () -> assertEquals(1, restarted.metrics().describeAlarms(List.of(), null, REGION).size()),
                () -> assertEquals("legacy-stream", restarted.streams().getMetricStream("legacy-stream", REGION)
                        .getName()),
                () -> assertTrue(restarted.configurations().find(OWNER, REGION, groupArn(OWNER)).isPresent()));
    }

    @Test
    void anotherAccountSeesNoneOfTheLegacyValuesThroughTheServices() {
        plantEveryStoreFor(OWNER);
        Started started = start();

        caller.set(OTHER);
        assertAll(
                () -> assertThrows(AwsException.class, () -> started.dashboards().getDashboard("legacy-dash", REGION)),
                () -> assertTrue(started.rules().describe(null, null, REGION).items().isEmpty()),
                () -> assertTrue(started.metrics().describeAlarms(List.of(), null, REGION).isEmpty()),
                () -> assertThrows(AwsException.class, () -> started.streams().getMetricStream("legacy-stream",
                        REGION)),
                () -> assertTrue(started.configurations().find(OTHER, REGION, groupArn(OWNER)).isEmpty()));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyItsValueStaysTheOldOneIsDroppedAndOneWarningSaysSoPerValue() {
        plantEveryStoreFor(OWNER);
        List<Object> current = probes().stream().map(probe -> {
            probe.plant().accept(OWNER + "/" + probe.key(), probe.reference().apply(OWNER));
            return (Object) probe.raw().get(OWNER + "/" + probe.key()).orElseThrow();
        }).toList();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        List<Probe> probes = probes();
        assertEquals(probes.size(), warnings.size(), warnings::toString);
        assertAll(probes.stream().map(probe -> (Executable) () -> assertAll(probe.name(),
                () -> assertEquals(Set.of(OWNER + "/" + probe.key()), probe.raw().keys()),
                () -> assertSame(current.get(probes.indexOf(probe)),
                        probe.raw().get(OWNER + "/" + probe.key()).orElseThrow()))));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        plantEveryStoreFor(OWNER);
        rawHistory.put(HISTORY_KEY, historyItem());
        start();
        List<Set<String>> keysAfterFirstStart = probes().stream().map(probe -> Set.copyOf(probe.raw().keys()))
                .toList();
        Set<String> historyAfterFirstStart = Set.copyOf(rawHistory.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        List<Probe> probes = probes();
        assertTrue(warnings.isEmpty(), warnings::toString);
        assertEquals(historyAfterFirstStart, rawHistory.keys());
        assertAll(probes.stream().map(probe -> (Executable) () -> assertEquals(
                keysAfterFirstStart.get(probes.indexOf(probe)), probe.raw().keys(), probe.name())));
    }

    @Test
    void aLegacyAlarmHistoryEntryFollowsItsAlarmToTheAccountItsArnNamesAndToNoOtherAccount() {
        probes().get(2).plant().accept(REGION + "::legacy-alarm", probes().get(2).reference().apply(OWNER));
        rawHistory.put(HISTORY_KEY, historyItem());

        Started started = start();

        assertEquals(Set.of(OWNER + "/" + HISTORY_KEY), rawHistory.keys());
        assertEquals(Set.of(OWNER), accountsFinding(history, HISTORY_KEY, OTHERS_FIRST));
        caller.set(OWNER);
        assertEquals(1, started.metrics().describeAlarmHistory(null, null, null, null, null, 50, null, null, REGION)
                .items().size());
        for (String account : List.of(OTHER, DEFAULT_ACCOUNT)) {
            caller.set(account);
            assertTrue(started.metrics().describeAlarmHistory(null, null, null, null, null, 50, null, null, REGION)
                    .items().isEmpty(), account);
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:cloudwatch:us-east-1::alarm:x",
        "arn:aws:cloudwatch:us-east-1:abcdefghijkl:alarm:x"})
    void aLegacyAlarmHistoryEntryOfAnAlarmWhoseArnNamesNoUsableAccountIsTheDefaultAccounts(String arn) {
        probes().get(2).plant().accept(REGION + "::legacy-alarm", arn);
        rawHistory.put(HISTORY_KEY, historyItem());

        start();

        assertEquals(Set.of(HISTORY_KEY), rawHistory.keys());
        assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(history, HISTORY_KEY, OTHERS_FIRST));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheHistoryKeyItsEntryStaysAndTheOldOneIsDropped() {
        probes().get(2).plant().accept(REGION + "::legacy-alarm", probes().get(2).reference().apply(OWNER));
        rawHistory.put(HISTORY_KEY, historyItem());
        AlarmHistoryItem current = new AlarmHistoryItem(1L, "legacy-alarm", "MetricAlarm", 2L, "ConfigurationUpdate",
                "kept", "{}");
        rawHistory.put(OWNER + "/" + HISTORY_KEY, current);

        start();

        assertEquals(Set.of(OWNER + "/" + HISTORY_KEY), rawHistory.keys());
        assertSame(current, rawHistory.get(OWNER + "/" + HISTORY_KEY).orElseThrow());
    }

    @Test
    void aLegacyDashboardKeyedByRegionIsFoldedInTheAccountItsArnNames() {
        rawDashboards.put(REGION + "::region-dash",
                dashboard("region-dash", arn("cloudwatch", "", OWNER, "dashboard/region-dash")));

        Started started = start();

        assertEquals(Set.of(OWNER + "/region-dash"), rawDashboards.keys());
        caller.set(OWNER);
        assertEquals("region-dash", started.dashboards().getDashboard("region-dash", REGION).getDashboardName());
        caller.set(DEFAULT_ACCOUNT);
        assertThrows(AwsException.class, () -> started.dashboards().getDashboard("region-dash", REGION));
    }
}
