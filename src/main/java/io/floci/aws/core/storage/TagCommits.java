package io.floci.aws.core.storage;

import io.floci.core.storage.StorageBackend;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Commits a change to a stored resource's tags so that a store which refuses the write leaves the resource with the
 * tags it had. IAM reads tags from the live resource, so a tag that was set but not stored must not stay visible to the
 * next authorization.
 *
 * <p>A change builds a new map ({@link #with}, {@link #without}), sets it on the resource and stores the resource with
 * {@link #put}, which sets the previous map back if the store throws. A published map is never changed in place, so a
 * reader holding one sees a whole old or a whole new set of tags, never a half-written one.
 */
public final class TagCommits {

    private TagCommits() {
    }

    /** A new, unmodifiable map holding {@code tags} and then {@code added}; {@code tags} may be null. */
    public static Map<String, String> with(Map<String, String> tags, Map<String, String> added) {
        Map<String, String> merged = new LinkedHashMap<>();
        if (tags != null) {
            merged.putAll(tags);
        }
        if (added != null) {
            merged.putAll(added);
        }
        return Collections.unmodifiableMap(merged);
    }

    /** A new, unmodifiable map holding {@code tags} without the {@code removed} keys; {@code tags} may be null. */
    public static Map<String, String> without(Map<String, String> tags, Collection<String> removed) {
        Map<String, String> remaining = new LinkedHashMap<>();
        if (tags != null) {
            remaining.putAll(tags);
        }
        if (removed != null) {
            removed.forEach(remaining::remove);
        }
        return Collections.unmodifiableMap(remaining);
    }

    /**
     * A new, unmodifiable list holding {@code tags} with each tag of {@code added} in place of the tag of the same key
     * and the new ones after them, for a service that keeps its tags as a list of records; {@code tags} may be null.
     */
    public static <T> List<T> withList(List<T> tags, List<T> added, Function<T, String> key) {
        List<T> merged = new ArrayList<>(tags != null ? tags : List.of());
        if (added != null) {
            for (T tag : added) {
                String name = key.apply(tag);
                int at = -1;
                for (int i = 0; i < merged.size(); i++) {
                    if (Objects.equals(key.apply(merged.get(i)), name)) {
                        at = i;
                        break;
                    }
                }
                if (at >= 0) {
                    merged.set(at, tag);
                } else {
                    merged.add(tag);
                }
            }
        }
        return Collections.unmodifiableList(merged);
    }

    /** A new, unmodifiable list holding {@code tags} without those of the {@code removed} keys; {@code tags} may be null. */
    public static <T> List<T> withoutList(List<T> tags, Collection<String> removed, Function<T, String> key) {
        List<T> remaining = new ArrayList<>(tags != null ? tags : List.of());
        if (removed != null) {
            remaining.removeIf(tag -> removed.contains(key.apply(tag)));
        }
        return Collections.unmodifiableList(remaining);
    }

    /** {@link #put} for a resource whose tags are a list. */
    public static <K, V, T> void putList(StorageBackend<K, V> backend, K key, V resource, List<T> previous,
                                         Consumer<List<T>> restore) {
        commitList(() -> backend.put(key, resource), previous, restore);
    }

    /** {@link #commit} for a resource whose tags are a list. */
    public static <T> void commitList(Runnable store, List<T> previous, Consumer<List<T>> restore) {
        try {
            store.run();
        } catch (RuntimeException failure) {
            restore.accept(previous);
            throw failure;
        }
    }

    /**
     * Stores {@code resource}, whose tags were just replaced; if the store throws, {@code restore} gets the tags the
     * resource had ({@code previous}) before the failure is rethrown.
     */
    public static <K, V> void put(StorageBackend<K, V> backend, K key, V resource, Map<String, String> previous,
                                  Consumer<Map<String, String>> restore) {
        commit(() -> backend.put(key, resource), previous, restore);
    }

    /**
     * Runs {@code store}, which writes a resource whose tags were just replaced through a store that is not a plain
     * {@link StorageBackend#put}; if it throws, {@code restore} gets the tags the resource had ({@code previous})
     * before the failure is rethrown.
     */
    public static void commit(Runnable store, Map<String, String> previous, Consumer<Map<String, String>> restore) {
        try {
            store.run();
        } catch (RuntimeException failure) {
            restore.accept(previous);
            throw failure;
        }
    }
}
