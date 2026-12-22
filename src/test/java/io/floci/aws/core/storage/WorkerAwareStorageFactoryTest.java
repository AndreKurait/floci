package io.floci.aws.core.storage;

import io.floci.core.storage.StorageSettings;
import io.floci.core.storage.StoreScoping;
import io.floci.core.storage.WalDialect;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkerAwareStorageFactoryTest {

    private static final TypeReference<Map<String, String>> STRINGS = new TypeReference<>() {};

    @TempDir
    Path directory;

    @Test
    void failedRegistrationStopsTheWorkerWithoutFlushingPartialState() {
        WorkerAwareStorageFactory factory = factory();
        WorkerBackend backend = new WorkerBackend();
        IllegalStateException failure = new IllegalStateException("load failed");
        backend.loadFailure = failure;
        try {
            assertSame(failure, assertThrows(IllegalStateException.class,
                    () -> factory.register(directory.resolve("failed.json"), () -> backend, WorkerBackend::shutdown)));
            assertTrue(backend.workersStopped());
            assertEquals(1, backend.stopCalls);
            assertEquals(0, backend.flushCalls);
        } finally {
            factory.releaseDataDirectory();
        }
    }

    @Test
    void aWorkerThatCannotStopKeepsTheDirectoryOwned() {
        WorkerAwareStorageFactory first = factory();
        WorkerAwareStorageFactory second = factory();
        WorkerBackend backend = new WorkerBackend();
        first.register(directory.resolve("first.json"), () -> backend, WorkerBackend::shutdown);
        backend.canStop = false;
        try {
            assertThrows(IllegalStateException.class, first::releaseDataDirectory);
            assertFalse(first.workersStopped());
            assertThrows(IllegalStateException.class, () -> second.register(directory.resolve("second.json"),
                    WorkerBackend::new, WorkerBackend::shutdown));

            backend.canStop = true;
            first.releaseDataDirectory();
            assertTrue(first.workersStopped());
            second.register(directory.resolve("second.json"), WorkerBackend::new, WorkerBackend::shutdown);
        } finally {
            backend.canStop = true;
            first.releaseDataDirectory();
            second.shutdownAll();
        }
    }

    @Test
    void releaseAttemptsEveryWorkerEvenWhenOneCannotStop() {
        WorkerAwareStorageFactory factory = factory();
        WorkerBackend blocked = new WorkerBackend();
        WorkerBackend other = new WorkerBackend();
        factory.register(directory.resolve("blocked.json"), () -> blocked, WorkerBackend::shutdown);
        factory.register(directory.resolve("other.json"), () -> other, WorkerBackend::shutdown);
        blocked.canStop = false;
        try {
            assertThrows(IllegalStateException.class, factory::releaseDataDirectory);
            assertEquals(1, blocked.stopCalls);
            assertEquals(1, other.stopCalls);
            assertTrue(other.workersStopped());
            assertEquals(0, blocked.flushCalls);
            assertEquals(0, other.flushCalls);
        } finally {
            blocked.canStop = true;
            factory.releaseDataDirectory();
        }
    }

    @Test
    void releaseStopsHybridWithoutWritingItsDirtyState() {
        WorkerAwareStorageFactory factory = factory();
        Path file = directory.resolve("hybrid.json");
        HybridStorage<String, String> backend = factory.register(file,
                () -> new HybridStorage<>(file, STRINGS, 3_600_000), HybridStorage::shutdown);
        try {
            backend.put("unflushed", "value");
            factory.releaseDataDirectory();

            assertTrue(backend.workersStopped());
            assertTrue(factory.workersStopped());
            assertFalse(Files.exists(file));
        } finally {
            factory.releaseDataDirectory();
        }
    }

    @Test
    void releaseStopsWalWithoutCompactionAndTheNextOwnerCanReplayIt() throws Exception {
        WorkerAwareStorageFactory first = factory();
        WorkerAwareStorageFactory second = factory();
        Path snapshot = directory.resolve("snapshot.json");
        Path journal = directory.resolve("data.wal");
        WalStorage<String, String> backend = first.register(snapshot,
                () -> new WalStorage<>(snapshot, journal, STRINGS, 3_600_000), WalStorage::shutdown);
        try {
            backend.put("kept", "value");
            byte[] before = Files.readAllBytes(journal);
            first.releaseDataDirectory();

            assertTrue(backend.workersStopped());
            assertFalse(Files.exists(snapshot));
            assertArrayEquals(before, Files.readAllBytes(journal));
            WalStorage<String, String> reopened = second.register(snapshot,
                    () -> new WalStorage<>(snapshot, journal, STRINGS, 3_600_000), WalStorage::shutdown);
            assertEquals("value", reopened.get("kept").orElseThrow());
        } finally {
            first.releaseDataDirectory();
            second.shutdownAll();
        }
    }

    @Test
    void releaseStopsThePartitionedJournalBeforeTheNextOwnerLoadsIt() {
        WorkerAwareStorageFactory first = factory();
        WorkerAwareStorageFactory second = factory();
        Path path = directory.resolve("partitioned");
        PartitionedFileStorage<String> backend = first.register(path,
                () -> new PartitionedFileStorage<>(path, (Path) null, String.class, 2,
                        PartitionedFileStorage.Mode.JOURNAL, 3_600_000),
                PartitionedFileStorage::shutdown);
        try {
            backend.put("record", Map.of("entry", "value"));
            first.releaseDataDirectory();

            assertTrue(backend.workersStopped());
            PartitionedFileStorage<String> reopened = second.register(path,
                    () -> new PartitionedFileStorage<>(path, (Path) null, String.class, 2,
                            PartitionedFileStorage.Mode.JOURNAL, 3_600_000),
                    PartitionedFileStorage::shutdown);
            assertEquals(Map.of("entry", "value"), reopened.get("record").orElseThrow());
        } finally {
            first.releaseDataDirectory();
            second.shutdownAll();
        }
    }

    private WorkerAwareStorageFactory factory() {
        StorageSettings settings = new StorageSettings() {
            @Override public String persistentPath() { return directory.toString(); }
            @Override public String mode() { return PERSISTENT; }
            @Override public long walCompactionIntervalMs() { return 3_600_000; }
            @Override public WalDialect walDialect() { return WalDialect.AWS_CBOR; }
            @Override public String configPrefix() { return "floci"; }
        };
        return new WorkerAwareStorageFactory(settings, StoreScoping.unscoped(), StoreScoping.unscoped());
    }

    private static final class WorkerBackend extends InMemoryStorage<String, String>
            implements StorageWorkerLifecycle {
        private boolean canStop = true;
        private boolean stopped;
        private int stopCalls;
        private int flushCalls;
        private RuntimeException loadFailure;

        @Override
        public void load() {
            if (loadFailure != null) {
                throw loadFailure;
            }
        }

        @Override
        public void flush() {
            flushCalls++;
        }

        @Override
        public boolean stopWorkers() {
            stopCalls++;
            stopped = canStop;
            return stopped;
        }

        @Override
        public boolean workersStopped() {
            return stopped;
        }

        @Override
        public void shutdown() {
            stopWorkers();
        }
    }
}
