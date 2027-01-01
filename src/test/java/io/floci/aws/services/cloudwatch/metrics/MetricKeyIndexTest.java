package io.floci.aws.services.cloudwatch.metrics;

import io.floci.aws.services.cloudwatch.metrics.MetricKeyIndex.Hour;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
                () -> index.removeBefore("AWS/SQS", 3_600), () -> index.removeOldest("AWS/SQS", 0, 0));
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

        Map<String, Set<String>> removed = index.removeOldest("AWS/SQS", 4, 3);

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

        assertEquals(Map.of(), index.removeOldest("AWS/SQS", 2, 1));
        assertEquals(2, index.keysBetween(ACCOUNT, SERIES, 0, 120).size());
    }
}
