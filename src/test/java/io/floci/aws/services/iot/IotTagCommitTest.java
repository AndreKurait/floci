package io.floci.aws.services.iot;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.ThreadStates.awaitState;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;

/**
 * The tags of a policy and of a topic rule are authorization inputs IAM reads from the stored resource, and those of a
 * thing and a certificate are kept the same way: a store that refuses a tag write must leave the tags unchanged, and
 * every writer of the resource takes the lock the tag writers take.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class IotTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private static FlociCertificateAuthority certificateAuthority;

    @BeforeAll
    static void certificateAuthority(@TempDir Path tlsDir) {
        certificateAuthority = FlociCertificateAuthority.loadOrCreate(tlsDir);
    }

    private final IotServiceTestSupport support = new IotServiceTestSupport(REGION, certificateAuthority);
    private final IotService service = support.service;

    private static JsonNode rule() {
        return JacksonConfig.jsonMapper().readTree("{\"sql\":\"SELECT * FROM 'a'\",\"actions\":[]}");
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }

    private void assertRefusedWritesLeaveTags(AccountAwareStorageBackend<?> store, String arn) {
        service.tagResource(arn, tags());
        doThrow(new IllegalStateException("the store refused the write")).when(store).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags(), service.listTagsForResource(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));
        assertEquals(tags(), service.listTagsForResource(arn));

        doCallRealMethod().when(store).put(any(), any());
        service.untagResource(arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn));
    }

    @Test
    void aRefusedPolicyTagWriteLeavesTheTagsIamReads() {
        String arn = service.createPolicy("guarded", POLICY, REGION).getPolicyArn();
        service.tagResource(arn, tags());
        doThrow(new IllegalStateException("the store refused the write")).when(support.policies).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        assertEquals(tags(), service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner")));
        assertEquals(tags(), service.storedTags(arn));
    }

    @Test
    void aRefusedRuleTagWriteLeavesTheTagsIamReads() {
        String arn = service.createTopicRule("guarded_rule", rule(), REGION).getRuleArn();
        service.tagResource(arn, tags());
        doThrow(new IllegalStateException("the store refused the write")).when(support.topicRules).put(any(), any());

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev")));
        assertEquals(tags(), service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner")));
        assertEquals(tags(), service.storedTags(arn));
    }

    @Test
    void aRefusedThingOrCertificateTagWriteLeavesTheTags() {
        assertRefusedWritesLeaveTags(support.things, service.createThing("guarded", Map.of(), REGION).getThingArn());
        assertRefusedWritesLeaveTags(support.certificates,
                service.createKeysAndCertificate(false, REGION).getCertificateArn());
    }

    @Test
    void aPolicyVersionWriteWaitsForATagWriteInFlight() throws Exception {
        String arn = service.createPolicy("guarded", POLICY, REGION).getPolicyArn();
        service.tagResource(arn, tags());

        assertWaits(support.policies, () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.createPolicyVersion("guarded", POLICY, false, REGION));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.storedTags(arn));
        assertEquals(2, service.listPolicyVersions("guarded", REGION).size());
    }

    @Test
    void aRuleWriteWaitsForATagWriteInFlight() throws Exception {
        String arn = service.createTopicRule("guarded_rule", rule(), REGION).getRuleArn();
        service.tagResource(arn, tags());

        assertWaits(support.topicRules, () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.setTopicRuleEnabled("guarded_rule", false, REGION));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.storedTags(arn));
        assertTrue(service.getTopicRule("guarded_rule", REGION).isRuleDisabled());
    }

    @Test
    void aCertificateUpdateWaitsForATagWriteInFlight() throws Exception {
        String id = service.createKeysAndCertificate(false, REGION).getCertificateId();
        String arn = service.describeCertificate(id, REGION).getCertificateArn();

        assertWaits(support.certificates, () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.updateCertificate(id, "INACTIVE", REGION));

        assertEquals(Map.of("env", "dev"), service.listTagsForResource(arn));
    }

    @Test
    void aThingUpdateWaitsForATagWriteInFlight() throws Exception {
        String arn = service.createThing("guarded", Map.of(), REGION).getThingArn();

        assertWaits(support.things, () -> service.tagResource(arn, Map.of("env", "dev")),
                () -> service.updateThing("guarded", Map.of("k", "v"), null, REGION));

        assertEquals(Map.of("env", "dev"), service.listTagsForResource(arn));
        assertFalse(service.describeThing("guarded", REGION).getAttributes().isEmpty());
    }

    /** Parks the first write the store takes, runs {@code waiting}, and asserts it blocks until the write is released. */
    private static void assertWaits(AccountAwareStorageBackend<?> store, Runnable parkedOperation,
                                    Runnable waitingOperation) throws Exception {
        CountDownLatch parked = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        doAnswer(invocation -> {
            parked.countDown();
            released.await();
            return invocation.callRealMethod();
        }).doCallRealMethod().when(store).put(any(), any());
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = executor.submit(parkedOperation);
            assertTrue(parked.await(5, TimeUnit.SECONDS), "the first write reached the store");
            AtomicReference<Thread> thread = new AtomicReference<>();
            CountDownLatch started = new CountDownLatch(1);
            Future<?> second = executor.submit(() -> {
                thread.set(Thread.currentThread());
                started.countDown();
                waitingOperation.run();
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            awaitState(thread.get(), Set.of(Thread.State.BLOCKED, Thread.State.WAITING), Duration.ofSeconds(5),
                    "the second write");
            assertFalse(second.isDone(), "the second write must wait for the first");
            released.countDown();
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        } finally {
            released.countDown();
            executor.shutdownNow();
        }
    }
}
