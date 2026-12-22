package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import io.floci.aws.services.kinesis.model.KinesisStream;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * IAM reads the tags of the stream or consumer an ARN names in the account the ARN names, as it must for a request a
 * principal of another account makes on a resource its policy lets in: a Deny on the resource's tag has to see them.
 */
class KinesisStoredResourceArnsOwnerAccountTest {
    private static final String REGION = "us-east-1";
    private static final String CALLER = "111111111111";
    private static final String OWNER = "333333333333";
    private static final String ELSEWHERE = "444444444444";

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
    private final InMemoryStorage<String, KinesisStream> rawStreams = new InMemoryStorage<>();
    private final InMemoryStorage<String, KinesisConsumer> rawConsumers = new InMemoryStorage<>();
    private final KinesisService owner = serviceOf(OWNER);
    private final KinesisService caller = serviceOf(CALLER);
    private final KinesisStoredResourceArns iam = new KinesisStoredResourceArns(caller);

    private KinesisService serviceOf(String account) {
        return new KinesisService(new AccountAwareStorageBackend<>(rawStreams, null, account),
                new AccountAwareStorageBackend<>(rawConsumers, null, account), new RegionResolver(REGION, account), clock);
    }

    @Test
    void aStreamOfAnotherAccountIsReadWithItsOwnTagsAndNotTheCallersSameNamedOne() {
        String owned = owner.createStream("target", 1, REGION).getStreamArn();
        String callers = caller.createStream("target", 1, REGION).getStreamArn();
        owner.addTagsToStream("target", Map.of("team", "owner"), REGION);
        caller.addTagsToStream("target", Map.of("team", "caller"), REGION);
        assertEquals(Map.of("team", "owner"), iam.storedTags(owned));
        assertEquals(Map.of("team", "caller"), iam.storedTags(callers));
    }

    @Test
    void aConsumerOfAnotherAccountIsReadWithItsOwnTags() {
        String stream = owner.createStream("target", 1, REGION).getStreamArn();
        String consumer = owner.registerStreamConsumer(stream, "child", Map.of("team", "owner"), REGION).getConsumerArn();
        assertEquals(Map.of("team", "owner"), iam.storedTags(consumer));
    }

    @Test
    void anAccountThatHoldsNoSuchStreamNamesNoTags() {
        owner.createStream("target", 1, REGION);
        owner.addTagsToStream("target", Map.of("team", "owner"), REGION);
        String absent = AwsArnUtils.Arn.of("kinesis", REGION, ELSEWHERE, KinesisResourceType.STREAM.prefix() + "target").toString();
        assertEquals(Map.of(), iam.storedTags(absent));
    }
}
