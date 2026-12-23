package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ssm.model.Parameter;
import io.floci.aws.services.ssm.model.ParameterHistory;
import io.floci.aws.services.ssm.model.ServiceSetting;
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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A parameter or service setting saved before stores kept accounts apart sits under a bare key. The service gives it to
 * the account its ARN names and to no other, and to the default account when the ARN names no usable account. A
 * parameter's history names no account and goes with its parameter.
 */
class SsmLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String NAME = "/legacy/param";
    private static final String KEY = REGION + "::" + NAME;
    private static final String SETTING = "/ssm/managed-instance/activation-tier";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, Parameter> rawParameters = new InMemoryStorage<>();
    private final InMemoryStorage<String, List<ParameterHistory>> rawHistories = new InMemoryStorage<>();
    private final InMemoryStorage<String, ServiceSetting> rawSettings = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<Parameter> parameters =
            new AccountAwareStorageBackend<>(rawParameters, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<List<ParameterHistory>> histories =
            new AccountAwareStorageBackend<>(rawHistories, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<ServiceSetting> settings =
            new AccountAwareStorageBackend<>(rawSettings, requests, DEFAULT_ACCOUNT);
    private final Parameter parameter = parameterOf(OWNER);

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private static SsmService scratchFor(String account) {
        return new SsmService(
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), AccountAwareStorageBackend.inMemory(account), 5,
                new RegionResolver(REGION, account));
    }

    private static Parameter parameterOf(String account) {
        SsmService scratch = scratchFor(account);
        scratch.putParameter(NAME, "saved before accounts", "String", null, false, REGION);
        return scratch.getParameter(NAME, REGION);
    }

    /** The history of a parameter whose one version, a SecureString's, held {@code value}. */
    private static List<ParameterHistory> historyHolding(String value) {
        Parameter saved = copyWithArn(parameterOf(OWNER), null);
        saved.setType("SecureString");
        saved.setValue(value);
        saved.setVersion(1);
        return List.of(new ParameterHistory(saved));
    }

    private static List<String> values(List<ParameterHistory> history) {
        return history.stream().map(ParameterHistory::getValue).toList();
    }

    private static ServiceSetting settingOf(String account) {
        SsmService scratch = scratchFor(account);
        scratch.updateServiceSetting(SETTING, "advanced", REGION);
        return scratch.getServiceSetting(SETTING, REGION);
    }

    private static Parameter copyWithArn(Parameter from, String arn) {
        Parameter copy = new Parameter();
        copy.setName(from.getName());
        copy.setValue(from.getValue());
        copy.setType(from.getType());
        copy.setArn(arn);
        return copy;
    }

    private SsmService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new SsmService(parameters, histories, new InMemoryStorage<>(), new InMemoryStorage<>(),
                settings, new InMemoryStorage<>(), 5, resolver);
    }

    /** The accounts that find {@code storageKey}, each asking in turn in the order given. */
    private Set<String> accountsFinding(String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (parameters.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacyParameterGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawParameters.put(KEY, parameter);

        start();

        assertEquals(Set.of(OWNER + "/" + KEY), rawParameters.keys());
        assertEquals(Set.of(OWNER), accountsFinding(KEY, OTHERS_FIRST));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:ssm:us-east-1::parameter/x",
        "arn:aws:ssm:us-east-1:12345:parameter/x", "arn:aws:ssm:us-east-1:abcdefghijkl:parameter/x"})
    void aLegacyParameterWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String arn) {
        String movedAtStart = REGION + "::/at-start";
        String plantedAfter = REGION + "::/after";
        rawParameters.put(movedAtStart, copyWithArn(parameter, arn));
        start();
        rawParameters.put(plantedAfter, copyWithArn(parameter, arn));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + movedAtStart, plantedAfter), rawParameters.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(movedAtStart, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(plantedAfter, OTHERS_FIRST)));
    }

    @Test
    void aLegacyParameterPlantedAfterStartIsNotGivenToAnotherAccountThatNamesItFirst() {
        SsmService service = start();
        rawParameters.put(KEY, parameter);

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> service.getParameter(NAME, REGION));

        caller.set(OWNER);
        assertEquals(parameter.getArn(), service.getParameter(NAME, REGION).getArn());
    }

    @Test
    void theOwnerOfALegacyParameterStillReadsItThroughTheServiceAfterARestart() {
        rawParameters.put(KEY, parameter);
        start();

        SsmService restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals(parameter.getArn(), restarted.getParameter(NAME, REGION).getArn()),
                () -> assertTrue(rawParameters.keys().contains(OWNER + "/" + KEY)),
                () -> assertFalse(rawParameters.keys().contains(KEY)));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheParameterKeyItsParameterStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        Parameter current = copyWithArn(parameter, parameter.getArn());
        rawParameters.put(KEY, parameter);
        rawParameters.put(OWNER + "/" + KEY, current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + KEY), rawParameters.keys()),
                () -> assertSame(current, rawParameters.get(OWNER + "/" + KEY).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawParameters.put(KEY, parameter);
        rawParameters.put(OWNER + "/" + KEY, copyWithArn(parameter, parameter.getArn()));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawParameters.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(OWNER + "/" + KEY), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, rawParameters.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }

    /** The old values go with the parameter, so a namesake the default account creates later shows none of them. */
    @Test
    void aLegacyParametersHistoryGoesWithItAndANamesakeOfTheDefaultAccountShowsNoneOfItsValues() {
        rawParameters.put(KEY, parameter);
        rawHistories.put(KEY, historyHolding("old secret"));

        SsmService service = start();

        assertEquals(Set.of(OWNER + "/" + KEY), rawHistories.keys());
        caller.set(DEFAULT_ACCOUNT);
        service.putParameter(NAME, "the default account's", "String", null, false, REGION);
        assertEquals(List.of("the default account's"), values(service.getParameterHistory(NAME, REGION)));
        caller.set(OWNER);
        assertEquals(List.of("old secret"), values(service.getParameterHistory(NAME, REGION)));
        service.putParameter(NAME, "new secret", "String", null, true, REGION);
        assertEquals(List.of("old secret", "new secret"), values(service.getParameterHistory(NAME, REGION)));
    }

    /** Its owner can't be told, so the default account keeps it, but not as the past of a parameter it makes later. */
    @ParameterizedTest
    @ValueSource(strings = {"", DEFAULT_ACCOUNT + "/"})
    void aNewParameterStartsItsHistoryWithoutTheValuesLeftUnderItsName(String prefix) {
        rawHistories.put(prefix + KEY, historyHolding("old secret"));
        SsmService service = start();
        caller.set(DEFAULT_ACCOUNT);

        service.putParameter(NAME, "first", "String", null, false, REGION);
        service.putParameter(NAME, "second", "String", null, true, REGION);

        assertEquals(List.of("first", "second"), values(service.getParameterHistory(NAME, REGION)));
    }

    @Test
    void whereTheOwnerAlreadyHasAHistoryItStaysAndTheLegacyOneIsDropped() {
        List<ParameterHistory> current = historyHolding("current");
        rawParameters.put(KEY, parameter);
        rawParameters.put(OWNER + "/" + KEY, copyWithArn(parameter, parameter.getArn()));
        rawHistories.put(KEY, historyHolding("old secret"));
        rawHistories.put(OWNER + "/" + KEY, current);

        start();

        assertEquals(Set.of(OWNER + "/" + KEY), rawHistories.keys());
        assertSame(current, rawHistories.get(OWNER + "/" + KEY).orElseThrow());
    }

    /** A start stopped after the history moved and before the parameter did ends where an unbroken one does. */
    @Test
    void aStartStoppedBetweenTheHistoryAndItsParameterIsFinishedByTheNext() {
        rawParameters.put(KEY, parameter);
        rawHistories.put(OWNER + "/" + KEY, historyHolding("old secret"));

        SsmService service = start();

        assertEquals(Set.of(OWNER + "/" + KEY), rawParameters.keys());
        caller.set(OWNER);
        assertEquals(List.of("old secret"), values(service.getParameterHistory(NAME, REGION)));
    }

    /** History stays the default account's with no legacy parameter, or with one whose ARN names no usable account. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"not-an-arn", "arn:aws:ssm:us-east-1:12345:parameter/x"})
    void aHistoryWithoutALegacyParameterThatNamesAnOwnerStaysTheDefaultAccounts(String arn) {
        String alone = REGION + "::/alone";
        rawParameters.put(KEY, copyWithArn(parameter, arn));
        rawHistories.put(KEY, historyHolding("unowned"));
        rawHistories.put(alone, historyHolding("alone"));

        start();

        for (String account : List.of(OTHER, OWNER)) {
            caller.set(account);
            assertTrue(histories.get(KEY).isEmpty());
            assertTrue(histories.get(alone).isEmpty());
        }
        caller.set(DEFAULT_ACCOUNT);
        assertEquals(List.of("unowned"), values(histories.get(KEY).orElseThrow()));
        assertEquals(List.of("alone"), values(histories.get(alone).orElseThrow()));
    }

    @Test
    void aLegacyServiceSettingGoesToTheAccountItsArnNamesAndToNoOtherAccount() {
        ServiceSetting setting = settingOf(OWNER);
        String settingKey = OWNER + "::" + REGION + "::" + SETTING;
        rawSettings.put(settingKey, setting);

        SsmService service = start();

        caller.set(OTHER);
        ServiceSetting asOther = service.getServiceSetting(SETTING, REGION);
        caller.set(OWNER);
        ServiceSetting asOwner = service.getServiceSetting(SETTING, REGION);
        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + settingKey), rawSettings.keys()),
                () -> assertEquals("Default", asOther.getStatus()),
                () -> assertEquals("Customized", asOwner.getStatus()),
                () -> assertEquals("advanced", asOwner.getSettingValue()));
    }

    @Test
    void aLegacyServiceSettingPlantedAfterStartIsReadByTheAccountItsArnNamesAndByNoOther() {
        ServiceSetting setting = settingOf(OWNER);
        SsmService service = start();
        rawSettings.put(OWNER + "::" + REGION + "::" + SETTING, setting);
        rawSettings.put(OTHER + "::" + REGION + "::" + SETTING, setting);

        caller.set(OTHER);
        ServiceSetting asOther = service.getServiceSetting(SETTING, REGION);
        caller.set(OWNER);
        ServiceSetting asOwner = service.getServiceSetting(SETTING, REGION);

        assertAll(
                () -> assertEquals("Default", asOther.getStatus()),
                () -> assertEquals("Customized", asOwner.getStatus()),
                () -> assertTrue(rawSettings.keys().contains(OTHER + "::" + REGION + "::" + SETTING)));
    }
}
