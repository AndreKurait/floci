package io.floci.aws.services.cloudwatch.metrics;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.Consumer;

/**
 * The metric store's keys per account, sorted, so a read of one metric's datapoints between two
 * times walks that key range instead of every key in the store. Values stay in the store.
 *
 * <p>A key is its series, {@code region::namespace::metric::dimensions::}, followed by the datum's
 * zero-padded timestamp ({@link #timestampSegment}) and id, which never contains {@code ::}. Each
 * series is held once, with its keys' {@code timestamp::id} endings sorted by time.</p>
 *
 * <p>The index serves reads once {@link #markBuilt} runs on a store that has finished loading;
 * until then {@link #isBuilt} is false and callers scan the store. No key goes until then, other than by
 * {@link #clear} and by retention, so a key added while the store is being read in is kept.</p>
 */
final class MetricKeyIndex {

    static final int HOUR_SECONDS = 3600;

    private final Map<String, Map<String, NavigableSet<String>>> endingsBySeriesByAccount = new ConcurrentHashMap<>();
    private volatile boolean built;

    /** The timestamp segment of a store key: zero-padded so keys sort by time within a metric. */
    static String timestampSegment(long epochSeconds) {
        return String.format("%013d", epochSeconds);
    }

    boolean isBuilt() {
        return built;
    }

    void markBuilt() {
        built = true;
    }

    /** Removes every key and stops serving reads until the next {@link #markBuilt}. */
    void clear() {
        built = false;
        endingsBySeriesByAccount.clear();
    }

    /** Removes every key of {@code account}, leaving the other accounts' keys and the built state as they are. */
    void removeAccount(String account) {
        endingsBySeriesByAccount.remove(account);
    }

    void add(String account, String key) {
        String series = seriesOf(key);
        endingsBySeriesByAccount.computeIfAbsent(account, ignored -> new ConcurrentHashMap<>())
                .compute(series, (ignored, held) -> {
                    NavigableSet<String> endings = held == null ? new ConcurrentSkipListSet<>() : held;
                    endings.add(key.substring(series.length()));
                    return endings;
                });
    }

    /** The part of a key before its timestamp. */
    static String seriesOf(String key) {
        return key.substring(0, key.lastIndexOf("::", key.lastIndexOf("::") - 1) + 2);
    }

    /** How many series of {@code account} have a key. */
    int seriesCount(String account) {
        return endingsBySeriesByAccount.getOrDefault(account, Map.of()).size();
    }

    private NavigableSet<String> endings(String account, String series) {
        return endingsBySeriesByAccount.getOrDefault(account, Map.of())
                .getOrDefault(series, Collections.emptyNavigableSet());
    }

    boolean contains(String account, String key) {
        String series = seriesOf(key);
        return endings(account, series).contains(key.substring(series.length()));
    }

    void remove(String account, String key) {
        Map<String, NavigableSet<String>> endingsBySeries = endingsBySeriesByAccount.get(account);
        if (endingsBySeries != null) {
            String series = seriesOf(key);
            remove(endingsBySeries, series, key.substring(series.length()));
        }
    }

    /** A series goes with its last key: names that never come again, such as a task's ID, would add up. */
    private static void remove(Map<String, NavigableSet<String>> endingsBySeries, String series, String ending) {
        endingsBySeries.computeIfPresent(series, (ignored, endings) -> {
            endings.remove(ending);
            return endings.isEmpty() ? null : endings;
        });
    }

    /** Keys of one series that are stamped within the same hour. */
    record Hour(String account, List<String> keys) {}

    /**
     * Hands over each hour of a series that has more than one key stamped before {@code cutoffSeconds}. The hours come
     * in lists with {@code atOnce} keys or some more, and the rest in a last one.
     */
    void eachHourWithSeveral(long cutoffSeconds, int atOnce, Consumer<List<Hour>> hours) {
        String cutoff = timestampSegment(cutoffSeconds);
        List<Hour> next = new ArrayList<>();
        int keys = 0;
        for (Map.Entry<String, Map<String, NavigableSet<String>>> account : endingsBySeriesByAccount.entrySet()) {
            for (Map.Entry<String, NavigableSet<String>> series : account.getValue().entrySet()) {
                for (List<String> endings : hoursWithSeveral(series.getValue().headSet(cutoff))) {
                    next.add(new Hour(account.getKey(),
                            endings.stream().map(ending -> series.getKey() + ending).toList()));
                    keys += endings.size();
                    if (keys >= atOnce) {
                        hours.accept(next);
                        next = new ArrayList<>();
                        keys = 0;
                    }
                }
            }
        }
        if (!next.isEmpty()) {
            hours.accept(next);
        }
    }

    private static List<List<String>> hoursWithSeveral(Iterable<String> endings) {
        List<List<String>> hours = new ArrayList<>();
        List<String> hour = new ArrayList<>();
        for (String ending : endings) {
            if (!hour.isEmpty() && hourOf(hour.getFirst()) != hourOf(ending)) {
                if (hour.size() > 1) {
                    hours.add(List.copyOf(hour));
                }
                hour.clear();
            }
            hour.add(ending);
        }
        if (hour.size() > 1) {
            hours.add(hour);
        }
        return hours;
    }

