package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.exception.ConflictException;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Container;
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
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.core.docker.ContainerExec;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * EBS volumes of a guest VM, without a device, a loop or a privileged helper in Floci's hands. Each attached volume's
 * backing file, in a Docker volume of its own, is served by its own NBD helper: {@code qemu-nbd} on
 * {@code 127.0.0.1} in the instance's network namespace, which only the instance's own emulator shares (the guest
 * itself reaches none of its loopback). The emulator hot-plugs that export as a virtio disk whose serial is the volume
 * ID without its dash, into one of its PCIe root ports ({@code floci-vm-control}), so the guest sees
 * {@code /dev/disk/by-id/virtio-vol…}. Backing files are made group-writable for the helpers' user by a one-shot store
 * with no capability. Every helper runs with no capability, no new privileges, a read-only root and the one volume's
 * own Docker volume only.
 */
@ApplicationScoped
public class Ec2GuestVmVolumes {

    private static final Logger LOG = Logger.getLogger(Ec2GuestVmVolumes.class);

    /** The image label by which a guest VM image says its emulator takes volumes this way. */
    static final String VOLUMES_LABEL = "io.floci.ec2.guest-volumes";
    static final String NBD = "nbd";
    /** The emulator-control client a guest VM image with {@link #VOLUMES_LABEL} {@code nbd} provides. */
    static final String CONTROL = "/usr/local/bin/floci-vm-control";
    static final String QEMU_NBD = "/usr/bin/qemu-nbd";
    /** The guest VM's PCIe root ports, one data volume each. */
    static final int SLOTS = 8;
    static final int FIRST_PORT = 10810;
    static final String NBD_INSTANCE_LABEL = "io.floci.ec2.nbd.instance";
    static final String NBD_VOLUME_LABEL = "io.floci.ec2.nbd.volume";
    static final String NBD_SLOT_LABEL = "io.floci.ec2.nbd.slot";
    static final String STORE = "guest-volume-store";
    /** The user of the guest VM containers and of the NBD helpers, which owns no backing file but can write them. */
    static final String GUEST_USER = "65534";
    private static final int CONTROL_SECONDS = 30;
    private static final int STORE_SECONDS = 60;
    /** The largest volume, in GiB, a backing file is made or grown to: EBS's largest. */
    static final int MAX_SIZE_GIB = 65536;
    /** Where a helper mounts the one volume's own named volume, and the backing file in it. */
    static final String VOLUME_MOUNT = "/volume";
    static final String DISK = VOLUME_MOUNT + "/disk.raw";
    /** The label of a volume's own named volume, naming the EBS volume it holds. */
    static final String EBS_VOLUME_LABEL = "io.floci.ec2.ebs-volume";
    /**
     * The store's only program, run once per operation on the volume's own named volume, with a validated volume ID:
     * it opens {@code disk.raw} directly under that volume's root without following a link (creating it when missing),
     * refuses anything but a regular file with one link, grows it to the volume's size (never shrinks it) and gives it
     * the helpers' group, read-write. Every check and change is on the open file. Nothing is done when the volume's
     * root is not root's alone (a directory not writable by its group or others).
     */
    static final String STORE_SCRIPT = String.join("\n",
            "import os, re, stat, sys",
            "if len(sys.argv) != 3 or not re.fullmatch(r'vol-[0-9a-f]{8,17}', sys.argv[1]):",
            "    sys.exit(2)",
            "size = int(sys.argv[2])",
            "if not 1 <= size <= " + MAX_SIZE_GIB + ":",
            "    sys.exit(2)",
            "ROOT = '" + VOLUME_MOUNT + "'",
            "root = os.lstat(ROOT)",
            "if not stat.S_ISDIR(root.st_mode) or root.st_uid != 0 or root.st_mode & 0o022:",
            "    sys.exit(4)",
            "fd = os.open(ROOT + '/disk.raw', os.O_RDWR | os.O_CREAT | os.O_NOFOLLOW | os.O_CLOEXEC, 0o600)",
            "st = os.fstat(fd)",
            "if not stat.S_ISREG(st.st_mode) or st.st_nlink != 1:",
            "    sys.exit(3)",
            "if st.st_size < size * 1024 ** 3:",
            "    os.ftruncate(fd, size * 1024 ** 3)",
            "os.fchown(fd, -1, " + GUEST_USER + ")",
            "os.fchmod(fd, 0o660)");

