package io.floci.aws.services.rds;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.core.storage.StorageBackend;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The DB instances and DB clusters that are being filled from a snapshot, a backup or another database, each with
 * what it is filled from. One is noted before its record is stored and taken off once it has all its data, so that a
 * start of Floci can tell a database a stop has left half filled from one it only has to start again.
 *
 * <p>A store of its own, and no member of the record, because an earlier version drops a member it does not know when
 * it writes the record. The key is the resource ID, which no later database of the same name has.
 */
final class RdsUnfinishedCopies {

    private final StorageBackend<String, String> sources;

    RdsUnfinishedCopies(StorageBackend<String, String> sources) {
        this.sources = sources;
    }

    /** Is on disk when this returns, where Floci keeps its state there, and so before the record that follows. */
    void begin(String accountId, String resourceId, String source) {
        if (sources instanceof AccountAwareStorageBackend<String> aware) {
            aware.putAllDurablyForAccount(accountId, Map.of(resourceId, source));
        } else {
            sources.put(resourceId, source);
        }
    }

    /**
     * Is off the disk when this returns, and so before the record says available: a crash between the two leaves a
     * database that is creating, never a full one that is taken for half filled.
     */
    void end(String accountId, String resourceId) {
        if (remove(accountId, resourceId)) {
            StorageOperations.flushOrThrow(sources);
        }
    }

    /** As {@link #end}, for a database that is deleted: what stays on the disk goes at the next start. */
    void forget(String accountId, String resourceId) {
        if (remove(accountId, resourceId)) {
            sources.flush();
        }
    }

    private boolean remove(String accountId, String resourceId) {
        if (sourceOf(accountId, resourceId).isEmpty()) {
            return false;
        }
        if (sources instanceof AccountAwareStorageBackend<String> aware) {
            aware.deleteForAccount(accountId, resourceId);
        } else {
            sources.delete(resourceId);
        }
        return true;
    }

    /** What the database is still being filled from, or was when Floci stopped; empty for one that has all its data. */
    Optional<String> sourceOf(String accountId, String resourceId) {
        if (resourceId == null) {
            return Optional.empty();
        }
        return sources instanceof AccountAwareStorageBackend<String> aware
                ? aware.getForAccount(accountId, resourceId) : sources.get(resourceId);
    }

    /** Forgets what was noted for databases that are not stored, as after a creation that failed. */
    void keepOnly(Set<String> resourceIds) {
        if (sources instanceof AccountAwareStorageBackend<String> aware) {
            aware.scanAllAccountEntries(key -> !resourceIds.contains(key))
                    .forEach(entry -> aware.deleteForAccount(entry.accountId(), entry.key()));
        } else {
            Set.copyOf(sources.keys()).stream().filter(key -> !resourceIds.contains(key)).forEach(sources::delete);
        }
    }
}
