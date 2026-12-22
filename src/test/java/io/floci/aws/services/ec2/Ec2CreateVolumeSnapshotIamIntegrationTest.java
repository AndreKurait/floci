package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;

import java.net.URI;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.IamTestPolicies.allowAllBut;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A CreateVolume from a snapshot is authorized on the snapshot as well as on the volume it makes, as the Service
 * Reference lists snapshot among its resources: a Deny on the snapshot's ARN refuses it, and so does a Deny on the
 * volume's {@code ec2:ParentSnapshot}, while the same caller still makes a volume from no snapshot.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2CreateVolumeSnapshotIamIntegrationTest {

    private static final String ZONE = "us-east-1a";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aDenyOnTheSnapshotRefusesAVolumeFromIt() throws Exception {
        try (SignedIamUsers.User owner = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                allow("\"ec2:*\"", "*"));
                Ec2Client ownerEc2 = client(owner)) {
            String snapshotId = snapshot(ownerEc2);
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                    allowAllBut("ec2:CreateVolume", "arn:aws:ec2:*:*:snapshot/" + snapshotId, "ec2:DeleteVolume"));
                    Ec2Client ec2 = client(user)) {
                Ec2Exception denied = assertThrows(Ec2Exception.class,
                        () -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId)));
                assertEquals(403, denied.statusCode());

                String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
                ec2.deleteVolume(r -> r.volumeId(volumeId));
            }
        }
    }

    @Test
    void aDenyOnTheVolumesParentSnapshotRefusesAVolumeFromIt() throws Exception {
        try (SignedIamUsers.User owner = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                allow("\"ec2:*\"", "*"));
                Ec2Client ownerEc2 = client(owner)) {
            String snapshotId = snapshot(ownerEc2);
            String parentDenied = "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Action\":\"ec2:*\",\"Resource\":\"*\"},"
                    + "{\"Effect\":\"Deny\",\"Action\":\"ec2:CreateVolume\",\"Resource\":\"*\",\"Condition\":"
                    + "{\"ArnLike\":{\"ec2:ParentSnapshot\":\"arn:aws:ec2:*:*:snapshot/" + snapshotId + "\"}}}]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap", parentDenied);
                    Ec2Client ec2 = client(user)) {
                Ec2Exception denied = assertThrows(Ec2Exception.class,
                        () -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId)));
                assertEquals(403, denied.statusCode());

                String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
                ec2.deleteVolume(r -> r.volumeId(volumeId));
            }
        }
    }

    private Ec2Client client(SignedIamUsers.User user) {
        return AwsTestClients.create(Ec2Client.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private static String snapshot(Ec2Client ec2) {
        String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
        return ec2.createSnapshot(r -> r.volumeId(volumeId)).snapshotId();
    }
}
