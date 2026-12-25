package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.FlociOwnership;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.core.common.docker.RetryingTarCopier;
import io.floci.aws.services.ec2.Ec2InstanceTypeCatalog.CatalogInstanceType;
import io.floci.core.docker.ContainerTeardown;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shows every instance its own use of its own size. The kernel's {@code /proc/stat}, {@code /proc/loadavg},
 * {@code /proc/meminfo}, {@code /proc/swaps} and {@code /proc/diskstats} are those of the whole Docker host, so an
 * agent on an instance would report what all containers use as the instance's. Docker therefore lays files of its own
 * over them when it creates an instance's container, and one helper container, which runs {@code ec2-usage.c}, keeps
 * the files of all instances current from their cgroups and from the loop devices of their volumes. The same goes for
 * the directory {@code /sys/block}, which has every disk of the Docker host.
 */
@ApplicationScoped
public class Ec2OwnUsage implements ContainerTeardown {

    private static final Logger LOG = Logger.getLogger(Ec2OwnUsage.class);
    private static final String SERVICE = "ec2-usage";
    private static final String PROGRAM = "floci-ec2-usage";
    private static final String DIRECTORY = "/instances";
    private static final int TIMEOUT_SECONDS = 10;

    private final DockerClient docker;
    private final ContainerBuilder containers;
    private final ContainerLifecycleManager lifecycle;
    private final EmulatorConfig config;
    private Helper helper;
    private boolean unsupported;
    private volatile boolean shuttingDown;

    /** The helper's container, where the Docker daemon finds its directory, and the size of the Docker host. */
    private record Helper(String container, String path, int cpus, long memoryKib) {}

    private record Swap(String device, long kib) {}

    @Inject
    public Ec2OwnUsage(DockerClient docker, ContainerBuilder containers, ContainerLifecycleManager lifecycle,
                       EmulatorConfig config) {
        this.docker = docker;
        this.containers = containers;
        this.lifecycle = lifecycle;
        this.config = config;
    }

    /**
     * What to mount read-only into the container about to be created for the instance: each path on the Docker host,
     * and the kernel's file or directory that it hides. Nothing where the Docker host cannot give an instance its own
     * numbers.
     *
     * @param type what the container is limited to, or null for the whole Docker host
     * @param swapDevice where the instance has a volume of {@code swapGib} for its swap space, if that is above 0
     * @param volumeIds the volumes that the container has as loop devices from its start
     */
    synchronized Map<String, String> files(String instanceId, CatalogInstanceType type, String swapDevice,
                                           int swapGib, List<String> volumeIds) {
        Helper running = helper();
        if (running == null) {
            return Map.of();
        }
        try {
            // The first page of a swap space holds its header.
            Swap swap = swapGib > 0 ? new Swap(swapDevice, swapGib * 1024L * 1024 - 4) : null;
            byte[] unused = type == null
                    ? unusedInstance(instanceId, running.cpus(), running.memoryKib(), swap, volumeIds)
                    : unusedInstance(instanceId, type.vcpu, type.memoryMib * 1024L, swap, volumeIds);
            RetryingTarCopier.copyArchive(docker, running.container(), DIRECTORY, instanceId, unused);
        } catch (RuntimeException e) {
            LOG.warnv("EC2 instance {0} sees the usage of the whole Docker host as its own: {1}", instanceId,
                    e.getMessage());
            return Map.of();
        }
        String directory = running.path() + "/" + instanceId;
        return Map.of(directory + "/stat", "/proc/stat", directory + "/loadavg", "/proc/loadavg",
                directory + "/meminfo", "/proc/meminfo", directory + "/swaps", "/proc/swaps",
                directory + "/diskstats", "/proc/diskstats", directory + "/block", "/sys/block");
    }