    /**
     * The helpers run from a guest VM image, whose labels they would otherwise carry: they are no guest VM, and no
     * guest agent or volume support is behind them.
     */
    static final Map<String, String> NOT_A_GUEST = Map.of(Ec2ContainerManager.GUEST_VM_LABEL, "false",
            Ec2ContainerManager.GUEST_AGENT_LABEL, "none", VOLUMES_LABEL, "none");

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final EmulatorConfig config;

    @Inject
    public Ec2GuestVmVolumes(DockerClient dockerClient, ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager, EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.config = config;
    }

    /**
     * Whether volumes can be attached to the guest VM booted by {@code containerId}: its image says its emulator takes
     * them over NBD, and Floci keeps backing files in a named volume, which a helper can mount without a host bind.
     */
    public boolean supports(String containerId) {
        if (containerId == null || !ContainerStorageHelper.isNamedVolumeMode(config)) {
            return false;
        }
        try {
            return NBD.equals(labels(dockerClient.inspectContainerCmd(containerId).exec()).get(VOLUMES_LABEL));
        } catch (NotFoundException gone) {
            return false;
        }
    }

    /**
     * Whether a guest VM booted from {@code image} can be given volumes, before any container of it exists: as
     * {@link #supports(String)}, by the image's own label. An image Docker doesn't hold yet is not known to.
     */
    public boolean supportsImage(String image) {
        if (image == null || !ContainerStorageHelper.isNamedVolumeMode(config)) {
            return false;
        }
        try {
            InspectImageResponse inspect = dockerClient.inspectImageCmd(image).exec();
            Map<String, String> labels = inspect == null || inspect.getConfig() == null ? null
                    : inspect.getConfig().getLabels();
            return labels != null && NBD.equals(labels.get(VOLUMES_LABEL));
        } catch (NotFoundException missing) {
            return false;
        }
    }

    /**
     * Plugs {@code volume}, attached to {@code instance}, into its running guest: its backing file at the volume's size,
     * its NBD helper, then the hot-plug. Done again after the guest's emulator restarts; each step is idempotent.
     */
    public synchronized void plug(Volume volume, Instance instance) {
        String containerId = instance.getDockerContainerId();
        InspectContainerResponse guest = dockerClient.inspectContainerCmd(containerId).exec();
        String image = guest.getImageId();
        String networkMode = guest.getHostConfig() == null ? null : guest.getHostConfig().getNetworkMode();
        if (networkMode == null || !networkMode.startsWith("container:")) {
            throw failure(volume, instance, "the guest has no network namespace of its own to serve the volume in");
        }
        ensureEbsVolume(volume, instance);
        ensureBackingFile(volume, image);
        int slot = ensureNbdHelper(volume, instance, image, networkMode);
        String[] attach = {CONTROL, "--timeout", String.valueOf(CONTROL_SECONDS), "attach", "--slot",
                String.valueOf(slot), "--port", String.valueOf(FIRST_PORT + slot), "--export", volume.getVolumeId(),
                "--serial", serial(volume.getVolumeId())};
        ContainerExec.Result plugged = ContainerExec.run(dockerClient, containerId, attach, CONTROL_SECONDS + 10);
        if (plugged.exitCode() != 0) {
            throw failure(volume, instance, "the guest's emulator did not plug it: " + plugged.summary());
        }
        LOG.infov("Plugged volume {0} into guest VM {1} at slot {2}", volume.getVolumeId(), instance.getInstanceId(),
                slot);
    }

