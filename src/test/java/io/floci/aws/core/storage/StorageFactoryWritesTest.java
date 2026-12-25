package io.floci.aws.core.storage;

import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a reset and a shutdown of Floci write. Both go through the factory, which flushes every store besides
 * clearing it or shutting it down.
 */
class StorageFactoryWritesTest {

    private static final TypeReference<Map<String, String>> TYPE = new TypeReference<>() {};

    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"hybrid, .json", "wal, -snapshot.json"})
    void aStoreThatDidNotChangeIsNotWritten(String mode, String suffix) throws IOException {
        Path kept = directory.resolve("kept" + suffix);
        Path unused = directory.resolve("unused" + suffix);
        FileTime longAgo = FileTime.from(Instant.parse("2020-01-01T00:00:00Z"));
        StorageFactory first = open(mode);
        first.create("svc", "kept.json", TYPE).put("key", "value");
        first.shutdownAll();
        Files.setLastModifiedTime(kept, longAgo);

        StorageFactory second = open(mode);
        second.create("svc", "unused.json", TYPE);
        second.create("svc", "used.json", TYPE).put("key", "value");
        assertEquals(Optional.of("value"), second.create("svc", "kept.json", TYPE).get("key"));
        second.shutdownAll();
        assertEquals(longAgo, Files.getLastModifiedTime(kept), "the shutdown wrote an unchanged store");
        assertTrue(Files.exists(directory.resolve("used" + suffix)));
        assertFalse(Files.exists(unused), "the shutdown wrote a store nobody used");

        StorageFactory third = open(mode);
        third.create("svc", "unused.json", TYPE);
        third.create("svc", "kept.json", TYPE);
        third.clearAll();
        assertEquals("{ }", Files.readString(kept).strip());
        assertFalse(Files.exists(unused), "the reset wrote a store nobody used");
        Files.setLastModifiedTime(kept, longAgo);
        third.clearAll();
        third.shutdownAll();
        assertEquals(longAgo, Files.getLastModifiedTime(kept), "an empty store was written again");
    }

    @ParameterizedTest
    @ValueSource(strings = {"hybrid", "wal"})
    void aStoreThatChangedIsWrittenOnceWithASync(String mode) {
        AtomicInteger syncs = new AtomicInteger();
        StorageFactory factory = open(mode);
        StorageBackend<String, String> store = factory.createGlobal("svc", "svc.json", TYPE);
        if (store instanceof HybridStorage<String, String> hybrid) {
            hybrid.setFileSync(file -> syncs.incrementAndGet());
        } else {
            ((WalStorage<String, String>) store).setFileSync(file -> syncs.incrementAndGet());
        }
        store.put("key", "value");
        factory.clearAll();
        assertEquals(1, syncs.get());

        store.put("key", "value");
        factory.shutdownAll();
        assertEquals(2, syncs.get());
    }

    private StorageFactory open(String mode) {
        return StorageFactories.open(directory, mode, "000000000000");
    }
}
