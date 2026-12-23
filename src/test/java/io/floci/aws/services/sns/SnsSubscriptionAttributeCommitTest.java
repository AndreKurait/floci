package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * A subscription's role ARN, filter policy and confirmation state, and a platform application's and endpoint's
 * Enabled flag, decide what is delivered and what is authorized: a store that refuses a write of them must leave the
 * stored values as they were.
 */
class SnsSubscriptionAttributeCommitTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:123456789012:guarded";
    private static final String ROLE = "arn:aws:iam::123456789012:role/seed";
    private static final String FILTER = "{\"store\":[\"seed\"]}";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private SnsService service;
    private Subscription subscription;
    private String applicationArn;
    private String endpointArn;
    private PlatformEndpoint endpoint;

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
        service = new SnsService(new AccountAwareStorageBackend<Topic>(new InMemoryStorage<>(), null, ACCOUNT),
                new AccountAwareStorageBackend<Subscription>(new Refusing<>(), null, ACCOUNT),
                new Refusing<PlatformApplication>(), new Refusing<PlatformEndpoint>(),
                new RegionResolver(REGION, ACCOUNT), mock(SqsService.class), mock(LambdaService.class),
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        service.createTopic("guarded", Map.of(), Map.of(), REGION);
        subscription = service.subscribe(TOPIC, "email", "ops@example.com", REGION, Map.of());
        service.setSubscriptionAttribute(subscription.getSubscriptionArn(), "SubscriptionRoleArn", ROLE, REGION);
        service.setSubscriptionAttribute(subscription.getSubscriptionArn(), "FilterPolicy", FILTER, REGION);
        applicationArn = service.createPlatformApplication("app", "GCM", Map.of(), REGION).getArn();
        endpoint = service.createPlatformEndpoint(applicationArn, "token-1", "data", Map.of(), REGION);
        endpointArn = endpoint.getArn();
    }

    private Map<String, String> subscriptionAttributes() {
        return service.getSubscriptionAttributes(subscription.getSubscriptionArn(), REGION);
    }

    @Test
    void aRefusedAttributeWriteLeavesTheStoredRoleArnAndFilterPolicy() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.setSubscriptionAttribute(
                subscription.getSubscriptionArn(), "SubscriptionRoleArn", "arn:aws:iam::123456789012:role/other", REGION));
        assertThrows(IllegalStateException.class, () -> service.setSubscriptionAttribute(
                subscription.getSubscriptionArn(), "FilterPolicy", "{\"store\":[\"other\"]}", REGION));

        assertEquals(ROLE, subscriptionAttributes().get("SubscriptionRoleArn"));
        assertEquals(FILTER, subscriptionAttributes().get("FilterPolicy"));
        assertEquals(ROLE, subscription.getAttributes().get("SubscriptionRoleArn"));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheAttributesTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.setSubscriptionAttribute(
                subscription.getSubscriptionArn(), "FilterPolicy", "{\"store\":[\"other\"]}", REGION));
        refuse.set(false);

        service.setSubscriptionAttribute(subscription.getSubscriptionArn(), "RawMessageDelivery", "true", REGION);

        assertEquals(ROLE, subscriptionAttributes().get("SubscriptionRoleArn"));
        assertEquals(FILTER, subscriptionAttributes().get("FilterPolicy"));
        assertEquals("true", subscriptionAttributes().get("RawMessageDelivery"));
    }

    @Test
    void aRefusedConfirmationLeavesTheSubscriptionPendingWithItsToken() {
        String token = subscription.getAttributes().get("ConfirmationToken");
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.confirmSubscription(TOPIC, token, REGION));

        assertEquals("true", subscriptionAttributes().get("PendingConfirmation"));
        assertEquals(token, subscription.getAttributes().get("ConfirmationToken"));
        refuse.set(false);
        assertEquals(subscription.getSubscriptionArn(), service.confirmSubscription(TOPIC, token, REGION));
        assertEquals("false", subscriptionAttributes().get("PendingConfirmation"));
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = subscription.getAttributes();

        service.setSubscriptionAttribute(subscription.getSubscriptionArn(), "FilterPolicy", "{\"store\":[\"new\"]}", REGION);

        assertEquals(FILTER, before.get("FilterPolicy"));
        assertNotSame(before, subscription.getAttributes());
    }

    @Test
    void aRefusedPlatformApplicationWriteLeavesTheApplicationEnabled() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.setPlatformApplicationAttributes(applicationArn, Map.of("Enabled", "false"), REGION));

        assertEquals("true", service.getPlatformApplicationAttributes(applicationArn, REGION).get("Enabled"));
        refuse.set(false);
        service.setPlatformApplicationAttributes(applicationArn, Map.of("Enabled", "false"), REGION);
        assertEquals("false", service.getPlatformApplicationAttributes(applicationArn, REGION).get("Enabled"));
    }

    @Test
    void aRefusedEndpointWriteLeavesTheEndpointEnabledWithItsToken() {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.setEndpointAttributes(
                endpointArn, Map.of("Enabled", "false", "Token", "token-2"), REGION));

        Map<String, String> attributes = service.getEndpointAttributes(endpointArn, REGION);
        assertEquals("true", attributes.get("Enabled"));
        assertEquals("token-1", attributes.get("Token"));
        assertEquals("token-1", endpoint.getToken());
    }
}
