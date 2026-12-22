package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import io.floci.aws.services.kinesis.model.KinesisStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.ACCOUNT;
import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.DENY;
import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.POLICY;
import static io.floci.aws.services.kinesis.KinesisResourcePolicyServiceTest.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Tag writes and the resource policies that read those tags stay whole when a write is refused or interleaved. */
class KinesisResourcePolicyTagCompositionTest {
    private final RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    @Test
    void tagReplacementsLeaveBothPoliciesAndTheOtherResourcesTagsAlone() {
        KinesisService service = new KinesisService(new InMemoryStorage<>(), new InMemoryStorage<>(), regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        KinesisConsumer consumer = service.registerStreamConsumer(parent, "child", Map.of("remove", "yes"), REGION);
        String child = consumer.getConsumerArn();
        service.putResourcePolicy(parent, POLICY, REGION);
        service.putResourcePolicy(child, DENY, REGION);
        service.tagResource(child, Map.of("owner", "new"), REGION);
        service.untagResource(child, List.of("remove"), REGION);
        service.tagResource(parent, Map.of("owner", "parent"), REGION);
        assertEquals(Map.of("owner", "new"), service.listTagsForResource(child, REGION));
        assertEquals(Map.of("owner", "new"), service.resourcePolicyTags(child, REGION));
        assertEquals(Map.of("owner", "parent"), service.resourcePolicyTags(parent, REGION));
        KinesisConsumer after = service.describeStreamConsumer(null, null, child, REGION);
        assertEquals(consumer.getConsumerName(), after.getConsumerName());
        assertEquals(parent, after.getStreamArn());
        assertEquals(POLICY, service.getResourcePolicy(parent, REGION));
        assertEquals(DENY, service.getResourcePolicy(child, REGION));
    }

    @Test
    void invalidSameArnRegistrationDoesNotClearTheExistingPolicy() {
        KinesisService service = new KinesisService(new InMemoryStorage<>(), new InMemoryStorage<>(), regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        KinesisConsumer original = service.registerStreamConsumer(parent, "child", Map.of("owner", "old"), REGION);
        service.putResourcePolicy(original.getConsumerArn(), POLICY, REGION);
        AwsException error = assertThrows(AwsException.class, () ->
                service.registerStreamConsumer(parent, "child", Map.of("aws:reserved", "no"), REGION));
        assertEquals("InvalidArgumentException", error.getErrorCode());
        assertSame(original, service.describeStreamConsumer(null, null, original.getConsumerArn(), REGION));
        assertEquals(POLICY, service.getResourcePolicy(original.getConsumerArn(), REGION));
    }

    @Test
    void retainedConsumerCannotBeTaggedThroughARecreatedParent() {
        InMemoryStorage<String, KinesisConsumer> consumers = new InMemoryStorage<>();
        KinesisService service = new KinesisService(new InMemoryStorage<>(), consumers, regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        KinesisConsumer original = service.registerStreamConsumer(parent, "child", Map.of("owner", "old"), REGION);
        String child = original.getConsumerArn();
        service.deleteStream("target", REGION);
        assertTrue(consumers.get(REGION + "::" + child).isEmpty());
        // A legacy persisted consumer must still be fenced when restored after its parent was deleted.
        consumers.put(REGION + "::" + child, original);
        service.createStream("target", 1, REGION);
        service.putResourcePolicy(parent, POLICY, REGION);
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.tagResource(child, Map.of("owner", "new"), REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.untagResource(child, List.of("owner"), REGION)).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.listTagsForResource(child, REGION)).getErrorCode());
        assertSame(original, consumers.get(REGION + "::" + child).orElseThrow());
        assertEquals(Map.of("owner", "old"), original.getTags());
        assertEquals(POLICY, service.getResourcePolicy(parent, REGION));
    }

    @Test
    void iamReadsNoTagsOfAConsumerRetainedThroughARecreatedParent() {
        InMemoryStorage<String, KinesisConsumer> consumers = new InMemoryStorage<>();
        KinesisService service = new KinesisService(new InMemoryStorage<>(), consumers, regions, clock);
        KinesisStoredResourceArns iam = new KinesisStoredResourceArns(service, regions);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        KinesisConsumer original = service.registerStreamConsumer(parent, "child", Map.of("owner", "old"), REGION);
        String child = original.getConsumerArn();
        assertEquals(Map.of("owner", "old"), iam.storedTags(child));
        service.deleteStream("target", REGION);
        consumers.put(REGION + "::" + child, original);
        service.createStream("target", 1, REGION);
        service.addTagsToStream("target", Map.of("owner", "parent"), REGION);
        assertEquals(Map.of(), iam.storedTags(child));
        assertEquals(Map.of("owner", "parent"), iam.storedTags(parent));
        assertThrows(AwsException.class, () -> service.tagResource(child, Map.of("owner", "new"), REGION));
        assertEquals(Map.of(), iam.storedTags(child));
        assertEquals(Map.of("owner", "old"), original.getTags());

        // The fixed clock gives a consumer of the recreated stream the retained record's ARN.
        KinesisConsumer current = service.registerStreamConsumer(parent, "child", Map.of("owner", "current"), REGION);
        assertEquals(child, current.getConsumerArn());
        service.tagResource(child, Map.of("team", "current"), REGION);
        assertEquals(Map.of("owner", "current", "team", "current"), iam.storedTags(child));
        assertEquals(Map.of("owner", "current", "team", "current"), service.listTagsForResource(child, REGION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedConsumerTagCommitPreservesOldTagsAndPolicies(boolean remove) {
        AtomicBoolean fail = new AtomicBoolean();
        InMemoryStorage<String, KinesisConsumer> consumers = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, KinesisConsumer value) {
                if (fail.get()) {
                    throw new IllegalStateException("owned tag commit refusal");
                }
                super.put(key, value);
            }
        };
        KinesisService service = new KinesisService(new InMemoryStorage<>(), consumers, regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        KinesisConsumer original = service.registerStreamConsumer(parent, "child", Map.of("owner", "old"), REGION);
        String child = original.getConsumerArn();
        service.putResourcePolicy(parent, POLICY, REGION);
        service.putResourcePolicy(child, DENY, REGION);
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> {
            if (remove) {
                service.untagResource(child, List.of("owner"), REGION);
            } else {
                service.tagResource(child, Map.of("owner", "new"), REGION);
            }
        });
        assertSame(original, service.describeStreamConsumer(null, null, child, REGION));
        assertEquals(Map.of("owner", "old"), service.resourcePolicyTags(child, REGION));
        assertEquals(POLICY, service.getResourcePolicy(parent, REGION));
        assertEquals(DENY, service.getResourcePolicy(child, REGION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStreamTagCommitPreservesOldTagsAndBothPolicies(boolean remove) {
        AtomicBoolean fail = new AtomicBoolean();
        InMemoryStorage<String, KinesisStream> streams = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, KinesisStream value) {
                if (fail.get()) {
                    throw new IllegalStateException("owned stream tag commit refusal");
                }
                super.put(key, value);
            }
        };
        KinesisService service = new KinesisService(streams, new InMemoryStorage<>(), regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        String child = service.registerStreamConsumer(parent, "child", REGION).getConsumerArn();
        service.addTagsToStream("target", Map.of("owner", "old"), REGION);
        service.putResourcePolicy(parent, POLICY, REGION);
        service.putResourcePolicy(child, DENY, REGION);
        KinesisStream original = service.describeStream("target", REGION);
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> {
            if (remove) {
                service.untagResource(parent, List.of("owner"), REGION);
            } else {
                service.tagResource(parent, Map.of("owner", "new"), REGION);
            }
        });
        assertSame(original, service.describeStream("target", REGION));
        assertEquals(Map.of("owner", "old"), service.resourcePolicyTags(parent, REGION));
        assertEquals(POLICY, service.getResourcePolicy(parent, REGION));
        assertEquals(DENY, service.getResourcePolicy(child, REGION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedStreamTagApiCommitPreservesOldTags(boolean remove) {
        AtomicBoolean fail = new AtomicBoolean();
        InMemoryStorage<String, KinesisStream> streams = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, KinesisStream value) {
                if (fail.get()) {
                    throw new IllegalStateException("owned stream tag commit refusal");
                }
                super.put(key, value);
            }
        };
        KinesisService service = new KinesisService(streams, new InMemoryStorage<>(), regions, clock);
        service.createStream("target", 1, REGION);
        service.addTagsToStream("target", Map.of("owner", "old"), REGION);
        fail.set(true);
        assertThrows(IllegalStateException.class, () -> {
            if (remove) {
                service.removeTagsFromStream("target", List.of("owner"), REGION);
            } else {
                service.addTagsToStream("target", Map.of("owner", "new"), REGION);
            }
        });
        assertEquals(Map.of("owner", "old"), service.listTagsForStream("target", REGION));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void consumerTagAndDeregisterSerializeInEitherOrder(boolean deleteFirst) throws Exception {
        AtomicBoolean parked = new AtomicBoolean();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        InMemoryStorage<String, KinesisConsumer> consumers = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, KinesisConsumer value) {
                if (!deleteFirst && parked.get()) {
                    entered.countDown();
                    await(release);
                }
                super.put(key, value);
            }

            @Override
            public synchronized void delete(String key) {
                if (deleteFirst && parked.get()) {
                    entered.countDown();
                    await(release);
                }
                super.delete(key);
            }
        };
        KinesisService service = new KinesisService(new InMemoryStorage<>(), consumers, regions, clock);
        String parent = service.createStream("target", 1, REGION).getStreamArn();
        String child = service.registerStreamConsumer(parent, "child", Map.of("owner", "old"), REGION).getConsumerArn();
        service.putResourcePolicy(parent, POLICY, REGION);
        service.putResourcePolicy(child, DENY, REGION);
        parked.set(true);
        Runnable tagging = () -> service.tagResource(child, Map.of("owner", "new"), REGION);
        Runnable deleting = () -> service.deregisterStreamConsumer(null, null, child, REGION);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(deleteFirst ? deleting : tagging);
            try {
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                CountDownLatch secondStarted = new CountDownLatch(1);
                Future<?> second = executor.submit(() -> {
                    secondStarted.countDown();
                    if (deleteFirst) {
                        assertEquals("ResourceNotFoundException",
                                assertThrows(AwsException.class, tagging::run).getErrorCode());
                    } else {
                        deleting.run();
                    }
                });
                assertTrue(secondStarted.await(10, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> second.get(100, TimeUnit.MILLISECONDS));
                release.countDown();
                first.get(10, TimeUnit.SECONDS);
                second.get(10, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
        assertTrue(consumers.keys().isEmpty());
        assertEquals(POLICY, service.getResourcePolicy(parent, REGION));
        assertThrows(AwsException.class, () -> service.getResourcePolicy(child, REGION));
        String recreated = service.registerStreamConsumer(parent, "child", REGION).getConsumerArn();
        assertEquals(child, recreated);
        assertEquals("{}", service.getResourcePolicy(recreated, REGION));
        assertEquals(Map.of(), service.listTagsForResource(recreated, REGION));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new AssertionError(error);
        }
    }
}
