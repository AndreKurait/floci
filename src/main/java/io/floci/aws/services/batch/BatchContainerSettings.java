package io.floci.aws.services.batch;

import com.github.dockerjava.api.model.Mount;
import com.github.dockerjava.api.model.MountType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.services.batch.model.BatchContainerProperties;
import io.floci.aws.services.batch.model.BatchResourceRequirement;
import io.floci.aws.services.ecs.container.EcsEfsVolumes;
import io.floci.aws.services.ecs.container.EcsLinuxParameters;
import io.floci.aws.services.ecs.container.EcsUlimits;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Gives the Docker container of a job what its job definition says about it, the way ECS does for a task's container,
 * as which AWS Batch runs the job. What reaches the Docker host (a host path, a device, {@code privileged}) fails the
 * job unless the operator allows it in {@code floci.services.batch}.
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/APIReference/API_ContainerProperties.html">AWS's page</a>
 */
final class BatchContainerSettings {

    private static final Logger LOG = Logger.getLogger(BatchContainerSettings.class);
    private static final int CPU_SHARES_PER_VCPU = 1024;
    /** The fewest CPU shares Docker takes. */
    private static final int MIN_CPU_SHARES = 2;
    /** The members of LinuxParameters. ECS's have capabilities too, which a job cannot ask for. */
    private static final Set<String> LINUX_PARAMETERS = Set.of("devices", "initProcessEnabled", "sharedMemorySize",
            "tmpfs", "maxSwap", "swappiness");

    private final EmulatorConfig config;
    private final HostVolumePolicy hostPaths;
    private final EcsEfsVolumes efsVolumes;

    BatchContainerSettings(EmulatorConfig config, EcsEfsVolumes efsVolumes) {
        this.config = config;
        this.efsVolumes = efsVolumes;
        this.hostPaths = new HostVolumePolicy(config);
    }

    /**
     * @param task         the job as the ECS task it runs as, for which its EFS volumes are mounted
     * @param container    what the job definition says about the container; null for a job an older Floci stored
     * @param requirements the resources the job was submitted with, which stand before the container's own members
     * @throws AwsException when the container needs what the operator does not allow
     */
    void apply(ContainerBuilder.Builder builder, String jobId, EcsEfsVolumes.Task task,
               BatchContainerProperties container, List<BatchResourceRequirement> requirements) {
        BigDecimal vcpus = requirement(requirements, "VCPU", jobId);
        BigDecimal requiredMemory = requirement(requirements, "MEMORY", jobId);
        Integer memoryMb = requiredMemory == null ? null : requiredMemory.intValue();
        if (container != null) {
            vcpus = vcpus != null || container.getVcpus() == null ? vcpus : BigDecimal.valueOf(container.getVcpus());
            memoryMb = memoryMb != null ? memoryMb : container.getMemory();
        }
        if (vcpus != null) {
            // "Each vCPU is equivalent to 1,024 CPU shares."
            builder.withCpuShares(Math.max(MIN_CPU_SHARES, vcpus.multiply(BigDecimal.valueOf(CPU_SHARES_PER_VCPU))
                    .setScale(0, RoundingMode.HALF_UP).intValue()));
        }
        if (memoryMb != null) {
            builder.withMemoryMb(memoryMb);
        }
        if (container == null) {
            return;
        }
        if (Boolean.TRUE.equals(container.getPrivileged())) {
            if (!config.services().batch().allowPrivilegedContainers()) {
                throw new AwsException("ClientException", "Privileged containers require"
                        + " floci.services.batch.allow-privileged-containers"
                        + " (FLOCI_SERVICES_BATCH_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.", 400);
            }
            builder.withPrivileged(true);
        }
        if (container.getUser() != null && !container.getUser().isBlank()) {
            builder.withUser(container.getUser());
        }
        if (Boolean.TRUE.equals(container.getReadonlyRootFilesystem())) {
            builder.withReadonlyRootfs();
        }
        ContainerDefinition definition = definition(jobId, container);
        for (String device : EcsLinuxParameters.deviceHostPaths(definition)) {
            hostPaths.validate(device, "linuxParameters.devices[].hostPath", hostAccess());
        }
        EcsLinuxParameters.apply(builder, definition, memoryMb);
        // Fargate's own open file limit is documented for the tasks of ECS alone.
        EcsUlimits.apply(builder, definition, null);
        mountVolumes(builder, jobId, task, container);
    }

