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
import software.amazon.awssdk.services.ec2.model.DisableEbsEncryptionByDefaultRequest;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.net.URI;
import java.util.List;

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

    /**
     * A size of 0 with a snapshot counts as unset, so the create makes the snapshot's volume, of its size and
     * unencrypted as it is, and is checked on that volume: a Deny on unencrypted volumes refuses it and it makes none,
     * while the same create asking for encryption makes an encrypted volume of the snapshot's size. The Deny names
     * volumes only, because AWS lists ec2:Encrypted for the snapshot of a CreateVolume too, and this one is unencrypted.
     */
    @Test
    void aSizeOfZeroFromASnapshotIsCheckedOnTheVolumeItMakes() throws Exception {
        try (SignedIamUsers.User owner = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                allow("\"ec2:*\"", "*"));
                Ec2Client ownerEc2 = client(owner)) {
            ownerEc2.disableEbsEncryptionByDefault(DisableEbsEncryptionByDefaultRequest.builder().build());
            String snapshotId = snapshot(ownerEc2);
            String unencryptedDenied = "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Action\":\"ec2:*\",\"Resource\":\"*\"},"
                    + "{\"Effect\":\"Deny\",\"Action\":\"ec2:CreateVolume\",\"Resource\":\"arn:aws:ec2:*:*:volume/*\","
                    + "\"Condition\":{\"Bool\":{\"ec2:Encrypted\":\"false\"}}}]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                    unencryptedDenied);
                    Ec2Client ec2 = client(user)) {
                Ec2Exception denied = assertThrows(Ec2Exception.class,
                        () -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).size(0)));
                assertEquals(403, denied.statusCode());
                assertEquals("UnauthorizedOperation", denied.awsErrorDetails().errorCode());
                assertEquals(List.of(), volumesFrom(ownerEc2, snapshotId), "a refused create makes no volume");

                String encryptedId = ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).size(0)
                        .encrypted(true)).volumeId();
                Volume made = ownerEc2.describeVolumes(r -> r.volumeIds(encryptedId)).volumes().getFirst();
                ec2.deleteVolume(r -> r.volumeId(encryptedId));
                assertEquals(List.of(1, true), List.of(made.size(), made.encrypted()));
            }
        }
    }

    /**
     * A dry run asking for an unencrypted volume of an encrypted snapshot is answered though the create is refused, so
     * it is checked as any other, on the volume the snapshot makes: a caller denied volumes of its size is refused it.
     */
    @Test
    void aDryRunOfAnUnencryptedVolumeFromAnEncryptedSnapshotIsCheckedOnTheVolume() throws Exception {
        try (SignedIamUsers.User owner = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap",
                allow("\"ec2:*\"", "*"));
                Ec2Client ownerEc2 = client(owner)) {
            String source = ownerEc2.createVolume(r -> r.availabilityZone(ZONE).size(1).encrypted(true)).volumeId();
            String snapshotId = ownerEc2.createSnapshot(r -> r.volumeId(source)).snapshotId();
            ownerEc2.deleteVolume(r -> r.volumeId(source));
            assertEquals("DryRunOperation", assertThrows(Ec2Exception.class, () -> ownerEc2.createVolume(r -> r
                    .availabilityZone(ZONE).snapshotId(snapshotId).encrypted(false).dryRun(true)))
                    .awsErrorDetails().errorCode());
            String sizeDenied = "{\"Version\":\"2012-10-17\",\"Statement\":["
                    + "{\"Effect\":\"Allow\",\"Action\":\"ec2:*\",\"Resource\":\"*\"},"
                    + "{\"Effect\":\"Deny\",\"Action\":\"ec2:CreateVolume\",\"Resource\":\"arn:aws:ec2:*:*:volume/*\","
                    + "\"Condition\":{\"NumericEquals\":{\"ec2:VolumeSize\":\"1\"}}}]}";
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap", sizeDenied);
                    Ec2Client ec2 = client(user)) {
                Ec2Exception denied = assertThrows(Ec2Exception.class, () -> ec2.createVolume(r -> r
                        .availabilityZone(ZONE).snapshotId(snapshotId).encrypted(false).dryRun(true)));
                assertEquals(403, denied.statusCode());
                assertEquals("UnauthorizedOperation", denied.awsErrorDetails().errorCode());
            }
        }
    }

    /**
     * A volume type is checked as the type the volume is, not as the request spells it: a Deny on io1 volumes refuses an
     * {@code IO1} create, which would make one.
     */
    @Test
    void aVolumeTypeInUpperCaseIsCheckedAsTheTypeItMakes() throws Exception {
        String io1Denied = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"ec2:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"ec2:CreateVolume\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"ec2:VolumeType\":\"io1\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "volsnap-", "volsnap", io1Denied);
                Ec2Client ec2 = client(user)) {
            for (String type : List.of("io1", "IO1")) {
                Ec2Exception denied = assertThrows(Ec2Exception.class,
                        () -> ec2.createVolume(r -> r.availabilityZone(ZONE).size(4).iops(100).volumeType(type)), type);
                assertEquals("UnauthorizedOperation", denied.awsErrorDetails().errorCode(), type);
            }
            String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(4).volumeType("GP3")).volumeId();
            Volume made = ec2.describeVolumes(r -> r.volumeIds(volumeId)).volumes().getFirst();
            ec2.deleteVolume(r -> r.volumeId(volumeId));
            assertEquals("gp3", made.volumeTypeAsString());
        }
    }

    private static List<String> volumesFrom(Ec2Client ec2, String snapshotId) {
        return ec2.describeVolumes().volumes().stream().filter(volume -> snapshotId.equals(volume.snapshotId()))
                .map(Volume::volumeId).toList();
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
