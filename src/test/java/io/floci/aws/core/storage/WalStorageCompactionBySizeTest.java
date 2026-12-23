package io.floci.aws.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A WAL that is long for its store is compacted without waiting for the interval, which never comes here. */
class WalStorageCompactionBySizeTest {

    private static final int FLOOR = 8 * 1024;
    private static final TypeReference<Map<String, Entry>> ENTRIES = new TypeReference<>() {};
    private static final Runnable NOTHING = () -> {};

    /** Runs when a compaction writes an entry to the snapshot. */
    private static volatile Runnable onCompaction = NOTHING;

    @TempDir
    Path directory;

    private WalStorage<String, Entry> store;

    /** An entry of about a KiB. */
    static final class Entry {
        private int number;

        Entry() {
        }

        Entry(int number) {
            this.number = number;
        }

        public int getNumber() {
            if (Thread.currentThread().getName().equals("wal-storage-compaction")) {
                onCompaction.run();
            }
            return number;
        }

        public void setNumber(int number) {
            this.number = number;
        }

        public String getText() {
            return "x".repeat(1024);
        }

        public void setText(String text) {
            // Always the same.
        }
    }

    @BeforeEach
    void open() {
        store = open(directory);
    }

    @AfterEach
    void close() {
        onCompaction = NOTHING;
        store.shutdown();
    }

    @Test
    void entriesWrittenOverAndOverDoNotKeepTheWalGrowing() {
        for (int i = 0; i < 1000; i++) {
            store.put("entry" + i % 3, new Entry(i));
        }

        assertWalIsShort();
        assertEquals(Map.of("entry0", 999, "entry1", 997, "entry2", 998), stored(directory));
    }

    @Test
    void aDurableBatchCountsToo() {
        for (int i = 0; i < 20; i++) {
            store.putAllDurably(Map.of("entry", new Entry(i)));
        }

        assertWalIsShort();
        assertEquals(Map.of("entry", 19), stored(directory));
    }

    @Test
    void aWalOverTheFloorIsNotLongForALargeStore() throws IOException {
        Path large = directory.resolve("large");
        WalStorage<String, Entry> first = new WalStorage<>(snapshot(large), wal(large), ENTRIES, Long.MAX_VALUE);
        first.load();
        for (int i = 0; i < 100; i++) {
            first.put("entry" + i, new Entry(i));
        }
        first.shutdown();
        AtomicInteger written = new AtomicInteger();
        onCompaction = written::incrementAndGet;

        WalStorage<String, Entry> next = open(large);
        for (int i = 0; i < 100; i++) {
            next.put("entry", new Entry(i));
        }

        assertTrue(Files.size(wal(large)) > FLOOR);
        next.stopWorkers();
        assertEquals(0, written.get());
    }

    @Test
    void aWriteDuringACompactionIsKeptAndSoIsEverythingWhenFlociIsKilledInIt() throws Exception {
        CountDownLatch compacting = new CountDownLatch(1);
        CountDownLatch go = new CountDownLatch(1);
        onCompaction = () -> {
            compacting.countDown();
            waitFor(go);
        };
        int last = writeUntil(compacting);
        CompletableFuture<Void> meanwhile = CompletableFuture.runAsync(() -> store.put("meanwhile", new Entry(1)));
        Path killed = copy("killed");
        Path oldWal = Files.copy(wal(directory), directory.resolve("old.wal"));

        assertEquals(Map.of("entry", last), stored(killed));

        go.countDown();
        meanwhile.get(10, TimeUnit.SECONDS);
        assertEquals(Map.of("entry", last, "meanwhile", 1), stored(copy("after")));

        // The snapshot is new and the WAL is not gone yet.
        Path between = Files.createDirectory(directory.resolve("between"));
        Files.copy(snapshot(directory), snapshot(between));
        Files.copy(oldWal, wal(between));
        assertEquals(Map.of("entry", last), stored(between));
    }

    @Test
    void aCompactionThatFailsIsNotTriedAgainByEveryWrite() throws IOException {
        AtomicInteger tries = new AtomicInteger();
        onCompaction = () -> {
            tries.incrementAndGet();
            throw new UncheckedIOException(new IOException("no space left"));
        };
        for (int i = 0; i < 20; i++) {
            store.put("entry", new Entry(i));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> tries.get() == 1);
        for (int i = 20; i < 40; i++) {
            store.put("entry", new Entry(i));
        }

        assertEquals(Map.of("entry", 39), stored(copy("failed")));
        assertFalse(Files.exists(snapshot(directory)));

        onCompaction = NOTHING;
        store.flush();
        assertEquals(1, tries.get());
        assertEquals(0, Files.size(wal(directory)));
        for (int i = 40; i < 60; i++) {
            store.put("entry", new Entry(i));
        }
        assertWalIsShort();
        assertEquals(Map.of("entry", 59), stored(directory));
    }

    /** Stops the store as a kill would leave it: a compaction that was asked for ends first, and none is added. */
    private void assertWalIsShort() {
        assertTrue(store.stopWorkers());
        long snapshotBytes = snapshot(directory).toFile().length();
        long walBytes = wal(directory).toFile().length();
        assertTrue(snapshotBytes > 0);
        assertTrue(walBytes <= Math.max(FLOOR, WalStorage.COMPACTION_SNAPSHOTS * snapshotBytes),
                walBytes + " bytes logged for a snapshot of " + snapshotBytes);
    }

    private static WalStorage<String, Entry> open(Path directory) {
        WalStorage<String, Entry> store = new WalStorage<>(snapshot(directory), wal(directory), ENTRIES,
                Long.MAX_VALUE, channel -> channel.force(true), FLOOR);
        store.load();
        return store;
    }

    /** Writes one entry over and over until the compaction runs, and returns the last number written. */
    private int writeUntil(CountDownLatch compacting) throws IOException {
        int number = 0;
        while (Files.size(wal(directory)) <= FLOOR) {
            store.put("entry", new Entry(++number));
        }
        waitFor(compacting);
        return number;
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path copy(String name) throws IOException {
        Path copy = Files.createDirectory(directory.resolve(name));
        if (Files.exists(snapshot(directory))) {
            Files.copy(snapshot(directory), snapshot(copy));
        }
        Files.copy(wal(directory), wal(copy));
        return copy;
    }

    private static Map<String, Integer> stored(Path from) {
        Map<String, Integer> numbers = new TreeMap<>();
        WalStorage.readContents(snapshot(from), wal(from), ENTRIES)
                .forEach((key, entry) -> numbers.put(key, entry.getNumber()));
        return numbers;
    }

    private static Path snapshot(Path directory) {
        return directory.resolve("store.json");
    }

    private static Path wal(Path directory) {
        return directory.resolve("store.wal");
    }
}
