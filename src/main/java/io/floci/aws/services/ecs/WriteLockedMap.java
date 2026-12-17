package io.floci.aws.services.ecs;

import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * A map whose writes each hold one lock, the monitor the tag writers hold from setting a tag map on a record to the
 * store accepting or refusing it, so no other write can store a record whose tags are still in flight. Reads are not
 * locked. The lock is taken only around the delegate's own write and nothing else is taken inside it. The key, value
 * and entry views are read-only, so no write can reach the delegate except through the locked methods.
 */
final class WriteLockedMap<K, V> implements Map<K, V> {
    private final Map<K, V> delegate;
    private final Map<K, V> readOnly;
    private final Object lock;

    WriteLockedMap(Map<K, V> delegate, Object lock) {
        this.delegate = delegate;
        this.readOnly = Collections.unmodifiableMap(delegate);
        this.lock = lock;
    }

    @Override
    public int size() {
        return delegate.size();
    }

    @Override
    public boolean isEmpty() {
        return delegate.isEmpty();
    }

    @Override
    public boolean containsKey(Object key) {
        return delegate.containsKey(key);
    }

    @Override
    public boolean containsValue(Object value) {
        return delegate.containsValue(value);
    }

    @Override
    public V get(Object key) {
        return delegate.get(key);
    }

    @Override
    public V getOrDefault(Object key, V defaultValue) {
        return delegate.getOrDefault(key, defaultValue);
    }

    @Override
    public Set<K> keySet() {
        return readOnly.keySet();
    }

    @Override
    public Collection<V> values() {
        return readOnly.values();
    }

    @Override
    public Set<Entry<K, V>> entrySet() {
        return readOnly.entrySet();
    }

    @Override
    public V put(K key, V value) {
        synchronized (lock) {
            return delegate.put(key, value);
        }
    }

    @Override
    public V remove(Object key) {
        synchronized (lock) {
            return delegate.remove(key);
        }
    }

    @Override
    public boolean remove(Object key, Object value) {
        synchronized (lock) {
            return delegate.remove(key, value);
        }
    }

    @Override
    public void putAll(Map<? extends K, ? extends V> entries) {
        synchronized (lock) {
            delegate.putAll(entries);
        }
    }

    @Override
    public void clear() {
        synchronized (lock) {
            delegate.clear();
        }
    }

    @Override
    public V putIfAbsent(K key, V value) {
        synchronized (lock) {
            return delegate.putIfAbsent(key, value);
        }
    }

    @Override
    public V replace(K key, V value) {
        synchronized (lock) {
            return delegate.replace(key, value);
        }
    }

    @Override
    public boolean replace(K key, V oldValue, V newValue) {
        synchronized (lock) {
            return delegate.replace(key, oldValue, newValue);
        }
    }

    @Override
    public void replaceAll(BiFunction<? super K, ? super V, ? extends V> function) {
        synchronized (lock) {
            delegate.replaceAll(function);
        }
    }

    @Override
    public V computeIfAbsent(K key, Function<? super K, ? extends V> mapping) {
        synchronized (lock) {
            return delegate.computeIfAbsent(key, mapping);
        }
    }

    @Override
    public V computeIfPresent(K key, BiFunction<? super K, ? super V, ? extends V> remapping) {
        synchronized (lock) {
            return delegate.computeIfPresent(key, remapping);
        }
    }

    @Override
    public V compute(K key, BiFunction<? super K, ? super V, ? extends V> remapping) {
        synchronized (lock) {
            return delegate.compute(key, remapping);
        }
    }

    @Override
    public V merge(K key, V value, BiFunction<? super V, ? super V, ? extends V> remapping) {
        synchronized (lock) {
            return delegate.merge(key, value, remapping);
        }
    }

    @Override
    public boolean equals(Object other) {
        return delegate.equals(other);
    }

    @Override
    public int hashCode() {
        return delegate.hashCode();
    }

    @Override
    public String toString() {
        return delegate.toString();
    }
}
