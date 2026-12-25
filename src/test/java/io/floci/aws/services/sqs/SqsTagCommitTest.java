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
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sqs:us-east-1:000000000000:tagged";
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    private final AtomicBoolean refuse = new AtomicBoolean();
    private InMemoryStorage<String, Queue> queues;
    private SqsService service;
    private SqsStoredResourceArns iam;
    private String url;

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
        iam = new SqsStoredResourceArns(service);
        url = service.createQueue("tagged", Map.of(), SEED, REGION).getQueueUrl();
    }

    @AfterEach
    void stop() {
        service.stop();
    }

    private Map<String, String> read(boolean viaStoredTags) {
        return viaStoredTags ? iam.storedTags(ARN) : service.listQueueTags(url, REGION);
    }

    private Map<String, String> held() {
        return queues.scan(key -> true).getFirst().getTags();
    }

    @Test
    void aQueueIsHeldWithTagsAndWithout() {
        service.createQueue("plain", Map.of(), Map.of(), REGION);
        String plain = ARN.replace("tagged", "plain");
        for (String held : List.of(ARN, plain)) {
            assertEquals(Optional.of(true), iam.holds(held));
        }
        for (String absent : List.of(ARN.replace("tagged", "absent"), plain.replace(REGION, "eu-central-1"))) {
            assertEquals(Optional.of(false), iam.holds(absent));
        }
        assertEquals(Optional.empty(), iam.holds("arn:aws:sns:us-east-1:000000000000:plain"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagQueue(url, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.untagQueue(url, List.of("env", "team"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagQueue(url, Map.of("env", "dev"), REGION));
        assertThrows(IllegalStateException.class, () -> service.untagQueue(url, List.of("team"), REGION));
        refuse.set(false);

        service.tagQueue(url, Map.of("owner", "ops"), REGION);

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, read(false));
        assertEquals(expected, read(true));
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = held();

        service.tagQueue(url, Map.of("env", "dev"), REGION);
        Map<String, String> middle = held();
        service.untagQueue(url, List.of("team"), REGION);

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertEquals(Map.of("env", "dev"), read(true));
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
