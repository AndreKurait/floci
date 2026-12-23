package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.RegionResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KinesisCursorsTest {

    private static final String REGION = "us-east-1";

    private KinesisService kinesis;

    @BeforeEach
    void setUp() {
        kinesis = new KinesisService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, "000000000000"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRIM_HORIZON", "LATEST"})
    void aShardIteratorNamesTheStreamTheServiceMintedItFor(String type) {
        kinesis.createStream("order-events", 1, REGION);
        String shardId = kinesis.describeStream("order-events", REGION).getShards().getFirst().getShardId();
        String iterator = kinesis.getShardIterator("order-events", shardId, type, null, REGION);

        assertEquals(Optional.of("order-events"), KinesisCursors.streamOfShardIterator(iterator));
    }

    @Test
    void aShardIteratorWithoutATimestampSlotNamesItsStream() {
        assertEquals(Optional.of("orders"), KinesisCursors.streamOfShardIterator(
                Base64.getEncoder().encodeToString("orders|shardId-000000000000|TRIM_HORIZON||0"
                        .getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void aShardIteratorThatIsNoIteratorNamesNoStream() {
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardIterator(null));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardIterator(""));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardIterator("not base64 at all!"));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardIterator(
                Base64.getEncoder().encodeToString("orders|shardId|TRIM_HORIZON".getBytes(StandardCharsets.UTF_8))));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardIterator(
                Base64.getEncoder().encodeToString("|shardId|TRIM_HORIZON||0".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void aShardsTokenNamesTheStreamItsScopeNames() {
        assertEquals(Optional.of("order-events"), KinesisCursors.streamOfShardsToken(
                KinesisJsonHandler.encodeNextToken("order-events", "shardId-000000000001", 1_700_000_000_000L)));
    }

    @Test
    void aTokenOfListStreamsOrOfNoKindNamesNoStream() {
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken(null));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken(""));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken("not base64 at all!"));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken(
                KinesisJsonHandler.encodeNextToken("ListStreams|us-east-1", "orders", 1_700_000_000_000L)));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken(Base64Url.encode("orders")));
        assertEquals(Optional.empty(), KinesisCursors.streamOfShardsToken(Base64Url.encode("|cursor|1700000000000")));
    }
}