    /**
     * Shows the instance the counters of a volume that its container has got as a loop device, and no longer the
     * instance that had the volume before. A volume that is only detached loses its device, and its counters with it.
     */
    synchronized void attached(String instanceId, String volumeId) {
        if (helper == null) {
            return;
        }
        try {
            ContainerExec.Result named = ContainerExec.run(docker, helper.container(), new String[] {"sh", "-c",
                    "rm -f \"$1\"/*/volumes/\"$2\"; [ ! -d \"$1/$3/volumes\" ] || : > \"$1/$3/volumes/$2\"", "attached",
                    DIRECTORY, volumeId, instanceId}, TIMEOUT_SECONDS);
            if (named.exitCode() != 0) {
                throw new IllegalStateException(named.summary());
            }
        } catch (RuntimeException e) {
            LOG.warnv("EC2 instance {0} does not see the counters of volume {1}: {2}", instanceId, volumeId,
                    e.getMessage());
        }
    }

    /**
     * Has the instance's files follow this container, whenever it runs. {@code ownClock} says that the guest has a time
     * namespace of its own, which counts from the container's start.
     */
    void follow(String instanceId, String containerId, boolean ownClock) {
        Helper running = helper();
        if (running == null) {
            return;
        }
        try {
            RetryingTarCopier.copyBytes(docker, running.container(), DIRECTORY + "/" + instanceId, "container",
                    (containerId + (ownClock ? " own-clock" : "")).getBytes(StandardCharsets.UTF_8), 0444);
        } catch (NotFoundException e) {
            LOG.debugv("The container of EC2 instance {0} was created without files of its own", instanceId);
        } catch (RuntimeException e) {
            LOG.warnv("The usage that EC2 instance {0} sees stays as it is: {1}", instanceId, e.getMessage());
        }
    }

    /** Keeps the files of the instances there are current, also when Floci was started again since their launch. */
    void resume() {
        helper();
    }

    /**
     * Drops the files of an instance whose container is gone, and ends the helper with the last one. At a shutdown
     * they all go together, after the instances.
     */
    synchronized void forget(String instanceId) {
        if (helper == null || shuttingDown) {
            return;
        }
        try {
            ContainerExec.Result left = ContainerExec.run(docker, helper.container(), new String[] {"sh", "-c",
                    "rm -rf \"$1/$2\" && ls \"$1\"", "forget", DIRECTORY, instanceId}, TIMEOUT_SECONDS);
            if (left.exitCode() == 0 && left.stdout().isBlank()) {
                remove(true);
            }
        } catch (RuntimeException e) {
            LOG.debugv("The usage files of EC2 instance {0} stay until the last instance is gone: {1}", instanceId,
                    e.getMessage());
        }
    }

    /** Goes on for the instances of an earlier Floci that still run, and ends what served only those that are gone. */
    void reconcile() {
        if (endUnlessNeeded()) {
            resume();
        }
    }

    @Override
    public void beginShutdown() {
        shuttingDown = true;
    }

    /** After EC2's own teardown, which stops the instances. */
    @Override
    public int teardownOrder() {
        return 2;
    }

    @Override
    public synchronized void stopManagedContainers() {
        if (helper != null) {
            endUnlessNeeded();
        }
    }

    /**
     * Ends the helper unless an instance runs, and removes the files unless there is one that can start again: Docker
     * does not start a container without what it mounts. Returns whether an instance runs.
     */
    private synchronized boolean endUnlessNeeded() {
        List<Container> instances = FlociOwnership.listContainers(config, docker,
                Map.of(ContainerStorageHelper.SERVICE_LABEL, "ec2")).stream()
                .filter(container -> container.getLabels().getOrDefault(ContainerStorageHelper.RESOURCE_ID_LABEL, "")
                        .startsWith("i-")).toList();
        if (instances.stream().anyMatch(container -> "running".equals(container.getState()))) {
            return true;
        }
        remove(instances.isEmpty());
        return false;
    }

    private void remove(boolean files) {
        helper = null;
        lifecycle.ownContainerId(name(), labels -> FlociOwnership.owns(config, labels))
                .ifPresent(lifecycle::removeIfExists);
        if (files) {
            lifecycle.removeOwnedVolumeOutcome(name());
        }
    }

