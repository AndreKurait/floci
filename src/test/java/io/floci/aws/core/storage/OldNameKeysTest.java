package io.floci.aws.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

class OldNameKeysTest {
    private static final String ACCOUNT = "000000000000";

    private record Item(String name, String region) {
    }

    private final AccountAwareStorageBackend<Item> store = AccountAwareStorageBackend.inMemory(ACCOUNT);

    @ParameterizedTest
    @ValueSource(strings = {"/", "::"})
    void anOldRecordMovesToItsKeyUnderItsOwnNameAlone(String separator) {
        Item plain = new Item("plain", "us-east-1");
        Item slashed = new Item("a" + separator + "b", "us-east-1");
        store.putForAccount(ACCOUNT, plain.name(), plain);
        store.putForAccount(ACCOUNT, slashed.name(), slashed);

        assertEquals(Optional.of(plain), find("us-east-1", separator, "plain"));
        assertEquals(Optional.of(slashed), find("us-east-1", separator, slashed.name()));
        Set<String> moved = Set.of("us-east-1" + separator + "plain", "us-east-1" + separator + slashed.name());
        assertEquals(moved, store.keysForAccount(ACCOUNT));

        for (String prefix : new String[] {"us-east-1", "eu-west-1", ACCOUNT + "/us-east-1"}) {
            assertEquals(Optional.empty(), find("us-east-1", separator, prefix + separator + "plain"), prefix);
        }
        assertEquals(moved, store.keysForAccount(ACCOUNT));
    }

    // Catches: a record that was moved to such a key before taken for none, or read at the cost of its namesake.
    @ParameterizedTest
    @ValueSource(strings = {"/", "::"})
    void aRecordUnderTheKeyAnswersWhateverItsNameAndCostsNoOther(String separator) {
        String key = "us-east-1" + separator + "x";
        Item right = new Item("x", "us-east-1");
        Item moved = new Item("x", "us-east-1");
        store.putForAccount(ACCOUNT, key, right);
        store.putForAccount(ACCOUNT, "us-east-1" + separator + key, moved);

        assertEquals(Optional.of(moved), find("us-east-1", separator, key));
        assertEquals(Set.of(key, "us-east-1" + separator + key), store.keysForAccount(ACCOUNT));
    }

    @Test
    void aRecordOfAnotherRegionIsNotFound() {
        store.putForAccount(ACCOUNT, "x", new Item("x", "eu-west-1"));
        store.putForAccount(ACCOUNT, "us-east-1/a/b", new Item("a/b", "eu-west-1"));

        assertEquals(Optional.empty(), find("us-east-1", "/", "x"));
        assertEquals(Optional.empty(), find("us-east-1", "/", "a/b"));
        assertEquals(Set.of("x", "us-east-1/a/b"), store.keysForAccount(ACCOUNT));
    }

    private Optional<Item> find(String region, String separator, String name) {
        return OldNameKeys.find(store, ACCOUNT, region + separator + name, name, Item::name,
                item -> region.equals(item.region()), true);
    }
}
