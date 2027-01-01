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
import java.util.function.ToIntBiFunction;

/**
 * The metric store's keys per account, sorted, so a read of one metric's datapoints between two
 * times walks that key range instead of every key in the store. Values stay in the store.
 *
 * <p>A key is its series, {@code region::namespace::metric::dimensions::}, followed by the datum's
 * zero-padded timestamp ({@link #timestampSegment}) and id, which never contains {@code ::}. Each
 * series is held once, with its keys' {@code timestamp::id} endings sorted by time.</p>
 *
 * <p>The packed days of a metric ({@link MetricDay}) are a series of their own, {@link #DAYS} before the metric's.</p>
 *
 * <p>The index serves reads once {@link #markBuilt} runs on a store that has finished loading;
 * until then {@link #isBuilt} is false and callers scan the store. No key goes until then, other than by
 * {@link #clear} and by retention, so a key added while the store is being read in is kept.</p>
 */
final class MetricKeyIndex {

    static final int HOUR_SECONDS = 3600;
    /** Before a metric's series, that of its days. A Region has no colon, so no datapoint's key begins like this. */
    static final String DAYS = "packed:days::";
    /** With fewer hours to add, a day waits for more of them until it is over. */
    private static final int HOURS_TO_PACK = 3;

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
                if (isOfDays(series.getKey())) {
                    continue;
                }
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
        return secondOf(ending) / HOUR_SECONDS;
    }

    private static long secondOf(String ending) {
        return Long.parseLong(ending.substring(0, ending.indexOf("::")));
    }

    static boolean isOfDays(String series) {
        return series.startsWith(DAYS);
    }

    /** Keys of one metric that are stamped within the day that begins at {@code start}, and are not of a packed one. */
    record Day(String account, String series, long start, List<String> keys) {}

    /**
     * Hands over the keys stamped before {@code settledSeconds}, the end of an hour, of each day that has some for
     * three hours, or that is over by then and has several or is packed. The days come in lists with {@code atOnce}
     * keys or some more, and the rest in a last one. With {@code atMost} keys or some more it ends.
     */
    void eachDayToPack(long settledSeconds, int atOnce, int atMost, Consumer<List<Day>> days) {
        String cutoff = timestampSegment(settledSeconds);
        List<Day> next = new ArrayList<>();
        int keys = 0;
        int left = atMost;
        for (Map.Entry<String, Map<String, NavigableSet<String>>> account : endingsBySeriesByAccount.entrySet()) {
            for (Map.Entry<String, NavigableSet<String>> series : account.getValue().entrySet()) {
                if (isOfDays(series.getKey())) {
                    continue;
                }
                for (Day day : daysOf(account.getKey(), series.getKey(), series.getValue().headSet(cutoff))) {
                    if (isToPack(day, settledSeconds)) {
                        next.add(day);
                        keys += day.keys().size();
                    }
                }
                if (keys >= Math.min(atOnce, left)) {
                    days.accept(next);
                    left -= keys;
                    next = new ArrayList<>();
                    keys = 0;
                }
                if (left <= 0) {
                    return;
                }
            }
        }
        if (!next.isEmpty()) {
            days.accept(next);
        }
    }

    private static List<Day> daysOf(String account, String series, Iterable<String> endings) {
        List<Day> days = new ArrayList<>();
        for (String ending : endings) {
            long start = MetricDay.startOf(secondOf(ending));
            if (days.isEmpty() || days.getLast().start() != start) {
                days.add(new Day(account, series, start, new ArrayList<>()));
            }
            days.getLast().keys().add(series + ending);
        }
        return days;
    }

    private boolean isToPack(Day day, long settledSeconds) {
        if (day.start() + MetricDay.SECONDS <= settledSeconds) {
            return day.keys().size() > 1 || !keysBetween(day.account(), DAYS + day.series(), day.start(),
                    day.start() + 1).isEmpty();
        }
        return day.keys().stream().mapToLong(key -> hourOf(key.substring(day.series().length()))).distinct().count()
                >= HOURS_TO_PACK;
    }

    /**
     * Hands over the keys whose datapoints are all older than {@code cutoffSeconds}, by account, in maps with
     * {@code atOnce} keys or some more, and the rest in a last one.
     */
    void eachBefore(long cutoffSeconds, int atOnce, Consumer<Map<String, Set<String>>> keys) {
        Map<String, Set<String>> next = new HashMap<>();
        int held = 0;
        for (Map.Entry<String, Map<String, NavigableSet<String>>> account : endingsBySeriesByAccount.entrySet()) {
            for (Map.Entry<String, NavigableSet<String>> series : account.getValue().entrySet()) {
                for (String ending : series.getValue().headSet(endedBy(series.getKey(), cutoffSeconds))) {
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
     * those of a whole hour, or of a whole day in a series of {@link #DAYS}, and has the timestamp of the first.
     */
    private static String endedBy(String series, long cutoffSeconds) {
        int held = isOfDays(series) ? MetricDay.SECONDS : HOUR_SECONDS;
        return timestampSegment(Math.floorDiv(cutoffSeconds, held) * held);
    }

    /**
     * Removes the keys of every {@code namespace} series, in every account, whose datapoints are all older than
     * {@code cutoffSeconds}. Returns them by account.
     */
    Map<String, Set<String>> removeBefore(String namespace, long cutoffSeconds) {
        String namespaceSegment = "::" + namespace + "::";
        Map<String, Set<String>> removedByAccount = new HashMap<>();
        endingsBySeriesByAccount.forEach((account, endingsBySeries) -> endingsBySeries.forEach((series, endings) -> {
            if (isInNamespace(series, namespaceSegment)) {
                for (String ending : List.copyOf(endings.headSet(endedBy(series, cutoffSeconds)))) {
                    remove(endingsBySeries, series, ending);
                    removedByAccount.computeIfAbsent(account, ignored -> new HashSet<>()).add(series + ending);
                }
            }
        }));
        return removedByAccount;
    }

    /**
     * What {@link #removeOldest} took from the index by account, and the packed days that go in part, each with the
     * second from which it stays.
     */
    record Oldest(Map<String, Set<String>> removed, Map<String, Map<String, Long>> shortened) {}

    /**
     * In every account holding more than {@code ceiling} entries of {@code namespace}, removes the oldest of them
     * across its series until {@code keep} are left. A packed day counts as one for each hour that it holds, which are
     * the bits {@code hours} gives for its account and key, and goes hour by hour.
     */
    Oldest removeOldest(String namespace, int ceiling, int keep, ToIntBiFunction<String, String> hours) {
        String namespaceSegment = "::" + namespace + "::";
        Oldest oldest = new Oldest(new HashMap<>(), new HashMap<>());
        endingsBySeriesByAccount.forEach((account, endingsBySeries) -> {
            List<String> namespaceSeries = new ArrayList<>();
            long held = 0;
            for (Map.Entry<String, NavigableSet<String>> endings : endingsBySeries.entrySet()) {
                String series = endings.getKey();
                if (isInNamespace(series, namespaceSegment)) {
                    namespaceSeries.add(series);
                    held += !isOfDays(series) ? endings.getValue().size() : endings.getValue().stream()
                            .mapToInt(ending -> Integer.bitCount(hours.applyAsInt(account, series + ending))).sum();
                }
            }
            if (held <= ceiling) {
                return;
            }
            List<Entry> oldestFirst = new ArrayList<>();
            for (String series : namespaceSeries) {
                for (String ending : endingsBySeries.getOrDefault(series, Collections.emptyNavigableSet())) {
                    if (isOfDays(series)) {
                        addHours(oldestFirst, series, ending, hours.applyAsInt(account, series + ending));
                    } else {
                        oldestFirst.add(new Entry(series, ending, ending, true));
                    }
                }
            }
            oldestFirst.sort(Comparator.comparing(Entry::from).thenComparing(Entry::series));
            Set<String> removed = new HashSet<>();
            Map<String, Long> shortened = new HashMap<>();
            for (Entry entry : oldestFirst.subList(0, Math.max(0, oldestFirst.size() - keep))) {
                String key = entry.series() + entry.ending();
                if (entry.last()) {
                    remove(endingsBySeries, entry.series(), entry.ending());
                    removed.add(key);
                    shortened.remove(key);
                } else {
                    shortened.put(key, Long.parseLong(entry.from()) + HOUR_SECONDS);
                }
            }
            oldest.removed().put(account, removed);
            oldest.shortened().put(account, shortened);
        });
        return oldest;
    }

    private static void addHours(List<Entry> entries, String series, String ending, int hours) {
        long start = secondOf(ending);
        for (int left = hours; left != 0; left &= left - 1) {
            entries.add(new Entry(series, ending,
                    timestampSegment(start + Integer.numberOfTrailingZeros(left) * (long) HOUR_SECONDS),
                    Integer.bitCount(left) == 1));
        }
    }

    private static boolean isInNamespace(String series, String namespaceSegment) {
        return series.startsWith(namespaceSegment, series.indexOf("::", isOfDays(series) ? DAYS.length() : 0));
    }

    /**
     * One entry of a key, which is split as the index holds it: the key's own, or an hour of a packed day, whose
     * {@code last} one takes the key along. Its {@code from} starts with a timestamp, so entries sort by time.
     */
    private record Entry(String series, String ending, String from, boolean last) {}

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
