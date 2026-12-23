package io.floci.aws.services.cloudwatch.metricstreams;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.metricstreams.model.MetricStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchMetricStreamTagCommitTest {
    private static final String REGION = "us-east-1";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private CloudWatchMetricStreamsService service;
    private String arn;

    @BeforeEach
    void setUp() {
        InMemoryStorage<String, MetricStream> streams = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, MetricStream value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the stream store refused the write");
                }
                super.put(key, value);
            }
        };
        service = new CloudWatchMetricStreamsService(streams, new RegionResolver(REGION, "000000000000"));
        MetricStream stream = new MetricStream();
        stream.setName("tagged");
        stream.setFirehoseArn("arn:aws:firehose:us-east-1:000000000000:deliverystream/metrics");
        stream.setRoleArn("arn:aws:iam::000000000000:role/metric-stream-role");
        stream.setOutputFormat("json");
        stream.setTags(new LinkedHashMap<>(Map.of("owner", "platform", "env", "prod")));
        arn = service.putMetricStream(stream, REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTags() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aRefusedUntagLeavesTheTagInPlaceForTheNextAuthorization() {
        refuse.set(true);

        assertThrows(IllegalStateException.class,
                () -> service.untagResource(arn, List.of("owner", "env"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "prod"), service.listTagsForResource(arn, REGION));
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev"), REGION));
        refuse.set(false);

        service.untagResource(arn, List.of("owner"), REGION);

        assertEquals(Map.of("env", "prod"), service.listTagsForResource(arn, REGION));
    }
}