    /** The running helper, started if need be, or null where the Docker host does not support it. */
    private synchronized Helper helper() {
        if (unsupported || helper != null && lifecycle.isContainerRunning(helper.container())) {
            return helper;
        }
        String image = config.services().ec2().metadataHelperImage();
        Map<String, String> labels = ContainerStorageHelper.ownedIdentityLabels(config, SERVICE, "helper", "default",
                "global");
        String container = null;
        try {
            LocallyBuiltHelperImage.ensureBuilt(docker, containers, image, Ec2MetadataNamespace.DEFAULT_IMAGE,
                    "/docker/network-helper.Dockerfile");
            remove(false);
            lifecycle.ensureOwnedVolume(name(), labels);
            ContainerSpec spec = containers.newContainer(image).withName(name()).withLabels(labels)
                    .withNamedVolume(name(), DIRECTORY)
                    // It only reads the cgroups, all of which the host's namespace shows it.
                    .withCgroupnsMode("host").withNetworkMode("none").withCapDrop("ALL").withNoNewPrivileges()
                    .withReadonlyRootfs().withLogRotation()
                    .withEntrypoint(List.of(PROGRAM)).build();
            container = lifecycle.createAndStart(spec).containerId();
            ContainerExec.Result check = ContainerExec.run(docker, container, new String[] {PROGRAM, "check"},
                    TIMEOUT_SECONDS);
            if (check.exitCode() != 0) {
                unsupported = !check.timedOut();
                throw new IllegalStateException(check.summary());
            }
            String[] size = check.stdout().trim().split(" ");
            helper = new Helper(container, docker.inspectVolumeCmd(name()).exec().getMountpoint(),
                    Integer.parseInt(size[0]), Long.parseLong(size[1]));
        } catch (RuntimeException e) {
            LOG.warnv("EC2 instances see the usage of the whole Docker host as their own: {0}", e.getMessage());
            if (container != null) {
                lifecycle.removeIfExists(container);
            }
        }
        return helper;
    }

    private String name() {
        return ContainerStorageHelper.resourceName(config, SERVICE, null, "helper");
    }

    /** The files of an instance that has used nothing yet, which it reads until the helper finds its container. */
    private static byte[] unusedInstance(String instanceId, int cpus, long memoryKib, Swap swap,
                                         List<String> volumeIds) {
        StringBuilder stat = new StringBuilder("cpu  0 0 0 0 0 0 0 0 0 0\n");
        for (int cpu = 0; cpu < cpus; cpu++) {
            stat.append("cpu").append(cpu).append(" 0 0 0 0 0 0 0 0 0 0\n");
        }
        Map<String, String> files = new LinkedHashMap<>();
        files.put("stat", stat.toString());
        files.put("loadavg", "0.00 0.00 0.00 1/1 1\n");
        files.put("meminfo", ("MemTotal: %1$d kB\nMemFree: %1$d kB\nMemAvailable: %1$d kB\nSwapTotal: %2$d kB\n"
                + "SwapFree: %2$d kB\n").formatted(memoryKib, swap == null ? 0 : swap.kib()));
        files.put("swaps", "Filename\t\t\t\tType\t\tSize\t\tUsed\t\tPriority\n"
                + (swap == null ? "" : "%-40spartition\t%d\t\t0\t\t-2\n".formatted(swap.device(), swap.kib())));
        // For the helper, which has the use from the container's cgroup. Empty without a swap space, because the
        // instance can have had one in an earlier container.
        files.put("swap", swap == null ? "" : swap.device() + " " + swap.kib());
        files.put("diskstats", "");
        volumeIds.forEach(volumeId -> files.put("volumes/" + volumeId, ""));
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tar = new TarArchiveOutputStream(archive)) {
            for (String directory : List.of(instanceId + "/", instanceId + "/volumes/", instanceId + "/block/")) {
                tar.putArchiveEntry(new TarArchiveEntry(directory));
                tar.closeArchiveEntry();
            }
            for (Map.Entry<String, String> file : files.entrySet()) {
                byte[] content = file.getValue().getBytes(StandardCharsets.UTF_8);
                TarArchiveEntry entry = new TarArchiveEntry(instanceId + "/" + file.getKey());
                entry.setSize(content.length);
                // The helper has no capability that lets root write what its mode does not.
                entry.setMode(0644);
                tar.putArchiveEntry(entry);
                tar.write(content);
                tar.closeArchiveEntry();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return archive.toByteArray();
    }
}
