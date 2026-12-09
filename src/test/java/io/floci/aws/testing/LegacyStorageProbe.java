package io.floci.aws.testing;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.ScopedStorageBackend;
import io.floci.core.storage.StorageBackend;

import java.lang.reflect.Method;
import java.util.Optional;
import java.util.Set;

/** Seeds legacy fixture rows and observes their original keys without triggering account migration. */
public final class LegacyStorageProbe<V> {
    private final StorageBackend<String, V> delegate;

    private LegacyStorageProbe(StorageBackend<String, V> delegate) {
        this.delegate = delegate;
    }

    @SuppressWarnings("unchecked")
    public static <V> LegacyStorageProbe<V> of(AccountAwareStorageBackend<V> scoped)
            throws ReflectiveOperationException {
        Method accessor = ScopedStorageBackend.class.getDeclaredMethod("delegate");
        accessor.setAccessible(true);
        return new LegacyStorageProbe<>((StorageBackend<String, V>) accessor.invoke(scoped));
    }

    public void put(String key, V value) {
        delegate.put(key, value);
    }

    public Optional<V> get(String key) {
        return delegate.get(key);
    }

    public void delete(String key) {
        delegate.delete(key);
    }

    public Set<String> keys() {
        return delegate.keys();
    }

    public void flush() {
        delegate.flush();
    }
}
