package io.floci.aws.services.ec2;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectExecCmd;
import com.github.dockerjava.api.command.InspectExecResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.InspectVolumeCmd;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.RemoveVolumeCmd;
import com.github.dockerjava.api.command.WaitContainerCmd;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.VolumeOptions;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.InOrder;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToLongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Ec2GuestVmVolumesTest {

    private static final String GUEST = "guest-container";
    private static final String NETNS = "container:netns-helper";
    private static final String IMAGE = "sha256:guestimage";
    private static final String VOLUME = "vol-0123456789abcdef0";

    private final DockerClient docker = mock(DockerClient.class);
    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerBuilder.Builder builder = mock(ContainerBuilder.Builder.class,
            withSettings().defaultAnswer(RETURNS_SELF));
    private final ContainerLifecycleManager lifecycle = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final Ec2GuestVmVolumes volumes = new Ec2GuestVmVolumes(docker, containerBuilder, lifecycle, config);
    /** Each exec's command, joined, as it was run, in order with the containers created. */
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final Map<String, InspectContainerResponse> containers = new ConcurrentHashMap<>();
    private final List<Container> helpers = new CopyOnWriteArrayList<>();
    private int storeStatus;
    private final Map<String, Map<String, String>> dockerVolumes = new ConcurrentHashMap<>();

    @BeforeEach
    void docker() {
        when(config.storage().hostPersistentPath()).thenReturn(null);
        when(config.docker().extraLabels()).thenReturn(List.of());
        when(config.docker().resourceNamespace()).thenReturn(Optional.empty());
        when(containerBuilder.newContainer(anyString())).thenReturn(builder);
        // The spec is a real one carrying the named volumes the builder was given, so the helpers' own check that
        // they mount only their volume sees what Docker would.
        List<String[]> named = new CopyOnWriteArrayList<>();
        when(builder.withNamedVolume(anyString(), anyString())).thenAnswer(invocation -> {
            named.add(new String[]{invocation.getArgument(0), invocation.getArgument(1)});
            return builder;
        });
        when(builder.build()).thenAnswer(invocation -> {
            ContainerBuilder.Builder real = new ContainerBuilder(null, null, null).newContainer(IMAGE);
            for (String[] volume : named) {
                real.withNamedVolume(volume[0], volume[1]);
            }
            named.clear();
            return real.build();
        });
        containers.put(GUEST, inspected(GUEST, Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "true",
                Ec2GuestVmVolumes.VOLUMES_LABEL, "nbd"), NETNS, true));
        when(docker.inspectContainerCmd(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            InspectContainerCmd command = mock(InspectContainerCmd.class);
            when(command.exec()).thenAnswer(ignored -> {
                InspectContainerResponse response = containers.get(id);
                if (response == null) {
                    throw new NotFoundException("No such container: " + id);
                }
                return response;
            });
            return command;
        });
        when(lifecycle.createAndStart(any(ContainerSpec.class))).thenAnswer(invocation -> {
            events.add("create");
            return new ContainerLifecycleManager.ContainerInfo("created", Map.of(), Map.of());
        });
        // The store runs once per operation: created, started, waited for, removed.
        when(lifecycle.create(any(ContainerSpec.class))).thenAnswer(invocation -> {
            events.add("store");
            return "store-" + events.size();
        });
        when(docker.waitContainerCmd(anyString())).thenAnswer(invocation -> {
            WaitContainerCmd wait = mock(WaitContainerCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
            WaitContainerResultCallback result = mock(WaitContainerResultCallback.class);
            when(result.awaitStatusCode(anyLong(), any(TimeUnit.class))).thenReturn(storeStatus);
            when(wait.exec(any())).thenReturn(result);
            return wait;
        });
        ListContainersCmd list = mock(ListContainersCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
        when(list.exec()).thenAnswer(ignored -> List.copyOf(helpers));
        when(docker.listContainersCmd()).thenReturn(list);
        when(lifecycle.isContainerRunning(GUEST)).thenReturn(true);
        // The volume's own named volume, as Floci labels it, until a test removes it.
        dockerVolumes.put(volumes.ebsVolumeName(VOLUME), Map.of(ContainerStorageHelper.OWNER_LABEL,
                ContainerStorageHelper.ownerIdentity(config), Ec2GuestVmVolumes.EBS_VOLUME_LABEL, VOLUME));
        when(docker.inspectVolumeCmd(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            InspectVolumeCmd command = mock(InspectVolumeCmd.class);
            when(command.exec()).thenAnswer(ignored -> {
                Map<String, String> labels = dockerVolumes.get(name);
                if (labels == null) {
                    throw new NotFoundException("No such volume: " + name);
                }
                InspectVolumeResponse response = mock(InspectVolumeResponse.class);
                when(response.getLabels()).thenReturn(labels);
                return response;
            });
            return command;
        });
        when(docker.removeVolumeCmd(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            RemoveVolumeCmd command = mock(RemoveVolumeCmd.class);
            when(command.exec()).thenAnswer(ignored -> {
                events.add("remove volume " + name);
                dockerVolumes.remove(name);
                return null;
            });
            return command;
        });
    }

    @Test
    void aVolumeIsPluggedThroughItsOwnNbdHelperAfterItsBackingFileIsReady() {
        stubExecs(command -> 0L);

        volumes.plug(volume(), instance());

        // The backing file at the volume's size (the store, run once), the NBD helper, then the hot-plug in the
        // guest's emulator; nothing is exec'd in any other container.
        assertEquals(List.of("store", "create",
                "/usr/local/bin/floci-vm-control --timeout 30 attach --slot 0 --port 10810 --export " + VOLUME
                        + " --serial vol0123456789abcdef0"), events);
        verify(builder).withCmd(List.of("-I", "-B", "-c", Ec2GuestVmVolumes.STORE_SCRIPT, VOLUME, "20"));
        // The volume's own named volume, created labelled as this emulator's before the store runs.
        verify(lifecycle).ensureVolume(eq(volumes.ebsVolumeName(VOLUME)), argThat(labels ->
                VOLUME.equals(labels.get(Ec2GuestVmVolumes.EBS_VOLUME_LABEL))
                        && ContainerStorageHelper.ownerIdentity(config).equals(
                        labels.get(ContainerStorageHelper.OWNER_LABEL))));
        verify(lifecycle).startCreated(startsWith("store-"), any());
        verify(lifecycle).removeIfExistsStrict(startsWith("store-"));
        verify(docker).execCreateCmd(GUEST);
        verify(docker, never()).execCreateCmd(startsWith("store-"));
    }

    @Test
    void aStoreThatFailsLeavesTheVolumeUnpluggedAndIsRemovedAnyway() {
        stubExecs(command -> 0L);
        storeStatus = 3;

        assertThrows(AwsException.class, () -> volumes.plug(volume(), instance()));

        assertEquals(List.of("store"), events);
        verify(lifecycle).removeIfExistsStrict(startsWith("store-"));
        verify(lifecycle, never()).createAndStart(any(ContainerSpec.class));
    }

    @Test
    void theNbdHelperServesOnLoopbackInTheGuestsNamespaceWithNothingElse() throws Exception {
        ContainerSpec spec = volumes.nbdSpec(volume(), instance(), IMAGE, NETNS, 3);

        assertEquals(new ContainerSpec(IMAGE).image(), spec.image());
        verify(builder).withUser("65534:65534");
        verify(builder).withCapDrop("ALL");
        verify(builder).withNoNewPrivileges();
        verify(builder).withNetworkMode(NETNS);
        verify(builder).withEntrypoint(List.of("/usr/bin/qemu-nbd"));
        verify(builder).withCmd(List.of("--bind", "127.0.0.1", "--port", "10813", "--export-name", VOLUME,
                "--format", "raw", "--persistent", "--shared", "1", "/volume/disk.raw"));
        // Its own backing file only, as a subpath of the volumes' named volume: never the whole store.
        // Its own volume's named volume, whole, and nothing else: it can reach no other volume.
        verify(builder).withNamedVolume(volumes.ebsVolumeName(VOLUME), "/volume");
        verify(builder, never()).withMount(any());
        verify(builder).withReadonlyRootfs();
        verify(builder, never()).withPrivileged(anyBoolean());
        verify(builder, never()).withCapAdd(anyString());
        verify(builder, never()).withDevice(anyString(), anyString(), anyString());
        verify(builder, never()).withBind(anyString(), anyString());
        verify(builder, never()).withPortBinding(anyInt(), anyInt());
        verify(builder, never()).withExposedPort(anyInt());
        verify(builder).withLabels(Map.of(Ec2GuestVmVolumes.NBD_INSTANCE_LABEL, "i-guest",
                Ec2GuestVmVolumes.NBD_VOLUME_LABEL, VOLUME, Ec2GuestVmVolumes.NBD_SLOT_LABEL, "3"));
        // Run from the guest VM image, it carries none of its guest labels: Floci never takes it for a guest VM.
        verify(builder).withLabels(Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "false",
                Ec2ContainerManager.GUEST_AGENT_LABEL, "none", Ec2GuestVmVolumes.VOLUMES_LABEL, "none"));
    }

    @Test
    void theStoreIsRootWithoutAnyCapabilityOnAReadOnlyRootWithNoNetworkInTheHelpersGroup() {
        volumes.storeSpec(IMAGE, VOLUME, 20);

        verify(builder).withUser("0:0");
        verify(builder).withGroupAdd("65534");
        verify(builder).withCapDrop("ALL");
        verify(builder).withNoNewPrivileges();
        verify(builder).withReadonlyRootfs();
        verify(builder).withNetworkMode("none");
        verify(builder).withEntrypoint(List.of("/usr/bin/python3"));
        verify(builder).withNamedVolume(volumes.ebsVolumeName(VOLUME), "/volume");
        verify(builder, never()).withMount(any());
        verify(builder, never()).withPrivileged(anyBoolean());
        verify(builder, never()).withCapAdd(anyString());
        verify(builder, never()).withBind(anyString(), anyString());
        verify(builder, never()).withName(anyString());
    }

    /** The store's own program, run here on a directory of the test's, its group the test user's own. */
    @Test
    void theStoreTouchesOnlyARegularDiskFileDirectlyUnderTheVolumesRootNeverThroughALink(@TempDir Path root)
            throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/python3")), "python3 is not installed on this host");
        Path file = root.resolve("disk.raw");

        assertEquals(0, store(root, VOLUME, "1"));
        assertTrue(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS));
        assertEquals(1024L * 1024 * 1024, Files.size(file));
        assertEquals("rw-rw----", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        // Grown, never shrunk.
        assertEquals(0, store(root, VOLUME, "2"));
        assertEquals(2L * 1024 * 1024 * 1024, Files.size(file));
        assertEquals(0, store(root, VOLUME, "1"));
        assertEquals(2L * 1024 * 1024 * 1024, Files.size(file));
        // A second link to the file: refused, not chmod'ed through.
        Path other = root.resolve("other");
        Files.createLink(other, file);
        assertEquals(3, store(root, VOLUME, "2"));
        Files.delete(other);
        // A link in its place: refused, its target untouched.
        Files.delete(file);
        Path target = Files.writeString(root.resolve("target"), "keep");
        Files.createSymbolicLink(file, target);
        assertNotEquals(0, store(root, VOLUME, "1"));
        assertEquals("keep", Files.readString(target));
        Files.delete(file);

        for (List<String> bad : List.of(List.of("vol-../../etc", "1"), List.of(VOLUME, "0"),
                List.of(VOLUME, String.valueOf(Ec2GuestVmVolumes.MAX_SIZE_GIB + 1)), List.of(VOLUME))) {
            assertEquals(2, store(root, bad.toArray(String[]::new)), bad.toString());
        }
        // A volume root its group or others could write to, where a link could have been planted: nothing is done.
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwxr-x"));
        assertEquals(4, store(root, VOLUME, "1"));
        assertFalse(Files.exists(file, LinkOption.NOFOLLOW_LINKS));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private static int store(Path root, String... arguments) throws Exception {
        String script = Ec2GuestVmVolumes.STORE_SCRIPT.replace("ROOT = '/volume'", "ROOT = '" + root + "'")
                .replace("root.st_uid != 0", "root.st_uid != os.getuid()")
                .replace("os.fchown(fd, -1, 65534)", "os.fchown(fd, -1, os.getgid())");
        List<String> command = new ArrayList<>(List.of("/usr/bin/python3", "-I", "-B", "-c", script));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue();
    }

    /** A deleted volume's own named volume goes, with its data, once it is confirmed this emulator's. */
    @Test
    void aDeletedVolumesOwnDockerVolumeIsRemovedAndConfirmedGoneAndAForeignOneIsLeft() {
        assertTrue(volumes.deleteBackingFile(VOLUME));
        assertEquals(List.of("remove volume " + volumes.ebsVolumeName(VOLUME)), events);
        assertTrue(volumes.deleteBackingFile(VOLUME), "a volume already gone is done");

        dockerVolumes.put(volumes.ebsVolumeName(VOLUME), Map.of(ContainerStorageHelper.OWNER_LABEL, "another"));
        assertFalse(volumes.deleteBackingFile(VOLUME));
        assertTrue(dockerVolumes.containsKey(volumes.ebsVolumeName(VOLUME)));
        // Nothing runs to delete: no store, no image needed.
        verify(lifecycle, never()).create(any(ContainerSpec.class));
    }

    /**
     * A helper spec mounts exactly its one volume's Docker volume, at /volume, and nothing else: no other mount, no bind,
     * whatever the container builder might add by default (review N1).
     */
    @Test
    void aHelperSpecMountsExactlyItsOwnVolumeAndNothingElse() {
        String own = volumes.ebsVolumeName(VOLUME);
        for (ContainerSpec spec : List.of(volumes.nbdSpec(volume(), instance(), IMAGE, NETNS, 0),
                volumes.storeSpec(IMAGE, VOLUME, 20))) {
            assertEquals(1, spec.mounts().size(), spec.mounts().toString());
            assertEquals(own, spec.mounts().getFirst().getSource());
            assertEquals("/volume", spec.mounts().getFirst().getTarget());
            assertEquals(MountType.VOLUME, spec.mounts().getFirst().getType());
            assertTrue(spec.binds().isEmpty(), spec.binds().toString());
        }
        Mount mount = new Mount().withType(MountType.VOLUME).withSource(own).withTarget("/volume");
        Ec2GuestVmVolumes.requireOnlyOwnVolume(List.of(mount), List.of(), own);
        for (List<Mount> wrong : List.of(List.<Mount>of(), List.of(mount, new Mount().withType(MountType.TMPFS)
                        .withTarget("/tmp")), List.of(new Mount().withType(MountType.VOLUME).withSource("other")
                        .withTarget("/volume")), List.of(new Mount().withType(MountType.VOLUME).withSource(own)
                        .withTarget("/volumes")), List.of(new Mount().withType(MountType.BIND).withSource(own)
                        .withTarget("/volume")))) {
            assertThrows(IllegalStateException.class, () -> Ec2GuestVmVolumes.requireOnlyOwnVolume(wrong, List.of(),
                    own), wrong.toString());
        }
        assertThrows(IllegalStateException.class, () -> Ec2GuestVmVolumes.requireOnlyOwnVolume(List.of(mount),
                List.of(new Bind("/etc/pki", new com.github.dockerjava.api.model.Volume("/etc/pki"))), own));
    }

    /** A volume whose storage a container still holds is refused clearly, and nothing is deleted (review N2). */
    @Test
    void aDeleteWhoseDockerVolumeIsStillInUseIsRefusedAsVolumeInUse() {
        when(docker.removeVolumeCmd(anyString())).thenAnswer(invocation -> {
            RemoveVolumeCmd command = mock(RemoveVolumeCmd.class);
            when(command.exec()).thenThrow(new ConflictException("volume is in use", null));
            return command;
        });

        AwsException inUse = assertThrows(AwsException.class, () -> volumes.deleteBackingFile(VOLUME));

        assertEquals("VolumeInUse", inUse.getErrorCode());
        assertTrue(dockerVolumes.containsKey(volumes.ebsVolumeName(VOLUME)));
    }

    /** Asked before a delete removes anything: a stopped container holds the volume too, and nothing is removed. */
    @Test
    void aVolumeAContainerStillHasIsRefusedBeforeItsDeleteAndOneOfAnotherOwnerIsNotAsked() {
        volumes.requireUnused(VOLUME);

        helpers.add(mock(Container.class));
        AwsException inUse = assertThrows(AwsException.class, () -> volumes.requireUnused(VOLUME));

        assertEquals("VolumeInUse", inUse.getErrorCode());
        ListContainersCmd list = docker.listContainersCmd();
        verify(list, times(2)).withShowAll(true);
        verify(list, times(2)).withVolumeFilter(List.of(volumes.ebsVolumeName(VOLUME)));
        assertEquals(List.of(), events);

        dockerVolumes.put(volumes.ebsVolumeName(VOLUME), Map.of(ContainerStorageHelper.OWNER_LABEL, "another"));
        volumes.requireUnused(VOLUME);
        dockerVolumes.clear();
        volumes.requireUnused(VOLUME);
    }

    /**
     * Docker Engine API 1.44 accepts {@code VolumeOptions.Subpath} and ignores it, mounting the whole volume: a helper
     * spec whose mount carries any option docker-java doesn't model is refused (as observed on a KVM host).
     */
    @Test
    void aHelperMountCarryingVolumeOptionsDockerMayIgnoreIsRefused() {
        VolumeOptions subpath = new VolumeOptions() {
            @JsonProperty("Subpath")
            public String subpath() {
                return VOLUME;
            }
        };
        assertThrows(IllegalStateException.class, () -> Ec2GuestVmVolumes.refuseSubpath(List.of(
                new Mount().withType(MountType.VOLUME).withSource("v").withTarget("/t").withVolumeOptions(subpath))));
        Ec2GuestVmVolumes.refuseSubpath(List.of(new Mount().withType(MountType.VOLUME).withSource("v").withTarget("/t")
                .withVolumeOptions(new VolumeOptions().withNoCopy(true))));
        Ec2GuestVmVolumes.refuseSubpath(List.of());
    }

    @Test
    void aVolumeTakesTheLowestFreeSlotAndAGuestTakesEightAtMost() {
        stubExecs(command -> 0L);
        for (int slot : new int[]{0, 1, 3}) {
            helpers.add(helper(slot));
        }
        volumes.plug(volume(), instance());
        assertTrue(events.getLast().contains("--slot 2 --port 10812"), events.getLast());

        helpers.clear();
        for (int slot = 0; slot < Ec2GuestVmVolumes.SLOTS; slot++) {
            helpers.add(helper(slot));
        }
        containers.remove(helperName());
        AwsException full = assertThrows(AwsException.class, () -> volumes.plug(volume(), instance()));
        assertEquals("AttachmentLimitExceeded", full.getErrorCode());
    }

    @Test
    void aGuestThatDoesNotReleaseTheDiskKeepsTheVolumeAndItsHelper() {
        containers.put(helperName(), inspected("nbd-1", helperLabels("4"), NETNS, true));
        stubExecs(command -> 124L);

        AwsException busy = assertThrows(AwsException.class, () -> volumes.unplug(volume(), instance(), true));

        assertEquals("IncorrectState", busy.getErrorCode());
        assertEquals(List.of("/usr/local/bin/floci-vm-control --timeout 30 detach --slot 4"), events);
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
    }

    @Test
    void aReleasedDisksHelperIsRemovedAndConfirmedGone() {
        containers.put(helperName(), inspected("nbd-1", helperLabels("4"), NETNS, true));
        stubExecs(command -> 0L);
        doAnswer(invocation -> {
            containers.remove("nbd-1");
            containers.remove(helperName());
            return null;
        }).when(lifecycle).removeIfExistsStrict("nbd-1");

        volumes.unplug(volume(), instance(), true);

        InOrder order = inOrder(docker, lifecycle);
        order.verify(docker).execCreateCmd(GUEST);
        order.verify(lifecycle).removeIfExistsStrict("nbd-1");
        order.verify(docker).inspectContainerCmd("nbd-1");
    }

    @Test
    void aStoppedOrTerminatedGuestOnlyHasItsHelperRemoved() {
        containers.put(helperName(), inspected("nbd-1", helperLabels("0"), NETNS, false));
        doAnswer(invocation -> {
            containers.remove("nbd-1");
            return null;
        }).when(lifecycle).removeIfExistsStrict("nbd-1");

        volumes.unplug(volume(), instance(), false);

        verify(docker, never()).execCreateCmd(anyString());
        verify(lifecycle).removeIfExistsStrict("nbd-1");
    }

    /** A container holding the helper's name that this emulator did not create is neither used nor removed. */
    @Test
    void aHelperNameHeldByAnotherEmulatorsContainerIsRefusedAndKept() {
        containers.put(helperName(), inspected("nbd-1", Map.of(ContainerStorageHelper.OWNER_LABEL, "another",
                Ec2GuestVmVolumes.NBD_INSTANCE_LABEL, "i-guest", Ec2GuestVmVolumes.NBD_SLOT_LABEL, "4"), NETNS, true));

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> volumes.unplug(volume(), instance(), true));

        assertTrue(refused.getMessage().contains("is not this emulator's"), refused.getMessage());
        verify(docker, never()).execCreateCmd(anyString());
        verify(lifecycle, never()).removeIfExistsStrict(anyString());
        assertTrue(containers.containsKey(helperName()));
    }

    @Test
    void onlyAGuestVmImageThatTakesVolumesOverNbdAndNamedVolumeStorageAreSupported() {
        assertTrue(volumes.supports(GUEST));
        containers.put("plain-vm", inspected("plain-vm", Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "true"), NETNS,
                true));
        assertFalse(volumes.supports("plain-vm"));
        assertFalse(volumes.supports("gone"));
        assertFalse(volumes.supports(null));
        when(config.storage().hostPersistentPath()).thenReturn("/srv/floci");
        assertFalse(volumes.supports(GUEST), "a host bind is never mounted into a helper");
    }

    /** Before any container exists, a launch asks the image itself whether its emulator takes volumes (G4c-2). */
    @Test
    void anImageSaysWhetherItsGuestVmTakesVolumes() {
        Map<String, Map<String, String>> imageLabels = Map.of("guest:nbd", Map.of(Ec2GuestVmVolumes.VOLUMES_LABEL, "nbd"),
                "guest:plain", Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "true"));
        when(docker.inspectImageCmd(anyString())).thenAnswer(invocation -> {
            String image = invocation.getArgument(0);
            InspectImageCmd command = mock(InspectImageCmd.class);
            when(command.exec()).thenAnswer(ignored -> {
                if (!imageLabels.containsKey(image)) {
                    throw new NotFoundException("No such image: " + image);
                }
                InspectImageResponse response = mock(InspectImageResponse.class);
                ContainerConfig imageConfig = mock(ContainerConfig.class);
                when(imageConfig.getLabels()).thenReturn(imageLabels.get(image));
                when(response.getConfig()).thenReturn(imageConfig);
                return response;
            });
            return command;
        });

        assertTrue(volumes.supportsImage("guest:nbd"));
        assertFalse(volumes.supportsImage("guest:plain"));
        assertFalse(volumes.supportsImage("guest:missing"));
        assertFalse(volumes.supportsImage(null));
        when(config.storage().hostPersistentPath()).thenReturn("/srv/floci");
        assertFalse(volumes.supportsImage("guest:nbd"), "a host bind is never mounted into a helper");
    }

    @Test
    void theSerialIsTheVolumeIdWithoutItsDashAndAnOddIdIsRefused() {
        assertEquals("vol0123456789abcdef0", Ec2GuestVmVolumes.serial(VOLUME));
        assertEquals(20, Ec2GuestVmVolumes.serial(VOLUME).length());
        for (String bad : new String[]{"vol-../x", "volume", "vol-XYZ12345", null}) {
            assertThrows(AwsException.class, () -> Ec2GuestVmVolumes.serial(bad));
        }
    }

    /** Labels of an NBD helper this emulator started: its owner identity, the instance it serves and its slot. */
    private Map<String, String> helperLabels(String slot) {
        return Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config),
                Ec2GuestVmVolumes.NBD_INSTANCE_LABEL, "i-guest", Ec2GuestVmVolumes.NBD_SLOT_LABEL, slot);
    }

    private String helperName() {
        return ContainerStorageHelper.resourceName(config, "ec2", null,
                VOLUME + "-nbd");
    }

    private Volume volume() {
        Volume volume = new Volume();
        volume.setVolumeId(VOLUME);
        volume.setSize(20);
        volume.setRegion("us-east-1");
        return volume;
    }

    private static Instance instance() {
        Instance instance = new Instance();
        instance.setInstanceId("i-guest");
        instance.setDockerContainerId(GUEST);
        instance.setOwnerId("000000000000");
        return instance;
    }

    private static Container helper(int slot) {
        Container helper = mock(Container.class);
        when(helper.getLabels()).thenReturn(Map.of(Ec2GuestVmVolumes.NBD_SLOT_LABEL, String.valueOf(slot)));
        when(helper.getId()).thenReturn("nbd-" + slot);
        return helper;
    }

    private static InspectContainerResponse inspected(String id, Map<String, String> labels, String networkMode,
                                                      boolean running) {
        InspectContainerResponse response = mock(InspectContainerResponse.class, RETURNS_DEEP_STUBS);
        when(response.getId()).thenReturn(id);
        when(response.getImageId()).thenReturn(IMAGE);
        ContainerConfig containerConfig = mock(ContainerConfig.class);
        when(containerConfig.getLabels()).thenReturn(labels);
        when(response.getConfig()).thenReturn(containerConfig);
        HostConfig host = mock(HostConfig.class);
        when(host.getNetworkMode()).thenReturn(networkMode);
        when(response.getHostConfig()).thenReturn(host);
        when(response.getState().getRunning()).thenReturn(running);
        return response;
    }

    /** Answers every exec with the exit code {@code exitCode} gives its command, recording the command. */
    private void stubExecs(ToLongFunction<String[]> exitCode) {
        Map<String, Long> exits = new ConcurrentHashMap<>();
        AtomicInteger ids = new AtomicInteger();
        when(docker.execCreateCmd(anyString())).thenAnswer(ignored -> {
            ExecCreateCmd create = mock(ExecCreateCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
            List<String[]> command = new ArrayList<>(1);
            when(create.withCmd(any(String[].class))).thenAnswer(invocation -> {
                Object[] args = invocation.getArguments();
                command.add(args.length == 1 && args[0] instanceof String[] array
                        ? array : Arrays.copyOf(args, args.length, String[].class));
                return create;
            });
            when(create.exec()).thenAnswer(invocation -> {
                String id = "exec-" + ids.incrementAndGet();
                events.add(String.join(" ", command.getFirst()));
                exits.put(id, exitCode.applyAsLong(command.getFirst()));
                ExecCreateCmdResponse response = mock(ExecCreateCmdResponse.class);
                when(response.getId()).thenReturn(id);
                return response;
            });
            return create;
        });
        when(docker.execStartCmd(anyString())).thenAnswer(invocation -> {
            ExecStartCmd start = mock(ExecStartCmd.class, withSettings().defaultAnswer(RETURNS_SELF));
            when(start.exec(any())).thenAnswer(started -> {
                ResultCallback<Frame> callback = started.getArgument(0);
                callback.onComplete();
                return callback;
            });
            return start;
        });
        when(docker.inspectExecCmd(anyString())).thenAnswer(invocation -> {
            String id = invocation.getArgument(0);
            InspectExecCmd inspect = mock(InspectExecCmd.class);
            InspectExecResponse response = mock(InspectExecResponse.class);
            when(response.getExitCodeLong()).thenReturn(exits.get(id));
            when(inspect.exec()).thenReturn(response);
            return inspect;
        });
    }
}
