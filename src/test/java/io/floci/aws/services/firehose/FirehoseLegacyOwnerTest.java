package io.floci.aws.services.firehose;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.firehose.model.DeliveryStreamDescription;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * Delivery streams saved before stores kept accounts apart sit under bare keys, and the source checkpoint kept for a
 * stream, which names no account, under a bare key of its own. A stream goes to the account its ARN names, and its
 * checkpoint goes with it. A stream that names no usable account is the default account's.
 */
class FirehoseLegacyOwnerTest extends LegacyOwnerContract {

    private static final String NAME = "legacy-stream";
    private static final String KEY = REGION + "/" + NAME;

    private FirehoseService service;

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byArn("streams.json", KEY, "firehose", "deliverystream/" + NAME,
                FirehoseLegacyOwnerTest::stream));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower("source-iterators.json", KEY,
                new HashMap<>(Map.of("shardId-000000000000", "token"))));
    }

    @Override
    protected void start(StorageFactory stores) {
        service = new FirehoseService(stores, mock(S3Service.class), mock(KinesisService.class), regions,
                Clock.systemUTC(), mock(EmulatorConfig.class, Answers.RETURNS_DEEP_STUBS),
                mock(FirehoseParquetConverter.class), mock(FirehoseLambdaTransformer.class),
                mock(FirehoseDeliveryAccess.class));
    }

    @Test
    void theOwnerOfALegacyStreamFindsItThroughTheServiceAndNoOtherAccountDoes() {
        saveFor(OWNER);

        start();

        assertAll(
                () -> assertEquals("arn:aws:firehose:" + REGION + ":" + OWNER + ":deliverystream/" + NAME,
                        service.describeDeliveryStream(OWNER, REGION, NAME).getDeliveryStreamARN()),
                () -> assertThrows(AwsException.class, () -> service.describeDeliveryStream(OTHER, REGION, NAME)));
    }

    private static DeliveryStreamDescription stream(String arn) {
        DeliveryStreamDescription stream = new DeliveryStreamDescription();
        stream.setDeliveryStreamName(NAME);
        stream.setDeliveryStreamARN(arn);
        stream.setAccountId(AwsArnUtils.accountOrDefault(arn, null));
        return stream;
    }
}
