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
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/** Tags are an authorization input: a refused store write must leave every reader the tags the store holds. */
class SnsTagCommitTest {
    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:sns:us-east-1:123456789012:tagged";
    private static final String KEY = "topic::" + REGION + "::" + ARN;
    private static final Map<String, String> SEED = Map.of("env", "prod", "team", "blue");

    private final AtomicBoolean refuse = new AtomicBoolean();
    private AccountAwareStorageBackend<Topic> topics;
    private SnsService service;
    private SnsStoredResourceArns iam;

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
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        service = new SnsService(topics, new InMemoryStorage<>(), regions, mock(SqsService.class),
                mock(LambdaService.class),
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        iam = new SnsStoredResourceArns(service);
        service.createTopic("tagged", Map.of(), SEED, REGION);
    }

    private Map<String, String> read(boolean viaStoredTags) {
        return viaStoredTags ? iam.storedTags(ARN) : service.listTagsForResource(ARN, REGION);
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

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedTagWriteLeavesTheNextAuthorizationTheTagsTheStoreHolds(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(ARN, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization(boolean viaStoredTags) {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagResource(ARN, List.of("env", "team"), REGION));

        assertEquals(SEED, read(viaStoredTags));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheTagsTheStoreHolds() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(ARN, Map.of("env", "dev"), REGION));
        assertThrows(IllegalStateException.class, () -> service.untagResource(ARN, List.of("team"), REGION));
        refuse.set(false);

        service.tagResource(ARN, Map.of("owner", "ops"), REGION);

        Map<String, String> expected = Map.of("env", "prod", "team", "blue", "owner", "ops");
        assertEquals(expected, read(false));
        assertEquals(expected, read(true));
    }

    @Test
    void aSuccessfulWriteReplacesTheMapWholeAndNeverChangesAMapAReaderTook() {
        Map<String, String> before = topics.get(KEY).orElseThrow().getTags();

        service.tagResource(ARN, Map.of("env", "dev"), REGION);
        Map<String, String> middle = topics.get(KEY).orElseThrow().getTags();
        service.untagResource(ARN, List.of("team"), REGION);

        assertEquals(SEED, before);
        assertEquals(Map.of("env", "dev", "team", "blue"), middle);
        assertEquals(Map.of("env", "dev"), read(true));
        assertNotSame(before, middle);
        assertThrows(UnsupportedOperationException.class, () -> middle.put("late", "write"));
    }
}
