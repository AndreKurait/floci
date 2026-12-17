package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.security.SecureRandom;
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
import static org.mockito.Mockito.mock;

/**
 * Every write of a stored configuration set or email template takes the service's mutation lock, the one its tag writes
 * take, so none of them can store the tags of a tag write that is still being committed. A tag write is held inside the
 * store; the other write must wait behind it, and when both finish the resource holds the new tag and the other write's
 * change.
 */
class SesConfigSetTemplateWriterMonitorTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "guarded";

    enum Writer { SET_SENDING_ENABLED, SAVE_CONFIGURATION_SET, UPDATE_TEMPLATE, DELETE_TEMPLATE }

    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private SesConfigurationSetService configSets;
    private SesTemplateService templates;

    private final class Gate<V> extends InMemoryStorage<String, V> {
        @Override
        public void put(String key, V value) {
            holdWhenArmed();
            super.put(key, value);
        }

        @Override
        public void putAllAtomically(Map<String, V> entries) {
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
    }

    private void open() {
        configSets = new SesConfigurationSetService(new Gate<ConfigurationSet>(),
                mock(SesEventPublisher.class), new RegionResolver(REGION, ACCOUNT));
        templates = new SesTemplateService(new Gate<EmailTemplate>(), JacksonConfig.jsonMapper(),
                new SecureRandom(), Clock.systemUTC());
        configSets.create(new ConfigurationSet(NAME), REGION);
        templates.createTemplate(new EmailTemplate(NAME, "subject", "text", null), REGION, ACCOUNT);
        configSets.tag(NAME, REGION, List.of(new Tag("env", "prod")));
        templates.tag(NAME, REGION, List.of(new Tag("env", "prod")));
    }

    @ParameterizedTest
    @EnumSource(Writer.class)
    void aWriterWaitsForATagWriteInFlight(Writer writer) throws Exception {
        open();
        boolean onConfigSet = writer == Writer.SET_SENDING_ENABLED || writer == Writer.SAVE_CONFIGURATION_SET;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            armed.set(true);
            Future<?> tagging = pool.submit(() -> {
                if (onConfigSet) {
                    configSets.tag(NAME, REGION, List.of(new Tag("owner", "ops")));
                } else {
                    templates.tag(NAME, REGION, List.of(new Tag("owner", "ops")));
                }
            });
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the tag write never reached the store");

            AtomicReference<Thread> thread = new AtomicReference<>();
            Future<?> write = pool.submit(() -> {
                thread.set(Thread.currentThread());
                switch (writer) {
                    case SET_SENDING_ENABLED -> configSets.setSendingEnabled(NAME, false, REGION);
                    case SAVE_CONFIGURATION_SET -> configSets.save(configSets.get(NAME, REGION), REGION);
                    case UPDATE_TEMPLATE -> templates.updateTemplate(
                            new EmailTemplate(NAME, "changed", "text", null), REGION);
                    case DELETE_TEMPLATE -> templates.deleteTemplate(NAME, REGION);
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

        List<Tag> expected = List.of(new Tag("env", "prod"), new Tag("owner", "ops"));
        switch (writer) {
            case SET_SENDING_ENABLED -> {
                assertEquals(expected, configSets.listTags(NAME, REGION));
                assertFalse(configSets.get(NAME, REGION).isSendingEnabledEffective());
            }
            case SAVE_CONFIGURATION_SET -> assertEquals(expected, configSets.listTags(NAME, REGION));
            case UPDATE_TEMPLATE -> {
                assertEquals(expected, templates.listTags(NAME, REGION));
                assertEquals("changed", templates.getTemplate(NAME, REGION).getSubject());
            }
            case DELETE_TEMPLATE -> assertTrue(templates.find(NAME, REGION).isEmpty());
        }
    }
}
