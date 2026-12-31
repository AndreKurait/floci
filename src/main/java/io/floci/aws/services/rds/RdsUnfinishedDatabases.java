package io.floci.aws.services.rds;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageOperations;
import io.floci.core.storage.StorageBackend;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * The DB instances and DB clusters that are not finished yet, each with a note: one store has those being filled from
 * a snapshot, a backup or another database, with what they are filled from, and another the new instances whose server
 * still sets up its data volume, with the name of the volume. One is noted before its container starts and taken off
 * once it is finished, so that a start of Floci can tell a database a stop has left half done from one it only has to
 * start again.
 *
 * <p>A store of its own, and no member of the record, because an earlier version drops a member it does not know when
 * it writes the record. The key is the resource ID, which no later database of the same name has.
 */
final class RdsUnfinishedDatabases {

    private final StorageBackend<String, String> notes;

    RdsUnfinishedDatabases(StorageBackend<String, String> notes) {
        this.notes = notes;
    }

    /** Is on disk when this returns, where Floci keeps its state there, and so before the record that follows. */
    void begin(String accountId, String resourceId, String note) {
        if (notes instanceof AccountAwareStorageBackend<String> aware) {
            aware.putAllDurablyForAccount(accountId, Map.of(resourceId, note));
        } else {
            notes.put(resourceId, note);
        }
    }

    /**
     * Is off the disk when this returns, and so before the record says available: a crash between the two leaves a
     * database that is creating, never a full one that is taken for half filled.
     */
    void end(String accountId, String resourceId) {
        if (remove(accountId, resourceId)) {
            StorageOperations.flushOrThrow(notes);
        }
    }

    /** As {@link #end}, for a database that is deleted: what stays on the disk goes at the next start. */
    void forget(String accountId, String resourceId) {
        if (remove(accountId, resourceId)) {
            notes.flush();
        }
    }

    private boolean remove(String accountId, String resourceId) {
        if (noteOf(accountId, resourceId).isEmpty()) {
            return false;
        }
        if (notes instanceof AccountAwareStorageBackend<String> aware) {
            aware.deleteForAccount(accountId, resourceId);
        } else {
            notes.delete(resourceId);
        }
        return true;
    }

    /** The note of a database that is unfinished, or was when Floci stopped; empty for a finished one. */
    Optional<String> noteOf(String accountId, String resourceId) {
        if (resourceId == null) {
            return Optional.empty();
        }
        return notes instanceof AccountAwareStorageBackend<String> aware
                ? aware.getForAccount(accountId, resourceId) : notes.get(resourceId);
    }

    /** Forgets what was noted for databases that are not stored, as after a creation that failed. */
    void keepOnly(Set<String> resourceIds) {
        if (notes instanceof AccountAwareStorageBackend<String> aware) {
            aware.scanAllAccountEntries(key -> !resourceIds.contains(key))
                    .forEach(entry -> aware.deleteForAccount(entry.accountId(), entry.key()));
        } else {
            Set.copyOf(notes.keys()).stream().filter(key -> !resourceIds.contains(key)).forEach(notes::delete);
        }
    }
}