    private static long hourOf(String ending) {
        return Long.parseLong(ending.substring(0, ending.indexOf("::"))) / HOUR_SECONDS;
    }

    /**
     * Hands over the keys whose datapoints are all older than {@code cutoffSeconds}, by account, in maps with
     * {@code atOnce} keys or some more, and the rest in a last one.
     */
    void eachBefore(long cutoffSeconds, int atOnce, Consumer<Map<String, Set<String>>> keys) {
        String cutoff = endedBy(cutoffSeconds);
        Map<String, Set<String>> next = new HashMap<>();
        int held = 0;
        for (Map.Entry<String, Map<String, NavigableSet<String>>> account : endingsBySeriesByAccount.entrySet()) {
            for (Map.Entry<String, NavigableSet<String>> series : account.getValue().entrySet()) {
                for (String ending : series.getValue().headSet(cutoff)) {
                    next.computeIfAbsent(account.getKey(), ignored -> new HashSet<>()).add(series.getKey() + ending);
                    held++;
                }
                if (held >= atOnce) {
                    keys.accept(next);
                    next = new HashMap<>();
                    held = 0;
                }
            }
        }
        if (!next.isEmpty()) {
            keys.accept(next);
        }
    }

    /**
     * Up to where a key's timestamp says that its datapoints are older than {@code cutoffSeconds}. An entry can hold
     * those of a whole hour, and has the timestamp of the first.
     */
    private static String endedBy(long cutoffSeconds) {
        return timestampSegment(Math.floorDiv(cutoffSeconds, HOUR_SECONDS) * HOUR_SECONDS);
    }

    /**
     * Removes the keys of every {@code namespace} series, in every account, whose datapoints are all older than
     * {@code cutoffSeconds}. Returns them by account.
     */
    Map<String, Set<String>> removeBefore(String namespace, long cutoffSeconds) {
        String namespaceSegment = "::" + namespace + "::";
        String cutoff = endedBy(cutoffSeconds);
        Map<String, Set<String>> removedByAccount = new HashMap<>();
        endingsBySeriesByAccount.forEach((account, endingsBySeries) -> endingsBySeries.forEach((series, endings) -> {
            if (isInNamespace(series, namespaceSegment)) {
                for (String ending : List.copyOf(endings.headSet(cutoff))) {
                    remove(endingsBySeries, series, ending);
                    removedByAccount.computeIfAbsent(account, ignored -> new HashSet<>()).add(series + ending);
                }
            }
        }));
        return removedByAccount;
    }

    /**
     * In every account holding more than {@code ceiling} keys of {@code namespace}, removes the oldest of
     * them across its series until {@code keep} are left. Returns the removed keys by account.
     */
    Map<String, Set<String>> removeOldest(String namespace, int ceiling, int keep) {
        String namespaceSegment = "::" + namespace + "::";
        Map<String, Set<String>> removedByAccount = new HashMap<>();
        endingsBySeriesByAccount.forEach((account, endingsBySeries) -> {
            List<String> namespaceSeries = new ArrayList<>();
            long held = 0;
            for (Map.Entry<String, NavigableSet<String>> endings : endingsBySeries.entrySet()) {
                if (isInNamespace(endings.getKey(), namespaceSegment)) {
                    namespaceSeries.add(endings.getKey());
                    held += endings.getValue().size();
                }
            }
            if (held <= ceiling) {
                return;
            }
            List<SeriesEnding> oldestFirst = new ArrayList<>();
            for (String series : namespaceSeries) {
                for (String ending : endingsBySeries.getOrDefault(series, Collections.emptyNavigableSet())) {
                    oldestFirst.add(new SeriesEnding(series, ending));
                }
            }
            oldestFirst.sort(Comparator.comparing(SeriesEnding::ending).thenComparing(SeriesEnding::series));
            Set<String> removed = new HashSet<>();
            for (SeriesEnding oldest : oldestFirst.subList(0, Math.max(0, oldestFirst.size() - keep))) {
                remove(endingsBySeries, oldest.series(), oldest.ending());
                removed.add(oldest.series() + oldest.ending());
            }
            removedByAccount.put(account, removed);
        });
        return removedByAccount;
    }

    private static boolean isInNamespace(String series, String namespaceSegment) {
        return series.startsWith(namespaceSegment, series.indexOf("::"));
    }

    /** One key split as the index holds it; an ending starts with its timestamp, so endings sort by time. */
    private record SeriesEnding(String series, String ending) {}

    /** The account's keys of {@code series} stamped in {@code [fromSeconds, toSeconds)}, oldest first. */
    List<String> keysBetween(String account, String series, long fromSeconds, long toSeconds) {
        NavigableSet<String> endings = endings(account, series);
        if (fromSeconds >= toSeconds) {
            return List.of();
        }
        List<String> keys = new ArrayList<>();
        for (String ending : endings.subSet(timestampSegment(fromSeconds), true, timestampSegment(toSeconds), false)) {
            keys.add(series + ending);
        }
        return keys;
    }
}