    /**
     * Unplugs {@code volume} from {@code instance}: when its guest runs, the guest releases the disk first; a guest that
     * does not within the timeout keeps it, and the detach fails. Then its NBD helper is removed, and confirmed gone.
     */
    public synchronized void unplug(Volume volume, Instance instance, boolean guestRunning) {
        String helperName = helperName(volume.getVolumeId());
        Optional<InspectContainerResponse> helper = inspect(helperName);
        if (helper.isEmpty()) {
            return;
        }
        requireOwned(helper.get());
        Map<String, String> helperLabels = labels(helper.get());
        String containerId = instance.getDockerContainerId();
        if (guestRunning && containerId != null && lifecycleManager.isContainerRunning(containerId)) {
            String[] detach = {CONTROL, "--timeout", String.valueOf(CONTROL_SECONDS), "detach", "--slot",
                    helperLabels.getOrDefault(NBD_SLOT_LABEL, "")};
            ContainerExec.Result released = ContainerExec.run(dockerClient, containerId, detach, CONTROL_SECONDS + 10);
            if (released.exitCode() != 0) {
                throw new AwsException("IncorrectState", "Volume " + volume.getVolumeId() + " is still in use by guest"
                        + " VM " + instance.getInstanceId() + ": " + released.summary(), 400);
            }
        }
        removeConfirmed(helper.get().getId());
    }

    /** Removes every NBD helper of {@code instance}, whose guest is gone: a terminated instance's. */
    public synchronized void removeAll(Instance instance) {
        for (Container helper : helpersOf(instance.getInstanceId())) {
            if (FlociOwnership.owns(config, helper.getLabels())) {
                removeConfirmed(helper.getId());
            }
        }
    }

    /**
     * Removes {@code volumeId}'s own named volume, and with it its backing file, once it is confirmed this Floci's and
     * that volume's; whether it is gone. Nothing runs to do it, so it never waits on an image. A volume of another
     * owner is never removed: false, and a warning.
     */
    public synchronized boolean deleteBackingFile(String volumeId) {
        String name = ebsVolumeName(volumeId);
        Optional<InspectVolumeResponse> existing = inspectVolume(name);
        if (existing.isEmpty()) {
            return true;
        }
        if (!isOwn(existing.get(), volumeId)) {
            LOG.warnv("Docker volume {0} is not this emulator''s volume {1}: it is left alone", name, volumeId);
            return false;
        }
        try {
            dockerClient.removeVolumeCmd(name).exec();
        } catch (ConflictException inUse) {
            throw stillUsed(volumeId);
        }
        if (inspectVolume(name).isPresent()) {
            throw new IllegalStateException("Docker volume " + name + " of volume " + volumeId + " is still present");
        }
        return true;
    }

    /**
     * Refuses, as {@link #deleteBackingFile} would, a volume whose named volume a container still has, running or not:
     * for a delete that has more to remove than this file, asked before it removes anything.
     */
    public synchronized void requireUnused(String volumeId) {
        String name = ebsVolumeName(volumeId);
        if (inspectVolume(name).filter(existing -> isOwn(existing, volumeId)).isPresent()
                && !dockerClient.listContainersCmd().withShowAll(true).withVolumeFilter(List.of(name)).exec()
                        .isEmpty()) {
            throw stillUsed(volumeId);
        }
    }

    /** A container still holds the volume: a helper left behind, or one this Floci doesn't know. Nothing is deleted. */
    private static AwsException stillUsed(String volumeId) {
        return new AwsException("VolumeInUse", "Volume " + volumeId + " cannot be deleted: its storage is still"
                + " used by a container", 400);
    }

    private Optional<InspectVolumeResponse> inspectVolume(String name) {
        try {
            return Optional.of(dockerClient.inspectVolumeCmd(name).exec());
        } catch (NotFoundException gone) {
            return Optional.empty();
        }
    }

    private boolean isOwn(InspectVolumeResponse existing, String volumeId) {
        Map<String, String> found = existing.getLabels() == null ? Map.of() : existing.getLabels();
        return FlociOwnership.owns(config, found) && volumeId.equals(found.get(EBS_VOLUME_LABEL));
    }

    /** The serial a volume's disk carries: its ID without the dash, at most 20 characters as virtio allows. */
    static String serial(String volumeId) {
        requireVolumeId(volumeId);
        String serial = volumeId.replace("-", "");
        return serial.length() > 20 ? serial.substring(0, 20) : serial;
    }

