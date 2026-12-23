package io.floci.aws.services.sns;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.AllowingAuthorizers;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A Lambda endpoint ARN naming a Region no partition publishes is refused as AWS refuses it (us-east-1, 2026-12-17). */
class SnsLambdaEndpointUnknownRegionTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void anUnknownRegionInTheEndpointArnIsAnInvalidParameter() {
        SnsService sns = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), null, null,
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        Topic topic = sns.createTopic("t", null, null, "us-east-1");

        for (String region : new String[] {"local-1", "foo"}) {
            AwsException refused = assertThrows(AwsException.class, () -> sns.subscribe(topic.getTopicArn(), "lambda",
                    "arn:aws:lambda:" + region + ":" + ACCOUNT + ":function:f", "us-east-1", null));

            assertEquals("InvalidParameter", refused.getErrorCode());
            assertEquals(400, refused.getHttpStatus());
            assertEquals("Invalid parameter: Lambda endpoint ARN", refused.getMessage());
        }
    }

    @Test
    void anSqsOrFirehoseEndpointArnInAnUnknownRegionIsRefusedWithItsOwnWords() {
        SnsService sns = new SnsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT), null, null,
                allowServiceCalls(), AllowingAuthorizers::allowQueueKeys);
        Topic topic = sns.createTopic("t", null, null, "us-east-1");

        AwsException sqs = assertThrows(AwsException.class, () -> sns.subscribe(topic.getTopicArn(), "sqs",
                "arn:aws:sqs:local-1:" + ACCOUNT + ":q", "us-east-1", null));
        AwsException firehose = assertThrows(AwsException.class, () -> sns.subscribe(topic.getTopicArn(), "firehose",
                "arn:aws:firehose:local-1:" + ACCOUNT + ":deliverystream/s", "us-east-1", null));

        assertEquals("InvalidParameter", sqs.getErrorCode());
        assertEquals("Invalid parameter: SQS endpoint ARN", sqs.getMessage());
        assertEquals("InvalidParameter", firehose.getErrorCode());
        assertEquals("Invalid parameter: Firehose endpoint ARN", firehose.getMessage());
    }
}
