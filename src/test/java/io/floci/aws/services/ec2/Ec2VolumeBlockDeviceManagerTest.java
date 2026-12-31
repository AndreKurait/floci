package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesCmd;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.Info;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.CachedImageStubs;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExecStubs;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.Snapshot;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.aws.services.ec2.portforward.Ec2PortForwardManager;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.FlociLabels;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Covers how the volume manager drives its helper container without a Docker daemon: the command
 * it runs there, and that a Docker failure while running it is reported rather than thrown.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2VolumeBlockDeviceManagerTest {

    private static final String HELPER_ID = "helper-container-id";
    private static final String CREATED_HELPER_ID = "created-helper-container-id";
    private static final String HELPER_IMAGE = "alpine:3.21";

    private DockerClient dockerClient;
    private InspectContainerResponse helper;
    private ContainerBuilder containerBuilder;
    private ContainerLifecycleManager lifecycleManager;
    private ContainerDetector containerDetector;
    private Ec2VolumeBlockDeviceManager manager;
    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(true);
        when(config.services().ec2().mock()).thenReturn(false);

        dockerClient = mock(DockerClient.class, RETURNS_DEEP_STUBS);
        helper = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(helper.getState().getRunning()).thenReturn(true);
        when(helper.getId()).thenReturn(HELPER_ID);
        when(helper.getHostConfig().getNetworkMode()).thenReturn("none");
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenReturn(helper);

        containerBuilder = mock(ContainerBuilder.class);
        lifecycleManager = mock(ContainerLifecycleManager.class);
        containerDetector = mock(ContainerDetector.class);
        manager = new Ec2VolumeBlockDeviceManager(dockerClient, containerBuilder,
                lifecycleManager, containerDetector, config);
    }

    @ParameterizedTest
    @ValueSource(strings = {"detach-failure", "still-bound", "released"})
    void deletionPreservesBackingFileUntilAllLoopsAreReleased(String outcome, @TempDir Path directory)
            throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        assertTrue(manager.deleteVolume("vol-delete"));
        Path rawFile = Files.createFile(directory.resolve("volume.raw"));
        String detachAction = switch (outcome) {
            case "detach-failure" -> "return 1";
            case "still-bound" -> ":";
            default -> "bound=0";
        };
        String fakeCommands = "bound=1\n"
                + "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) [ \"$bound\" = 0 ] || echo \"/dev/loop3: 0 $2\";;\n"
                + "    -d) " + detachAction + ";;\n"
                + "    *) return 1;;\n"
                + "  esac\n"
                + "}\n";
        int exitCode = HelperShellFixture.run(new String[]{"sh", "-c",
                fakeCommands + commands.getFirst().get(2), "delete", rawFile.toString()}, directory, Map.of());

        if ("released".equals(outcome)) {
            assertEquals(0, exitCode, HelperShellFixture.output(directory));
            assertFalse(Files.exists(rawFile));
        } else {
            assertEquals(1, exitCode, HelperShellFixture.output(directory));
            assertTrue(Files.exists(rawFile), "Failed cleanup must retain the backing file for retry");
        }
    }

    @Test
    void deletionFailureIsReportedAndCanBeRetried() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(1L, 0L), "", "busy loop");

        assertFalse(manager.deleteVolume("vol-delete"));
        assertTrue(manager.deleteVolume("vol-delete"));
        assertEquals(2, commands.size());
        assertEquals(commands.getFirst(), commands.getLast());
    }

    @Test
    void managedAttachVerifiesRetainedMountInsteadOfCreatingARawDevice() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        recoveredGuest(volume, instance, true, "/dev/loop7");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        assertEquals(Optional.of("/dev/sdf"), manager.attachVolume(volume, instance, "sdf"));

        assertEquals(1, commands.size());
        assertFalse(commands.getFirst().get(2).contains("truncate"));
        verify(dockerClient, never()).execCreateCmd("guest");
        verify(dockerClient, never()).createVolumeCmd();
    }

    @ParameterizedTest
    @ValueSource(strings = {"read-only mount", "block devices disabled", "stopped raw guest", "retained raw binding"})
    void managedAttachRefusesBeforeAnyHelperCommand(String refusal) {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        switch (refusal) {
            case "read-only mount" -> recoveredGuest(volume, instance, false, "/dev/loop7");
            case "block devices disabled" -> when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
            default -> {
                InspectContainerResponse guest = recoveredGuest(volume, instance, true, "/dev/loop7");
                when(guest.getHostConfig().getPrivileged()).thenReturn(true);
                when(lifecycleManager.isContainerRunning("guest")).thenReturn(refusal.equals("retained raw binding"));
            }
        }

        assertThrows(AwsException.class, () -> manager.attachVolume(volume, instance, "sdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void managedDetachPreservesTheBackingFileAfterReleasingTheBinding() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(binding);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        manager.detachVolume(volume, instance, "sdf");

        assertEquals(2, commands.size());
        assertTrue(commands.getLast().get(2).contains("losetup -d"));
        assertFalse(commands.getLast().get(2).contains("rm -f"));
        verify(dockerClient).removeVolumeCmd(anyString());
    }

    @Test
    void managedDetachRefusesMissingOwnerBeforeAnyStorageMutation() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);

        assertThrows(AwsException.class, () -> manager.detachVolume(volume, null, "sdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    @Test
    void managedRawDetachKeepsTheLoopWhenGuestDeviceVerificationFails() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectContainerResponse guest = recoveredGuest(volume, instance, true, "/dev/loop7");
        when(guest.getHostConfig().getPrivileged()).thenReturn(true);
        when(lifecycleManager.isContainerRunning("guest")).thenReturn(true);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenThrow(new NotFoundException("no mount"));
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "/dev/loop7", "");
        List<List<String>> guestCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, "guest", 1, "", "guest filesystem is still mounted");

        AwsException failure = assertThrows(AwsException.class,
                () -> manager.detachVolume(volume, instance, "sdf"));

        assertTrue(failure.getMessage().contains("guest filesystem is still mounted"));
        assertEquals(1, helperCommands.size());
        assertEquals(1, guestCommands.size());
        assertTrue(guestCommands.getFirst().get(2).contains("/proc/self/mountinfo"));
        assertFalse(helperCommands.getFirst().get(2).contains("losetup -d"));
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    @Test
    void recoveredManagedMountVerifiesTheExistingGuestBindingWithoutRecreation() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        recoveredGuest(volume, instance, true, "/dev/loop7");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        manager.verifyInstanceMount(volume, instance, "sdf");

        assertEquals(1, commands.size());
        assertEquals("/dev/loop7", commands.getFirst().get(6));
        assertFalse(commands.getFirst().get(2).contains("mkfs"));
        verify(dockerClient, never()).createVolumeCmd();
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"read-only binding", "retargeted loop", "missing guest mount", "retained raw mount"})
    void recoveredMountRefusesBeforeAnyHelperCommandOrStorageChange(String refusal) {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectContainerResponse guest = recoveredGuest(volume, instance, !refusal.equals("read-only binding"),
                refusal.equals("retargeted loop") ? "/dev/loop8" : "/dev/loop7");
        if (refusal.equals("missing guest mount")) {
            when(guest.getMounts()).thenReturn(List.of());
        } else if (refusal.equals("retained raw mount")) {
            when(guest.getHostConfig().getPrivileged()).thenReturn(true);
        }

        assertThrows(AwsException.class, () -> manager.verifyInstanceMount(volume, instance, "sdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).createVolumeCmd();
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    @Test
    void recoveredRawMountRequiresTheExistingFilesystemAndLoopWithoutFormatting() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectContainerResponse guest = recoveredGuest(volume, instance, true, "/dev/loop7");
        when(guest.getHostConfig().getPrivileged()).thenReturn(true);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenThrow(new NotFoundException("no mount"));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "/dev/loop7", "");

        manager.verifyInstanceMount(volume, instance, "sdf");

        assertEquals(1, commands.size());
        String script = commands.getFirst().get(2);
        assertTrue(script.contains("retained filesystem changed"));
        assertTrue(script.contains("retained loop is missing"));
        assertFalse(script.contains("mkfs"));
        assertFalse(script.contains("truncate"));
        verify(dockerClient, never()).createVolumeCmd();
    }

    @Test
    void recoveredMountReportsFailedBackingVerificationWithoutReplacingStorage() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        recoveredGuest(volume, instance, true, "/dev/loop7");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 1, "", "backing file changed");

        AwsException failure = assertThrows(AwsException.class,
                () -> manager.verifyInstanceMount(volume, instance, "sdf"));

        assertEquals("InternalError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("backing file changed"));
        assertEquals(1, commands.size());
        verify(dockerClient, never()).createVolumeCmd();
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    private InspectContainerResponse recoveredGuest(Volume volume, Instance instance, boolean writable,
                                                    String loop) {
        instance.setDockerContainerId("guest");
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(binding);
        InspectContainerResponse guest = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(guest.getHostConfig().getPrivileged()).thenReturn(false);
        when(guest.getHostConfig().getDevices()).thenReturn(new Device[]{new Device("rwm", "/dev/sdf", loop)});
        InspectContainerResponse.Mount mount = mock(InspectContainerResponse.Mount.class);
        String name = ContainerStorageHelper.resourceName(config, "ec2", null, volume.getVolumeId());
        when(mount.getName()).thenReturn(name);
        when(mount.getRW()).thenReturn(writable);
        // Docker and EC2 both expose a Volume type.
        when(mount.getDestination()).thenReturn(new com.github.dockerjava.api.model.Volume("/data"));
        when(guest.getMounts()).thenReturn(List.of(mount));
        InspectContainerCmd inspectGuest = mock(InspectContainerCmd.class);
        when(inspectGuest.exec()).thenReturn(guest);
        when(dockerClient.inspectContainerCmd("guest")).thenReturn(inspectGuest);
        return guest;
    }

    @Test
    void managedPreparationRejectsConflictingDockerOwnershipBeforeTouchingTheBackingFile() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse foreign = mock(InspectVolumeResponse.class);
        when(foreign.getDriver()).thenReturn("local");
        when(foreign.getLabels()).thenReturn(Map.of("io.floci.account", "999999999999"));
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(foreign);

        AwsException failure = assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance,
                new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4")));

        assertEquals("InternalError", failure.getErrorCode());
        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).createVolumeCmd();
    }

    @Test
    void managedPreparationRejectsUnsupportedAttachmentsWithoutDockerMutation() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        Ec2ImageCatalog.VolumeMount mount = new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4");
        volume.setSnapshotId("snap-abc");
        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance, mount));
        volume.setSnapshotId(null);
        volume.setMultiAttachEnabled(true);
        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance, mount));
        volume.setMultiAttachEnabled(false);
        volume.setRegion("eu-west-1");
        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance, mount));
        volume.setRegion(instance.getRegion());
        instance.setRootVolumeId(volume.getVolumeId());
        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance, mount));
        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).createVolumeCmd();
    }

    @Test
    void changedDriverOptionsRefuseBeforeFilesystemPreparation() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse existing = mock(InspectVolumeResponse.class);
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(ContainerStorageHelper.resourceIdentityLabels("ec2", volume.getVolumeId(),
                instance.getOwnerId(), instance.getRegion()));
        when(existing.getDriver()).thenReturn("local");
        when(existing.getLabels()).thenReturn(labels);
        when(existing.getOptions()).thenReturn(Map.of("type", "ext4", "device", "/dev/loop7", "o", "ro"));
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(existing);

        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance,
                new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4")));

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(dockerClient, never()).createVolumeCmd();
    }

    @Test
    void managedVolumeCannotDegradeToMetadataWhenSupportIsDisabled() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance,
                new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4")));
        assertThrows(AwsException.class, () -> manager.deleteManagedVolume(volume, instance.getOwnerId()));
        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void managedPreparationCreatesAndVerifiesAnOwnedBinding() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec())
                .thenThrow(new NotFoundException("not yet created")).thenReturn(binding);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "/dev/loop7", "");

        Ec2VolumeBlockDeviceManager.PreparedMount mount = manager.prepareMount(volume, instance,
                new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"));
        manager.verifyMount(volume, instance, mount);

        assertEquals("vol-abc", mount.volumeId());
        assertEquals("/dev/loop7", mount.loopDevice());
        assertEquals("/data", mount.target());
        assertEquals(2, commands.size());
        assertEquals("/volumes/vol-abc.raw", commands.getFirst().get(4));
        assertEquals("", commands.getFirst().get(6));
        assertEquals("/dev/loop7", commands.getLast().get(6));
        verify(dockerClient).createVolumeCmd();
    }

    /** The guest's tools may be years older than the helper's, and refuse a file system with a feature they do not know. */
    @Test
    void aManagedVolumeIsFormattedWithoutTheFeaturesThatOlderGuestsRefuse() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec())
                .thenThrow(new NotFoundException("not yet created")).thenReturn(binding);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "/dev/loop7", "");

        manager.prepareMount(volume, instance, new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"));

        assertTrue(commands.getFirst().get(2).contains(
                "mkfs.ext4 -q -F -O ^metadata_csum,^metadata_csum_seed,^orphan_file \"$raw\""));
    }

    /** The ninth volume of a host with eight loop devices: the host makes the ninth device after the helper's start. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aLoopDeviceWithoutANodeInTheHelperGetsOne(boolean mounted, @TempDir Path directory) throws Exception {
        List<List<String>> commands;
        if (mounted) {
            Instance instance = managedInstance();
            Volume volume = managedVolume(instance);
            InspectVolumeResponse binding = managedBinding(volume, instance);
            when(dockerClient.inspectVolumeCmd(anyString()).exec())
                    .thenThrow(new NotFoundException("not yet created")).thenReturn(binding);
            commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "/dev/loop7", "");
            manager.prepareMount(volume, instance, new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"));
        } else {
            commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "1 /dev/loop3 0", "");
            ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
            manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        }
        String volumes = Files.createDirectories(directory.resolve("volumes")) + "/";
        Path bin = Files.createDirectories(directory.resolve("bin"));
        Path calls = Files.createFile(directory.resolve("calls"));
        HelperShellFixture.writeTool(bin, "losetup", """
                case "$1" in
                    -f) echo "/dev/loop1048575 (lost)" ;;
                    -ln) stat -c %i "$VOLUMES"*.raw ;;
                    -j) [ ! -s "$CALLS" ] || echo "/dev/loop1048575: []: ($2)" ;;
                    -*) exit 1 ;;
                    *) echo "losetup $1" >> "$CALLS" ;;
                esac
                """);
        HelperShellFixture.writeTool(bin, "mknod", "echo \"mknod $*\" >> \"$CALLS\"\n");
        HelperShellFixture.writeTool(bin, "blkid", "[ -s \"$CALLS\" ] && echo ext4 || exit 2\n");
        HelperShellFixture.writeTool(bin, "mkfs.ext4", ":\n");
        List<String> command = commands.getFirst().stream().map(word -> word.replace("/volumes/", volumes)).toList();

        assertEquals(0, HelperShellFixture.run(command.toArray(String[]::new), directory, Map.of("CALLS", calls.toString(),
                "VOLUMES", volumes, "PATH", bin + ":" + System.getenv("PATH"))), HelperShellFixture.output(directory));

        assertEquals(List.of("mknod /dev/loop1048575 b 7 1048575", "losetup /dev/loop1048575"),
                Files.readAllLines(calls));
        assertEquals(mounted ? "/dev/loop1048575" : "1 /dev/loop1048575 0",
                HelperShellFixture.output(directory).trim());
    }

    @Test
    void retainedManagedBindingIsVerifiedWithoutCreatingAnotherVolume() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(binding);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "/dev/loop7", "");

        Ec2VolumeBlockDeviceManager.PreparedMount mount = manager.prepareMount(volume, instance,
                new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4"));
        manager.verifyMount(volume, instance, mount);

        assertEquals(2, commands.size());
        assertEquals("/dev/loop7", commands.getFirst().get(6));
        verify(dockerClient, never()).createVolumeCmd();
        assertThrows(AwsException.class, () -> manager.verifyMount(volume, instance,
                new Ec2VolumeBlockDeviceManager.PreparedMount(
                        "vol-other", "sdf", "/dev/loop7", mount.dockerVolume(), "/data")));
        assertEquals(2, commands.size(), "A different identity must fail before another helper command");
    }

    @Test
    void managedReleaseStopsBeforeDetachingStorageWhenDockerRefusesRemoval() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(binding);
        when(dockerClient.removeVolumeCmd(anyString()).exec())
                .thenThrow(new IllegalStateException("volume is in use"));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        assertThrows(AwsException.class, () -> manager.deleteManagedVolume(volume, instance.getOwnerId()));
        assertEquals(1, commands.size(), "Only verification may run while Docker retains the mount");
        assertFalse(commands.getFirst().get(2).contains("losetup -d"));
    }

    @Test
    void managedReleaseVerifiesBeforeRemovingBindingAndBackingFile() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(binding);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        manager.deleteManagedVolume(volume, instance.getOwnerId());

        assertEquals(2, commands.size());
        assertFalse(commands.getFirst().get(2).contains("rm -f"));
        assertTrue(commands.getLast().get(2).contains("rm -f \"$raw\""));
        verify(dockerClient).removeVolumeCmd(anyString());
    }

    @Test
    void managedFilesystemRoundTripsAndLegacyVolumesRemainUnmanaged() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        Volume volume = mapper.readValue("{\"volumeId\":\"vol-legacy\"}", Volume.class);
        assertNull(volume.getManagedFilesystem());
        volume.setManagedFilesystem("ext4");
        Volume restored = mapper.readValue(mapper.writeValueAsString(volume), Volume.class);
        assertEquals("ext4", restored.getManagedFilesystem());
        assertThrows(IllegalArgumentException.class, () -> restored.setManagedFilesystem("xfs"));
        assertEquals("ext4", restored.getManagedFilesystem());
        restored.setManagedFilesystem(null);
        assertNull(mapper.readValue(mapper.writeValueAsString(restored), Volume.class)
                .getManagedFilesystem());
    }

    private InspectVolumeResponse managedBinding(Volume volume, Instance instance) {
        InspectVolumeResponse binding = mock(InspectVolumeResponse.class);
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(ContainerStorageHelper.resourceIdentityLabels(
                "ec2", volume.getVolumeId(), instance.getOwnerId(), instance.getRegion()));
        when(binding.getDriver()).thenReturn("local");
        when(binding.getLabels()).thenReturn(labels);
        when(binding.getOptions()).thenReturn(Map.of("type", "ext4", "device", "/dev/loop7", "o", "rw"));
        return binding;
    }

    private static Instance managedInstance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-abc");
        instance.setOwnerId("123456789012");
        instance.setRegion("us-east-1");
        return instance;
    }

    private static Volume managedVolume(Instance instance) {
        Volume volume = new Volume();
        volume.setVolumeId("vol-abc");
        volume.setRegion(instance.getRegion());
        volume.setSize(1);
        volume.setManagedFilesystem("ext4");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setInstanceId(instance.getInstanceId());
        attachment.setVolumeId(volume.getVolumeId());
        attachment.setDevice("/dev/sdf");
        attachment.setState("attached");
        volume.getAttachments().add(attachment);
        return volume;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rawAttachSkipsUnprivilegedOrDisappearedGuests(boolean disappeared) {
        Instance instance = runningInstance();
        unavailableGuest(disappeared);
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "1 /dev/loop3", "");
        List<List<String>> guestCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));

        assertTrue(helperCommands.isEmpty());
        assertTrue(guestCommands.isEmpty());
        verify(containerBuilder, never()).newContainer(anyString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rawDetachSkipsUnavailableGuestButReleasesHelperLoops(boolean disappeared) {
        Instance instance = runningInstance();
        unavailableGuest(disappeared);
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        List<List<String>> guestCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        manager.detachVolume(volume(), instance, "/dev/xvdf");

        assertTrue(guestCommands.isEmpty());
        assertEquals(1, helperCommands.size());
        assertTrue(helperCommands.getFirst().get(2).contains("losetup -d"));
        assertFalse(helperCommands.getFirst().get(2).contains("rm -f"));
    }

    /** The guest container is gone, or runs unprivileged so it cannot take a raw device. */
    private void unavailableGuest(boolean disappeared) {
        if (disappeared) {
            when(dockerClient.inspectContainerCmd("guest").exec()).thenThrow(new NotFoundException("gone"));
        } else {
            when(dockerClient.inspectContainerCmd("guest").exec().getHostConfig().getPrivileged()).thenReturn(false);
        }
    }

    @Test
    void rawGuestInspectionFailureDoesNotBecomeMetadataOnlySuccess() {
        Instance instance = runningInstance();
        IllegalStateException unavailable = new IllegalStateException("Docker inspection unavailable");
        when(dockerClient.inspectContainerCmd("guest").exec()).thenThrow(unavailable);

        assertSame(unavailable, assertThrows(IllegalStateException.class,
                () -> manager.attachVolume(volume(), instance, "/dev/xvdf")));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void attachVolumeCreatesTheDeviceBeforeReportingSuccess() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        List<List<String>> targetCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "xvdf"));
        assertEquals(1, helperCommands.size());
        assertEquals(1, targetCommands.size());
        assertTrue(targetCommands.getFirst().get(2).endsWith("[ -b \"$dev\" ]"));
        assertEquals("/dev/xvdf", targetCommands.getFirst().get(4));
    }

    @Test
    void loopAllocationFailureReturnsAnAwsErrorWithoutReleasingUnownedLoops() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(1L, 0L), "", "permission denied");

        AwsException error = assertThrows(AwsException.class,
                () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        assertEquals("InternalError", error.getErrorCode());
        assertEquals(500, error.getHttpStatus());
        assertFalse(error.getMessage().contains("permission denied"));
        assertEquals(1, commands.size());
        verify(dockerClient, never()).execCreateCmd("guest");
    }

    @Test
    void guestDeviceFailureCleansUpAndAllowsRetry() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        List<List<String>> targetCommands = ContainerExecStubs.completeEveryExec(dockerClient, "guest",
                List.of(1L, 0L, 0L), "", "");
        Instance instance = runningInstance();

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), instance, "/dev/xvdf"));
        assertEquals(List.of("rm", "-f", "/dev/xvdf"), targetCommands.getLast());
        assertEquals(List.of("losetup", "-d", "/dev/loop3"), helperCommands.getLast());
        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), instance, "/dev/xvdf"));
    }

    @Test
    void failedRestoreDoesNotReleaseTheReusedLoopAndCanBeRetried() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "0 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", List.of(1L, 0L, 0L), "", "");
        Volume volume = volume();
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volume.getVolumeId());
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");
        volume.setState("in-use");
        volume.getAttachments().add(attachment);
        Instance instance = runningInstance();

        assertDoesNotThrow(() -> manager.restoreInstanceVolumeDevices(instance, List.of(attachment),
                id -> Optional.of(volume)));

        assertEquals(1, helperCommands.size(), "restoration must not detach a pre-existing loop");
        assertEquals("in-use", volume.getState());
        assertEquals("attached", attachment.getState());
        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume, instance, "/dev/xvdf"));
        assertEquals(2, helperCommands.size());
    }

    /**
     * The helper says whether it bound a new loop or reused one, and whether the reused one is marked to be
     * released at its last close, which it reads from the loop's sysfs autoclear file; a file it cannot read counts
     * as not marked.
     */
    @ParameterizedTest
    @CsvSource({
            "true, 1, /dev/loop3, 0 /dev/loop3 1",
            "true, 0, /dev/loop3, 0 /dev/loop3 0",
            "true, missing, /dev/loop3, 0 /dev/loop3 0",
            "false, 1, /dev/loop3, 1 /dev/loop3 0",
            "false, missing, /dev/loop3, 1 /dev/loop3 0",
            "false, missing, /dev/loop3 (lost), 1 /dev/loop3 0",
    })
    void helperReportsWhetherItAllocatedOrReusedTheLoopAndItsAutoclearMark(boolean reused, String autoclear,
                                                                          String freeDevice, String expected,
                                                                          @TempDir Path directory)
            throws Exception {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        String script = helperCommands.getFirst().get(2);
        String fakeCommands = "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) " + (reused ? "echo \"/dev/loop3: 0 $2\"" : ":") + ";;\n"
                + "    -f) echo \"$FREE_DEVICE\";;\n"
                + "    /dev/loop3) :;;\n"
                + "    *) echo \"unexpected losetup argument: $1\" >&2; return 1;;\n"
                + "  esac\n"
                + "}\n"
                + "mknod() { :; }\n"
                + "cat() {\n"
                + "  [ \"$1\" = /sys/block/loop3/loop/autoclear ] || { command cat \"$@\"; return; }\n"
                + ("missing".equals(autoclear)
                        ? "  echo \"cat: can't open '$1': No such file or directory\" >&2; return 1\n"
                        : "  echo " + autoclear + "\n")
                + "}\n";
        Path rawFile = Files.createFile(directory.resolve("volume.raw"));
        int exitCode = HelperShellFixture.run(
                new String[]{"sh", "-c", fakeCommands + script, "helper", rawFile.toString(), "1"},
                directory, Map.of("FREE_DEVICE", freeDevice));
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        assertEquals(expected, output);
    }

    /**
     * A restore that reuses a loop marked to be released at its last close (by an earlier release's shutdown, or a
     * detach while the volume was mounted) warns once, naming the loop, the volume and the instance, and still
     * restores the device without detaching the loop.
     */
    @Test
    void restoreWarnsOnceWhenTheReusedLoopIsMarkedToBeReleased() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                0, "0 /dev/loop3 1", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        List<String> warnings = restoreWarnings();

        String warning = "The reused loop device /dev/loop3 of volume vol-1 on instance i-1 is marked to be released"
                + " when it is last closed, so the volume loses its device at the instance's next unmount. An earlier"
                + " Floci's shutdown, or a detach while the volume was mounted, marks it this way. Stop the instance,"
                + " or the EKS cluster it belongs to, and restart Floci so the volume gets a new loop device.";
        assertEquals(List.of(warning), warnings);
        assertEquals(1, helperCommands.size(), "the restore must not detach the loop");
    }

    @Test
    void restoreOfAnUnmarkedLoopDoesNotWarn() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "0 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");

        assertEquals(List.of(), restoreWarnings());
    }

    private List<String> restoreWarnings() {
        Volume volume = volume();
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(volume.getVolumeId());
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");
        Instance instance = runningInstance();
        return LogCapture.warnings(LogCapture.captureFromThisThread(Ec2VolumeBlockDeviceManager.class,
                () -> manager.restoreInstanceVolumeDevices(instance, List.of(attachment), id -> Optional.of(volume))));
    }

    @Test
    void cleanupFailureStillReportsTheOriginalAttachmentError() {
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(0L, 1L), "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 1, "", "permission denied");

        AwsException error = assertThrows(AwsException.class,
                () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        assertEquals("InternalError", error.getErrorCode());
        assertEquals(2, helperCommands.size());
        assertEquals(List.of("losetup", "-d", "/dev/loop3"), helperCommands.getLast());
    }

    @Test
    void mockModeRetainsMetadataOnlyTracking() {
        when(config.services().ec2().mock()).thenReturn(true);

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void unexpectedLoopOutputFailsWithoutCreatingAGuestDevice() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "not a loop device", "");

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd("guest");
    }

    @Test
    void dockerExecExceptionFailsAttachment() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
    }

    @Test
    void unavailableHelperFailsAttachment() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new IllegalStateException("unavailable"));

        assertThrows(AwsException.class, () -> manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
    }

    @Test
    void disabledBlockDevicesRetainMetadataOnlyTracking() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void unavailableDockerRetainsMetadataOnlyTracking() {
        when(dockerClient.pingCmd().exec()).thenThrow(new IllegalStateException("unavailable"));

        assertEquals(Optional.empty(), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void stoppedInstanceDefersDeviceCreationEvenWhenContainerIsStillRunning() {
        Instance instance = runningInstance();
        instance.setState(InstanceState.stopped());

        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void missingOrStoppedContainerRetainsMetadataOnlyTracking() {
        Instance instance = runningInstance();
        when(lifecycleManager.isContainerRunning("guest")).thenReturn(false);
        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        instance.setDockerContainerId(null);
        assertEquals(Optional.empty(), manager.attachVolume(volume(), instance, "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void restorationLogsAttachmentFailureAndKeepsExistingRecords() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "permission denied");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId("vol-1");
        attachment.setDevice("/dev/xvdf");
        attachment.setState("attached");

        assertDoesNotThrow(() -> manager.restoreInstanceVolumeDevices(runningInstance(), List.of(attachment),
                id -> Optional.of(volume())));
        assertEquals("attached", attachment.getState());
    }

    /**
     * Inside a container the host persistent path names a directory on the Docker host, which
     * Floci can neither see nor create. Creating it from here used to fail, so no helper started
     * and every attachment reported the helper unavailable; the daemon creates the bind source.
     */
    @Test
    void helperInsideAContainerLeavesCreatingTheHostBindDirectoryToDocker(@TempDir Path directory) {
        Path hostPersistentPath = directory.resolve("floci-data");
        when(containerDetector.isRunningInContainer()).thenReturn(true);
        ContainerBuilder.Builder helperBuilder = helperToBeCreatedOn(hostPersistentPath);

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        assertFalse(Files.exists(hostPersistentPath), "Floci must not create the Docker host's directory itself");
        verify(helperBuilder).withBind(hostPersistentPath.resolve("ec2").resolve("volumes").toString(), "/volumes");
    }

    @Test
    void helperOnTheHostCreatesTheBindDirectoryBeforeBindingIt(@TempDir Path directory) {
        when(containerDetector.isRunningInContainer()).thenReturn(false);
        ContainerBuilder.Builder helperBuilder = helperToBeCreatedOn(directory);

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));
        assertTrue(Files.isDirectory(directory.resolve("ec2").resolve("volumes")));
        verify(helperBuilder).withBind(directory.resolve("ec2").resolve("volumes").toString(), "/volumes");
    }

    /**
     * Stubs bind-mode storage under {@code hostPersistentPath} with no helper container yet, so the
     * next operation creates the helper through the returned builder and its commands succeed.
     */
    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath) {
        return helperToBeCreatedOn(hostPersistentPath, HELPER_IMAGE);
    }

    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath, String image) {
        return helperToBeCreatedOn(hostPersistentPath, image, null);
    }

    /** As above, with {@code found} as the helper container found first, if not null. */
    private ContainerBuilder.Builder helperToBeCreatedOn(Path hostPersistentPath, String image,
                                                        InspectContainerResponse found) {
        when(config.storage().hostPersistentPath()).thenReturn(hostPersistentPath.toString());
        when(config.services().ec2().volumeHelperImage()).thenReturn(image);
        if (found != null) {
            when(dockerClient.inspectContainerCmd(anyString()).exec()).thenReturn(found);
        } else {
            when(dockerClient.inspectContainerCmd(anyString()).exec())
                    .thenThrow(new NotFoundException("no such container"));
        }
        ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class, RETURNS_SELF);
        ContainerSpec spec = new ContainerSpec(image);
        when(containerBuilder.newContainer(image)).thenReturn(builder);
        when(builder.build()).thenReturn(spec);
        when(lifecycleManager.createAndStart(spec))
                .thenReturn(new ContainerLifecycleManager.ContainerInfo(CREATED_HELPER_ID, Map.of()));
        ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        return builder;
    }

    @Test
    void createsVolumeHelperWithoutANetwork(@TempDir Path directory) {
        ContainerBuilder.Builder builder = helperToBeCreatedOn(directory);

        manager.prepareHelper();

        verify(builder).withNetworkMode("none");
        verify(builder).withIdleProcess();
    }

    /**
     * A killed Floci leaves its loop devices bound, and removing its storage deletes their files. Only a device whose
     * deleted file has a volume's name is Floci's to release, wherever the storage was mounted. Another Floci may
     * bind a device to a volume of its own before this one has it open, as with loop7 here.
     */
    @Test
    void aNewHelperReleasesOnlyTheLoopDevicesOfDeletedVolumes(@TempDir Path directory) throws Exception {
        helperToBeCreatedOn(directory, HELPER_IMAGE);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "", "");

        manager.prepareHelper();
        manager.prepareHelper();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/sys/block", "/dev"), command.subList(3, command.size()));
        Path devices = Files.createDirectory(directory.resolve("block"));
        Path nodes = Files.createDirectory(directory.resolve("dev"));
        Map<String, String> files = Map.of(
                "loop1", "/vol-0123456789abcdef0.raw (deleted)",
                "loop2", "/volumes/vol-0123456789abcdef1.raw",
                "loop3", "/srv/disks/disk.img (deleted)",
                "loop4", "/home/someone/floci/ec2/volumes/vol-0123456789abcdef2.raw (deleted)",
                "loop5", "/vol-0123456789abcdef3.raw.part (deleted)",
                "loop7", "/vol-0123456789abcdef4.raw (deleted)");
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path device = Files.createDirectories(devices.resolve(file.getKey()).resolve("loop"));
            Files.writeString(device.resolve("backing_file"), file.getValue() + "\n");
            Files.writeString(device.resolveSibling("dev"), "7:" + 8 * (file.getKey().charAt(4) - '0') + "\n");
        }
        Files.createDirectory(devices.resolve("loop6")); // bound to nothing
        String fakeCommands = """
                mknod() {
                    echo "mknod ${1##*/} $2 $3 $4"
                    : >"$1"
                    [ "${1##*/}" != loop7 ] || echo /volumes/vol-0123456789abcdef5.raw >"%s/loop7/loop/backing_file"
                }
                losetup() { [ -e /proc/self/fd/3 ] && echo "losetup $1 ${2##*/}"; }
                """.formatted(devices);

        int exitCode = HelperShellFixture.run(new String[]{"sh", "-c", fakeCommands + command.get(2), "release",
                devices.toString(), nodes.toString()}, directory, Map.of());

        assertEquals(0, exitCode, HelperShellFixture.output(directory));
        assertEquals(List.of("mknod loop1 b 7 8", "losetup -d loop1", nodes + "/loop1",
                        "mknod loop4 b 7 32", "losetup -d loop4", nodes + "/loop4", "mknod loop7 b 7 56"),
                HelperShellFixture.output(directory).lines().toList());
    }

    @ParameterizedTest
    @CsvSource({"current, false", "stale, true"})
    void flocisOwnHelperImageIsBuiltFromItsRecipeWhenItIsNotCurrent(String cached, boolean builds,
                                                                    @TempDir Path directory) {
        helperToBeCreatedOn(directory, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(containerBuilder.resolveImage(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE))
                .thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(dockerClient.infoCmd().exec()).thenReturn(new Info().withArchitecture("x86_64").withOsType("linux"));
        CachedImageStubs.image(dockerClient, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE, "linux", "amd64",
                "current".equals(cached) ? CachedImageStubs.recipe(Ec2VolumeBlockDeviceManager.HELPER_DOCKERFILE)
                        : "an older recipe");

        manager.prepareHelper();

        verify(dockerClient, builds ? times(1) : never()).buildImageCmd(any(InputStream.class));
        if (!builds) {
            verify(containerBuilder).newContainer(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        }
    }

    @ParameterizedTest
    @CsvSource({"floci/ec2-volume-helper:old, none, true", "alpine:3.21, bridge, true",
            "alpine:3.21, , true", "alpine:3.21, none, false"})
    void adoptsOnlyACompatibleHelperWithoutANetwork(String foundImage, String networkMode, boolean recreated,
                                                    @TempDir Path directory) {
        when(helper.getConfig().getImage()).thenReturn(foundImage);
        when(helper.getHostConfig().getNetworkMode()).thenReturn(networkMode);
        helperToBeCreatedOn(directory, HELPER_IMAGE, helper);

        manager.prepareHelper();

        verify(lifecycleManager, recreated ? times(1) : never()).stopAndRemove(HELPER_ID, null, 0);
        verify(containerBuilder, recreated ? times(1) : never()).newContainer(HELPER_IMAGE);
    }

    @Test
    void reusesTheNewVolumeHelperWhenDockerReportsAnImageId(@TempDir Path directory) {
        helperToBeCreatedOn(directory);
        manager.prepareHelper();

        inspectRunningHelper(CREATED_HELPER_ID, "sha256:" + "a".repeat(64));
        manager.prepareHelper();

        verify(lifecycleManager, never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        verify(containerBuilder).newContainer(HELPER_IMAGE);
    }

    @Test
    void replacesASameNameHelperRunningTheWrongImage(@TempDir Path directory) {
        helperToBeCreatedOn(directory);
        manager.prepareHelper();

        inspectRunningHelper(HELPER_ID, "floci/ec2-volume-helper:old");
        manager.prepareHelper();

        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
        verify(containerBuilder, times(2)).newContainer(HELPER_IMAGE);
    }

    private void inspectRunningHelper(String id, String image) {
        when(helper.getId()).thenReturn(id);
        when(helper.getConfig().getImage()).thenReturn(image);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(helper);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspect);
    }

    @Test
    void aHelperImageThatCannotBeBuiltLeavesTheHelperOnItsAlpineBase(@TempDir Path directory) {
        // Offline: the build fails, and the base alone still gives volumes their loop devices.
        helperToBeCreatedOn(directory, Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
        when(config.services().ec2().volumeHelperImage()).thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(containerBuilder.resolveImage(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE))
                .thenReturn(Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE);
        when(dockerClient.infoCmd().exec()).thenReturn(new Info().withArchitecture("x86_64").withOsType("linux"));
        CachedImageStubs.image(dockerClient, Ec2VolumeBlockDeviceManager.LOCAL_HELPER_IMAGE, "linux", "amd64",
                "an older recipe");
        when(dockerClient.buildImageCmd(any(InputStream.class))).thenThrow(new RuntimeException("no network"));

        assertEquals(Optional.of("/dev/xvdf"), manager.attachVolume(volume(), runningInstance(), "/dev/xvdf"));

        inspectRunningHelper(CREATED_HELPER_ID, Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
        manager.prepareHelper();

        verify(lifecycleManager, never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        verify(containerBuilder).newContainer(Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE);
    }

    @Test
    void flocisOwnHelperImageAddsZstdToAlpine() throws Exception {
        try (InputStream dockerfile = Ec2VolumeBlockDeviceManager.class
                .getResourceAsStream(Ec2VolumeBlockDeviceManager.HELPER_DOCKERFILE)) {
            String recipe = new String(Objects.requireNonNull(dockerfile).readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(recipe.startsWith("FROM docker.io/library/" + Ec2VolumeBlockDeviceManager.HELPER_BASE_IMAGE
                    + "\n"), recipe);
            assertTrue(recipe.contains("apk add --no-cache zstd"), recipe);
        }
    }

    @ParameterizedTest
    @CsvSource({"0, true", "127, false"})
    void snapshotsHoldDataOnlyWhenTheHelperHasZstdWhichIsAskedOnce(int exitCode, boolean copies) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "", "");

        assertEquals(copies, manager.copiesSnapshotData());
        assertEquals(copies, manager.copiesSnapshotData());

        assertEquals(List.of(List.of("sh", "-c", "command -v zstd >/dev/null")), commands);
    }

    @Test
    void snapshotsHoldNoDataWithoutBlockDevices() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertFalse(manager.copiesSnapshotData());
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    private Instance runningInstance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-1");
        instance.setState(InstanceState.running());
        instance.setDockerContainerId("guest");
        when(lifecycleManager.isContainerRunning("guest")).thenReturn(true);
        InspectContainerResponse guest = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(guest.getHostConfig().getPrivileged()).thenReturn(true);
        InspectContainerCmd inspectGuest = mock(InspectContainerCmd.class);
        when(dockerClient.inspectContainerCmd("guest")).thenReturn(inspectGuest);
        when(inspectGuest.exec()).thenReturn(guest);
        return instance;
    }

    private Volume volume() {
        Volume volume = new Volume();
        volume.setVolumeId("vol-1");
        volume.setSize(1);
        return volume;
    }

    @Test
    void shutdownRetainsOnlyOwnedManagedVolumeBindings() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse retained = managedBinding(volume, instance);
        String retainedName = ContainerStorageHelper.resourceName(config, "ec2", null, "vol-abc");
        when(retained.getName()).thenReturn(retainedName);
        InspectVolumeResponse wrongName = managedBinding(volume, instance);
        when(wrongName.getName()).thenReturn("unrelated-volume");
        InspectVolumeResponse wrongService = managedBinding(volume, instance);
        Map<String, String> foreignLabels = new LinkedHashMap<>(retained.getLabels());
        foreignLabels.put(ContainerStorageHelper.SERVICE_LABEL, "lambda");
        when(wrongService.getLabels()).thenReturn(foreignLabels);
        InspectVolumeResponse unlabelled = mock(InspectVolumeResponse.class);
        listedVolumes(List.of(retained, wrongName, wrongService, unlabelled));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.stored(List.of("vol-abc", "vol-def"), List.of());
        manager.stopManagedContainers();

        assertEquals(1, commands.size());
        assertEquals(List.of("release", "/volumes/vol-def.raw"),
                commands.getFirst().subList(3, commands.getFirst().size()));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** The volume list Docker answers whatever filter it is asked with. */
    private ListVolumesCmd volumeList(ListVolumesResponse inventory) {
        ListVolumesCmd list = mock(ListVolumesCmd.class, RETURNS_SELF);
        when(list.exec()).thenReturn(inventory);
        when(dockerClient.listVolumesCmd()).thenReturn(list);
        return list;
    }

    private ListVolumesCmd listedVolumes(List<InspectVolumeResponse> volumes) {
        ListVolumesResponse inventory = mock(ListVolumesResponse.class);
        when(inventory.getVolumes()).thenReturn(volumes);
        return volumeList(inventory);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theRetainedInventoryAsksDockerOnlyForThisFlocisEc2Volumes(boolean shutdown) {
        when(config.docker().resourceNamespace()).thenReturn(Optional.of("team-a"));
        ListVolumesCmd list = listedVolumes(List.of());
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-1"), List.of());

        if (shutdown) {
            manager.stopManagedContainers();
        } else {
            manager.clear();
        }

        // Docker's volume list holds every volume on the daemon, other tenants' too: only this Floci's are asked for.
        List<String> expected = new ArrayList<>();
        ContainerStorageHelper.defaultLabels(config).forEach((key, value) -> expected.add(key + "=" + value));
        expected.add(ContainerStorageHelper.SERVICE_LABEL + "=ec2");
        verify(list).withFilter("label", expected);
        // The namespace label is what tells two Flocis on one daemon apart; managed volumes carry no owner label.
        assertTrue(expected.contains(FlociLabels.RESOURCE_NAMESPACE + "=team-a"), expected.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shutdownRetainsHelperWhenVolumeInventoryIsUnavailable(boolean missingResponse) {
        if (missingResponse) {
            volumeList(null);
        } else {
            ListVolumesResponse inventory = mock(ListVolumesResponse.class);
            when(inventory.getVolumes()).thenReturn(null);
            volumeList(inventory);
        }

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::stopManagedContainers);

        assertTrue(failure.getMessage().contains("retaining loop bindings"));
        verify(dockerClient, never()).execCreateCmd(anyString());
        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void aGuestVmIsRefusedRatherThanGivenADeviceInItsEmulatorsContainer() {
        Instance instance = new Instance();
        instance.setInstanceId("i-guest-vm");
        instance.setDockerContainerId("emulator-container");
        instance.setState(InstanceState.running());
        Volume volume = new Volume();
        volume.setVolumeId("vol-guest-vm");
        volume.setSize(1);
        InspectContainerResponse emulator = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(emulator.getConfig().getLabels()).thenReturn(Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "true"));
        when(emulator.getHostConfig().getPrivileged()).thenReturn(false);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(emulator);
        when(dockerClient.inspectContainerCmd("emulator-container")).thenReturn(inspect);
        when(lifecycleManager.isContainerRunning("emulator-container")).thenReturn(true);
        List<List<String>> emulatorCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, "emulator-container", 0, "", "");

        assertThrows(AwsException.class, () -> manager.attachVolume(volume, instance, "/dev/xvdf"));

        assertTrue(emulatorCommands.isEmpty(), emulatorCommands.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void rawHotAttachDoesNotCreateDevicesInAnUnprivilegedGuest(boolean privileged) {
        Instance instance = new Instance();
        instance.setInstanceId("i-hot-attach");
        instance.setDockerContainerId("guest-container");
        Volume volume = new Volume();
        volume.setVolumeId("vol-hot-attach");
        volume.setSize(8);
        InspectContainerResponse guest = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(guest.getHostConfig().getPrivileged()).thenReturn(privileged);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenReturn(guest);
        when(dockerClient.inspectContainerCmd("guest-container")).thenReturn(inspect);
        when(lifecycleManager.isContainerRunning("guest-container")).thenReturn(true);
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "1 /dev/loop7 0", "");
        List<List<String>> guestCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, "guest-container", 0, "", "");
        Ec2OwnUsage ownUsage = mock(Ec2OwnUsage.class);
        manager.ownUsage(ownUsage);

        assertEquals(privileged ? Optional.of("/dev/xvdf") : Optional.empty(),
                manager.attachVolume(volume, instance, "/dev/xvdf"));

        assertEquals(privileged ? 1 : 0, helperCommands.size());
        assertEquals(privileged ? 1 : 0, guestCommands.size());
        verify(ownUsage, times(privileged ? 1 : 0)).attached("i-hot-attach", "vol-hot-attach");

        manager.detachVolume(volume, instance, "/dev/xvdf");

        assertEquals(privileged ? 2 : 0, guestCommands.size(),
                "Detaching a metadata-only attachment must preserve an existing guest device path");
    }

    @Test
    void rawGuestDisappearingAfterRunningCheckStillReleasesItsLoopDevice() {
        Instance instance = new Instance();
        instance.setInstanceId("i-disappeared");
        instance.setDockerContainerId("disappeared-guest");
        Volume volume = new Volume();
        volume.setVolumeId("vol-disappeared");
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("guest disappeared after running check"));
        when(dockerClient.inspectContainerCmd("disappeared-guest")).thenReturn(inspect);
        when(lifecycleManager.isContainerRunning("disappeared-guest")).thenReturn(true);
        List<List<String>> helperCommands = ContainerExecStubs.completeEveryExec(
                dockerClient, HELPER_ID, 0, "", "");

        assertEquals(Optional.empty(), manager.attachVolume(volume, instance, "/dev/xvdf"));
        assertTrue(helperCommands.isEmpty(), "Metadata-only attach must not allocate a loop device");

        assertDoesNotThrow(() -> manager.detachVolume(volume, instance, "/dev/xvdf"));

        assertEquals(1, helperCommands.size());
        assertTrue(helperCommands.getFirst().contains("detach"));
        assertTrue(helperCommands.getFirst().contains("/volumes/vol-disappeared.raw"));
        verify(dockerClient, never()).execCreateCmd("disappeared-guest");
    }

    @Test
    void disappearedManagedGuestDoesNotFallBackToMetadataOnly() {
        Instance instance = managedInstance();
        instance.setDockerContainerId("disappeared-managed-guest");
        Volume volume = managedVolume(instance);
        InspectContainerCmd inspect = mock(InspectContainerCmd.class);
        when(inspect.exec()).thenThrow(new NotFoundException("managed guest disappeared"));
        when(dockerClient.inspectContainerCmd(instance.getDockerContainerId())).thenReturn(inspect);
        when(lifecycleManager.isContainerRunning(instance.getDockerContainerId())).thenReturn(true);

        assertThrows(NotFoundException.class, () -> manager.attachVolume(volume, instance, "/dev/xvdf"));
        assertThrows(NotFoundException.class, () -> manager.detachVolume(volume, instance, "/dev/xvdf"));
        verify(dockerClient, never()).execCreateCmd(anyString());
    }







    @Test
    void stopManagedContainersReleasesLoopDevicesAndRemovesTheHelper() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.stored(List.of("vol-1"), List.of());
        manager.stopManagedContainers();

        assertEquals(1, commands.size());
        String script = commands.getFirst().get(2);
        assertTrue(script.contains("losetup -d \"$loop\""));
        assertFalse(script.contains("rm -f"), "backing files must survive a shutdown");
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersRemovesAStoppedHelperWithoutRunningAnythingInIt() {
        when(helper.getState().getRunning()).thenReturn(false);

        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersNeverCreatesAHelperThatDoesNotExist() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("no such container"));

        manager.stopManagedContainers();

        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void stopManagedContainersStillRemovesTheHelperWhenReleasingLoopDevicesFails() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void stopManagedContainersFailsTheReleaseScriptWhenALoopDeviceWillNotDetach() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1,
                "could not detach /dev/loop3 from /volumes/vol-1.raw", "");
        manager.stored(List.of("vol-1"), List.of());

        assertDoesNotThrow(() -> manager.stopManagedContainers());

        String script = commands.getFirst().get(2);
        assertTrue(script.contains("|| { echo \"could not detach $loop from $f\"; failed=1; }"));
        assertTrue(script.endsWith("exit $failed"));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * On the process shutdown, a volume whose instance still runs (an EKS node kept running with its cluster) keeps its
     * loop device: detaching it while mounted would only mark it to be released on the instance's next unmount, after
     * which the device node a restarted Floci points at it reaches nothing. The others with a record are released.
     */
    @Test
    void shutdownKeepsTheLoopDevicesOfVolumesWhoseInstanceStillRuns(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);
        when(lifecycleManager.probeContainer("stopped")).thenReturn(ContainerLiveness.NOT_RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-kept", "node", "vol-released", "stopped"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of());
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-released.raw"), command.subList(3, command.size()));
        assertEquals(List.of("detached /dev/loop-released"), runReleaseScript(command, directory));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** The next run that reads the seed files finds the storage they name, whichever way this run lets a record go. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theStorageThatSeedFilesNameStays(boolean shutdown) {
        listedVolumes(List.of(ownVolume("vol-managed")));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Instance ended = new Instance();
        ended.setInstanceId("i-0123456789abcdef2");
        ended.setState(InstanceState.terminated());
        ended.setLocalDiskGib(442);
        Volume managed = new Volume();
        managed.setVolumeId("vol-managed");
        managed.setManagedFilesystem("ext4");
        manager.seeded(List.of("vol-seed", "vol-gone", "vol-managed", "vol-0123456789abcdef2"),
                List.of("snap-seed", "snap-gone"));

        manager.detachVolume(managed, ended, "/dev/xvdf");
        manager.deleteManagedVolume(managed, "000000000000");
        manager.deleteLocalDisk(ended);
        assertTrue(manager.deleteSnapshotData("snap-gone"));
        assertEquals(List.of(), commands);
        assertTrue(manager.deleteVolume("vol-gone"));
        manager.stored(List.of("vol-own", "vol-seed", "vol-managed"), List.of("snap-own", "snap-seed"));
        if (shutdown) {
            manager.beginShutdown();
            manager.attachedAtShutdown(Map.of());
            manager.forgottenAtShutdown();
        }
        manager.stopManagedContainers();
        if (!shutdown) {
            manager.clear();
        }

        assertEquals(List.of("/volumes/snapshots/snap-own.raw.zst", "/volumes/vol-own.raw"), commands.stream()
                .filter(command -> command.get(2).contains("rm -f"))
                .flatMap(List::stream).filter(argument -> argument.startsWith("/volumes/")).sorted().toList());
        assertTrue(commands.stream().anyMatch(command -> "release".equals(command.get(3))
                && command.contains("/volumes/vol-seed.raw")), commands::toString);
        verify(dockerClient, never()).removeVolumeCmd(anyString());
    }

    /**
     * The storage of the volumes and snapshots whose records end with the process ends with it. A volume in use, one
     * whose Docker volume Docker does not remove and one whose loop device does not detach keep theirs. So does what no
     * record names: an earlier run that kept its records may have left it, or another Floci may use it.
     */
    @Test
    void shutdownDeletesTheStorageOfForgottenVolumesAndSnapshotsAlone(@TempDir Path directory) throws Exception {
        InspectVolumeResponse released = ownVolume("vol-released");
        listedVolumes(List.of(ownVolume("vol-used"), released, ownVolume("vol-refused"), ownVolume("vol-earlier")));
        List<String> removed = Collections.synchronizedList(new ArrayList<>());
        when(dockerClient.removeVolumeCmd(anyString())).thenAnswer(call -> {
            RemoveVolumeCmd remove = mock(RemoveVolumeCmd.class);
            when(remove.exec()).thenAnswer(ignored -> {
                if (call.<String>getArgument(0).endsWith("vol-refused")) {
                    throw new ConflictException("volume is in use");
                }
                removed.add(call.getArgument(0));
                return null;
            });
            return remove;
        });
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);
        manager.createVolume("vol-used", 1);
        manager.createVolume("vol-refused", 1);
        commands.clear();

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-used", "node"));
        List<String> volumeIds = List.of("vol-used", "vol-released", "vol-refused", "vol-plain", "vol-stuck");
        manager.stored(volumeIds, List.of("snap-1"));
        manager.forgottenAtShutdown();
        manager.stopManagedContainers();

        assertEquals(List.of(released.getName()), removed);
        List<String> kept = List.of("snapshots/snap-2.raw.zst", "vol-2.raw", "vol-2.raw.part", "vol-earlier.raw",
                "vol-refused.raw", "vol-stuck.raw", "vol-used.raw");
        List<String> deleted = List.of("snapshots/snap-1.raw.zst", "snapshots/snap-1.raw.zst.src.zst", "vol-plain.raw",
                "vol-plain.raw.part", "vol-plain.raw.src", "vol-released.raw");
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createDirectory(volumes.resolve("snapshots"));
        for (String file : Stream.concat(kept.stream(), deleted.stream()).toList()) {
            Files.createFile(volumes.resolve(file));
        }
        String fakeCommands = """
                losetup() {
                  case "$1 $2" in
                    -j*) [ -e "$2.detached" ] || echo "$2: 0 $2" ;;
                    *vol-stuck*) return 1 ;;
                    -d*) : > "$2.detached" ;;
                    *) return 1 ;;
                  esac
                }
                """;
        assertEquals(2, commands.size());
        assertEquals(0, helperScriptExitCode(commands.getFirst(), fakeCommands, directory));
        assertEquals("", HelperShellFixture.output(directory));
        assertEquals(1, helperScriptExitCode(commands.getLast(), fakeCommands, directory));
        assertTrue(HelperShellFixture.output(directory).contains("could not detach"));
        try (Stream<Path> files = Files.walk(volumes)) {
            List<String> left = files.filter(Files::isRegularFile).map(file -> volumes.relativize(file).toString())
                    .sorted().toList();
            assertEquals(kept, left.stream().filter(file -> !file.endsWith(".detached")).toList());
            assertEquals(List.of("vol-plain.raw.detached", "vol-released.raw.detached"),
                    left.stream().filter(file -> file.endsWith(".detached") && !file.startsWith("snapshots")).toList());
        }
    }

    /**
     * Every Floci without a resource namespace of its own uses the same helper, so another one's shutdown takes it
     * away. This one's files end with its records all the same, also one whose write ended after EC2 reported its
     * records. A run that wrote none creates no helper for them.
     */
    @ParameterizedTest
    @ValueSource(strings = {"before the report", "after the report", "never"})
    void shutdownCreatesTheHelperToDeleteTheFilesItWrote(String written, @TempDir Path directory) {
        listedVolumes(List.of());
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of());
        if ("before the report".equals(written)) {
            manager.createVolume("vol-own", 1);
        }
        manager.stored(List.of("vol-recorded"), List.of());
        manager.forgottenAtShutdown();
        if ("after the report".equals(written)) {
            manager.createVolume("vol-own", 1);
        }
        helperToBeCreatedOn(directory);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, CREATED_HELPER_ID, 0, "", "");
        InspectContainerResponse created = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(created.getState().getRunning()).thenReturn(true);
        when(created.getId()).thenReturn(CREATED_HELPER_ID);
        InspectContainerCmd inspect = dockerClient.inspectContainerCmd("floci-aws-ec2-volume-helper");
        doThrow(new NotFoundException("no such container")).doReturn(created).when(inspect).exec();

        manager.stopManagedContainers();

        boolean wrote = !"never".equals(written);
        verify(lifecycleManager, wrote ? times(1) : never()).stopAndRemove(CREATED_HELPER_ID, null, 0);
        assertEquals(wrote ? List.of("/volumes/vol-own.raw", "/volumes/vol-recorded.raw") : List.of(), commands.stream()
                .filter(command -> "forget".equals(command.get(3)))
                .flatMap(command -> command.stream().skip(4)).toList());
    }

    /**
     * The record of a volume with a Docker volume of its own goes with a reset, which leaves both, also when it ran
     * while a launch made them. The end of a run in memory finds them all the same, and the file of a preparation that
     * failed. Those of a deleted one are gone.
     */
    @ParameterizedTest
    @ValueSource(strings = {"made", "reset", "failed", "deleted"})
    void shutdownDeletesAManagedVolumeWithoutARecordOfIt(String outcome) {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse binding = managedBinding(volume, instance);
        InspectVolumeResponse own = ownVolume("vol-abc");
        when(dockerClient.inspectVolumeCmd(anyString()).exec())
                .thenThrow(new NotFoundException("not yet created")).thenReturn(binding);
        int exitCode = "failed".equals(outcome) ? 1 : 0;
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "/dev/loop7", "");
        Ec2ImageCatalog.VolumeMount mount = new Ec2ImageCatalog.VolumeMount("sdf", "/data", "ext4");
        if ("failed".equals(outcome)) {
            assertThrows(AwsException.class, () -> manager.prepareMount(volume, instance, mount));
        } else {
            manager.prepareMount(volume, instance, mount);
        }
        if ("deleted".equals(outcome)) {
            manager.deleteManagedVolume(volume, instance.getOwnerId());
        }
        listedVolumes(List.of("made", "reset").contains(outcome) ? List.of(own) : List.of());
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        if ("reset".equals(outcome)) {
            manager.stored(List.of("vol-abc"), List.of());
            manager.clear();
            commands.clear();
        }

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of());
        manager.stored(List.of(), List.of());
        manager.forgottenAtShutdown();
        manager.stopManagedContainers();

        verify(dockerClient, "failed".equals(outcome) ? never() : times(1)).removeVolumeCmd(own.getName());
        assertEquals("deleted".equals(outcome) ? List.of() : List.of("forget", "/volumes/vol-abc.raw"),
                commands.stream().flatMap(command -> command.stream().skip(3)).toList());
    }

    private InspectVolumeResponse ownVolume(String volumeId) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.put(ContainerStorageHelper.SERVICE_LABEL, "ec2");
        labels.put(ContainerStorageHelper.RESOURCE_ID_LABEL, volumeId);
        String name = ContainerStorageHelper.resourceName(config, "ec2", null, volumeId);
        InspectVolumeResponse volume = mock(InspectVolumeResponse.class);
        when(volume.getLabels()).thenReturn(labels);
        when(volume.getName()).thenReturn(name);
        return volume;
    }

    /** A reset or nuke, which deletes the records, releases their volumes' loop devices, also of running instances. */
    @Test
    void aResetReleasesTheLoopDevicesOfRunningInstancesToo(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.attachedAtShutdown(Map.of("vol-kept", "node"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of("snap-1"));
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-kept.raw", "/volumes/vol-released.raw"),
                command.subList(3, command.size()));
        assertEquals(List.of("detached /dev/loop-kept", "detached /dev/loop-released"),
                runReleaseScript(command, directory));
    }

    /**
     * A container Docker could not inspect, as on a timeout, may still hold its volume mounted: its loop device is kept.
     * Only a container Docker reports stopped or gone has its volumes' loop devices released.
     */
    @Test
    void shutdownKeepsTheLoopDeviceOfAContainerDockerCouldNotTellAbout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("unknown")).thenReturn(ContainerLiveness.UNKNOWN);
        when(lifecycleManager.probeContainer("stopped")).thenReturn(ContainerLiveness.NOT_RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-kept", "unknown", "vol-released", "stopped"));
        manager.stored(List.of("vol-kept", "vol-released"), List.of());
        manager.stopManagedContainers();

        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-released.raw"), command.subList(3, command.size()));
    }

    /** Every file in the storage but for those of the records can be another Floci's, which may have it attached. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTeardownReleasesNoLoopDeviceWithoutARecordOfItsVolume(boolean shutdown) {
        if (shutdown) {
            manager.beginShutdown();
            manager.attachedAtShutdown(Map.of());
        }
        manager.stored(List.of(), List.of("snap-1"));
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** Docker is asked once per container, however many of the volumes its instance holds. */
    @Test
    void shutdownProbesEachContainerOnce() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(lifecycleManager.probeContainer("node")).thenReturn(ContainerLiveness.RUNNING);

        manager.beginShutdown();
        manager.attachedAtShutdown(Map.of("vol-a", "node", "vol-b", "node"));
        manager.stored(List.of("vol-a", "vol-b", "vol-c"), List.of());
        manager.stopManagedContainers();

        verify(lifecycleManager, times(1)).probeContainer("node");
        List<String> command = commands.getFirst();
        assertEquals(List.of("release", "/volumes/vol-c.raw"), command.subList(3, command.size()));
    }

    /**
     * A shutdown EC2 sent no list of attachments for, as when listing them failed, cannot tell which loop devices are in
     * use: it releases none of them, and still removes the helper.
     */
    @Test
    void shutdownWithoutAListOfAttachmentsKeepsEveryLoopDevice() {
        manager.beginShutdown();
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** A shutdown that cannot tell which volumes are in use deletes none, whatever its records say. */
    @Test
    void shutdownWithoutAListOfAttachmentsDeletesNoFile() {
        manager.beginShutdown();
        manager.stored(List.of("vol-own"), List.of("snap-own"));
        manager.forgottenAtShutdown();
        manager.stopManagedContainers();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /** It releases loop devices once EC2's teardown has stopped the instance containers it does not keep. */
    @Test
    void tearsDownAfterEc2() {
        assertTrue(manager.teardownOrder() > mock(Ec2Service.class, CALLS_REAL_METHODS).teardownOrder());
    }

    /**
     * Runs the release script on backing files {@code vol-kept} and {@code vol-released} in {@code directory}, each
     * with its loop device, and returns what it detached.
     */
    private static List<String> runReleaseScript(List<String> command, Path directory) throws Exception {
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createFile(volumes.resolve("vol-kept.raw"));
        Files.createFile(volumes.resolve("vol-released.raw"));
        String fakeCommands = "losetup() {\n"
                + "  case \"$1\" in\n"
                + "    -j) echo \"/dev/loop-$(basename \"$2\" .raw | sed 's/^vol-//'): 0 $2\";;\n"
                + "    -d) echo \"detached $2\";;\n"
                + "    *) return 1;;\n"
                + "  esac\n"
                + "}\n";
        int exitCode = helperScriptExitCode(command, fakeCommands, directory);
        String output = HelperShellFixture.output(directory).trim();
        assertEquals(0, exitCode, output);
        return output.isEmpty() ? List.of() : List.of(output.split("\n"));
    }

    @Test
    void coldResetDoesNotCreateStorageOrAHelperWhenNoBackingVolumeExists() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        manager.stored(List.of("vol-1"), List.of());

        manager.clear();

        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).createVolumeCmd();
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void coldResetRefusesForeignBackingStorageWithoutCreatingAHelper() {
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        InspectVolumeResponse foreign = mock(InspectVolumeResponse.class);
        when(foreign.getDriver()).thenReturn("local");
        when(foreign.getLabels()).thenReturn(Map.of());
        when(dockerClient.inspectVolumeCmd(anyString()).exec()).thenReturn(foreign);

        // Without a record there is nothing of this Floci's in it.
        assertDoesNotThrow(manager::clear);
        manager.stored(List.of("vol-1"), List.of());
        assertThrows(IllegalStateException.class, manager::clear);

        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void clearRetainsOwnedManagedMountFiles() {
        Instance instance = managedInstance();
        Volume volume = managedVolume(instance);
        InspectVolumeResponse retained = managedBinding(volume, instance);
        String retainedName = ContainerStorageHelper.resourceName(config, "ec2", null, "vol-abc");
        when(retained.getName()).thenReturn(retainedName);
        listedVolumes(List.of(retained));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-abc"), List.of());

        manager.clear();

        assertEquals(1, commands.size());
        assertEquals(List.of("clear", " vol-abc.raw ", "/volumes/vol-abc.raw"),
                commands.getFirst().subList(3, commands.getFirst().size()));
        String script = commands.getFirst().get(2);
        assertTrue(script.contains("case \"$retained\" in"));
        assertTrue(script.contains("[ ! -L \"$f\" ] || continue"));
        assertTrue(script.contains("losetup -d \"$loop\" || exit 1"));
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void clearPreservesHelperWhenBackingCleanupFails() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "loop still attached", "");
        manager.stored(List.of("vol-1"), List.of());

        IllegalStateException failure = assertThrows(IllegalStateException.class, manager::clear);

        assertTrue(failure.getMessage().contains("loop still attached"));
        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void clearRefusesUnavailableManagedInventoryBeforeExec() {
        volumeList(null);
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-1"), List.of());

        assertThrows(IllegalStateException.class, manager::clear);

        verify(dockerClient, never()).execCreateCmd(anyString());
        verifyNoInteractions(lifecycleManager);
    }

    @Test
    void coldResetDoesNotCreateAbsentHostStorage(@TempDir Path root) {
        when(config.storage().hostPersistentPath()).thenReturn(root.toString());
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        manager.stored(List.of("vol-1"), List.of());

        manager.clear();

        assertFalse(Files.exists(ContainerStorageHelper.hostResourcePath(config, "ec2", "volumes")));
        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).createVolumeCmd();
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void coldResetRejectsSymlinkHostStorage(@TempDir Path root) throws Exception {
        when(config.storage().hostPersistentPath()).thenReturn(root.toString());
        Path storage = ContainerStorageHelper.hostResourcePath(config, "ec2", "volumes");
        Files.createDirectories(storage.getParent());
        Path target = Files.createDirectory(root.resolve("foreign"));
        Files.createSymbolicLink(storage, target);
        when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new NotFoundException("absent"));
        manager.stored(List.of("vol-1"), List.of());

        assertThrows(IllegalStateException.class, manager::clear);

        assertTrue(Files.isSymbolicLink(storage));
        assertTrue(Files.isDirectory(target));
        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    /**
     * Another Floci keeps its volumes and snapshots in the same storage: a reset leaves them, their copies under way
     * and a loop device it cannot detach, which an instance of that Floci has open, and still ends.
     */
    @Test
    void aResetDeletesTheFilesOfItsOwnRecordsAlone(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-own", "vol-nofile"), List.of("snap-own"));

        manager.clear();

        List<String> foreign = List.of("snapshots/snap-other.raw.zst", "snapshots/snap-other.raw.zst.part",
                "vol-attached.raw", "vol-other.raw", "vol-other.raw.part", "vol-other.raw.src");
        List<String> own = List.of("snapshots/snap-own.raw.zst", "snapshots/snap-own.raw.zst.part",
                "snapshots/snap-own.raw.zst.src.zst", "vol-nofile.raw.src", "vol-own.raw", "vol-own.raw.part",
                "vol-own.raw.src");
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createDirectory(volumes.resolve("snapshots"));
        for (String file : Stream.concat(foreign.stream(), own.stream()).toList()) {
            Files.createFile(volumes.resolve(file));
        }
        Path detached = directory.resolve("detached");
        String fakeCommands = """
                losetup() {
                  case "$1 $2" in
                    *vol-attached*) [ "$1" = -j ] && echo "$2: 0 $2" ;;
                    -j*vol-own.raw) [ -e "%1$s" ] || echo "/dev/loop1: 0 $2" ;;
                    "-d /dev/loop1") : > "%1$s" ;;
                  esac
                }
                """.formatted(detached);
        assertEquals(1, commands.size());
        assertEquals(0, helperScriptExitCode(commands.getFirst(), fakeCommands, directory));
        assertTrue(Files.exists(detached));
        try (Stream<Path> files = Files.walk(volumes)) {
            assertEquals(foreign, files.filter(Files::isRegularFile)
                    .map(file -> volumes.relativize(file).toString()).sorted().toList());
        }
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    @Test
    void aResetWithoutRecordsRunsNothingInTheHelper() {
        manager.clear();

        verify(dockerClient, never()).execCreateCmd(anyString());
        verify(lifecycleManager).stopAndRemove(HELPER_ID, null, 0);
    }

    /**
     * The record of a deleted snapshot is gone though its file could not be deleted, so the next reset tries again. The
     * file of a volume that a seed file names stays.
     */
    @Test
    void aResetDeletesAFileThatADeleteLeft() {
        manager.seeded(List.of("vol-seed"), List.of());
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "read-only file system", "");
        assertFalse(manager.deleteSnapshotData("snap-1"));
        assertFalse(manager.deleteVolume("vol-1"));
        assertFalse(manager.deleteVolume("vol-2"));
        assertFalse(manager.deleteVolume("vol-seed"));
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        assertTrue(manager.deleteVolume("vol-2"));

        for (int reset = 0; reset < 2; reset++) {
            manager.stored(List.of(), List.of());
            manager.clear();
        }

        assertEquals(2, commands.size());
        assertEquals(List.of("/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-1.raw"),
                commands.getLast().subList(5, commands.getLast().size()));
    }

    static Stream<Arguments> writes() {
        String volume = "/volumes/vol-late.raw";
        String snapshot = "/volumes/snapshots/snap-late.raw.zst";
        return Stream.of(
                write("create", volume, manager -> manager.createVolume("vol-late", 1)),
                write("resize", volume, manager -> manager.resizeVolume("vol-late", 2)),
                write("restore", volume, manager -> manager.restoreVolume("snap-1", "vol-late", 1, false)),
                write("pin of a restore", volume, manager -> manager.pinForRestore("snap-1", "vol-late")),
                write("pins of a launch", volume, manager -> manager.pinForRestores(Map.of("vol-late", "snap-1"))),
                write("snapshot", snapshot, manager -> manager.snapshotVolume("vol-1", null, "snap-late", 1)),
                write("pin of a snapshot", snapshot, manager -> manager.pinForSnapshot("vol-1", null, "snap-late")),
                write("copy", snapshot, manager -> {
                    manager.copySnapshotData("snap-1", "snap-late", 1);
                    manager.snapshotCopyEnded("snap-late");
                }),
                write("link", snapshot, manager -> {
                    manager.linkSnapshotData("snap-1", "snap-late");
                    manager.snapshotCopyEnded("snap-late");
                }));
    }

    private static Arguments write(String name, String file, Consumer<Ec2VolumeBlockDeviceManager> call) {
        return Arguments.of(name, file, call);
    }

    /**
     * The record of a volume or snapshot made while a reset runs can go with the reset or outlive it. So its file
     * stays, and the next reset deletes it, also without a record.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("writes")
    void theFileOfAWriteDuringAResetGoesWithTheNextReset(String name, String file,
                                                         Consumer<Ec2VolumeBlockDeviceManager> call) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of(), List.of());
        call.accept(manager);
        commands.clear();

        manager.clear();
        assertTrue(commands.isEmpty(), commands::toString);

        manager.stored(List.of(), List.of());
        manager.clear();
        assertEquals(1, commands.size());
        assertEquals(List.of(file), commands.getFirst().subList(5, commands.getFirst().size()));
    }

    /**
     * CopySnapshot stores the record of the copy after its file, a link or, where the storage takes none, a whole copy.
     * A reset in between wipes the records and leaves that file, as the record outlives it. The next reset deletes it.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSnapshotCopiedDuringAResetKeepsItsFile(boolean linked) throws Exception {
        AtomicReference<Runnable> beforeTheRecord = new AtomicReference<>();
        InMemoryStorageFactory storage = snapshotStorage(beforeTheRecord);
        Ec2Service service = ec2(storage);
        String sourceId = completedSnapshot(service);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                linked ? List.of(0L) : List.of(1L, 0L), "", "");
        beforeTheRecord.set(() -> {
            service.stopManagedContainers();
            storage.clearAll();
            manager.clear();
        });

        Snapshot copy = service.copySnapshot("us-west-2", "us-east-1", sourceId, null, false, List.of(), false);

        assertEquals(List.of(copy), service.describeSnapshots("us-west-2", List.of(copy.getSnapshotId()), List.of(),
                Map.of()));
        String file = "/volumes/snapshots/" + copy.getSnapshotId() + ".raw.zst";
        assertFalse(clearedFiles(commands).contains(file), commands::toString);
        // Found without its record too, which a reset takes when it is stored between the listing and the wipe.
        storage.clearAll();
        service.stopManagedContainers();
        manager.clear();
        assertEquals(List.of(file), clearedFiles(commands));
    }

    /** A copy that failed gets no record, and may have left a file cut short. */
    @Test
    void aResetDeletesWhatAFailedCopyOfASnapshotLeft() throws Exception {
        InMemoryStorageFactory storage = snapshotStorage(new AtomicReference<>());
        Ec2Service service = ec2(storage);
        String sourceId = completedSnapshot(service);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID,
                List.of(1L, 124L, 0L), "", "");
        AwsRefusals.assertRefused("InternalError", 500, "Failed to copy the data of snapshot " + sourceId,
                () -> service.copySnapshot("us-west-2", "us-east-1", sourceId, null, false, List.of(), false));
        String file = commands.getFirst().getLast();

        service.stopManagedContainers();
        storage.clearAll();
        manager.clear();

        assertTrue(clearedFiles(commands).contains(file), commands::toString);
    }

    /** Runs what {@code beforeTheRecord} holds, once, before the next snapshot record is stored. */
    private static InMemoryStorageFactory snapshotStorage(AtomicReference<Runnable> beforeTheRecord) {
        return new InMemoryStorageFactory("000000000000").withStore("ec2-snapshots.json",
                new InMemoryStorage<String, Snapshot>() {
                    @Override
                    public void put(String key, Snapshot snapshot) {
                        Runnable step = beforeTheRecord.getAndSet(null);
                        if (step != null) {
                            step.run();
                        }
                        super.put(key, snapshot);
                    }
                });
    }

    private Ec2Service ec2(StorageFactory storage) {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("000000000000");
        return new Ec2Service(config, mock(Ec2ContainerManager.class), mock(Ec2PortForwardManager.class),
                mock(AmiImageResolver.class), mock(Ec2ImageCatalog.class), new Ec2InstanceTypeCatalog(), storage,
                null, null, manager);
    }

    /** A snapshot in us-east-1 that holds its volume's data. */
    private String completedSnapshot(Ec2Service service) throws Exception {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Volume volume = service.createVolume("us-east-1", "us-east-1a", "gp3", 1, false, 0, null, null, List.of());
        String snapshotId = service.createSnapshot("us-east-1", volume.getVolumeId(), null, List.of(), false)
                .getSnapshotId();
        service.awaitEbsDataCopies();
        return snapshotId;
    }

    /** The files that the last reset deleted. */
    private static List<String> clearedFiles(List<List<String>> commands) {
        List<String> clear = commands.getLast();
        assertEquals("clear", clear.get(3));
        return clear.subList(5, clear.size());
    }

    @Test
    void aResetDeletesTheFileOfAnAttachedVolumeWithoutARecordOfIt() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "1 /dev/loop3 0", "");
        ContainerExecStubs.completeEveryExec(dockerClient, "guest", 0, "", "");
        manager.attachVolume(volume(), runningInstance(), "/dev/xvdf");
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.stored(List.of(), List.of());
        manager.clear();

        assertEquals(List.of("/volumes/vol-1.raw"), commands.getFirst().subList(5, commands.getFirst().size()));
    }

    /** Their records are gone, and a run that kept them wrote the files, so nothing else names these. */
    @Test
    void aResetDeletesWhatWasDeletedWhileDockerWasAway() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Ec2VolumeBlockDeviceManager offline = spy(manager);
        offline.seeded(List.of("vol-seed"), List.of("snap-seed"));
        doReturn(false).when(offline).isAvailable();
        for (String id : List.of("own", "seed")) {
            assertFalse(offline.deleteVolume("vol-" + id));
            assertFalse(offline.deleteSnapshotData("snap-" + id));
        }
        offline.stored(List.of("vol-reset"), List.of());
        offline.clear();
        assertTrue(commands.isEmpty());
        doReturn(true).when(offline).isAvailable();

        offline.stored(List.of(), List.of());
        offline.clear();

        assertEquals(List.of("/volumes/snapshots/snap-own.raw.zst", "/volumes/vol-own.raw", "/volumes/vol-reset.raw"),
                commands.getFirst().subList(5, commands.getFirst().size()));
    }

    /** They have no files, and a Floci that is reset between tests must not keep the names of every volume it had. */
    @Test
    void nothingIsRememberedWithBlockDevicesOff() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        assertFalse(manager.deleteVolume("vol-1"));
        assertFalse(manager.deleteSnapshotData("snap-1"));
        manager.stored(List.of("vol-2"), List.of("snap-2"));
        manager.clear();
        when(config.services().ec2().volumeBlockDevices()).thenReturn(true);

        manager.stored(List.of(), List.of());
        manager.clear();

        assertEquals(List.of(), commands);
    }

    /** The records are wiped before the files are deleted, so the next reset is not told of them. */
    @Test
    void aResetDeletesTheFilesOfTheResetThatFailed() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "read-only file system", "");
        manager.stored(List.of("vol-1"), List.of("snap-1"));
        assertThrows(IllegalStateException.class, manager::clear);
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.stored(List.of("vol-2"), List.of());

        manager.clear();
        manager.clear();

        assertEquals(1, commands.size());
        assertEquals(List.of("/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-1.raw", "/volumes/vol-2.raw"),
                commands.getFirst().subList(5, commands.getFirst().size()));
    }

    @Test
    void stopManagedContainersDoesNothingWhenBlockDevicesAreDisabled() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        Ec2VolumeBlockDeviceManager disabledManager = new Ec2VolumeBlockDeviceManager(dockerClient,
                mock(ContainerBuilder.class), lifecycleManager, mock(ContainerDetector.class), config);

        disabledManager.stopManagedContainers();

        verify(lifecycleManager, never()).stopAndRemove(anyString(), any(), anyInt());
    }

    @Test
    void createVolumeSizesTheBackingFileInsideTheHelperContainer() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.createVolume("vol-1", 0);

        assertEquals(List.of(List.of("sh", "-c", "truncate -s 8G /volumes/vol-1.raw")), commands);
    }

    @Test
    void aDockerFailureWhileRunningTheCommandIsNotThrown() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertDoesNotThrow(() -> manager.createVolume("vol-1", 8));
    }

    @Test
    void resizeVolumeSizesBackingFileAndRefreshesLoopDevicesInsideHelperContainer() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        boolean ok = manager.resizeVolume("vol-1", 16);

        assertTrue(ok);
        assertEquals(1, commands.size());
        List<String> cmd = commands.getFirst();
        assertEquals("sh", cmd.get(0));
        assertEquals("-c", cmd.get(1));
        assertEquals("resize", cmd.get(3));
        assertEquals("/volumes/vol-1.raw", cmd.get(4));
        assertEquals("16", cmd.get(5));
        assertTrue(cmd.get(2).contains("truncate -s \"${size}G\" \"$raw\""));
        assertTrue(cmd.get(2).contains("losetup -c \"$loop\""));
        assertTrue(cmd.get(2).contains("cur_bytes=$(stat -c %s \"$raw\" 2>/dev/null || echo 0)"));
        assertTrue(cmd.get(2).contains("if [ \"$cur_bytes\" -lt \"$target_bytes\" ]; then"));
        assertTrue(cmd.get(2).contains("truncate -s \"$cur_bytes\" \"$raw\""));
        assertTrue(cmd.get(2).contains("for rloop in $(find_loops \"$raw\"); do"));
    }

    @Test
    void resizeVolumeDockerFailureWhileRunningIsNotThrown() {
        when(dockerClient.execCreateCmd(HELPER_ID)).thenThrow(new IllegalStateException("daemon went away"));

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeTruncateFailureLogsAndReturnsFalseWithoutThrowing() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "truncate: out of space");

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeRefreshFailureLogsAndReturnsFalseWithoutThrowing() {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 2, "", "losetup: invalid option -- c");

        assertDoesNotThrow(() -> {
            boolean ok = manager.resizeVolume("vol-1", 16);
            assertFalse(ok);
        });
    }

    @Test
    void resizeVolumeReturnsFalseWhenNotAvailable() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);
        Ec2VolumeBlockDeviceManager disabledManager = new Ec2VolumeBlockDeviceManager(dockerClient,
                mock(ContainerBuilder.class), mock(ContainerLifecycleManager.class),
                mock(ContainerDetector.class), config);

        assertFalse(disabledManager.resizeVolume("vol-1", 16));
    }

    @Test
    void snapshotVolumeCopiesTheBackingFileIntoTheSnapshotUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.snapshotVolume("vol-1", null, "snap-1", 2));

        assertEquals(1, commands.size());
        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "120", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("snapshot", "/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-1.raw"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("zstd -q -T0 -3 -c <&3"), command.get(4));
    }

    @Test
    void restoreVolumeCopiesTheSnapshotIntoTheBackingFileUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.restoreVolume("snap-1", "vol-2", 3, false));

        assertEquals(1, commands.size());
        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "150", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("restore", "/volumes/snapshots/snap-1.raw.zst", "/volumes/vol-2.raw", "3", "replace"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("zstd -q -d --sparse -c <&3"), command.get(4));
    }

    @Test
    void copySnapshotDataLinksTheSourcesFileUnderATimeout() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.copySnapshotData("snap-1", "snap-2", 4));

        List<String> command = commands.getFirst();
        assertEquals(List.of("timeout", "180", "sh", "-c"), command.subList(0, 4));
        assertEquals(List.of("copy", "/volumes/snapshots/snap-1.raw.zst", "/volumes/snapshots/snap-2.raw.zst"),
                command.subList(5, command.size()));
        assertTrue(command.get(4).contains("ln -f \"$src\" \"$dst\""));
    }

    @ParameterizedTest
    @CsvSource({"0, true", "1, false"})
    void linkSnapshotDataHardLinksTheSourcesFile(int exitCode, boolean linked) {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "",
                "");

        assertEquals(linked, manager.linkSnapshotData("snap-1", "snap-2"));

        assertEquals(List.of(List.of("ln", "-f", "/volumes/snapshots/snap-1.raw.zst",
                "/volumes/snapshots/snap-2.raw.zst")), commands);
    }

    @Test
    void deleteSnapshotDataDeletesTheFileAndAnyCopyCutShortOrPinned() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        assertTrue(manager.deleteSnapshotData("snap-1"));

        assertEquals(List.of(List.of("rm", "-f", "/volumes/snapshots/snap-1.raw.zst",
                "/volumes/snapshots/snap-1.raw.zst.part", "/volumes/snapshots/snap-1.raw.zst.src",
                "/volumes/snapshots/snap-1.raw.zst.src.zst")), commands);
    }

    @ParameterizedTest
    @CsvSource({"snapshot", "restore", "copy"})
    void aFailedCopyIsReportedWithoutThrowing(String copy) {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 1, "", "No space left on device");

        assertFalse(switch (copy) {
            case "snapshot" -> manager.snapshotVolume("vol-1", null, "snap-1", 1);
            case "restore" -> manager.restoreVolume("snap-1", "vol-1", 1, false);
            default -> manager.copySnapshotData("snap-1", "snap-2", 1);
        });
    }

    @Test
    void copiesAndDeletionsOfSnapshotDataDoNothingWithoutBlockDevices() {
        when(config.services().ec2().volumeBlockDevices()).thenReturn(false);

        assertFalse(manager.snapshotVolume("vol-1", null, "snap-1", 1));
        assertFalse(manager.restoreVolume("snap-1", "vol-1", 1, false));
        assertFalse(manager.copySnapshotData("snap-1", "snap-2", 1));
        assertFalse(manager.linkSnapshotData("snap-1", "snap-2"));
        assertFalse(manager.deleteSnapshotData("snap-1"));
        verifyNoInteractions(lifecycleManager);
        verify(dockerClient, never()).execCreateCmd(anyString());
    }

    @Test
    void deleteVolumeAlsoDeletesACopyCutShortOrPinned() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.deleteVolume("vol-1");

        assertTrue(commands.getFirst().get(2).endsWith("rm -f \"$raw\" \"$raw.part\" \"$raw.src\""));
    }

    @Test
    void aSnapshotHoldsTheVolumesDataCompressedAndARestoreGivesItBackSparseAndGrown(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", null, "snap-1", 1);
        manager.restoreVolume("snap-1", "vol-2", 1, false);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Path volume = volumes.resolve("vol-1.raw");
        long volumeBytes = 64L << 20;
        try (RandomAccessFile file = new RandomAccessFile(volume.toFile(), "rw")) {
            file.setLength(volumeBytes);
            file.seek(5L << 20);
            file.write("floci-snapshot-data".getBytes(StandardCharsets.UTF_8));
            file.seek(volumeBytes - 3);
            file.write("end".getBytes(StandardCharsets.UTF_8));
        }

        runCopyScript(commands.get(0), directory);
        Path snapshot = volumes.resolve("snapshots/snap-1.raw.zst");
        assertArrayEquals(Files.readAllBytes(volume), decompressed(snapshot));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.part")));
        // 64 MiB of zeros but for two short runs: a few KiB once compressed.
        assertTrue(Files.size(snapshot) < 64L << 10, "snapshot of " + Files.size(snapshot) + " bytes");

        Files.delete(volume);
        runCopyScript(commands.get(1), directory);
        Path restored = volumes.resolve("vol-2.raw");
        assertEquals(1L << 30, Files.size(restored));
        try (RandomAccessFile file = new RandomAccessFile(restored.toFile(), "r")) {
            byte[] data = new byte[19];
            file.seek(5L << 20);
            file.readFully(data);
            assertEquals("floci-snapshot-data", new String(data, StandardCharsets.UTF_8));
            byte[] end = new byte[3];
            file.seek(volumeBytes - 3);
            file.readFully(end);
            assertEquals("end", new String(end, StandardCharsets.UTF_8));
        }
        // Sparse: only the blocks around the two runs are written, the rest of the GiB stays holes.
        assertTrue(allocatedBytes(restored) <= 1L << 20, "allocated " + allocatedBytes(restored));
    }

    @Test
    void aSnapshotOfAVolumeWithNoBackingFileYetRestoresAsZerosOfItsSize(@TempDir Path directory) throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", null, "snap-1", 2);
        manager.restoreVolume("snap-1", "vol-2", 2, false);
        Files.createDirectories(directory.resolve("volumes"));

        runCopyScript(commands.get(0), directory);
        Path snapshot = directory.resolve("volumes/snapshots/snap-1.raw.zst");
        assertTrue(Files.size(snapshot) < 1L << 10, "snapshot of " + Files.size(snapshot) + " bytes");
        runCopyScript(commands.get(1), directory);

        Path restored = directory.resolve("volumes/vol-2.raw");
        assertEquals(2L << 30, Files.size(restored));
        assertTrue(allocatedBytes(restored) < 1L << 20);
    }

    @Test
    void aCopyOfASnapshotIsTheSameFile(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.copySnapshotData("snap-1", "snap-2", 1);
        Path snapshots = Files.createDirectories(directory.resolve("volumes/snapshots"));
        Files.writeString(snapshots.resolve("snap-1.raw.zst"), "snapshot data");

        runCopyScript(commands.getFirst(), directory);

        assertTrue(Files.isSameFile(snapshots.resolve("snap-1.raw.zst"), snapshots.resolve("snap-2.raw.zst")));
    }

    @Test
    void pinsLinkWhatACopyIsToReadBesideItsTarget() {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");

        manager.pinForSnapshot("vol-1", null, "snap-1");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-2");
        manager.pinForRestore("snap-1", "vol-2");

        // Pairs of a pin and its source; a pin named .src.zst holds a snapshot's file, one named .src a volume's data.
        assertEquals(List.of("pin", "/volumes/snapshots/snap-1.raw.zst.src", "/volumes/vol-1.raw"),
                commands.get(0).subList(3, commands.get(0).size()));
        assertEquals(List.of("pin",
                "/volumes/snapshots/snap-2.raw.zst.src.zst", "/volumes/vol-1.raw.src",
                "/volumes/snapshots/snap-2.raw.zst.src.zst", "/volumes/snapshots/snap-0.raw.zst",
                "/volumes/snapshots/snap-2.raw.zst.src", "/volumes/vol-1.raw"),
                commands.get(1).subList(3, commands.get(1).size()));
        assertEquals(List.of("pin", "/volumes/vol-2.raw.src", "/volumes/snapshots/snap-1.raw.zst"),
                commands.get(2).subList(3, commands.get(2).size()));
    }

    @Test
    void aVolumeDeletedAfterItsSnapshotWasPinnedStillGivesTheSnapshotItsData(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", null, "snap-1");
        manager.snapshotVolume("vol-1", null, "snap-1", 1);
        manager.pinForRestore("snap-1", "vol-2");
        manager.restoreVolume("snap-1", "vol-2", 1, true);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Path volume = volumes.resolve("vol-1.raw");
        try (RandomAccessFile file = new RandomAccessFile(volume.toFile(), "rw")) {
            file.setLength(8L << 20);
            file.seek(1L << 20);
            file.write("pinned-data".getBytes(StandardCharsets.UTF_8));
        }

        runPinScript(commands.get(0), directory);
        Files.delete(volume);
        runCopyScript(commands.get(1), directory);
        Path snapshot = volumes.resolve("snapshots/snap-1.raw.zst");
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src")));
        runPinScript(commands.get(2), directory);
        Files.delete(snapshot);
        runCopyScript(commands.get(3), directory);

        assertFalse(Files.exists(volumes.resolve("vol-2.raw.src")));
        try (RandomAccessFile file = new RandomAccessFile(volumes.resolve("vol-2.raw").toFile(), "r")) {
            byte[] data = new byte[11];
            file.seek(1L << 20);
            file.readFully(data);
            assertEquals("pinned-data", new String(data, StandardCharsets.UTF_8));
        }
    }

    @Test
    void nothingIsPinnedForAVolumeWithNoBackingFileYet(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", null, "snap-1");
        Files.createDirectories(directory.resolve("volumes"));

        runPinScript(commands.getFirst(), directory);

        assertFalse(Files.exists(directory.resolve("volumes/snapshots/snap-1.raw.zst.src")));
    }

    /** The restore pins say whether they hold the data, so a caller without one can hold the snapshot's file itself. */
    @ParameterizedTest
    @CsvSource({"0, true", "1, false"})
    void restorePinsSayWhetherTheyPinned(int exitCode, boolean pinned) {
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, exitCode, "", "");

        assertEquals(pinned, manager.pinForRestore("snap-1", "vol-1"));
        assertEquals(pinned, manager.pinForRestores(Map.of("vol-2", "snap-1")));
        assertTrue(manager.pinForRestores(Map.of()));
    }

    @Test
    void aLaunchPinsTheSnapshotDataOfAllItsVolumesInOneExec(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        Map<String, String> pins = new LinkedHashMap<>();
        pins.put("vol-1", "snap-1");
        pins.put("vol-2", "snap-gone");
        pins.put("vol-3", "snap-1");
        manager.pinForRestores(pins);
        Path snapshots = Files.createDirectories(directory.resolve("volumes/snapshots"));
        Files.writeString(snapshots.resolve("snap-1.raw.zst"), "snapshot-data");

        assertEquals(1, commands.size());
        runPinScript(commands.getFirst(), directory);

        Path volumes = directory.resolve("volumes");
        assertEquals("snapshot-data", Files.readString(volumes.resolve("vol-1.raw.src")));
        assertFalse(Files.exists(volumes.resolve("vol-2.raw.src")));
        assertEquals("snapshot-data", Files.readString(volumes.resolve("vol-3.raw.src")));
    }

    @Test
    void aSnapshotOfALaunchVolumeYetToGetItsDataTakesTheVolumesOwnPinOfIt(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-1");
        manager.snapshotVolume("vol-1", "snap-0", "snap-1", 1);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch pinned snap-0 for the volume, and snap-0 itself was deleted since.
        Files.writeString(volumes.resolve("vol-1.raw.src"), "launch-snapshot-data");

        runPinScript(commands.get(0), directory);
        runCopyScript(commands.get(1), directory);

        // Copied as it is: the pin is a snapshot's file, already compressed, so it is not compressed again.
        assertEquals("launch-snapshot-data", Files.readString(volumes.resolve("snapshots/snap-1.raw.zst")));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src.zst")));
        assertTrue(Files.exists(volumes.resolve("vol-1.raw.src")), "the volume keeps its own pin");
    }

    @Test
    void aSnapshotOfALaunchVolumeWhoseCopyJustEndedPinsTheVolumesOwnFile(@TempDir Path directory) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.pinForSnapshot("vol-1", "snap-0", "snap-1");
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch's copy put the data in and took its pin; snap-0 was deleted before.
        Files.writeString(volumes.resolve("vol-1.raw"), "restored-data");

        runPinScript(commands.getFirst(), directory);
        Files.delete(volumes.resolve("vol-1.raw"));

        assertEquals("restored-data", Files.readString(volumes.resolve("snapshots/snap-1.raw.zst.src")));
        assertFalse(Files.exists(volumes.resolve("snapshots/snap-1.raw.zst.src.zst")));
    }

    @Test
    void aSnapshotOfALaunchVolumeWhoseSourceSnapshotIsGoneReadsTheVolumesOwnFile(@TempDir Path directory)
            throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.snapshotVolume("vol-1", "snap-0", "snap-1", 1);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        // The launch's copy had just put the data in when the snapshot was taken, and snap-0 was deleted since.
        Files.writeString(volumes.resolve("vol-1.raw"), "restored-data");

        runCopyScript(commands.getFirst(), directory);

        assertEquals("restored-data",
                new String(decompressed(volumes.resolve("snapshots/snap-1.raw.zst")), StandardCharsets.UTF_8));
    }

    @Test
    void aLaunchRestoreKeepsABackingFileThatAppearedMeanwhile(@TempDir Path directory) throws Exception {
        assumeZstd();
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.restoreVolume("snap-1", "vol-1", 1, true);
        Path volumes = Files.createDirectories(directory.resolve("volumes"));
        Files.createDirectories(volumes.resolve("snapshots"));
        compress("snapshot-data".getBytes(StandardCharsets.UTF_8), volumes.resolve("snapshots/snap-1.raw.zst"));
        Files.writeString(volumes.resolve("vol-1.raw"), "attached-elsewhere");

        assertEquals(3, helperScriptExitCode(commands.getFirst(), "", directory));

        assertEquals(18, Files.size(volumes.resolve("vol-1.raw")));
        assertEquals("attached-elsewhere", Files.readString(volumes.resolve("vol-1.raw")));
        assertFalse(Files.exists(volumes.resolve("vol-1.raw.part")));
    }

    private static void runPinScript(List<String> command, Path directory) throws Exception {
        assertEquals(0, helperScriptExitCode(command, "", directory), HelperShellFixture.output(directory));
    }

    /** Runs a copy command, without its BusyBox {@code timeout}, on the files under {@code directory}/volumes. */
    private static void runCopyScript(List<String> command, Path directory) throws Exception {
        assertEquals(0, helperScriptExitCode(command, "", directory), HelperShellFixture.output(directory));
    }

    /**
     * Runs the {@code sh -c} script of helper {@code command} on the files under {@code directory}/volumes, with
     * {@code fakeCommands} defined first; words before {@code sh}, such as a BusyBox {@code timeout}, are left out.
     */
    private static int helperScriptExitCode(List<String> command, String fakeCommands, Path directory)
            throws Exception {
        String volumes = directory.resolve("volumes") + "/";
        int sh = command.indexOf("sh");
        List<String> args = new ArrayList<>(List.of("sh", "-c",
                fakeCommands + command.get(sh + 2).replace("/volumes/", volumes)));
        command.subList(sh + 3, command.size()).forEach(arg -> args.add(arg.replace("/volumes/", volumes)));
        return HelperShellFixture.run(args.toArray(String[]::new), directory, Map.of());
    }

    /** The script runs in a shell over the kernel's files as they are: with a device of nobody and one of somebody else. */
    @Test
    void theCountersOfEachVolumesLoopDeviceAreRead(@TempDir Path block) throws Exception {
        List<List<String>> commands = ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.createVolume("vol-0a", 1);
        manager.ioCounters();
        String script = commands.getLast().getLast().replace("/sys/block", block.toString());
        loopDevice(block, "loop1", null, "       0        0        0        0 0 0 0 0 0 0 0 0 0 0 0 0 0");
        loopDevice(block, "loop2", "/var/lib/snapd/core.snap", "       5        0        8        1 0 0 0 0 0 1 1 0 0 0 0 0 0");
        loopDevice(block, "loop3", "/volumes/vol-0a.raw",
                "     120        4     9600       31      250       10    20480       90        0      100      121 0 0 0 0 7 3");
        Process shell = new ProcessBuilder("sh", "-c", script).start();
        String printed = new String(shell.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, shell.waitFor());
        assertEquals("", new String(shell.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));

        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, printed, "");
        assertEquals(Map.of("vol-0a", new Ec2VolumeBlockDeviceManager.IoCounters("loop3", 120, 9600 * 512, 31, 250,
                20480 * 512, 90, 100, 121)), manager.ioCounters());
    }

    private static void loopDevice(Path block, String name, String backingFile, String counters) throws Exception {
        Path device = Files.createDirectories(block.resolve(name));
        Files.writeString(device.resolve("stat"), counters + "\n");
        if (backingFile != null) {
            Files.writeString(Files.createDirectory(device.resolve("loop")).resolve("backing_file"), backingFile + "\n");
        }
    }

    @Test
    void countersThatCannotBeReadAreNoCounters() {
        assertEquals(Map.of(), manager.ioCounters(), "no volume has a device yet");
        verify(dockerClient, never()).execCreateCmd(anyString());
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, List.of(0L, 137L), "", "killed");
        manager.createVolume("vol-0a", 1);
        assertThrows(IllegalStateException.class, () -> manager.ioCounters());
    }

    /** A volume without counters counts as idle, which one whose helper only gives no answer is not. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void countersThatDockerDoesNotAnswerForAreNotThoseOfIdleVolumes(boolean dockerAnswersPings) {
        AtomicLong clock = new AtomicLong();
        manager = new Ec2VolumeBlockDeviceManager(dockerClient, containerBuilder, lifecycleManager, containerDetector,
                config, clock::get);
        ContainerExecStubs.completeEveryExec(dockerClient, HELPER_ID, 0, "", "");
        manager.createVolume("vol-0a", 1);
        assertEquals(Map.of(), manager.ioCounters());

        clock.addAndGet(TimeUnit.MINUTES.toNanos(1));
        if (dockerAnswersPings) {
            when(dockerClient.inspectContainerCmd(anyString()).exec()).thenThrow(new IllegalStateException("timeout"));
        } else {
            when(dockerClient.pingCmd().exec()).thenThrow(new IllegalStateException("unavailable"));
        }

        assertThrows(IllegalStateException.class, () -> manager.ioCounters());
    }

    /** Skips a test that runs the helper's zstd on this host, which lacks it. */
    private static void assumeZstd() {
        assumeTrue(HelperShellFixture.onPath("zstd").isPresent(), "zstd is not installed on this host");
    }

    private static byte[] decompressed(Path file) throws Exception {
        Process zstd = new ProcessBuilder("zstd", "-q", "-d", "-c", file.toString()).start();
        byte[] data = zstd.getInputStream().readAllBytes();
        assertEquals(0, zstd.waitFor(), new String(zstd.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
        return data;
    }

    private static void compress(byte[] data, Path file) throws Exception {
        Process zstd = new ProcessBuilder("zstd", "-q", "-o", file.toString()).start();
        try (OutputStream in = zstd.getOutputStream()) {
            in.write(data);
        }
        assertEquals(0, zstd.waitFor(), new String(zstd.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /** The bytes the file system has allocated to {@code file}, which a sparse file's holes do not take. */
    private static long allocatedBytes(Path file) throws Exception {
        Process stat = new ProcessBuilder("stat", "-c", "%b %B", file.toString()).redirectErrorStream(true).start();
        String[] blocks = new String(stat.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim().split(" ");
        assertEquals(0, stat.waitFor());
        return Long.parseLong(blocks[0]) * Long.parseLong(blocks[1]);
    }
}
