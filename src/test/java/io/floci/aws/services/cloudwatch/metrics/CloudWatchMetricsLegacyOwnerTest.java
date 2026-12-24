package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.cloudwatch.metrics.model.Alarm;
import io.floci.aws.services.cloudwatch.metrics.model.AlarmHistoryItem;
import io.floci.aws.services.cloudwatch.metrics.model.MetricAlarm;
import io.floci.aws.services.cloudwatch.metrics.model.MetricDatum;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Alarms saved before stores kept accounts apart sit under bare keys. The alarm store gives one to the account its ARN
 * names and to no other, and to the default account when the ARN names no usable account. It is the only CloudWatch
 * metrics store that predates the account prefix, so it is the only one with such a move.
 */
class CloudWatchMetricsLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String KEY = REGION + "::legacy-alarm";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final Instance<RequestContext> requests = requestsFrom(caller);

    private final InMemoryStorage<String, Alarm> rawAlarms = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<Alarm> alarms = awareOver(rawAlarms);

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

    private static String alarmArn(String account) {
        return "arn:aws:cloudwatch:" + REGION + ":" + account + ":alarm:legacy-alarm";
    }

    private static MetricAlarm alarm(String arn) {
        MetricAlarm alarm = new MetricAlarm();
        alarm.setAlarmName("legacy-alarm");
        alarm.setAlarmArn(arn);
        return alarm;
    }

    private CloudWatchMetricsService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new CloudWatchMetricsService(awareOver(new InMemoryStorage<String, MetricDatum>()), alarms,
                awareOver(new InMemoryStorage<String, AlarmHistoryItem>()), resolver, null);
    }

    /** The accounts that find {@code storageKey}, each asking in turn in the order given. */
    private Set<String> accountsFinding(String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (alarms.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacyAlarmGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));

        start();

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawAlarms.keys()),
                () -> assertEquals(Set.of(OWNER), accountsFinding(KEY, OTHERS_FIRST)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:cloudwatch:us-east-1::alarm:x",
        "arn:aws:cloudwatch:us-east-1:12345:alarm:x", "arn:aws:cloudwatch:us-east-1:abcdefghijkl:alarm:x"})
    void aLegacyAlarmWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String arn) {
        rawAlarms.put(KEY, alarm(arn));
        start();
        rawAlarms.put(KEY + "-after", alarm(arn));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + KEY, KEY + "-after"), rawAlarms.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(KEY, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(KEY + "-after", OTHERS_FIRST)));
    }

    @Test
    void aLegacyAlarmPlantedAfterStartIsNotGivenToAnotherAccountThatAsksForItFirst() {
        start();
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));

        assertEquals(Set.of(OWNER), accountsFinding(KEY, OTHERS_FIRST));
    }

    @Test
    void theOwnerOfALegacyAlarmStillReadsItThroughTheServiceAfterARestart() {
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));
        start();

        CloudWatchMetricsService restarted = start();

        caller.set(OWNER);
        assertEquals(1, restarted.describeAlarms(List.of(), null, REGION).size());
    }

    @Test
    void anotherAccountSeesNoLegacyAlarmThroughTheService() {
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));
        CloudWatchMetricsService started = start();

        caller.set(OTHER);
        assertTrue(started.describeAlarms(List.of(), null, REGION).isEmpty());
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyItsAlarmStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));
        rawAlarms.put(OWNER + "/" + KEY, alarm(alarmArn(OWNER)));
        Alarm current = rawAlarms.get(OWNER + "/" + KEY).orElseThrow();

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(1, warnings.size(), warnings::toString);
        assertEquals(Set.of(OWNER + "/" + KEY), rawAlarms.keys());
        assertSame(current, rawAlarms.get(OWNER + "/" + KEY).orElseThrow());
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawAlarms.put(KEY, alarm(alarmArn(OWNER)));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawAlarms.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertTrue(warnings.isEmpty(), warnings::toString);
        assertEquals(keysAfterFirstStart, rawAlarms.keys());
    }
}
