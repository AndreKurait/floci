package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.Ec2ServiceFixtures;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.core.type.TypeReference;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What the permanent closure of an account ends of its EC2 resources, beside the stored records. */
class Ec2AccountPurgeTest {

    private static final String CLOSED = "111122223333";
    private static final String OPEN = Ec2ServiceFixtures.ACCOUNT;
    private static final String REGION = "us-east-1";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(OPEN);
    private final AccountAwareStorageBackend<Instance> instances =
            storage.create("ec2", "ec2-instances.json", new TypeReference<>() {});
    private final AccountAwareStorageBackend<Volume> volumes =
            storage.create("ec2", "ec2-volumes.json", new TypeReference<>() {});
    private final AccountAwareStorageBackend<Snapshot> snapshots =
            storage.create("ec2", "ec2-snapshots.json", new TypeReference<>() {});
    private final AccountAwareStorageBackend<Image> images =
            storage.create("ec2", "ec2-registered-images.json", new TypeReference<>() {});
    private final Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
    private final Ec2VolumeBlockDeviceManager files = mock(Ec2VolumeBlockDeviceManager.class);
    private Ec2Service service;

    @BeforeEach
    void serviceWithContainersAndVolumeFiles() {
        EmulatorConfig config = Ec2ServiceFixtures.mockModeConfig();
        EmulatorConfig.Ec2ServiceConfig ec2 = config.services().ec2();
        when(ec2.mock()).thenReturn(false);
        when(ec2.volumeBlockDevices()).thenReturn(true);
        when(files.isAvailable()).thenReturn(true);
        when(files.deleteVolume(anyString())).thenReturn(true);
        when(files.deleteSnapshotData(anyString())).thenReturn(true);
        when(containers.removeCommittedImage(anyString())).thenReturn(true);
        service = new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage, null, null, null, null, files);
    }

    @Test
    void onlyTheAccountsInstancesEndAndAClustersOwnNodeIsLeftToEks() {
        Instance closed = instance(CLOSED, "i-closed", null);
        Instance open = instance(OPEN, "i-open", null);
        Instance node = instance(CLOSED, "i-node", null);
        node.setClusterNodeCopy(true);

        service.purgeAccount(CLOSED);

        verify(containers).terminateForShutdown(closed);
        verify(containers, never()).terminateForShutdown(open);
        verify(containers, never()).terminateForShutdown(node);
        assertEquals(closed, instances.getForAccount(CLOSED, REGION + "::i-closed").orElseThrow());
    }

    @Test
    void theFilesOfVolumesAndSnapshotsAreDeletedAndARootHasNone() {
        instance(CLOSED, "i-closed", "vol-root");
        volume(CLOSED, "vol-root");
        volume(CLOSED, "vol-data");
        volume(OPEN, "vol-open");
        snapshot(CLOSED, "snap-closed", true);
        snapshot(CLOSED, "snap-empty", false);
        snapshot(OPEN, "snap-open", true);

        service.purgeAccount(CLOSED);

        verify(files).deleteVolume("vol-data");
        verify(files, never()).deleteVolume("vol-root");
        verify(files, never()).deleteVolume("vol-open");
        verify(files).deleteSnapshotData("snap-closed");
        verify(files, never()).deleteSnapshotData("snap-empty");
        verify(files, never()).deleteSnapshotData("snap-open");
    }

    @Test
    void theLocalDiskOfAnInstanceGoesWithItAndOnlyOnce() {
        Instance closed = instance(CLOSED, "i-closed", null);
        closed.setLocalDiskGib(442);
        instance(OPEN, "i-open", null).setLocalDiskGib(442);

        service.purgeAccount(CLOSED);

        InOrder order = inOrder(containers, files);
        order.verify(containers).terminateForShutdown(closed);
        order.verify(files).deleteLocalDisk(closed);
        assertEquals(0, instances.getForAccount(CLOSED, REGION + "::i-closed").orElseThrow().getLocalDiskGib());

        service.purgeAccount(CLOSED);
        verify(files, times(1)).deleteLocalDisk(any());
    }

    @Test
    void anInstanceThatIsNotGoneKeepsItsVolumesUntilALaterPurge() {
        instance(CLOSED, "i-closed", null);
        volume(CLOSED, "vol-data");
        doThrow(new IllegalStateException("container still there")).doNothing()
                .when(containers).terminateForShutdown(any());

        assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED));
        verify(files, never()).deleteVolume(anyString());

        service.purgeAccount(CLOSED);
        verify(files).deleteVolume("vol-data");
    }

    @Test
    void dataThatCannotBeDeletedFailsThePurge() {
        volume(CLOSED, "vol-data");
        snapshot(CLOSED, "snap-closed", true);
        when(files.deleteSnapshotData("snap-closed")).thenReturn(false, true);
        assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED));

        when(files.isAvailable()).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED), "Docker does not answer");

        when(files.isAvailable()).thenReturn(true);
        assertDoesNotThrow(() -> service.purgeAccount(CLOSED));
    }

    @Test
    void aCapturedImageGoesUnlessAnotherAccountsCopySharesIt() {
        image(CLOSED, "ami-own", "floci-ami/own:latest");
        image(CLOSED, "ami-shared", "floci-ami/shared:latest");
        image(OPEN, "ami-copy", "floci-ami/shared:latest");

        service.purgeAccount(CLOSED);

        verify(containers).removeCommittedImage("floci-ami/own:latest");
        verify(containers, never()).removeCommittedImage("floci-ami/shared:latest");

        when(containers.removeCommittedImage("floci-ami/own:latest")).thenReturn(false);
        assertThrows(IllegalStateException.class, () -> service.purgeAccount(CLOSED));
    }

    /** Auto Scaling, for one, still reads the account's records until they are deleted, and would replace instances. */
    @Test
    void aPurgedAccountLaunchesNothingUntilAReset() {
        Ec2Service launching = Ec2ServiceFixtures.mockModeService(new InMemoryStorageFactory(OPEN));
        launching.purgeAccount(OPEN);

        AwsException refused = assertThrows(AwsException.class, () -> launch(launching));
        assertEquals("Blocked", refused.getErrorCode());

        launching.clear();
        assertDoesNotThrow(() -> launch(launching));
    }

    private static void launch(Ec2Service service) {
        service.runInstances(REGION, "ami-test", "t3.micro", 1, 1, null, List.of(), null, null, List.of(), null, null);
    }

    private Instance instance(String account, String id, String rootVolumeId) {
        Instance instance = new Instance();
        instance.setInstanceId(id);
        instance.setOwnerId(account);
        instance.setRegion(REGION);
        instance.setState(InstanceState.running());
        instance.setRootVolumeId(rootVolumeId);
        instances.putForAccount(account, REGION + "::" + id, instance);
        return instance;
    }

    private void volume(String account, String id) {
        Volume volume = new Volume();
        volume.setVolumeId(id);
        volume.setRegion(REGION);
        volume.setState("in-use");
        volumes.putForAccount(account, REGION + "::" + id, volume);
    }

    private void snapshot(String account, String id, boolean holdsData) {
        Snapshot snapshot = new Snapshot();
        snapshot.setSnapshotId(id);
        snapshot.setRegion(REGION);
        snapshot.setState("completed");
        snapshot.setHoldsData(holdsData);
        snapshots.putForAccount(account, REGION + "::" + id, snapshot);
    }

    private void image(String account, String id, String dockerImage) {
        Image image = new Image();
        image.setImageId(id);
        image.setRegion(REGION);
        image.setState("available");
        image.setDockerImage(dockerImage);
        images.putForAccount(account, REGION + "::" + id, image);
    }
}
