package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every write of a stored identity takes identityCreationLock, the lock its tag writes take. A tag write is held
 * inside the store; delete, setMailFromDomain, setDkimAttributes, putDkimSigningAttributes and save (which
 * the facade and a CloudFormation rollback call) must wait behind it, so a tag write cannot put back an identity a
 * delete removed, and no writer can store the tags of a tag write that is still being committed.
 */
class SesIdentityUnlockedWritersTest {
    private static final String REGION = "us-east-1";
    private static final String DOMAIN = "example.com";

    enum Writer { DELETE, SET_MAIL_FROM_DOMAIN, SET_DKIM_ATTRIBUTES, PUT_DKIM_SIGNING_ATTRIBUTES, SAVE_PREVIOUS }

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
        service.verifyDomainIdentity(DOMAIN, REGION);
        service.tag(DOMAIN, REGION, List.of(new Tag("env", "prod")));
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForATagWriteInFlight(Writer writer) throws Exception {
        Identity previous = new Identity(DOMAIN, "Domain");
        previous.setTags(List.of(new Tag("env", "prod")));
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> service.tag(DOMAIN, REGION, List.of(new Tag("owner", "ops"))));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case DELETE -> service.delete(DOMAIN, REGION);
                    case SET_MAIL_FROM_DOMAIN -> service.setMailFromDomain(DOMAIN, "mail.example.com",
                            "UseDefaultValue", REGION);
                    case SET_DKIM_ATTRIBUTES -> service.setDkimAttributes(DOMAIN, false, REGION);
                    case PUT_DKIM_SIGNING_ATTRIBUTES -> service.putDkimSigningAttributes(DOMAIN, "AWS_SES", null,
                            null, REGION);
                    case SAVE_PREVIOUS -> service.save(previous, REGION);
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

        List<Tag> tagged = List.of(new Tag("env", "prod"), new Tag("owner", "ops"));
        switch (writer) {
            case DELETE -> {
                // The delete came after the tag write, and nothing put the identity back.
                assertTrue(service.find(DOMAIN, REGION).isEmpty());
                assertEquals("NotFoundException", assertThrows(AwsException.class,
                        () -> service.tag(DOMAIN, REGION, List.of(new Tag("late", "write")))).getErrorCode());
            }
            case SET_MAIL_FROM_DOMAIN -> {
                assertEquals("mail.example.com", service.find(DOMAIN, REGION).orElseThrow().getMailFromDomain());
                assertEquals(tagged, service.listTags(DOMAIN, REGION));
            }
            case SET_DKIM_ATTRIBUTES -> {
                assertFalse(service.find(DOMAIN, REGION).orElseThrow().isDkimEnabled());
                assertEquals(tagged, service.listTags(DOMAIN, REGION));
            }
            case PUT_DKIM_SIGNING_ATTRIBUTES -> assertEquals(tagged, service.listTags(DOMAIN, REGION));
            // The rollback ran after the tag write committed, so it is the one that stands.
            case SAVE_PREVIOUS -> assertEquals(List.of(new Tag("env", "prod")), service.listTags(DOMAIN, REGION));
        }
    }

    @Test
    void aTagAfterADeleteFindsNothingToTag() {
        service.delete(DOMAIN, REGION);

        AwsException failure = assertThrows(AwsException.class,
                () -> service.tag(DOMAIN, REGION, List.of(new Tag("late", "write"))));

        assertEquals("NotFoundException", failure.getErrorCode());
        assertTrue(service.find(DOMAIN, REGION).isEmpty());
    }
}
