package io.floci.aws.testing;

import io.floci.aws.core.storage.InMemoryStorage;

import java.util.Map;
import java.util.Set;

/** An in-memory store that throws in place of each write while it is told to refuse, as a full disk makes a store do. */
public final class RefusingStore<V> extends InMemoryStorage<String, V> {

    private volatile boolean refusing;

    public void refuse(boolean refuse) {
        refusing = refuse;
    }

    @Override
    public synchronized void put(String key, V value) {
        requireAccepting();
        super.put(key, value);
    }

    @Override
    public synchronized void putAllAtomically(Map<String, V> entries) {
        requireAccepting();
        super.putAllAtomically(entries);
    }

    @Override
    public synchronized void applyAtomically(Map<String, V> entries, Set<String> keys) {
        requireAccepting();
        super.applyAtomically(entries, keys);
    }

    private void requireAccepting() {
        if (refusing) {
            throw new IllegalStateException("the store refused the write");
        }
    }
}
