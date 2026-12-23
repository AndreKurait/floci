package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import com.github.dockerjava.api.model.VolumeOptions;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.model.Instance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The directories an EC2 instance offers to its tasks. {@code volumes[].host.sourcePath} names a directory of the
 * container instance, which here is a container itself, so the directory becomes a Docker volume: filled from the
 * instance when its first task mounts it, shared by all its tasks and removed with the instance, or when Floci stops.
 * After the copy the instance and its tasks do not see each other's changes to it. A path that the operator approved on
 * the Docker host ({@link HostVolumePolicy#isApproved}) does not come here.
 *
 * <p>The path of the Docker socket is the exception: {@link EcsInstanceDockerSocket} stands in for it.
 */
@ApplicationScoped
public class EcsInstanceVolumes {

    /** Where Linux shows its own state instead of files, of which a copy means nothing. */
    private static final List<Path> VIRTUAL = List.of(Path.of("/proc"), Path.of("/sys"), Path.of("/dev"));
    private static final String MOUNT = "/floci-instance-volume";
    private static final int EXEC_SECONDS = 30;

    private final ContainerLifecycleManager containers;
    private final EcsInstanceDockerSocket dockerSockets;
    private final EmulatorConfig config;
    /** By EC2 instance id. */
    private final Map<String, Host> hosts = new ConcurrentHashMap<>();

    private static final class Host {
        /** The volume of each path. */
        private final Map<String, String> volumes = new ConcurrentHashMap<>();
        /** Its Docker socket once a task has mounted it; guarded by this host. */
        private EcsInstanceDockerSocket.Open dockerSocket;
        private final Set<String> tasks = ConcurrentHashMap.newKeySet();
        private volatile boolean terminated;
    }

    @Inject
    public EcsInstanceVolumes(ContainerLifecycleManager containers, EcsInstanceDockerSocket dockerSockets,
                              EmulatorConfig config) {
        this.containers = containers;
        this.dockerSockets = dockerSockets;
        this.config = config;
    }

    /** Whether {@code sourcePath} is one that a task can mount from the instance it runs on. */
    public static boolean holds(String sourcePath) {
        try {
            Path path = Path.of(sourcePath).normalize();
            return path.getNameCount() > 0 && VIRTUAL.stream().noneMatch(path::startsWith);
        } catch (InvalidPathException e) {
            return false;
        }
    }

    /**
     * The mount that gives a container of {@code taskArn}, which runs on {@code instance}, its directory
     * {@code sourcePath} at {@code containerPath}. A directory the instance does not have is made empty, as Docker makes
     * it on a container instance. For the Docker socket the mount is the one that stands in for it.
     *
     * @param labels what marks the volume as Floci's
     * @throws AwsException for a path that is no directory of files, as /proc or a single file
     */
    Mount mount(Instance instance, String taskArn, String sourcePath, String containerPath, boolean readOnly,
                Map<String, String> labels) {
        if (!holds(sourcePath)) {
            throw refused(sourcePath, "is no directory of files", instance);
        }
        Host host = hosts.computeIfAbsent(instance.getInstanceId(), id -> new Host());
        host.tasks.add(taskArn);
        String path = Path.of(sourcePath).normalize().toString();
        if (HostVolumePolicy.isDockerSocket(path)) {
            return new Mount().withType(MountType.BIND).withSource(dockerSocket(host, instance, labels))
                    .withTarget(containerPath).withReadOnly(readOnly);
        }
        String volume = host.volumes.computeIfAbsent(path, missing -> make(instance, path, labels));
        // Without the image's own content of containerPath, which Docker would copy into an empty volume.
        return new Mount().withType(MountType.VOLUME).withSource(volume).withTarget(containerPath)
                .withReadOnly(readOnly).withVolumeOptions(new VolumeOptions().withNoCopy(true));
    }

    /** Where the Docker daemon finds the socket of {@code instance}, opened for the first task that mounts it. */
    private String dockerSocket(Host host, Instance instance, Map<String, String> labels) {
        synchronized (host) {
            if (host.dockerSocket == null) {
                host.dockerSocket = dockerSockets.open(instance.getInstanceId(), labels);
            }
            return dockerSockets.path(host.dockerSocket);
        }
    }

    /** The containers of the task are gone. */
    void taskEnded(String taskArn) {
        hosts.values().forEach(host -> host.tasks.remove(taskArn));
        removeUnused();
    }

    /** The instance is terminated: its volumes go once the last of its tasks has ended. */
    void instanceTerminated(String instanceId) {
        Host host = hosts.get(instanceId);
        if (host != null) {
            host.terminated = true;
            removeUnused();
        }
    }

    /** Floci stops, or forgets every instance: no volume outlives that. */
    void allInstancesGone() {
        hosts.values().forEach(host -> host.terminated = true);
        removeUnused();
    }

    private void removeUnused() {
        hosts.forEach((instanceId, host) -> {
            if (!host.terminated || !host.tasks.isEmpty()) {
                return;
            }
            host.volumes.values().removeIf(volume -> containers.removeOwnedVolumeOutcome(volume)
                    != ContainerLifecycleManager.VolumeRemoval.FAILED);
            synchronized (host) {
                if (host.dockerSocket != null && dockerSockets.close(host.dockerSocket)) {
                    host.dockerSocket = null;
                }
                if (host.volumes.isEmpty() && host.dockerSocket == null) {
                    hosts.remove(instanceId, host);
                }
            }
        });
    }

    private static AwsException refused(String path, String reason, Instance instance) {
        return new AwsException("ClientException", HostVolumePolicy.VOLUME_SOURCE_PATH + " " + path + " " + reason
                + " on container instance " + instance.getInstanceId()
                + ". Floci mounts only directories of files from a container instance.", 400);
    }

    private String make(Instance instance, String path, Map<String, String> labels) {
        DockerClient docker = containers.getDockerClient();
        String guest = instance.getDockerContainerId();
        String found = ContainerExec.run(docker, guest, new String[]{"sh", "-c",
                "if [ -d \"$1\" ]; then echo directory; elif [ -e \"$1\" ]; then echo file; fi", "sh", path}, EXEC_SECONDS)
                .throwIfTimedOut(guest).stdout().strip();
        if (found.equals("file")) {
            throw refused(path, "is a file", instance);
        }
        String volume = ContainerStorageHelper.dockerName(config, "ecs-instance-volume-" + UUID.randomUUID());
        containers.ensureOwnedVolume(volume, labels);
        if (found.equals("directory")) {
            try {
                fill(docker, guest, path, volume, labels);
            } catch (RuntimeException | IOException failure) {
                containers.removeOwnedVolume(volume);
                throw failure instanceof IOException io
                        ? new UncheckedIOException("Could not copy " + path + " of " + instance.getInstanceId(), io)
                        : (RuntimeException) failure;
            }
        }
        return volume;
    }

    /** Through a file, so that a Docker client with a single connection can do it, and a container that never starts. */
    private static void fill(DockerClient docker, String guest, String path, String volume, Map<String, String> labels)
            throws IOException {
        Path spool = Files.createTempFile("floci-instance-volume", null);
        try {
            try (InputStream archive = docker.copyArchiveFromContainerCmd(guest, path + "/.").exec();
                 OutputStream out = Files.newOutputStream(spool)) {
                archive.transferTo(out);
            }
            Mount mount = new Mount().withType(MountType.VOLUME).withSource(volume).withTarget(MOUNT)
                    .withVolumeOptions(new VolumeOptions().withNoCopy(true));
            String helper = docker.createContainerCmd(docker.inspectContainerCmd(guest).exec().getImageId())
                    .withEntrypoint(MOUNT).withLabels(labels)
                    .withHostConfig(HostConfig.newHostConfig().withNetworkMode("none").withMounts(List.of(mount)))
                    .exec().getId();
            try (InputStream content = Files.newInputStream(spool)) {
                docker.copyArchiveToContainerCmd(helper).withRemotePath(MOUNT).withCopyUIDGID(true)
                        .withTarInputStream(content).exec();
            } finally {
                docker.removeContainerCmd(helper).withForce(true).withRemoveVolumes(true).exec();
            }
        } finally {
            Files.deleteIfExists(spool);
        }
    }
}
