package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectVolumeResponse;
import com.github.dockerjava.api.command.ListVolumesResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages backing files and block device attachments for EC2 EBS volumes.
 *
 * <p>EBS volumes are backed by raw files on persistent storage. When attached to a running
 * instance container (which runs privileged), a Linux kernel loop device is bound to the
 * backing file via a lightweight helper container, and the corresponding device node is
 * created inside the target container at the requested path.
 */
@ApplicationScoped
public class Ec2VolumeBlockDeviceManager implements ContainerTeardown, Resettable {

    private static final Logger LOG = Logger.getLogger(Ec2VolumeBlockDeviceManager.class);
    private static final String HELPER_NETWORK_MODE = "none";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;
    /** A file system of 100 TiB, as large as the local disks of some types, takes 20 to 30 seconds to make. */
    private static final int LOCAL_DISK_TIMEOUT_SECONDS = 180;
    /** How long one answer of the Docker daemon to a ping is reused. */
    private static final long DOCKER_AVAILABILITY_TTL_NANOS = TimeUnit.SECONDS.toNanos(5);

    /** Where an instance finds its local disk. */
    static final String LOCAL_DISK_DEVICE = "/dev/nvme1n1";

    /** The helper image Floci builds itself, from {@link #HELPER_DOCKERFILE}, when it is the one configured. */
    static final String LOCAL_HELPER_IMAGE = "floci/ec2-volume-helper:local";
    static final String HELPER_DOCKERFILE = "/docker/ec2-volume-helper.Dockerfile";
    /**
     * That Dockerfile's base, the helper when the build fails: volumes keep working, snapshots hold no data, and a
     * launch of an image with its own data mounts fails, as the base cannot make their file system.
     */
    static final String HELPER_BASE_IMAGE =
            "alpine:3.21@sha256:bc21487101ae47172509130ee1092cc273a831968d64b617776d1f69c81e42ab";

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;
    private final LongSupplier nanoTime;

    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    /** Whether each helper container has zstd, asked once per container: its image does not change. */
    private final Map<String, Boolean> zstdByHelper = new ConcurrentHashMap<>();
    /**
     * Volume id to the container of the instance it is attached to, as EC2 reported it for the process shutdown; null
     * until it does, when which loop devices are in use is unknown.
     */
    private volatile Map<String, String> attachedAtShutdown;
    /** The volumes EC2 has records of, as it reported them for a teardown or a reset. */
    private volatile Set<String> storedVolumes = Set.of();
    /** The files of these records and what was in {@link #undeletedFiles} then, but for {@link #seededFiles}. */
    private volatile Set<String> storedFiles = Set.of();
    /** Whether these records end with the process, as EC2 reported it for its shutdown. */
    private volatile boolean forgottenAtShutdown;
    /** The files of the volumes, local disks and snapshots in seed files ({@link #seeded}). */
    private volatile Set<String> seededFiles = Set.of();
    /**
     * The files this process had the helper write and has not deleted, and those that a delete or a reset left behind.
     * A record may no longer name them.
     */
    private final Set<String> undeletedFiles = ConcurrentHashMap.newKeySet();

    /** Null outside CDI, as in tests that do not set it, where no instance sees counters of its own. */
    private Ec2OwnUsage ownUsage;

    private volatile Boolean dockerAvailableCached;
    private volatile long dockerAvailableCheckNanos;
    /** ID of the most recent helper this process created or adopted. */
    private String checkedHelperId;

    @Inject
    public Ec2VolumeBlockDeviceManager(DockerClient dockerClient,
                                       ContainerBuilder containerBuilder,
                                       ContainerLifecycleManager lifecycleManager,
                                       ContainerDetector containerDetector,
                                       EmulatorConfig config) {
        this(dockerClient, containerBuilder, lifecycleManager, containerDetector, config, System::nanoTime);
    }