    /** The container as ECS holds one, with what ECS and Batch write the same way. */
    private static ContainerDefinition definition(String jobId, BatchContainerProperties container) {
        Map<String, Object> linuxParameters = new LinkedHashMap<>();
        if (container.getLinuxParameters() != null) {
            linuxParameters.putAll(container.getLinuxParameters());
            linuxParameters.keySet().retainAll(LINUX_PARAMETERS);
        }
        ContainerDefinition definition = new ContainerDefinition();
        definition.setName(jobId);
        definition.setUnparsed(Map.of("linuxParameters", linuxParameters, "ulimits", container.getUlimits()));
        return definition;
    }

    /**
     * Mounts the volumes where the mount points say. One of a file system keeps its files, as for a task of Amazon ECS.
     * One with neither that nor a host path is Docker's own and goes with the container: "the data isn't guaranteed to
     * persist after the containers that are associated with it stop running."
     */
    private void mountVolumes(ContainerBuilder.Builder builder, String jobId, EcsEfsVolumes.Task task,
                              BatchContainerProperties container) {
        Map<String, Map<String, Object>> volumes = new HashMap<>();
        container.getVolumes().forEach(volume -> volumes.put(text(volume, "name"), volume));
        Set<String> dockerVolumes = new HashSet<>();
        for (Map<String, Object> mountPoint : container.getMountPoints()) {
            String path = text(mountPoint, "containerPath");
            String name = text(mountPoint, "sourceVolume");
            Map<String, Object> volume = name == null ? null : volumes.get(name);
            if (path == null || volume == null || volume.get("s3filesVolumeConfiguration") != null) {
                LOG.warnv("Batch job {0} runs without its mount of volume {1} at {2}: Floci mounts host, Docker and EFS"
                        + " volumes of its job definition only", jobId, name, path);
                continue;
            }
            boolean readOnly = Boolean.TRUE.equals(mountPoint.get("readOnly"));
            if (volume.get("efsVolumeConfiguration") instanceof Map<?, ?> efs) {
                efsVolumes.mount(builder, BatchEfsVolumes.configuration(efs), path, readOnly, task);
                continue;
            }
            String hostPath = volume.get("host") instanceof Map<?, ?> host ? text(host, "sourcePath") : null;
            if (hostPath != null) {
                hostPaths.validate(hostPath, HostVolumePolicy.VOLUME_SOURCE_PATH, hostAccess());
                if (readOnly) {
                    builder.withReadOnlyBind(hostPath, path);
                } else {
                    builder.withBind(hostPath, path);
                }
            } else if (!dockerVolumes.add(name)) {
                throw new AwsException("ClientException", "Volume " + name + " is mounted at more than one path, which"
                        + " Floci supports only for a volume with a host.sourcePath.", 400);
            } else if (readOnly) {
                // Nothing can write to it, and Docker mounts no unnamed volume read-only.
                builder.withTmpfs(path, "ro");
            } else {
                // Unnamed, so that Docker removes it with the container.
                builder.withMount(new Mount().withType(MountType.VOLUME).withTarget(path));
            }
        }
    }

    private HostVolumePolicy.HostAccess hostAccess() {
        EmulatorConfig.BatchServiceConfig batch = config.services().batch();
        return new HostVolumePolicy.HostAccess("batch", batch.hostVolumeRoots().orElse(List.of()),
                batch.allowUnsafeHostVolumes());
    }

    /** The value of the first requirement of the type, or null when there is none that is a number. */
    private static BigDecimal requirement(List<BatchResourceRequirement> requirements, String type, String jobId) {
        if (requirements == null) {
            return null;
        }
        for (BatchResourceRequirement requirement : requirements) {
            if (!type.equalsIgnoreCase(requirement.getType()) || requirement.getValue() == null) {
                continue;
            }
            try {
                return new BigDecimal(requirement.getValue().trim());
            } catch (NumberFormatException e) {
                LOG.warnv("Ignoring invalid Batch {0} resource value for job {1}: {2}", type, jobId,
                        requirement.getValue());
                return null;
            }
        }
        return null;
    }

    private static String text(Map<?, ?> values, String member) {
        return values.get(member) instanceof String text && !text.isBlank() ? text : null;
    }
}
