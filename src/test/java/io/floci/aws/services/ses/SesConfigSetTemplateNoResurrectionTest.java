package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EmailTemplate;
import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * A writer that loaded a configuration set or an email template before a concurrent delete must not put it back: the
 * write reads the resource again under the lock and refuses when it is gone.
 */
class SesConfigSetTemplateNoResurrectionTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "doomed";

    private final AtomicBoolean armed = new AtomicBoolean();
    private final CountDownLatch read = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);

    /** Holds the first read after {@code armed} is set, once the value has been fetched. */
    private final class SlowRead extends InMemoryStorage<String, ConfigurationSet> {
        @Override
        public Optional<ConfigurationSet> get(String key) {
            Optional<ConfigurationSet> value = super.get(key);
            if (armed.getAndSet(false)) {
                read.countDown();
                try {
                    assertTrue(release.await(10, TimeUnit.SECONDS), "the held read was never released");
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(interrupted);
                }
            }
            return value;
        }
    }

    private SesConfigurationSetService configSets(InMemoryStorage<String, ConfigurationSet> store) {
        SesConfigurationSetService service = new SesConfigurationSetService(store, mock(SesEventPublisher.class),
                new RegionResolver(REGION, ACCOUNT));
        service.create(new ConfigurationSet(NAME), REGION);
        return service;
    }

    private SesTemplateService templates() {
        SesTemplateService service = new SesTemplateService(new InMemoryStorage<>(), JacksonConfig.jsonMapper(),
                new SecureRandom(), Clock.systemUTC());
        service.createTemplate(new EmailTemplate(NAME, "subject", "text", null), REGION, ACCOUNT);
        return service;
    }

    @Test
    void anUpdaterThatReadTheConfigurationSetBeforeItsDeleteDoesNotPutItBack() throws Exception {
        SesConfigurationSetService configSets = configSets(new SlowRead());
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            armed.set(true);
            Future<?> update = pool.submit(() -> configSets.setSendingEnabled(NAME, false, REGION));
            assertTrue(read.await(10, TimeUnit.SECONDS), "the updater never read the configuration set");

            configSets.remove(NAME, REGION);
            release.countDown();

            ExecutionException failure = assertThrows(ExecutionException.class, () -> update.get(10, TimeUnit.SECONDS));
            AwsException cause = assertInstanceOf(AwsException.class, failure.getCause());
            assertEquals("ConfigurationSetDoesNotExist", cause.getErrorCode());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertTrue(configSets.list(REGION).isEmpty());
    }

    @Test
    void aConfigurationSetLoadedBeforeItsDeleteIsNotSavedBack() {
        SesConfigurationSetService configSets = configSets(new InMemoryStorage<>());
        ConfigurationSet loaded = configSets.get(NAME, REGION);
        configSets.remove(NAME, REGION);
        loaded.setSendingEnabled(false);

        AwsException failure = assertThrows(AwsException.class, () -> configSets.save(loaded, REGION));

        assertEquals("ConfigurationSetDoesNotExist", failure.getErrorCode());
        assertTrue(configSets.list(REGION).isEmpty());
    }

    @Test
    void anEmailTemplateLoadedBeforeItsDeleteIsNotSavedBack() {
        SesTemplateService templates = templates();
        EmailTemplate loaded = templates.getTemplate(NAME, REGION);
        templates.deleteTemplate(NAME, REGION);
        loaded.setSubject("changed");

        AwsException failure = assertThrows(AwsException.class, () -> templates.save(loaded, REGION));

        assertEquals("TemplateDoesNotExist", failure.getErrorCode());
        assertTrue(templates.find(NAME, REGION).isEmpty());
    }

    @Test
    void aSaveOfAResourceThatStillExistsStillStores() {
        SesConfigurationSetService configSets = configSets(new InMemoryStorage<>());
        ConfigurationSet set = configSets.get(NAME, REGION);
        set.setSendingEnabled(false);
        configSets.save(set, REGION);
        SesTemplateService templates = templates();
        EmailTemplate template = templates.getTemplate(NAME, REGION);
        template.setSubject("changed");
        templates.save(template, REGION);

        assertFalse(configSets.get(NAME, REGION).isSendingEnabledEffective());
        assertEquals("changed", templates.getTemplate(NAME, REGION).getSubject());
    }
}
