package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Day;
import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Hour;
import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Oldest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntBiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class MetricKeyIndexTest {

    @Test
    void eachHourOfASeriesWithSeveralKeysIsHandedOverOnItsOwn() {
        MetricKeyIndex index = new MetricKeyIndex();
        String series = "us-east-1::MyApp::Orders::::";
        for (int timestamp : new int[] {3_599, 3_600, 7_100, 7_199, 7_200, 7_300, 7_400}) {
            index.add("111122223333", key(series, timestamp, "a"));
        }
        index.add("111122223333", key("us-east-1::MyApp::Refunds::::", 3_700, "a"));
        Hour first = new Hour("111122223333",
                List.of(key(series, 3_600, "a"), key(series, 7_100, "a"), key(series, 7_199, "a")));
        Hour second = new Hour("111122223333", List.of(key(series, 7_200, "a"), key(series, 7_300, "a")));

        for (int atOnce : new int[] {4, 5, 100}) {
            List<List<Hour>> together = new ArrayList<>();
            index.eachHourWithSeveral(7_400, atOnce, together::add);
            assertEquals(List.of(List.of(first, second)), together);
        }
        List<List<Hour>> apart = new ArrayList<>();
        index.eachHourWithSeveral(7_400, 3, apart::add);
        assertEquals(List.of(List.of(first), List.of(second)), apart);
        assertTrue(index.contains("111122223333", key(series, 7_300, "a")));
        index.remove("111122223333", key(series, 7_300, "a"));
        index.remove("444455556666", key(series, 7_300, "a"));
        assertFalse(index.contains("111122223333", key(series, 7_300, "a")));
    }

    private static final String ACCOUNT = "000000000000";
    private static final String SERIES = "us-east-1::AWS/SQS::NumberOfMessagesSent::QueueName=orders::";
    private static final ToIntBiFunction<String, String> NO_DAYS =
            (account, key) -> fail("Only a packed day has hours: " + key);
    private static final int DAY = 86_400;
    private static final int HOUR = 3_600;

    private static String key(String series, long timestamp, String id) {
        return series + MetricKeyIndex.timestampSegment(timestamp) + "::" + id;
    }

    @Test
    void keysBetween_includesTheStartSecondAndExcludesTheEndSecond() {
        MetricKeyIndex index = new MetricKeyIndex();
        for (String key : List.of(key(SERIES, 59, "a"), key(SERIES, 60, "b"), key(SERIES, 119, "c"),
                key(SERIES, 120, "d"))) {
            index.add(ACCOUNT, key);
        }

        assertEquals(List.of(key(SERIES, 60, "b"), key(SERIES, 119, "c")),
                index.keysBetween(ACCOUNT, SERIES, 60, 120));
    }

    @Test
    void keysBetween_skipsAMetricWhoseDimensionsExtendTheRequestedOnes() {
        String wider = "us-east-1::AWS/SQS::NumberOfMessagesSent::QueueName=orders,Region=eu::";
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(SERIES, 60, "a"));
        index.add(ACCOUNT, key(wider, 60, "b"));

        assertEquals(List.of(key(SERIES, 60, "a")), index.keysBetween(ACCOUNT, SERIES, 0, Long.MAX_VALUE));
    }

    @Test
    void keysBetween_readsOnlyTheGivenAccount() {
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(SERIES, 60, "a"));
        index.add("111111111111", key(SERIES, 60, "b"));

        assertEquals(List.of(key(SERIES, 60, "b")), index.keysBetween("111111111111", SERIES, 0, 120));
    }

    @Test
    void removeBefore_keepsTheCutoffSecondAndOtherNamespaces() {
        String otherNamespace = "us-east-1::AWS/SQSX::NumberOfMessagesSent::QueueName=orders::";
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(SERIES, 3_599, "a"));
        index.add(ACCOUNT, key(SERIES, 3_600, "b"));
        index.add(ACCOUNT, key(otherNamespace, 3_599, "c"));

        assertEquals(Map.of(ACCOUNT, Set.of(key(SERIES, 3_599, "a"))), index.removeBefore("AWS/SQS", 3_600));

        assertEquals(List.of(key(SERIES, 3_600, "b")), index.keysBetween(ACCOUNT, SERIES, 0, 7_200));
        assertEquals(List.of(key(otherNamespace, 3_599, "c")), index.keysBetween(ACCOUNT, otherNamespace, 0, 7_200));
    }

    /** An entry has the timestamp of its first datapoint, and the last one can be from the end of the hour. */
    @Test
    void anHourThatHasNotEndedByTheCutoffStaysWhole() {
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(SERIES, 3_600, "a"));
        List<Map<String, Set<String>>> expired = new ArrayList<>();

        index.eachBefore(7_199, 10, expired::add);
        assertEquals(Map.of(), index.removeBefore("AWS/SQS", 7_199));
        assertEquals(List.of(), expired);

        index.eachBefore(7_200, 10, expired::add);
        assertEquals(List.of(Map.of(ACCOUNT, Set.of(key(SERIES, 3_600, "a")))), expired);
        assertEquals(expired.getFirst(), index.removeBefore("AWS/SQS", 7_200));
    }

    @Test
    void eachBefore_handsOverTheKeysOfEveryAccountAndNamespaceInParts() {
        MetricKeyIndex index = new MetricKeyIndex();
        Set<String> added = new HashSet<>();
        for (int account = 0; account < 3; account++) {
            for (int metric = 0; metric < 4; metric++) {
                for (int second = 0; second < 2; second++) {
                    String key = key("us-east-1::Shop" + account + "::Metric" + metric + "::::", second, "a");
                    index.add("%012d".formatted(account), key);
                    added.add(key);
                }
            }
        }
        List<Integer> sizes = new ArrayList<>();
        Set<String> handedOver = new HashSet<>();

        index.eachBefore(3_600, 5, part -> {
            sizes.add(part.values().stream().mapToInt(Set::size).sum());
            part.forEach((account, keys) -> {
                handedOver.addAll(keys);
                keys.forEach(key -> index.remove(account, key));
            });
        });

        assertEquals(List.of(6, 6, 6, 6), sizes);
        assertEquals(added, handedOver);
        index.eachBefore(3_600, 5, part -> fail("Nothing is left: " + part));
    }

    /** A metric named for a task that has ended never gets another key. */
    @Test
    void aSeriesGoesWithItsLastKeyAndComesBackWithTheNext() {
        MetricKeyIndex index = new MetricKeyIndex();
        String key = key(SERIES, 60, "a");
        List<Runnable> removals = List.of(() -> index.remove(ACCOUNT, key),
                () -> index.removeBefore("AWS/SQS", 3_600), () -> index.removeOldest("AWS/SQS", 0, 0, NO_DAYS));
        for (Runnable removal : removals) {
            index.add(ACCOUNT, key);
            assertEquals(1, index.seriesCount(ACCOUNT));

            removal.run();

            assertEquals(0, index.seriesCount(ACCOUNT));
            assertFalse(index.contains(ACCOUNT, key));
        }
    }

    @Test
    void removeOldest_takesTheOldestKeysAcrossTheNamespacesSeriesUntilTheKeepCountIsLeft() {
        String received = "us-east-1::AWS/SQS::NumberOfMessagesReceived::QueueName=orders::";
        String otherNamespace = "us-east-1::AWS/SQSX::NumberOfMessagesSent::QueueName=orders::";
        MetricKeyIndex index = new MetricKeyIndex();
        for (String key : List.of(key(SERIES, 10, "a"), key(received, 20, "b"), key(SERIES, 30, "c"),
                key(received, 40, "d"), key(SERIES, 50, "e"), key(otherNamespace, 1, "f"))) {
            index.add(ACCOUNT, key);
        }
        index.add("111111111111", key(SERIES, 5, "g"));

        Map<String, Set<String>> removed = index.removeOldest("AWS/SQS", 4, 3, NO_DAYS).removed();

        assertEquals(Map.of(ACCOUNT, Set.of(key(SERIES, 10, "a"), key(received, 20, "b"))), removed);
        assertEquals(List.of(key(SERIES, 30, "c"), key(SERIES, 50, "e")), index.keysBetween(ACCOUNT, SERIES, 0, 120));
        assertEquals(List.of(key(received, 40, "d")), index.keysBetween(ACCOUNT, received, 0, 120));
        assertEquals(List.of(key(otherNamespace, 1, "f")), index.keysBetween(ACCOUNT, otherNamespace, 0, 120));
        assertEquals(List.of(key(SERIES, 5, "g")), index.keysBetween("111111111111", SERIES, 0, 120));
    }

    @Test
    void removeOldest_leavesAnAccountThatHoldsExactlyTheCeiling() {
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(SERIES, 10, "a"));
        index.add(ACCOUNT, key(SERIES, 20, "b"));

        assertEquals(Map.of(), index.removeOldest("AWS/SQS", 2, 1, NO_DAYS).removed());
        assertEquals(2, index.keysBetween(ACCOUNT, SERIES, 0, 120).size());
    }

    /** A day under way waits for three hours that have something to add, one that is over for anything to add up. */
    @Test
    void daysArePackedFewTimesWhileTheyLastAndOnceTheyAreOver() {
        MetricKeyIndex index = new MetricKeyIndex();
        addAll(index, "us-east-1::A::Two::::", DAY, DAY + 10, DAY + HOUR);
        addAll(index, "us-east-1::A::Three::::", DAY, DAY + HOUR, DAY + 5 * HOUR - 1, DAY + 5 * HOUR);
        addAll(index, "us-east-1::A::OverWithOne::::", 50, DAY);
        addAll(index, "us-east-1::A::OverWithTwo::::", 50, 60, DAY);
        addAll(index, "us-east-1::A::OverAndPacked::::", 50, DAY);
        addAll(index, MetricKeyIndex.DAYS + "us-east-1::A::OverAndPacked::::", 0);
        addAll(index, MetricKeyIndex.DAYS + "us-east-1::A::OverWithOne::::", DAY);

        Map<String, List<Day>> days = new HashMap<>();
        index.eachDayToPack(DAY + 5 * HOUR, 1_000, 1_000,
                part -> part.forEach(day -> days.computeIfAbsent(day.series(), series -> new ArrayList<>()).add(day)));

        assertEquals(Map.of(
                "us-east-1::A::Three::::",
                List.of(day("us-east-1::A::Three::::", DAY, DAY, DAY + HOUR, DAY + 5 * HOUR - 1)),
                "us-east-1::A::OverWithTwo::::", List.of(day("us-east-1::A::OverWithTwo::::", 0, 50, 60)),
                "us-east-1::A::OverAndPacked::::", List.of(day("us-east-1::A::OverAndPacked::::", 0, 50))), days);
    }

    /** One for each unit: they have the same timestamp, and are nothing that hours are joined of. */
    @Test
    void packedDaysAreNoHoursToJoin() {
        MetricKeyIndex index = new MetricKeyIndex();
        index.add(ACCOUNT, key(MetricKeyIndex.DAYS + SERIES, 0, "Count"));
        index.add(ACCOUNT, key(MetricKeyIndex.DAYS + SERIES, 0, "Bytes"));

        index.eachHourWithSeveral(DAY, 1_000, hours -> fail("Packed days: " + hours));
        index.eachDayToPack(2 * DAY, 1_000, 1_000, days -> fail("Packed days: " + days));
    }

    @Test
    void aRoundOfPackingEndsWithTheKeysItMayTake() {
        MetricKeyIndex index = new MetricKeyIndex();
        for (int metric = 0; metric < 10; metric++) {
            addAll(index, "us-east-1::A::M" + metric + "::::", 1, 2, 3);
        }

        for (int[] sizes : new int[][] {
                {6, 1_000, 6, 6, 6, 6, 6}, {1_000, 12, 12}, {6, 10, 6, 6}, {1_000, 1_000, 30}}) {
            List<Integer> parts = new ArrayList<>();
            index.eachDayToPack(DAY, sizes[0], sizes[1],
                    part -> parts.add(part.stream().mapToInt(day -> day.keys().size()).sum()));
            assertEquals(Arrays.stream(sizes).skip(2).boxed().toList(), parts);
        }
    }

    /** Its key has the day's first second, and the last of its datapoints can be a day younger. */
    @Test
    void aPackedDayIsOldOnceItsLastSecondIs() {
        for (boolean ofANamespace : new boolean[] {true, false}) {
            MetricKeyIndex index = new MetricKeyIndex();
            addAll(index, SERIES, 0, 2 * DAY - HOUR);
            addAll(index, MetricKeyIndex.DAYS + SERIES, 0, DAY);
            for (int[] cutoffAndLeft : new int[][] {{DAY - 1, 3}, {DAY, 2}, {2 * DAY - 1, 2}, {2 * DAY, 0}}) {
                if (ofANamespace) {
                    index.removeBefore("AWS/SQS", cutoffAndLeft[0]);
                } else {
                    index.eachBefore(cutoffAndLeft[0], 1_000, keys -> keys.forEach(
                            (account, old) -> old.forEach(key -> index.remove(account, key))));
                }
                assertEquals(cutoffAndLeft[1], index.keysBetween(ACCOUNT, SERIES, 0, 5 * DAY).size()
                        + index.keysBetween(ACCOUNT, MetricKeyIndex.DAYS + SERIES, 0, 5 * DAY).size());
            }
        }
    }

    @Test
    void removeOldest_countsTheHoursOfAPackedDayAndTakesThemOneByOne() {
        String received = "us-east-1::AWS/SQS::NumberOfMessagesReceived::QueueName=orders::";
        MetricKeyIndex index = new MetricKeyIndex();
        addAll(index, MetricKeyIndex.DAYS + SERIES, 0);
        addAll(index, MetricKeyIndex.DAYS + received, 0);
        addAll(index, received, HOUR, 5 * HOUR);
        String sentDay = key(MetricKeyIndex.DAYS + SERIES, 0, "a");
        String receivedDay = key(MetricKeyIndex.DAYS + received, 0, "a");
        // Hours 0, 2 and 4 of the one and 0 of the other: six entries with the two of an hour each.
        ToIntBiFunction<String, String> hours = (account, key) -> key.equals(sentDay) ? 0b10101 : 0b1;

        assertEquals(new Oldest(Map.of(), Map.of()), index.removeOldest("AWS/SQS", 6, 1, hours));

        assertEquals(new Oldest(Map.of(ACCOUNT, Set.of(receivedDay, key(received, HOUR, "a"))),
                        Map.of(ACCOUNT, Map.of(sentDay, 3L * HOUR))),
                index.removeOldest("AWS/SQS", 5, 2, hours));
        assertTrue(index.contains(ACCOUNT, sentDay));
        assertFalse(index.contains(ACCOUNT, receivedDay));

        assertEquals(new Oldest(Map.of(ACCOUNT, Set.of(sentDay)), Map.of(ACCOUNT, Map.of())),
                index.removeOldest("AWS/SQS", 1, 1, (account, key) -> 0b10000));
        assertEquals(1, index.seriesCount(ACCOUNT));
    }

    private static void addAll(MetricKeyIndex index, String series, long... timestamps) {
        for (long timestamp : timestamps) {
            index.add(ACCOUNT, key(series, timestamp, "a"));
        }
    }

    private static Day day(String series, long start, long... timestamps) {
        return new Day(ACCOUNT, series, start, Arrays.stream(timestamps).mapToObj(at -> key(series, at, "a")).toList());
    }
}
