package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.StorageBackend;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Who owns what in the stores EC2 keeps, for entries saved before accounts: a record that names its owner is given to
 * it, and a record that only refers to another (an address to its instance, a tag to what it tags) goes with the
 * record it refers to.
 *
 * <p>Keys are {@code region<separator>id}; what a store holds is known by the key it is saved under, in whichever
 * account holds it. An id two accounts hold (or a record nobody holds) names no owner, and what refers to it stays
 * with the default account.
 */
final class Ec2LegacyOwners {

    private final String separator;
    private final Map<String, String> accountByKey = new HashMap<>();
    private final Map<String, String> accountById = new HashMap<>();
    private final Set<String> ambiguousKeys = new HashSet<>();
    private final Set<String> ambiguousIds = new HashSet<>();

    Ec2LegacyOwners(String separator) {
        this.separator = separator;
    }

    /** The region a key {@code region<separator>id} names, or null when it names none. */
    static String regionOf(String key, String separator) {
        int at = key.indexOf(separator);
        return at < 0 ? null : key.substring(0, at);
    }

    /** The id a key {@code region<separator>id} names, or the whole key when it names no region. */
    static String idOf(String key, String separator) {
        int at = key.indexOf(separator);
        return at < 0 ? key : key.substring(at + separator.length());
    }

    /** A store whose records name their owner: each goes to it, now and when it is loaded later. */
    <V> void leader(StorageBackend<String, V> store, Function<V, String> ownerOf) {
        AccountAwareStorageBackend.registerLegacyOwner(store, ownerOf);
        index(store);
    }

    /** A store whose records name no owner but refer to a record held elsewhere: each goes with that record. */
    <V> void follower(StorageBackend<String, V> store, BiFunction<String, V, String> accountOfRecordReferredTo) {
        AccountAwareStorageBackend.moveLegacyEntriesToKnownOwners(store, accountOfRecordReferredTo);
        index(store);
    }

    /** The account of the record {@code id}, held in the region {@code key} names, or null when it names none. */
    String accountOfSibling(String key, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        int at = key.indexOf(separator);
        String inRegion = at < 0 ? null : accountByKey.get(key.substring(0, at) + separator + id);
        return inRegion != null ? inRegion : accountOfId(id);
    }

    /** The account of the record whose id is {@code id} in whatever region, or null. */
    String accountOfId(String id) {
        return id == null ? null : accountById.get(id);
    }

    /** The account of what a tag saved under {@code key} tags, or null. */
    String accountOfTagged(String key) {
        String known = accountByKey.get(key);
        return known != null ? known : accountOfId(idOf(key, separator));
    }

    private void index(StorageBackend<String, ?> store) {
        if (store instanceof AccountAwareStorageBackend<?> aware) {
            aware.forEachKeyInAllAccounts((account, key) -> {
                note(accountByKey, ambiguousKeys, key, account);
                note(accountById, ambiguousIds, idOf(key, separator), account);
            });
        }
    }

    private static void note(Map<String, String> accounts, Set<String> ambiguous, String name, String account) {
        if (ambiguous.contains(name)) {
            return;
        }
        String known = accounts.putIfAbsent(name, account);
        if (known != null && !known.equals(account)) {
            accounts.remove(name);
            ambiguous.add(name);
        }
    }
}
