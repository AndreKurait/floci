package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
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
 * A secret saved before stores kept accounts apart sits under a bare key. The service gives it to the account its ARN
 * names and to no other, and to the default account when the ARN names no usable account.
 */
class SecretsManagerLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);
    private static final String NAME = "app/legacy";
    private static final String KEY = REGION + "::" + NAME;

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, Secret> raw = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<Secret> secrets =
            new AccountAwareStorageBackend<>(raw, requests, DEFAULT_ACCOUNT);
    private final List<SecretsManagerService> started = new ArrayList<>();
    private final Secret secret = secretOf(OWNER);

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private static Secret secretOf(String account) {
        SecretsManagerService scratch = new SecretsManagerService(AccountAwareStorageBackend.inMemory(account), 30,
                new RegionResolver(REGION, account), null, JacksonConfig.jsonMapper());
        try {
            return scratch.createSecret(NAME, "saved before accounts", null, null, null, null, REGION);
        } finally {
            scratch.shutdown();
        }
    }

    private static Secret copyWithArn(Secret from, String arn) {
        Secret copy = new Secret();
        copy.setName(from.getName());
        copy.setArn(arn);
        return copy;
    }

    private SecretsManagerService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        SecretsManagerService service = new SecretsManagerService(secrets, 30, resolver, null,
                JacksonConfig.jsonMapper());
        started.add(service);
        return service;
    }

    @AfterEach
    void stop() {
        started.forEach(SecretsManagerService::shutdown);
    }

    /** The accounts that find {@code storageKey}, each asking in turn in the order given. */
    private Set<String> accountsFinding(String storageKey, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (secrets.get(storageKey).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacySecretGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        raw.put(KEY, secret);

        start();

        assertEquals(Set.of(OWNER + "/" + KEY), raw.keys());
        assertEquals(Set.of(OWNER), accountsFinding(KEY, OTHERS_FIRST));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:secretsmanager:us-east-1::secret:x",
        "arn:aws:secretsmanager:us-east-1:12345:secret:x", "arn:aws:secretsmanager:us-east-1:abcdefghijkl:secret:x"})
    void aLegacySecretWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(
            String arn) {
        String movedAtStart = REGION + "::at-start";
        String plantedAfter = REGION + "::after";
        raw.put(movedAtStart, copyWithArn(secret, arn));
        start();
        raw.put(plantedAfter, copyWithArn(secret, arn));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + movedAtStart, plantedAfter), raw.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(movedAtStart, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(plantedAfter, OTHERS_FIRST)));
    }

    @Test
    void aLegacySecretPlantedAfterStartIsNotGivenToAnotherAccountThatNamesItFirst() {
        SecretsManagerService service = start();
        raw.put(KEY, secret);

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> service.describeSecret(NAME, REGION));

        caller.set(OWNER);
        assertEquals(secret.getArn(), service.describeSecret(NAME, REGION).getArn());
    }

    @Test
    void theOwnerOfALegacySecretStillReadsItThroughTheServiceAfterARestart() {
        raw.put(KEY, secret);
        start();

        SecretsManagerService restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals(secret.getArn(), restarted.describeSecret(NAME, REGION).getArn()),
                () -> assertTrue(raw.keys().contains(OWNER + "/" + KEY)),
                () -> assertFalse(raw.keys().contains(KEY)));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheSecretKeyItsSecretStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        Secret current = copyWithArn(secret, secret.getArn());
        raw.put(KEY, secret);
        raw.put(OWNER + "/" + KEY, current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + KEY), raw.keys()),
                () -> assertSame(current, raw.get(OWNER + "/" + KEY).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        raw.put(KEY, secret);
        raw.put(OWNER + "/" + KEY, copyWithArn(secret, secret.getArn()));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(raw.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(OWNER + "/" + KEY), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, raw.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }
}
