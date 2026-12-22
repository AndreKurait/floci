package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliveryDestination;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchLogsDeliveryTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final AtomicBoolean refuse = new AtomicBoolean();
    private CloudWatchLogsDeliveryService service;
    private String sourceArn;
    private String destinationArn;
    private String deliveryArn;

    private <T> InMemoryStorage<String, T> refusingStore() {
        return new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, T value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the store refused the write");
                }
                super.put(key, value);
            }
        };
    }

    @BeforeEach
    void setUp() {
        service = new CloudWatchLogsDeliveryService(this.<DeliverySource>refusingStore(),
                this.<DeliveryDestination>refusingStore(), this.<Delivery>refusingStore(),
                new RegionResolver(REGION, ACCOUNT));
        sourceArn = service.putDeliverySource("src", "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/default",
                "EVENT_LOGS", null, tags(), REGION).getArn();
        destinationArn = service.putDeliveryDestination("dst", "json", "arn:aws:s3:::delivery-bucket", null,
                tags(), REGION).getArn();
        deliveryArn = service.createDelivery("src", destinationArn, null, null, null, null, tags(), REGION).getArn();
    }

    @Test
    void aRefusedTagWriteLeavesTheStoredTagsOfASourceADestinationAndADelivery() {
        refuse.set(true);

        for (String arn : List.of(sourceArn, destinationArn, deliveryArn)) {
            assertThrows(IllegalStateException.class,
                    () -> service.tag(arn, Map.of("env", "dev", "extra", "x"), REGION), arn);
            assertEquals(tags(), service.listTags(arn, REGION), arn);
        }
    }

    @Test
    void aRefusedUntagLeavesTheTagsInPlaceForTheNextAuthorization() {
        refuse.set(true);

        for (String arn : List.of(sourceArn, destinationArn, deliveryArn)) {
            assertThrows(IllegalStateException.class, () -> service.untag(arn, List.of("owner", "env"), REGION), arn);
            assertEquals(tags(), service.listTags(arn, REGION), arn);
        }
    }

    @Test
    void aWriteAfterARefusedOneStartsFromTheStoredTags() {
        refuse.set(true);
        assertThrows(IllegalStateException.class, () -> service.tag(deliveryArn, Map.of("env", "dev"), REGION));
        refuse.set(false);

        service.untag(deliveryArn, List.of("owner"), REGION);

        assertEquals(Map.of("env", "prod"), service.listTags(deliveryArn, REGION));
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
