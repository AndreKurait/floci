package io.floci.aws.core.storage;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageException;
import io.floci.core.storage.WalDialect;
import io.floci.core.storage.WalStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Lifecycle contract of {@link StorageFactory}: {@code create()} owns the initial load of each
 * backend, {@code loadAll()} never reloads a live backend, and {@code shutdownAll()} performs the
 * final flush and then leaves no open WAL writer behind.
 */
class StorageFactoryLifecycleTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path tempDir;

    @Test
    void loadAllDoesNotReplayABackendThatCreateAlreadyLoaded() {
        StorageFactory factory = newFactory("hybrid");
        AccountAwareStorageBackend<String> backend = factory.create("svc", "svc.json", TYPE);
        backend.put("seed", "v1");
        factory.flushAll();
        backend.put("unflushed", "v2");

        // Boot calls loadAll() once; a second call must be just as harmless. A reload of the
        // hybrid store would clear it and drop the write that has not been flushed yet.
        factory.loadAll();
        factory.loadAll();

        assertEquals(Optional.of("v1"), backend.get("seed"));
        assertEquals(Optional.of("v2"), backend.get("unflushed"));
        factory.shutdownAll();
    }

    @Test
    void createLoadsPersistedStateForBackendsRegisteredAfterLoadAll() {
        StorageFactory first = newFactory("wal");
        first.create("svc", "svc.json", TYPE).put("persisted", "v1");
        first.shutdownAll();

        // Lazily instantiated services register their backend after the lifecycle's loadAll().
        StorageFactory second = newFactory("wal");
        second.loadAll();
        AccountAwareStorageBackend<String> late = second.create("svc", "svc.json", TYPE);
        assertEquals(Optional.of("v1"), late.get("persisted"));
        late.put("written-late", "v2");
        second.shutdownAll();

        StorageFactory third = newFactory("wal");
        AccountAwareStorageBackend<String> reloaded = third.create("svc", "svc.json", TYPE);
        assertEquals(Optional.of("v1"), reloaded.get("persisted"));
        assertEquals(Optional.of("v2"), reloaded.get("written-late"));
        third.shutdownAll();
    }

    @Test
    void aStoreWithoutAnAccountLoadsAfterAPowerFailureLeftItsLastRecordPartlyZero() throws IOException {
        Path journal = tempDir.resolve("svc.wal");
        StorageFactory writer = newFactory("wal");
        StorageBackend<String, String> written = writer.createGlobal("svc", "svc.json", TYPE);
        written.put("first", "1");
        int first = (int) Files.size(journal);
        written.put("last", "2");
        byte[] whole = Files.readAllBytes(journal);
        writer.shutdownAll();

        for (int zeroFrom = first; zeroFrom < whole.length; zeroFrom++) {
            Files.delete(tempDir.resolve("svc-snapshot.json"));
            Files.write(journal, Arrays.copyOf(Arrays.copyOf(whole, zeroFrom), whole.length));
            StorageFactory factory = newFactory("wal");
            StorageBackend<String, String> store = factory.createGlobal("svc", "svc.json", TYPE);
            assertEquals(Optional.of("1"), store.get("first"), "zero from byte " + zeroFrom);
            store.put("later", "3");
            factory.shutdownAll();
            StorageFactory next = newFactory("wal");
            assertEquals(Optional.of("3"), next.createGlobal("svc", "svc.json", TYPE).get("later"));
            next.shutdownAll();
        }
    }

    enum TakeoverStop { BEFORE_IT, WITH_THE_ARCHIVE_WRITTEN, WITH_THE_SNAPSHOT_IN_PLACE }

    /** Floci stops at each step of the takeover of the journal, and the next start begins with what that left. */
    @ParameterizedTest
    @EnumSource(TakeoverStop.class)
    void aStoreWithoutAnAccountKeepsWhatTheCoreStoreJournaled(TakeoverStop stop) throws IOException {
        Path snapshot = tempDir.resolve("svc-snapshot.json");
        Path journal = tempDir.resolve("svc.wal");
        WalStorage<String, String> core = new WalStorage<>(snapshot, journal, TYPE, 3_600_000, WalDialect.AWS_CBOR);
        core.load();
        core.put("compacted", "1");
        core.put("removed", "1");
        core.checkpoint();
        core.put("journaled", "2");
        core.delete("removed");
        core.stopWorkers();
        byte[] oldSnapshot = Files.readAllBytes(snapshot);
        byte[] oldJournal = Files.readAllBytes(journal);
        if (stop != TakeoverStop.BEFORE_IT) {
            VersionedWalMigration.migrate(snapshot, journal, TYPE);
            assertFalse(Files.exists(journal));
            Files.write(journal, oldJournal);
        }
        if (stop == TakeoverStop.WITH_THE_ARCHIVE_WRITTEN) {
            Files.write(snapshot, oldSnapshot);
            Files.writeString(tempDir.resolve("svc-snapshot.json.tmp"), "{\"compac");
        }

        for (int start = 0; start < 2; start++) {
            StorageFactory factory = newFactory("wal");
            StorageBackend<String, String> store = factory.createGlobal("svc", "svc.json", TYPE);
            assertEquals(Set.of("compacted", "journaled"), store.keys());
            factory.releaseDataDirectory();
        }
        try (Stream<Path> files = Files.list(tempDir)) {
            for (Path archive : files.filter(file -> file.toString().endsWith(".migrated")).toList()) {
                assertArrayEquals(oldJournal, Files.readAllBytes(archive));
            }
        }
    }

    /**
     * Earlier releases open these stores with the core library's classes. Those read the puts and deletes of ours,
     * which is all these stores are given, but not a batch that does both ({@link StorageBackend#apply}).
     */
    @ParameterizedTest
    @CsvSource({"persistent, true", "persistent, false", "hybrid, true", "wal, true", "wal, false"})
    void anEarlierReleaseReadsAStoreWithoutAnAccount(String mode, boolean shutDown) {
        for (int round = 0; round < 2; round++) {
            StorageFactory factory = newFactory(mode);
            StorageBackend<String, String> store = factory.createGlobal("svc", "svc.json", TYPE);
            assertEquals(round == 0 ? Set.of() : Set.of("put", "kept", "both", "earlier"), store.keys());
            store.putAll(Map.of("compacted", "1", "kept", "1", "both", "1"));
            if ("wal".equals(mode)) {
                factory.flushAll();
            }
            store.put("put", "2");
            store.put("both", "2");
            store.delete("compacted");
            if (shutDown) {
                factory.shutdownAll();
            } else {
                factory.releaseDataDirectory();
            }

            io.floci.core.storage.StorageFactory earlier = StorageFactoryProducer.accountScoped(
                    new EmulatorStorageSettings(config(), access(mode)), null, "000000000000");
            StorageBackend<String, String> read = earlier.createGlobal("svc", "svc.json", TYPE);
            assertEquals(Optional.of("2"), read.get("both"));
            read.put("earlier", "3");
            assertEquals(Set.of("put", "kept", "both", "earlier"), read.keys());
            earlier.shutdownAll();
        }
    }

    @Test
    void shutdownFlushesAndLeavesNoOpenWalWriter() throws IOException {
        StorageFactory factory = newFactory("wal");
        AccountAwareStorageBackend<String> backend = factory.create("svc", "svc.json", TYPE);
        backend.put("before", "v1");
        factory.loadAll();
        factory.flushAll();
        factory.loadAll();

        factory.shutdownAll();

        assertTrue(Files.readString(tempDir.resolve("svc-snapshot.json")).contains("before"),
                "final shutdown must flush the store into the snapshot");
        long walSizeAfterShutdown = walSize();
        assertThrows(StorageException.class, () -> backend.put("after", "v2"));
        assertEquals(Optional.empty(), backend.get("after"), "a rejected write must not change memory");
        assertEquals(walSizeAfterShutdown, walSize(), "no WAL writer may be open after shutdown");
    }

    @Test
    void shutdownIsSafeAfterACompletedFlushAndCanBeRepeated() throws IOException {
        StorageFactory factory = newFactory("wal");
        AccountAwareStorageBackend<String> backend = factory.create("svc", "svc.json", TYPE);
        backend.put("before", "v1");
        factory.flushAll();

        factory.shutdownAll();
        assertDoesNotThrow(factory::shutdownAll);

        long walSizeAfterShutdown = walSize();
        assertThrows(StorageException.class, () -> backend.put("after", "v2"));
        assertEquals(Optional.empty(), backend.get("after"), "a rejected write must not change memory");
        assertEquals(walSizeAfterShutdown, walSize(), "no WAL writer may be open after shutdown");

        StorageFactory reloaded = newFactory("wal");
        AccountAwareStorageBackend<String> again = reloaded.create("svc", "svc.json", TYPE);
        assertEquals(Optional.of("v1"), again.get("before"));
        assertEquals(Optional.empty(), again.get("after"));
        reloaded.shutdownAll();
    }

    private long walSize() throws IOException {
        Path wal = tempDir.resolve("svc.wal");
        return Files.exists(wal) ? Files.size(wal) : 0L;
    }

    private StorageFactory newFactory(String mode) {
        return new StorageFactory(config(), access(mode));
    }

    private EmulatorConfig config() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().persistentPath()).thenReturn(tempDir.toString());
        when(config.storage().wal().compactionIntervalMs()).thenReturn(60_000L);
        return config;
    }

    private static ServiceConfigAccess access(String mode) {
        ServiceConfigAccess serviceConfigAccess = mock(ServiceConfigAccess.class);
        when(serviceConfigAccess.storageMode(anyString())).thenReturn(mode);
        when(serviceConfigAccess.storageFlushInterval(anyString())).thenReturn(60_000L);
        return serviceConfigAccess;
    }
}
