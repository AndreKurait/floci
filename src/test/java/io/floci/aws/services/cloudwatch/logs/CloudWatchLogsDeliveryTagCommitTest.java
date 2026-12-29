package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliveryDestination;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import io.floci.aws.testing.RefusingStore;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
import static io.floci.aws.testing.TagCommitAssertions.tags;

/** Tags are an authorization input: a store that refuses a tag or untag write must leave readers the stored tags. */
class CloudWatchLogsDeliveryTagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void aRefusedTagWriteLeavesTheStoredTagsOfASourceADestinationAndADelivery() {
        RefusingStore<DeliverySource> sources = new RefusingStore<>();
        RefusingStore<DeliveryDestination> destinations = new RefusingStore<>();
        RefusingStore<Delivery> deliveries = new RefusingStore<>();
        CloudWatchLogsDeliveryService service = new CloudWatchLogsDeliveryService(sources, destinations, deliveries,
                new RegionResolver(REGION, ACCOUNT));
        String source = service.putDeliverySource("src", "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/default",
                "EVENT_LOGS", null, tags(), REGION).getArn();
        String destination = service.putDeliveryDestination("dst", "json", "arn:aws:s3:::delivery-bucket", null,
                tags(), REGION).getArn();
        String delivery = service.createDelivery("src", destination, null, null, null, null, tags(), REGION).getArn();

        Map.of(source, sources, destination, destinations, delivery, deliveries).forEach((arn, store) ->
                assertRefusedWritesLeaveTags(store::refuse, tags -> service.tag(arn, tags, REGION),
                        keys -> service.untag(arn, keys, REGION), () -> service.listTags(arn, REGION)));
    }
}
