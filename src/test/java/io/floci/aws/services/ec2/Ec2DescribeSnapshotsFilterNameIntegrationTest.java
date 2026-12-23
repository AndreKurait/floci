package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeSnapshotsResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Filter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** DescribeSnapshots refuses filter names AWS does not accept, as DescribeInstances does. */
@QuarkusTest
class Ec2DescribeSnapshotsFilterNameIntegrationTest {

    private static final String UNKNOWN = "floci-test-unknown-snapshot-filter";

    @Test
    void unknownFilterNameIsRejected() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            Filter unknown = Filter.builder().name(UNKNOWN).values("match").build();

            Ec2Exception thrown = assertThrows(Ec2Exception.class,
                    () -> client.describeSnapshots(request -> request.filters(unknown)));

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
            Filter encrypted = Filter.builder().name("encrypted").values("true").build();
            Filter ownerAlias = Filter.builder().name("owner-alias").values("amazon").build();
            Filter startTime = Filter.builder().name("start-time").values("2024-01-01T00:00:00Z").build();
            Filter storageTier = Filter.builder().name("storage-tier").values("standard").build();
            Filter transferType = Filter.builder().name("transfer-type").values("standard").build();

            DescribeSnapshotsResponse response = client.describeSnapshots(
                    request -> request.filters(encrypted, ownerAlias, startTime, storageTier, transferType));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }

    /**
     * A snapshot of an unencrypted volume is in the standard tier, made by a standard transfer and owned by the
     * caller, so a filter for another value returns none, not every snapshot.
     */
    @Test
    void filtersForValuesNoSnapshotHasMatchNone() {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", "test", Region.US_EAST_1)) {
            String volumeId = client.createVolume(
                    request -> request.availabilityZone("us-east-1a").size(1).volumeType("gp3")).volumeId();
            String snapshotId = client.createSnapshot(request -> request.volumeId(volumeId)).snapshotId();
            try {
                for (Filter filter : List.of(
                        Filter.builder().name("encrypted").values("true").build(),
                        Filter.builder().name("owner-alias").values("amazon").build(),
                        Filter.builder().name("storage-tier").values("archive").build(),
                        Filter.builder().name("transfer-type").values("time-based").build(),
                        Filter.builder().name("start-time").values("1999-01-01T00:00:00.000Z").build())) {
                    DescribeSnapshotsResponse response = client.describeSnapshots(
                            request -> request.snapshotIds(snapshotId).filters(filter));

                    assertEquals(List.of(), response.snapshots(), filter.name());
                }
                Filter standard = Filter.builder().name("storage-tier").values("standard").build();

                assertEquals(1, client.describeSnapshots(
                        request -> request.snapshotIds(snapshotId).filters(standard)).snapshots().size());
            } finally {
                client.deleteSnapshot(request -> request.snapshotId(snapshotId));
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

            DescribeSnapshotsResponse response = client.describeSnapshots(
                    request -> request.filters(tag, tagKey, tagValue));

            assertEquals(200, response.sdkHttpResponse().statusCode());
        }
    }
}
