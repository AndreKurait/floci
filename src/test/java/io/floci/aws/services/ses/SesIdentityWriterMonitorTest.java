package io.floci.aws.services.ses;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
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
 * Tagging an identity takes the lock every other write of an identity takes, so none of them can store the tags of a tag
 * write that is still being committed. A tag write is held inside the store; the other write must wait behind it.
 */
class SesIdentityWriterMonitorTest {
    private static final String REGION = "us-east-1";
    private static final String IDENTITY = "guarded@example.com";

    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private InMemoryStorage<String, Identity> identities;
    private SesIdentityService service;

    @BeforeEach
    void setUp() {
        identities = new InMemoryStorage<>() {
            @Override
            public void put(String key, Identity value) {
                holdWhenArmed();
                super.put(key, value);
            }

            @Override
            public void putAllAtomically(Map<String, Identity> entries) {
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
        service = new SesIdentityService(identities, null, Clock.systemUTC());
        service.verifyEmailIdentity(IDENTITY, REGION);
        service.tag(IDENTITY, REGION, List.of(new Tag("env", "prod")));
    }

    @Test
    void anIdentityWriterWaitsForATagWriteInFlight() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> service.tag(IDENTITY, REGION, List.of(new Tag("owner", "ops"))));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                service.setFeedbackForwardingEnabled(IDENTITY, false, REGION);
            });
            awaitBlockedOrDone(thread, write);
            assertFalse(write.isDone(), "an identity write ran while a tag write was in flight");

            release.countDown();
            tagging.get(10, TimeUnit.SECONDS);
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEquals(List.of(new Tag("env", "prod"), new Tag("owner", "ops")), service.listTags(IDENTITY, REGION));
    }
}
