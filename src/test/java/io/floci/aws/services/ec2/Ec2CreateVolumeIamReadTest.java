package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The volume a CreateVolume makes, as IAM reads it before the create: read without moving what was stored before
 * accounts, and made by the create with the EBS defaults the check read.
 */
class Ec2CreateVolumeIamReadTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final InMemoryStorage<String, Snapshot> rawSnapshots = new InMemoryStorage<>();
    private final InMemoryStorage<String, String> rawSettings = new InMemoryStorage<>();
    private final Ec2EbsEncryptionService ebs =
            new Ec2EbsEncryptionService(new AccountAwareStorageBackend<>(rawSettings, null, ACCOUNT));
    /** One request's pins: the check and the create below run in one request, as the filter and the handler do. */
    private Ec2LaunchTemplateSelections request = new Ec2LaunchTemplateSelections();
    private final Ec2Service service = newService();
    private final Ec2StoredResourceArns reader = new Ec2StoredResourceArns(service, new RegionResolver(REGION, ACCOUNT));

    /**
     * A snapshot and EBS defaults stored before accounts, under their bare keys, are read where they are: the volume
     * a create from the snapshot makes takes its size and the defaults' encryption and key, and both stores keep
     * their keys as they were.
     */
    @Test
    void aCheckReadsALegacySnapshotAndLegacyDefaultsInPlace() {
        Snapshot stored = new Snapshot();
        stored.setSnapshotId("snap-legacy");
        stored.setVolumeSize(20);
        stored.setState("completed");
        stored.setRegion(REGION);
        stored.setOwnerId(ACCOUNT);
        rawSnapshots.put(REGION + "::snap-legacy", stored);
        rawSettings.put(REGION + "|enabled", "true");
        rawSettings.put(REGION + "|kmsKeyId", "alias/legacy");
        String snapshotKeys = String.valueOf(rawSnapshots.keys());
        String settingKeys = String.valueOf(rawSettings.keys());

        List<Object> made = reader.made("ec2:CreateVolume", "volume",
                Map.of("AvailabilityZone", REGION + "a", "SnapshotId", "snap-legacy"), REGION);

        assertEquals(1, made.size());
        Volume volume = (Volume) made.getFirst();
        assertEquals(List.of(20, true, "alias/legacy", "snap-legacy"),
                List.of(volume.getSize(), volume.isEncrypted(), volume.getKmsKeyId(), volume.getSnapshotId()));
        assertEquals(snapshotKeys, String.valueOf(rawSnapshots.keys()));
        assertEquals(settingKeys, String.valueOf(rawSettings.keys()));
    }

    /**
     * The check reads a volume for each size the handler takes, and none for one it refuses (requireVolumeSize): a
     * size of 0 with a snapshot is unset, so the volume takes the snapshot's size; a negative size, and none or 0
     * without a snapshot, make nothing.
     */
    @Test
    void theCheckReadsAVolumeOnlyForASizeTheHandlerTakes() {
        snapshot("snap-sized", 20);
        String zone = REGION + "a";

        List<Object> fromSnapshot = reader.made("ec2:CreateVolume", "volume",
                Map.of("AvailabilityZone", zone, "Size", "0", "SnapshotId", "snap-sized"), REGION);
        assertEquals(List.of(20), fromSnapshot.stream().map(volume -> ((Volume) volume).getSize()).toList());
        for (Map<String, String> refused : List.of(Map.of("AvailabilityZone", zone),
                Map.of("AvailabilityZone", zone, "Size", ""), Map.of("AvailabilityZone", zone, "Size", "0"),
                Map.of("AvailabilityZone", zone, "Size", "-1", "SnapshotId", "snap-sized"))) {
            assertEquals(List.of(), reader.made("ec2:CreateVolume", "volume", refused, REGION), refused.toString());
        }
    }

    /**
     * The check reads a volume only of a type and size CreateVolume makes (requireVolumeSizeInRange): none for a type it
     * does not know, or a size outside its type's range, the snapshot's size counting where it is the larger. A type is
     * read as the volume records it, in lower case, whatever the request's case, and a snapshot recorded without a size
     * gives the default one.
     */
    @Test
    void theCheckReadsAVolumeOnlyOfATypeAndSizeTheCreateMakes() {
        snapshot("snap-sized", 20);
        snapshot("snap-unsized", null);
        snapshot("snap-large", 2000);
        String zone = REGION + "a";

        for (Map<String, String> refused : List.of(
                Map.of("AvailabilityZone", zone, "Size", "8", "VolumeType", "gp9"),
                Map.of("AvailabilityZone", zone, "SnapshotId", "snap-sized", "VolumeType", "gp9"),
                Map.of("AvailabilityZone", zone, "Size", "16385"),
                Map.of("AvailabilityZone", zone, "Size", "3", "VolumeType", "io1", "Iops", "100"),
                Map.of("AvailabilityZone", zone, "Size", "124", "VolumeType", "ST1"),
                Map.of("AvailabilityZone", zone, "SnapshotId", "snap-sized", "VolumeType", "st1"),
                Map.of("AvailabilityZone", zone, "Size", "8", "SnapshotId", "snap-large", "VolumeType", "standard"))) {
            assertEquals(List.of(), reader.made("ec2:CreateVolume", "volume", refused, REGION), refused.toString());
        }
        assertEquals(List.of("gp3", 8), typeAndSize(Map.of("AvailabilityZone", zone, "Size", "8",
                "VolumeType", "GP3")));
        assertEquals(List.of("gp2", 16384), typeAndSize(Map.of("AvailabilityZone", zone, "Size", "16384")));
        assertEquals(List.of("gp2", 20), typeAndSize(Map.of("AvailabilityZone", zone, "Size", "8",
                "SnapshotId", "snap-sized")));
        assertEquals(List.of("gp2", 8), typeAndSize(Map.of("AvailabilityZone", zone, "SnapshotId", "snap-unsized")));

        Volume created = service.createVolume(REGION, zone, "GP3", 8, false, 0, null, null, List.of());
        assertEquals("gp3", created.getVolumeType(), "the create records the type the check read");
    }

    private List<Object> typeAndSize(Map<String, String> parameters) {
        List<Object> made = reader.made("ec2:CreateVolume", "volume", parameters, REGION);
        assertEquals(1, made.size(), parameters.toString());
        Volume volume = (Volume) made.getFirst();
        return List.of(volume.getVolumeType(), volume.getSize());
    }

    private void snapshot(String id, Integer size) {
        Snapshot stored = new Snapshot();
        stored.setSnapshotId(id);
        stored.setVolumeSize(size);
        stored.setState("completed");
        stored.setRegion(REGION);
        stored.setOwnerId(ACCOUNT);
        rawSnapshots.put(REGION + "::" + id, stored);
    }

    /**
     * The defaults the check read are the ones the create applies: encryption by default turned on between the check
     * and the create does not encrypt the volume the check read as unencrypted, nor does a new default key replace
     * the one it read. A create no check read for takes the Region's defaults as they are.
     */
    @Test
    void theCreateMakesTheVolumeWithTheDefaultsTheCheckRead() {
        ebs.modifyEbsDefaultKmsKeyId(REGION, "alias/checked");
        ebs.enableEbsEncryptionByDefault(REGION);
        Volume checked = (Volume) reader.made("ec2:CreateVolume", "volume",
                Map.of("AvailabilityZone", REGION + "a", "Size", "8"), REGION).getFirst();
        assertTrue(checked.isEncrypted());
        assertEquals("alias/checked", checked.getKmsKeyId());

        ebs.modifyEbsDefaultKmsKeyId(REGION, "alias/later");
        Volume created = service.createVolume(REGION, REGION + "a", null, 8, false, 0, null, null, List.of());
        assertEquals(List.of(true, "alias/checked"), List.of(created.isEncrypted(), created.getKmsKeyId()));

        request = new Ec2LaunchTemplateSelections();
        ebs.disableEbsEncryptionByDefault(REGION);
        Volume unchecked = (Volume) reader.made("ec2:CreateVolume", "volume",
                Map.of("AvailabilityZone", REGION + "a", "Size", "8"), REGION).getFirst();
        assertFalse(unchecked.isEncrypted());
        ebs.enableEbsEncryptionByDefault(REGION);
        Volume madeAfterwards = service.createVolume(REGION, REGION + "a", null, 8, false, 0, null, null, List.of());
        assertFalse(madeAfterwards.isEncrypted(), "the create applies what this request's check read");

        request = new Ec2LaunchTemplateSelections();
        Volume noCheck = service.createVolume(REGION, REGION + "a", null, 8, false, 0, null, null, List.of());
        assertEquals(List.of(true, "alias/later"), List.of(noCheck.isEncrypted(), noCheck.getKmsKeyId()));
    }

    @SuppressWarnings("unchecked")
    private Ec2Service newService() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(true);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        Ec2ImageCatalog imageCatalog = new Ec2ImageCatalog();
        Ec2Service built = new Ec2Service(config, null, mock(Ec2PortForwardManager.class),
                new AmiImageResolver(imageCatalog), imageCatalog,
                new Ec2InstanceTypeCatalog(),
                new AccountAwareStorageBackend<Vpc>(new InMemoryStorage<>(), null, ACCOUNT),
                new AccountAwareStorageBackend<Subnet>(new InMemoryStorage<>(), null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new AccountAwareStorageBackend<>(rawSnapshots, null, ACCOUNT), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>());
        Instance<Ec2LaunchTemplateSelections> selections = mock(Instance.class);
        when(selections.get()).thenAnswer(call -> request);
        set(built, "ebsEncryptionService", ebs);
        set(built, "launchTemplateSelections", selections);
        return built;
    }

    private static void set(Ec2Service service, String name, Object value) {
        try {
            Field field = Ec2Service.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(service, value);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
