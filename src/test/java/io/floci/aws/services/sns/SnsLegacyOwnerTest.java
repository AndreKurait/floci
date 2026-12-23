package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An entry saved before stores kept accounts apart sits under a bare key. The service gives it to the account that
 * owns it, and to no other: the account in the ARN of a topic, platform application or endpoint, the account that
 * subscribed for a subscription, and the default account for a value whose ARN names no usable account.
 */
class SnsLegacyOwnerTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OWNER = "111111111111";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHERS_FIRST = List.of(OTHER, OWNER, DEFAULT_ACCOUNT);

    private static final String TOPIC_ARN = arnIn(OWNER, "t");
    private static final String TOPIC_KEY = "topic::" + REGION + "::" + TOPIC_ARN;
    private static final String SUBSCRIPTION_ARN = TOPIC_ARN + ":8f0e";
    private static final String SUBSCRIPTION_KEY = "sub::" + REGION + "::" + SUBSCRIPTION_ARN;
    private static final String APP_ARN = arnIn(OWNER, "app/GCM/app1");
    private static final String APP_KEY = "app::" + REGION + "::" + APP_ARN;
    private static final String ENDPOINT_ARN = arnIn(OWNER, "endpoint/GCM/app1/3c4d");
    private static final String ENDPOINT_KEY = "endpoint::" + REGION + "::" + ENDPOINT_ARN;

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, Topic> rawTopics = new InMemoryStorage<>();
    private final InMemoryStorage<String, Subscription> rawSubscriptions = new InMemoryStorage<>();
    private final InMemoryStorage<String, PlatformApplication> rawApps = new InMemoryStorage<>();
    private final InMemoryStorage<String, PlatformEndpoint> rawEndpoints = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<Topic> topics =
            new AccountAwareStorageBackend<>(rawTopics, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<Subscription> subscriptions =
            new AccountAwareStorageBackend<>(rawSubscriptions, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<PlatformApplication> apps =
            new AccountAwareStorageBackend<>(rawApps, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<PlatformEndpoint> endpoints =
            new AccountAwareStorageBackend<>(rawEndpoints, requests, DEFAULT_ACCOUNT);

    private static String arnIn(String account, String resource) {
        return "arn:aws:sns:" + REGION + ":" + account + ":" + resource;
    }

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private SnsService start() {
        RegionResolver resolver = new RegionResolver(REGION, DEFAULT_ACCOUNT) {
            @Override
            public String getAccountId() {
                return caller.get();
            }
        };
        return new SnsService(topics, subscriptions, apps, endpoints, resolver, null, null, allowServiceCalls(),
                AllowingAuthorizers::allowQueueKeys);
    }

    private static Topic topic(String arn) {
        Topic topic = new Topic("t", arn);
        topic.getAttributes().put("KmsMasterKeyId", "alias/topic-key");
        return topic;
    }

    private static Subscription subscription(String arn, String owner, String accountId) {
        Subscription subscription = new Subscription(arn, TOPIC_ARN, "sqs", "arn:aws:sqs:us-east-1:111111111111:q",
                owner);
        subscription.setAccountId(accountId);
        return subscription;
    }

    /** The accounts that find {@code key}, each asking in turn in the order given, so that an account may ask first. */
    private Set<String> accountsFinding(AccountAwareStorageBackend<?> store, String key, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (store.get(key).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacyTopicGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawTopics.put(TOPIC_KEY, topic(TOPIC_ARN));

        start();

        assertEquals(Set.of(OWNER + "/" + TOPIC_KEY), rawTopics.keys());
        assertEquals(Set.of(OWNER), accountsFinding(topics, TOPIC_KEY, OTHERS_FIRST));
    }

    @Test
    void aLegacyPlatformApplicationGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawApps.put(APP_KEY, new PlatformApplication("app1", APP_ARN, "GCM"));

        start();

        assertEquals(Set.of(OWNER + "/" + APP_KEY), rawApps.keys());
        assertEquals(Set.of(OWNER), accountsFinding(apps, APP_KEY, OTHERS_FIRST));
    }

    @Test
    void aLegacyPlatformEndpointGoesToTheAccountItsArnNamesAtStartAndToNoOtherAccount() {
        rawEndpoints.put(ENDPOINT_KEY, new PlatformEndpoint(ENDPOINT_ARN, APP_ARN, "token"));

        start();

        assertEquals(Set.of(OWNER + "/" + ENDPOINT_KEY), rawEndpoints.keys());
        assertEquals(Set.of(OWNER), accountsFinding(endpoints, ENDPOINT_KEY, OTHERS_FIRST));
    }

    @Test
    void aLegacySubscriptionGoesToTheAccountThatSubscribedAndNotToTheAccountOfItsTopic() {
        rawSubscriptions.put(SUBSCRIPTION_KEY, subscription(SUBSCRIPTION_ARN, OTHER, OTHER));

        start();

        assertEquals(Set.of(OTHER + "/" + SUBSCRIPTION_KEY), rawSubscriptions.keys());
        assertEquals(Set.of(OTHER), accountsFinding(subscriptions, SUBSCRIPTION_KEY,
                List.of(OWNER, DEFAULT_ACCOUNT, OTHER)));
    }

    @Test
    void aLegacySubscriptionWithoutAnOwnerFallsBackToItsAccountIdAndThenToTheAccountOfItsArn() {
        String byAccountId = "sub::" + REGION + "::by-account-id";
        String byArn = "sub::" + REGION + "::by-arn";
        String badOwner = "sub::" + REGION + "::bad-owner";
        rawSubscriptions.put(byAccountId, subscription(SUBSCRIPTION_ARN + "1", null, OTHER));
        rawSubscriptions.put(byArn, subscription(SUBSCRIPTION_ARN + "2", null, null));
        rawSubscriptions.put(badOwner, subscription(SUBSCRIPTION_ARN + "3", "not-an-account", "12345"));

        start();

        assertAll(
                () -> assertEquals(Set.of(OTHER), accountsFinding(subscriptions, byAccountId, OTHERS_FIRST)),
                () -> assertEquals(Set.of(OWNER), accountsFinding(subscriptions, byArn, OTHERS_FIRST)),
                () -> assertEquals(Set.of(OWNER), accountsFinding(subscriptions, badOwner, OTHERS_FIRST)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:sns:us-east-1::t", "arn:aws:sns:us-east-1:12345:t",
        "arn:aws:sns:us-east-1:abcdefghijkl:t"})
    void aLegacyTopicWhoseArnNamesNoUsableAccountIsTheDefaultAccountsAndNoOtherAccountGetsItByAskingFirst(String arn) {
        String movedAtStart = "topic::" + REGION + "::at-start";
        String plantedAfter = "topic::" + REGION + "::after";
        rawTopics.put(movedAtStart, topic(arn));
        start();
        rawTopics.put(plantedAfter, topic(arn));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + movedAtStart, plantedAfter), rawTopics.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(topics, movedAtStart, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(topics, plantedAfter, OTHERS_FIRST)));
    }

    @Test
    void aLegacySubscriptionPlatformApplicationAndEndpointWithoutAUsableAccountAreTheDefaultAccounts() {
        String blankAccount = arnIn("", "x");
        rawSubscriptions.put(SUBSCRIPTION_KEY, subscription(blankAccount, null, null));
        rawApps.put(APP_KEY, new PlatformApplication("app1", blankAccount, "GCM"));
        rawEndpoints.put(ENDPOINT_KEY, new PlatformEndpoint(null, APP_ARN, "token"));

        start();

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(subscriptions, SUBSCRIPTION_KEY,
                        OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(apps, APP_KEY, OTHERS_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(endpoints, ENDPOINT_KEY, OTHERS_FIRST)));
    }

    @Test
    void aLegacyTopicPlantedAfterStartIsNotGivenToAnotherAccountThatNamesItsArnFirst() {
        SnsService sns = start();
        rawTopics.put(TOPIC_KEY, topic(TOPIC_ARN));

        caller.set(OTHER);
        assertThrows(SnsResourceNotFoundException.class, () -> sns.listTagsForResource(TOPIC_ARN, REGION));

        caller.set(OWNER);
        assertEquals("alias/topic-key", sns.findTopicKey(TOPIC_ARN).orElseThrow());
        assertTrue(sns.listTagsForResource(TOPIC_ARN, REGION).isEmpty());
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheTopicKeyItsTopicStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawTopics, TOPIC_KEY, topic(TOPIC_ARN), topic(TOPIC_ARN));
    }

    @Test
    void whereTheOwnerAlreadyHoldsTheSubscriptionKeyItsSubscriptionStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawSubscriptions, SUBSCRIPTION_KEY,
                subscription(SUBSCRIPTION_ARN, OWNER, OWNER), subscription(SUBSCRIPTION_ARN, OWNER, OWNER));
    }

    @Test
    void whereTheOwnerAlreadyHoldsThePlatformApplicationKeyItsApplicationStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawApps, APP_KEY, new PlatformApplication("app1", APP_ARN, "GCM"),
                new PlatformApplication("app1", APP_ARN, "GCM"));
    }

    @Test
    void whereTheOwnerAlreadyHoldsThePlatformEndpointKeyItsEndpointStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawEndpoints, ENDPOINT_KEY,
                new PlatformEndpoint(ENDPOINT_ARN, APP_ARN, "token"),
                new PlatformEndpoint(ENDPOINT_ARN, APP_ARN, "token"));
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawTopics.put(TOPIC_KEY, topic(TOPIC_ARN));
        rawTopics.put(OWNER + "/" + TOPIC_KEY, topic(TOPIC_ARN));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawTopics.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(OWNER + "/" + TOPIC_KEY), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, rawTopics.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }

    private <V> void theOwnersEntryStaysAndTheOldOneGoes(InMemoryStorage<String, V> raw, String key, V stale,
                                                          V current) {
        raw.put(key, stale);
        raw.put(OWNER + "/" + key, current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(OWNER + "/" + key), raw.keys()),
                () -> assertSame(current, raw.get(OWNER + "/" + key).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }
}
