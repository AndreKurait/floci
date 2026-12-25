package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.ItemChange;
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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

    /** Two minutes of writes, several to an item in each second, are asked for before and after they are merged. */
    @Test
    void aTableIsTheSameAtEachFullSecondWhenTheChangesWithinOneBecomeOne() {
        table.setPointInTimeRecoveryEnabled(true);
        Instant start = clock.instant().minusMillis(1);
        Random random = new Random(7);
        for (int write = 0; write < 2_000; write++) {
            String itemKey = "k" + random.nextInt(3);
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            if (random.nextInt(5) == 0) {
                live.remove(itemKey);
            } else {
                live.put(itemKey, item(itemKey + "=" + write));
            }
            // MutableClock moves on 1 ms at each read, so one write in ten is on a full second.
            clock.advance(Duration.ofMillis(random.nextInt(10) == 0 ? 999 - clock.instant().toEpochMilli() % 1_000
                    : random.nextInt(40)));
        }
        Instant end = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        List<Object> whole = atEachFullSecond(start, end);
        assertEquals(2_000, store.keys().size());

        clock.advance(Duration.ofMinutes(11));
        recovery.recordItem(ACCOUNT, TABLE_KEY, table, "other", null);

        assertEquals(whole, atEachFullSecond(start, end));
        DynamoDbPointInTimeRecovery restarted =
                new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), clock);
        assertEquals(whole, atEachFullSecond(restarted, start, end));
        long seconds = Duration.between(start, end).toSeconds() + 1;
        long onFullSeconds = store.keys().stream().map(key -> store.get(key).orElseThrow().getTime())
                .filter(time -> time.equals(time.truncatedTo(ChronoUnit.SECONDS))).count();
        assertTrue(onFullSeconds > 50, "writes on full seconds: " + onFullSeconds);
        assertTrue(store.keys().size() <= 3 * seconds + onFullSeconds + 1,
                store.keys().size() + " changes of " + seconds + " s");
    }

    private List<Object> atEachFullSecond(Instant start, Instant end) {
        return atEachFullSecond(recovery, start, end);
    }

    private List<Object> atEachFullSecond(DynamoDbPointInTimeRecovery history, Instant start, Instant end) {
        List<Object> found = new ArrayList<>();
        for (Instant second = start; !second.isAfter(end); second = second.plusSeconds(1)) {
            found.add(Set.copyOf(history.itemsAt(ACCOUNT, TABLE_KEY, live, second, (itemKey, read) -> read.get())));
            found.add(Set.copyOf(history.changesBetween(ACCOUNT, TABLE_KEY, live, second, second.plusSeconds(1),
                    (itemKey, read) -> read.get())));
        }
        return found;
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
