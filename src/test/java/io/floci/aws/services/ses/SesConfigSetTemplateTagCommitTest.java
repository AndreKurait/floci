package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.security.SecureRandom;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Tags are an authorization input: a store that refuses a tag write must leave every reader the tags the store holds,
 * for a configuration set and an email template, read through the service and through what IAM reads
 * (each service's {@code storedTags}).
 */
class SesConfigSetTemplateTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "tagged";
    private static final List<Tag> SEED = List.of(new Tag("env", "prod"), new Tag("team", "blue"));

    enum Kind { CONFIGURATION_SET, EMAIL_TEMPLATE }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private SesConfigurationSetService configSets;
    private SesTemplateService templates;

    private final class Refusing<V> extends InMemoryStorage<String, V> {
        @Override
        public synchronized void put(String key, V value) {
            refuseWhenAsked();
            super.put(key, value);
        }

        @Override
        public synchronized void putAllAtomically(Map<String, V> entries) {
            refuseWhenAsked();
            super.putAllAtomically(entries);
        }

        private void refuseWhenAsked() {
            if (refuse.get()) {
                throw new IllegalStateException("the store refused the write");
            }
        }
    }

    @BeforeEach
    void setUp() {
        configSets = new SesConfigurationSetService(new Refusing<ConfigurationSet>(),
                mock(SesEventPublisher.class), new RegionResolver(REGION, ACCOUNT));
        templates = new SesTemplateService(new Refusing<EmailTemplate>(), JacksonConfig.jsonMapper(),
                new SecureRandom(), Clock.systemUTC());
        ConfigurationSet configSet = new ConfigurationSet(NAME);
        configSet.setTags(SEED);
        configSets.create(configSet, REGION);
        EmailTemplate template = new EmailTemplate(NAME, "subject", "text", null);
        template.setTags(SEED);
        templates.createTemplate(template, REGION, ACCOUNT);
    }

    private void tag(Kind kind, List<Tag> tags) {
        if (kind == Kind.CONFIGURATION_SET) {
            configSets.tag(NAME, REGION, tags);
        } else {
            templates.tag(NAME, REGION, tags);
        }
    }

    private void untag(Kind kind, List<String> keys) {
        if (kind == Kind.CONFIGURATION_SET) {
            configSets.untag(NAME, REGION, keys);
        } else {
            templates.untag(NAME, REGION, keys);
        }
    }

    private List<Tag> listed(Kind kind) {
        return kind == Kind.CONFIGURATION_SET ? configSets.listTags(NAME, REGION) : templates.listTags(NAME, REGION);
    }

    private List<Tag> authorized(Kind kind) {
        return kind == Kind.CONFIGURATION_SET ? configSets.storedTags(NAME, REGION, ACCOUNT)
                : templates.storedTags(NAME, REGION, ACCOUNT);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> tag(kind, List.of(new Tag("env", "dev"), new Tag("extra", "x"))));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(Kind kind) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("env", "team")));

        assertEquals(SEED, listed(kind));
        assertEquals(SEED, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds(Kind kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> tag(kind, List.of(new Tag("env", "dev"))));
        assertThrows(IllegalStateException.class, () -> untag(kind, List.of("team")));
        refuse.set(false);

        tag(kind, List.of(new Tag("owner", "ops")));

        List<Tag> expected = List.of(new Tag("env", "prod"), new Tag("team", "blue"), new Tag("owner", "ops"));
        assertEquals(expected, listed(kind));
        assertEquals(expected, authorized(kind));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void aSuccessfulWriteIsSeenByTheNextAuthorization(Kind kind) {
        tag(kind, List.of(new Tag("env", "dev")));
        untag(kind, List.of("team"));

        assertEquals(List.of(new Tag("env", "dev")), authorized(kind));
    }
}
