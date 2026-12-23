package io.floci.aws.core.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One live value that two threads change and store: the log ends with the value as it is after both. */
class WalStorageSharedValueTest {

    private static final TypeReference<Map<String, Stage>> STAGES = new TypeReference<>() {};

    @TempDir
    Path directory;

    private WalStorage<String, Stage> store;

    enum Write {
        PUT {
            @Override
            void store(WalStorage<String, Stage> store, Stage stage) {
                store.put("stage", stage);
            }
        },
        PUT_ALL {
            @Override
            void store(WalStorage<String, Stage> store, Stage stage) {
                store.putAll(Map.of("stage", stage));
            }
        },
        PUT_ALL_ATOMICALLY {
            @Override
            void store(WalStorage<String, Stage> store, Stage stage) {
                store.putAllAtomically(Map.of("stage", stage));
            }
        },
        APPLY_ATOMICALLY {
            @Override
            void store(WalStorage<String, Stage> store, Stage stage) {
                store.applyAtomically(Map.of("stage", stage), Set.of("gone"));
            }
        };

        abstract void store(WalStorage<String, Stage> store, Stage stage);
    }

    /** A value whose first encoding, once it has read the name, waits. */
    static final class Stage {

        private final transient CountDownLatch read = new CountDownLatch(1);
        private final transient CountDownLatch encode = new CountDownLatch(1);
        private volatile String name;

        public String getName() {
            String current = name;
            if (read.getCount() > 0 && Thread.currentThread().getName().equals("first")) {
                read.countDown();
                waitFor(encode);
            }
            return current;
        }

        public void setName(String name) {
            this.name = name;
        }
    }

    @BeforeEach
    void open() {
        store = new WalStorage<>(snapshot(), wal(), STAGES, Long.MAX_VALUE);
        store.load();
    }

    @AfterEach
    void close() {
        store.shutdown();
    }

    @ParameterizedTest
    @EnumSource
    void anEncodingHeldBackIsNotLoggedAfterALaterOne(Write write) throws Exception {
        Stage stage = new Stage();
        stage.setName("in progress");
        Thread first = Thread.ofPlatform().name("first").start(() -> write.store(store, stage));
        waitFor(stage.read);

        stage.setName("complete");
        Thread second = Thread.ofPlatform().name("second").start(() -> write.store(store, stage));
        await().atMost(Duration.ofSeconds(10)).until(() ->
                Set.of(Thread.State.WAITING, Thread.State.TERMINATED).contains(second.getState()));
        stage.encode.countDown();
        assertTrue(first.join(Duration.ofSeconds(10)));
        assertTrue(second.join(Duration.ofSeconds(10)));

        // Read as after a kill: neither closed nor compacted.
        assertEquals("complete", WalStorage.readContents(snapshot(), wal(), STAGES).get("stage").getName());
    }

    private static void waitFor(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private Path snapshot() {
        return directory.resolve("store.json");
    }

    private Path wal() {
        return directory.resolve("store.wal");
    }
}
