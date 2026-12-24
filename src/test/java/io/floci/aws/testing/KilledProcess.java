package io.floci.aws.testing;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * The JSON stores of a Floci that is killed after a given number of writes: neither the write after them nor any later
 * one, those of a rollback included, reaches the disk. Another one's stores on the same files read what it left.
 */
public final class KilledProcess {

    /** Thrown by each write from the kill on. */
    public static final class Killed extends Error {
        private Killed() {
            super("killed before this write");
        }
    }

    private int writesLeft = Integer.MAX_VALUE;

    /** Lets {@code writes} more writes through to the disk, over all the stores together. */
    public synchronized void killAfter(int writes) {
        writesLeft = writes;
    }

    /** Whether the kill came before {@code call} was through. */
    public static boolean cutsShort(Runnable call) {
        try {
            call.run();
            return false;
        } catch (Killed killed) {
            return true;
        }
    }

    private synchronized void write() {
        if (writesLeft == 0) {
            throw new Killed();
        }
        writesLeft--;
    }

    /** The store kept in {@code file}, by account, with what an earlier process left there. */
    public <V> AccountAwareStorageBackend<V> store(Path file, TypeReference<Map<String, V>> type, String account) {
        PersistentStorage<String, V> store = new Store<>(file, type);
        store.load();
        return new AccountAwareStorageBackend<>(store, null, account);
    }

    /** Every write of {@link PersistentStorage} goes through one of these. */
    private final class Store<V> extends PersistentStorage<String, V> {

        private Store(Path file, TypeReference<Map<String, V>> type) {
            super(file, type);
        }

        @Override
        public synchronized boolean persistIfCurrent(String key, V value) {
            write();
            return super.persistIfCurrent(key, value);
        }

        @Override
        public synchronized void putAllAtomically(Map<String, V> entries) {
            write();
            super.putAllAtomically(entries);
        }

        @Override
        public synchronized void delete(String key) {
            write();
            super.delete(key);
        }

        @Override
        public synchronized void deleteAllAtomically(Set<String> keys) {
            write();
            super.deleteAllAtomically(keys);
        }

        @Override
        public synchronized void applyAtomically(Map<String, V> entries, Set<String> keys) {
            write();
            super.applyAtomically(entries, keys);
        }
    }
}
