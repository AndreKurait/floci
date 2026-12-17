package io.floci.aws.services.sqs;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitBlockedOrDone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The writers that store a queue's live object take the monitor the tag operations hold, so none of them can store the
 * tags of a tag write that is still being committed. A tag write is held inside the store; the other write must wait
 * behind it, and when both finish the queue holds the new tag and the other write's change.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsWriterMonitorTest {
    private static final String REGION = "us-east-1";
    private static final Map<String, String> SEED = Map.of("env", "prod");

    enum Writer { SET_ATTRIBUTES, ADD_PERMISSION, REMOVE_PERMISSION }

    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private InMemoryStorage<String, Queue> queues;
    private SqsService service;
    private String url;

    @BeforeEach
    void setUp() {
        queues = new InMemoryStorage<>() {
            @Override
            public void put(String key, Queue value) {
                holdWhenArmed();
                super.put(key, value);
            }

            @Override
            public void putAllAtomically(Map<String, Queue> entries) {
                holdWhenArmed();
                super.putAllAtomically(entries);
            }

            /** Holds the first write after {@code armed} is set, outside the store's own monitor. */
            private void holdWhenArmed() {
                if (armed.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS), "the gated write was never released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
            }
        };
        service = new SqsService(queues, 30, 1048576, "http://localhost:4566");
        url = service.createQueue("tagged", Map.of(), SEED, REGION).getQueueUrl();
        service.addPermission(url, "existing", List.of("111122223333"), List.of("SendMessage"), REGION);
    }

    @AfterEach
    void stop() {
        release.countDown();
        service.stop();
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForATagWriteInFlight(Writer writer) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> service.tagQueue(url, Map.of("owner", "ops"), REGION));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case SET_ATTRIBUTES -> service.setQueueAttributes(url, Map.of("DelaySeconds", "5"), REGION);
                    case ADD_PERMISSION -> service.addPermission(url, "added", List.of("111122223333"),
                            List.of("ReceiveMessage"), REGION);
                    case REMOVE_PERMISSION -> service.removePermission(url, "existing", REGION);
                }
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), writer + " ran while a tag write was in flight");

            release.countDown();
            tagging.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEquals(Map.of("env", "prod", "owner", "ops"), service.listQueueTags(url, REGION));
        Map<String, String> attributes = queues.scan(key -> true).getFirst().getAttributes();
        switch (writer) {
            case SET_ATTRIBUTES -> assertEquals("5", attributes.get("DelaySeconds"));
            case ADD_PERMISSION -> assertTrue(attributes.get("Policy").contains("added"));
            case REMOVE_PERMISSION -> assertFalse(attributes.containsKey("Policy"));
        }
    }
}
