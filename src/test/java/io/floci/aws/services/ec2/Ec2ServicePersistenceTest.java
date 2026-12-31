package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.PersistentStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.BlockDeviceMapping;
import io.floci.aws.services.ec2.model.DhcpConfiguration;
import io.floci.aws.services.ec2.model.DhcpOptions;
import io.floci.aws.services.ec2.model.EbsBlockDevice;
import io.floci.aws.services.ec2.model.Image;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.InternetGateway;
import io.floci.aws.services.ec2.model.IpPermission;
import io.floci.aws.services.ec2.model.KeyPair;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.NatGateway;
import io.floci.aws.services.ec2.model.NetworkAcl;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.RouteTable;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.SecurityGroupRule;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.SpotInstanceRequest;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.TransitGateway;
import io.floci.aws.services.ec2.model.UserIdGroupPair;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcEndpoint;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.floci.aws.services.ec2.Ec2KeyPairFixtures.ED25519_FINGERPRINT;
import static io.floci.aws.services.ec2.Ec2KeyPairFixtures.ED25519_KEY;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.ok;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.queryHandler;
import static io.floci.aws.testing.Ec2QueryHandlerFixtures.send;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression test for issue #1297 (persistent-restart case). EC2 networking and instance metadata
 * must be persisted via StorageFactory so that the VPC/subnet ids CloudFormation exports survive a
 * Floci restart. Before the fix Ec2Service used plain in-memory maps, so after a restart the
 * persisted CloudFormation exports/stack referenced VPC/subnet ids that EC2 had lost
 * (describe-subnets returned [] and ELBv2 failed with SubnetNotFound).
 *
 * <p>This builds an Ec2Service over PersistentStorage in a temp dir, creates a VPC/subnet, then
 * builds a SECOND Ec2Service over the SAME files (simulating a process restart) and asserts the
 * resources are still visible.
 */
class Ec2ServicePersistenceTest {

    private static final String REGION = "us-east-1";

    @Test
    void completedContainerLaunchSurvivesRestartWithoutAnUnrelatedWrite(@TempDir Path dir) throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        AtomicReference<Runnable> completion = new AtomicReference<>();
        doAnswer(invocation -> {
            completion.set(invocation.getArgument(9));
            return null;
        }).when(containers).launch(any(), any(ResolvedAmiImage.class), isNull(), eq(REGION),
                any(Ec2PortForwardManager.DesiredPorts.class), anyList(), anyMap(), any(), any(), any());
        Ec2Service original = newService(dir, containers);
        Instance launched = original.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        assertNull(persistedInstance(dir, launched).getDockerContainerId());

        // Docker finishes on a worker after RunInstances has written its pending record.
        launched.setDockerContainerId("native-container");
        launched.setContainerBridgeIp("10.73.1.10");
        launched.setState(InstanceState.running());
        runOnWorker(completion.get());

