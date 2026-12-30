package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceOperator;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.nio.file.Path;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.Ec2LifecycleFixtures.ACCOUNT;
import static io.floci.aws.testing.Ec2LifecycleFixtures.REGION;
import static io.floci.aws.testing.Ec2LifecycleFixtures.config;
import static io.floci.aws.testing.Ec2LifecycleFixtures.instance;
import static io.floci.aws.testing.Ec2LifecycleFixtures.persistedState;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seed;
import static io.floci.aws.testing.Ec2LifecycleFixtures.seedVolumes;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** What Floci's shutdown does to the instances still running: each stops, unless EKS keeps its node running. */
class Ec2ShutdownTest {

    private static final String OTHER_ACCOUNT = "111111111111";

    @TempDir
    Path dir;

    /**
     * An EKS Auto Mode node, managed by {@code eks.amazonaws.com}, keeps running when EKS keeps its clusters running
     * on shutdown, as the cluster's own node does; any other instance stops.
     */
    @Test
    void anEksNodeKeepsRunningWhenEksKeepsItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(true, containers);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(containers, never()).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        verify(containers).stopForShutdown(argThat(instance -> "i-plain".equals(instance.getInstanceId())));
        assertEquals("running", persistedState(dir, "i-node"));
        assertEquals("stopped", persistedState(dir, "i-plain"));
    }

    /** Without it, an EKS node stops with the rest, as before. */
    @Test
    void anEksNodeStopsWhenEksDoesntKeepItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(false, containers);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(containers).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        assertEquals("stopped", persistedState(dir, "i-node"));
        assertEquals("stopped", persistedState(dir, "i-plain"));
    }

    /**
     * Each instance may take its whole stop timeout, so they stop together; one whose stop fails is logged and doesn't
     * keep the others running.
     */
    @Test
    void instancesStopTogetherAndOneFailureStopsNoOther() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(false, containers);
        CountDownLatch together = new CountDownLatch(2);
        doAnswer(invocation -> {
            together.countDown();
            assertTrue(together.await(5, TimeUnit.SECONDS), "The instances stopped one after another");
            if ("i-node".equals(invocation.<Instance>getArgument(0).getInstanceId())) {
                throw new IllegalStateException("Docker is busy");
            }
            return null;
        }).when(containers).stopForShutdown(any());

        service.beginShutdown();
        assertDoesNotThrow(service::stopManagedContainers);

        assertEquals("running", persistedState(dir, "i-node"));
        assertEquals("stopped", persistedState(dir, "i-plain"));
    }

    /**
     * A reset or nuke, which runs the same teardown without {@code beginShutdown} and deletes the records, stops an EKS
     * node too, so none is left running that EC2 no longer knows.
     */
    @Test
    void aResetStopsAnEksNodeEvenWhenEksKeepsItsClustersRunning() throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(true, containers);

        service.stopManagedContainers();

        verify(containers).stopForShutdown(argThat(instance -> "i-node".equals(instance.getInstanceId())));
        assertEquals("stopped", persistedState(dir, "i-node"));
    }

    /**
     * On the process shutdown, EC2 tells the volume manager, which tears down after it, which container each attached
     * volume's instance runs in: the manager keeps the loop devices of those still running. A root volume has none.
     */
    @Test
    void shutdownReportsTheContainersOfAttachedVolumesToTheVolumeManager() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain"));
    }

    /**
     * A volume of another account attached to a node only its cluster serves (EC2 stores no copy of it) is read in the
     * volume's account, so the node's container is reported too.
     */
    @Test
    void shutdownReportsANodeOnlyItsClusterServesInTheVolumesAccount() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        seedVolumes(config(dir, false, true), OTHER_ACCOUNT, attachedVolume("vol-cluster", "i-cluster", "/dev/xvdf"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-cluster"))
                .thenReturn(Optional.of(instance("i-cluster", InstanceState.running(), "c-cluster")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain",
                "vol-cluster", "c-cluster"));
    }

    /**
     * Without EKS keeping its clusters running, a cluster's own node does not outlive the shutdown (EKS removes it
     * after this teardown), so its volumes are not reported and their loop devices are released with the rest.
     */
    @Test
    void shutdownLeavesOutAClustersNodeWhenEksDoesntKeepItsClustersRunning() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Instance copy = instance("i-copy", InstanceState.running(), "c-copy");
        copy.setClusterNodeCopy(true);
        EmulatorConfig config = config(dir, false, true);
        seed(config, OTHER_ACCOUNT, copy);
        seedVolumes(config, OTHER_ACCOUNT, attachedVolume("vol-copy", "i-copy", "/dev/xvdf"),
                attachedVolume("vol-cluster", "i-cluster", "/dev/xvdf"));
        Ec2Service service = service(false, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-cluster"))
                .thenReturn(Optional.of(instance("i-cluster", InstanceState.running(), "c-cluster")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(Map.of("vol-node", "c-node", "vol-plain", "c-plain"));
    }

    /**
     * EC2's stored copy of a cluster node keeps the container the node had when the copy was stored; the node its
     * cluster serves now, which may have been replaced since, gives the container reported.
     */
    @Test
    void shutdownReportsTheContainerTheClusterServesNowForAStoredNodeCopy() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Instance copy = instance("i-copy", InstanceState.running(), "c-replaced");
        copy.setClusterNodeCopy(true);
        EmulatorConfig config = config(dir, false, true);
        seed(config, OTHER_ACCOUNT, copy);
        seedVolumes(config, OTHER_ACCOUNT, attachedVolume("vol-copy", "i-copy", "/dev/xvdf"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(OTHER_ACCOUNT, REGION, "i-copy"))
                .thenReturn(Optional.of(instance("i-copy", InstanceState.running(), "c-current")));
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        service.stopManagedContainers();

        verify(volumeManager).attachedAtShutdown(argThat(reported -> "c-current".equals(reported.get("vol-copy"))));
    }

    /**
     * Listing the attachments can fail, as when a node's attachments change while they are read. EC2 then reports
     * nothing, so the volume manager keeps every loop device instead of releasing ones still in use, and the shutdown
     * goes on.
     */
    @Test
    void aFailedListOfAttachmentsIsNotReported() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        seedVolumes(config(dir, false, true), ACCOUNT, attachedVolume("vol-moving", "i-moving", "/dev/xvdg"));
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);
        ClusterNodeInstanceProvider nodes = mock(ClusterNodeInstanceProvider.class);
        when(nodes.findInstance(ACCOUNT, REGION, "i-moving")).thenThrow(new ConcurrentModificationException());
        service.setClusterNodeInstanceProvider(nodes);

        service.beginShutdown();
        assertDoesNotThrow(service::stopManagedContainers);

        verify(volumeManager, never()).attachedAtShutdown(anyMap());
    }

    /**
     * Records in memory end with the process, so the volume manager hears which volumes and snapshots, of any account,
     * no later process can find. Records on disk do not end, and nothing is reported.
     */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent"})
    void shutdownReportsTheVolumesAndSnapshotsWhoseRecordsEndWithIt(String mode) throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        EmulatorConfig seeds = config(dir, false, true);
        seedVolumes(seeds, ACCOUNT, availableVolume("vol-0123456789abcdef0"));
        seedVolumes(seeds, OTHER_ACCOUNT, availableVolume("vol-0123456789abcdef1"));
        seed(seeds, OTHER_ACCOUNT, instanceWithLocalDisk());
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager, mode);
        String snapshotId = service.createSnapshot(REGION, "vol-0123456789abcdef0", null, List.of(), false)
                .getSnapshotId();

        service.beginShutdown();
        service.stopManagedContainers();

        Set<String> volumeIds = Set.of("vol-node", "vol-plain", "vol-root",
                "vol-0123456789abcdef0", "vol-0123456789abcdef1", "vol-0123456789abcdef2");
        verify(volumeManager).stored(argThat(ids -> volumeIds.equals(Set.copyOf(ids))), eq(List.of(snapshotId)));
        if ("memory".equals(mode)) {
            verify(volumeManager).forgottenAtShutdown(argThat(ids -> volumeIds.equals(Set.copyOf(ids))),
                    eq(List.of(snapshotId)));
        } else {
            verify(volumeManager, never()).forgottenAtShutdown(any(), any());
        }
    }

    /** The records go with a reset, so nothing would find the disk afterwards. */
    @Test
    void aResetDeletesTheLocalDiskOfAnInstance() throws Exception {
        seed(config(dir, false, true), OTHER_ACCOUNT, instanceWithLocalDisk());
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2Service service = service(true, containers, volumeManager);

        service.beforeReset();

        InOrder order = inOrder(containers, volumeManager);
        order.verify(containers).terminateForShutdown(argThat(disk -> "i-0123456789abcdef2".equals(disk.getInstanceId())));
        order.verify(volumeManager).deleteLocalDisk(argThat(disk -> "i-0123456789abcdef2".equals(disk.getInstanceId())));
        verify(volumeManager, times(1)).deleteLocalDisk(any());
    }

    private static Instance instanceWithLocalDisk() {
        Instance instance = instance("i-0123456789abcdef2", InstanceState.running(), "c-disk");
        instance.setLocalDiskGib(442);
        return instance;
    }

    /** The records are gone when the volume manager deletes the files, so it hears of them before, late ones too. */
    @Test
    void aResetReportsTheVolumesAndSnapshotsOfItsRecords() throws Exception {
        seedVolumes(config(dir, false, true), OTHER_ACCOUNT, availableVolume("vol-0123456789abcdef1"));
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.stopManagedContainers();
        Volume late = service.createVolume(REGION, REGION + "a", "gp3", 1, false, 0, null, null, List.of());
        service.beforeReset();

        Set<String> atTheTeardown = Set.of("vol-node", "vol-plain", "vol-root", "vol-0123456789abcdef1");
        Set<String> atTheReset = new HashSet<>(atTheTeardown);
        atTheReset.add(late.getVolumeId());
        InOrder order = inOrder(volumeManager);
        order.verify(volumeManager).stored(argThat(ids -> atTheTeardown.equals(Set.copyOf(ids))), eq(List.of()));
        order.verify(volumeManager).stored(argThat(ids -> atTheReset.equals(Set.copyOf(ids))), eq(List.of()));
    }

    /** What EC2 has in memory before it serves a request came from seed files, and only that is reported. */
    @ParameterizedTest
    @ValueSource(strings = {"memory", "persistent"})
    void aStartReportsWhatSeedFilesName(String mode) throws Exception {
        seed(config(dir, false, true), OTHER_ACCOUNT, instanceWithLocalDisk());
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, containers, volumeManager, mode);

        service.restoreMetadataRegistrations();
        service.createVolume(REGION, REGION + "a", "gp3", 1, false, 0, null, null, List.of());

        int reports = "memory".equals(mode) ? 1 : 0;
        verify(containers, times(reports)).seeded(
                Map.of("i-node", "c-node", "i-plain", "c-plain", "i-0123456789abcdef2", "c-disk"), Set.of());
        verify(volumeManager, times(reports)).seeded(argThat(ids -> Set.of("vol-node", "vol-plain", "vol-root",
                "vol-0123456789abcdef2").equals(Set.copyOf(ids))), eq(List.of()));
        verify(volumeManager, times(reports)).seeded(any(), any());
    }

    /** A reset or nuke releases every loop device, so EC2 reports nothing for it to keep. */
    @Test
    void aResetReportsNoVolumesToKeep() throws Exception {
        Ec2VolumeBlockDeviceManager volumeManager = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2Service service = service(true, mock(Ec2ContainerManager.class), volumeManager);

        service.stopManagedContainers();

        verify(volumeManager, never()).attachedAtShutdown(anyMap());
    }

    /** A running EKS node (i-node) and a running plain instance (i-plain), with EKS's keep-running setting. */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers) {
        return service(eksKeepsRunning, containers, null);
    }

    /**
     * As above, with {@code volumeManager} managing block devices: vol-node is attached to i-node at /dev/xvdf,
     * vol-plain to i-plain, and vol-root is i-node's root volume.
     */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers,
                               Ec2VolumeBlockDeviceManager volumeManager) {
        return service(eksKeepsRunning, containers, volumeManager, "persistent");
    }

    /** As above, in a Floci whose storage mode is {@code mode}. */
    private Ec2Service service(boolean eksKeepsRunning, Ec2ContainerManager containers,
                               Ec2VolumeBlockDeviceManager volumeManager, String mode) {
        EmulatorConfig config = config(dir, false, true);
        when(config.storage().mode()).thenReturn(mode);
        when(config.services().eks().keepRunningOnShutdown()).thenReturn(eksKeepsRunning);
        Instance node = instance("i-node", InstanceState.running(), "c-node");
        node.setOperator(new InstanceOperator(true, ServicePrincipals.of("eks"), true));
        node.setRootVolumeId("vol-root");
        node.setRootDeviceName("/dev/xvda");
        seed(config, ACCOUNT, node, instance("i-plain", InstanceState.running(), "c-plain"));
        seedVolumes(config, ACCOUNT, attachedVolume("vol-node", "i-node", "/dev/xvdf"),
                attachedVolume("vol-plain", "i-plain", "/dev/xvdf"), attachedVolume("vol-root", "i-node", "/dev/xvda"));
        StorageFactory storage = StorageFactories.open(config, "persistent");
        if (volumeManager == null) {
            return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                    mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage);
        }
        return new Ec2Service(config, containers, mock(Ec2PortForwardManager.class), mock(AmiImageResolver.class),
                mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage, null, null, volumeManager);
    }

    private static Volume availableVolume(String volumeId) {
        Volume volume = new Volume();
        volume.setVolumeId(volumeId);
        volume.setRegion(REGION);
        volume.setState("available");
        volume.setSize(1);
        return volume;
    }

    private static Volume attachedVolume(String volumeId, String instanceId, String device) {
        Volume volume = new Volume();
        volume.setVolumeId(volumeId);
        volume.setRegion(REGION);
        volume.setState("in-use");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volumeId);
        attachment.setInstanceId(instanceId);
        attachment.setDevice(device);
        attachment.setState("attached");
        volume.getAttachments().add(attachment);
        return volume;
    }
}