    Ec2VolumeBlockDeviceManager(DockerClient dockerClient,
                                ContainerBuilder containerBuilder,
                                ContainerLifecycleManager lifecycleManager,
                                ContainerDetector containerDetector,
                                EmulatorConfig config,
                                LongSupplier nanoTime) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
        this.nanoTime = nanoTime;
    }

    @Inject
    void ownUsage(Ec2OwnUsage ownUsage) {
        this.ownUsage = ownUsage;
    }

    /**
     * Checks if volume block device support is configured and Docker is reachable.
     */
    public boolean isAvailable() {
        if (!isConfigured() || dockerClient == null || lifecycleManager == null) {
            return false;
        }
        long now = nanoTime.getAsLong();
        if (dockerAvailableCached != null && now - dockerAvailableCheckNanos < DOCKER_AVAILABILITY_TTL_NANOS) {
            return dockerAvailableCached;
        }
        try {
            dockerClient.pingCmd().exec();
            dockerAvailableCached = true;
        } catch (Exception e) {
            dockerAvailableCached = false;
        }
        dockerAvailableCheckNanos = now;
        return dockerAvailableCached;
    }

    private boolean isConfigured() {
        return config != null && config.services() != null && config.services().ec2() != null
                && config.services().ec2().volumeBlockDevices() && !config.services().ec2().mock();
    }

    /**
     * What the kernel has counted on {@code device}, a volume's loop device: the operations, the bytes they moved and
     * the milliseconds they took, the milliseconds with an operation under way, and the sum of what each operation under
     * way added to those. It counts on when the device gets another volume.
     */
    public record IoCounters(String device, long reads, long readBytes, long readMillis, long writes, long writtenBytes,
                             long writeMillis, long busyMillis, long queuedMillis) {

        private static final long SECTOR_BYTES = 512;

        /** Of a line of the kernel's, whose fields its documentation gives (block/stat). */
        private static IoCounters of(String device, String[] fields) {
            return new IoCounters(device, count(fields[0]), count(fields[2]) * SECTOR_BYTES, count(fields[3]),
                    count(fields[4]), count(fields[6]) * SECTOR_BYTES, count(fields[7]), count(fields[9]),
                    count(fields[10]));
        }

        private static long count(String field) {
            return Long.parseLong(field);
        }

        /** Whether this is a later reading of the same device. One that was made anew counts from 0 again. */
        public boolean follows(IoCounters earlier) {
            return device.equals(earlier.device) && reads >= earlier.reads && readBytes >= earlier.readBytes
                    && readMillis >= earlier.readMillis && writes >= earlier.writes
                    && writtenBytes >= earlier.writtenBytes && writeMillis >= earlier.writeMillis
                    && busyMillis >= earlier.busyMillis && queuedMillis >= earlier.queuedMillis;
        }

        /** What came after {@code earlier}, which this {@link #follows}. */
        public IoCounters since(IoCounters earlier) {
            return new IoCounters(device, reads - earlier.reads, readBytes - earlier.readBytes,
                    readMillis - earlier.readMillis, writes - earlier.writes, writtenBytes - earlier.writtenBytes,
                    writeMillis - earlier.writeMillis, busyMillis - earlier.busyMillis,
                    queuedMillis - earlier.queuedMillis);
        }
    }

    // Built-in commands alone: a host can have hundreds of loop devices, and a process for each file would cost more than
    // all the reading.
    private static final String IO_COUNTERS_SCRIPT = """
            for device in /sys/block/loop*; do
              { read -r file < "$device/loop/backing_file" && read -r counters < "$device/stat"; } 2>/dev/null || continue
              echo "${device##*/} ${file##*/} $counters"
            done
            """;
    private static final Pattern COUNTED_VOLUME = Pattern.compile("(loop[0-9]+) (vol-[a-zA-Z0-9]+)\\.raw((?: +[0-9]+){11,})");

    /**
     * The counters of each volume that has a loop device, by the volume's ID. None before this process has given a volume
     * one.
     *
     * @throws IllegalStateException if they cannot be read, so that a busy volume does not pass for an idle one
     */
    public Map<String, IoCounters> ioCounters() {
        if (!hasHadHelper()) {
            return Map.of();
        }
        String helperId = isAvailable() ? ensureHelperContainer() : null;
        if (helperId == null) {
            throw new IllegalStateException("The volumes' I/O counters could not be read: no helper container");
        }
        ContainerExec.Result result = execInContainer(helperId, new String[]{"sh", "-c", IO_COUNTERS_SCRIPT},
                DEFAULT_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("The volumes' I/O counters could not be read: " + result.summary());
        }
        Map<String, IoCounters> counters = new HashMap<>();
        result.summary().lines().map(COUNTED_VOLUME::matcher).filter(Matcher::matches).forEach(line ->
                counters.put(line.group(2), IoCounters.of(line.group(1), line.group(3).trim().split(" +"))));
        return counters;
    }

    /**
     * Creates a raw backing file for the given volume.
     */
    public void createVolume(String volumeId, int sizeGib) {
        if (!isAvailable()) {
            return;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} will be created on attach",
                    volumeId);
            return;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String rawFile = "/volumes/" + volumeId + ".raw";
        String cmd = "truncate -s " + effectiveSize + "G " + rawFile;
        ContainerExec.Result result = execInContainer(helperId, new String[]{"sh", "-c", cmd}, DEFAULT_TIMEOUT_SECONDS);
        remember(rawFile);
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to create backing file for volume {0}: {1}", volumeId, result.summary());
        }
    }

    private static final Pattern VALID_DEVICE_PATTERN =
            Pattern.compile("^(/dev/)?[a-zA-Z0-9/_-]+$");

    /**
     * Shell helper function that finds loop devices backing a file across both BusyBox
     * losetup (which outputs `/dev/loopX: 0 /path/file`) and util-linux losetup
     * (which supports {@code losetup -j} and formats {@code losetup -a} as {@code /dev/loopX: [dev]:ino (/path/file)}).
     */
    private static final String SHELL_LOOP_FINDER =
            "find_loops() {\n"
            + "  f=\"$1\"\n"
            + "  if losetup -j \"$f\" >/dev/null 2>&1; then\n"
            + "    losetup -j \"$f\" 2>/dev/null | cut -d: -f1\n"
            + "  else\n"
            + "    losetup -a 2>/dev/null | grep -E \"[ (]$f[) ]?$\" | cut -d: -f1\n"
            + "  fi\n"
            + "}\n";

    private final Object loopAllocationLock = new Object();

    public record PreparedMount(String volumeId, String device, String loopDevice,
                                String dockerVolume, String target) {}

    /**
     * Prepares an opt-in image's data filesystem before its entrypoint runs. The service resolves
     * the volume in the caller's account before passing it here; Docker labels retain that owner.
     */
    public PreparedMount prepareMount(Volume volume, Instance instance, Ec2ImageCatalog.VolumeMount mapping) {
        return prepareMount(volume, instance, mapping, PREPARE_MOUNT_SCRIPT);
    }

    private PreparedMount prepareMount(Volume volume, Instance instance, Ec2ImageCatalog.VolumeMount mapping,
                                       String script) {
        validateManagedAttachment(volume, instance, mapping.device());
        requireAvailable(volume.getVolumeId());
        return withVolumeLock(volume.getVolumeId(), () -> {
            String name = managedVolumeName(volume.getVolumeId());
            Map<String, String> labels = managedLabels(volume, instance.getOwnerId());
            InspectVolumeResponse existing = inspectManagedVolume(name, labels);
            String expectedLoop = existing == null ? "" : managedLoop(existing);
            String helperId = requireHelper(volume.getVolumeId());
            String loop;
            synchronized (loopAllocationLock) {
                try {
                    loop = runManagedScript(helperId, script, volume.getVolumeId(),
                            rawFile(volume.getVolumeId()), String.valueOf(volume.getSize()), expectedLoop);
                } finally {
                    remember(rawFile(volume.getVolumeId()));
                }
            }
            if (!loop.matches("/dev/loop[0-9]+")) {
                throw storageFailure(volume.getVolumeId(), "helper returned an invalid loop device");
            }
            if (existing == null) {
                dockerClient.createVolumeCmd().withName(name).withDriver("local").withLabels(labels)
                        .withDriverOpts(Map.of("type", "ext4", "device", loop, "o", "rw")).exec();
            }
            InspectVolumeResponse prepared = inspectManagedVolume(name, labels);
            if (prepared == null || !loop.equals(managedLoop(prepared))) {
                throw storageFailure(volume.getVolumeId(), "Docker volume binding changed during preparation");
            }
            return new PreparedMount(volume.getVolumeId(), mapping.device(), loop, name, mapping.target());
        });
    }

    /**
     * Prepares a mount of the instance's local disk, which is made with the first one: a file system of the instance's
     * {@code localDiskGib} that every such mount shows whole. EC2 has no volume for it, so none is ever stored.
     */
    PreparedMount prepareLocalDisk(Instance instance, Ec2ImageCatalog.VolumeMount mapping) {
        return prepareMount(localDisk(instance), instance, mapping, PREPARE_LOCAL_DISK_SCRIPT);
    }

    /** Erases the local disk of a stopped instance, as EC2 does when it stops. */
    void eraseLocalDisk(Instance instance) {
        Volume disk = localDisk(instance);
        requireAvailable(disk.getVolumeId());
        withVolumeLock(disk.getVolumeId(), () -> {
            InspectVolumeResponse existing = inspectManagedVolume(managedVolumeName(disk.getVolumeId()),
                    managedLabels(disk, instance.getOwnerId()));
            if (existing == null) {
                throw storageFailure(disk.getVolumeId(), "the instance's local disk is missing");
            }
            return runManagedScript(requireHelper(disk.getVolumeId()), ERASE_SCRIPT, disk.getVolumeId(),
                    rawFile(disk.getVolumeId()), String.valueOf(disk.getSize()), managedLoop(existing));
        });
    }

    /** Deletes the local disk of an instance whose container is gone, whatever it holds: its data ends with the instance. */
    void deleteLocalDisk(Instance instance) {
        releaseManagedVolume(localDisk(instance), instance.getOwnerId(), true, false);
    }

    /** The name that the storage of the instance's local disk has among the volumes'. */
    static String localDiskId(Instance instance) {
        return "vol-" + instance.getInstanceId().substring("i-".length());
    }

    private static Volume localDisk(Instance instance) {
        Volume disk = new Volume();
        disk.setVolumeId(localDiskId(instance));
        disk.setRegion(instance.getRegion());
        disk.setSize(instance.getLocalDiskGib());
        disk.setManagedFilesystem("ext4");
        VolumeAttachment attachment = new VolumeAttachment();
        attachment.setVolumeId(disk.getVolumeId());
        attachment.setInstanceId(instance.getInstanceId());
        attachment.setDevice(LOCAL_DISK_DEVICE);
        attachment.setState("attached");
        disk.setAttachments(new ArrayList<>(List.of(attachment)));
        return disk;
    }

    public void verifyMount(Volume volume, Instance instance, PreparedMount mount) {
        validateManagedAttachment(volume, instance, mount.device());
        requireAvailable(volume.getVolumeId());
        withVolumeLock(volume.getVolumeId(), () -> {
            if (!volume.getVolumeId().equals(mount.volumeId())
                    || !managedVolumeName(volume.getVolumeId()).equals(mount.dockerVolume())) {
                throw storageFailure(volume.getVolumeId(), "mount identifies a different volume");
            }
            InspectVolumeResponse existing = inspectManagedVolume(mount.dockerVolume(),
                    managedLabels(volume, instance.getOwnerId()));
            if (existing == null || !mount.loopDevice().equals(managedLoop(existing))) {
                throw storageFailure(volume.getVolumeId(), "retained Docker volume binding changed");
            }
            runManagedScript(requireHelper(volume.getVolumeId()), VERIFY_MOUNT_SCRIPT,
                    volume.getVolumeId(), rawFile(volume.getVolumeId()),
                    String.valueOf(volume.getSize()), mount.loopDevice());
            return null;
        });
    }

    /** Recovers the retained binding from Docker, without storing a second volume database. */
    public void verifyInstanceMount(Volume volume, Instance instance, String device) {
        requireAvailable(volume.getVolumeId());
        if (isRawDeviceGuest(instance)) {
            verifyRetainedRawVolume(volume, instance, device, true);
            return;
        }
        verifyMount(volume, instance, readRetainedMount(volume, instance, device));
    }

    /**
     * The data mount the instance's current guest holds for {@code volume}, read back from Docker and
     * verified, so a guest recreated in its place mounts the same Docker volume and loop device at the
     * same target. Empty for a raw-device guest: its volumes are attached again once the new guest runs.
     */
    public Optional<PreparedMount> retainedMount(Volume volume, Instance instance, String device) {
        requireAvailable(volume.getVolumeId());
        if (isRawDeviceGuest(instance)) {
            return Optional.empty();
        }
        PreparedMount mount = readRetainedMount(volume, instance, device);
        verifyMount(volume, instance, mount);
        return Optional.of(mount);
    }

    private PreparedMount readRetainedMount(Volume volume, Instance instance, String device) {
        String name = managedVolumeName(volume.getVolumeId());
        InspectVolumeResponse existing = inspectManagedVolume(name, managedLabels(volume, instance.getOwnerId()));
        if (existing == null || instance.getDockerContainerId() == null) {
            throw storageFailure(volume.getVolumeId(), "retained mount is missing");
        }
        InspectContainerResponse guest = dockerClient.inspectContainerCmd(instance.getDockerContainerId()).exec();
        InspectContainerResponse.Mount mounted = guest.getMounts().stream()
                .filter(mount -> name.equals(mount.getName())).findFirst()
                .orElseThrow(() -> storageFailure(volume.getVolumeId(), "guest does not retain its data mount"));
        String loop = managedLoop(existing);
        boolean mapped = guest.getHostConfig().getDevices() != null
                && Arrays.stream(guest.getHostConfig().getDevices()).anyMatch(entry ->
                        loop.equals(entry.getPathOnHost())
                                && Ec2Service.normalizedDevice(device).equals(entry.getPathInContainer()));
        if (!Boolean.TRUE.equals(mounted.getRW()) || !mapped) {
            throw storageFailure(volume.getVolumeId(), "guest mount or block device changed");
        }
        return new PreparedMount(volume.getVolumeId(),
                Ec2Service.normalizedDevice(device), loop, name, mounted.getDestination().getPath());
    }

    private boolean isRawDeviceGuest(Instance instance) {
        return instance != null && instance.getDockerContainerId() != null
                && Boolean.TRUE.equals(dockerClient.inspectContainerCmd(instance.getDockerContainerId()).exec()
                        .getHostConfig().getPrivileged());
    }

    /**
     * A retained filesystem may use the existing privileged raw-device path. It must already
     * exist: reattachment never formats, recreates, or remounts a filesystem in a running guest.
     */
    private String verifyRetainedRawVolume(Volume volume, Instance instance, String device, boolean requireLoop) {
        validateManagedAttachment(volume, instance, device);
        requireAvailable(volume.getVolumeId());
        if (inspectManagedVolume(managedVolumeName(volume.getVolumeId()),
                managedLabels(volume, instance.getOwnerId())) != null) {
            throw storageFailure(volume.getVolumeId(), "a Docker data mount still retains this volume");
        }
        String script = VERIFY_RAW_SCRIPT + """
                [ "$(blkid -p -s TYPE -o value "$raw")" = ext4 ] || fail "retained filesystem changed"
                expected=$(losetup -j "$raw" | cut -d: -f1)
                if [ -n "$expected" ]; then
                """ + VERIFY_LOOP_SCRIPT + """
                fi
                """ + (requireLoop ? "[ -n \"$expected\" ] || fail \"retained loop is missing\"\n" : "")
                + "printf '%s' \"$expected\"\n";
        return runManagedScript(requireHelper(volume.getVolumeId()), script, volume.getVolumeId(),
                rawFile(volume.getVolumeId()), String.valueOf(volume.getSize()), "");
    }

    private void checkRetainedDevice(Volume volume, Instance instance, String device, String loop,
                                     boolean remove) {
        String script = """
                dev="$1"
                loop="$2"
                if [ -e "$dev" ] || [ -L "$dev" ]; then
                    [ ! -L "$dev" ] && [ -b "$dev" ] && [ -n "$loop" ] || exit 1
                    minor="${loop#/dev/loop}"
                    [ "$(stat -c '%t:%T' "$dev")" = "7:$(printf '%x' "$minor")" ] || exit 1
                """ + (remove ? """
                    command -v awk >/dev/null
                    if awk -v device="7:$minor" '$3 == device { found=1 } END { exit !found }' /proc/self/mountinfo; then
                        echo "guest filesystem is still mounted" >&2
                        exit 1
                    fi
                    rm "$dev"
                """ : "") + """
                fi
                """;
        ContainerExec.Result result = execInContainer(instance.getDockerContainerId(),
                new String[]{"sh", "-ec", script, "device", Ec2Service.normalizedDevice(device), loop},
                DEFAULT_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            throw storageFailure(volume.getVolumeId(), "retained guest device could not be verified: "
                    + result.summary());
        }
    }

    private static void validateManagedAttachment(Volume volume, Instance instance, String device) {
        if (instance == null || instance.getOwnerId() == null || instance.getOwnerId().isBlank()
                || !Objects.equals(volume.getRegion(), instance.getRegion())
                || !"ext4".equals(volume.getManagedFilesystem())
                || volume.getSize() <= 0 || volume.getSnapshotId() != null && !volume.getSnapshotId().isBlank()
                || Boolean.TRUE.equals(volume.getMultiAttachEnabled())
                || volume.getVolumeId().equals(instance.getRootVolumeId())
                || !Ec2Service.validDeviceName(device)
                || instance.getRootDeviceName() != null && Objects.equals(Ec2Service.normalizedDevice(device),
                        Ec2Service.normalizedDevice(instance.getRootDeviceName()))
                || volume.getAttachments().size() != 1
                || volume.getAttachments().stream().noneMatch(attachment ->
                        instance.getInstanceId().equals(attachment.getInstanceId())
                                && "attached".equals(attachment.getState())
                                && Objects.equals(Ec2Service.normalizedDevice(device),
                                        Ec2Service.normalizedDevice(attachment.getDevice())))) {
            throw storageFailure(volume.getVolumeId(), "invalid managed data-volume attachment");
        }
    }

    private static String rawFile(String volumeId) {
        if (volumeId == null || !volumeId.matches("vol-[a-zA-Z0-9]+")) {
            throw storageFailure(volumeId, "invalid backing file identity");
        }
        return "/volumes/" + volumeId + ".raw";
    }

    private String managedVolumeName(String volumeId) {
        rawFile(volumeId);
        return ContainerStorageHelper.resourceName(config, "ec2", null, volumeId);
    }

    private Map<String, String> managedLabels(Volume volume, String accountId) {
        Map<String, String> labels = new LinkedHashMap<>(ContainerStorageHelper.defaultLabels(config));
        labels.putAll(ContainerStorageHelper.resourceIdentityLabels("ec2", volume.getVolumeId(),
                accountId, volume.getRegion()));
        return labels;
    }

    private InspectVolumeResponse inspectManagedVolume(String name, Map<String, String> labels) {
        try {
            InspectVolumeResponse existing = dockerClient.inspectVolumeCmd(name).exec();
            if (!"local".equals(existing.getDriver()) || existing.getLabels() == null
                    || !existing.getLabels().entrySet().containsAll(labels.entrySet())) {
                throw storageFailure(name, "Docker volume has a different owner or driver");
            }
            managedLoop(existing);
            return existing;
        } catch (NotFoundException expected) {
            return null;
        }
    }

    private static String managedLoop(InspectVolumeResponse volume) {
        Map<String, String> options = volume.getOptions();
        String loop = options == null ? null : options.get("device");
        if (loop == null || !loop.matches("/dev/loop[0-9]+")
                || !Map.of("type", "ext4", "device", loop, "o", "rw").equals(options)) {
            throw storageFailure(volume.getName(), "Docker volume driver options changed");
        }
        return loop;
    }

    private void requireAvailable(String volumeId) {
        if (!isAvailable()) {
            throw storageFailure(volumeId, "managed volume support is disabled or Docker is unavailable");
        }
    }

    private String requireHelper(String volumeId) {
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            throw storageFailure(volumeId, "storage helper is unavailable");
        }
        return helperId;
    }

    private String runManagedScript(String helperId, String script, String volumeId,
                                    String file, String size, String loop) {
        int timeout = PREPARE_LOCAL_DISK_SCRIPT.equals(script) || ERASE_SCRIPT.equals(script)
                ? LOCAL_DISK_TIMEOUT_SECONDS : DEFAULT_TIMEOUT_SECONDS;
        ContainerExec.Result result = execInContainer(helperId,
                new String[]{"sh", "-ec", script, "volume", file, size, loop}, timeout);
        if (result.exitCode() != 0) {
            throw storageFailure(volumeId, result.summary());
        }
        return result.summary().trim();
    }

    private static AwsException storageFailure(String volumeId, String reason) {
        return new AwsException("InternalError", "Volume " + volumeId + ": " + reason, 500);
    }

    private static final String VERIFY_RAW_SCRIPT = """
            raw="$1"
            bytes=$(($2 * 1024 * 1024 * 1024))
            expected="$3"
            fail() { echo "$*" >&2; exit 1; }
            [ ! -L "$raw" ] || fail "symlink backing file"
            [ -f "$raw" ] || fail "missing or nonregular backing file"
            [ "$(stat -c %h "$raw")" -eq 1 ] || fail "backing file has another hard link"
            [ "$(stat -c %s "$raw")" -eq "$bytes" ] || fail "backing size mismatch"
            """;

    // util-linux losetup -j matches the backing device and inode, including across helper restarts.
    private static final String VERIFY_BINDING_SCRIPT = """
            [ -n "$expected" ] || fail "missing retained loop"
            loops=$(losetup -j "$raw" | cut -d: -f1)
            [ "$loops" = "$expected" ] || fail "loop backing identity changed"
            [ "$(losetup -ln -O BACK-INO "$expected" | tr -d ' ')" = "$(stat -c %i "$raw")" ] \\
                || fail "loop backing inode changed"
            """;

    private static final String VERIFY_LOOP_SCRIPT = VERIFY_BINDING_SCRIPT + """
            [ "$(blkid -p -s TYPE -o value "$raw")" = ext4 ] || fail "filesystem changed"
            """;

    private static final String VERIFY_MOUNT_SCRIPT = VERIFY_RAW_SCRIPT + VERIFY_LOOP_SCRIPT;

    // The first word of losetup -f alone: util-linux from 2.40 on prints "/dev/loop8 (lost)" for a device that has no node
    // here, as one that the host made after the helper had got its nodes.
    // On AWS a guest formats its volume with its own mkfs. This one is newer than many a guest's e2fsprogs, which refuse a
    // file system with a feature they do not know: the resize2fs 1.42.9 of Amazon Linux 2 knows none of these three.
    private static final String PREPARE_MOUNT_SCRIPT = """
            raw="$1"
            for tool in truncate stat losetup blkid mkfs.ext4; do command -v "$tool" >/dev/null; done
            if [ ! -e "$raw" ] && [ ! -L "$raw" ]; then
                (umask 077; set -C; : > "$raw")
                truncate -s "$(($2 * 1024 * 1024 * 1024))" "$raw"
            fi
            """ + VERIFY_RAW_SCRIPT + """
            if [ -n "$expected" ]; then
            """ + VERIFY_LOOP_SCRIPT + """
                echo "$expected"
                exit 0
            fi
            fs=$(blkid -p -s TYPE -o value "$raw") || {
                rc=$?
                [ "$rc" -eq 2 ] || fail "cannot identify backing filesystem"
            }
            if [ -z "$fs" ]; then
                [ "$(stat -c %b "$raw")" -eq 0 ] || fail "refusing to format existing data"
                mkfs.ext4 -q -F -O ^metadata_csum,^metadata_csum_seed,^orphan_file "$raw"
            else
                [ "$fs" = ext4 ] || fail "unsupported existing filesystem"
            fi
            loops=$(losetup -j "$raw" | cut -d: -f1)
            if [ -z "$loops" ]; then
                loop=$(losetup -f | cut -d' ' -f1)
                [ -b "$loop" ] || mknod "$loop" b 7 "${loop#/dev/loop}"
                losetup "$loop" "$raw"
                expected="$loop"
            else
                expected="$loops"
            fi
            """ + VERIFY_LOOP_SCRIPT + """
            echo "$expected"
            """;

    private static final String MKFS = "mkfs.ext4 -q -F -O ^metadata_csum,^metadata_csum_seed,^orphan_file";

    // The new file reads as zeros, so the journal, of 1 GiB on a large disk, need not be written.
    private static final String PREPARE_LOCAL_DISK_SCRIPT =
            PREPARE_MOUNT_SCRIPT.replace(MKFS, MKFS + " -E lazy_journal_init=1");

    // blkdiscard refuses a device that is still mounted, and empties the file behind it. mkfs then works on that file: on the
    // device it would write every inode table, 8 GiB on a disk of 442. The disk may hold no file system, as after an erasure
    // that was cut short.
    private static final String ERASE_SCRIPT = VERIFY_RAW_SCRIPT + VERIFY_BINDING_SCRIPT
            + "blkdiscard \"$expected\"\n" + MKFS + " -E lazy_journal_init=1 \"$raw\"\n";

    public void deleteManagedVolume(Volume volume, String accountId) {
        releaseManagedVolume(volume, accountId, true, true);
    }

    private void releaseManagedVolume(Volume volume, String accountId, boolean deleteFile, boolean requireFilesystem) {
        if (deleteFile && seededFiles.contains(rawFile(volume.getVolumeId()))) {
            // As at a shutdown: the stopped guest has its Docker volume mounted, and that one keeps its loop device.
            return;
        }
        requireAvailable(volume.getVolumeId());
        withVolumeLock(volume.getVolumeId(), () -> {
            String name = managedVolumeName(volume.getVolumeId());
            InspectVolumeResponse existing = inspectManagedVolume(name, managedLabels(volume, accountId));
            String loop = existing == null ? "" : managedLoop(existing);
            String helperId = requireHelper(volume.getVolumeId());
            String verify = """
                    if [ ! -e "$1" ] && [ ! -L "$1" ]; then
                        [ -z "$3" ] || exit 1
                        exit 0
                    fi
                    """ + VERIFY_RAW_SCRIPT + """
                    if [ -n "$expected" ]; then
                    """ + (requireFilesystem ? VERIFY_LOOP_SCRIPT : VERIFY_BINDING_SCRIPT) + """
                    else
                    """ + (requireFilesystem ? "" : "exit 0\n") + """
                        fs=$(blkid -p -s TYPE -o value "$raw") || {
                            rc=$?
                            [ "$rc" -eq 2 ] || fail "cannot identify backing filesystem"
                        }
                        [ "$fs" = ext4 ] || {
                            [ -z "$fs" ] && [ "$(stat -c %b "$raw")" -eq 0 ] \\
                                || fail "refusing to delete unrecognized backing data"
                        }
                    fi
                    """;
            runManagedScript(helperId, verify, volume.getVolumeId(),
                    rawFile(volume.getVolumeId()), String.valueOf(volume.getSize()), loop);
            if (existing != null) {
                try {
                    // Docker refuses while any retained guest references it, even when stopped.
                    dockerClient.removeVolumeCmd(name).exec();
                } catch (RuntimeException failure) {
                    throw storageFailure(volume.getVolumeId(), "Docker volume could not be removed: "
                            + failure.getMessage());
                }
            }
            String release = SHELL_LOOP_FINDER + """
                    raw="$1"
                    [ ! -L "$raw" ] || exit 1
                    for loop in $(find_loops "$raw"); do
                        losetup -d "$loop" || exit 1
                    done
                    [ -z "$(find_loops "$raw")" ] || { echo "backing storage still in use" >&2; exit 1; }
                    """ + (deleteFile ? "rm -f \"$raw\" \"$raw.part\" \"$raw.src\"\n" : "");
            runManagedScript(helperId, release, volume.getVolumeId(),
                    rawFile(volume.getVolumeId()), String.valueOf(volume.getSize()), "");
            if (deleteFile) {
                deleted(rawFile(volume.getVolumeId()), true);
            }
            return null;
        });
    }


    /**
     * Deletes the volume's backing file and releases any associated loop device. A {@link #seeded} volume keeps its file.
     */
    public boolean deleteVolume(String volumeId) {
        if (volumeId == null) {
            return false;
        }
        if (!isAvailable()) {
            return deleted(rawFile(volumeId), false);
        }
        return withVolumeLock(volumeId, () -> {
            String rawFile = rawFile(volumeId);
            String helperId = ensureHelperContainer();
            if (helperId == null) {
                LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} could not be deleted",
                        volumeId);
                return deleted(rawFile, false);
            }
            String script = SHELL_LOOP_FINDER
                    + "raw=\"$1\"\n"
                    + "for loop in $(find_loops \"$raw\"); do\n"
                    + "  losetup -d \"$loop\" || exit 1\n"
                    + "done\n"
                    + "if [ -n \"$(find_loops \"$raw\")\" ]; then\n"
                    + "  echo \"backing storage still in use: $raw\" >&2\n"
                    + "  exit 1\n"
                    + "fi\n"
                    + (seededFiles.contains(rawFile) ? "" : "rm -f \"$raw\" \"$raw.part\" \"$raw.src\"");
            ContainerExec.Result result = execInContainer(helperId,
                    new String[]{"sh", "-c", script, "delete", rawFile}, DEFAULT_TIMEOUT_SECONDS);
            if (result.exitCode() != 0) {
                LOG.warnv("Failed to delete backing storage for volume {0}: {1}", volumeId, result.summary());
            }
            return deleted(rawFile, result.exitCode() == 0);
        });
    }

    private static final class RefCountedLock {
        private final ReentrantLock lock = new ReentrantLock();
        private final AtomicInteger refCount = new AtomicInteger(1);
    }

    private final ConcurrentHashMap<String, RefCountedLock> volumeLocks = new ConcurrentHashMap<>();

    private <T> T withVolumeLock(String volumeId, Supplier<T> action) {
        if (volumeId == null) {
            return action.get();
        }
        RefCountedLock refLock = volumeLocks.compute(volumeId, (k, v) -> {
            if (v == null) {
                return new RefCountedLock();
            }
            v.refCount.incrementAndGet();
            return v;
        });
        refLock.lock.lock();
        try {
            return action.get();
        } finally {
            refLock.lock.unlock();
            volumeLocks.computeIfPresent(volumeId, (k, v) -> {
                if (v.refCount.decrementAndGet() <= 0) {
                    return null;
                }
                return v;
            });
        }
    }

    /**
     * Resizes the volume's raw backing file and refreshes any associated loop device.
     */
    public boolean resizeVolume(String volumeId, int sizeGib) {
        if (!isAvailable() || volumeId == null) {
            return false;
        }
        return withVolumeLock(volumeId, () -> {
            String helperId = ensureHelperContainer();
            if (helperId == null) {
                LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} could not be resized",
                        volumeId);
                return false;
            }
            int effectiveSize = sizeGib > 0 ? sizeGib : 8;
            String rawFile = "/volumes/" + volumeId + ".raw";
            String script = SHELL_LOOP_FINDER
                    + "raw=\"$1\"\n"
                    + "size=\"$2\"\n"
                    + "cur_bytes=$(stat -c %s \"$raw\" 2>/dev/null || echo 0)\n"
                    + "target_bytes=$((size * 1024 * 1024 * 1024))\n"
                    + "truncated=0\n"
                    + "if [ \"$cur_bytes\" -lt \"$target_bytes\" ]; then\n"
                    + "  truncate -s \"${size}G\" \"$raw\" || exit 1\n"
                    + "  truncated=1\n"
                    + "fi\n"
                    + "for loop in $(find_loops \"$raw\"); do\n"
                    + "  minor=$(echo \"$loop\" | sed 's/[^0-9]*//g')\n"
                    + "  if [ -n \"$minor\" ] && [ ! -b \"$loop\" ]; then\n"
                    + "    mknod \"$loop\" b 7 \"$minor\" 2>/dev/null || true\n"
                    + "  fi\n"
                    + "  if ! losetup -c \"$loop\"; then\n"
                    + "    if [ \"$truncated\" -eq 1 ]; then\n"
                    + "      if [ \"$cur_bytes\" -gt 0 ]; then\n"
                    + "        truncate -s \"$cur_bytes\" \"$raw\" 2>/dev/null || true\n"
                    + "      else\n"
                    + "        rm -f \"$raw\" 2>/dev/null || true\n"
                    + "      fi\n"
                    + "      for rloop in $(find_loops \"$raw\"); do\n"
                    + "        losetup -c \"$rloop\" 2>/dev/null || true\n"
                    + "      done\n"
                    + "    fi\n"
                    + "    exit 2\n"
                    + "  fi\n"
                    + "done";
            ContainerExec.Result result = execInContainer(helperId,
                    new String[]{"sh", "-c", script, "resize", rawFile, String.valueOf(effectiveSize)},
                    DEFAULT_TIMEOUT_SECONDS);
            remember(rawFile);
            if (result.exitCode() == 1) {
                LOG.warnv("Failed to resize backing file for volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            if (result.exitCode() == 2) {
                LOG.warnv("Failed to refresh loop device for volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            if (result.exitCode() != 0) {
                LOG.warnv("Failed to resize volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            return true;
        });
    }

    /** Where a snapshot's copy of its volume's data is kept: {@code <snapshot id>.raw.zst} under it. */
    static final String SNAPSHOT_DIRECTORY = "/volumes/snapshots";

    /**
     * The zstd command compressing a volume's data, read from descriptor 3, into a snapshot's file: level 3 on every
     * core, which turns a volume's unused space, all zeros, into next to nothing.
     */
    private static final String SHELL_COMPRESS = "zstd -q -T0 -3 -c <&3";

    /**
     * The zstd command writing a snapshot's file, read from descriptor 3, back as a volume's data: sparse, so the
     * zeros the volume held stay holes and cost no space.
     */
    private static final String SHELL_EXPAND = "zstd -q -d --sparse -c <&3";

    /** Shell command telling whether the helper can compress: an image without zstd keeps snapshots without data. */
    static final String SHELL_HAS_ZSTD = "command -v zstd >/dev/null";

    /**
     * The longest a copy of a volume of {@code sizeGib} may run: generous next to the few seconds a GiB takes, so only a
     * copy that hangs is stopped.
     */
    static int copyTimeoutSeconds(int sizeGib) {
        return 60 + 30 * Math.max(sizeGib, 1);
    }

    /**
     * Whether a snapshot can hold its volume's data: the helper is up and has zstd, which every snapshot's file is
     * written with. A helper image without it (one configured in place of Floci's own) keeps snapshots without data,
     * as they are with volume block devices off; that is logged once.
     */
    public boolean copiesSnapshotData() {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        return zstdByHelper.computeIfAbsent(helperId, id -> {
            boolean hasZstd = execInContainer(id, new String[]{"sh", "-c", SHELL_HAS_ZSTD},
                    DEFAULT_TIMEOUT_SECONDS).exitCode() == 0;
            if (!hasZstd) {
                LOG.warnv("EC2 volume helper image {0} has no zstd: EBS snapshots keep no data",
                        config.services().ec2().volumeHelperImage());
            }
            return hasZstd;
        });
    }

    /** Starts the helper container now, when it is not running, so a later quick exec does not wait on it. */
    public void prepareHelper() {
        if (isAvailable()) {
            ensureHelperContainer();
        }
    }

    /**
     * Pins what snapshot {@code snapshotId} is to copy, in the CreateSnapshot call, so a DeleteVolume before the copy
     * starts does not take it away: a hard link to volume {@code volumeId}'s backing file. A launch volume that has yet
     * to get the data of snapshot {@code sourceSnapshotId} gives that data instead: its own pin of it, else the
     * snapshot's file, else its own file, where a copy that just ended put it. Nothing is pinned for a volume with no
     * backing file yet, which has only zeros.
     *
     * @return whether the source is pinned, or there was none to pin; false when the link failed (storage that allows
     *         none), so the snapshot is failed rather than later read from a file a delete may have taken
     */
    public boolean pinForSnapshot(String volumeId, String sourceSnapshotId, String snapshotId) {
        // A pin's name says what it holds: .src a volume's data, .src.zst a snapshot's file, already compressed.
        String file = snapshotFile(snapshotId);
        String raw = file + ".src";
        String compressed = raw + ".zst";
        if (sourceSnapshotId == null) {
            return pin("snapshot " + snapshotId, file, raw, "/volumes/" + volumeId + ".raw");
        }
        // Last the volume's own file: the copy may have put the data in, and taken its pin, just now.
        return pin("snapshot " + snapshotId, file, compressed, "/volumes/" + volumeId + ".raw.src",
                compressed, snapshotFile(sourceSnapshotId), raw, "/volumes/" + volumeId + ".raw");
    }

    /**
     * Pins snapshot {@code snapshotId}'s data for volume {@code volumeId}, in the call that makes the volume, so a
     * DeleteSnapshot before the copy starts does not take it away: a hard link the copy reads instead. Where the storage
     * allows no link the copy reads the snapshot itself, which the caller then holds.
     *
     * @return whether it pinned the data, or the snapshot has no file; false when the link failed or there is no helper
     */
    public boolean pinForRestore(String snapshotId, String volumeId) {
        return pin("volume " + volumeId, rawFile(volumeId), "/volumes/" + volumeId + ".raw.src",
                snapshotFile(snapshotId));
    }

    /**
     * {@link #pinForRestore} for every volume a launch makes from a snapshot, keyed by volume ID, in one exec: a launch
     * pins under a lock DeleteSnapshot takes, which a call per volume would hold the longer.
     *
     * @return whether it pinned them all; false when a link failed or there is no helper
     */
    public boolean pinForRestores(Map<String, String> snapshotIdsByVolumeId) {
        if (snapshotIdsByVolumeId.isEmpty()) {
            return true;
        }
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        String script = "while [ $# -ge 2 ]; do\n"
                + "  pin=\"$1\"; src=\"$2\"; shift 2\n"
                + "  mkdir -p \"${pin%/*}\" || exit 1\n"
                + "  [ -f \"$src\" ] || continue\n"
                + "  ln -f \"$src\" \"$pin\" || exit 1\n"
                + "done";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "pins"));
        snapshotIdsByVolumeId.forEach((volumeId, snapshotId) -> {
            command.add("/volumes/" + volumeId + ".raw.src");
            command.add(snapshotFile(snapshotId));
        });
        ContainerExec.Result result = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        snapshotIdsByVolumeId.keySet().forEach(volumeId -> remember(rawFile(volumeId)));
        if (result.exitCode() != 0) {
            LOG.warnv("Could not pin the data to copy for volumes {0}; their copies read the snapshots themselves: {1}",
                    snapshotIdsByVolumeId.keySet(), result.summary());
            return false;
        }
        return true;
    }

    /**
     * Links the first of {@code pinsAndSources}' sources that exists (pairs: the pin, then its source) as its pin. The
     * pin goes with {@code file}, beside which it lies.
     *
     * @return whether it linked one, or none of the sources exists; false when a link failed or there is no helper
     */
    private boolean pin(String owner, String file, String... pinsAndSources) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        String script = "while [ $# -ge 2 ]; do\n"
                + "  pin=\"$1\"; f=\"$2\"; shift 2\n"
                + "  [ -f \"$f\" ] || continue\n"
                + "  mkdir -p \"${pin%/*}\" || exit 1\n"
                + "  ln -f \"$f\" \"$pin\"\n"
                + "  exit\n"
                + "done";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "pin"));
        command.addAll(List.of(pinsAndSources));
        ContainerExec.Result result = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        remember(file);
        if (result.exitCode() != 0) {
            LOG.warnv("Could not pin the data to copy for {0}: {1}", owner, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Copies volume {@code volumeId}'s data into snapshot {@code snapshotId}'s file, as a sparse file: from what
     * {@link #pinForSnapshot} pinned, else from snapshot {@code sourceSnapshotId}'s file for a launch volume yet to get
     * its data, else from the volume's backing file, read through a descriptor opened first so a delete while the copy runs does
     * not cut it short. The copy is written beside the file and renamed once
     * whole, so the file is either missing or complete. A volume with no backing file (one never attached since it was
     * created without the helper) has only zeros, and so has its snapshot. The copy is not frozen in time: what an
     * instance writes to the volume while it runs may or may not be in it.
     *
     * @return whether the snapshot's file is complete
     */
    public boolean snapshotVolume(String volumeId, String sourceSnapshotId, String snapshotId, int sizeGib) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; snapshot {0} of volume {1} holds no data",
                    snapshotId, volumeId);
            return false;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String script = "dst=\"$1\"; shift\n"
                + "part=\"$dst.part\"; pin=\"$dst.src\"\n"
                + "mkdir -p \"${dst%/*}\" || exit 1\n"
                + "rm -f \"$part\"\n"
                // The pin, else the first source that exists. A volume's data (a pin named .src, a backing file
                // named .raw) is compressed; a snapshot's file, or a volume's pin of one, is already.
                + "src=\n"
                + "for f in \"$pin.zst\" \"$pin\" \"$@\"; do [ -f \"$f\" ] && { src=\"$f\"; break; }; done\n"
                + "if [ -z \"$src\" ]; then\n"
                // Only zeros: an empty file, which a restore grows to the volume's size.
                + "  : | zstd -q -c > \"$part\" || exit 1\n"
                + "else\n"
                + "  exec 3< \"$src\" || exit 1\n"
                + "  case \"$src\" in\n"
                + "    \"$pin\"|*.raw) " + SHELL_COMPRESS + " > \"$part\" ;;\n"
                + "    *) cat <&3 > \"$part\" ;;\n"
                + "  esac || { rm -f \"$part\" \"$pin\" \"$pin.zst\"; exit 1; }\n"
                + "fi\n"
                + "rm -f \"$pin\" \"$pin.zst\"\n"
                + "mv -f \"$part\" \"$dst\"";
        List<String> args = new ArrayList<>(List.of(snapshotFile(snapshotId)));
        if (sourceSnapshotId != null) {
            args.add(snapshotFile(sourceSnapshotId));
        }
        args.add("/volumes/" + volumeId + ".raw");
        ContainerExec.Result result = runCopy(helperId, script, "snapshot", effectiveSize,
                args.toArray(String[]::new));
        remember(snapshotFile(snapshotId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to copy volume {0} into snapshot {1}: {2}", volumeId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Writes snapshot {@code snapshotId}'s data as volume {@code volumeId}'s backing file, sparse, grown to
     * {@code sizeGib} when the snapshot is smaller: from what {@link #pinForRestore} pinned, else from the snapshot's
     * file, read through a descriptor opened first so a DeleteSnapshot while it runs does not cut it short. Written
     * beside the backing file and renamed once whole. With {@code keepExisting}, for a launch volume, a backing file
     * that appeared meanwhile (an attach elsewhere created one, which a loop device may hold) is kept, and the copy
     * fails; otherwise it is replaced, so the volume must not be attached.
     *
     * @return whether the volume's backing file now holds the snapshot's data
     */
    public boolean restoreVolume(String snapshotId, String volumeId, int sizeGib, boolean keepExisting) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; volume {0} could not be restored from snapshot {1}",
                    volumeId, snapshotId);
            return false;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String script = "snap=\"$1\"; dst=\"$2\"; size=\"$3\"\n"
                + "part=\"$dst.part\"; pin=\"$dst.src\"\n"
                + "rm -f \"$part\"\n"
                + "[ -f \"$pin\" ] && snap=\"$pin\"\n"
                + "exec 3< \"$snap\" || exit 1\n"
                + SHELL_EXPAND + " > \"$part\" || { rm -f \"$part\" \"$pin\"; exit 1; }\n"
                + "[ \"$(stat -c %s \"$part\")\" -ge $((size * 1073741824)) ] || truncate -s \"${size}G\" \"$part\""
                + " || { rm -f \"$part\" \"$pin\"; exit 1; }\n"
                + "rm -f \"$pin\"\n"
                + "if [ \"$4\" = keep ]; then\n"
                // A link fails, at once, on a file that exists; storage without links falls back to a check.
                + "  if ln \"$part\" \"$dst\" 2>/dev/null; then rm -f \"$part\"; exit 0; fi\n"
                + "  [ -e \"$dst\" ] && { rm -f \"$part\"; exit 3; }\n"
                + "fi\n"
                + "mv -f \"$part\" \"$dst\"";
        ContainerExec.Result result = runCopy(helperId, script, "restore", effectiveSize,
                snapshotFile(snapshotId), "/volumes/" + volumeId + ".raw", String.valueOf(effectiveSize),
                keepExisting ? "keep" : "replace");
        remember(rawFile(volumeId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to restore volume {0} from snapshot {1}: {2}", volumeId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Gives snapshot {@code snapshotId} the data of {@code sourceSnapshotId}, for CopySnapshot. A snapshot's file never
     * changes once written, so the copy is a hard link to it where the storage allows one, and a sparse copy elsewhere.
     * The caller reports its end ({@link #snapshotCopyEnded}).
     *
     * @return whether the copy's file is complete
     */
    public boolean copySnapshotData(String sourceSnapshotId, String snapshotId, int sizeGib) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; snapshot {0} could not be copied", sourceSnapshotId);
            return false;
        }
        String script = "src=\"$1\"; dst=\"$2\"\n"
                + "[ -f \"$src\" ] || exit 1\n"
                + "ln -f \"$src\" \"$dst\" 2>/dev/null && exit 0\n"
                + "cat \"$src\" > \"$dst.part\" && mv -f \"$dst.part\" \"$dst\" && exit 0\n"
                + "rm -f \"$dst.part\"\n"
                + "exit 1";
        ContainerExec.Result result = runCopy(helperId, script, "copy", sizeGib > 0 ? sizeGib : 8,
                snapshotFile(sourceSnapshotId), snapshotFile(snapshotId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to copy snapshot {0} into {1}: {2}", sourceSnapshotId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Hard-links snapshot {@code sourceSnapshotId}'s file as snapshot {@code snapshotId}'s, a snapshot's data never
     * changing: a quick exec. The caller reports its end ({@link #snapshotCopyEnded}).
     *
     * @return whether it linked; false where the storage allows no link, or there is no helper
     */
    public boolean linkSnapshotData(String sourceSnapshotId, String snapshotId) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        ContainerExec.Result result = execInContainer(helperId, new String[]{"ln", "-f",
                snapshotFile(sourceSnapshotId), snapshotFile(snapshotId)}, DEFAULT_TIMEOUT_SECONDS);
        return result.exitCode() == 0;
    }

    /**
     * Tells that snapshot {@code snapshotId}, whose file {@link #linkSnapshotData} or {@link #copySnapshotData} wrote,
     * has its record by now, or gets none. A reset finds the file from then on: before, it would delete the file of a
     * record that is stored after it.
     */
    public void snapshotCopyEnded(String snapshotId) {
        remember(snapshotFile(snapshotId));
    }

    /**
     * Deletes snapshot {@code snapshotId}'s data, and any copy into it cut short, or pinned for it. A {@link #seeded}
     * snapshot keeps them.
     */
    public boolean deleteSnapshotData(String snapshotId) {
        if (snapshotId == null) {
            return false;
        }
        String file = snapshotFile(snapshotId);
        if (!isAvailable()) {
            return deleted(file, false);
        }
        if (seededFiles.contains(file)) {
            return true;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; the data of snapshot {0} could not be deleted",
                    snapshotId);
            return deleted(file, false);
        }
        ContainerExec.Result result = execInContainer(helperId,
                new String[]{"rm", "-f", file, file + ".part", file + ".src", file + ".src.zst"},
                DEFAULT_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to delete the data of snapshot {0}: {1}", snapshotId, result.summary());
        }
        return deleted(file, result.exitCode() == 0);
    }

    /** Remembers {@code file} for the next reset while it is not {@code deleted}. */
    private boolean deleted(String file, boolean deleted) {
        if (deleted) {
            undeletedFiles.remove(file);
        } else {
            remember(file);
        }
        return deleted;
    }

    /**
     * Remembers {@code file} to be deleted, but for a {@link #seeded} one, and none with block devices off. For a file
     * just written it is called after the write, so a reset that runs meanwhile leaves the file to the next one.
     */
    private void remember(String file) {
        if (isConfigured() && !seededFiles.contains(file)) {
            undeletedFiles.add(file);
        }
    }

    private static String snapshotFile(String snapshotId) {
        return SNAPSHOT_DIRECTORY + "/" + snapshotId + ".raw.zst";
    }

    /** Runs copy {@code script} under BusyBox {@code timeout}, so a copy that hangs ends in the helper too. */
    private ContainerExec.Result runCopy(String helperId, String script, String name, int sizeGib, String... args) {
        int timeout = copyTimeoutSeconds(sizeGib);
        List<String> command = new ArrayList<>(List.of("timeout", String.valueOf(timeout), "sh", "-c", script, name));
        command.addAll(List.of(args));
        return execInContainer(helperId, command.toArray(String[]::new), timeout + DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Attaches a volume to a target instance container as a block device.
     *
     * @return the device path inside the container if block device creation succeeded,
     *         or empty for intentional metadata-only tracking.
     * @throws AwsException if physical attachment is attempted but fails
     */
    public Optional<String> attachVolume(Volume volume, Instance instance, String requestedDevice) {
        if (volume.getManagedFilesystem() != null) {
            requireAvailable(volume.getVolumeId());
            if (isRawDeviceGuest(instance)) {
                return withVolumeLock(volume.getVolumeId(), () -> {
                    if (!lifecycleManager.isContainerRunning(instance.getDockerContainerId())) {
                        throw storageFailure(volume.getVolumeId(), "raw-device reattachment requires a running guest");
                    }
                    String loop = verifyRetainedRawVolume(volume, instance, requestedDevice, false);
                    checkRetainedDevice(volume, instance, requestedDevice, loop, false);
                    String attached = attachRawVolume(volume, instance, requestedDevice)
                            .orElseThrow(() -> storageFailure(volume.getVolumeId(),
                                    "retained raw-device attachment failed"));
                    checkRetainedDevice(volume, instance, requestedDevice,
                            verifyRetainedRawVolume(volume, instance, requestedDevice, true), false);
                    return Optional.of(attached);
                });
            }
            verifyInstanceMount(volume, instance, requestedDevice);
            return Optional.of(Ec2Service.normalizedDevice(requestedDevice));
        }
        return attachRawVolume(volume, instance, requestedDevice);
    }

    private Optional<String> attachRawVolume(Volume volume, Instance instance, String requestedDevice) {
        if (!isAvailable()) {
            LOG.debugv("Volume block devices disabled or unavailable; skipping device creation for volume {0}",
                    volume.getVolumeId());
            return Optional.empty();
        }
        if (instance == null || requestedDevice == null || requestedDevice.isBlank()) {
            return Optional.empty();
        }
        if (!VALID_DEVICE_PATTERN.matcher(requestedDevice).matches() || requestedDevice.contains("..")) {
            LOG.warnv("Rejecting invalid device path {0} for volume {1}", requestedDevice, volume.getVolumeId());
            return Optional.empty();
        }

        if (instance.getState() != null && "stopped".equals(instance.getState().getName())) {
            return Optional.empty();
        }
        String targetContainerId = instance.getDockerContainerId();
        if (targetContainerId == null || targetContainerId.isBlank()) {
            LOG.warnv("Instance {0} has no Docker container ID; volume {1} attached as metadata only",
                    instance.getInstanceId(), volume.getVolumeId());
            return Optional.empty();
        }
        if (!lifecycleManager.isContainerRunning(targetContainerId)) {
            LOG.warnv("Container {0} for instance {1} is not running; volume {2} attached as metadata only",
                    targetContainerId, instance.getInstanceId(), volume.getVolumeId());
            return Optional.empty();
        }
        if (Ec2ContainerManager.isGuestVmContainer(dockerClient, targetContainerId)) {
            // A device node made in a guest VM's emulator container would not be the guest's disk.
            throw new AwsException("UnsupportedOperation", "Instance " + instance.getInstanceId()
                    + " is a guest VM, which Floci cannot attach an EBS volume to yet.", 400);
        }
        if (!isPresentRawDeviceGuest(instance)) {
            LOG.debugv("Instance {0} is not privileged; raw volume {1} attached as metadata only",
                    instance.getInstanceId(), volume.getVolumeId());
            return Optional.empty();
        }

        String helperId = ensureHelperContainer();
        if (helperId == null) {
            throw attachmentFailure(volume, instance, null, null, null, "Volume helper container unavailable");
        }

        int effectiveSize = volume.getSize() > 0 ? volume.getSize() : 8;
        String rawFile = "/volumes/" + volume.getVolumeId() + ".raw";
        String helperScript = SHELL_LOOP_FINDER
                + "file=\"$1\"\n"
                + "size=\"$2\"\n"
                + "[ -f \"$file\" ] || truncate -s \"${size}G\" \"$file\"\n"
                + "allocated=0\n"
                + "loop=$(find_loops \"$file\" | head -n1)\n"
                + "if [ -z \"$loop\" ]; then\n"
                // As in PREPARE_MOUNT_SCRIPT.
                + "  loop=$(losetup -f 2>/dev/null | cut -d' ' -f1)\n"
                + "  if [ -n \"$loop\" ]; then\n"
                + "    minor=$(echo \"$loop\" | sed 's/[^0-9]*//g')\n"
                + "    if [ -n \"$minor\" ] && [ ! -b \"$loop\" ]; then\n"
                + "      mknod \"$loop\" b 7 \"$minor\" 2>/dev/null || true\n"
                + "    fi\n"
                + "    losetup \"$loop\" \"$file\" || exit 1\n"
                + "    allocated=1\n"
                + "  else\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                // A reused loop detached while in use (an earlier release's shutdown, or a detach) goes at its last close.
                + "autoclear=0\n"
                + "if [ \"$allocated\" -eq 0 ]; then\n"
                + "  [ \"$(cat \"/sys/block/${loop##*/}/loop/autoclear\" 2>/dev/null)\" = 1 ] && autoclear=1\n"
                + "fi\n"
                + "echo \"$allocated $loop $autoclear\"";

        ContainerExec.Result helperResult;
        synchronized (loopAllocationLock) {
            helperResult = execInContainer(helperId,
                    new String[]{"sh", "-c", helperScript, "helper", rawFile, String.valueOf(effectiveSize)},
                    DEFAULT_TIMEOUT_SECONDS);
        }
        remember(rawFile);
        if (helperResult.exitCode() != 0) {
            throw attachmentFailure(volume, instance, null, null, null, helperResult.summary());
        }

        String[] allocation = helperResult.summary().split("\\s+");
        if (allocation.length != 3 || !("0".equals(allocation[0]) || "1".equals(allocation[0]))
                || !allocation[1].matches("/dev/loop[0-9]+")
                || !("0".equals(allocation[2]) || "1".equals(allocation[2]))) {
            throw attachmentFailure(volume, instance, null, null, null,
                    "Unexpected loop allocation: " + helperResult.summary());
        }
        String loopDev = allocation[1];
        String allocatedLoop = "1".equals(allocation[0]) ? loopDev : null;
        if ("1".equals(allocation[2])) {
            // The flag says only that the loop goes at its last close, not who set it.
            LOG.warnv("The reused loop device {0} of volume {1} on instance {2} is marked to be released when it is"
                    + " last closed, so the volume loses its device at the instance''s next unmount. An earlier"
                    + " Floci''s shutdown, or a detach while the volume was mounted, marks it this way. Stop the"
                    + " instance, or the EKS cluster it belongs to, and restart Floci so the volume gets a new loop"
                    + " device.",
                    loopDev, volume.getVolumeId(), instance.getInstanceId());
        }

        String minorStr = loopDev.replaceAll("[^0-9]", "");
        String normalizedDevice = requestedDevice.startsWith("/") ? requestedDevice : "/dev/" + requestedDevice;

        String targetScript = "dev=\"$1\"\n"
                + "loop=\"$2\"\n"
                + "minor=\"$3\"\n"
                + "mkdir -p $(dirname \"$dev\")\n"
                + "if [ -e \"$dev\" ] || [ -L \"$dev\" ]; then\n"
                + "  rm -f \"$dev\"\n"
                + "fi\n"
                + "if [ -n \"$minor\" ]; then\n"
                + "  mknod \"$dev\" b 7 \"$minor\" 2>/dev/null || ln -sf \"$loop\" \"$dev\"\n"
                + "else\n"
                + "  ln -sf \"$loop\" \"$dev\"\n"
                + "fi\n"
                + "[ -b \"$dev\" ]";

        ContainerExec.Result targetResult = execInContainer(targetContainerId,
                new String[]{"sh", "-c", targetScript, "target", normalizedDevice, loopDev, minorStr},
                DEFAULT_TIMEOUT_SECONDS);
        if (targetResult.exitCode() != 0) {
            throw attachmentFailure(volume, instance, helperId, allocatedLoop, normalizedDevice, targetResult.summary());
        }

        if (ownUsage != null) {
            ownUsage.attached(instance.getInstanceId(), volume.getVolumeId());
        }
        LOG.infov("Attached volume {0} as block device {1} (loop device {2}) to instance {3}",
                volume.getVolumeId(), normalizedDevice, loopDev, instance.getInstanceId());
        return Optional.of(normalizedDevice);
    }

    /**
     * Detaches a volume block device from the target container and releases the loop device.
     */
    public void detachVolume(Volume volume, Instance instance, String requestedDevice) {
        if (volume.getManagedFilesystem() != null) {
            if (instance == null) {
                throw storageFailure(volume.getVolumeId(), "managed volume owner is missing");
            }
            if (instance.getDockerContainerId() != null
                    && lifecycleManager.isContainerRunning(instance.getDockerContainerId())
                    && isRawDeviceGuest(instance)) {
                String loop = verifyRetainedRawVolume(volume, instance, requestedDevice, true);
                checkRetainedDevice(volume, instance, requestedDevice, loop, true);
            }
            boolean ended = instance.getState() != null && "terminated".equals(instance.getState().getName());
            if (!ended || !seededFiles.contains(rawFile(volume.getVolumeId()))) {
                releaseManagedVolume(volume, instance.getOwnerId(), false, true);
            }
            return;
        }
        if (!isAvailable()) {
            return;
        }
        if (instance != null && requestedDevice != null && !requestedDevice.isBlank()
                && VALID_DEVICE_PATTERN.matcher(requestedDevice).matches() && !requestedDevice.contains("..")) {
            String targetContainerId = instance.getDockerContainerId();
            if (targetContainerId != null && !targetContainerId.isBlank()
                    && lifecycleManager.isContainerRunning(targetContainerId) && isPresentRawDeviceGuest(instance)) {
                String normalizedDevice = requestedDevice.startsWith("/") ? requestedDevice : "/dev/" + requestedDevice;
                execInContainer(targetContainerId, new String[]{"rm", "-f", normalizedDevice}, DEFAULT_TIMEOUT_SECONDS);
            }
        }

        String helperId = ensureHelperContainer();
        if (helperId != null) {
            releaseVolumeLoops(helperId, volume);
        }
    }


    private AwsException attachmentFailure(Volume volume, Instance instance, String helperId,
                                           String allocatedLoop, String targetDevice, String reason) {
        LOG.warnv("Failed to attach volume {0} to instance {1}: {2}",
                volume.getVolumeId(), instance.getInstanceId(), reason);
        if (targetDevice != null) {
            ContainerExec.Result removed = execInContainer(instance.getDockerContainerId(),
                    new String[]{"rm", "-f", targetDevice}, DEFAULT_TIMEOUT_SECONDS);
            if (removed.exitCode() != 0) {
                LOG.warnv("Could not clean up device {0} for volume {1}: {2}",
                        targetDevice, volume.getVolumeId(), removed.summary());
            }
        }
        if (helperId != null && allocatedLoop != null) {
            ContainerExec.Result released = execInContainer(helperId,
                    new String[]{"losetup", "-d", allocatedLoop}, DEFAULT_TIMEOUT_SECONDS);
            if (released.exitCode() != 0) {
                LOG.warnv("Could not release newly allocated loop {0} for volume {1}: {2}",
                        allocatedLoop, volume.getVolumeId(), released.summary());
            }
        }
        return new AwsException("InternalError", "Could not attach volume '" + volume.getVolumeId()
                + "' to instance '" + instance.getInstanceId() + "'", 500);
    }

    private void releaseVolumeLoops(String helperId, Volume volume) {
        String script = SHELL_LOOP_FINDER
                + "raw=\"$1\"\n"
                + "failed=0\n"
                + "for loop in $(find_loops \"$raw\"); do\n"
                + "  losetup -d \"$loop\" || failed=1\n"
                + "done\n"
                + "exit $failed";
        ContainerExec.Result released = execInContainer(helperId,
                new String[]{"sh", "-c", script, "detach", "/volumes/" + volume.getVolumeId() + ".raw"},
                DEFAULT_TIMEOUT_SECONDS);
        if (released.exitCode() != 0) {
            LOG.warnv("Could not release loop devices for volume {0}: {1}", volume.getVolumeId(), released.summary());
        }
    }

    private boolean isPresentRawDeviceGuest(Instance instance) {
        try {
            return isRawDeviceGuest(instance);
        } catch (NotFoundException expected) {
            // A disappeared raw guest has no device node to create or remove; helper cleanup still runs.
            return false;
        }
    }

    /**
     * Restores block device nodes inside an instance container after it is started or restarted.
     */
    public void restoreInstanceVolumeDevices(Instance instance,
                                             List<VolumeAttachment> attachments,
                                             Function<String, Optional<Volume>> volumeLookup) {
        if (!isAvailable() || instance == null || attachments == null || attachments.isEmpty()) {
            return;
        }
        for (VolumeAttachment att : attachments) {
            Optional<Volume> volumeOpt = volumeLookup.apply(att.getVolumeId());
            if (volumeOpt.isPresent()) {
                try {
                    attachVolume(volumeOpt.get(), instance, att.getDevice());
                } catch (AwsException e) {
                    LOG.warnv("Could not restore volume {0} on instance {1}: {2}",
                            att.getVolumeId(), instance.getInstanceId(), e.getMessage());
                }
            }
        }
    }

    /**
     * Check the image and network mode once per helper ID. A helper we started with the base-image fallback
     * after a failed build can be reused.
     */
    private boolean adoptsHelper(InspectContainerResponse inspect) {
        String helperId = inspect.getId();
        if (helperId != null && helperId.equals(checkedHelperId)) {
            return true;
        }
        String wanted = config.services().ec2().volumeHelperImage();
        String found = inspect.getConfig() != null ? inspect.getConfig().getImage() : null;
        String networkMode = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getNetworkMode();
        if (wanted != null && found != null && !wanted.equals(found)) {
            LOG.infov("Recreating EC2 volume helper {0} with image {1} (found {2})", inspect.getName(), wanted, found);
        } else if (!HELPER_NETWORK_MODE.equals(networkMode)) {
            LOG.infov("Recreating EC2 volume helper {0} with network mode {1} (found {2})",
                    inspect.getName(), HELPER_NETWORK_MODE, networkMode);
        } else {
            checkedHelperId = helperId;
            return true;
        }
        lifecycleManager.stopAndRemove(helperId, null, 0);
        return false;
    }

    /** Whether this process has had a helper container: without one no volume has a loop device of this process. */
    private synchronized boolean hasHadHelper() {
        return checkedHelperId != null;
    }

    private synchronized String ensureHelperContainer() {
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(helperName).exec();
            if (adoptsHelper(inspect)) {
                if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
                    return inspect.getId();
                }
                dockerClient.startContainerCmd(helperName).exec();
                return inspect.getId();
            }
        } catch (NotFoundException e) {
            // Container does not exist yet; proceed to create it
        } catch (Exception e) {
            LOG.warnv("Failed to inspect EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return null;
        }

        try {
            String helperImage = config.services().ec2().volumeHelperImage();
            try {
                LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, helperImage, LOCAL_HELPER_IMAGE,
                        HELPER_DOCKERFILE);
            } catch (RuntimeException e) {
                // Offline, or the package mirror is down: the base alone still backs volumes, only without zstd.
                LOG.warnv(e, "Could not build the EC2 volume helper image {0}, using {1}, so EBS snapshots keep no"
                        + " data and image-owned data mounts fail", helperImage, HELPER_BASE_IMAGE);
                helperImage = HELPER_BASE_IMAGE;
            }
            ContainerBuilder.Builder builder = containerBuilder.newContainer(helperImage)
                    .withName(helperName)
                    .withPrivileged(true)
                    // All it does is work on files and loop devices.
                    .withNetworkMode(HELPER_NETWORK_MODE)
                    .withIdleProcess()
                    .withLabels(ContainerStorageHelper.defaultLabels(config))
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels("ec2", "volume-helper", "default", "global"));

            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                String volumeName = ContainerStorageHelper.dockerName(config, "ec2-volumes");
                ContainerStorageHelper.applyNamedVolume(builder, lifecycleManager, volumeName, "/volumes");
            } else {
                String hostPath = ContainerStorageHelper.hostResourcePath(config, "ec2", "volumes")
                        .toAbsolutePath().toString();
                ContainerStorageHelper.ensureHostDir(containerDetector, hostPath);
                builder.withBind(hostPath, "/volumes");
            }

            ContainerSpec spec = builder.build();
            // Docker may name its image by id. Taken for a leftover, it would be removed under the volumes it prepares.
            checkedHelperId = lifecycleManager.createAndStart(spec).containerId();
            releaseDevicesOfDeletedVolumes(checkedHelperId);
            return checkedHelperId;
        } catch (Exception e) {
            LOG.warnv("Failed to create and start EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return null;
        }
    }

    /**
     * Prints the loop devices it released. A device that is still open, so another Floci's instance uses it, is only
     * marked to be released when it is last closed. The devices belong to the whole host, so another Floci may release
     * one and bind it to a volume of its own at any time. Each is therefore looked at again once it is open here, which
     * keeps it from being freed until it is closed.
     */
    private static final String RELEASE_DELETED_SCRIPT = """
            deleted() { grep -qsE '/vol-[0-9a-f]{17}[.]raw [(]deleted[)]$' "$1/loop/backing_file"; }
            for device in "$1"/loop*; do
                deleted "$device" || continue
                loop=$2/${device##*/}
                numbers=$(cat "$device/dev") || continue
                [ -b "$loop" ] || mknod "$loop" b "${numbers%:*}" "${numbers#*:}"
                {
                    if deleted "$device"; then losetup -d "$loop" && echo "$loop"; fi
                } 3<"$loop"
            done
            """;

    /**
     * Releases the loop devices of volumes whose backing file was deleted under them. A Floci that is killed releases
     * none, and whoever removes its containers and its storage after it, as {@code docker compose kill} and
     * {@code down --volumes} do, deletes the files while they are bound. The kernel then keeps each device, and the
     * space of its file, until the host restarts, and no volume leads to it any more. The deleted file's name is all
     * that is left to know one by.
     */
    private void releaseDevicesOfDeletedVolumes(String helperId) {
        ContainerExec.Result released = execInContainer(helperId,
                new String[]{"sh", "-c", RELEASE_DELETED_SCRIPT, "release", "/sys/block", "/dev"},
                DEFAULT_TIMEOUT_SECONDS);
        if (released.exitCode() != 0) {
            LOG.warnv("Could not release every loop device of a deleted EC2 volume that an earlier Floci left: {0}",
                    released.summary());
        } else if (!released.stdout().isBlank()) {
            LOG.infov("Released the loop devices of deleted EC2 volumes that an earlier Floci left: {0}",
                    released.stdout().strip().replace("\n", " "));
        }
    }

    /** Marks the coming teardown as the process shutdown, not a reset or nuke (see {@link #stopManagedContainers}). */
    @Override
    public void beginShutdown() {
        shuttingDown.set(true);
    }

    /**
     * Runs after EC2's own teardown, which stops the instance containers it does not keep running: a loop device is
     * held by the instance a volume is attached to, so whether it is still in use is known only once they have stopped.
     */
    @Override
    public int teardownOrder() {
        return 2;
    }

    /**
     * Tells the coming process shutdown which container each attached volume's instance runs in, so the loop devices
     * of the instances still running when it releases them are kept (see {@link #stopManagedContainers}).
     */
    public void attachedAtShutdown(Map<String, String> volumeContainers) {
        attachedAtShutdown = Map.copyOf(volumeContainers);
    }

    /**
     * Names the volumes, local disks and snapshots whose records EC2 keeps in memory but read from seed files
     * ({@code floci.storage.memory.load-on-start}) at its start. The files still name them when the process ends, and the
     * next one that reads them finds their storage, so this one never deletes it.
     */
    public void seeded(Collection<String> volumeIds, Collection<String> snapshotIds) {
        seededFiles = files(volumeIds, snapshotIds).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells the coming teardown or reset which volumes and snapshots EC2 has records of. Every Floci on the Docker host
     * without a resource namespace of its own keeps its files in the same Docker volume, and an ID is all that tells
     * whose a file is: only the loop devices of these are released, and a reset deletes only their files and those this
     * process has left by now. What it writes later can have a record that outlives the reset.
     */
    public void stored(Collection<String> volumeIds, Collection<String> snapshotIds) {
        storedVolumes = Set.copyOf(volumeIds);
        storedFiles = Stream.concat(files(volumeIds, snapshotIds).filter(file -> !seededFiles.contains(file)),
                undeletedFiles.stream()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells the coming process shutdown that the records of the volumes and snapshots ({@link #stored}) end with the
     * process. No later one can find these again, so their storage goes with them (see {@link #stopManagedContainers}).
     */
    public void forgottenAtShutdown() {
        forgottenAtShutdown = true;
    }

    /**
     * Removes the helper container on shutdown and on a state reset. The helper is looked up by name, so one left
     * behind by an earlier process is collected too, and the next volume operation recreates it. Only a process
     * shutdown that ends the records, see below, creates one here and deletes backing files; a reset deletes its own
     * in {@link #clear}. The loop devices released are those of the volumes EC2 has records of ({@link #stored}).
     *
     * <p>On the process shutdown, the loop device of a volume attached to an instance still running (an EKS node
     * kept running with its cluster) stays bound: detaching a device in use only marks it to be released when it is
     * last closed, so the instance's next unmount would release it, and its device node, which a restarted Floci
     * points at the same loop device, would then reach nothing. The restart finds it bound and reuses it. A container
     * whose state Docker could not tell counts as running, and a shutdown EC2 sent no list of attachments for keeps
     * every loop device: one left bound is reused, one released while in use is lost.
     *
     * <p>The process shutdown also deletes the storage of the volumes and snapshots whose records end with it
     * ({@link #forgottenAtShutdown}), but for the volumes still in use and the {@link #seeded} ones. Other files and
     * Docker volumes can be an earlier run's, which kept its records, or another Floci's on the same daemon. A
     * cluster's own node still runs here and stops soon after. A volume it has open lasts that long: the kernel keeps
     * the loop device and the data of its deleted file until the last close. Where this process wrote files and there
     * is no helper, one is created to delete them.
     */
    @Override
    public synchronized void stopManagedContainers() {
        if (!isAvailable()) {
            return;
        }
        boolean inventoryUnknown = shuttingDown.get() && attachedAtShutdown == null;
        boolean deletesFiles = shuttingDown.get() && forgottenAtShutdown && !inventoryUnknown;
        if (deletesFiles && !undeletedFiles.isEmpty()) {
            // Another Floci's shutdown removes the helper that both use.
            ensureHelperContainer();
        }
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        InspectContainerResponse helper;
        try {
            helper = dockerClient.inspectContainerCmd(helperName).exec();
        } catch (NotFoundException e) {
            LOG.debugv("No EC2 volume helper container {0} to remove", helperName);
            return;
        } catch (Exception e) {
            LOG.warnv("Failed to inspect EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return;
        }
        if (inventoryUnknown) {
            LOG.warn("EC2 reported no attached volumes for the shutdown, so every loop device is kept");
        }
        if (!inventoryUnknown && Boolean.TRUE.equals(helper.getState().getRunning())) {
            List<String> inUse = volumesInUseAtShutdown();
            List<String> managed = managedVolumeIds();
            if (deletesFiles) {
                managed = deleteForgottenStorage(helper.getId(), managed, inUse);
            }
            // One pass per file: a loop device something still holds open is only marked to be
            // released on its last close and stays listed, so retrying it until it disappears would
            // spin. Every loop is tried, and one that would not detach fails the script, so it is reported.
            String script = SHELL_LOOP_FINDER
                    + "failed=0\n"
                    + "for f in \"$@\"; do\n"
                    + "  [ -f \"$f\" ] || continue\n"
                    + "  for loop in $(find_loops \"$f\"); do\n"
                    + "    losetup -d \"$loop\" 2>/dev/null || { echo \"could not detach $loop from $f\"; failed=1; }\n"
                    + "  done\n"
                    + "done\n"
                    + "exit $failed";
            for (String volumeId : inUse) {
                LOG.infov("EC2 volume {0} keeps its loop device: its instance is running, or Docker could not tell",
                        volumeId);
            }
            Set<String> releasable = new TreeSet<>(storedVolumes);
            managed.forEach(releasable::remove);
            inUse.forEach(releasable::remove);
            if (!releasable.isEmpty()) {
                List<String> command = new ArrayList<>(List.of("sh", "-c", script, "release"));
                releasable.stream().map(Ec2VolumeBlockDeviceManager::rawFile).forEach(command::add);
                ContainerExec.Result released = execInContainer(helper.getId(),
                        command.toArray(String[]::new), DEFAULT_TIMEOUT_SECONDS);
                if (released.exitCode() != 0) {
                    LOG.warnv("Failed to release loop devices before removing EC2 volume helper container {0}: {1}",
                            helperName, released.summary());
                }
            }
        }
        // The helper only sleeps and would ignore SIGTERM as PID 1, so do not wait on a graceful stop.
        lifecycleManager.stopAndRemove(helper.getId(), null, 0);
    }

    /**
     * Deletes the storage of the volumes and snapshots EC2 forgets with this process ({@link #storedFiles}) and what
     * this process left without a record, but for the volumes {@code inUse}, and returns those of {@code managed} that
     * are still Docker volumes. A volume whose Docker volume Docker does not remove, or whose loop device does not
     * detach, keeps its file.
     */
    private List<String> deleteForgottenStorage(String helperId, List<String> managed, List<String> inUse) {
        Set<String> files = new TreeSet<>(storedFiles);
        files.addAll(undeletedFiles);
        inUse.forEach(volumeId -> files.remove(rawFile(volumeId)));
        if (files.isEmpty()) {
            return managed;
        }
        Set<String> left = ConcurrentHashMap.newKeySet();
        left.addAll(managed);
        // A Docker volume goes first: it would mount the loop device again.
        ContainerTeardowns.stopEach(managed.stream().filter(id -> files.contains(rawFile(id))).toList(), volumeId -> {
            try {
                dockerClient.removeVolumeCmd(managedVolumeName(volumeId)).exec();
                left.remove(volumeId);
            } catch (RuntimeException failure) {
                LOG.warnv("EC2 volume {0} keeps its storage, as its Docker volume could not be removed: {1}", volumeId,
                        failure.getMessage());
            }
        }, "Could not remove every EC2 volume");
        left.forEach(volumeId -> files.remove(rawFile(volumeId)));
        // A loop device that is in use, a node's that EKS is about to remove, detaches on its last close and keeps the
        // data until then.
        String script = SHELL_LOOP_FINDER
                + "for f in \"$@\"; do\n"
                + "  for loop in $(find_loops \"$f\"); do losetup -d \"$loop\" 2>/dev/null || continue 2; done\n"
                + "  rm -f \"$f\" \"$f.part\" \"$f.src\" \"$f.src.zst\"\n"
                + "done";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "forget"));
        command.addAll(files);
        ContainerExec.Result deleted = execInContainer(helperId, command.toArray(String[]::new), DEFAULT_TIMEOUT_SECONDS);
        if (deleted.exitCode() != 0) {
            LOG.warnv("Failed to delete the storage of every EC2 volume and snapshot on shutdown: {0}", deleted.summary());
        }
        return managed.stream().filter(left::contains).toList();
    }

    private static String retainedFiles(List<String> volumeIds) {
        StringBuilder retained = new StringBuilder(" ");
        volumeIds.forEach(id -> retained.append(id).append(".raw "));
        return retained.toString();
    }

    /** The volumes that are Docker volumes of this Floci too, for the mounts of the images that own them. */
    private List<String> managedVolumeIds() {
        Map<String, String> owner = ContainerStorageHelper.defaultLabels(config);
        // Only this Floci's EC2 volumes are asked for: the list of every volume on the daemon would carry other
        // tenants' volumes too. Docker matches every label filter; each volume is still checked below.
        List<String> filter = new ArrayList<>();
        owner.forEach((key, value) -> filter.add(key + "=" + value));
        filter.add(ContainerStorageHelper.SERVICE_LABEL + "=ec2");
        ListVolumesResponse inventory = dockerClient.listVolumesCmd().withFilter("label", filter).exec();
        if (inventory == null || inventory.getVolumes() == null) {
            throw new IllegalStateException("Docker volume inventory is unavailable; retaining loop bindings");
        }
        List<String> ids = new ArrayList<>();
        for (InspectVolumeResponse volume : inventory.getVolumes()) {
            Map<String, String> labels = volume.getLabels();
            if (labels != null && labels.entrySet().containsAll(owner.entrySet())
                    && "ec2".equals(labels.get(ContainerStorageHelper.SERVICE_LABEL))) {
                String id = labels.get(ContainerStorageHelper.RESOURCE_ID_LABEL);
                if (id != null && id.matches("vol-[a-zA-Z0-9]+")
                        && managedVolumeName(id).equals(volume.getName())) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /**
     * On the process shutdown, the volumes attached to an instance whose container Docker does not report stopped or
     * gone; else none. Each container is probed once, however many volumes it holds.
     */
    private List<String> volumesInUseAtShutdown() {
        Map<String, String> attached = attachedAtShutdown;
        if (!shuttingDown.get() || attached == null) {
            return List.of();
        }
        Map<String, ContainerLiveness> liveness = new HashMap<>();
        List<String> inUse = new ArrayList<>();
        attached.forEach((volumeId, containerId) -> {
            if (liveness.computeIfAbsent(containerId, lifecycleManager::probeContainer) != ContainerLiveness.NOT_RUNNING) {
                inUse.add(volumeId);
            }
        });
        inUse.sort(null);
        return inUse;
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        try {
            return ContainerExec.runMerged(dockerClient, containerId, cmd, timeoutSeconds);
        } catch (RuntimeException e) {
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
    }

    /**
     * Deletes the storage of the volumes and snapshots EC2 had records of when the reset began ({@link #stored}), but
     * for the files of Docker volumes, and what this process had left without a record by then. Any other file stays,
     * as it can be another Floci's or that of a volume made since, and so does a {@link #seeded} one.
     */
    @Override
    public void clear() {
        // The records are gone, so the next reset finds here what this one cannot delete.
        Set<String> files = new TreeSet<>(storedFiles);
        files.forEach(this::remember);
        storedVolumes = Set.of();
        storedFiles = Set.of();
        if (!isAvailable()) {
            return;
        }
        String helperId;
        try {
            helperId = dockerClient.inspectContainerCmd(
                    ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper")).exec().getId();
        } catch (NotFoundException expected) {
            if (files.isEmpty()) {
                return;
            }
            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                InspectVolumeResponse storage;
                try {
                    storage = dockerClient.inspectVolumeCmd(
                            ContainerStorageHelper.dockerName(config, "ec2-volumes")).exec();
                } catch (NotFoundException absent) {
                    return;
                }
                if (!"local".equals(storage.getDriver()) || storage.getLabels() == null
                        || !storage.getLabels().entrySet()
                                .containsAll(ContainerStorageHelper.defaultLabels(config).entrySet())) {
                    throw new IllegalStateException("Cannot reset EC2 backing storage owned by another emulator");
                }
            } else {
                Path storage = ContainerStorageHelper.hostResourcePath(config, "ec2", "volumes");
                if (!Files.exists(storage, LinkOption.NOFOLLOW_LINKS)) {
                    return;
                }
                if (!Files.isDirectory(storage, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("EC2 backing storage is not a regular directory");
                }
            }
            helperId = requireHelper("reset");
        }
        if (helperId != null) {
            if (!files.isEmpty()) {
                deleteFiles(helperId, files);
            }
            // The helper was only needed to delete the files, so a reset ends as a shutdown does:
            // without one.
            lifecycleManager.stopAndRemove(helperId, null, 0);
        }
    }

    private static Stream<String> files(Collection<String> volumeIds, Collection<String> snapshotIds) {
        return Stream.concat(volumeIds.stream().map(Ec2VolumeBlockDeviceManager::rawFile),
                snapshotIds.stream().map(Ec2VolumeBlockDeviceManager::snapshotFile));
    }

    private void deleteFiles(String helperId, Set<String> files) {
        String script = SHELL_LOOP_FINDER
                + "retained=\"$1\"\n"
                + "shift\n"
                + "for f in \"$@\"; do\n"
                // A copy cut short, and what one was to read.
                + "  rm -f \"$f.part\" \"$f.src\" \"$f.src.zst\"\n"
                + "  [ -f \"$f\" ] || continue\n"
                + "  [ ! -L \"$f\" ] || continue\n"
                + "  case \"$retained\" in *\" ${f##*/} \"*) continue;; esac\n"
                + "  for loop in $(find_loops \"$f\"); do\n"
                + "    losetup -d \"$loop\" || exit 1\n"
                + "  done\n"
                + "  [ -z \"$(find_loops \"$f\")\" ] || exit 1\n"
                + "  rm -f \"$f\"\n"
                + "done";
        List<String> managed = managedVolumeIds();
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "clear", retainedFiles(managed)));
        command.addAll(files);
        ContainerExec.Result cleared = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        if (cleared.exitCode() != 0) {
            throw new IllegalStateException("Could not clear EC2 backing storage: " + cleared.summary());
        }
        // The file of a Docker volume is still there: the end of a run in memory removes both.
        managed.forEach(volumeId -> files.remove(rawFile(volumeId)));
        undeletedFiles.removeAll(files);
    }
}