    /** Refuses anything but a well-formed volume ID, which names files, volumes and containers. */
    static String requireVolumeId(String volumeId) {
        if (volumeId == null || !volumeId.matches("vol-[0-9a-f]{8,17}")) {
            throw new AwsException("InvalidVolume.NotFound", "The volume '" + volumeId + "' does not exist.", 400);
        }
        return volumeId;
    }

    /**
     * The volume's own named volume, which holds its backing file and nothing else, so that a helper mounting it can
     * reach no other volume. It is the guest VM path's alone: a container instance's loop device uses the shared
     * {@code ec2-volumes} store, so a volume's data does not carry between the two runtimes.
     */
    String ebsVolumeName(String volumeId) {
        return ContainerStorageHelper.dockerName(config, "ec2-ebs-" + requireVolumeId(volumeId));
    }

    private void ensureEbsVolume(Volume volume, Instance instance) {
        Map<String, String> volumeLabels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        volumeLabels.putAll(ContainerStorageHelper.resourceIdentityLabels("ec2", volume.getVolumeId(),
                instance.getOwnerId() != null ? instance.getOwnerId() : "default", volume.getRegion()));
        volumeLabels.putAll(FlociOwnership.labels(config, volumeLabels));
        volumeLabels.put(EBS_VOLUME_LABEL, volume.getVolumeId());
        lifecycleManager.ensureVolume(ebsVolumeName(volume.getVolumeId()), volumeLabels);
        if (!isOwn(dockerClient.inspectVolumeCmd(ebsVolumeName(volume.getVolumeId())).exec(), volume.getVolumeId())) {
            throw failure(volume, instance, "its Docker volume is not this emulator's");
        }
    }

    private void ensureBackingFile(Volume volume, String image) {
        int size = volume.getSize() > 0 ? volume.getSize() : 8;
        if (size > MAX_SIZE_GIB) {
            throw new AwsException("InvalidParameterValue", "Volume " + volume.getVolumeId() + " is larger than "
                    + MAX_SIZE_GIB + " GiB", 400);
        }
        int status = runStore(image, volume.getVolumeId(), size);
        if (status != 0) {
            throw new AwsException("InternalError", "Volume " + volume.getVolumeId()
                    + ": its backing file could not be prepared (the store exited " + status + ")", 500);
        }
    }

    /**
     * Runs the store once, to completion: created, so its ID is the one Docker made, started, waited for, then removed
     * by that ID and confirmed gone, whatever it did. It runs nothing but {@link #STORE_SCRIPT}. It is not kept: one
     * operation needs it for under a second, and nothing else may run in it.
     */
    private int runStore(String image, String volumeId, int sizeGib) {
        requireVolumeId(volumeId);
        ContainerSpec spec = storeSpec(image, volumeId, sizeGib);
        String containerId = lifecycleManager.create(spec);
        try {
            lifecycleManager.startCreated(containerId, spec);
            Integer status = dockerClient.waitContainerCmd(containerId).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(STORE_SECONDS, TimeUnit.SECONDS);
            return status == null ? -1 : status;
        } finally {
            removeConfirmed(containerId);
        }
    }

