package io.floci.aws.services.sqs;

import io.floci.aws.services.sqs.model.Queue;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class SqsTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sqs:us-east-1:000000000000:tagged";

    private final RefusingStore<Queue> queues = new RefusingStore<>();
    private SqsService service;
    private SqsStoredResourceArns iam;
    private String url;

    @BeforeEach
    void setUp() {
        service = new SqsService(queues, 30, 1048576, "http://localhost:4566");
        iam = new SqsStoredResourceArns(service);
        url = service.createQueue("tagged", Map.of(), tags(), REGION).getQueueUrl();
    }

    @AfterEach
    void stop() {
        service.stop();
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

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(queues::refuse, tags -> service.tagQueue(url, tags, REGION),
                keys -> service.untagQueue(url, keys, REGION), () -> iam.storedTags(ARN),
                () -> service.listQueueTags(url, REGION));
    }

    @Test
    void aWriteReplacesTheMapWhole() {
        assertWritesReplaceTheMap(() -> queues.scan(key -> true).getFirst().getTags(), tags -> service.tagQueue(url, tags, REGION),
                keys -> service.untagQueue(url, keys, REGION));
    }
}
