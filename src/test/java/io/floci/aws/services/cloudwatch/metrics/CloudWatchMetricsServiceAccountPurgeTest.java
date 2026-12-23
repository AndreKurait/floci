package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** What a closed account leaves in the metrics service's memory goes with the account; other accounts keep theirs. */
class CloudWatchMetricsServiceAccountPurgeTest {
    private static final String CLOSED = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String REGION = "us-east-1";
    private static final String NAMESPACE = "Purge/App";
    private static final String METRIC = "Sent";
    private static final long FIRST_MINUTE = (Instant.now().getEpochSecond() / 60) * 60 - 6000;

    private final AtomicReference<String> account = new AtomicReference<>(CLOSED);
    private AccountAwareStorageBackend<MetricDatum> metrics;
    private CloudWatchMetricsService service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Instance<RequestContext> contexts = mock(Instance.class);
        RequestContext context = mock(RequestContext.class);
        when(contexts.get()).thenReturn(context);
        when(context.getAccountId()).thenAnswer(call -> account.get());
        RegionResolver resolver = spy(new RegionResolver(REGION, CLOSED));
        doAnswer(call -> account.get()).when(resolver).getAccountId();
        metrics = aware(contexts);
        AccountAwareStorageBackend<Alarm> alarms = aware(contexts);
        AccountAwareStorageBackend<AlarmHistoryItem> history = aware(contexts);
        service = new CloudWatchMetricsService(metrics, alarms, history, resolver, null);
    }

    private static <V> AccountAwareStorageBackend<V> aware(Instance<RequestContext> contexts) {
        return new AccountAwareStorageBackend<>(new InMemoryStorage<>(), contexts, CLOSED);
    }

    private void putMinutes(String accountId, int count) {
        for (int i = 0; i < count; i++) {
            MetricDatum datum = new MetricDatum();
            datum.setMetricName(METRIC);
            datum.setValue(1);
            datum.setTimestamp(FIRST_MINUTE + 60L * i);
            service.putMetricDataForAccount(accountId, NAMESPACE, List.of(datum), REGION);
        }
    }

    /** The samples the account reads back through GetMetricStatistics, which the key index serves. */
    private double samplesRead(String accountId) {
        account.set(accountId);
        List<CloudWatchMetricsService.Datapoint> points = service.getMetricStatistics(NAMESPACE, METRIC, null,
                Instant.ofEpochSecond(FIRST_MINUTE - 60), Instant.ofEpochSecond(FIRST_MINUTE + 60 * 30), 60,
                List.of("SampleCount"), null, REGION);
        return points.stream().mapToDouble(CloudWatchMetricsService.Datapoint::sampleCount).sum();
    }

    private void putPromQlAlarmWithContributor(String accountId, String name) {
        account.set(accountId);
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName(name);
        service.putMetricAlarm(alarm, REGION, new CloudWatchMetricsService.AlarmEvaluation(BigInteger.valueOf(60),
                new CloudWatchMetricsService.PromQlCriteria("up > 1", null, null), Set.of()));
        String revision = service.describeAlarms(List.of(name), null, REGION).getFirst().getRevision();
        SortedMap<String, String> attributes = new TreeMap<>(Map.of("host", "a"));
        Map<String, SortedMap<String, String>> returned = new LinkedHashMap<>();
        returned.put(PromQlAlarmContributors.contributorId(attributes), attributes);
        service.applyPromQlRun(name, REGION, revision, 0, Instant.now().toEpochMilli(),
                new CloudWatchMetricsService.PromQlRun(returned, false, null));
    }

    @Test
    void purgeAccount_metricKeys_areDroppedWhileOtherAccountsKeepTheirs() {
        putMinutes(CLOSED, 3);
        putMinutes(OTHER, 2);
        assertEquals(3, samplesRead(CLOSED));
        assertEquals(2, samplesRead(OTHER));

        service.purgeAccount(CLOSED);

        // The rows stay for the storage purge; the index that serves reads no longer lists the account's keys.
        assertEquals(3, metrics.keysForAccount(CLOSED).size());
        assertEquals(0, samplesRead(CLOSED));
        assertEquals(2, samplesRead(OTHER));
    }

    @Test
    void purgeAccount_staleKeys_doNotCountAgainstTheCeilingOfAnAccountThatReusesTheId() {
        putMinutes(CLOSED, 12);
        service.purgeAccount(CLOSED);
        for (String key : metrics.keysForAccount(CLOSED)) {
            metrics.deleteForAccount(CLOSED, key);
        }
        putMinutes(CLOSED, 8);

        service.deleteOldestMetricData(NAMESPACE, 10);

        assertEquals(8, metrics.keysForAccount(CLOSED).size());
        assertEquals(8, samplesRead(CLOSED));
    }

    @Test
    void purgeAccount_contributorHistoryCounts_goWithTheAccountsAlarms() {
        putPromQlAlarmWithContributor(CLOSED, "closed-alarm");
        putPromQlAlarmWithContributor(OTHER, "other-alarm");
        assertEquals(2, service.countedContributorHistories());

        service.purgeAccount(CLOSED);

        assertEquals(1, service.countedContributorHistories());
        service.purgeAccount(OTHER);
        assertEquals(0, service.countedContributorHistories());
    }

    @Test
    void purgeAccount_calledAgainOrForUnknownAccount_keepsOtherAccountsState() {
        putMinutes(OTHER, 2);
        putPromQlAlarmWithContributor(OTHER, "other-alarm");

        service.purgeAccount(CLOSED);
        service.purgeAccount(CLOSED);
        service.purgeAccount("999999999999");

        assertEquals(2, samplesRead(OTHER));
        assertEquals(1, service.countedContributorHistories());
    }
}
