package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.kms.model.KmsAlias;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeyLastUse;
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
 * An entry saved before stores kept accounts apart sits under a bare key. The service gives it to the account its ARN
 * names (a grant's is its key's) and to no other, and to the default account when the ARN names no usable account or
 * the value holds none, as a key's last use does.
 */
class KmsLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, KmsKey> rawKeys = new InMemoryStorage<>();
    private final InMemoryStorage<String, KmsAlias> rawAliases = new InMemoryStorage<>();
    private final InMemoryStorage<String, KmsGrant> rawGrants = new InMemoryStorage<>();
    private final InMemoryStorage<String, KmsKeyLastUse> rawUses = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<KmsKey> keys =
            new AccountAwareStorageBackend<>(rawKeys, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<KmsAlias> aliases =
            new AccountAwareStorageBackend<>(rawAliases, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<KmsGrant> grants =
            new AccountAwareStorageBackend<>(rawGrants, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<KmsKeyLastUse> uses =
            new AccountAwareStorageBackend<>(rawUses, requests, DEFAULT_ACCOUNT);

    private final KmsKey key = keyOf(OWNER);
    private final String keyKey = REGION + "::" + key.getKeyId();
    private final KmsAlias alias = new KmsAlias("alias/legacy", arnIn(OWNER, "alias/legacy"), key.getKeyId());
    private final String aliasKey = REGION + "::alias/legacy";
    private final KmsGrant grant = grantOn(key);
    private final String grantKey = REGION + "::" + grant.getGrantId();

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private static String arnIn(String account, String resource) {
        return "arn:aws:kms:" + REGION + ":" + account + ":" + resource;
    }

    private static KmsKey keyOf(String account) {
        KmsService scratch = new KmsService(AccountAwareStorageBackend.inMemory(account),
                AccountAwareStorageBackend.inMemory(account), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, account));
        return scratch.createKey("saved before accounts", REGION);
    }

    private static KmsGrant grantOn(KmsKey key) {
        KmsGrant grant = new KmsGrant();
        grant.setGrantId("0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef");
        grant.setKeyId(key.getKeyId());
        grant.setKeyArn(key.getArn());
        return grant;
    }

    private KmsService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new KmsService(keys, aliases, grants, uses, resolver);
    }

    /** The accounts that find {@code key}, each asking in turn in the order given, so that an account may ask first. */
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
    void aLegacyKeyGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawKeys.put(keyKey, key);

        start();

        assertEquals(Set.of(OWNER + "/" + keyKey), rawKeys.keys());
        assertEquals(Set.of(OWNER), accountsFinding(keys, keyKey, OTHERS_FIRST));
    }

    @Test
    void aLegacyAliasGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawAliases.put(aliasKey, alias);

        start();

        assertEquals(Set.of(OWNER + "/" + aliasKey), rawAliases.keys());
        assertEquals(Set.of(OWNER), accountsFinding(aliases, aliasKey, OTHERS_FIRST));
    }

    @Test
    void aLegacyGrantGoesToTheAccountOfItsKeyAtStartAndToNoOtherAccount() {
        rawGrants.put(grantKey, grant);

        start();

        assertEquals(Set.of(OWNER + "/" + grantKey), rawGrants.keys());
        assertEquals(Set.of(OWNER), accountsFinding(grants, grantKey, OTHERS_FIRST));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:kms:us-east-1::key/x", "arn:aws:kms:us-east-1:12345:key/x",
        "arn:aws:kms:us-east-1:abcdefghijkl:key/x"})
    void aLegacyKeyWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(String arn) {
        KmsKey atStart = new KmsKey(key);
        atStart.setArn(arn);
        KmsKey planted = new KmsKey(key);
        planted.setArn(arn);
        String movedAtStart = REGION + "::at-start";
        String plantedAfter = REGION + "::after";
        rawKeys.put(movedAtStart, atStart);
        start();
        rawKeys.put(plantedAfter, planted);

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + movedAtStart, plantedAfter), rawKeys.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(keys, movedAtStart, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(keys, plantedAfter, OTHERS_FIRST)));
    }

    @Test
    void aLegacyAliasAndGrantWithoutAUsableAccountAreTheDefaultAccounts() {
        alias.setAliasArn(null);
        grant.setKeyArn("arn:aws:kms:us-east-1::key/x");
        rawAliases.put(aliasKey, alias);
        rawGrants.put(grantKey, grant);

        start();

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + aliasKey), rawAliases.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + grantKey), rawGrants.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(aliases, aliasKey, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(grants, grantKey, OTHERS_FIRST)));
    }

    @Test
    void aKeysLastUseHoldsNoArnSoItIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst() {
        rawUses.put(keyKey, new KmsKeyLastUse("Encrypt", 1L, null, null));

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(uses, keyKey, OTHERS_FIRST));
    }

    @Test
    void aLegacyKeyPlantedAfterStartIsNotGivenToAnotherAccountThatNamesItsIdFirst() {
        KmsService kms = start();
        rawKeys.put(keyKey, key);

        caller.set(OTHER);
        assertThrows(AwsException.class, () -> kms.describeKey(key.getKeyId(), REGION));

        caller.set(OWNER);
        assertEquals(key.getArn(), kms.describeKey(key.getKeyId(), REGION).getArn());
    }

    @Test
    void theOwnerOfALegacyKeyAndAliasStillReadsThemThroughTheServiceAfterARestart() {
        rawKeys.put(keyKey, key);
        rawAliases.put(aliasKey, alias);
        start();

        KmsService restarted = start();

        caller.set(OWNER);
        assertAll(
                () -> assertEquals(key.getArn(), restarted.describeKey(key.getKeyId(), REGION).getArn()),
                () -> assertTrue(restarted.listAliases(REGION).stream()
                        .anyMatch(listed -> "alias/legacy".equals(listed.getAliasName()))),
                () -> assertTrue(rawKeys.keys().contains(OWNER + "/" + keyKey)),
                () -> assertFalse(rawKeys.keys().contains(keyKey)),
                () -> assertTrue(rawAliases.keys().contains(OWNER + "/" + aliasKey)),
                () -> assertFalse(rawAliases.keys().contains(aliasKey)));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyKeyItsKeyStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawKeys, keyKey, key, new KmsKey(key));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheAliasKeyItsAliasStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawAliases, aliasKey, alias,
                new KmsAlias("alias/legacy", alias.getAliasArn(), key.getKeyId()));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheGrantKeyItsGrantStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawGrants, grantKey, grant, grantOn(key));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawKeys.put(keyKey, key);
        rawKeys.put(OWNER + "/" + keyKey, new KmsKey(key));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawKeys.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(OWNER + "/" + keyKey), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, rawKeys.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }

    private <V> void theOwnersEntryStaysAndTheOldOneGoes(InMemoryStorage<String, V> raw, String storageKey, V stale,
                                                          V current) {
        raw.put(storageKey, stale);
        raw.put(OWNER + "/" + storageKey, current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + storageKey), raw.keys()),
                () -> assertSame(current, raw.get(OWNER + "/" + storageKey).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }
}
