package io.floci.aws.services.kms;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kms.model.KmsKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A key policy is an authorization input: a refused store write must leave every reader the policy the store holds. */
class KmsKeyPolicyCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"Replaced\","
            + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
            + "\"Action\":\"kms:Describe*\",\"Resource\":\"*\"}]}";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private final AtomicBoolean hold = new AtomicBoolean();
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private KmsService kms;
    private KmsKey key;
    private String original;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, KmsKey> keys = new InMemoryStorage<>() {
            @Override
            public void put(String id, KmsKey value) {
                if (hold.getAndSet(false)) {
                    entered.countDown();
                    try {
                        assertTrue(release.await(10, TimeUnit.SECONDS), "the held write was never released");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                }
                if (refuse.get()) {
                    throw new IllegalStateException("the key store refused the write");
                }
                super.put(id, value);
            }
        };
        kms = new KmsService(keys, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT));
        key = kms.createKey("guarded", null, Map.of(), REGION);
        original = kms.buildDefaultKeyPolicy();
    }

    private void assertEveryReaderSees(String policy) {
        assertEquals(Optional.of(policy), kms.findKeyPolicy(key.getArn()));
        assertEquals(policy, kms.findKeyPolicyMaterial(key.getArn()).orElseThrow().policy());
        assertEquals(policy, kms.getKeyPolicy(key.getKeyId(), REGION).get("Policy"));
        assertEquals(policy, kms.describeKey(key.getKeyId(), REGION).getPolicy());
    }

    @Test
    void aRefusedPolicyWriteLeavesEveryReaderThePolicyTheStoreHolds() {
        assertEveryReaderSees(original);
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> kms.putKeyPolicy(key.getKeyId(), OTHER_POLICY, REGION));

        assertEveryReaderSees(original);
    }

    @Test
    void aWriteAfterARefusedOneStartsFromThePolicyTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> kms.putKeyPolicy(key.getKeyId(), OTHER_POLICY, REGION));
        refuse.set(false);

        kms.putKeyPolicy(key.getKeyId(), OTHER_POLICY, REGION);

        assertEveryReaderSees(OTHER_POLICY);
    }

    @Test
    void aKeyAReaderTookKeepsItsPolicyAfterALaterWrite() {
        KmsKey before = kms.describeKey(key.getKeyId(), REGION);

        kms.putKeyPolicy(key.getKeyId(), OTHER_POLICY, REGION);

        assertEquals(original, before.getPolicy());
        assertNotSame(before, kms.describeKey(key.getKeyId(), REGION));
        assertEveryReaderSees(OTHER_POLICY);
    }

    @Test
    void aReaderDoesNotSeeANewPolicyWhileItIsStillBeingStored() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            hold.set(true);
            Future<?> write = pool.submit(() -> kms.putKeyPolicy(key.getKeyId(), OTHER_POLICY, REGION));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the policy write never reached the store");

            assertEquals(Optional.of(original), kms.findKeyPolicy(key.getArn()));

            release.countDown();
            write.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }

        assertEveryReaderSees(OTHER_POLICY);
    }
}
