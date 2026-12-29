package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.model.Device;
import com.github.dockerjava.api.model.Ulimit;

import java.util.List;
import java.util.Map;

/**
 * The Linux process options a container is created with, as {@code docker run} names them:
 * {@code --cap-add}, {@code --cap-drop}, {@code --device}, {@code --shm-size}, {@code --tmpfs},
 * {@code --storage-opt}, {@code --memory-swap}, {@code --memory-swappiness} and {@code --ulimit};
 * {@code --init} is
 * {@link ContainerSpec#init()}. {@link #NONE} leaves every one of them to the daemon.
 *
 * @param capAdd capabilities added to the daemon's default set, named without {@code CAP_}
 * @param capDrop capabilities dropped from the daemon's default set, named without {@code CAP_}
 * @param devices host devices exposed inside the container
 * @param shmSizeBytes size of {@code /dev/shm} in bytes (null = daemon default)
 * @param tmpfs tmpfs mounts, keyed by container path, each with Docker's option string
 *        (for example {@code "noexec,size=64m"})
 * @param storageOpts storage driver options for the container's writable layer
 * @param memorySwapBytes memory plus swap the container may use, in bytes; equal to the memory
 *        limit means no swap (null = daemon default)
 * @param memorySwappiness swappiness from 0 to 100 (null = daemon default)
 * @param networkSysctls settings for the container's own network namespace
 * @param pidMode Docker PID namespace mode (null = private namespace)
 * @param apparmorProfile Docker AppArmor profile (null = daemon default)
 * @param stopSignal signal Docker sends before its stop deadline (null = image default)
 * @param pidsLimit maximum processes and threads (null = daemon default)
 * @param noNewPrivileges prevent exec from granting additional privileges
 * @param ulimits resource limits that replace the daemon's default for the resource each names,
 *        {@code -1} meaning unlimited
 * @param endpointSysctls settings for the interface Docker gives the container on its network, written as Docker's
 *        {@code com.docker.network.endpoint.sysctls} names them, with {@code IFNAME} for the interface
 * @param oomScoreAdj how much sooner (up to 1000) or later (down to -1000) than others the kernel ends the container's
 *        processes when the machine has no memory left (null = daemon default)
 * @param runtime name that the Docker daemon knows the container's OCI runtime by (null = daemon default)
 */
public record LinuxOptions(
        List<String> capAdd,
        List<String> capDrop,
        List<Device> devices,
        Long shmSizeBytes,
        Map<String, String> tmpfs,
        Map<String, String> storageOpts,
        Long memorySwapBytes,
        Long memorySwappiness,
        Map<String, String> networkSysctls,
        String pidMode,
        String apparmorProfile,
        String stopSignal,
        Long pidsLimit,
        boolean noNewPrivileges,
        List<Ulimit> ulimits,
        Map<String, String> endpointSysctls,
        Integer oomScoreAdj,
        String runtime
) {
    public LinuxOptions {
        if (oomScoreAdj != null && Math.abs(oomScoreAdj) > 1000) {
            throw new IllegalArgumentException("The OOM score adjustment must be between -1000 and 1000");
        }
        storageOpts = storageOpts == null ? Map.of() : Map.copyOf(storageOpts);
        ulimits = ulimits == null ? List.of() : List.copyOf(ulimits);
        if (pidsLimit != null && pidsLimit < 1) {
            throw new IllegalArgumentException("The PID limit must be positive");
        }
        if (apparmorProfile != null && apparmorProfile.isBlank()) {
            throw new IllegalArgumentException("Expected an AppArmor profile name");
        }
        networkSysctls = Map.copyOf(networkSysctls);
        networkSysctls.forEach((key, value) -> {
            if (!key.matches("net\\.[a-zA-Z0-9_.]+") || value.isBlank()) {
                throw new IllegalArgumentException("Expected a network-namespace sysctl and value");
            }
        });
        endpointSysctls = endpointSysctls == null ? Map.of() : Map.copyOf(endpointSysctls);
        endpointSysctls.forEach((key, value) -> {
            if (!key.matches("net\\.ipv[46]\\.conf\\.IFNAME\\.[a-z0-9_]+") || !value.matches("[0-9]+")) {
                throw new IllegalArgumentException("Expected an interface sysctl naming IFNAME, and a number");
            }
        });
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Map<String, String> storageOpts,
                        Long memorySwapBytes, Long memorySwappiness, Map<String, String> networkSysctls,
                        String pidMode, String apparmorProfile, String stopSignal, Long pidsLimit,
                        boolean noNewPrivileges, List<Ulimit> ulimits, Map<String, String> endpointSysctls) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, storageOpts, memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, apparmorProfile, stopSignal, pidsLimit, noNewPrivileges, ulimits,
                endpointSysctls, null, null);
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Map<String, String> storageOpts,
                        Long memorySwapBytes, Long memorySwappiness, Map<String, String> networkSysctls,
                        String pidMode, String apparmorProfile, String stopSignal, Long pidsLimit,
                        boolean noNewPrivileges, List<Ulimit> ulimits) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, storageOpts, memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, apparmorProfile, stopSignal, pidsLimit, noNewPrivileges, ulimits, Map.of());
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Long memorySwapBytes,
                        Long memorySwappiness, Map<String, String> networkSysctls, String pidMode,
                        String apparmorProfile, String stopSignal, Long pidsLimit, boolean noNewPrivileges) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, Map.of(), memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, apparmorProfile, stopSignal, pidsLimit, noNewPrivileges, List.of());
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Map<String, String> storageOpts,
                        Long memorySwapBytes, Long memorySwappiness, List<Ulimit> ulimits) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, storageOpts, memorySwapBytes, memorySwappiness,
                Map.of(), null, null, null, null, false, ulimits);
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Long memorySwapBytes,
                        Long memorySwappiness, Map<String, String> networkSysctls, String pidMode,
                        String apparmorProfile) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, apparmorProfile, null);
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Long memorySwapBytes,
                        Long memorySwappiness, Map<String, String> networkSysctls, String pidMode) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, null);
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Long memorySwapBytes,
                        Long memorySwappiness, Map<String, String> networkSysctls) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, memorySwapBytes, memorySwappiness,
                networkSysctls, null);
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs,
                        Long memorySwapBytes, Long memorySwappiness) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, memorySwapBytes, memorySwappiness, Map.of());
    }

    public LinuxOptions(List<String> capAdd, List<String> capDrop, List<Device> devices,
                        Long shmSizeBytes, Map<String, String> tmpfs, Long memorySwapBytes,
                        Long memorySwappiness, Map<String, String> networkSysctls, String pidMode,
                        String apparmorProfile, String stopSignal) {
        this(capAdd, capDrop, devices, shmSizeBytes, tmpfs, memorySwapBytes, memorySwappiness,
                networkSysctls, pidMode, apparmorProfile, stopSignal, null, false);
    }
    public static final LinuxOptions NONE =
            new LinuxOptions(List.of(), List.of(), List.of(), null, Map.of(), Map.of(), null, null, List.of());
}
