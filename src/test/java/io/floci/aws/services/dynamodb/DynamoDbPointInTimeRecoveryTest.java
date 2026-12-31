package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.ItemChange;
import io.floci.aws.services.dynamodb.DynamoDbPointInTimeRecovery.RestoreWindow;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.RandomText;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbPointInTimeRecoveryTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_KEY = "us-east-1::Items";

    private final MutableClock clock = new MutableClock();
    private final StorageBackend<String, PointInTimeChange> store = new InMemoryStorage<>();
    private final DynamoDbPointInTimeRecovery recovery =
            new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5),
                    DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES, clock);
    private final TableDefinition table = new TableDefinition("Items",
            List.of(new KeySchemaElement("pk", "HASH")), List.of(new AttributeDefinition("pk", "S")));
    private final Map<String, JsonNode> live = new ConcurrentHashMap<>();

    @Test
    void recordItemCapsTheDefaultHistory() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        JsonNode large = largeItem();
        for (int i = 0; i < 250; i++) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", large);
        }

        assertTrue(store.keys().size() < 250, "stored changes: " + store.keys().size());
    }

    @Test
    void recordItemDropsTheOldestChangesOverTheLimit() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
        assertEquals(secondAfter(firstWrite), capped.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    @Test
    void itemsAtRestoresFromTheEarliestTimeLeftAfterHistoryWasDropped() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));

        Instant earliest = secondAfter(firstWrite);
        assertEquals(earliest, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(List.of(item("A")), capped.itemsAt(ACCOUNT, TABLE_KEY, live, earliest,
                (itemKey, read) -> read.get()));
    }

    @Test
    void droppedHistoryEarliestTimeSurvivesAReload() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        DynamoDbPointInTimeRecovery reloaded = cappedRecovery(store, 2);

        assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), store.keys());
        assertEquals(secondAfter(firstWrite), reloaded.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    @Test
    void aReloadedHistoryOverTheLimitDropsTheOldestChangesWithItsNextOne() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        for (int i = 0; i < 5; i++) {
            recovery.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            clock.advance(Duration.ofSeconds(1));
        }
        Instant fourthWrite = store.get(TABLE_KEY + "#3").orElseThrow().getTime();
        Instant earliest = recovery.window(ACCOUNT, TABLE_KEY, table).earliest();

        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);

        assertEquals(5, store.keys().size());
        assertEquals(earliest, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        assertEquals(Set.of(TABLE_KEY + "#4", TABLE_KEY + "#5"), store.keys());
        assertEquals(secondAfter(fourthWrite), capped.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    /** The member had another name in the changes of an earlier version. */
    @Test
    void theBoundOfAHistoryStoredAsCompleteFromIsRead() {
        PointInTimeChange stored = MAPPER.readValue("""
                {"sequence": 7, "time": "2026-01-01T00:00:09Z", "itemKey": "k", "itemKeyVersion": 1,
                 "completeFrom": "2026-01-01T00:00:06Z", "oldItem": null}""", PointInTimeChange.class);
        store.put(TABLE_KEY + "#7", stored);
        startRecovery();
        clock.advance(Duration.ofMinutes(1));

        assertEquals(Instant.parse("2026-01-01T00:00:06Z"),
                restarted().window(ACCOUNT, TABLE_KEY, table).earliest());
    }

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
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 10);
        NavigableMap<Instant, Set<JsonNode>> states = new TreeMap<>();
        for (int write = 0; write < 90; write++) {
            write(capped, "k" + write * 7 % 5, write % 11 == 0 ? null : item("v" + write));
            if (write % 3 == 2) {
                states.put(clock.instant(), Set.copyOf(live.values()));
                clock.advance(Duration.ofSeconds(1));
            }
        }

        assertEquals(10, store.keys().size());
        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(earliest.truncatedTo(ChronoUnit.SECONDS), earliest);
        // The ten changes are those of the last three seconds, and one of the second before.
        assertEquals(3, states.tailMap(earliest).size());
        states.tailMap(earliest).forEach((time, state) -> assertEquals(state, itemsAt(capped, time)));

        write(restarted(), "k0", item("one more"));
        assertEquals(11, store.keys().size());
    }

    /** The latest time of AWS lies five minutes back, and the earliest one moves on with each write here. */
    @Test
    void aHistoryThatTheLimitMadeShorterThanTheLagIsRestorableUpToNow() {
        startRecovery();
        RestoreWindow whole = recovery.window(ACCOUNT, TABLE_KEY, table);
        assertEquals(whole.earliest(), whole.latest());

        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 10);
        for (int write = 0; write < 90; write++) {
            write(capped, "k", item("v" + write));
            clock.advance(Duration.ofSeconds(1));
        }
        RestoreWindow shorter = capped.window(ACCOUNT, TABLE_KEY, table);
        assertEquals(0, Duration.between(shorter.latest(), clock.instant()).toSeconds());
        assertEquals(10, Duration.between(shorter.earliest(), shorter.latest()).toSeconds());

        clock.advance(Duration.ofHours(1));
        Instant latest = capped.window(ACCOUNT, TABLE_KEY, table).latest();
        assertEquals(300, Duration.between(latest, clock.instant()).toSeconds());
    }

    @Test
    void afterARestartNoTimeIsInTheWindowWhoseChangesHaveGone() {
        startRecovery();
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        for (int write = 0; write < 5; write++) {
            write(capped, "k" + write % 2, item("v" + write));
            clock.advance(Duration.ofSeconds(1));
        }

        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(earliest, restarted().window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(Set.of(item("v1"), item("v2")), itemsAt(restarted(), earliest));

        // As an older version stored them.
        store.keys().forEach(key -> store.get(key).orElseThrow().setHistoryStartDateTime(null));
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
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        write(capped, "k", item("v0"));
        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        List<JsonNode> items = capped.itemsAt(ACCOUNT, TABLE_KEY, live, clock.instant(), (itemKey, read) -> {
            for (int write = 1; write < 5; write++) {
                write(capped, "k", item("v" + write));
            }
            assertEquals(5, store.keys().size());
            assertEquals(earliest, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
            return read.get();
        });
        assertEquals(List.of(item("v0")), items);
        assertEquals(Set.of(TABLE_KEY + "#3", TABLE_KEY + "#4"), store.keys());
    }

    private DynamoDbPointInTimeRecovery restarted() {
        return new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), Long.MAX_VALUE, clock);
    }

    private void startRecovery() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
    }

    private void write(String itemKey, JsonNode item) {
        write(recovery, itemKey, item);
    }

    private void write(DynamoDbPointInTimeRecovery to, String itemKey, JsonNode item) {
        to.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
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

    @Test
    void changesBetweenAcceptsTheEarliestTimeAfterHistoryWasDropped() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant boundary = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        Instant earliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(secondAfter(boundary), earliest);
        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.changesBetween(ACCOUNT, TABLE_KEY, live, boundary,
                        earliest.plusSeconds(60), (itemKey, read) -> read.get()));
        assertEquals(1, capped.changesBetween(ACCOUNT, TABLE_KEY, live, boundary.plusMillis(1),
                earliest.plusSeconds(60), (itemKey, read) -> read.get()).size());
        assertEquals(1, capped.changesBetween(ACCOUNT, TABLE_KEY, live, earliest,
                earliest.plusSeconds(60), (itemKey, read) -> read.get()).size());
    }

    @Test
    void windowRoundsTheTrimmedBoundUpToTheNextWholeSecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(Instant.parse("2026-01-01T00:00:00Z"));
        clock.advance(Duration.ofMinutes(1));
        for (String lastDropped : List.of("00:00:05Z", "00:00:05.001Z", "00:00:05.500Z", "00:00:05.999Z")) {
            StorageBackend<String, PointInTimeChange> history = new InMemoryStorage<>();
            Instant dropped = Instant.parse("2026-01-01T" + lastDropped);
            history.put(TABLE_KEY + "#0", new PointInTimeChange(0, dropped, "k", item("A")));
            history.put(TABLE_KEY + "#1", new PointInTimeChange(1, dropped.plusSeconds(10), "k", item("A")));

            DynamoDbPointInTimeRecovery reloaded = cappedRecovery(history, 2);
            reloaded.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

            assertEquals(Set.of(TABLE_KEY + "#1", TABLE_KEY + "#2"), history.keys(), lastDropped);
            assertEquals(dropped.plusMillis(1),
                    history.get(TABLE_KEY + "#2").orElseThrow().getHistoryStartDateTime(), lastDropped);
            assertEquals(Instant.parse("2026-01-01T00:00:06Z"),
                    reloaded.window(ACCOUNT, TABLE_KEY, table).earliest(), lastDropped);
        }
    }

    @Test
    void itemsAtRejectsATimeBelowTheAdvancedTrimBoundary() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        Instant oldEarliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));

        assertTrue(capped.window(ACCOUNT, TABLE_KEY, table).earliest().isAfter(oldEarliest));
        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.itemsAt(ACCOUNT, TABLE_KEY, live, oldEarliest, (itemKey, read) -> read.get()));
    }

    @Test
    void itemsAtLatestPicksItsTimeAfterAWriteThatTrimmedTheHistoryPastAnEarlierLatest() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = store.get(TABLE_KEY + "#0").orElseThrow().getTime();
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));
        clock.advance(Duration.ofSeconds(1));
        DynamoDbPointInTimeRecovery.RestoreWindow before = capped.window(ACCOUNT, TABLE_KEY, table);
        assertEquals(secondAfter(firstWrite), before.earliest());
        for (String value : List.of("C", "D", "E")) {
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item(value));
        }
        live.put("k", item("F"));

        assertThrows(DynamoDbPointInTimeRecovery.HistoryUnavailableException.class,
                () -> capped.itemsAt(ACCOUNT, TABLE_KEY, live, before.latest(), (itemKey, read) -> read.get()));
        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
        assertTrue(latest.time().isAfter(before.latest()), latest.time() + " after " + before.latest());
        assertEquals(List.of(item("F")), latest.items());
    }

    @Test
    void itemsAtLatestPicksItsTimeAfterAWriteThatTrimsWhileTheLiveItemsAreCopied() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        clock.advance(Duration.ofSeconds(1));
        live.put("k", item("C"));
        Instant before = capped.window(ACCOUNT, TABLE_KEY, table).latest();
        // The live items are copied before the history lock is taken, so this write comes between the two.
        Map<String, JsonNode> liveWithAWrite = new HashMap<>(live) {
            private boolean written;

            @Override
            public Set<Map.Entry<String, JsonNode>> entrySet() {
                if (!written) {
                    written = true;
                    for (int write = 0; write < 3; write++) {
                        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("C"));
                    }
                }
                return super.entrySet();
            }
        };

        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, liveWithAWrite, (itemKey, read) -> read.get());

        assertTrue(latest.time().isAfter(before), latest.time() + " after " + before);
        assertEquals(List.of(item("C")), latest.items());
    }

    @Test
    void itemsAtLatestHoldsAWriteMadeWhileTheLiveItemsAreCopied() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        clock.advance(Duration.ofHours(1));
        live.put("k", item("A"));
        Map<String, JsonNode> copied = Map.copyOf(live);
        // Both writes come after the copy has read the items, and the second one goes over the limit.
        Map<String, JsonNode> writtenWhileCopied = new HashMap<>(live) {
            @Override
            public Set<Map.Entry<String, JsonNode>> entrySet() {
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
                put("k", item("B"));
                clock.advance(Duration.ofSeconds(1));
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "other", null);
                put("other", item("C"));
                clock.advance(Duration.ofSeconds(1));
                return copied.entrySet();
            }
        };
        Instant beforeTheWrites = clock.instant();

        DynamoDbPointInTimeRecovery.PointInTime latest = capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table,
                writtenWhileCopied, (itemKey, read) -> read.get());

        assertEquals(latest.time().isBefore(beforeTheWrites) ? Set.of(item("A")) : Set.of(item("B"), item("C")),
                Set.copyOf(latest.items()), "at " + latest.time());
    }

    @Test
    void itemsAtLatestIsOfTheCurrentTimeWhenTheHistoryHoldsLessThanASecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant oldestKept = store.get(TABLE_KEY + "#1").orElseThrow().getTime();
        live.put("k", item("B"));
        assertEquals(oldestKept, capped.window(ACCOUNT, TABLE_KEY, table).earliest());

        DynamoDbPointInTimeRecovery.PointInTime latest =
                capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
        Instant after = clock.instant();
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));
        live.put("k", item("C"));

        assertTrue(latest.time().isAfter(oldestKept));
        assertTrue(latest.time().isBefore(after));
        assertEquals(List.of(item("B")), latest.items());
        assertTrue(store.get(TABLE_KEY + "#2").orElseThrow().getTime().isAfter(latest.time()));
        assertEquals(latest.items(), capped.itemsAt(ACCOUNT, TABLE_KEY, live, latest.time(),
                (itemKey, read) -> read.get()));
    }

    @Test
    void itemsAtLatestNeverPassesTheClockWhileWritesKeepTrimmingTheHistory() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 3; i++) {
                capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
            }

            DynamoDbPointInTimeRecovery.PointInTime latest =
                    capped.itemsAtLatest(ACCOUNT, TABLE_KEY, table, live, (itemKey, read) -> read.get());
            Instant now = clock.instant();
            DynamoDbPointInTimeRecovery.RestoreWindow window = capped.window(ACCOUNT, TABLE_KEY, table);

            assertTrue(latest.time().isBefore(now), "round " + round + ": " + latest.time() + " at " + now);
            assertTrue(window.latest().isBefore(clock.instant()), "round " + round + ": " + window);
        }
    }

    @Test
    void itemsAtKeepsHistoryForAnActiveRestoreWhileTheHistoryIsTrimmed() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        Instant time = clock.instant();

        List<JsonNode> items = capped.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> {
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            live.put(itemKey, item("B"));
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            live.put(itemKey, item("C"));
            return read.get();
        });

        assertEquals(List.of(item("A")), items);
        assertEquals(Set.of(TABLE_KEY + "#2"), store.keys());
    }

    @Test
    void endReadDoesNotRestoreDroppedHistoryWhenItWasOverTheCap() {
        table.setPointInTimeRecoveryEnabled(true);
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));
        Instant time = clock.instant();

        capped.itemsAt(ACCOUNT, TABLE_KEY, live, time, (itemKey, read) -> {
            clock.advance(Duration.ofSeconds(1));
            capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
            capped.drop(ACCOUNT, TABLE_KEY);
            return read.get();
        });

        assertEquals(Set.of(), store.keys());
    }

    @Test
    void changesBetweenLeavesNoHistoryBehindWhenTheTableIsDroppedDuringTheExport() {
        table.setPointInTimeRecoveryEnabled(true);
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 2);
        Instant from = clock.instant();
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        live.put("k", item("B"));

        List<ItemChange> changes = capped.changesBetween(ACCOUNT, TABLE_KEY, live, from, from.plusSeconds(60),
                (itemKey, read) -> {
                    clock.advance(Duration.ofSeconds(1));
                    capped.recordItem(ACCOUNT, TABLE_KEY, table, itemKey, live.get(itemKey));
                    capped.drop(ACCOUNT, TABLE_KEY);
                    return read.get();
                });

        assertEquals(1, changes.size());
        assertNull(changes.getFirst().oldItem());
        assertEquals(item("B"), changes.getFirst().newItem());
        assertEquals(Set.of(), store.keys());
    }

    @Test
    void itemsAtTheCurrentTimeRightAfterATrimInTheSameSecond() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        live.put("k", item("A"));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant oldestKept = store.get(TABLE_KEY + "#1").orElseThrow().getTime();
        live.put("k", item("B"));
        Instant now = clock.instant();

        assertEquals(oldestKept, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertTrue(oldestKept.isBefore(now));
        assertEquals(List.of(item("B")), capped.itemsAt(ACCOUNT, TABLE_KEY, live, now, (itemKey, read) -> read.get()));
    }

    @Test
    void historyStaysUnderTheCapHoweverManyWritesArrive() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        long cap = 20 * oneChangeBytes();
        DynamoDbPointInTimeRecovery capped =
                new DynamoDbPointInTimeRecovery(store, ACCOUNT, Duration.ofMinutes(5), cap, clock);
        JsonNode medium = item("x".repeat(3_000));
        for (int i = 0; i < 5_000; i++) {
            JsonNode oldItem = switch (i % 3) {
                case 0 -> null;
                case 1 -> item("A");
                default -> medium;
            };
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k" + i % 7, oldItem);

            long bytes = store.keys().stream()
                    .map(key -> store.get(key).orElseThrow())
                    .mapToLong(change -> DynamoDbItemSize.calculateItemSize(change.getOldItem())
                            + PointInTimeHistory.CHANGE_OVERHEAD_BYTES)
                    .sum();
            assertTrue(bytes <= cap, "after write " + i + ": " + bytes + " bytes");
        }
        assertTrue(store.keys().size() < 20, "stored changes: " + store.keys().size());
        assertTrue(store.keys().contains(TABLE_KEY + "#4999"));
    }

    @Test
    void historyStartedAgainAfterADropForgetsTheTrimmedBound() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        DynamoDbPointInTimeRecovery capped = cappedRecovery(store, 1);
        clock.advance(Duration.ofSeconds(5));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        Instant trimmedEarliest = capped.window(ACCOUNT, TABLE_KEY, table).earliest();
        assertEquals(store.get(TABLE_KEY + "#1").orElseThrow().getTime(), trimmedEarliest);

        capped.drop(ACCOUNT, TABLE_KEY);
        Instant enabledAgain = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        table.setPointInTimeRecoveryStartDateTime(enabledAgain);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        assertTrue(enabledAgain.isBefore(trimmedEarliest));
        assertEquals(enabledAgain, capped.window(ACCOUNT, TABLE_KEY, table).earliest());
        assertEquals(Set.of(TABLE_KEY + "#0"), store.keys());
    }

    @Test
    void cappedHistorySavesTheNewBoundBeforeDeletingOldChanges() {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        RecordingStorage recording = new RecordingStorage();
        DynamoDbPointInTimeRecovery capped = cappedRecovery(recording, 2);
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", null);
        Instant firstWrite = recording.get(TABLE_KEY + "#0").orElseThrow().getTime();
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
        clock.advance(Duration.ofSeconds(1));
        capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("B"));

        assertNotNull(recording.newestSavedByFirstDelete);
        assertEquals(firstWrite.plusMillis(1), recording.newestSavedByFirstDelete.getHistoryStartDateTime());
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent", "hybrid", "wal"})
    void trimmingKeepsTheSameHistoryInEveryStorageMode(String mode, @TempDir Path directory) {
        table.setPointInTimeRecoveryEnabled(true);
        table.setPointInTimeRecoveryStartDateTime(clock.instant());
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        Instant lastDropped;
        try {
            AccountAwareStorageBackend<PointInTimeChange> history = openHistory(factory);
            DynamoDbPointInTimeRecovery uncapped =
                    new DynamoDbPointInTimeRecovery(history, ACCOUNT, Duration.ofMinutes(5),
                            DynamoDbPointInTimeRecovery.DEFAULT_MAX_HISTORY_BYTES, clock);
            for (int i = 0; i < 20; i++) {
                uncapped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));
                clock.advance(Duration.ofSeconds(1));
            }
            lastDropped = history.getForAccount(ACCOUNT, TABLE_KEY + "#18").orElseThrow().getTime();

            DynamoDbPointInTimeRecovery capped = cappedRecovery(history, 2);
            capped.recordItem(ACCOUNT, TABLE_KEY, table, "k", item("A"));

            assertTrimmedHistory(history, capped, lastDropped);
        } finally {
            factory.shutdownAll();
        }
        if (!"memory".equals(mode)) {
            StorageFactory reopened = StorageFactories.open(directory, mode, ACCOUNT);
            try {
                AccountAwareStorageBackend<PointInTimeChange> history = openHistory(reopened);
                assertTrimmedHistory(history, cappedRecovery(history, 2), lastDropped);
            } finally {
                reopened.shutdownAll();
            }
        }
    }

    /** The history of twenty changes, of which a twenty-first left #19 and #20. */
    private void assertTrimmedHistory(AccountAwareStorageBackend<PointInTimeChange> history,
                                      DynamoDbPointInTimeRecovery recovery, Instant lastDropped) {
        assertEquals(Set.of(ACCOUNT + "/" + TABLE_KEY + "#19", ACCOUNT + "/" + TABLE_KEY + "#20"),
                history.scanAllAccountsRaw().keySet());
        assertEquals(lastDropped.plusMillis(1),
                history.getForAccount(ACCOUNT, TABLE_KEY + "#20").orElseThrow().getHistoryStartDateTime());
        assertEquals(secondAfter(lastDropped), recovery.window(ACCOUNT, TABLE_KEY, table).earliest());
    }

    private static AccountAwareStorageBackend<PointInTimeChange> openHistory(StorageFactory factory) {
        AccountAwareStorageBackend<PointInTimeChange> history = factory.create("dynamodb",
                "dynamodb-point-in-time.json", new TypeReference<Map<String, PointInTimeChange>>() {},
                WriteProfile.APPEND_HEAVY);
        factory.loadAll();
        return history;
    }

    /** The EarliestRestorableDateTime once the change at {@code lastDropped} has been dropped. */
    private static Instant secondAfter(Instant lastDropped) {
        return lastDropped.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
    }

    private long oneChangeBytes() {
        return DynamoDbItemSize.calculateItemSize(item("A"))
                + PointInTimeHistory.CHANGE_OVERHEAD_BYTES;
    }

    /** Packs nothing, so each change is an entry of the store. The items are small. */
    private DynamoDbPointInTimeRecovery cappedRecovery(StorageBackend<String, PointInTimeChange> storage,
                                                       int retainedChanges) {
        PointInTimeStore withoutPacking = new PointInTimeStore(storage, ACCOUNT,
                BlockCompression.gzip(Deflater.BEST_SPEED), Integer.MAX_VALUE);
        // Room for the items of the retained changes, and not for one change more.
        return new DynamoDbPointInTimeRecovery(withoutPacking, Duration.ofMinutes(5),
                PointInTimeHistory.CHANGE_OVERHEAD_BYTES * (retainedChanges + 1) - 1, clock);
    }

    /** Keeps the newest change stored when the first delete comes. */
    private static final class RecordingStorage extends InMemoryStorage<String, PointInTimeChange> {
        private PointInTimeChange newestSavedByFirstDelete;

        @Override
        public synchronized void delete(String key) {
            if (newestSavedByFirstDelete == null) {
                newestSavedByFirstDelete = keys().stream().map(stored -> get(stored).orElseThrow())
                        .max(Comparator.comparingLong(PointInTimeChange::getSequence)).orElse(null);
            }
            super.delete(key);
        }
    }

    private static JsonNode item(String value) {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", value);
        return item;
    }

    /** Its text is random, so that it does not pack to nothing. */
    private static JsonNode largeItem() {
        ObjectNode item = MAPPER.createObjectNode();
        item.putObject("pk").put("S", "k");
        item.putObject("v").put("S", RandomText.of(1, 400_000));
        return item;
    }
}
