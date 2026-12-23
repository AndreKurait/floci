package io.floci.aws.core.storage;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AccountAwareLegacyOwnerTest {
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";

    private final RequestContext request = new RequestContext();
    private final InMemoryStorage<String, Item> raw = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<Item> storage = new AccountAwareStorageBackend<>(raw, requests(request),
            DEFAULT_ACCOUNT);

    @Test
    void anEntryUnderAKeyWithNoAccountPrefixGoesToItsOwnerAndNoOtherAccountGetsItByAskingFirst() {
        storage.registerLegacyOwner(Item::account);
        Item item = new Item(OWNER, "kept");
        raw.put("key", item);

        assertTrue(readAs(OTHER, "key").isEmpty());
        assertTrue(readAs(DEFAULT_ACCOUNT, "key").isEmpty());
        assertEquals(Set.of("key"), raw.keys());

        assertSame(item, readAs(OWNER, "key").orElseThrow());
        assertEquals(Set.of(OWNER + "/key"), raw.keys());
        assertTrue(readAs(OTHER, "key").isEmpty());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "  ", "not-an-account", "12345", "abcdefghijkl", "1111111111111"})
    void anEntryNamingNoUsableAccountBelongsToTheDefaultAccountOnly(String named) {
        storage.registerLegacyOwner(Item::account);
        Item item = new Item(named, "kept");
        raw.put("key", item);

        assertTrue(readAs(OWNER, "key").isEmpty());
        assertTrue(readAs(OTHER, "key").isEmpty());
        assertEquals(Set.of("key"), raw.keys());

        assertSame(item, readAs(DEFAULT_ACCOUNT, "key").orElseThrow());
        assertEquals(Set.of(DEFAULT_ACCOUNT + "/key"), raw.keys());
    }

    @Test
    void aStoreRegisteringNoOwnerGivesAnEntryUnderAKeyWithNoAccountPrefixToTheDefaultAccountOnly() {
        Item item = new Item(OWNER, "kept");
        raw.put("key", item);

        assertTrue(readAs(OWNER, "key").isEmpty());
        assertTrue(readAs(OTHER, "key").isEmpty());
        assertEquals(Set.of("key"), raw.keys());

        assertSame(item, readAs(DEFAULT_ACCOUNT, "key").orElseThrow());
        assertEquals(Set.of(DEFAULT_ACCOUNT + "/key"), raw.keys());
    }

    @Test
    void registeringMovesEntriesAlreadyStoredToTheirOwnersAndTheOwnerFindsThemAfterARestart() {
        Item owned = new Item(OWNER, "owned");
        Item other = new Item(OTHER, "other");
        Item unnamed = new Item(null, "unnamed");
        Item prefixed = new Item(OWNER, "prefixed");
        raw.put("owned", owned);
        raw.put("other", other);
        raw.put("unnamed", unnamed);
        raw.put(OWNER + "/prefixed", prefixed);

        storage.registerLegacyOwner(Item::account);

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/owned", OTHER + "/other", DEFAULT_ACCOUNT + "/unnamed",
                        OWNER + "/prefixed"), raw.keys()),
                () -> assertSame(owned, readAs(OWNER, "owned").orElseThrow()),
                () -> assertSame(other, readAs(OTHER, "other").orElseThrow()),
                () -> assertSame(unnamed, readAs(DEFAULT_ACCOUNT, "unnamed").orElseThrow()),
                () -> assertSame(prefixed, readAs(OWNER, "prefixed").orElseThrow()),
                () -> assertTrue(readAs(DEFAULT_ACCOUNT, "owned").isEmpty()),
                () -> assertTrue(readAs(OWNER, "other").isEmpty()));
    }

    @Test
    void aStoreWhoseKeysNameTheOwnerGivesAnEntryToThatAccountWhateverItsValueNames() {
        Item owned = new Item(OTHER, "owned");
        Item unnamed = new Item(OTHER, "unnamed");
        raw.put("policy/" + OWNER, owned);
        raw.put("policy/none", unnamed);

        AccountAwareStorageBackend.registerLegacyOwnerByKey(storage, key -> key.substring("policy/".length()));

        assertEquals(Set.of(OWNER + "/policy/" + OWNER, DEFAULT_ACCOUNT + "/policy/none"), raw.keys());
        raw.clear();
        raw.put("policy/" + OWNER, owned);
        assertAll(
                () -> assertEquals(List.of(new AccountAwareStorageBackend.AccountEntry<>(OWNER, "policy/" + OWNER,
                        owned)), storage.scanAllAccountEntries(key -> true)),
                () -> assertEquals(List.of(new AccountAwareStorageBackend.AccountEntry<>(OWNER, "policy/" + OWNER,
                        owned)), storage.findAllAccountEntries("policy/" + OWNER)),
                () -> assertTrue(storage.getLegacyForAccount(OTHER, "policy/" + OWNER).isEmpty()),
                () -> assertTrue(storage.getForAccountMigratingLegacy(OTHER, "policy/" + OWNER, value -> true)
                        .isEmpty()),
                () -> assertTrue(readAs(OTHER, "policy/" + OWNER).isEmpty()),
                () -> assertSame(owned, readAs(OWNER, "policy/" + OWNER).orElseThrow()));
    }

    @Test
    void aStoreWhoseOwnerNeedsTheKeyAndTheValueTogetherIsGivenBothAndNoOtherAccountGetsAnEntry() {
        Item matching = new Item(OWNER, "first");
        Item mismatched = new Item(OTHER, "second");
        raw.put("here/first", matching);
        raw.put("there/second", mismatched);

        AccountAwareStorageBackend.registerLegacyOwnerByEntry(storage,
                (key, item) -> key.equals("here/" + item.marker()) ? item.account() : null);

        assertEquals(Set.of(OWNER + "/here/first", DEFAULT_ACCOUNT + "/there/second"), raw.keys());
        raw.clear();
        raw.put("here/first", matching);
        assertAll(
                () -> assertTrue(readAs(OTHER, "here/first").isEmpty()),
                () -> assertTrue(readAs(DEFAULT_ACCOUNT, "here/first").isEmpty()),
                () -> assertSame(matching, readAs(OWNER, "here/first").orElseThrow()));
    }

    @Test
    void loadingEntriesFromBeforeAccountsMovesThemToTheirOwners() {
        storage.registerLegacyOwner(Item::account);
        Item owned = new Item(OWNER, "owned");
        raw.put("owned", owned);

        storage.load();

        assertEquals(Set.of(OWNER + "/owned"), raw.keys());
        assertSame(owned, readAs(OWNER, "owned").orElseThrow());
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheKeyItsEntryStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        Item stale = new Item(OWNER, "stale");
        Item current = new Item(OWNER, "current");
        raw.put("key", stale);
        raw.put(OWNER + "/key", current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, () -> storage.registerLegacyOwner(Item::account)));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/key"), raw.keys()),
                () -> assertSame(current, readAs(OWNER, "key").orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void anEntryTheDefaultAccountOwnsLeavesTheDefaultAccountsOwnEntryWhenItHoldsTheKey() {
        Item stale = new Item(null, "stale");
        Item current = new Item(null, "current");
        raw.put("key", stale);
        raw.put(DEFAULT_ACCOUNT + "/key", current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, () -> storage.registerLegacyOwner(Item::account)));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/key"), raw.keys()),
                () -> assertSame(current, readAs(DEFAULT_ACCOUNT, "key").orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }

    @Test
    void movingAnEntryToItsOwnerLeavesNoCopyKeyForAnyScanToTrip() {
        storage.registerLegacyOwner(Item::account);
        raw.put("key", new Item(OWNER, "kept"));
        raw.put(OWNER + "/other", new Item(OWNER, "other"));
        storage.load();

        assertEquals(Set.of(OWNER + "/key", OWNER + "/other"), raw.keys());
        assertEquals(2, storage.scanForAccount(OWNER, key -> true).size());
        assertTrue(storage.scanForAccount(OTHER, key -> true).isEmpty());
    }

    @Test
    void theLookupsTakingAPredicateGiveAnEntryToItsOwnerOnlyOnceTheStoreRegistersOne() {
        storage.registerLegacyOwner(Item::account);
        Item item = new Item(OWNER, "kept");
        raw.put("key", item);

        assertAll(
                () -> assertTrue(storage.getForAccountMigratingLegacy(OTHER, "key", value -> true).isEmpty()),
                () -> assertTrue(storage.getForAccountMigratingLegacyKeys(OTHER, "key", List.of(), value -> true)
                        .isEmpty()),
                () -> assertTrue(storage.getForAccountWithLegacyKeys(OTHER, "key", List.of(), value -> true)
                        .isEmpty()),
                () -> assertTrue(storage.getForAccountIncludingLegacyReadOnly(OTHER, "key", value -> true)
                        .isEmpty()),
                () -> assertTrue(storage.getLegacyMatching(OTHER, "key", value -> true).isEmpty()),
                () -> assertTrue(storage.getLegacyForAccount(OTHER, "key").isEmpty()),
                () -> assertTrue(storage.getLegacyForAccount(DEFAULT_ACCOUNT, "key").isEmpty()),
                () -> assertTrue(AccountAwareStorageBackend.readInAccount(storage, OTHER, "key").isEmpty()),
                () -> assertEquals(Set.of("key"), raw.keys()));

        assertAll(
                () -> assertSame(item, storage.getLegacyForAccount(OWNER, "key").orElseThrow()),
                () -> assertSame(item, storage.getForAccountIncludingLegacyReadOnly(OWNER, "key", value -> true)
                        .orElseThrow()),
                () -> assertEquals(Set.of("key"), raw.keys()));

        assertSame(item, storage.getForAccountMigratingLegacy(OWNER, "key", value -> true).orElseThrow());
        assertEquals(Set.of(OWNER + "/key"), raw.keys());
    }

    @Test
    void aPredicateStillHasToAcceptTheEntryForItsOwner() {
        storage.registerLegacyOwner(Item::account);
        raw.put("key", new Item(OWNER, "kept"));

        assertTrue(storage.getForAccountMigratingLegacy(OWNER, "key", value -> false).isEmpty());
        assertEquals(Set.of("key"), raw.keys());
    }

    @Test
    void aStoreRegisteringNoOwnerLeavesTheLookupsTakingAPredicateToThatPredicate() {
        Item item = new Item(OTHER, "kept");
        raw.put("key", item);

        assertSame(item, storage.getForAccountMigratingLegacy(OTHER, "key", value -> OTHER.equals(value.account()))
                .orElseThrow());
        assertEquals(Set.of(OTHER + "/key"), raw.keys());
    }

    @Test
    void aHitOnTheCallersOwnKeyCostsOneReadAndNoScan() {
        InMemoryStorage<String, Item> spied = spy(new InMemoryStorage<>());
        AccountAwareStorageBackend<Item> store = new AccountAwareStorageBackend<>(spied, null, DEFAULT_ACCOUNT);
        store.registerLegacyOwner(Item::account);
        store.put("key", new Item(null, "kept"));
        clearInvocations(spied);

        assertTrue(store.get("key").isPresent());

        verify(spied, times(1)).get(any());
        verify(spied, never()).scan(any());
        verify(spied, never()).keys();
    }

    @Test
    void aMissReadsTheScopedKeyAgainUnderTheLockAndTheBareKeyAndNeverScans() {
        InMemoryStorage<String, Item> spied = spy(new InMemoryStorage<>());
        AccountAwareStorageBackend<Item> store = new AccountAwareStorageBackend<>(spied, null, DEFAULT_ACCOUNT);
        store.registerLegacyOwner(Item::account);
        clearInvocations(spied);

        assertTrue(store.get("key").isEmpty());

        verify(spied, times(3)).get(any());
        verify(spied, never()).scan(any());
        verify(spied, never()).keys();
    }

    @Test
    void theKeyOfAnEntryAnotherAccountOwnsIsTakenForEveryAccountThatLooksForItInAnyAccount() {
        storage.registerLegacyOwner(Item::account);
        Item item = new Item(OWNER, "kept");
        raw.put("key", item);

        request.setAccountId(OTHER);

        assertAll(
                () -> assertSame(item, storage.findAnyAccount("key").orElseThrow()),
                () -> assertEquals(OWNER, storage.findAnyAccountEntry("key").orElseThrow().account()),
                () -> assertTrue(storage.findAnyAccountEntry("free").isEmpty()),
                () -> assertEquals(Set.of("key"), raw.keys()));
    }

    @Test
    void theKeyOfAnEntryInAStoreWithNoOwnerFunctionIsTheDefaultAccountsForEveryAccountThatLooksForItInAnyAccount() {
        Item item = new Item(OTHER, "kept");
        raw.put("key", item);

        request.setAccountId(OTHER);

        assertAll(
                () -> assertSame(item, storage.findAnyAccount("key").orElseThrow()),
                () -> assertEquals(DEFAULT_ACCOUNT, storage.findAnyAccountEntry("key").orElseThrow().account()),
                () -> assertEquals(Set.of("key"), raw.keys()));
    }

    @Test
    void anAccountsOwnEntryIsFoundInAnyAccountBeforeAnEntryUnderTheBareKey() {
        storage.registerLegacyOwner(Item::account);
        Item bare = new Item(OWNER, "bare");
        Item held = new Item(OWNER, "held");
        raw.put("key", bare);
        raw.put(OWNER + "/key", held);

        request.setAccountId(OTHER);

        assertSame(held, storage.findAnyAccountEntry("key").orElseThrow().value());
    }

    @Test
    void theKeyOfAnEntryItsOwnerMovesWhileAnotherAccountLooksForItIsNeverTakenForFree() {
        InMemoryStorage<String, Item> movingRaw = spy(new InMemoryStorage<>());
        AccountAwareStorageBackend<Item> moving = new AccountAwareStorageBackend<>(movingRaw, requests(request),
                DEFAULT_ACCOUNT);
        moving.registerLegacyOwner(Item::account);
        Item item = new Item(OWNER, "kept");
        movingRaw.put("key", item);
        AtomicInteger bareReads = new AtomicInteger();
        // the third read of the bare key is the last look of findAnyAccountEntry: its owner reads the key just before
        doAnswer(invocation -> {
            if (bareReads.incrementAndGet() == 3) {
                request.setAccountId(OWNER);
                moving.get("key");
                request.setAccountId(OTHER);
            }
            return invocation.callRealMethod();
        }).when(movingRaw).get("key");
        request.setAccountId(OTHER);

        Optional<AccountAwareStorageBackend.OwnedEntry<Item>> found = moving.findAnyAccountEntry("key");

        assertAll(
                () -> assertEquals(OWNER, found.orElseThrow().account()),
                () -> assertSame(item, found.orElseThrow().value()),
                () -> assertEquals(Set.of(OWNER + "/key"), movingRaw.keys()));
    }

    @Test
    void theScansAcrossAccountsReportAnEntryUnderABareKeyAsItsOwners() {
        storage.registerLegacyOwner(Item::account);
        raw.put("key", new Item(OWNER, "kept"));

        assertAll(
                () -> assertEquals(OWNER, storage.scanAllAccountEntries(key -> true).get(0).accountId()),
                () -> assertEquals(OWNER, storage.findAllAccountEntries("key").get(0).accountId()),
                () -> assertEquals(Set.of("key"), raw.keys()));
    }

    @Test
    void aFollowerGoesWithItsLeaderUnlessTheOwnerHasItsOwnAndOneWithoutALeaderStays() {
        InMemoryStorage<String, String> rawFollowers = new InMemoryStorage<>();
        AccountAwareStorageBackend<String> followers = new AccountAwareStorageBackend<>(rawFollowers, requests(request),
                DEFAULT_ACCOUNT);
        raw.put("led", new Item(OWNER, "a"));
        rawFollowers.put("a-of-led", "goes");
        raw.put("stale", new Item(OWNER, "b"));
        raw.put(OWNER + "/stale", new Item(OWNER, "own"));
        rawFollowers.put("b-of-stale", "dropped");
        raw.put("followed", new Item(OWNER, "c"));
        rawFollowers.put("c-of-followed", "dropped");
        rawFollowers.put(OWNER + "/c-of-followed", "own");
        raw.put("unowned", new Item("not-an-account", "d"));
        rawFollowers.put("d-of-unowned", "stays");
        rawFollowers.put("e-of-nothing", "stays");

        AccountAwareStorageBackend.moveLegacyFollowers(storage, Item::account, followers,
                (key, leader) -> leader.marker() + "-of-" + key);

        assertEquals(Map.of(OWNER + "/a-of-led", "goes", OWNER + "/c-of-followed", "own",
                "d-of-unowned", "stays", "e-of-nothing", "stays"), followers.scanAllAccountsWithRawKeys());
        assertEquals(Set.of("led", "stale", OWNER + "/stale", "followed", "unowned"), raw.keys());
    }

    @Test
    void anEntryGoesToTheAccountOfTheRecordItIsKnownToBelongToAndAnyOtherStaysForALaterCall() {
        Map<String, String> known = new HashMap<>();
        known.put("tags-of-a", OWNER);
        known.put("tags-of-own", OWNER);
        known.put("tags-of-default", DEFAULT_ACCOUNT);
        known.put("tags-of-unusable", "not-an-account");
        raw.put("tags-of-a", new Item(null, "goes"));
        raw.put("tags-of-b", new Item(null, "later"));
        raw.put("tags-of-own", new Item(null, "dropped"));
        raw.put(OWNER + "/tags-of-own", new Item(null, "own"));
        raw.put("tags-of-default", new Item(null, "stays"));
        raw.put("tags-of-unusable", new Item(null, "stays"));
        raw.put(OTHER + "/tags-of-a", new Item(null, "another account's"));

        AccountAwareStorageBackend.moveLegacyEntriesToKnownOwners(storage, (key, item) -> known.get(key));

        assertEquals(Set.of(OWNER + "/tags-of-a", OWNER + "/tags-of-own", "tags-of-b", "tags-of-default",
                "tags-of-unusable", OTHER + "/tags-of-a"), raw.keys());
        assertEquals("own", raw.get(OWNER + "/tags-of-own").orElseThrow().marker());

        known.put("tags-of-b", OTHER);
        AccountAwareStorageBackend.moveLegacyEntriesToKnownOwners(storage, (key, item) -> known.get(key));

        assertEquals(Set.of(OWNER + "/tags-of-a", OWNER + "/tags-of-own", OTHER + "/tags-of-b", "tags-of-default",
                "tags-of-unusable", OTHER + "/tags-of-a"), raw.keys());
        assertTrue(readAs(OWNER, "tags-of-b").isEmpty());
        assertEquals("stays", readAs(DEFAULT_ACCOUNT, "tags-of-default").orElseThrow().marker());
    }

    @ParameterizedTest
    @ValueSource(strings = {"123", "local-account"})
    void aDefaultAccountThatIsNot12DigitsKeepsItsOwnKeysWhenAStoreRegistersAnOwnerOrMovesEntries(String account) {
        InMemoryStorage<String, Item> shortRaw = new InMemoryStorage<>();
        AccountAwareStorageBackend<Item> shortStorage = new AccountAwareStorageBackend<>(shortRaw, requests(request),
                account);
        shortRaw.put(account + "/key", new Item(null, "kept"));
        shortRaw.put("bare", new Item(OWNER, "goes"));

        shortStorage.registerLegacyOwner(Item::account);
        AccountAwareStorageBackend.moveLegacyEntriesToKnownOwners(shortStorage, (key, item) -> OWNER);
        shortStorage.moveLegacyEntriesToTheirOwners();

        assertEquals(Set.of(account + "/key", OWNER + "/bare"), shortRaw.keys());
    }

    private Optional<Item> readAs(String account, String key) {
        request.setAccountId(account);
        return storage.get(key);
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requests(RequestContext request) {
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(request);
        return instance;
    }

    private record Item(String account, String marker) {}
}
