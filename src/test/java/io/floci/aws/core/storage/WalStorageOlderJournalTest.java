package io.floci.aws.core.storage;

import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A journal tied to the snapshot it continues by a base file. A snapshot another build wrote, or a compaction that
 * stopped before it removed the journal, is not the one the base names, so the file's values stand and the journal is
 * set aside. A journal with no base, or with a first record the base does not name, is replayed as it always was.
 */
class WalStorageOlderJournalTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    private WalStorage<String, String> open(Path dir) {
        WalStorage<String, String> store = new WalStorage<>(dir.resolve("data.json"), dir.resolve("data.wal"),
                STRINGS, Long.MAX_VALUE);
        store.load();
        return store;
    }

    private WalStorage<String, String> open() {
        return open(directory);
    }

    /** A kill: the journal and its base stay as they are, and nothing is compacted. */
    private static void kill(WalStorage<String, String> store) {
        store.stopWorkers();
    }

    private void writeSnapshot(Map<String, String> contents) throws IOException {
        StorageJson.builder().build().writeValue(directory.resolve("data.json").toFile(), contents);
    }

    private Path staleJournal(Path dir) throws IOException {
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(file -> file.getFileName().toString().startsWith("data.wal.stale-")
                    && file.getFileName().toString().endsWith(".journal")).findFirst().orElse(null);
        }
    }

    private static Map<String, String> contents(WalStorage<String, String> store) {
        return store.keys().stream().collect(Collectors.toMap(key -> key, key -> store.get(key).orElseThrow()));
    }

    @Test
    void theLossLayoutKeepsTheFileAndAddsWhatOnlyTheJournalPut() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "base");
        writer.flush();
        writer.put("a", "journal");
        writer.put("b", "journal only");
        kill(writer);
        byte[] records = Files.readAllBytes(directory.resolve("data.wal"));

        writeSnapshot(Map.of("a", "base", "c", "older build"));

        WalStorage<String, String> reopened = open();
        try {
            assertEquals("base", reopened.get("a").orElseThrow(), "the file's value stands");
            assertEquals("older build", reopened.get("c").orElseThrow());
            assertEquals("journal only", reopened.get("b").orElseThrow(), "a put only the journal had is added");
        } finally {
            reopened.shutdown();
        }
        Path kept = staleJournal(directory);
        assertTrue(kept != null, "the journal is set aside, not deleted");
        assertArrayEquals(records, Files.readAllBytes(kept));
        assertTrue(Files.exists(kept.resolveSibling(kept.getFileName() + ".base")), "its base is set aside with it");
    }

    @Test
    void aCopiedDirectoryWithAnyTimesReplaysAsItWas() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "1");
        writer.flush();
        writer.put("b", "2");
        kill(writer);

        Path copy = Files.createDirectories(directory.resolve("copy"));
        for (String name : new String[] {"data.json", "data.wal", "data.wal.base"}) {
            Files.copy(directory.resolve(name), copy.resolve(name));
        }
        Files.setLastModifiedTime(copy.resolve("data.json"), FileTime.fromMillis(2_000_000_000_000L));
        Files.setLastModifiedTime(copy.resolve("data.wal"), FileTime.fromMillis(1_000_000_000_000L));

        WalStorage<String, String> reopened = open(copy);
        try {
            assertEquals("1", reopened.get("a").orElseThrow());
            assertEquals("2", reopened.get("b").orElseThrow(), "the journal its base names, whatever the times");
        } finally {
            reopened.shutdown();
        }
        assertTrue(staleJournal(copy) == null);
    }

    /**
     * A compaction that wrote the snapshot and stopped before it removed the journal. The contents must be those a
     * replay of the journal gives: a key put and then deleted in the journal is not brought back.
     */
    @Test
    void aStoppedCompactionGivesTheSameContentsAsTheReplay() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "1");
        writer.put("k", "value");
        writer.delete("k");
        writer.put("a", "2");
        kill(writer);
        byte[] records = Files.readAllBytes(directory.resolve("data.wal"));
        byte[] base = Files.readAllBytes(directory.resolve("data.wal.base"));

        Path control = Files.createDirectories(directory.resolve("control"));
        Files.write(control.resolve("data.wal"), records);
        Files.write(control.resolve("data.wal.base"), base);
        WalStorage<String, String> replayed = open(control);
        try {
            assertEquals(Map.of("a", "2"), contents(replayed), "the replay of the journal");
        } finally {
            replayed.shutdown();
        }

        WalStorage<String, String> stopping = open();
        stopping.flush();
        kill(stopping);
        Files.write(directory.resolve("data.wal"), records);
        Files.write(directory.resolve("data.wal.base"), base);

        WalStorage<String, String> stopped = open();
        try {
            assertEquals(Map.of("a", "2"), contents(stopped), "the snapshot the compaction wrote");
            assertTrue(stopped.get("k").isEmpty(), "a deleted key is not brought back");
        } finally {
            stopped.shutdown();
        }
        assertTrue(staleJournal(directory) != null, "the journal the compaction left is set aside");
    }

    @Test
    void aJournalWithoutABaseIsReplayedAsBefore() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "1");
        writer.put("b", "2");
        kill(writer);
        Files.delete(directory.resolve("data.wal.base"));
        writeSnapshot(Map.of("a", "file"));

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Map.of("a", "1", "b", "2"), contents(reopened));
        } finally {
            reopened.shutdown();
        }
        assertTrue(staleJournal(directory) == null, "a journal with no base is never set aside");
    }

    @Test
    void aJournalWhoseFirstRecordTheBaseDoesNotNameIsReplayedAsBefore() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "journal");
        kill(writer);
        byte[] base = Files.readAllBytes(directory.resolve("data.wal.base"));

        Path other = Files.createDirectories(directory.resolve("other"));
        WalStorage<String, String> second = open(other);
        second.put("b", "2");
        kill(second);
        Files.copy(other.resolve("data.wal"), directory.resolve("data.wal"), StandardCopyOption.REPLACE_EXISTING);
        Files.write(directory.resolve("data.wal.base"), base);
        writeSnapshot(Map.of("a", "file"));

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Map.of("a", "file", "b", "2"), contents(reopened), "the journal is replayed over the file");
        } finally {
            reopened.shutdown();
        }
        assertTrue(staleJournal(directory) == null);
    }

    @Test
    void aJournalWithNoSnapshotIsReplayed() {
        WalStorage<String, String> writer = open();
        writer.put("a", "1");
        kill(writer);

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Map.of("a", "1"), contents(reopened));
        } finally {
            reopened.shutdown();
        }
    }

    @Test
    void aReadReportsTheMergeAndLeavesEverythingAsItIs() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "base");
        writer.flush();
        writer.put("b", "journal only");
        kill(writer);
        writeSnapshot(Map.of("a", "older build"));
        byte[] records = Files.readAllBytes(directory.resolve("data.wal"));
        byte[] base = Files.readAllBytes(directory.resolve("data.wal.base"));
        byte[] file = Files.readAllBytes(directory.resolve("data.json"));

        assertEquals(Map.of("a", "older build", "b", "journal only"),
                WalStorage.readContents(directory.resolve("data.json"), directory.resolve("data.wal"), STRINGS));
        assertArrayEquals(records, Files.readAllBytes(directory.resolve("data.wal")));
        assertArrayEquals(base, Files.readAllBytes(directory.resolve("data.wal.base")));
        assertArrayEquals(file, Files.readAllBytes(directory.resolve("data.json")));
        assertTrue(staleJournal(directory) == null, "a read sets nothing aside");
    }

    /** A base the directory cannot take does not fail the append: the journal goes on without one and replays. */
    @Test
    void aBaseThatCannotBeWrittenDoesNotFailTheWrite() throws IOException {
        Path blocked = Files.createDirectories(directory.resolve("data.wal.base"));
        Files.writeString(blocked.resolve("in-the-way"), "x");

        WalStorage<String, String> writer = open();
        writer.put("a", "1");
        kill(writer);

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Map.of("a", "1"), contents(reopened));
        } finally {
            reopened.shutdown();
        }
    }

    /**
     * A compaction whose journal cannot be removed and whose base cannot be rewritten. The base is removed, so a change the
     * journal takes afterwards is replayed over the snapshot the compaction wrote, and does not yield to it.
     */
    @Test
    void aStuckCompactionRemovesItsBaseSoALaterChangeIsReplayed() throws IOException {
        WalStorage<String, String> first = open();
        first.put("a", "0");
        first.flush();
        first.shutdown();

        StuckWal writer = new StuckWal(directory);
        writer.load();
        writer.put("a", "1");
        writer.put("b", "2");
        writer.setStuck(true);
        writer.flush();
        assertFalse(Files.exists(directory.resolve("data.wal.base")), "the base that names the old snapshot is removed");
        writer.setStuck(false);
        writer.put("a", "9");
        kill(writer);

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Map.of("a", "9", "b", "2"), contents(reopened));
        } finally {
            reopened.shutdown();
        }
        assertTrue(staleJournal(directory) == null, "the journal is replayed, not set aside");
    }

    /** A store whose journal removal and base rewrite fail while it is stuck, as a full disk or a locked file does. */
    private static final class StuckWal extends WalStorage<String, String> {
        private boolean stuck;

        StuckWal(Path dir) {
            super(dir.resolve("data.json"), dir.resolve("data.wal"), STRINGS, Long.MAX_VALUE);
        }

        void setStuck(boolean stuck) {
            this.stuck = stuck;
        }

        @Override
        void deleteJournal() throws IOException {
            if (stuck) {
                throw new IOException("the journal cannot be removed");
            }
            super.deleteJournal();
        }

        @Override
        void putBase(String text) throws IOException {
            if (stuck) {
                throw new IOException("the base cannot be written");
            }
            super.putBase(text);
        }
    }

    @Test
    void whatIsWrittenAfterASetAsideSurvivesTheNextStart() throws IOException {
        WalStorage<String, String> writer = open();
        writer.put("a", "journal");
        kill(writer);
        writeSnapshot(Map.of("a", "older build"));

        WalStorage<String, String> afterMerge = open();
        afterMerge.put("c", "after the merge");
        kill(afterMerge);

        WalStorage<String, String> reopened = open();
        try {
            assertEquals(Optional.of("older build"), reopened.get("a"));
            assertEquals(Optional.of("after the merge"), reopened.get("c"));
        } finally {
            reopened.shutdown();
        }
    }
}
