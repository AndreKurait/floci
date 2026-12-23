package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Confirming a subscription that is stored under its pre-multi-account key first moves the record to its account's key,
 * as a write of its own, and only then changes and stores the confirmed attributes, so the one committing write is the
 * only one that carries the new attributes.
 */
class SnsConfirmationMigrationOrderTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String TOPIC = "arn:aws:sns:us-east-1:123456789012:guarded";

    @Test
    void theMigrationWriteSeesTheSubscriptionStillPendingAndTheCommitSeesItConfirmed() {
        AtomicReference<Subscription> watched = new AtomicReference<>();
        AtomicBoolean recording = new AtomicBoolean();
        List<String> pendingAtEachWrite = new ArrayList<>();
        InMemoryStorage<String, Subscription> raw = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Subscription value) {
                record();
                super.put(key, value);
            }

            @Override
            public synchronized void putAllAtomically(Map<String, Subscription> entries) {
                record();
                super.putAllAtomically(entries);
            }

            private void record() {
                if (recording.get()) {
                    pendingAtEachWrite.add(watched.get().getAttributes().get("PendingConfirmation"));
                }
            }
        };
        SnsService service = new SnsService(new AccountAwareStorageBackend<Topic>(new InMemoryStorage<>(), null, ACCOUNT),
                new AccountAwareStorageBackend<Subscription>(raw, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT), mock(SqsService.class),
                mock(LambdaService.class),
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        service.createTopic("guarded", Map.of(), Map.of(), REGION);
        Subscription subscription = service.subscribe(TOPIC, "email", "ops@example.com", REGION, Map.of());
        watched.set(subscription);
        String token = subscription.getAttributes().get("ConfirmationToken");
        // The record as a build before multi-account storage kept it: under the key without the account.
        String key = "sub::" + REGION + "::" + subscription.getSubscriptionArn();
        raw.delete(ACCOUNT + "/" + key);
        raw.put(key, subscription);
        recording.set(true);

        assertEquals(subscription.getSubscriptionArn(), service.confirmSubscription(TOPIC, token, REGION));

        assertTrue(pendingAtEachWrite.size() >= 2, "the record was moved, then stored: " + pendingAtEachWrite);
        assertEquals("true", pendingAtEachWrite.getFirst());
        assertEquals("false", pendingAtEachWrite.getLast());
    }
}
