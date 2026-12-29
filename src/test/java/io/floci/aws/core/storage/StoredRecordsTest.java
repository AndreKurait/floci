package io.floci.aws.core.storage;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.testing.StorageFactories;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A store opens with the records of a later version, but for a record with a member that must be known. */
class StoredRecordsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String MARKED = StoredRecords.MUST_BE_KNOWN + "denied";
    private static final TypeReference<Map<String, JsonNode>> ANY = new TypeReference<>() {};
    private static final TypeReference<Map<String, Map<String, JsonNode>>> ANY_ENTRIES = new TypeReference<>() {};
    private static final TypeReference<Map<String, Item>> ITEMS = new TypeReference<>() {};
    private static final TypeReference<Map<String, Map<String, Item>>> ITEM_ENTRIES = new TypeReference<>() {};

    record Part(String id) {}

    record Item(String name, List<Part> parts) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PassingItem(String name) {}

    static class BeanItem {
        public String name;
    }

    record MarkedItem(String name, @JsonProperty(MARKED) Boolean denied) {}

    @TempDir
    Path directory;

    static Stream<Arguments> stores() {
        return Stream.of(
                Arguments.of("persistent", WriteProfile.DEFAULT),
                Arguments.of("persistent", WriteProfile.APPEND_HEAVY),
                Arguments.of("hybrid", WriteProfile.DEFAULT),
                Arguments.of("wal", WriteProfile.DEFAULT));
    }

    @ParameterizedTest
    @MethodSource("stores")
    void aStoreIsReadPastTheMembersOfALaterVersion(String mode, WriteProfile profile) throws IOException {
        write(mode, factory -> factory.create("svc", "svc.json", ANY, profile), later("first"), later("second"));

        List<String> log = LogCapture.formattedFromThisThread(StoredRecords.class, () -> read(mode, factory -> {
            StorageBackend<String, Item> store = factory.create("svc", "svc.json", ITEMS, profile);
            assertEquals(Optional.of(item("first")), store.get("first"));
            assertEquals(Optional.of(item("second")), store.get("second"));
        }));

        assertNamedOncePerFile(log);
    }

    @ParameterizedTest
    @ValueSource(strings = {"persistent", "hybrid", "wal"})
    void aStoreOfAFolderIsReadPastTheMembersOfALaterVersion(String mode) throws IOException {
        StorageFactory later = StorageFactories.open(directory, mode, ACCOUNT);
        AccountAwareStorageBackend<Map<String, JsonNode>> written =
                later.createPartitioned("svc", "svc.json", ANY_ENTRIES, JsonNode.class, 1);
        written.putEntry("table", "first", later("first"));
        written.flush();
        written.putEntry("table", "second", later("second"));
        written.put("whole", Map.of("third", later("third")));
        if ("hybrid".equals(mode)) {
            written.flush();
        }
        later.releaseDataDirectory();

        List<String> log = LogCapture.formattedFromThisThread(StoredRecords.class, () -> read(mode, factory -> {
            StorageBackend<String, Map<String, Item>> store =
                    factory.createPartitioned("svc", "svc.json", ITEM_ENTRIES, Item.class, 1);
            assertEquals(Map.of("first", item("first"), "second", item("second")), store.get("table").orElseThrow());
            assertEquals(Map.of("third", item("third")), store.get("whole").orElseThrow());
        }));

        assertNamedOncePerFile(log);
    }

    @ParameterizedTest
    @CsvSource({"persistent, DEFAULT", "persistent, APPEND_HEAVY", "wal, DEFAULT"})
    void aStoreThatIsTakenApartByRegionIsReadPastThem(String mode, WriteProfile profile) throws IOException {
        write(mode, factory -> factory.create("svc", "svc.json", ANY, profile), later("eu-west-1/first"));

        read(mode, factory -> assertEquals(Optional.of(item("eu-west-1/first")),
                new RegionScopedStorage<>(factory, RegionalStores.resolver("eu-west-1"), "svc", "svc.json", ITEMS, profile)
                        .get("first")));
    }

    static Stream<Arguments> storesAndTypes() {
        return stores().flatMap(store -> Stream.of(ITEMS, new TypeReference<Map<String, PassingItem>>() {},
                        new TypeReference<Map<String, BeanItem>>() {})
                .map(type -> Arguments.of(store.get()[0], store.get()[1], type)));
    }

    @ParameterizedTest
    @MethodSource("storesAndTypes")
    void aStoreWithAMemberThatMustBeKnownStaysAsItIs(String mode, WriteProfile profile,
                                                     TypeReference<Map<String, Object>> type) throws IOException {
        write(mode, factory -> factory.create("svc", "svc.json", ANY, profile), named("first"),
                named("second").put(MARKED, true));
        Map<String, String> files = files();

        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        StorageException refused = assertThrows(StorageException.class,
                () -> factory.create("svc", "svc.json", type, profile));
        factory.shutdownAll();

        assertTrue(refused.getMessage().contains(MARKED), refused::getMessage);
        assertEquals(files, files());
    }

    @Test
    void aMemberThatMustBeKnownIsReadByAClassThatHasIt() throws IOException {
        write("wal", factory -> factory.create("svc", "svc.json", ANY), named("first").put(MARKED, true), named("second"));

        read("wal", factory -> {
            StorageBackend<String, MarkedItem> store =
                    factory.create("svc", "svc.json", new TypeReference<Map<String, MarkedItem>>() {});
            assertEquals(Optional.of(new MarkedItem("first", true)), store.get("first"));
            assertEquals(Optional.of(new MarkedItem("second", null)), store.get("second"));
        });
    }

    @Test
    void aClassThatIgnoresUnknownMembersIsReadWithoutAWarning() throws IOException {
        write("persistent", factory -> factory.create("svc", "svc.json", ANY), later("first"));

        assertEquals(List.of(), LogCapture.formattedFromThisThread(StoredRecords.class, () -> read("persistent",
                factory -> assertEquals(Optional.of(new PassingItem("first")),
                        factory.create("svc", "svc.json", new TypeReference<Map<String, PassingItem>>() {}).get("first")))));
    }

    /** Stores the records under their names, the first in the store's JSON file and the others behind it. */
    private void write(String mode, Function<StorageFactory, StorageBackend<String, JsonNode>> opener,
                       ObjectNode... records) {
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        StorageBackend<String, JsonNode> store = opener.apply(factory);
        for (ObjectNode record : records) {
            store.put(record.path("name").asString(), record);
            if (record == records[0] || "hybrid".equals(mode)) {
                store.flush();
            }
        }
        factory.releaseDataDirectory();
    }

    private void read(String mode, Consumer<StorageFactory> action) {
        StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            action.accept(factory);
        } finally {
            factory.shutdownAll();
        }
    }

    private static ObjectNode named(String name) {
        return JsonNodeFactory.instance.objectNode().put("name", name);
    }

    private static ObjectNode later(String name) {
        ObjectNode record = named(name);
        record.putObject("since").putArray("versions").add("a");
        record.putArray("parts").addObject().put("size", 1).put("id", "p");
        return record;
    }

    private static Item item(String name) {
        return new Item(name, List.of(new Part("p")));
    }

    private void assertNamedOncePerFile(List<String> log) {
        assertEquals(log.size(), new HashSet<>(log).size(), log::toString);
        for (String member : List.of("since of " + Item.class.getName(), "size of " + Part.class.getName())) {
            assertTrue(log.stream().anyMatch(line -> line.startsWith(directory.toString())
                    && line.contains(" holds the member " + member + ", ")), log::toString);
        }
    }

    private Map<String, String> files() throws IOException {
        Map<String, String> contents = new TreeMap<>();
        try (Stream<Path> files = Files.walk(directory)) {
            for (Path file : files.filter(Files::isRegularFile).toList()) {
                contents.put(directory.relativize(file).toString(), Files.readString(file, StandardCharsets.ISO_8859_1));
            }
        }
        return contents;
    }
}
