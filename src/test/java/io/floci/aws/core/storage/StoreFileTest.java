package io.floci.aws.core.storage;

import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/** A store whose JSON file cannot be read is not opened, and none of its files change. */
class StoreFileTest {

    private static final String ACCOUNT = "000000000000";
    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};
    private static final TypeReference<Map<String, Map<String, String>>> MAPS = new TypeReference<>() {};
    private static final List<String> UNREADABLE = List.of("{broken", "", "\0\0\0\0", "null", "[]", "{\"k\":null}",
            "{\"k\":{\"another\":\"type\"}}");

    @TempDir
    Path directory;

    interface Opener {
        StorageBackend<String, ?> open(StorageFactory factory);
    }

    static Stream<Arguments> stores() {
        Opener plain = factory -> factory.create("svc", "svc.json", STRINGS);
        Opener appended = factory -> factory.create("svc", "svc.json", STRINGS, WriteProfile.APPEND_HEAVY);
        Opener global = factory -> factory.createGlobal("svc", "svc.json", STRINGS);
        return Stream.of(
                arguments("persistent", "svc.json", plain),
                arguments("persistent", "svc.json", appended),
                arguments("persistent", "svc.json", global),
                arguments("hybrid", "svc.json", plain),
                arguments("hybrid", "svc.json", global),
                arguments("wal", "svc-snapshot.json", plain),
                arguments("wal", "svc-snapshot.json", global));
    }

    @ParameterizedTest(name = "{0} {1} [{index}]")
    @MethodSource("stores")
    void anUnreadableFileFailsTheStoreAndStays(String mode, String file, Opener opener) throws IOException {
        for (String unreadable : UNREADABLE) {
            Files.writeString(directory.resolve(file), unreadable);
            StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
            try {
                AccountAwareStorageBackend<String> other = factory.create("svc", "other.json", STRINGS);
                other.put("k", "kept");
                for (int attempt = 0; attempt < 2; attempt++) {
                    StorageException refused = assertThrows(StorageException.class, () -> opener.open(factory),
                            unreadable);
                    assertTrue(refused.getMessage().contains(directory.resolve(file).toString()), refused::getMessage);
                }
                other.put("later", "kept");
            } finally {
                factory.shutdownAll();
            }

            assertEquals(unreadable, Files.readString(directory.resolve(file)));
            assertNothingSetAside();
        }

        Files.delete(directory.resolve(file));
        StorageFactory without = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            assertTrue(opener.open(without).keys().isEmpty());
            assertEquals(Optional.of("kept"), without.create("svc", "other.json", STRINGS).get("later"));
        } finally {
            without.shutdownAll();
        }
    }

    @ParameterizedTest(name = "{0} {1} [{index}]")
    @MethodSource("stores")
    void aJournalBesideAnUnreadableFileStaysToo(String mode, String file, Opener opener) throws IOException {
        StorageFactory first = StorageFactories.open(directory, mode, ACCOUNT);
        StorageBackend<String, String> store = strings(opener, first);
        store.put("folded", "1");
        store.flush();
        store.put("journaled", "2");
        first.releaseDataDirectory();
        byte[] good = Files.readAllBytes(directory.resolve(file));
        Path journal = directory.resolve("svc.wal");
        byte[] journaled = Files.exists(journal) ? Files.readAllBytes(journal) : null;
        Files.write(directory.resolve(file), Arrays.copyOf(good, good.length / 2));

        StorageFactory refusing = StorageFactories.open(directory, mode, ACCOUNT);
        assertThrows(StorageException.class, () -> opener.open(refusing));
        refusing.shutdownAll();

        if (journaled != null) {
            assertArrayEquals(journaled, Files.readAllBytes(journal));
        }
        Files.write(directory.resolve(file), good);
        StorageFactory repaired = StorageFactories.open(directory, mode, ACCOUNT);
        try {
            StorageBackend<String, String> reopened = strings(opener, repaired);
            assertEquals(Optional.of("1"), reopened.get("folded"));
            assertEquals("hybrid".equals(mode) ? Optional.empty() : Optional.of("2"), reopened.get("journaled"));
        } finally {
            repaired.shutdownAll();
        }
    }

    @Test
    void anUnreadableRecordOfPurgedAccountsFailsEveryStore() throws IOException {
        StorageFactory first = StorageFactories.open(directory, "persistent", ACCOUNT);
        first.create("svc", "svc.json", STRINGS).put("k", "v");
        first.purgeAccount("111111111111");
        first.shutdownAll();
        List<Path> records;
        try (Stream<Path> files = Files.list(directory)) {
            records = files.filter(file -> file.getFileName().toString().contains("purged")).toList();
        }
        assertEquals(1, records.size());
        Files.writeString(records.getFirst(), "{broken");

        StorageFactory restarted = StorageFactories.open(directory, "persistent", ACCOUNT);
        assertThrows(StorageException.class, () -> restarted.create("svc", "svc.json", STRINGS));
        restarted.shutdownAll();

        assertEquals("{broken", Files.readString(records.getFirst()));
        assertNothingSetAside();
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("singleFiles")
    void anUnreadableSingleFileIsNotMigratedIntoAPartitionedStore(String mode, String file) throws IOException {
        for (String unreadable : List.of("{broken", "", "null", "{\"k\":null}")) {
            Files.writeString(directory.resolve(file), unreadable);

            StorageFactory factory = StorageFactories.open(directory, mode, ACCOUNT);
            assertThrows(StorageException.class,
                    () -> factory.createPartitioned("svc", "svc.json", MAPS, String.class, 1), unreadable);
            factory.shutdownAll();

            assertEquals(unreadable, Files.readString(directory.resolve(file)));
            assertNothingSetAside();
        }
    }

    static Stream<Arguments> singleFiles() {
        return Stream.of("persistent", "hybrid", "wal")
                .flatMap(mode -> Stream.of(arguments(mode, "svc.json"), arguments(mode, "svc-snapshot.json")));
    }

    @Test
    void aVersionedJournalBesideAnUnreadableFileIsNotMigrated() throws IOException {
        Path snapshot = directory.resolve("svc-snapshot.json");
        Path journal = directory.resolve("svc.wal");
        io.floci.core.storage.WalStorage<String, String> core =
                new io.floci.core.storage.WalStorage<>(snapshot, journal, STRINGS, 3_600_000, WalDialect.AWS_CBOR);
        core.load();
        core.put(ACCOUNT + "/k", "v");
        core.stopWorkers();
        byte[] journaled = Files.readAllBytes(journal);
        Files.writeString(snapshot, "{broken");

        StorageFactory factory = StorageFactories.open(directory, "wal", ACCOUNT);
        assertThrows(StorageException.class, () -> factory.create("svc", "svc.json", STRINGS));
        factory.shutdownAll();

        assertEquals("{broken", Files.readString(snapshot));
        assertArrayEquals(journaled, Files.readAllBytes(journal));
        assertNothingSetAside();
    }

    @SuppressWarnings("unchecked")
    private static StorageBackend<String, String> strings(Opener opener, StorageFactory factory) {
        return (StorageBackend<String, String>) opener.open(factory);
    }

    private void assertNothingSetAside() throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            assertEquals(List.of(), files.filter(file -> file.getFileName().toString()
                    .matches(".*(corrupt|migrated|stale|migrating).*")).toList());
        }
    }
}
