package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.assertWritesReplaceTheMap;
import static io.floci.aws.testing.TagCommitAssertions.tags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class SnsTagCommitTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sns:us-east-1:123456789012:tagged";
    private static final String KEY = "topic::" + REGION + "::" + ARN;

    private final RefusingStore<Topic> raw = new RefusingStore<>();
    private AccountAwareStorageBackend<Topic> topics;
    private SnsService service;
    private SnsStoredResourceArns iam;

    @BeforeEach
    void setUp() {
        topics = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        service = new SnsService(topics, new InMemoryStorage<>(), regions, mock(SqsService.class),
                mock(LambdaService.class),
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        iam = new SnsStoredResourceArns(service);
        service.createTopic("tagged", Map.of(), tags(), REGION);
    }

    /** A topic is there tagged or not; of a subscription, a platform application and an endpoint SNS doesn't say. */
    @Test
    void aTopicIsHeldWithTagsAndWithout() {
        String plain = service.createTopic("plain", Map.of(), Map.of(), REGION).getTopicArn();
        for (String held : List.of(ARN, plain)) {
            assertEquals(Optional.of(true), iam.holds(held));
        }
        String topics = ARN.substring(0, ARN.lastIndexOf(':') + 1);
        for (String absent : List.of(topics + "absent", plain.replace(ACCOUNT, "111111111111"),
                plain.replace(REGION, "eu-central-1"))) {
            assertEquals(Optional.of(false), iam.holds(absent));
        }
        for (String other : List.of(plain + ":0f4e2b0a", topics + "app/GCM/a", topics + "endpoint/GCM/a/1",
                "arn:aws:sqs:us-east-1:000000000000:plain")) {
            assertEquals(Optional.empty(), iam.holds(other));
        }
    }

    @Test
    void aRefusedTagWriteLeavesTheTagsTheStoreHolds() {
        assertRefusedWritesLeaveTags(raw::refuse, tags -> service.tagResource(ARN, tags, REGION),
                keys -> service.untagResource(ARN, keys, REGION), () -> iam.storedTags(ARN),
                () -> service.listTagsForResource(ARN, REGION));
    }

    @Test
    void aWriteReplacesTheMapWhole() {
        assertWritesReplaceTheMap(() -> topics.get(KEY).orElseThrow().getTags(), tags -> service.tagResource(ARN, tags, REGION),
                keys -> service.untagResource(ARN, keys, REGION));
    }
}