        Instance restored = persistedInstance(dir, launched);
        assertEquals("running", restored.getState().getName());
        assertEquals("native-container", restored.getDockerContainerId());
        assertEquals("10.73.1.10", restored.getContainerBridgeIp());
    }

    @Test
    void completedContainerStartPersistsItsNewAddressAndRunningState(@TempDir Path dir) throws Exception {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        AtomicReference<Runnable> completion = new AtomicReference<>();
        doAnswer(invocation -> {
            completion.set(invocation.getArgument(2));
            return null;
        }).when(containers).start(any(), any(), any(), any());
        Ec2Service original = newService(dir, containers);
        Instance instance = original.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        instance.setDockerContainerId("retained-container");
        instance.setContainerBridgeIp("10.73.1.10");
        instance.setState(InstanceState.stopped());
        original.startInstances(REGION, List.of(instance.getInstanceId()));
        assertEquals("pending", persistedInstance(dir, instance).getState().getName());

        instance.setContainerBridgeIp("10.73.1.11");
        instance.setState(InstanceState.running());
        runOnWorker(completion.get());

        Instance restored = persistedInstance(dir, instance);
        assertEquals("running", restored.getState().getName());
        assertEquals("retained-container", restored.getDockerContainerId());
        assertEquals("10.73.1.11", restored.getContainerBridgeIp());
    }

    @Test
    void completedContainerPersistsWhenVolumeRestorationThrows(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        RuntimeException failure = new IllegalStateException("Volume mount unavailable");
        doThrow(failure).when(launch.devices()).attachVolume(launch.volume(), launch.instance(), "/dev/sdf");
        launch.instance().setDockerContainerId("started-container");
        launch.instance().setState(InstanceState.running());

        ExecutionException thrown = assertThrows(ExecutionException.class, () -> runOnWorker(launch.completion()));

        assertSame(failure, thrown.getCause());
        Instance restored = persistedInstance(dir, launch.instance());
        assertEquals("running", restored.getState().getName());
        assertEquals("started-container", restored.getDockerContainerId());
    }

    @Test
    void lateContainerCompletionDoesNotRestoreAPrunedInstance(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.terminated());
        launch.instance().setTerminatedAt(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2));
        launch.service().pruneTerminatedInstances();

        runOnWorker(launch.completion());

        assertTrue(load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}).isEmpty());
        verify(launch.devices(), never()).attachVolume(any(), any(), any());
    }

    @Test
    void lateContainerCompletionDoesNotRestoreAnInstanceRemovedDuringReset(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.running());
        launch.service().beforeReset();
        try {
            launch.service().deleteInstanceForTest(REGION, launch.instance().getInstanceId());
            launch.service().clear();
        } finally {
            launch.service().afterReset();
        }

        runOnWorker(launch.completion());

        assertTrue(load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}).isEmpty());
        verify(launch.devices(), never()).attachVolume(any(), any(), any());
    }

    @Test
    void containerCompletionPausesDuringResetAndResumesAfterwards(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.running());
        launch.service().beforeReset();
        try {
            runOnWorker(launch.completion());
            assertEquals("pending", persistedInstance(dir, launch.instance()).getState().getName());
            verify(launch.devices(), never()).attachVolume(any(), any(), any());
        } finally {
            // A reset can fail before wiping storage; afterReset must resume publications.
            launch.service().afterReset();
        }
        runOnWorker(launch.completion());
        assertEquals("running", persistedInstance(dir, launch.instance()).getState().getName());
        verify(launch.devices()).attachVolume(launch.volume(), launch.instance(), "/dev/sdf");
    }

    @Test
    void resetDrainsAnActiveContainerCompletionBeforeStorageCanBeCleared(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.running());
        CountDownLatch restoring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch resetting = new CountDownLatch(1);
        doAnswer(invocation -> {
            restoring.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(launch.devices()).attachVolume(launch.volume(), launch.instance(), "/dev/sdf");
        FutureTask<Void> completion = new FutureTask<>(launch.completion(), null);
        FutureTask<Void> reset = new FutureTask<>(() -> {
            resetting.countDown();
            launch.service().beforeReset();
        }, null);
        new Thread(completion).start();
        try {
            assertTrue(restoring.await(10, TimeUnit.SECONDS));
            new Thread(reset).start();
            assertTrue(resetting.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> reset.get(100, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            completion.get(10, TimeUnit.SECONDS);
            reset.get(10, TimeUnit.SECONDS);
            launch.service().afterReset();
        }
        assertEquals("running", persistedInstance(dir, launch.instance()).getState().getName());
    }

    @Test
    void pruningWaitsForAnActiveCompletionAndLeavesNoPersistedInstance(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.running());
        CountDownLatch restoring = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch pruning = new CountDownLatch(1);
        doAnswer(invocation -> {
            restoring.countDown();
            assertTrue(release.await(10, TimeUnit.SECONDS));
            return null;
        }).when(launch.devices()).attachVolume(launch.volume(), launch.instance(), "/dev/sdf");
        FutureTask<Void> completion = new FutureTask<>(launch.completion(), null);
        FutureTask<Void> prune = new FutureTask<>(() -> {
            pruning.countDown();
            launch.service().pruneTerminatedInstances();
        }, null);
        new Thread(completion).start();
        try {
            assertTrue(restoring.await(10, TimeUnit.SECONDS));
            launch.instance().setState(InstanceState.terminated());
            launch.instance().setTerminatedAt(System.currentTimeMillis() - TimeUnit.HOURS.toMillis(2));
            new Thread(prune).start();
            assertTrue(pruning.await(10, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> prune.get(100, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
            completion.get(10, TimeUnit.SECONDS);
            prune.get(10, TimeUnit.SECONDS);
        }
        assertTrue(load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}).isEmpty());
    }

    @Test
    void completionDoesNotReattachVolumesAfterTheInstanceHasStopped(@TempDir Path dir) throws Exception {
        PendingContainerLaunch launch = pendingContainerLaunch(dir);
        launch.instance().setState(InstanceState.stopped());

        runOnWorker(launch.completion());

        verify(launch.devices(), never()).attachVolume(any(), any(), any());
        assertEquals("stopped", persistedInstance(dir, launch.instance()).getState().getName());
    }

    @Test
    void retainedInterfaceAddressInstanceSurvivesRestart(@TempDir Path dir) {
        Ec2Service service = newMockModeService(dir);
        String subnet = service.createSubnet(REGION, service.createVpc(REGION, "10.235.0.0/24", false).getVpcId(),
                "10.235.0.0/24", REGION + "a").getSubnetId();
        String networkInterface = service.createNetworkInterface(REGION, subnet, null, null,
                List.of(), List.of(), List.of()).getNetworkInterfaceId();
        Instance first = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro",
                1, 1, null, List.of(), subnet, null, List.of(), null, null,
                null, networkInterface, 0).getInstances().getFirst();
        Address address = service.allocateAddress(REGION);
        service.associateAddress(REGION, address.getAllocationId(), first.getInstanceId());
        String association = address.getAssociationId();
        service.terminateInstances(REGION, List.of(first.getInstanceId()));
        assertNull(newMockModeService(dir).describeAddresses(REGION, List.of(address.getAllocationId()), Map.of())
                .getFirst().getInstanceId());
        Instance second = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro",
                1, 1, null, List.of(), subnet, null, List.of(), null, null,
                null, networkInterface, 0).getInstances().getFirst();

        Ec2Service restarted = newMockModeService(dir);
        Address restored = restarted.describeAddresses(REGION, List.of(address.getAllocationId()), Map.of())
                .getFirst();
        assertEquals(second.getInstanceId(), restored.getInstanceId());
        assertEquals(association, restored.getAssociationId());
        assertEquals(networkInterface, restored.getNetworkInterfaceId());
        assertTrue(restarted.describeAddresses(REGION, List.of(address.getAllocationId()),
                Map.of("instance-id", List.of(first.getInstanceId()))).isEmpty());
    }

    @Test
    void deadHostAddressReconciliationSurvivesRestart(@TempDir Path dir) throws IOException {
        Ec2Service service = newMockModeService(dir);
        String subnet = service.createSubnet(REGION, service.createVpc(REGION, "10.232.0.0/24", false).getVpcId(),
                "10.232.0.0/24", REGION + "a").getSubnetId();
        String networkInterface = service.createNetworkInterface(REGION, subnet, null, null,
                List.of(), List.of(), List.of()).getNetworkInterfaceId();
        Instance host = service.runInstances(REGION, "ami-1234567890abcdef0", "t3.micro",
                1, 1, null, List.of(), subnet, null, List.of(), null, null,
                null, networkInterface, 0).getInstances().getFirst();
        Address address = service.allocateAddress(REGION);
        service.associateAddress(REGION, address.getAllocationId(), host.getInstanceId());
        String association = address.getAssociationId();
        // Reconcile the asynchronous terminal state, then reopen the persisted address store.
        host.setState(InstanceState.terminated());
        assertNull(service.describeNetworkInterfaces(REGION, List.of(networkInterface), Map.of(), 0, null)
                .networkInterfaces().getFirst().getAttachment());
        Address persisted = newMockModeService(dir).describeAddresses(REGION, List.of(address.getAllocationId()), Map.of())
                .getFirst();
        assertNull(persisted.getInstanceId());
        assertEquals(association, persisted.getAssociationId());
        assertEquals(networkInterface, persisted.getNetworkInterfaceId());
    }

    private PendingContainerLaunch pendingContainerLaunch(Path dir) {
        Ec2ContainerManager containers = mock(Ec2ContainerManager.class);
        AtomicReference<Runnable> completion = new AtomicReference<>();
        doAnswer(invocation -> {
            completion.set(invocation.getArgument(9));
            return null;
        }).when(containers).launch(any(), any(ResolvedAmiImage.class), isNull(), eq(REGION),
                any(Ec2PortForwardManager.DesiredPorts.class), anyList(), anyMap(), any(), any(), any());
        Ec2VolumeBlockDeviceManager devices = mock(Ec2VolumeBlockDeviceManager.class);
        Ec2ImageCatalog catalog = new Ec2ImageCatalog();
        InMemoryStorageFactory stores = new InMemoryStorageFactory("000000000000")
                .withStore("ec2-instances.json", load(dir, "ec2-instances.json",
                        new TypeReference<Map<String, Instance>>() {}))
                .withStore("ec2-volumes.json", load(dir, "ec2-volumes.json",
                        new TypeReference<Map<String, Volume>>() {}));
        Ec2Service service = new Ec2Service(config(false), containers,
                mock(Ec2PortForwardManager.class), new AmiImageResolver(catalog), catalog,
                new Ec2InstanceTypeCatalog(), stores, null, null, devices);
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeSize(3);
        LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
        mapping.setDeviceName("/dev/sdf");
        mapping.setEbs(ebs);
        Instance instance = service.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null,
                null, null, 0, null, null, null, null, false, null, null,
                List.of(mapping), false, null, null).getInstances().getFirst();
        Volume volume = service.describeVolumes(REGION, List.of(), Map.of()).stream()
                .filter(candidate -> !candidate.getVolumeId().equals(instance.getRootVolumeId()))
                .findFirst().orElseThrow();
        return new PendingContainerLaunch(service, instance, volume, devices, completion.get());
    }

    private record PendingContainerLaunch(Ec2Service service, Instance instance, Volume volume,
                                          Ec2VolumeBlockDeviceManager devices, Runnable completion) {}

    @Test
    void portForwardCallbackCannotReinsertAnInstanceRemovedAfterOwnerLookup(@TempDir Path dir) {
        StorageBackend<String, Instance> delegate = load(dir, "ec2-instances.json",
                new TypeReference<Map<String, Instance>>() {});
        AccountAwareStorageBackend<Instance> instances = spy(
                new AccountAwareStorageBackend<>(delegate, null, "000000000000"));
        AtomicReference<Consumer<Instance>> persister = new AtomicReference<>();
        Ec2PortForwardManager ports = mock(Ec2PortForwardManager.class);
        doAnswer(invocation -> {
            persister.set(invocation.getArgument(0));
            return null;
        }).when(ports).setPersister(any());
        Ec2Service original = newService(dir, null, instances, ports);
        Instance instance = original.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        original.restoreMetadataRegistrations();
        String storageKey = REGION + "::" + instance.getInstanceId();
        doAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Optional<AccountAwareStorageBackend.OwnedEntry<Instance>> owner =
                    (Optional<AccountAwareStorageBackend.OwnedEntry<Instance>>) invocation.callRealMethod();
            instances.clear();
            return owner;
        }).when(instances).findAnyAccountEntry(storageKey);

        persister.get().accept(instance);

        assertTrue(delegate.isEmpty());
        assertTrue(load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}).isEmpty());
    }

    @Test
    void portForwardCallbackCannotReinsertADeletedUnwrappedInstance(@TempDir Path dir) {
        StorageBackend<String, Instance> instances = load(dir, "ec2-instances.json",
                new TypeReference<Map<String, Instance>>() {});
        AtomicReference<Consumer<Instance>> persister = new AtomicReference<>();
        Ec2PortForwardManager ports = mock(Ec2PortForwardManager.class);
        doAnswer(invocation -> {
            persister.set(invocation.getArgument(0));
            return null;
        }).when(ports).setPersister(any());
        Ec2Service original = newService(dir, null, instances, ports);
        Instance instance = original.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        original.restoreMetadataRegistrations();
        instances.delete(REGION + "::" + instance.getInstanceId());

        persister.get().accept(instance);

        assertTrue(instances.isEmpty());
        assertTrue(load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}).isEmpty());
    }

    @Test
    void portForwardCallbackPersistsTheCurrentOwnedInstance(@TempDir Path dir) throws Exception {
        StorageBackend<String, Instance> delegate = load(dir, "ec2-instances.json",
                new TypeReference<Map<String, Instance>>() {});
        AccountAwareStorageBackend<Instance> instances =
                new AccountAwareStorageBackend<>(delegate, null, "000000000000");
        AtomicReference<Consumer<Instance>> persister = new AtomicReference<>();
        Ec2PortForwardManager ports = mock(Ec2PortForwardManager.class);
        doAnswer(invocation -> {
            persister.set(invocation.getArgument(0));
            return null;
        }).when(ports).setPersister(any());
        Ec2Service original = newService(dir, null, instances, ports);
        Instance instance = original.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro",
                1, 1, null, List.of(), null, null, List.of(), null, null).getInstances().getFirst();
        original.restoreMetadataRegistrations();
        instance.setContainerBridgeIp("10.73.1.14");

        runOnWorker(() -> persister.get().accept(instance));

        Instance restored = load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {})
                .get("000000000000/" + REGION + "::" + instance.getInstanceId()).orElseThrow();
        assertEquals("10.73.1.14", restored.getContainerBridgeIp());
    }

    private Instance persistedInstance(Path dir, Instance instance) {
        StorageBackend<String, Instance> stored = load(dir, "ec2-instances.json",
                new TypeReference<Map<String, Instance>>() {});
        return stored.get(REGION + "::" + instance.getInstanceId())
                .or(() -> stored.get("000000000000/" + REGION + "::" + instance.getInstanceId())).orElseThrow();
    }

    private static void runOnWorker(Runnable completion) throws Exception {
        FutureTask<Void> worker = new FutureTask<>(completion, null);
        Thread thread = new Thread(worker);
        thread.start();
        worker.get(10, TimeUnit.SECONDS);
        thread.join();
    }

    @Test
    void deletedLatestLaunchTemplateVersionIsNotReusedAfterRestart(@TempDir Path dir) {
        Ec2Service original = newService(dir);
        String id = original.createLaunchTemplate(
                REGION, "persisted-version-counter", new LaunchTemplateData(), List.of()).getLaunchTemplateId();
        original.createLaunchTemplateVersion(REGION, id, null, "1", new LaunchTemplateData());
        original.createLaunchTemplateVersion(REGION, id, null, "1", new LaunchTemplateData());
        original.deleteLaunchTemplateVersions(REGION, id, null, List.of("3"), false);

        Ec2Service restarted = newService(dir);
        assertEquals("2", restarted.describeLaunchTemplates(
                REGION, List.of(id), List.of(), Map.of()).getFirst().getLatestVersionNumber());
        assertEquals("4", restarted.createLaunchTemplateVersion(
                REGION, id, null, "1", new LaunchTemplateData()).getLatestVersionNumber());
        restarted.deleteLaunchTemplateVersion(REGION, id, "4");
        assertEquals("5", newService(dir).createLaunchTemplateVersion(
                REGION, id, null, "1", new LaunchTemplateData()).getLatestVersionNumber());
    }

    @Test
    void legacyLaunchTemplateRetainsItsHighestIssuedVersionBeforeDeletion(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("ec2-launch-templates.json"), """
                {
                  "us-east-1::lt-legacy-counter": {
                    "launchTemplateId": "lt-legacy-counter",
                    "launchTemplateName": "legacy-counter",
                    "defaultVersionNumber": "1",
                    "latestVersionNumber": "9",
                    "region": "us-east-1",
                    "versions": {
                      "1": {"imageId": "ami-original"},
                      "9": {"imageId": "ami-later"}
                    }
                  }
                }
                """);
        Ec2Service restored = newService(dir);
        restored.deleteLaunchTemplateVersions(REGION, "lt-legacy-counter", null, List.of("9"), false);
        LaunchTemplate created = newService(dir).createLaunchTemplateVersion(
                REGION, "lt-legacy-counter", null, "1", new LaunchTemplateData());
        assertEquals("10", created.getLatestVersionNumber());
        assertEquals("1", created.getDefaultVersionNumber());
        assertEquals("ami-original", created.getData().getImageId());
    }

    @Test
    void deletedTransitGatewayStaysDescribableByIdAfterRestart(@TempDir Path dir) {
        Ec2Service original = newService(dir);
        String id = original.createTransitGateway(REGION, "gone", null, List.of()).getTransitGatewayId();
        original.deleteTransitGateway(REGION, id);

        TransitGateway described = newService(dir)
                .describeTransitGateways(REGION, List.of(id), List.of()).getFirst();
        assertEquals(id, described.getTransitGatewayId());
        assertEquals("deleted", described.getState());
    }

    @Test
    void dhcpOptionsSurviveRestart(@TempDir Path dir) {
        Ec2Service original = newService(dir);
        String id = original.createDhcpOptions(REGION,
                List.of(new DhcpConfiguration("domain-name", List.of("persistent.example")))).getDhcpOptionsId();

        DhcpOptions restored = newService(dir).describeDhcpOptions(REGION, List.of(id), List.of(), 0, null)
                .items().getFirst();
        assertEquals(id, restored.getDhcpOptionsId());
        assertEquals("persistent.example", restored.getConfigurations().getFirst().getValues().getFirst());
    }

    @Test
    void startupRestoresDefaultDhcpOptionsReferencedByLegacyVpc(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("ec2-vpcs.json"), """
                {
                  "us-east-1::vpc-legacy": {
                    "vpcId": "vpc-legacy",
                    "region": "us-east-1",
                    "ownerId": "000000000000",
                    "dhcpOptionsId": "dopt-default"
                  }
                }
                """);

        Ec2Service restarted = newService(dir);

        DhcpOptions restored = restarted.describeDhcpOptions(REGION, List.of("dopt-default"), List.of(), 0, null)
                .items().getFirst();
        assertEquals("dopt-default", restored.getDhcpOptionsId());
    }

    @Test
    void createVpcRestoresDeletedDefaultDhcpOptionsAfterRestart(@TempDir Path dir) {
        Ec2Service original = newService(dir);
        original.ensureDefaultResources(REGION);
        String defaultVpcId = original.describeVpcs(REGION, List.of(), List.of()).stream()
                .filter(Vpc::isDefault).findFirst().orElseThrow().getVpcId();
        original.associateDhcpOptions(REGION, "default", defaultVpcId);
        original.deleteDhcpOptions(REGION, "dopt-default");

        Ec2Service restarted = newService(dir);
        restarted.ensureDefaultResources(REGION);
        assertTrue(restarted.describeDhcpOptions(REGION, List.of(), List.of(), 0, null)
                .items().isEmpty());
        assertEquals("dopt-default", restarted.createVpc(REGION, "10.78.0.0/16", false).getDhcpOptionsId());
        DhcpOptions restored = restarted.describeDhcpOptions(REGION, List.of("dopt-default"), List.of(), 0, null)
                .items().getFirst();
        assertEquals("dopt-default", restored.getDhcpOptionsId());
        assertEquals("default", restarted.requireVpc(REGION, defaultVpcId).getDhcpOptionsId());
    }

    @Test
    void elasticIpMetadataSurvivesRestart(@TempDir Path dir) {
        String region = "us-west-2";
        String pool = "ipv4pool-ec2-0123456789abcdef0";
        String borderGroup = "us-west-2-lax-1";
        Ec2Service first = newService(dir);
        Address allocated = first.allocateAddress(region, pool, borderGroup);

        Ec2Service restarted = newService(dir);
        Address described = restarted.describeAddresses(
                region, List.of(allocated.getAllocationId()), Map.of()).getFirst();

        assertEquals(allocated.getAllocationId(), described.getAllocationId());
        assertEquals(pool, described.getPublicIpv4Pool());
        assertEquals(borderGroup, described.getNetworkBorderGroup());
    }

    @Test
    void legacyElasticIpMetadataDefaultsToAmazonAndItsStoredRegion(@TempDir Path dir) throws IOException {
        String region = "us-west-2";
        String allocationId = "eipalloc-0123456789abcdef0";
        String legacyJson = """
                {
                  "%s::%s": {
                    "allocationId": "%s",
                    "publicIp": "54.1.2.3",
                    "domain": "vpc",
                    "region": "%s"
                  }
                }
                """.formatted(region, allocationId, allocationId, region);
        Files.writeString(dir.resolve("ec2-addresses.json"), legacyJson);

        Ec2Service restarted = newService(dir);
        Address described = restarted.describeAddresses(region, List.of(allocationId), Map.of()).getFirst();

        assertEquals("amazon", described.getPublicIpv4Pool());
        assertEquals(region, described.getNetworkBorderGroup());
    }

    @Test
    void deletedVpcDefaultResourcesRemainAbsentAfterRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Vpc vpc = first.createVpc(REGION, "10.77.0.0/16", false);
        SecurityGroup defaultGroup = first.describeSecurityGroups(REGION, List.of(), List.of(), Map.of()).stream()
                .filter(group -> vpc.getVpcId().equals(group.getVpcId()) && "default".equals(group.getGroupName()))
                .findFirst().orElseThrow();

        first.deleteVpc(REGION, vpc.getVpcId());
        Ec2Service restarted = newService(dir);

        assertTrue(restarted.describeVpcs(REGION, List.of(), Map.of()).stream()
                .noneMatch(candidate -> vpc.getVpcId().equals(candidate.getVpcId())));
        assertTrue(restarted.describeSecurityGroups(REGION, List.of(), List.of(), Map.of()).stream()
                .noneMatch(group -> vpc.getVpcId().equals(group.getVpcId())));
        assertTrue(restarted.describeSecurityGroupRules(
                REGION, List.of(defaultGroup.getGroupId()), List.of()).isEmpty());
        assertTrue(restarted.describeRouteTables(REGION, List.of(), Map.of()).stream()
                .noneMatch(table -> vpc.getVpcId().equals(table.getVpcId())));
        assertTrue(restarted.describeNetworkAcls(REGION, List.of(), Map.of()).stream()
                .noneMatch(acl -> vpc.getVpcId().equals(acl.getVpcId())));
    }

    @Test
    void emptyNetworkDiscoverySurvivesRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        assertTrue(first.describeEgressOnlyInternetGateways("us-east-1", List.of(), Map.of()).isEmpty());

        Ec2Service restarted = newService(dir);
        assertTrue(restarted.describeEgressOnlyInternetGateways("us-east-1", List.of(), Map.of("tag:Owner", List.of("TeamA"))).isEmpty());
    }

    @Test
    void vpcAndSubnetSurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Vpc vpc = first.createVpc(REGION, "10.0.0.0/16", false);
        Subnet subnet = first.createSubnet(REGION, vpc.getVpcId(), "10.0.1.0/24", REGION + "a");

        // A fresh service over the same persistent files = a restart with the same data dir.
        Ec2Service restarted = newService(dir);

        List<Vpc> vpcs = restarted.describeVpcs(REGION, List.of(vpc.getVpcId()), Map.of());
        assertEquals(1, vpcs.size(), "VPC must survive restart");
        assertEquals("10.0.0.0/16", vpcs.get(0).getCidrBlock());

        List<Subnet> subnets = restarted.describeSubnets(REGION, List.of(subnet.getSubnetId()), Map.of());
        assertEquals(1, subnets.size(), "Subnet must survive restart");
        assertEquals(vpc.getVpcId(), subnets.get(0).getVpcId());
        assertEquals("10.0.1.0/24", subnets.get(0).getCidrBlock());
    }

    /**
     * Issue #5580: a subnet persisted before zone ids took AWS's shape stored
     * {@code ap-southeast-1-az1}, which DescribeAvailabilityZones no longer publishes.
     */
    @Test
    void legacySubnetZoneIdReadsBackAsTheIdDescribeAvailabilityZonesPublishes(@TempDir Path dir)
            throws IOException {
        Files.writeString(dir.resolve("ec2-subnets.json"), """
                {
                  "ap-southeast-1::subnet-legacy": {
                    "subnetId": "subnet-legacy",
                    "vpcId": "vpc-legacy",
                    "cidrBlock": "172.31.0.0/20",
                    "state": "available",
                    "availabilityZone": "ap-southeast-1b",
                    "availabilityZoneId": "ap-southeast-1-az2",
                    "region": "ap-southeast-1"
                  }
                }
                """);

        Ec2Service restarted = newService(dir);

        Subnet subnet = restarted.describeSubnets("ap-southeast-1", List.of("subnet-legacy"), Map.of())
                .getFirst();
        assertEquals("apse1-az2", subnet.getAvailabilityZoneId());
        List<Map<String, String>> zones = restarted.describeAvailabilityZones("ap-southeast-1", List.of(),
                List.of(subnet.getAvailabilityZoneId()), List.of());
        assertEquals("ap-southeast-1b", zones.getFirst().get("zoneName"));
    }

    @Test
    void registeredImageAndSnapshotSurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Image image = first.registerImage(REGION, "persisted-image", "persisted image", "x86_64",
                "/dev/sda1", List.of(blockDeviceMapping("snap-persisted", 12)));

        Ec2Service restarted = newService(dir);

        List<Image> images = restarted.describeImages(REGION, List.of(image.getImageId()), List.of(), Map.of());
        assertEquals(1, images.size(), "registered image must survive restart");
        assertEquals("persisted-image", images.getFirst().getName());
        assertEquals("snap-persisted",
                images.getFirst().getBlockDeviceMappings().getFirst().getEbs().getSnapshotId());

        List<Snapshot> snapshots = restarted.describeSnapshots(REGION, List.of("snap-persisted"), List.of(), Map.of());
        assertEquals(1, snapshots.size(), "linked snapshot must survive restart");
        assertEquals(12, snapshots.getFirst().getVolumeSize());
    }

    /**
     * Creation provenance is stored beside the runtime ancestor rather than derived from it, so a
     * restart reads both back from the image files and a copy still names its immediate source.
     */
    @Test
    void imageCreationProvenanceSurvivesRestartApartFromTheRuntimeAncestor(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        String instanceId = first.runInstances(REGION, "ami-0abcdef1234567890", "t3.micro", 1, 1, null,
                List.of(), null, null, List.of(), null, null).getInstances().getFirst().getInstanceId();
        Image captured = first.createImage(REGION, instanceId, "provenance-capture", null, true);
        Image copied = first.copyImage("us-west-2", REGION, captured.getImageId(),
                "provenance-copy", null, false, List.of());

        Ec2Service restarted = newService(dir);

        Image restoredCapture = restarted.describeImages(REGION, List.of(captured.getImageId()), List.of(), Map.of())
                .getFirst();
        assertEquals("ami-0abcdef1234567890", restoredCapture.getCreationSourceImageId());
        assertEquals(REGION, restoredCapture.getCreationSourceImageRegion());
        assertEquals(instanceId, restoredCapture.getCreationSourceInstanceId());
        Image restoredCopy = restarted.describeImages("us-west-2", List.of(copied.getImageId()), List.of(), Map.of())
                .getFirst();
        assertEquals(captured.getImageId(), restoredCopy.getCreationSourceImageId());
        assertEquals(REGION, restoredCopy.getCreationSourceImageRegion());
        assertNull(restoredCopy.getCreationSourceInstanceId());
        assertEquals("ami-0abcdef1234567890", restoredCopy.getSourceImageId());
    }

    /**
     * An image store as Floci wrote it before creation provenance was kept: a CreateImage AMI and its
     * cross-region copy, each holding only its launchable ancestor, the catalog AMI, under
     * {@code sourceImageId}. Both load and report no provenance, rather than passing that ancestor
     * off as the image they were made from, and a copy made after the upgrade names its source.
     */
    @Test
    void imagesSavedBeforeCreationProvenanceWasKeptLoadWithoutIt(@TempDir Path dir) throws IOException {
        String capture = "ami-d62643c08afd5b4dd";
        String copy = "ami-a6f93de002cd6d39b";
        String legacyJson = """
                {
                  "us-west-2::%2$s" : {
                    "imageId" : "%2$s",
                    "name" : "legacy-copy",
                    "description" : "legacy-copy",
                    "state" : "available",
                    "ownerId" : "000000000000",
                    "architecture" : "x86_64",
                    "rootDeviceType" : "ebs",
                    "rootDeviceName" : "/dev/xvda",
                    "virtualizationType" : "hvm",
                    "hypervisor" : "xen",
                    "platform" : null,
                    "imageOwnerAlias" : null,
                    "creationDate" : "2026-10-20T01:38:17.112Z",
                    "region" : "us-west-2",
                    "sourceImageId" : "ami-0abcdef1234567890",
                    "dockerImage" : null,
                    "blockDeviceMappings" : [ {
                      "deviceName" : "/dev/xvda",
                      "ebs" : {
                        "snapshotId" : "snap-551e5e74928952115",
                        "volumeSize" : 8,
                        "volumeType" : "gp2",
                        "deleteOnTermination" : true,
                        "encrypted" : null
                      }
                    } ],
                    "tags" : [ ],
                    "public" : false
                  },
                  "us-east-1::%1$s" : {
                    "imageId" : "%1$s",
                    "name" : "legacy-capture",
                    "description" : "legacy-capture",
                    "state" : "available",
                    "ownerId" : "000000000000",
                    "architecture" : "x86_64",
                    "rootDeviceType" : "ebs",
                    "rootDeviceName" : "/dev/xvda",
                    "virtualizationType" : "hvm",
                    "hypervisor" : "xen",
                    "platform" : null,
                    "imageOwnerAlias" : null,
                    "creationDate" : "2026-10-20T01:38:17.105Z",
                    "region" : "us-east-1",
                    "sourceImageId" : "ami-0abcdef1234567890",
                    "dockerImage" : null,
                    "blockDeviceMappings" : [ {
                      "deviceName" : "/dev/xvda",
                      "ebs" : {
                        "snapshotId" : "snap-932ddc3942d093a00",
                        "volumeSize" : 8,
                        "volumeType" : "gp2",
                        "deleteOnTermination" : true,
                        "encrypted" : null
                      }
                    } ],
                    "tags" : [ ],
                    "public" : false
                  }
                }
                """.formatted(capture, copy);
        Files.writeString(dir.resolve("ec2-registered-images.json"), legacyJson);

        Ec2Service restarted = newService(dir);

        Image restoredCapture = restarted.describeImages(REGION, List.of(capture), List.of(), Map.of()).getFirst();
        Image restoredCopy = restarted.describeImages("us-west-2", List.of(copy), List.of(), Map.of()).getFirst();
        assertEquals("legacy-capture", restoredCapture.getName());
        assertEquals("ami-0abcdef1234567890", restoredCopy.getSourceImageId());
        for (Image restored : List.of(restoredCapture, restoredCopy)) {
            assertNull(restored.getCreationSourceImageId());
            assertNull(restored.getCreationSourceImageRegion());
            assertNull(restored.getCreationSourceInstanceId());
        }
        assertTrue(restarted.describeImages("us-west-2", List.of(), List.of(),
                Map.of("source-image-id", List.of("*"))).isEmpty());

        Image copiedNow = restarted.copyImage("us-west-2", REGION, capture,
                "copied-after-upgrade", null, false, List.of());
        assertEquals(capture, copiedNow.getCreationSourceImageId());
        assertEquals(REGION, copiedNow.getCreationSourceImageRegion());
        assertEquals("ami-0abcdef1234567890", copiedNow.getSourceImageId());
    }

    @Test
    void volumeSnapshotMetadataSurvivesSourceDeletionAndRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Volume volume = first.createVolume(REGION, REGION + "a", "gp2", 10, true,
                0, null, null, List.of(new Tag("SourceOnly", "volume")));
        Snapshot created = first.createSnapshot(REGION, volume.getVolumeId(), "persisted snapshot",
                List.of(new Tag("Purpose", "backup")), false);
        first.deleteVolume(REGION, volume.getVolumeId());

        Ec2Service restarted = newService(dir);
        Snapshot restored = restarted.describeSnapshots(REGION, List.of(created.getSnapshotId()),
                List.of("self"), Map.of("tag:Purpose", List.of("backup"))).getFirst();

        assertEquals(volume.getVolumeId(), restored.getVolumeId());
        assertEquals(10, restored.getVolumeSize());
        assertEquals("000000000000", restored.getOwnerId());
        assertEquals(REGION, restored.getRegion());
        assertEquals("completed", restored.getState());
        assertEquals("100%", restored.getProgress());
        assertEquals("persisted snapshot", restored.getDescription());
        assertEquals(created.getStartTime(), restored.getStartTime());
        assertTrue(restored.isEncrypted());
        assertEquals(1, restored.getTags().size());
        assertEquals("Purpose", restored.getTags().getFirst().getKey());
        assertEquals("backup", restored.getTags().getFirst().getValue());
        assertEquals("InvalidVolume.NotFound", assertThrows(AwsException.class,
                () -> restarted.describeVolumes(REGION, List.of(volume.getVolumeId()), Map.of())).getErrorCode());
    }

    @Test
    void imageAndSnapshotPermissionChangesSurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Volume volume = first.createVolume(REGION, REGION + "a", "gp2", 10, false,
                0, null, null, List.of());
        Snapshot snapshot = first.createSnapshot(REGION, volume.getVolumeId(), null, List.of(), false);
        Image image = first.registerImage(REGION, "shared-persisted-image", null, "x86_64",
                "/dev/sda1", List.of(blockDeviceMapping(snapshot.getSnapshotId(), 10)));
        first.modifyImageLaunchPermissions(REGION, image.getImageId(),
                List.of("333344445555"), List.of(), false);
        first.modifySnapshotCreateVolumePermissions(REGION, snapshot.getSnapshotId(),
                List.of("333344445555"), List.of(), false);

        Ec2Service restarted = newService(dir);
        assertEquals(List.of("333344445555"),
                restarted.describeImageLaunchPermissions(REGION, image.getImageId(), false));
        assertEquals(List.of("333344445555"),
                restarted.describeSnapshotCreateVolumePermissions(REGION, snapshot.getSnapshotId(), false));
        restarted.modifyImageLaunchPermissions(REGION, image.getImageId(),
                List.of(), List.of("333344445555"), false);
        restarted.modifySnapshotCreateVolumePermissions(REGION, snapshot.getSnapshotId(),
                List.of(), List.of("333344445555"), false);

        Ec2Service afterRemoval = newService(dir);
        assertTrue(afterRemoval.describeImageLaunchPermissions(REGION, image.getImageId(), false).isEmpty());
        assertTrue(afterRemoval.describeSnapshotCreateVolumePermissions(REGION, snapshot.getSnapshotId(), false).isEmpty());
    }

    @Test
    void managedPrefixListAndItsVersionHistorySurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        ManagedPrefixList created = first.createManagedPrefixList(REGION, "persisted-list", "IPv4", 5,
                List.of(new PrefixListEntry("10.0.0.0/8", "corporate")), List.of());
        first.modifyManagedPrefixList(REGION, created.getPrefixListId(), null, null, null,
                List.of(new PrefixListEntry("192.168.0.0/16", "lab")), List.of());

        Ec2Service restarted = newService(dir);

        List<ManagedPrefixList> lists =
                restarted.describeManagedPrefixLists(REGION, List.of(created.getPrefixListId()), Map.of());
        assertEquals(1, lists.size(), "managed prefix list must survive restart");
        assertEquals("persisted-list", lists.getFirst().getPrefixListName());
        assertEquals(2, lists.getFirst().getVersion());

        // Entry history is a nested map on the model, so a restart is the first place a broken
        // serialization round trip would show up.
        assertEquals(2,
                restarted.getManagedPrefixListEntries(REGION, created.getPrefixListId(), null).size());
        List<PrefixListEntry> firstVersion =
                restarted.getManagedPrefixListEntries(REGION, created.getPrefixListId(), 1L);
        assertEquals(1, firstVersion.size(), "earlier version must survive restart");
        assertEquals("corporate", firstVersion.getFirst().getDescription());
    }

    @Test
    void securityGroupRuleSourcesSurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        Vpc vpc = first.createVpc(REGION, "10.0.0.0/16", false);
        SecurityGroup source = first.createSecurityGroup(REGION, "source-sg", "traffic source", vpc.getVpcId());
        SecurityGroup target = first.createSecurityGroup(REGION, "target-sg", "traffic target", vpc.getVpcId());

        IpPermission perm = new IpPermission();
        perm.setIpProtocol("tcp");
        perm.setFromPort(443);
        perm.setToPort(443);
        UserIdGroupPair pair = new UserIdGroupPair();
        pair.setGroupId(source.getGroupId());
        pair.setDescription("from-source-sg");
        perm.getUserIdGroupPairs().add(pair);
        first.authorizeSecurityGroupIngress(REGION, target.getGroupId(), List.of(perm));

        // A fresh service over the same persistent files = a restart with the same data dir. Note
        // PersistentStorage.load() quarantines a broken deserialization into an EMPTY store, so the
        // assertions below have to touch restored content or they would pass through that failure.
        Ec2Service restarted = newService(dir);

        SecurityGroup restoredGroup =
                restarted.describeSecurityGroups(REGION, List.of(target.getGroupId()), List.of(), Map.of()).getFirst();
        List<UserIdGroupPair> restoredPairs = restoredGroup.getIpPermissions().getFirst().getUserIdGroupPairs();
        assertEquals(1, restoredPairs.size(), "group reference must survive restart");
        assertEquals(source.getGroupId(), restoredPairs.getFirst().getGroupId());
        assertEquals("000000000000", restoredPairs.getFirst().getUserId());
        assertEquals("from-source-sg", restoredPairs.getFirst().getDescription());

        // referencedGroupInfo is a nested object on the flattened rule, so a restart is the first
        // place a broken serialization round trip would show up.
        List<SecurityGroupRule> ingress =
                restarted.describeSecurityGroupRules(REGION, List.of(target.getGroupId()), List.of()).stream()
                        .filter(r -> !r.isEgress())
                        .toList();
        assertEquals(1, ingress.size(), "one rule per source, and only the ingress rule here");
        assertEquals(source.getGroupId(), ingress.getFirst().getReferencedGroupInfo().getGroupId());
        assertEquals("000000000000", ingress.getFirst().getReferencedGroupInfo().getUserId());
        assertEquals("from-source-sg", ingress.getFirst().getDescription());
    }

    /**
     * Regression test for the RouteAlreadyExists/InvalidRoute.NotFound gap Greptile flagged on
     * the DestinationCidrBlock canonicalization fix: a route persisted BEFORE that fix stores its
     * destination in whatever spelling CreateRoute was originally called with (here
     * {@code 100.68.0.18/18} rather than the canonical {@code 100.68.0.0/18}). Without
     * canonicalizing on load, that legacy spelling never matches a newly-canonicalized incoming
     * destination under strict string comparison, so CreateRoute could create a duplicate,
     * ReplaceRoute could wrongly 404, and DeleteRoute could silently no-op.
     *
     * <p>This hand-writes a pre-fix-shaped {@code ec2-route-tables.json} directly (bypassing
     * {@link io.floci.aws.services.ec2.model.Route}'s own setter, which now
     * canonicalizes) to simulate a file written by a pre-canonicalization Floci, then restarts
     * over it and asserts: (a) the reloaded route reads back canonical; (b) CreateRoute with an
     * equivalent-but-differently-spelled destination is detected as a duplicate rather than
     * creating a second route; (c) ReplaceRoute and DeleteRoute using the legacy, non-canonical
     * spelling still find the same route. Reverting the {@code Route.setDestinationCidrBlock}
     * change alone fails this test: (a) reads back {@code 100.68.0.18/18} instead of
     * {@code 100.68.0.0/18}, and (b)/(c) then also fail because CreateRoute/ReplaceRoute/
     * DeleteRoute never see the same string as the stored legacy route.
     */
    @Test
    void legacyNonCanonicalRouteDestinationCanonicalizesOnRestart(@TempDir Path dir) throws IOException {
        String routeTableId = "rtb-legacycidr01";
        String vpcId = "vpc-legacycidr01";
        String gatewayId = "igw-legacycidr01";
        String legacyJson = """
                {
                  "%s::%s": {
                    "routeTableId": "%s",
                    "vpcId": "%s",
                    "ownerId": "000000000000",
                    "region": "%s",
                    "routes": [
                      {
                        "destinationCidrBlock": "100.68.0.18/18",
                        "gatewayId": "%s",
                        "state": "active",
                        "origin": "CreateRoute"
                      }
                    ],
                    "associations": [],
                    "tags": []
                  }
                }
                """.formatted(REGION, routeTableId, routeTableId, vpcId, REGION, gatewayId);
        Files.writeString(dir.resolve("ec2-route-tables.json"), legacyJson);

        Ec2Service restarted = newService(dir);

        // (a) the loaded route's destination reads back canonical.
        RouteTable loaded =
                restarted.describeRouteTables(REGION, List.of(routeTableId), Map.of()).getFirst();
        assertEquals(1, loaded.getRoutes().size());
        assertEquals("100.68.0.0/18", loaded.getRoutes().getFirst().getDestinationCidrBlock(),
                "legacy route destination must be canonicalized on load");

        // (b) CreateRoute with an equivalent-but-differently-spelled destination is a duplicate,
        // not a new route, of the legacy one.
        AwsException duplicate = assertThrows(AwsException.class, () -> restarted.createRoute(
                REGION, routeTableId, "100.68.63.255/18", null, null, "igw-other00000000000", null, null, null));
        assertEquals("RouteAlreadyExists", duplicate.getErrorCode());

        // (c) ReplaceRoute against the legacy route's original, non-canonical spelling finds the
        // same route rather than throwing InvalidRoute.NotFound.
        restarted.replaceRoute(REGION, routeTableId, "100.68.0.18/18", null, null, "igw-replaced0000000", null, null);
        RouteTable afterReplace =
                restarted.describeRouteTables(REGION, List.of(routeTableId), Map.of()).getFirst();
        assertEquals(1, afterReplace.getRoutes().size(), "replace must update the existing route in place");
        assertEquals("igw-replaced0000000", afterReplace.getRoutes().getFirst().getGatewayId());
        assertEquals("100.68.0.0/18", afterReplace.getRoutes().getFirst().getDestinationCidrBlock());

        // (c) DeleteRoute against the same legacy spelling actually removes the route rather than
        // reporting success while leaving it behind.
        restarted.deleteRoute(REGION, routeTableId, "100.68.0.18/18", null, null);
        RouteTable afterDelete =
                restarted.describeRouteTables(REGION, List.of(routeTableId), Map.of()).getFirst();
        assertEquals(0, afterDelete.getRoutes().size(), "delete must actually remove the legacy route");
    }

    /**
     * Regression test for the pre-unified-data schema migration in LaunchTemplate /
     * LaunchTemplateData: a launch template persisted before that PR stored the IAM instance
     * profile as a bare {@code iamInstanceProfileArn} string and instance tags as a flat
     * {@code instanceTags} list, both directly on LaunchTemplate and, separately, on each entry
     * of its {@code versions} map. Without the legacy {@code @JsonSetter}s those two keys are
     * unrecognized by the current model and ignoreUnknown drops them, so a template that used to
     * carry an IAM profile and instance tags would come back from a restart with neither.
     *
     * <p>This writes a hand-built ec2-launch-templates.json in the pre-migration shape directly
     * (rather than producing it by running old code), then loads a fresh Ec2Service over it and
     * asserts the profile ARN and instance tag survive - covering both the versions-map entry
     * (the path DescribeLaunchTemplateVersions and AutoScaling actually read) and the top-level
     * fields (the path ensureLaunchTemplateVersions falls back to for a template with no
     * versions map at all, i.e. one only ever read via {@code getData()} pre-migration).
     */
    @Test
    void legacyIamProfileAndInstanceTagsSurviveRestart(@TempDir Path dir) throws IOException {
        String legacyJson = """
                {
                  "us-east-1::lt-legacy-versioned": {
                    "launchTemplateId": "lt-legacy-versioned",
                    "launchTemplateName": "legacy-versioned",
                    "defaultVersionNumber": "1",
                    "latestVersionNumber": "1",
                    "region": "us-east-1",
                    "iamInstanceProfileArn": "arn:aws:iam::000000000000:instance-profile/legacy-profile",
                    "instanceTags": [ { "key": "Name", "value": "legacy-versioned" } ],
                    "versions": {
                      "1": {
                        "imageId": "ami-legacy",
                        "instanceType": "t3.micro",
                        "iamInstanceProfileArn": "arn:aws:iam::000000000000:instance-profile/legacy-profile",
                        "instanceTags": [ { "key": "Name", "value": "legacy-versioned" } ]
                      }
                    }
                  },
                  "us-east-1::lt-legacy-no-versions": {
                    "launchTemplateId": "lt-legacy-no-versions",
                    "launchTemplateName": "legacy-no-versions",
                    "defaultVersionNumber": "1",
                    "latestVersionNumber": "1",
                    "region": "us-east-1",
                    "imageId": "ami-legacy",
                    "instanceType": "t3.micro",
                    "iamInstanceProfileArn": "arn:aws:iam::000000000000:instance-profile/legacy-profile",
                    "instanceTags": [ { "key": "Name", "value": "legacy-no-versions" } ],
                    "versions": {}
                  }
                }
                """;
        Files.writeString(dir.resolve("ec2-launch-templates.json"), legacyJson);

        Ec2Service restarted = newService(dir);

        LaunchTemplateData versioned = restarted
                .describeLaunchTemplateVersions(REGION, "lt-legacy-versioned", null, List.of())
                .getFirst()
                .getData();
        assertEquals("arn:aws:iam::000000000000:instance-profile/legacy-profile",
                versioned.getIamInstanceProfile().getArn(),
                "IAM instance profile on a legacy versions-map entry must survive restart");
        assertEquals(List.of("legacy-versioned"),
                versioned.getInstanceTags().stream().map(Tag::getValue).toList(),
                "instance tags on a legacy versions-map entry must survive restart");

        LaunchTemplateData noVersions = restarted
                .describeLaunchTemplateVersions(REGION, "lt-legacy-no-versions", null, List.of())
                .getFirst()
                .getData();
        assertEquals("arn:aws:iam::000000000000:instance-profile/legacy-profile",
                noVersions.getIamInstanceProfile().getArn(),
                "IAM instance profile on a legacy template with no versions map must survive restart");
        assertEquals(List.of("legacy-no-versions"),
                noVersions.getInstanceTags().stream().map(Tag::getValue).toList(),
                "instance tags on a legacy template with no versions map must survive restart");
    }

    @Test
    void legacyLaunchTemplateUserDataDecodesOnRead(@TempDir Path dir) throws IOException {
        String encoded = "IyEvYmluL2Jhc2gKZWNobyBoaQo=";
        String legacyJson = """
                {
                  "us-east-1::lt-legacy-user-data": {
                    "launchTemplateId": "lt-legacy-user-data",
                    "launchTemplateName": "legacy-user-data",
                    "defaultVersionNumber": "1",
                    "latestVersionNumber": "1",
                    "region": "us-east-1",
                    "data": { "encodedUserData": "%s" },
                    "versions": {
                      "1": { "encodedUserData": "%s" }
                    }
                  }
                }
                """.formatted(encoded, encoded);
        Files.writeString(dir.resolve("ec2-launch-templates.json"), legacyJson);

        Ec2Service restarted = newService(dir);
        LaunchTemplateData resolved = restarted.resolveLaunchTemplateData(
                REGION, "lt-legacy-user-data", null, "1");
        assertEquals(encoded, resolved.getEncodedUserData());
        assertEquals("#!/bin/bash\necho hi\n", resolved.getUserData());

        LaunchTemplateData described = restarted.describeLaunchTemplateVersions(
                REGION, "lt-legacy-user-data", null, List.of("1")).getFirst().getData();
        assertEquals(encoded, described.getEncodedUserData());
        assertNull(described.getUserData());
        assertNull(restarted.describeLaunchTemplates(REGION, List.of("lt-legacy-user-data"),
                List.of(), Map.of()).getFirst().getData().getUserData());
    }

    @Test
    void keyPairTypeAndCreateTimeSurviveRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        KeyPair created = first.createKeyPair(REGION, "restart-created");
        KeyPair imported = first.importKeyPair(REGION, "restart-imported", ED25519_KEY);

        Ec2Service restarted = newService(dir);
        Map<String, KeyPair> described = new HashMap<>();
        for (KeyPair keyPair : restarted.describeKeyPairs(REGION, List.of(), List.of())) {
            described.put(keyPair.getKeyName(), keyPair);
        }

        assertEquals("rsa", described.get("restart-created").getKeyType());
        assertEquals(created.getCreateTime(), described.get("restart-created").getCreateTime());
        assertEquals("ed25519", described.get("restart-imported").getKeyType());
        assertEquals(imported.getCreateTime(), described.get("restart-imported").getCreateTime());
    }

    /**
     * Key pairs saved before keyType and createTime were recorded still load and are described:
     * with no createTime, which was never known, and with the type read from the stored key, rsa for
     * the created one and ed25519 for the imported one. The imported material is kept exactly as
     * the older ImportKeyPair stored it, comment and newline included.
     */
    @Test
    void keyPairsSavedBeforeTypeAndCreateTimeWereRecordedStillLoad(@TempDir Path dir) throws IOException {
        Ec2KeyMaterial.Generated generated = Ec2KeyMaterial.generateRsa();
        String importedKey = ED25519_KEY + " me@host\n";
        String legacyJson = """
                {
                  "us-east-1::key-0aaaaaaaaaaaaaaaa": {
                    "keyName": "legacy-created",
                    "keyPairId": "key-0aaaaaaaaaaaaaaaa",
                    "keyFingerprint": "%s",
                    "keyMaterial": %s,
                    "publicKey": "%s",
                    "region": "us-east-1",
                    "tags": []
                  },
                  "us-east-1::key-0bbbbbbbbbbbbbbbb": {
                    "keyName": "legacy-imported",
                    "keyPairId": "key-0bbbbbbbbbbbbbbbb",
                    "keyFingerprint": "%s",
                    "publicKey": %s,
                    "region": "us-east-1",
                    "tags": [{"key": "Team", "value": "blue"}]
                  }
                }
                """.formatted(generated.fingerprint(), jsonString(generated.privateKeyPem()),
                generated.openSshPublicKey(), ED25519_FINGERPRINT, jsonString(importedKey));
        Files.writeString(dir.resolve("ec2-key-pairs.json"), legacyJson);

        Ec2Service restarted = newService(dir);
        Map<String, KeyPair> described = new HashMap<>();
        for (KeyPair keyPair : restarted.describeKeyPairs(REGION, List.of(), List.of())) {
            described.put(keyPair.getKeyName(), keyPair);
        }

        assertEquals(2, described.size());
        assertEquals("rsa", Ec2Service.keyTypeOf(described.get("legacy-created")));
        assertEquals("ed25519", Ec2Service.keyTypeOf(described.get("legacy-imported")));
        assertNull(described.get("legacy-created").getCreateTime());
        assertNull(described.get("legacy-imported").getCreateTime());
        assertEquals(importedKey, described.get("legacy-imported").getPublicKey());
        assertEquals(List.of("legacy-imported"), restarted.describeKeyPairs(REGION, List.of(), List.of(),
                Map.of("key-type", List.of("ed25519"), "tag:Team", List.of("blue"))).stream()
                .map(KeyPair::getKeyName).toList());

        String xml = (String) send(queryHandler(restarted), "DescribeKeyPairs").getEntity();
        assertTrue(xml.contains("<keyType>rsa</keyType>"), xml);
        assertTrue(xml.contains("<keyType>ed25519</keyType>"), xml);
        assertFalse(xml.contains("<createTime>"), xml);
    }

    @Test
    void volumeKmsKeyIdSurvivesRestart(@TempDir Path dir) {
        String keyArn = "arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        String created = query(newService(dir), "CreateVolume", "AvailabilityZone", "us-east-1a", "Size", "1",
                "Encrypted", "true", "KmsKeyId", keyArn);
        String volumeId = XmlParser.extractFirst(created, "volumeId", null);

        String described = query(newService(dir), "DescribeVolumes", "VolumeId.1", volumeId);

        assertEquals(List.of("true"), XmlParser.extractAll(described, "encrypted"), described);
        assertEquals(List.of(keyArn), XmlParser.extractAll(described, "kmsKeyId"), described);
    }

    /** The token and the request it came with are stored, so a retry after a restart still matches. */
    @Test
    void volumeClientTokenSurvivesRestart(@TempDir Path dir) {
        String[] request = {"AvailabilityZone", "us-east-1a", "Size", "1", "ClientToken", "restart-token",
                "TagSpecification.1.ResourceType", "volume",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", "pvc-1"};
        String volumeId = XmlParser.extractFirst(query(newService(dir), "CreateVolume", request), "volumeId", null);

        String retried = query(newService(dir), "CreateVolume", request);

        assertEquals(volumeId, XmlParser.extractFirst(retried, "volumeId", null), retried);
        assertEquals(List.of(volumeId), XmlParser.extractAll(query(newService(dir), "DescribeVolumes"), "volumeId"));
    }

    /** As for a volume: the endpoint's token and the request it came with are stored. */
    @Test
    void vpcEndpointClientTokenSurvivesRestart(@TempDir Path dir) {
        Ec2Service first = newService(dir);
        String vpcId = XmlParser.extractFirst(query(first, "CreateVpc", "CidrBlock", "10.0.0.0/16"), "vpcId", null);
        String[] request = {"VpcId", vpcId, "ServiceName", "com.amazonaws.us-east-1.s3",
                "ClientToken", "restart-token", "TagSpecification.1.ResourceType", "vpc-endpoint",
                "TagSpecification.1.Tag.1.Key", "Name", "TagSpecification.1.Tag.1.Value", "s3"};
        String endpointId = XmlParser.extractFirst(query(first, "CreateVpcEndpoint", request), "vpcEndpointId", null);

        String retried = query(newService(dir), "CreateVpcEndpoint", request);

        assertEquals(endpointId, XmlParser.extractFirst(retried, "vpcEndpointId", null), retried);
        assertEquals(List.of(endpointId),
                XmlParser.extractAll(query(newService(dir), "DescribeVpcEndpoints"), "vpcEndpointId"));
    }

    /**
     * A volume store as Floci wrote it before a volume kept its KMS key: an encrypted volume
     * attached to an instance and an unencrypted one. Both load as they were stored, and
     * DescribeVolumes leaves {@code kmsKeyId} out: the key the encrypted one was created with was
     * never recorded, and the region's default may have changed since.
     */
    @Test
    void volumesSavedBeforeTheirKmsKeyWasKeptLoadWithoutOne(@TempDir Path dir) throws IOException {
        String legacyJson = """
                {
                  "us-east-1::vol-0aaaaaaaaaaaaaaaa" : {
                    "volumeId" : "vol-0aaaaaaaaaaaaaaaa",
                    "volumeType" : "gp3",
                    "size" : 20,
                    "state" : "in-use",
                    "availabilityZone" : "us-east-1a",
                    "encrypted" : true,
                    "iops" : 0,
                    "throughput" : 125,
                    "snapshotId" : null,
                    "createTime" : "2026-10-20T01:38:17.105Z",
                    "multiAttachEnabled" : null,
                    "region" : "us-east-1",
                    "tags" : [ {
                      "key" : "Team",
                      "value" : "blue"
                    } ],
                    "attachments" : [ {
                      "instanceId" : "i-0aaaaaaaaaaaaaaaa",
                      "device" : "/dev/sdf",
                      "state" : "attached",
                      "attachTime" : "2026-10-20T01:39:02.411Z",
                      "deleteOnTermination" : false,
                      "volumeId" : "vol-0aaaaaaaaaaaaaaaa"
                    } ]
                  },
                  "us-east-1::vol-0bbbbbbbbbbbbbbbb" : {
                    "volumeId" : "vol-0bbbbbbbbbbbbbbbb",
                    "volumeType" : "gp2",
                    "size" : 8,
                    "state" : "available",
                    "availabilityZone" : "us-east-1b",
                    "encrypted" : false,
                    "iops" : 0,
                    "throughput" : null,
                    "snapshotId" : null,
                    "createTime" : "2026-10-20T01:38:17.112Z",
                    "multiAttachEnabled" : null,
                    "region" : "us-east-1",
                    "tags" : [ ],
                    "attachments" : [ ]
                  }
                }
                """;
        Files.writeString(dir.resolve("ec2-volumes.json"), legacyJson);

        Ec2Service restarted = newService(dir);

        Map<String, Volume> restored = new HashMap<>();
        for (Volume volume : restarted.describeVolumes(REGION, List.of(), Map.of())) {
            restored.put(volume.getVolumeId(), volume);
        }
        assertEquals(2, restored.size());
        Volume encrypted = restored.get("vol-0aaaaaaaaaaaaaaaa");
        assertTrue(encrypted.isEncrypted());
        assertEquals(20, encrypted.getSize());
        assertEquals(125, encrypted.getThroughput());
        assertEquals("i-0aaaaaaaaaaaaaaaa", encrypted.getAttachments().getFirst().getInstanceId());
        assertEquals("blue", encrypted.getTags().getFirst().getValue());
        assertFalse(restored.get("vol-0bbbbbbbbbbbbbbbb").isEncrypted());

        String described = query(restarted, "DescribeVolumes");
        List<String> volumeIds = XmlParser.extractAll(described, "volumeId");
        assertTrue(volumeIds.contains("vol-0aaaaaaaaaaaaaaaa"), described);
        assertTrue(volumeIds.contains("vol-0bbbbbbbbbbbbbbbb"), described);
        assertTrue(XmlParser.extractAll(described, "encrypted").contains("true"), described);
        assertEquals(List.of(), XmlParser.extractAll(described, "kmsKeyId"), described);
    }

    /**
     * Volumes stored before a gp2 volume held its baseline IOPS, and a gp3 one its 3000 IOPS and 125 MiB/s, hold 0:
     * once Floci starts, each holds its type's baseline at its size, as a new one does, and a volume naming its own
     * keeps them.
     */
    @Test
    void volumesStoredWithoutTheirBaselineGetItOnStart(@TempDir Path dir) throws IOException {
        String legacyJson = """
                {
                  "us-east-1::vol-0cccccccccccccccc" : {
                    "volumeId" : "vol-0cccccccccccccccc", "volumeType" : "gp2", "size" : 40,
                    "state" : "available", "availabilityZone" : "us-east-1a", "iops" : 0,
                    "region" : "us-east-1", "tags" : [ ], "attachments" : [ ]
                  },
                  "us-east-1::vol-0dddddddddddddddd" : {
                    "volumeId" : "vol-0dddddddddddddddd", "volumeType" : "gp3", "size" : 8,
                    "state" : "available", "availabilityZone" : "us-east-1a", "iops" : 0,
                    "region" : "us-east-1", "tags" : [ ], "attachments" : [ ]
                  },
                  "us-east-1::vol-0eeeeeeeeeeeeeeee" : {
                    "volumeId" : "vol-0eeeeeeeeeeeeeeee", "volumeType" : "io1", "size" : 8,
                    "state" : "available", "availabilityZone" : "us-east-1a", "iops" : 400,
                    "region" : "us-east-1", "tags" : [ ], "attachments" : [ ]
                  }
                }
                """;
        Files.writeString(dir.resolve("ec2-volumes.json"), legacyJson);

        Ec2Service restarted = newService(dir);
        restarted.restoreMetadataRegistrations();

        Map<String, Volume> restored = new HashMap<>();
        for (Volume volume : restarted.describeVolumes(REGION, List.of(), Map.of())) {
            restored.put(volume.getVolumeId(), volume);
        }
        assertEquals(120, restored.get("vol-0cccccccccccccccc").getIops());
        assertEquals(3000, restored.get("vol-0dddddddddddddddd").getIops());
        assertEquals(125, restored.get("vol-0dddddddddddddddd").getThroughput());
        assertEquals(400, restored.get("vol-0eeeeeeeeeeeeeeee").getIops());
        assertTrue(Files.readString(dir.resolve("ec2-volumes.json")).contains("\"iops\" : 120"));
    }

    private static String query(Ec2Service service, String action, String... params) {
        return ok(queryHandler(service), action, params);
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }

    private BlockDeviceMapping blockDeviceMapping(String snapshotId, int volumeSize) {
        EbsBlockDevice ebs = new EbsBlockDevice();
        ebs.setSnapshotId(snapshotId);
        ebs.setVolumeSize(volumeSize);
        BlockDeviceMapping mapping = new BlockDeviceMapping();
        mapping.setDeviceName("/dev/sda1");
        mapping.setEbs(ebs);
        return mapping;
    }

    private Ec2Service newService(Path dir) {
        return newService(dir, null);
    }

    private Ec2Service newService(Path dir, Ec2ContainerManager containers) {
        return newService(dir, containers,
                load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}));
    }

    private Ec2Service newService(Path dir, Ec2ContainerManager containers, StorageBackend<String, Instance> instances) {
        return newService(dir, containers, instances, mock(Ec2PortForwardManager.class));
    }

    /** Mock mode with a container manager present, for paths that ask it for a reachable address. */
    private Ec2Service newMockModeService(Path dir) {
        return newService(dir, mock(Ec2ContainerManager.class),
                load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {}),
                mock(Ec2PortForwardManager.class), true);
    }

    private Ec2Service newService(Path dir, Ec2ContainerManager containers, StorageBackend<String, Instance> instances,
                                 Ec2PortForwardManager ports) {
        return newService(dir, containers, instances, ports, containers == null);
    }

    private Ec2Service newService(Path dir, Ec2ContainerManager containers, StorageBackend<String, Instance> instances,
                                 Ec2PortForwardManager ports, boolean mockMode) {
        EmulatorConfig config = config(mockMode);
        Ec2ImageCatalog imageCatalog = new Ec2ImageCatalog();
        Ec2Service service = new Ec2Service(config, containers, ports,
                new AmiImageResolver(imageCatalog), imageCatalog,
                new Ec2InstanceTypeCatalog(),
                load(dir, "ec2-vpcs.json", new TypeReference<Map<String, Vpc>>() {}),
                load(dir, "ec2-subnets.json", new TypeReference<Map<String, Subnet>>() {}),
                load(dir, "ec2-security-groups.json", new TypeReference<Map<String, SecurityGroup>>() {}),
                load(dir, "ec2-security-group-rules.json", new TypeReference<Map<String, SecurityGroupRule>>() {}),
                load(dir, "ec2-internet-gateways.json", new TypeReference<Map<String, InternetGateway>>() {}),
                load(dir, "ec2-route-tables.json", new TypeReference<Map<String, RouteTable>>() {}),
                load(dir, "ec2-key-pairs.json", new TypeReference<Map<String, KeyPair>>() {}),
                load(dir, "ec2-addresses.json", new TypeReference<Map<String, Address>>() {}),
                instances,
                load(dir, "ec2-volumes.json", new TypeReference<Map<String, Volume>>() {}),
                load(dir, "ec2-registered-images.json", new TypeReference<Map<String, Image>>() {}),
                load(dir, "ec2-snapshots.json", new TypeReference<Map<String, Snapshot>>() {}),
                load(dir, "ec2-launch-templates.json", new TypeReference<Map<String, LaunchTemplate>>() {}),
                load(dir, "ec2-vpc-endpoints.json", new TypeReference<Map<String, VpcEndpoint>>() {}),
                load(dir, "ec2-nat-gateways.json", new TypeReference<Map<String, NatGateway>>() {}),
                load(dir, "ec2-spot-instance-requests.json", new TypeReference<Map<String, SpotInstanceRequest>>() {}),
                load(dir, "ec2-network-acls.json", new TypeReference<Map<String, NetworkAcl>>() {}),
                load(dir, "ec2-managed-prefix-lists.json", new TypeReference<Map<String, ManagedPrefixList>>() {}),
                load(dir, "ec2-tags.json", new TypeReference<Map<String, List<Tag>>>() {}),
                load(dir, "ec2-dhcp-options.json", new TypeReference<Map<String, DhcpOptions>>() {}));
        service.deletedTransitGateways = load(dir, "ec2-deleted-transit-gateways.json",
                new TypeReference<Map<String, TransitGateway>>() {});
        return service;
    }

    private EmulatorConfig config(boolean mockMode) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.Ec2ServiceConfig ec2 = mock(EmulatorConfig.Ec2ServiceConfig.class);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(mock(EmulatorConfig.IamServiceConfig.class));
        when(services.ec2()).thenReturn(ec2);
        when(ec2.mock()).thenReturn(mockMode);
        when(ec2.mockPublicAddresses()).thenReturn(EmulatorConfig.Ec2ServiceConfig.MockPublicAddresses.NONE);
        return config;
    }

    private <V> StorageBackend<String, V> load(Path dir, String file, TypeReference<Map<String, V>> type) {
        PersistentStorage<String, V> backend = new PersistentStorage<>(dir.resolve(file), type);
        backend.load();
        return backend;
    }

    @Test
    void capturedGuestKeepsItsPersistedRuntimeAfterTheSharedSourceIsUnavailable(@TempDir Path dir) {
        Instance instance = new Instance();
        instance.setInstanceId("i-persisted-shared-guest");
        instance.setImageId("ami-unavailable-shared-source");
        instance.setLaunchableImageId("ami-admitted-arm-ancestor");
        instance.setArchitecture("arm64");
        instance.setRootDeviceName("/dev/xvda");
        instance.setRegion(REGION);
        instance.setOwnerId("000000000000");
        instance.setState(InstanceState.running());
        load(dir, "ec2-instances.json", new TypeReference<Map<String, Instance>>() {})
                .put(REGION + "::" + instance.getInstanceId(), instance);

        Ec2Service restarted = newService(dir);
        Image captured = restarted.createImage(REGION, instance.getInstanceId(), "after-restart", null, true);

        assertEquals("ami-admitted-arm-ancestor", captured.getSourceImageId());
        assertEquals("arm64", captured.getArchitecture());
        assertEquals("/dev/xvda", captured.getRootDeviceName());
        assertEquals(instance.getImageId(), captured.getCreationSourceImageId());
    }
}
