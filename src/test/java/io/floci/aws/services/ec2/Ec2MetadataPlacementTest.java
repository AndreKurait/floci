package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code placement/} metadata an instance reads about its own zone, its placement group and its host. */
@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataPlacementTest {

    @Test
    void availabilityZoneIdIsTheIdOfTheInstancesZone() throws Exception {
        try (Ec2MetadataTestFixture imds = new Ec2MetadataTestFixture()) {
            imds.instance().setRegion("us-west-2");
            imds.instance().setPlacement(new Placement("us-west-2b"));
            imds.start();
            String token = imds.putToken("60").body();

            assertEquals("us-west-2b", imds.get("/latest/meta-data/placement/availability-zone", token).body());
            assertEquals("usw2-az2", imds.get("/latest/meta-data/placement/availability-zone-id", token).body());
            assertEquals("usw2-az2", imds.get("/latest/meta-data/placement/availability-zone-id/", token).body());
        }
    }

    @Test
    void theGroupThePartitionAndTheHostAreListedForAnInstanceThatHasThem() throws Exception {
        try (Ec2MetadataTestFixture imds = new Ec2MetadataTestFixture()) {
            Placement placement = new Placement("us-west-2b");
            imds.instance().setRegion("us-west-2");
            imds.instance().setPlacement(placement);
            imds.start();
            String token = imds.putToken("60").body();
            String placed = "/latest/meta-data/placement/";
            for (String category : List.of("group-name", "partition-number", "host-id")) {
                assertFalse(imds.get(placed, token).body().contains(category), category);
                assertEquals(404, imds.get(placed + category, token).statusCode(), category);
            }

            placement.setGroupName("racks");
            placement.setPartitionNumber(3);
            placement.setHostId("h-0123456789abcdef0");

            assertTrue(imds.get(placed, token).body().lines().toList()
                    .containsAll(List.of("group-name", "partition-number", "host-id")));
            assertEquals("racks", imds.get(placed + "group-name", token).body());
            assertEquals("3", imds.get(placed + "partition-number", token).body());
            assertEquals("h-0123456789abcdef0", imds.get(placed + "host-id", token).body());
            assertEquals(404, imds.get("/2019-10-01/meta-data/placement/group-name", token).statusCode());
            assertEquals(200, imds.get("/2020-08-24/meta-data/placement/group-name", token).statusCode());
        }
    }
}
