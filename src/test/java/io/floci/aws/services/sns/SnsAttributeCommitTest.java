package io.floci.aws.services.sns;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * A topic's policy is an authorization input and one of its attributes: a store that refuses an attribute write must
 * leave the policy IAM evaluates and the other attributes as the store holds them.
 */
class SnsAttributeCommitTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sns:us-east-1:123456789012:guarded";
    private static final String KEY = "topic::" + REGION + "::" + ARN;
    private static final String REPLACEMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    enum Write { SET_POLICY, SET_OTHER_ATTRIBUTE, REMOVE_ATTRIBUTE, ADD_PERMISSION, REMOVE_PERMISSION }

    private final AtomicBoolean refuse = new AtomicBoolean();
    private AccountAwareStorageBackend<Topic> topics;
    private SnsService service;
    private String seededPolicy;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, Topic> raw = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Topic value) {
                refuseWhenAsked();
                super.put(key, value);
            }

            @Override
            public synchronized void putAllAtomically(Map<String, Topic> entries) {
                refuseWhenAsked();
                super.putAllAtomically(entries);
            }

            private void refuseWhenAsked() {
                if (refuse.get()) {
                    throw new IllegalStateException("the topic store refused the write");
                }
            }
        };
        topics = new AccountAwareStorageBackend<>(raw, null, ACCOUNT);
        service = new SnsService(topics, new InMemoryStorage<>(), new RegionResolver(REGION, ACCOUNT),
                mock(SqsService.class), mock(LambdaService.class),
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        service.createTopic("guarded", Map.of(), Map.of(), REGION);
        service.setTopicAttributes(ARN, "DisplayName", "before", REGION);
        service.addPermission(ARN, "seed", List.of("111122223333"), List.of("Publish"), REGION);
        seededPolicy = service.findTopicPolicy(ARN).orElseThrow();
    }

    private void write(Write kind) {
        switch (kind) {
            case SET_POLICY -> service.setTopicAttributes(ARN, "Policy", REPLACEMENT, REGION);
            case SET_OTHER_ATTRIBUTE -> service.setTopicAttributes(ARN, "DisplayName", "after", REGION);
            case REMOVE_ATTRIBUTE -> service.removeTopicAttribute(ARN, "DisplayName", REGION);
            case ADD_PERMISSION -> service.addPermission(ARN, "added", List.of("444455556666"),
                    List.of("Subscribe"), REGION);
            case REMOVE_PERMISSION -> service.removePermission(ARN, "seed", REGION);
        }
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aRefusedWriteLeavesTheNextAuthorizationThePolicyTheStoreHolds(Write kind) {
        Topic stored = topics.get(KEY).orElseThrow();
        Map<String, String> attributes = Map.copyOf(stored.getAttributes());
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> write(kind));

        assertEquals(seededPolicy, service.findTopicPolicy(ARN).orElseThrow());
        assertEquals(attributes, stored.getAttributes());
    }

    @ParameterizedTest
    @EnumSource(Write.class)
    void aWriteAfterARefusedOneStartsFromTheAttributesTheStoreHolds(Write kind) {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> write(kind));
        refuse.set(false);

        service.setTopicAttributes(ARN, "DeliveryPolicy", "{}", REGION);

        Topic stored = topics.get(KEY).orElseThrow();
        assertEquals("before", stored.getAttributes().get("DisplayName"));
        assertEquals("{}", stored.getAttributes().get("DeliveryPolicy"));
        assertEquals(seededPolicy, service.findTopicPolicy(ARN).orElseThrow());
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = topics.get(KEY).orElseThrow().getAttributes();

        service.setTopicAttributes(ARN, "Policy", REPLACEMENT, REGION);
        Map<String, String> after = topics.get(KEY).orElseThrow().getAttributes();

        assertEquals(seededPolicy, before.get("Policy"));
        assertEquals(REPLACEMENT, after.get("Policy"));
        assertEquals(REPLACEMENT, service.findTopicPolicy(ARN).orElseThrow());
        assertNotSame(before, after);
    }
}
