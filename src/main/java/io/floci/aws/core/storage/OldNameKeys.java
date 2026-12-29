package io.floci.aws.core.storage;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;

/** Finds a record that an older Floci stored under its name alone, before the key held the Region. */
public final class OldNameKeys {

    private OldNameKeys() {
    }

    /**
     * The account's record under {@code key}, or its old one under {@code name}, which moves to {@code key}.
     *
     * <p>A name with a separator can read as the key of another record. An old record then has to have that very name,
     * and where one is under {@code key} already, whatever its name, it answers and nothing is moved or deleted.
     *
     * @param nameOf the name a record says it has
     * @param owner whether a record belongs to the account and Region asked for
     * @param unscoped whether a record stored without an account counts too
     */
    public static <V> Optional<V> find(AccountAwareStorageBackend<V> store, String accountId, String key, String name,
                                       Function<V, String> nameOf, Predicate<V> owner, boolean unscoped) {
        if (!name.contains("/") && !name.contains("::")) {
            return store.getForAccountMigratingLegacyKeys(accountId, key, List.of(name), owner, unscoped);
        }
        Optional<V> current = store.getForAccount(accountId, key);
        if (current.isPresent()) {
            return current.filter(owner);
        }
        return store.getForAccountMigratingLegacyKeys(accountId, key, List.of(name),
                owner.and(value -> name.equals(nameOf.apply(value))), unscoped);
    }
}
