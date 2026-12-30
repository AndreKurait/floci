package io.floci.aws.services.ec2;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Volume;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A CreateVolume from a snapshot is authorized on the snapshot as well as on the volume it makes, as the Service
 * Reference lists snapshot among its resources: a Deny on the snapshot's ARN refuses it, and so does a Deny on the
 * volume's {@code ec2:ParentSnapshot}, while the same caller still makes a volume from no snapshot.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2CreateVolumeSnapshotIamIntegrationTest extends Ec2IamFixture {

    private static final String ZONE = "us-east-1a";
    private static final String EC2 = allow("ec2:*");
    private static final String CREATE = "ec2:CreateVolume";

    @Test
    void aDenyOnTheSnapshotOrOnTheVolumesParentSnapshotRefusesAVolumeFromIt() {
        String snapshotId = snapshotOf(admin, ZONE);

        for (Ec2Client ec2 : List.of(
                user(allowAll(CREATE, "ec2:DeleteVolume"), deny(CREATE, "snapshot/" + snapshotId)),
                user(EC2, deny(CREATE, "*", "ArnLike", "ec2:ParentSnapshot",
                        "arn:aws:ec2:*:*:snapshot/" + snapshotId)))) {
            refused(() -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId)));
            String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(1)).volumeId();
            ec2.deleteVolume(r -> r.volumeId(volumeId));
        }
    }

    /**
     * A size of 0 with a snapshot counts as unset, so the create makes the snapshot's volume, of its size and
     * unencrypted as it is, and is checked on that volume: a Deny on unencrypted volumes refuses it and it makes none,
     * while the same create asking for encryption makes an encrypted volume of the snapshot's size. The Deny names
     * volumes only, because AWS lists ec2:Encrypted for the snapshot of a CreateVolume too, and this one is unencrypted.
     */
    @Test
    void aSizeOfZeroFromASnapshotIsCheckedOnTheVolumeItMakes() {
        String snapshotId = snapshotOf(admin, ZONE);
        Ec2Client ec2 = user(EC2, deny(CREATE, "volume/*", "Bool", "ec2:Encrypted", "false"));

        refused(() -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).size(0)));
        assertEquals(List.of(), volumesFrom(snapshotId), "a refused create makes no volume");

        String encryptedId = ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).size(0)
                .encrypted(true)).volumeId();
        Volume made = admin.describeVolumes(r -> r.volumeIds(encryptedId)).volumes().getFirst();
        assertEquals(List.of(1, true), List.of(made.size(), made.encrypted()));
    }

    /**
     * A dry run asking for an unencrypted volume of an encrypted snapshot is answered though the create is refused, so
     * it is checked as any other, on the volume the snapshot makes: a caller denied volumes of its size is refused it.
     */
    @Test
    void aDryRunOfAnUnencryptedVolumeFromAnEncryptedSnapshotIsCheckedOnTheVolume() {
        String source = admin.createVolume(r -> r.availabilityZone(ZONE).size(1).encrypted(true)).volumeId();
        String snapshotId = admin.createSnapshot(r -> r.volumeId(source)).snapshotId();
        Ec2Client ec2 = user(EC2, deny(CREATE, "volume/*", "NumericEquals", "ec2:VolumeSize", "1"));

        allowed(() -> admin.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).encrypted(false)
                .dryRun(true)));
        refused(() -> ec2.createVolume(r -> r.availabilityZone(ZONE).snapshotId(snapshotId).encrypted(false)
                .dryRun(true)));
    }

    /**
     * A volume type is checked as the type the volume is, not as the request spells it: a Deny on io1 volumes refuses an
     * {@code IO1} create, which would make one.
     */
    @Test
    void aVolumeTypeInUpperCaseIsCheckedAsTheTypeItMakes() {
        Ec2Client ec2 = user(EC2, deny(CREATE, "*", "StringEquals", "ec2:VolumeType", "io1"));

        for (String type : List.of("io1", "IO1")) {
            refused(() -> ec2.createVolume(r -> r.availabilityZone(ZONE).size(4).iops(100).volumeType(type)));
        }
        String volumeId = ec2.createVolume(r -> r.availabilityZone(ZONE).size(4).volumeType("GP3")).volumeId();
        assertEquals("gp3", ec2.describeVolumes(r -> r.volumeIds(volumeId)).volumes().getFirst()
                .volumeTypeAsString());
    }

    private List<String> volumesFrom(String snapshotId) {
        return admin.describeVolumes().volumes().stream().filter(volume -> snapshotId.equals(volume.snapshotId()))
                .map(Volume::volumeId).toList();
    }
}
