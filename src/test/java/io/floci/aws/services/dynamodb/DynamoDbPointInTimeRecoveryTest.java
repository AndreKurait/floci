package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.ItemChange;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.Reading;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.RestoreWindow;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DynamoDbPointInTimeRecoveryTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_KEY = "us-east-1::Items";

    private final MutableClock clock = new MutableClock();
    private final StorageBackend<String, PointInTimeChange> store = new InMemoryStorage<>();
    private final DynamoDbPointInTimeRecovery recovery =
            new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), clock);
    private final TableDefinition table = new TableDefinition("Items",
            List.of(new KeySchemaElement("pk", "HASH")), List.of(new AttributeDefinition("pk", "S")));
    private final Map<String, JsonNode> live = new ConcurrentHashMap<>();

    @Test
    void recordItemDropsTheChangesThatLeftTheRecoveryPeriod() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryRecoveryPeriodInDays(1);
        for (String value : List.of("A", "B", "C")) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item(value));
            clock.advance(Duration.ofHours(12));
        }

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
    }

    /** Thirty seconds with three writes in each, puts and deletes, to five items. */
    @Test
    void theLimitKeepsTheNewestChangesAndEachTimeOfItsWindowIsRestoredAsItWas() {
        startRecovery();
        recovery.keepAtMost(10);
        NavigableMap<Instant, Set<JsonNode>> states = new TreeMap<>();
        for (int write = 0; write < 90; write++) {
            write("k" + write * 7 % 5, write % 11 == 0 ? null : item("v" + write));
            if (write % 3 == 2) {
                states.put(clock.instant(), Set.copyOf(live.values()));
                clock.advance(Duration.ofSeconds(1));
            }
        }

        assertEquals(10, store.keys().size());
        Instant earliest = recovery.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(earliest.truncatedTo(ChronoUnit.SECONDS), earliest);
        // The ten changes are those of the last three seconds, and one of the second before.
        assertEquals(3, states.tailMap(earliest).size());
        states.tailMap(earliest).forEach((time, state) -> assertEquals(state, itemsAt(recovery, time)));

        recovery.keepAtMost(0);
        write("k0", item("one more"));
        assertEquals(11, store.keys().size());
    }

    /** The latest time of AWS lies five minutes back, and the earliest one moves on with each write here. */
    @Test
    void aHistoryThatTheLimitMadeShorterThanTheLagIsRestorableUpToNow() {
        startRecovery();
        RestoreWindow whole = recovery.window(ACCOUNT, TABLE_KEY, table);
        assertEquals(whole.earliest(), whole.latest());

        recovery.keepAtMost(10);
        for (int write = 0; write < 90; write++) {
            write("k", item("v" + write));
            clock.advance(Duration.ofSeconds(1));
        }
        RestoreWindow shorter = recovery.window(ACCOUNT, TABLE_KEY, table);
        assertEquals(0, Duration.between(shorter.latest(), clock.instant()).toSeconds());
        assertEquals(10, Duration.between(shorter.earliest(), shorter.latest()).toSeconds());

        clock.advance(Duration.ofHours(1));
        Instant latest = recovery.window(ACCOUNT, TABLE_KEY, table).latest();
        assertEquals(300, Duration.between(latest, clock.instant()).toSeconds());
    }

    @Test
    void afterARestartNoTimeIsInTheWindowWhoseChangesHaveGone() {
        startRecovery();
        recovery.keepAtMost(2);
        for (int write = 0; write < 5; write++) {
            write("k" + write % 2, item("v" + write));
            clock.advance(Duration.ofSeconds(1));
        }

        Instant earliest = recovery.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(earliest, restarted().window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(Set.of(item("v1"), item("v2")), itemsAt(restarted(), earliest));

        // As an older version stored them.
        store.keys().forEach(key -> store.get(key).orElseThrow().setCompleteFrom(null));
        Instant later = restarted().window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(earliest.plusSeconds(1), later);
        assertEquals(Set.of(item("v2"), item("v3")), itemsAt(restarted(), later));
    }

    /** What is older than the recovery period goes, too, and leaves the whole period restorable. */
    @Test
    void afterARestartTheWindowIsTheRecoveryPeriodWhenTheLimitTookNothing() {
        startRecovery();
        table.setPointInTimeRecoveryRecoveryPeriodInDays(1);
        for (String value : List.of("A", "B", "C")) {
            write("k", item(value));
            clock.advance(Duration.ofHours(18));
        }
        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());

        DynamoDbPointInTimeRecovery restarted = restarted();
        Instant earliest = restarted.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(Duration.ofDays(1), Duration.between(earliest, clock.instant()).truncatedTo(ChronoUnit.SECONDS));
        assertEquals(Set.of(item("B")), itemsAt(restarted, earliest));
    }

    @Test
    void theLimitDropsNothingWhileTheHistoryIsRead() {
        startRecovery();
        recovery.keepAtMost(2);
        try (Reading ignored = recovery.reading(ACCOUNT, TABLE_KEY)) {
            Instant earliest = recovery.window(ACCOUNT, TABLE_KEY, table).earliest();
            for (int write = 0; write < 5; write++) {
                write("k", item("v" + write));
            }
            assertEquals(5, store.keys().size());
            assertEquals(earliest, recovery.window(ACCOUNT, TABLE_KEY, table).earliest());
        }
        write("k", item("v5"));
        assertEquals(2, store.keys().size());
    }

    private DynamoDbPointInTimeRecovery restarted() {
        return new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), clock);
    }

    private void startRecovery() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
    }

    private void write(String itemKey, JsonNode item) {
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
        if (item == null) {
            live.remove(itemKey);
        } else {
            live.put(itemKey, item);
        }
    }

    private Set<JsonNode> itemsAt(DynamoDbPointInTimeRecovery from, Instant time) {
        return Set.copyOf(from.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get()));
    }

    @Test
    void changesBetweenWaitsForAWriteThatIsRecordedButNotYetWritten() {
        table.setPointInTimeRecoveryEnabled(true);
        Instant from = clock.instant();
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<ItemChange> changes = recovery.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertEquals(item("A"), changes.getFirst().oldItem());
        assertEquals(item("B"), changes.getFirst().newItem());
    }

    @Test
    void changesBetweenLeavesOutAWriteAfterTheEndThatFinishesBeforeTheItemIsRead() {
        table.setPointInTimeRecoveryEnabled(true);
        Instant from = clock.instant();
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));

        List<ItemChange> changes = recovery.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    clock.advance(Duration.ofMinutes(2));
                    recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    live.put(itemKey, item("C"));
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertEquals(item("B"), changes.getFirst().newItem());
    }

    @Test
    void itemsAtWaitsForAWriteThatIsRecordedButNotYetWritten() {
        table.setPointInTimeRecoveryEnabled(true);
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, clock.instant(),
                (itemKey, read) -> {
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(List.of(item("B")), items);
    }

    @Test
    void itemsAtWaitsForADeleteThatIsRecordedButNotYetDone() {
        table.setPointInTimeRecoveryEnabled(true);
        live.put("k", item("A"));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, clock.instant(),
                (itemKey, read) -> {
                    live.remove(itemKey);
                    return read.get();
                });

        assertEquals(List.of(), items);
    }

    @Test
    void itemsAtLeavesOutAWriteAfterTheTimeThatFinishesBeforeTheItemIsRead() {
        table.setPointInTimeRecoveryEnabled(true);
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        Instant time = clock.instant();

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time,
                (itemKey, read) -> {
                    clock.advance(Duration.ofSeconds(1));
                    recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    live.put(itemKey, item("B"));
                    return read.get();
                });

        assertEquals(List.of(item("A")), items);
    }

    @Test
    void itemsAtLeavesOutAWriteAfterTheTimeToAnItemThatItReadsLater() {
        table.setPointInTimeRecoveryEnabled(true);
        for (String itemKey : List.of("k1", "k2")) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, null);
            live.put(itemKey, item("A" + itemKey));
        }
        Instant time = clock.instant();
        Set<String> reads = new HashSet<>();

        List<JsonNode> items = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time,
                (itemKey, read) -> {
                    if (reads.isEmpty()) {
                        String other = "k1".equals(itemKey) ? "k2" : "k1";
                        clock.advance(Duration.ofSeconds(1));
                        recovery.recordItem(ACCOUNT, TABLE_KEY, table, other, live.get(other));
                        live.put(other, item("B"));
                    }
                    reads.add(itemKey);
                    return read.get();
                });

        assertEquals(Set.of("k1", "k2"), reads);
        assertEquals(Set.of(item("Ak1"), item("Ak2")), Set.copyOf(items));
    }

    @Test
    void itemsAtGivesTheSameItemsLaterWhenAWriteFollowsInTheSameMillisecond() {
        table.setPointInTimeRecoveryEnabled(true);
        // MutableClock moves on 1 ms at each read, so the write below reads this time.
        Instant time = clock.instant().plusMillis(1);

        List<JsonNode> first = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get());
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        List<JsonNode> later = recovery.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> read.get());

        assertEquals(List.of(), first);
        assertEquals(first, later);
    }

    private static JsonNode item(String value) {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", value);
        return item;
    }
}
