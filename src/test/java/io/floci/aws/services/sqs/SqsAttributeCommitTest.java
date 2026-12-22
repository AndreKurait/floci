package io.floci.aws.services.sqs;

import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A queue's policy is an authorization input and one of its attributes: a store that refuses an attribute write must
 * leave the policy IAM evaluates, the other attributes and the modification time as the store holds them.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsAttributeCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sqs:us-east-1:000000000000:guarded";
    private static final String REPLACEMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    enum Write { SET_POLICY, CLEAR_POLICY, SET_OTHER_ATTRIBUTE, ADD_PERMISSION, REMOVE_PERMISSION }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private InMemoryStorage<String, Queue> queues;
    private SqsService service;
    private String url;
    private String seededPolicy;

    @BeforeEach
    void setUp() {
        queues = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Queue value) {
                refuseWhenAsked();
                super.put(key, value);
            }

            @Override
            public synchronized void putAllAtomically(Map<String, Queue> entries) {
                refuseWhenAsked();
                super.putAllAtomically(entries);
            }

            private void refuseWhenAsked() {
                if (refuse.get()) {
                    throw new IllegalStateException("the queue store refused the write");
                }
            }
        };
        service = new SqsService(queues, 30, 1048576, "http://localhost:4566");
        url = service.createQueue("guarded", Map.of("DelaySeconds", "1"), Map.of(), REGION).getQueueUrl();
        service.addPermission(url, "seed", List.of("111122223333"), List.of("SendMessage"), REGION);
        seededPolicy = service.findQueuePolicy(ARN).orElseThrow();
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    private void write(Write kind) {
        switch (kind) {
            case SET_POLICY -> service.setQueueAttributes(url, Map.of("Policy", REPLACEMENT), REGION);
            case CLEAR_POLICY -> service.setQueueAttributes(url, Map.of("Policy", ""), REGION);
            case SET_OTHER_ATTRIBUTE -> service.setQueueAttributes(url, Map.of("DelaySeconds", "9"), REGION);
            case ADD_PERMISSION -> service.addPermission(url, "added", List.of("444455556666"),
                    List.of("ReceiveMessage"), REGION);
            case REMOVE_PERMISSION -> service.removePermission(url, "seed", REGION);
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aRefusedWriteLeavesTheNextAuthorizationThePolicyTheStoreHolds(Write kind) {
        Queue stored = queues.scan(key -> true).getFirst();
        Map<String, String> attributes = Map.copyOf(stored.getAttributes());
        Instant modified = stored.getLastModifiedTimestamp();
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> write(kind));

        assertEquals(seededPolicy, service.findQueuePolicy(ARN).orElseThrow());
        assertEquals(attributes, stored.getAttributes());
        assertEquals(modified, stored.getLastModifiedTimestamp());
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteAfterARefusedOneStartsFromTheAttributesTheStoreHolds(Write kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> write(kind));
        refuse.set(false);

        service.setQueueAttributes(url, Map.of("VisibilityTimeout", "45"), REGION);

        Queue stored = queues.scan(key -> true).getFirst();
        assertEquals("45", stored.getAttributes().get("VisibilityTimeout"));
        assertEquals("1", stored.getAttributes().get("DelaySeconds"));
        assertEquals(seededPolicy, service.findQueuePolicy(ARN).orElseThrow());
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = queues.scan(key -> true).getFirst().getAttributes();

        service.setQueueAttributes(url, Map.of("Policy", REPLACEMENT), REGION);
        Map<String, String> after = queues.scan(key -> true).getFirst().getAttributes();

        assertEquals(seededPolicy, before.get("Policy"));
        assertEquals(REPLACEMENT, after.get("Policy"));
        assertEquals(REPLACEMENT, service.findQueuePolicy(ARN).orElseThrow());
        assertNotSame(before, after);
        assertTrue(before.containsKey("DelaySeconds"));
    }
}
