package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.Contact;
import io.floci.aws.services.ses.model.ContactList;
import io.floci.aws.services.ses.model.CustomVerificationEmailTemplate;
import io.floci.aws.services.ses.model.DedicatedIpPool;
import io.floci.aws.services.ses.model.EmailTemplate;
import io.floci.aws.services.ses.model.Identity;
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
 * for an identity, a contact list, a custom verification email template, a dedicated IP pool, a configuration set and
 * an email template, read through the service and through what IAM reads (each service's {@code storedTags}).
 */
class SesTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String NAME = "tagged";
    private static final String IDENTITY = "tagged@example.com";
    private static final List<Tag> SEED = List.of(new Tag("env", "prod"), new Tag("team", "blue"));

    enum Kind { IDENTITY, CONTACT_LIST, CUSTOM_VERIFICATION_TEMPLATE, DEDICATED_IP_POOL, CONFIGURATION_SET, EMAIL_TEMPLATE }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private SesIdentityService identities;
    private SesContactService contacts;
    private SesCvetService templates;
    private SesDedicatedIpService pools;
    private SesConfigurationSetService configSets;
    private SesTemplateService emailTemplates;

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
        identities = new SesIdentityService(new Refusing<Identity>(), null, Clock.systemUTC());
        contacts = new SesContactService(new Refusing<ContactList>(), new Refusing<Contact>(),
                mock(SesConfigurationSetService.class), Clock.systemUTC());
        templates = new SesCvetService(new Refusing<CustomVerificationEmailTemplate>());
        pools = new SesDedicatedIpService(new Refusing<DedicatedIpPool>());

        identities.verifyEmailIdentity(IDENTITY, REGION);
        identities.tag(IDENTITY, REGION, SEED);
        contacts.createContactList(NAME, null, List.of(), SEED, null, REGION);
        CustomVerificationEmailTemplate template = new CustomVerificationEmailTemplate();
        template.setTemplateName(NAME);
        template.setTags(SEED);
        templates.createCustomVerificationEmailTemplate(template, REGION);
        pools.createDedicatedIpPool(NAME, null, SEED, REGION);
        configSets = new SesConfigurationSetService(new Refusing<ConfigurationSet>(),
                mock(SesEventPublisher.class), new RegionResolver(REGION, ACCOUNT));
        emailTemplates = new SesTemplateService(new Refusing<EmailTemplate>(), JacksonConfig.jsonMapper(),
                new SecureRandom(), Clock.systemUTC());
        ConfigurationSet configSet = new ConfigurationSet(NAME);
        configSet.setTags(SEED);
        configSets.create(configSet, REGION);
        EmailTemplate emailTemplate = new EmailTemplate(NAME, "subject", "text", null);
        emailTemplate.setTags(SEED);
        emailTemplates.createTemplate(emailTemplate, REGION, ACCOUNT);
    }

    private void tag(Kind kind, List<Tag> tags) {
        switch (kind) {
            case IDENTITY -> identities.tag(IDENTITY, REGION, tags);
            case CONTACT_LIST -> contacts.tag(NAME, REGION, tags);
            case CUSTOM_VERIFICATION_TEMPLATE -> templates.tag(NAME, REGION, tags);
            case DEDICATED_IP_POOL -> pools.tag(NAME, REGION, tags);
            case CONFIGURATION_SET -> configSets.tag(NAME, REGION, tags);
            case EMAIL_TEMPLATE -> emailTemplates.tag(NAME, REGION, tags);
        }
    }

    private void untag(Kind kind, List<String> keys) {
        switch (kind) {
            case IDENTITY -> identities.untag(IDENTITY, REGION, keys);
            case CONTACT_LIST -> contacts.untag(NAME, REGION, keys);
            case CUSTOM_VERIFICATION_TEMPLATE -> templates.untag(NAME, REGION, keys);
            case DEDICATED_IP_POOL -> pools.untag(NAME, REGION, keys);
            case CONFIGURATION_SET -> configSets.untag(NAME, REGION, keys);
            case EMAIL_TEMPLATE -> emailTemplates.untag(NAME, REGION, keys);
        }
    }

    private List<Tag> listed(Kind kind) {
        return switch (kind) {
            case IDENTITY -> identities.listTags(IDENTITY, REGION);
            case CONTACT_LIST -> contacts.listTags(NAME, REGION);
            case CUSTOM_VERIFICATION_TEMPLATE -> templates.listTags(NAME, REGION);
            case DEDICATED_IP_POOL -> pools.listTags(NAME, REGION);
            case CONFIGURATION_SET -> configSets.listTags(NAME, REGION);
            case EMAIL_TEMPLATE -> emailTemplates.listTags(NAME, REGION);
        };
    }

    private List<Tag> authorized(Kind kind) {
        return switch (kind) {
            case IDENTITY -> identities.storedTags(IDENTITY, REGION, ACCOUNT);
            case CONTACT_LIST -> contacts.storedTags(NAME, REGION, ACCOUNT);
            case CUSTOM_VERIFICATION_TEMPLATE -> templates.storedTags(NAME, REGION, ACCOUNT);
            case DEDICATED_IP_POOL -> pools.storedTags(NAME, REGION, ACCOUNT);
            case CONFIGURATION_SET -> configSets.storedTags(NAME, REGION, ACCOUNT);
            case EMAIL_TEMPLATE -> emailTemplates.storedTags(NAME, REGION, ACCOUNT);
        };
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
