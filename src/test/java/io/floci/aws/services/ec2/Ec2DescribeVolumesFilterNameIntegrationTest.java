package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeVolumesResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DescribeVolumes refuses filter names AWS does not accept, as DescribeInstances does. */
@QuarkusTest
class Ec2DescribeVolumesFilterNameIntegrationTest {

    private static final String UNKNOWN = "floci-test-unknown-volume-filter";

    @Test
    void unknownFilterNameIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name(UNKNOWN).values("match").build();

            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeVolumes(request -> request.filters(unknown)));

            assertEquals(400, thrown.statusCode());
            assertEquals("InvalidParameterValue", thrown.awsErrorDetails().errorCode());
            assertEquals("The filter '" + UNKNOWN + "' is invalid",
                    thrown.awsErrorDetails().errorMessage());
        }
    }

    /** Documented filter names, whatever value they are given, are accepted and not refused as unknown. */
    @Test
    void documentedNamesAreAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter attachTime = Filter.builder().name("attachment.attach-time").values("2024-01-01T00:00:00Z").build();
            Filter managed = Filter.builder().name("operator.managed").values("false").build();
            Filter zoneId = Filter.builder().name("availability-zone-id").values("use1-az1").build();

            DescribeVolumesResponse response = client.describeVolumes(
                    request -> request.filters(attachTime, managed, zoneId));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    /**
     * No volume Floci makes is managed by an AWS service or restored with fast snapshot restore, so asking for one
     * returns none, not every volume.
     */
    @Test
    void filtersForManagedAndFastRestoredVolumesMatchNone() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String volumeId = client.createVolume(
                    request -> request.availabilityZone("us-east-1a").size(1).volumeType("gp3")).volumeId();
            try {
                for (Filter filter : List.of(
                        Filter.builder().name("operator.managed").values("true").build(),
                        Filter.builder().name("operator.principal").values("*").build(),
                        Filter.builder().name("fast-restored").values("true").build())) {
                    DescribeVolumesResponse response = client.describeVolumes(request -> request.filters(filter));

                    assertEquals(List.of(), response.volumes(), filter.name());
                }
            } finally {
                client.deleteVolume(request -> request.volumeId(volumeId));
            }
        }
    }

    @Test
    void tagFiltersAreStillAccepted() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter tag = Filter.builder().name("tag:Name").values("none").build();
            Filter tagKey = Filter.builder().name("tag-key").values("Name").build();
            Filter tagValue = Filter.builder().name("tag-value").values("none").build();

            DescribeVolumesResponse response = client.describeVolumes(
                    request -> request.filters(tag, tagKey, tagValue));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }
}