    /**
     * The store: root with no capability at all (an empty bounding set, no new privileges), so it can create and grow
     * files in the volumes' named volume it owns and give them the helpers' group, which it belongs to, and nothing a
     * capability would allow; a read-only root, no network, no other mount.
     */
    ContainerSpec storeSpec(String image, String volumeId, int sizeGib) {
        List<String> command = List.of("-I", "-B", "-c", STORE_SCRIPT, requireVolumeId(volumeId),
                String.valueOf(sizeGib));
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withUser("0:0")
                .withGroupAdd(GUEST_USER)
                .withCapDrop("ALL")
                .withNoNewPrivileges()
                .withReadonlyRootfs()
                .withNetworkMode("none")
                .withEntrypoint(List.of("/usr/bin/python3"))
                .withCmd(command)
                .withLabels(ContainerStorageHelper.defaultLabels(config))
                .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("ec2", STORE, "default", "global"))
                .withLabels(NOT_A_GUEST);
        // The one volume's own named volume, nothing else.
        builder.withNamedVolume(ebsVolumeName(volumeId), VOLUME_MOUNT);
        return requireOnlyOwnVolume(builder.build(), ebsVolumeName(volumeId));
    }

    /** The volume's NBD helper, started if it is not running in the guest's namespace already; its slot. */
    private int ensureNbdHelper(Volume volume, Instance instance, String image, String networkMode) {
        String name = helperName(volume.getVolumeId());
        Optional<InspectContainerResponse> existing = inspect(name);
        Integer keptSlot = null;
        if (existing.isPresent()) {
            Map<String, String> helperLabels = labels(existing.get());
            requireOwned(existing.get());
            boolean same = instance.getInstanceId().equals(helperLabels.get(NBD_INSTANCE_LABEL))
                    && existing.get().getHostConfig() != null
                    && networkMode.equals(existing.get().getHostConfig().getNetworkMode());
            if (same && Boolean.TRUE.equals(existing.get().getState().getRunning())) {
                return Integer.parseInt(helperLabels.get(NBD_SLOT_LABEL));
            }
            if (instance.getInstanceId().equals(helperLabels.get(NBD_INSTANCE_LABEL))) {
                keptSlot = Integer.valueOf(helperLabels.get(NBD_SLOT_LABEL));
            }
            removeConfirmed(existing.get().getId());
        }
        int slot = keptSlot != null ? keptSlot : freeSlot(volume, instance);
        lifecycleManager.createAndStart(nbdSpec(volume, instance, image, networkMode, slot));
        return slot;
    }

    private int freeSlot(Volume volume, Instance instance) {
        Set<Integer> used = new HashSet<>();
        for (Container helper : helpersOf(instance.getInstanceId())) {
            String slot = helper.getLabels() == null ? null : helper.getLabels().get(NBD_SLOT_LABEL);
            if (slot != null && slot.matches("[0-7]")) {
                used.add(Integer.parseInt(slot));
            }
        }
        for (int slot = 0; slot < SLOTS; slot++) {
            if (!used.contains(slot)) {
                return slot;
            }
        }
        throw new AwsException("AttachmentLimitExceeded", "Instance " + instance.getInstanceId() + " is a guest VM,"
                + " which takes at most " + SLOTS + " data volumes; volume " + volume.getVolumeId() + " is not attached.",
                400);
    }

    /**
     * The NBD helper of a volume: {@code qemu-nbd} serving its backing file on loopback in the guest's network namespace,
     * at the slot's port, as the guests' unprivileged user, with no capability, no new privileges and no other mount.
     */
    ContainerSpec nbdSpec(Volume volume, Instance instance, String image, String networkMode, int slot) {
        Map<String, String> helperLabels = new LinkedHashMap<>();
        helperLabels.put(NBD_INSTANCE_LABEL, instance.getInstanceId());
        helperLabels.put(NBD_VOLUME_LABEL, volume.getVolumeId());
        helperLabels.put(NBD_SLOT_LABEL, String.valueOf(slot));
        ContainerBuilder.Builder builder = containerBuilder.newContainer(image)
                .withName(helperName(volume.getVolumeId()))
                .withUser(GUEST_USER + ":" + GUEST_USER)
                .withCapDrop("ALL")
                .withNoNewPrivileges()
                .withReadonlyRootfs()
                .withNetworkMode(networkMode)
                .withEntrypoint(List.of(QEMU_NBD))
                .withCmd(List.of("--bind", "127.0.0.1", "--port", String.valueOf(FIRST_PORT + slot), "--export-name",
                        volume.getVolumeId(), "--format", "raw", "--persistent", "--shared", "1", DISK))
                .withLabels(ContainerStorageHelper.defaultLabels(config))
                .withLabels(ContainerStorageHelper.resourceIdentityLabels("ec2", volume.getVolumeId() + "-nbd",
                        instance.getOwnerId() != null ? instance.getOwnerId() : "default", volume.getRegion()))
                .withLabels(NOT_A_GUEST)
                .withLabels(Map.of(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config)))
                .withLabels(helperLabels);
        // Its own volume's named volume only: a helper can read and write no other volume.
        builder.withNamedVolume(ebsVolumeName(volume.getVolumeId()), VOLUME_MOUNT);
        return requireOnlyOwnVolume(builder.build(), ebsVolumeName(volume.getVolumeId()));
    }

    /**
     * Refuses a helper spec whose mounts carry volume options beyond docker-java's own, a {@code Subpath} above all:
     * Docker Engine API 1.44 accepts {@code VolumeOptions.Subpath} and ignores it, mounting the whole volume, so
     * isolation must never rest on it. The helpers mount whole named volumes, each one volume's own.
     */
    static ContainerSpec refuseSubpath(ContainerSpec spec) {
        refuseSubpath(spec.mounts());
        return spec;
    }

    /**
     * Refuses a helper spec that mounts anything but its one volume's own Docker volume at {@link #VOLUME_MOUNT}: a
     * default the container builder might add (a bind, a tmpfs, a CA bundle) would widen what the helper reaches.
     */
    static ContainerSpec requireOnlyOwnVolume(ContainerSpec spec, String volumeName) {
        requireOnlyOwnVolume(spec.mounts(), spec.binds(), volumeName);
        return spec;
    }

    static void requireOnlyOwnVolume(List<Mount> mounts, List<Bind> binds, String volumeName) {
        refuseSubpath(mounts);
        List<Mount> all = mounts == null ? List.of() : mounts;
        boolean own = all.size() == 1 && all.getFirst().getType() == MountType.VOLUME
                && volumeName.equals(all.getFirst().getSource()) && VOLUME_MOUNT.equals(all.getFirst().getTarget());
        if (!own || (binds != null && !binds.isEmpty())) {
            throw new IllegalStateException("A volume helper must mount only Docker volume " + volumeName + " at "
                    + VOLUME_MOUNT + ", not " + all.size() + " mount(s) and " + (binds == null ? 0 : binds.size())
                    + " bind(s)");
        }
    }

    static void refuseSubpath(List<Mount> mounts) {
        for (Mount mount : mounts == null ? List.<Mount>of() : mounts) {
            VolumeOptions options = mount.getVolumeOptions();
            if (options != null && options.getClass() != VolumeOptions.class) {
                throw new IllegalStateException("A volume helper's mount carries options Docker may ignore: "
                        + options.getClass().getSimpleName());
            }
        }
    }

    private String helperName(String volumeId) {
        requireVolumeId(volumeId);
        return ContainerStorageHelper.resourceName(config, "ec2", null, volumeId + "-nbd");
    }

    private List<Container> helpersOf(String instanceId) {
        List<Container> helpers = dockerClient.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(NBD_INSTANCE_LABEL, instanceId)).exec();
        return helpers == null ? List.of() : helpers;
    }

    private Optional<InspectContainerResponse> inspect(String nameOrId) {
        try {
            return Optional.ofNullable(dockerClient.inspectContainerCmd(nameOrId).exec());
        } catch (NotFoundException gone) {
            return Optional.empty();
        }
    }

    /** Removes a helper by its full ID and confirms Docker no longer knows it. */
    private void removeConfirmed(String containerId) {
        lifecycleManager.removeIfExistsStrict(containerId);
        if (inspect(containerId).isPresent()) {
            throw new IllegalStateException("Volume helper " + containerId + " is still present after its removal");
        }
    }

    /** Refuses a container of a helper's name that this Floci did not create: it is never reused or removed. */
    private void requireOwned(InspectContainerResponse container) {
        if (!FlociOwnership.owns(config, labels(container))) {
            throw new IllegalStateException("Container " + container.getId() + " holds a volume helper's name but is not"
                    + " this emulator's");
        }
    }

    private static Map<String, String> labels(InspectContainerResponse inspect) {
        Map<String, String> labels = inspect == null || inspect.getConfig() == null ? null
                : inspect.getConfig().getLabels();
        return labels == null ? Map.of() : labels;
    }

    private static AwsException failure(Volume volume, Instance instance, String reason) {
        return new AwsException("InternalError", "Volume " + volume.getVolumeId() + " could not be attached to guest VM "
                + instance.getInstanceId() + ": " + reason, 500);
    }
}
