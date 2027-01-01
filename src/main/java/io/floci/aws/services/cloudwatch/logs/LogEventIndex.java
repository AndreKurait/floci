package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.cloudwatch.logs.model.LogEvent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.TreeSet;

/**
 * One account's stored event keys by log group, oldest first, so the stored-event ceiling and the retention
 * policy find the events to drop without listing the whole store on every PutLogEvents.
 * Ordered like the store's events are read: timestamp, then ingestion sequence, then event id.
 * Not thread-safe; callers synchronize on the instance. An account keeps one instance, so its
 * monitor is the one lock for that account's writes; a stale index is refilled in place.
 */
final class LogEventIndex {

    private boolean stale = true;

    private record Entry(long timestamp, long sequence, String eventId, String key, String group) {}

    private static final Comparator<Entry> ORDER = Comparator.comparingLong(Entry::timestamp)
            .thenComparingLong(Entry::sequence)
            .thenComparing(Entry::eventId, Comparator.nullsFirst(Comparator.<String>naturalOrder()))
            .thenComparing(Entry::key);

    private final int ceiling;
    private final Map<String, NavigableSet<Entry>> byGroup = new HashMap<>();
    /**
     * The groups of {@link #byGroup} with more than {@link #minimum} events, the one with the oldest event
     * first. That event is a group's place, so a group leaves the set before its oldest event changes.
     */
    private final NavigableSet<NavigableSet<Entry>> aboveMinimum =
            new TreeSet<>(Comparator.comparing(NavigableSet::first, ORDER));
    private final Map<String, Entry> byKey = new HashMap<>();
    /** How many of its newest events each group keeps: an equal share of half the ceiling. */
    private int minimum;

    LogEventIndex(int ceiling) {
        this.ceiling = ceiling;
    }

    /** Indexes the event under {@code group}, its {@code region::group::}. */
    void add(String key, String group, LogEvent event) {
        if (byKey.containsKey(key)) {
            return;
        }
        Entry entry = new Entry(event.getTimestamp(), event.getSequence(), event.getEventId(), key, group);
        byKey.put(key, entry);
        NavigableSet<Entry> events = byGroup.get(group);
        if (events == null) {
            events = new TreeSet<>(ORDER);
            events.add(entry);
            byGroup.put(group, events);
            shareMinimum();
        } else if (events.size() > minimum && ORDER.compare(entry, events.first()) > 0) {
            events.add(entry);  // the group keeps its place
            return;
        } else {
            unplace(events);
            events.add(entry);
        }
        place(events);
    }

    private void place(NavigableSet<Entry> events) {
        if (events.size() > minimum) {
            aboveMinimum.add(events);
        }
    }

    private void unplace(NavigableSet<Entry> events) {
        if (events.size() > minimum) {
            aboveMinimum.remove(events);
        }
    }

    /** Sets the minimum for the number of groups. Goes through the groups only when that changes it. */
    private void shareMinimum() {
        int share = byGroup.isEmpty() ? 0 : ceiling / 2 / byGroup.size();
        if (share != minimum) {
            minimum = share;
            aboveMinimum.clear();
            byGroup.values().forEach(this::place);
        }
    }

    /** True until filled, and again after a write that may not have reached the store. */
    boolean isStale() {
        return stale;
    }

    void markStale() {
        stale = true;
    }

    /** Drops every entry and marks the index stale, for a store that was wiped. */
    void clear() {
        startRefill();
        markStale();
    }

    /** Empties the index for a refill from the store; {@link #markFilled()} ends the refill. */
    void startRefill() {
        byGroup.clear();
        aboveMinimum.clear();
        minimum = 0;
        byKey.clear();
    }

    void markFilled() {
        stale = false;
    }

    int size() {
        return byKey.size();
    }

    /**
     * The key of the event to drop next: the oldest one of all groups that hold more than their minimum.
     * Null only when the index holds no more than the ceiling. Removes nothing.
     */
    String nextToDrop() {
        return aboveMinimum.isEmpty() ? null : aboveMinimum.first().first().key();
    }

    /** The keys of the group's events older than {@code cutoff}, oldest first. Removes nothing. */
    List<String> olderThan(String group, long cutoff) {
        List<String> keys = new ArrayList<>();
        NavigableSet<Entry> events = byGroup.get(group);
        if (events != null) {
            for (Entry entry : events) {
                if (entry.timestamp() >= cutoff) {
                    break;
                }
                keys.add(entry.key());
            }
        }
        return keys;
    }

    /** Removes the event stored under {@code key}, if the index holds it. */
    void remove(String key) {
        Entry entry = byKey.remove(key);
        if (entry != null) {
            removeFromGroup(entry);
        }
    }

    private void removeFromGroup(Entry entry) {
        NavigableSet<Entry> events = byGroup.get(entry.group());
        unplace(events);
        events.remove(entry);
        if (events.isEmpty()) {
            byGroup.remove(entry.group());
            shareMinimum();
        } else {
            place(events);
        }
    }
}
