package io.floci.aws.core.storage;

import io.floci.aws.testing.FileSystemAssumptions;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.StorageJson;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * A journal with a record the store cannot read may have good ones behind it: the load fails and the journal stays.
 * Only what a crash leaves at the end is cut off: a record that ends early or is zero from some byte on.
 */
class WalStorageUnreadableRecordTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> ANYTHING = new TypeReference<>() {};
    /** Whole, but its value is an object where the store holds strings. */
    private static final byte[] OTHER_TYPE = put("bad", Map.of("a", 1));
    private static final byte[] CBOR_NULL = {(byte) 0xF6};

    @TempDir
    Path directory;

    private final List<WalStorage<?, ?>> opened = new ArrayList<>();

    @AfterEach
    void stop() {
        opened.forEach(WalStorage::stopWorkers);
    }

    static Stream<Arguments> unreadable() {
        byte[] nullInAMap = {(byte) 0xA1, 0x61, 'k', (byte) 0xF6};
        byte[] nullInAList = {(byte) 0x81, (byte) 0xF6};
        return Stream.of(
                arguments("a value of another type", OTHER_TYPE),
                arguments("bytes that are no CBOR", record(WalStorage.OP_PUT, cbor("bad"), new byte[] {(byte) 0xFF})),
                arguments("a put of a null", record(WalStorage.OP_PUT, cbor("bad"), CBOR_NULL)),
                arguments("a put under a null", record(WalStorage.OP_PUT, CBOR_NULL, cbor("bad"))),
                arguments("a deletion of a null", record(WalStorage.OP_DELETE, CBOR_NULL)),
                arguments("a batch with a null", record(WalStorage.OP_BATCH, nullInAMap)),
                arguments("a deletion batch with a null", record(WalStorage.OP_DELETE_BATCH, nullInAList)),
                arguments("a mixed batch that is too short", record(WalStorage.OP_MIXED_BATCH, new byte[3])),
                arguments("a mixed batch with a wrong length", record(WalStorage.OP_MIXED_BATCH, new byte[12])),
                arguments("an unknown op byte", record((byte) 0x7F, cbor("bad"))),
                arguments("an unknown op byte with a length beyond the end", new byte[] {0x7F, 0x7F, 0, 0, 0}),
                arguments("zero bytes that do not reach the end", new byte[9]),
                arguments("a negative length", new byte[] {WalStorage.OP_PUT, (byte) 0x80, 0, 0, 0}));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unreadable")
    void aRecordBetweenTwoGoodOnesFailsTheLoadAndTheJournalStays(String what, byte[] unreadable) throws IOException {
        byte[] first = put("first", "1");
        byte[] journal = join(first, unreadable, put("behind", "2"));
        Files.write(wal(), journal);
        WalStorage<String, String> store = create(STRINGS);

        StorageException refused = assertThrows(StorageException.class, store::load);

        for (String part : List.of("the store data.json", "offset " + first.length + " of its journal " + wal(),
                "newer version", "move the journal away")) {
            assertTrue(refused.getMessage().contains(part), refused::getMessage);
        }
        assertThrows(StorageException.class, store::load, "a second start fails too");
        store.shutdown();
        assertThrows(StorageException.class,
                () -> WalStorage.readContents(directory.resolve("data.json"), wal(), STRINGS));
        assertArrayEquals(journal, Files.readAllBytes(wal()));
        assertEquals(List.of("data.wal"), files(), "no snapshot is written without the records");
    }

    @Test
    void aWholeLastRecordThatCannotBeReadFailsTheLoadToo() throws IOException {
        assertRefused(join(put("first", "1"), OTHER_TYPE));
    }

    @Test
    void aTornTailThatCannotBeCutFailsTheLoad() throws IOException {
        byte[] journal = join(put("first", "1"), new byte[] {WalStorage.OP_PUT, 0});
        Files.write(wal(), journal);
        FileSystemAssumptions.assumePosixPermissions(wal());
        Files.setPosixFilePermissions(wal(), PosixFilePermissions.fromString("r--------"));
        assumeFalse(Files.isWritable(wal()), "the journal stays writable for this user");

        UncheckedIOException failed = assertThrows(UncheckedIOException.class, create(STRINGS)::load);

        assertTrue(failed.getMessage().contains("Failed to cut"), failed::getMessage);
        assertArrayEquals(journal, Files.readAllBytes(wal()));
    }

    @Test
    void aRefusedJournalIsReadByABuildThatKnowsTheRecord() throws IOException {
        Files.write(wal(), join(put("first", "1"), OTHER_TYPE, put("behind", "2")));
        assertThrows(StorageException.class, create(STRINGS)::load);

        assertEquals(Map.of("first", "1", "bad", Map.of("a", 1), "behind", "2"), contents(open(ANYTHING)));
    }

    @Test
    void withoutTheRefusedJournalTheStoreHoldsItsSnapshot() throws IOException {
        WalStorage<String, String> writer = open(STRINGS);
        writer.put("a", "1");
        writer.flush();
        writer.put("b", "2");
        writer.stopWorkers();
        Files.write(wal(), OTHER_TYPE, StandardOpenOption.APPEND);
        assertThrows(StorageException.class, create(STRINGS)::load);

        Files.move(wal(), directory.resolve("moved-away"));

        assertEquals(Map.of("a", "1"), contents(open(STRINGS)));
    }

    @Test
    void aLastRecordThatEndsEarlyIsCut() throws IOException {
        byte[] first = put("first", "1");
        byte[] torn = put("torn", "2");
        for (int length = 1; length < torn.length; length++) {
            byte[] tail = Arrays.copyOf(torn, length);
            Files.write(wal(), join(first, tail));

            WalStorage<String, String> store = open(STRINGS);

            assertEquals(Map.of("first", "1"), contents(store));
            assertArrayEquals(first, Files.readAllBytes(wal()), () -> "after " + Arrays.toString(tail));
            store.stopWorkers();
        }
    }

    static Stream<Arguments> lastRecords() {
        Map<String, Object> model = new LinkedHashMap<>();
        for (int field = 0; field < 30; field++) {
            model.put("field" + field, "value" + field);
        }
        byte[] batch = cbor(Map.of("last", model));
        byte[] keys = cbor(List.of("one", "two"));
        TypeReference<Map<String, Map<String, Object>>> models = new TypeReference<>() {};
        TypeReference<Map<String, JsonNode>> trees = new TypeReference<>() {};
        Map<String, Object> first = Map.of("n", "1");
        return Stream.of(
                arguments("a put", models, first, put("last", model)),
                arguments("a delete", models, first, record(WalStorage.OP_DELETE, cbor("last"))),
                arguments("a batch", models, first, record(WalStorage.OP_BATCH, batch)),
                arguments("a deletion batch", models, first, record(WalStorage.OP_DELETE_BATCH, keys)),
                arguments("a mixed batch", models, first, record(WalStorage.OP_MIXED_BATCH,
                        join(frame(batch), frame(keys)))),
                arguments("a put of a tree", trees, first, put("last", model)),
                arguments("a put of a string", STRINGS, "1", put("last", "a value of some length")));
    }

    /** A power failure: the file has its new size, but its last blocks were not written and read as zero. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("lastRecords")
    <V> void aLastRecordThatIsZeroFromSomeByteOnDoesNotKeepTheStoreFromLoading(String what,
            TypeReference<Map<String, V>> type, Object value, byte[] last) throws IOException {
        byte[] first = put("first", value);
        for (int unwrittenBlocks : new int[] {0, 8192}) {
            for (int zeroFrom = 0; zeroFrom < last.length; zeroFrom++) {
                byte[] tail = Arrays.copyOf(Arrays.copyOf(last, zeroFrom), last.length + unwrittenBlocks);
                Files.write(wal(), join(first, tail));

                WalStorage<String, V> store = open(type);

                List<String> keys = store.keys().stream().sorted().toList();
                assertEquals("first", keys.getFirst(), "zero from byte " + zeroFrom);
                store.put("later", store.get("first").orElseThrow());
                store.stopWorkers();
                WalStorage<String, V> next = open(type);
                assertTrue(next.get("later").isPresent(), "zero from byte " + zeroFrom);
                next.shutdown();
                WalStorage<String, V> compacted = open(type);
                assertEquals(next.keys(), compacted.keys(), "zero from byte " + zeroFrom);
                compacted.shutdown();
                Files.delete(directory.resolve("data.json"));
            }
        }
    }

    @Test
    void aRecordWithZeroBytesInItIsRefusedWhenAnythingFollows() throws IOException {
        byte[] zeroInside = OTHER_TYPE.clone();
        Arrays.fill(zeroInside, zeroInside.length - 3, zeroInside.length, (byte) 0);
        assertRefused(join(put("first", "1"), zeroInside, put("behind", "2")));
    }

    @Test
    void aWholeRecordThatCannotBeReadIsRefusedInFrontOfUnwrittenBlocks() throws IOException {
        assertRefused(join(put("first", "1"), OTHER_TYPE, new byte[4096]));
    }

    private void assertRefused(byte[] journal) throws IOException {
        Files.write(wal(), journal);

        assertThrows(StorageException.class, create(STRINGS)::load);

        assertArrayEquals(journal, Files.readAllBytes(wal()));
    }

    @Test
    void aReadLeavesATornTailWhereItIs() throws IOException {
        byte[] journal = join(put("first", "1"), new byte[] {WalStorage.OP_PUT, 0});
        Files.write(wal(), journal);

        assertEquals(Map.of("first", "1"), WalStorage.readContents(directory.resolve("data.json"), wal(), STRINGS));

        assertArrayEquals(journal, Files.readAllBytes(wal()));
    }

    /** Its values yield to the snapshot's, but what only the journal holds is added, so none of it may be missed. */
    @Test
    void aJournalWhoseSnapshotWasReplacedIsRefusedToo() throws IOException {
        WalStorage<String, String> writer = open(STRINGS);
        writer.put("a", "1");
        writer.flush();
        writer.put("b", "2");
        writer.stopWorkers();
        Files.write(wal(), join(OTHER_TYPE, put("behind", "3")), StandardOpenOption.APPEND);
        byte[] journal = Files.readAllBytes(wal());
        String replacement = "{\"a\":\"another build\"}";
        Files.writeString(directory.resolve("data.json"), replacement);

        assertThrows(StorageException.class, create(STRINGS)::load);

        assertArrayEquals(journal, Files.readAllBytes(wal()));
        assertEquals(replacement, Files.readString(directory.resolve("data.json")));
        assertEquals(List.of("data.json", "data.wal", "data.wal.base"), files());
    }

    private Path wal() {
        return directory.resolve("data.wal");
    }

    private <V> WalStorage<String, V> create(TypeReference<Map<String, V>> type) {
        WalStorage<String, V> store = new WalStorage<>(directory.resolve("data.json"), wal(), type, Long.MAX_VALUE);
        opened.add(store);
        return store;
    }

    private <V> WalStorage<String, V> open(TypeReference<Map<String, V>> type) {
        WalStorage<String, V> store = create(type);
        store.load();
        return store;
    }

    private static <V> Map<String, V> contents(WalStorage<String, V> store) {
        return store.keys().stream().collect(Collectors.toMap(key -> key, key -> store.get(key).orElseThrow()));
    }

    private List<String> files() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.map(file -> file.getFileName().toString()).sorted().toList();
        }
    }

    private static byte[] put(String key, Object value) {
        return record(WalStorage.OP_PUT, cbor(key), cbor(value));
    }

    private static byte[] cbor(Object value) {
        return StorageJson.cborMapper().writeValueAsBytes(value);
    }

    private static byte[] record(byte op, byte[]... frames) {
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.write(op);
        for (byte[] frame : frames) {
            record.writeBytes(frame(frame));
        }
        return record.toByteArray();
    }

    private static byte[] frame(byte[] bytes) {
        return join(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array(), bytes);
    }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        for (byte[] part : parts) {
            all.writeBytes(part);
        }
        return all.toByteArray();
    }
}
